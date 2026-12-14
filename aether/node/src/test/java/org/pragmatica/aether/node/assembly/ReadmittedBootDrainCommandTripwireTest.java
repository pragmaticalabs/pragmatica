// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.pragmatica.aether.metrics.ClusterSyncCollector;
import org.pragmatica.aether.metrics.ClusterSyncScheduler;
import org.pragmatica.aether.metrics.PeriodicObservationConfig;
import org.pragmatica.aether.metrics.observation.PeerObservationStore;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DrainLedgerKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Budget;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Floor;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.TargetRole;
import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPing;
import org.pragmatica.cluster.state.kvstore.KVStore.RevisionedSnapshot;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DrainViewHolder;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.B;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.BOUND;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.C;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.LEADER_ID;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;

/// #3980 D1 round 3, lane A: v3986c's C1 through the real producer path (the real ledger writer and registry, the real scheduler stamping the ping, the real
/// collector of the re-admitted node). A's life ends and A is re-admitted as a NEW boot before its Gone commits: the producer re-pins the old head by design
/// (DrainLedgerWriter projectAll at the out-of-DEAD edge), so the receiver is the gate. With a view the gate holds; when the leader stamps no view (its store is
/// not exact, INV-L4) the ping reaches the receiver as a bare `drainNodes` set and the new boot drains. The enabled tripwire asserts today's behaviour; the real
/// assertion is `@Disabled` beside it until round 3 lane B puts the token compare on every command path.
class ReadmittedBootDrainCommandTripwireTest {
    private static final long TOKEN = 7L;
    private static final long NEW_BOOT = 8L;
    private static final Epoch EPOCH = Epoch.epoch(1L, 5L, 0L);

    private static Budget budget() {
        return Budget.budget(Set.of(A, B, C), Set.of(A, B, C));
    }

    private static Promise<Unit> accept(DrainLedgerWriter writer, NodeId target, Origin origin) {
        return writer.accept(target, origin, AcceptId.acceptId(UUID.randomUUID()), writer.lifeOf(target), TargetRole.WORKER,
                             ReadmittedBootDrainCommandTripwireTest::budget, Floor::none);
    }

    private static Map<AetherKey, AetherValue> entries(LedgerIssuerHarness h) {
        return h.ledger().map(l -> Map.<AetherKey, AetherValue>of(DrainLedgerKey.INSTANCE, l)).or(Map.of());
    }

    private static List<ClusterSyncPing> leaderPingsTo(LedgerIssuerHarness h, NodeId peer, boolean exactStore) {
        var network = Mockito.mock(ClusterNetwork.class);

        Mockito.when(network.connectedPeers()).thenReturn(Set.of(peer));
        var leaderCollector = ClusterSyncCollector.clusterSyncCollector(LEADER_ID, network);
        var scheduler = ClusterSyncScheduler.clusterSyncScheduler(LEADER_ID, network, leaderCollector, TimeSpan.timeSpan(1).seconds(),
                                                                  () -> 5L, 3, () -> EPOCH, PeerObservationStore.peerObservationStore(),
                                                                  PeriodicObservationConfig.defaultConfig(), () -> true);

        scheduler.setDrainTargets(h.registry::drainTargets);
        scheduler.setDrainViewStamp(() -> RevisionedSnapshot.revisionedSnapshot(12L, exactStore, entries(h)),
                                    DrainViewHolder.drainViewHolder());
        scheduler.onMembershipDecision(MembershipDecision.nodeJoined(peer, List.of(LEADER_ID, peer)));
        scheduler.onQuorumStateChange(ClusterStateNotification.active());
        scheduler.sendPingsNow();

        return Mockito.mockingDetails(network)
                      .getInvocations()
                      .stream()
                      .filter(i -> i.getMethod().getName().equals("send"))
                      .filter(i -> peer.equals(i.getArgument(0)))
                      .map(i -> (Object) i.getArgument(1))
                      .filter(ClusterSyncPing.class::isInstance)
                      .map(ClusterSyncPing.class::cast)
                      .toList();
    }

