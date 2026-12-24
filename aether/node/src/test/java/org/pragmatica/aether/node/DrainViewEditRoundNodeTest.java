// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.pragmatica.aether.api.AlertManager;
import org.pragmatica.aether.metrics.ClusterSyncCollector;
import org.pragmatica.aether.metrics.ClusterSyncScheduler;
import org.pragmatica.aether.metrics.DrainPins;
import org.pragmatica.aether.metrics.PeriodicObservationConfig;
import org.pragmatica.aether.metrics.observation.PeerObservationStore;
import org.pragmatica.aether.node.assembly.DrainAssembly;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DrainLedgerKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPing;
import org.pragmatica.cluster.metrics.DirectoryVersion;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStore.RevisionedSnapshot;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DrainView;
import org.pragmatica.consensus.drain.DrainViewHolder;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.leader.LeaderManager;
import org.pragmatica.consensus.leader.LeaderNotification.LeaderChange;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.consensus.topology.TransportObservation.PeerJoined;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.cluster.state.kvstore.KVStore.RevisionedSnapshot.revisionedSnapshot;
import static org.pragmatica.consensus.topology.TransportObservation.ObservationSource.QUIC;
import static org.pragmatica.consensus.topology.TransportObservation.peerJoined;

/// #3413 P10b edit round (G34), the two findings that need the node module: m1 (the leader's own `AlertManager` observes the view the
/// leader broadcasts; the deleted `leaderOnlyDrainRecordTick` was its only feed) and M1 (G23.2: MA:345's predicate over a worker
/// `LeaderManager` fed a committed `LeaderKey`). The m1 harness is the production order: the scheduler's ping tick over the collector
/// whose observer slot is wired as `DrainAssembly` wires it (`drainSetObserver`).
class DrainViewEditRoundNodeTest {
    private static final NodeId SELF = NodeId.nodeId("self").unwrap();
    private static final NodeId PEER = NodeId.nodeId("peer").unwrap();
    private static final NodeId DRAINED = NodeId.nodeId("drained").unwrap();
    private static final NodeId LEADER = NodeId.nodeId("leader").unwrap();
    private static final NodeId OTHER_CORE = NodeId.nodeId("other-core").unwrap();
    private static final NodeId WORKER = NodeId.nodeId("worker").unwrap();
    private static final Epoch EPOCH = Epoch.epoch(1L, 5L, 0L);
    private static final Predicate<NodeId> NOT_READY = _ -> false;
    private static final Predicate<NodeId> NOT_DEPARTED = _ -> false;
    private static final AtomicLong SEQUENCE = new AtomicLong();

    /// m1: the leader's own `AlertManager` observes the view it broadcasts. Facts: `oss/internal/s57/facts-i3413-p10e.md` (the observer is
    /// reached only from the receive path, and the leader never receives its own ping). Replaces the deleted
    /// `ownRegistryTick_leader_feedsTheRegistryTargets`.
    @Test
    void leaderBroadcast_isObservedByTheLeadersOwnAlertManager() {
        var alerts = alerts();

        broadcastOnce(alerts, true);

        assertThat(alerts.hasAnnouncedDeparture(DRAINED)).as("the leader marks the node its own view drains").isTrue();
        assertThat(alerts.onNodeFailed(DRAINED, SELF)).as("its DEAD edge reads a planned departure").isTrue();
        assertThat(alerts.getActiveNodeHealthAlerts()).isEmpty();
    }

    /// Replaces the deleted `ownRegistryTick_notLeader_feedsNothing`: a node that is not the leader stamps nothing and feeds nothing from its own
    /// registry (v-2043 N1). Green on the code as it stands; it stays green when the leader's feed is added.
    @Test
    void nonLeaderBroadcast_feedsItsAlertManagerNothing() {
        var alerts = alerts();

        broadcastOnce(alerts, false);

        assertThat(alerts.hasAnnouncedDeparture(DRAINED)).isFalse();
    }

    /// Restates the deleted `formerLeader_withStaleRegistry_staysUnmarked_soTheNextCrashAlerts` on the new path: a former leader's registry still
    /// names DRAINED, its broadcast feeds nothing, so the node's real crash alerts on this observer.
    @Test
    void formerLeader_withStaleRegistry_staysUnmarked_soTheNextCrashAlerts() {
        var alerts = alerts();

        broadcastOnce(alerts, false);
        alerts.onNodeFailed(DRAINED, SELF);

        assertThat(alerts.getActiveNodeHealthAlerts()).hasSize(1);
    }

    /// M1 (G23.2): a target worker self-drains only if its `leaderManager().leader()` names the sender (MA:345). This wires the predicate
    /// over a worker `LeaderManager` fed a committed leader, and drives the collector's receive path: the committed leader's ping runs the
    /// drain handler and reaches the holder, another core's ping does neither. Green expected: it pins today's behaviour.
    @Test
    void workerLeaderManagerFedACommittedLeader_acceptsThatLeadersPing_andRefusesAnotherCores() {
        var manager = workerLeaderManagerWithCommittedLeader();
        var holder = DrainViewHolder.drainViewHolder();
        var drains = new AtomicInteger();
        var collector = ClusterSyncCollector.clusterSyncCollector(WORKER, Mockito.mock(ClusterNetwork.class));

        collector.setMetricsProducerEligibility(_ -> true);
        collector.setPingAuthority(_ -> true,
                                   node -> manager.leader()
                                                  .map(node::equals)
                                                  .or(false));
        collector.setDrainViewHolder(holder);
        collector.setDrainCommandHandler(drains::incrementAndGet);
        collector.onClusterSyncPing(drainPing(OTHER_CORE, 5L, 5L, 9L));

        assertThat(drains.get()).as("a core that is not the committed leader is refused").isZero();
        assertThat(holder.current().revision()).isEqualTo(DrainViewHolder.NO_REVISION);

        collector.onClusterSyncPing(drainPing(LEADER, 6L, 5L, 9L));

        assertThat(drains.get()).as("the committed leader's ping drains the target worker").isEqualTo(1);
        assertThat(holder.current().revision()).isEqualTo(9L);
    }

    /// M1 source pin: the test above reads the predicate from this test's copy, so the production line is pinned as text. Inverting it or
    /// replacing it with `_ -> true` turns this red. Whitespace is removed before the comparison.
    @Test
    void membershipAssembly_wiresThePingAuthorityToTheCommittedLeader() {
        var code = readFile(repositoryRoot().resolve("aether/node/src/main/java/org/pragmatica/aether/node/assembly/MembershipAssembly.java"))
                       .replaceAll("\\s+", "");

        assertThat(code).contains("metricsCollector.setPingAuthority(node->isCoreMember(membershipFsm,node),node->clusterNode.leaderManager().leader().map(node::equals).or(false));");
    }

    private static void broadcastOnce(AlertManager alerts, boolean leader) {
        var network = Mockito.mock(ClusterNetwork.class);

        Mockito.when(network.connectedPeers()).thenReturn(Set.of(PEER));

        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, network);

        collector.setDrainSetObserver(DrainAssembly.drainSetObserver(alerts, SELF, NOT_READY, NOT_DEPARTED));

        var scheduler = ClusterSyncScheduler.clusterSyncScheduler(SELF,
                                                                  network,
                                                                  collector,
                                                                  TimeSpan.timeSpan(1).seconds(),
                                                                  () -> 5L,
                                                                  3,
                                                                  () -> EPOCH,
                                                                  PeerObservationStore.peerObservationStore(),
                                                                  PeriodicObservationConfig.defaultConfig(),
                                                                  () -> leader);

        scheduler.setDrainPins(() -> DrainPins.drainPins(1L, Map.of(DRAINED, 0L)), () -> 1L);
        scheduler.setDrainViewStamp(() -> snapshot(12L, open(DRAINED)), DrainViewHolder.drainViewHolder());
        scheduler.onMembershipDecision(MembershipDecision.nodeJoined(PEER, List.of(SELF, PEER)));
        scheduler.onQuorumStateChange(ClusterStateNotification.active());
        scheduler.sendPingsNow();
    }

    private static LeaderManager workerLeaderManagerWithCommittedLeader() {
        var router = MessageRouter.mutable();
        var manager = LeaderManager.leaderManager(WORKER, router, (_, _) -> Promise.unitPromise());

        router.addRoute(LeaderChange.class, _ -> {});
        router.addRoute(PeerJoined.class, manager::peerJoined);
        router.addRoute(ClusterStateNotification.class, manager::watchClusterState);
        router.route(peerJoined(LEADER, List.of(LEADER), QUIC, SEQUENCE.incrementAndGet()));
        router.route(peerJoined(WORKER, List.of(LEADER, WORKER), QUIC, SEQUENCE.incrementAndGet()));
        router.route(ClusterStateNotification.active());
        manager.onLeaderCommitted(LEADER);
        await("the worker's LeaderManager adopts the committed leader").atMost(Duration.ofSeconds(10))
                                                                      .until(() -> manager.leader().equals(Option.some(LEADER)));

        return manager;
    }

    private static ClusterSyncPing drainPing(NodeId sender, long rabiaTerm, long incarnation, long viewRevision) {
        return new ClusterSyncPing(sender,
                                   Map.of(),
                                   rabiaTerm,
                                   incarnation,
                                   0L,
                                   0L,
                                   Set.of(),
                                   Map.of(WORKER, 0L),
                                   Map.of(),
                                   Set.of(),
                                   true,
                                   true,
                                   DirectoryVersion.NONE,
                                   Option.none(),
                                   Option.some(DrainView.drainView(viewRevision, List.of(open(WORKER)), List.of())));
    }

    @SuppressWarnings("unchecked")
    private static AlertManager alerts() {
        return AlertManager.readOnly((KVStore<AetherKey, AetherValue>) Mockito.mock(KVStore.class));
    }

    private static RevisionedSnapshot<AetherKey, AetherValue> snapshot(long revision, OpenDrain open) {
        return revisionedSnapshot(revision,
                                  true,
                                  Map.<AetherKey, AetherValue>of(DrainLedgerKey.INSTANCE, DrainLedger.drainLedger(List.of(open), List.of())));
    }

    private static OpenDrain open(NodeId target) {
        return OpenDrain.openDrain(target, AcceptId.acceptId(UUID.randomUUID()), 0L, Origin.OPERATOR, false, Option.none(), 0L);
    }

    private static String readFile(Path path) {
        try {
            return Files.readString(path);
        } catch (IOException e) {
            throw new AssertionError("Cannot read " + path, e);
        }
    }

    /// `aether/node/target/test-classes` up to the repository root.
    private static Path repositoryRoot() {
        try {
            var testClasses = Path.of(DrainViewEditRoundNodeTest.class.getProtectionDomain()
                                                                      .getCodeSource()
                                                                      .getLocation()
                                                                      .toURI());

            return testClasses.getParent().getParent().getParent().getParent();
        } catch (URISyntaxException e) {
            throw new AssertionError("Cannot locate the repository root", e);
        }
    }
}