    private static int drainsOf(NodeId self, long ownBootToken, List<ClusterSyncPing> pings) {
        var runs = new AtomicInteger();
        var collector = ClusterSyncCollector.clusterSyncCollector(self, Mockito.mock(ClusterNetwork.class));

        collector.setMetricsProducerEligibility(_ -> true);
        collector.setPingAuthority(LEADER_ID::equals, LEADER_ID::equals);
        collector.setDrainCommandHandler(runs::incrementAndGet);
        collector.setSelfBootToken(() -> ownBootToken);
        pings.forEach(collector::onClusterSyncPing);

        return runs.get();
    }

    /// A's life ended, A is re-admitted as a NEW boot before its Gone commits: the producer re-pins the old head (by design), the receiver is the gate.
    private static LedgerIssuerHarness readmittedBeforeGone() {
        var h = new LedgerIssuerHarness();
        var writer = h.writer();

        h.admitted(A, TOKEN);
        h.admitted(B, TOKEN);
        assertThat(accept(writer, A, Origin.OPERATOR).await(BOUND).isSuccess()).as("instrument: A accepted").isTrue();
        assertThat(accept(writer, B, Origin.OPERATOR).await(BOUND).isSuccess()).as("instrument: B accepted").isTrue();
        var endedLife = writer.lifeOf(A);

        writer.cancelRederive();
        h.fsm.onSwimDeparted(A, endedLife);
        writer.clearEndedLife(A, endedLife);
        h.fsm.onSwimHealthy(A, endedLife + 1);
        writer.clearPriorLives(A, endedLife + 1);
        assertThat(queueTargets(h.ledger())).as("instrument: Gone not committed, A still head").isEqualTo(List.of(A, B));
        assertThat(h.ledger().unwrap().queue().getFirst().processToken()).as("instrument: head bound to the old boot").isEqualTo(TOKEN);
        assertThat(h.registry.drainTargets()).as("instrument: the old head is pinned again").containsExactly(A);

        return h;
    }

    @Test
    void readmittedNewBoot_exactStore_leaderPing_isRefusedByToken() {
        var h = readmittedBeforeGone();
        var pings = leaderPingsTo(h, A, true);

        assertThat(pings).as("instrument: the leader pinged A naming A, with a view").isNotEmpty()
                         .allMatch(p -> p.drainNodes().contains(A) && p.drainView().isPresent());
        assertThat(drainsOf(A, NEW_BOOT, pings)).as("control: new boot, view present: refused").isZero();
        assertThat(drainsOf(A, TOKEN, pings)).as("positive control: the bound boot drains").isPositive();
    }

    @Test
    void readmittedNewBoot_storeNotExact_leaderPing_drainsTheNewBoot_today() {
        var h = readmittedBeforeGone();
        var pings = leaderPingsTo(h, A, false);

        assertThat(pings).as("instrument: the leader pinged A naming A, with NO view (store not exact, INV-L4)").isNotEmpty()
                         .allMatch(p -> p.drainNodes().contains(A) && p.drainView().isEmpty());
        assertThat(drainsOf(A, NEW_BOOT, pings)).as("TRIPWIRE (today's behaviour): the viewless ping drains the new boot on a head bound to its old life; "
                                                    + "when the token compare runs on every path, enable "
                                                    + "readmittedNewBoot_storeNotExact_leaderPing_mustNotDrainTheNewBoot and delete this test").isPositive();
    }

    @Disabled("round 3 lane B: every drain command names (node, processToken) and the receiver compares on every path")
    @Test
    void readmittedNewBoot_storeNotExact_leaderPing_mustNotDrainTheNewBoot() {
        var h = readmittedBeforeGone();
        var pings = leaderPingsTo(h, A, false);

        assertThat(pings).as("instrument: the leader pinged A naming A, with NO view (store not exact, INV-L4)").isNotEmpty()
                         .allMatch(p -> p.drainNodes().contains(A) && p.drainView().isEmpty());
        assertThat(drainsOf(A, NEW_BOOT, pings)).as("INV-P' harm: a new boot is commanded to drain on a head bound to its old life").isZero();
    }
}
