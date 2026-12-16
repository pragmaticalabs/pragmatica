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
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.mockito.Mockito;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.metrics.ClusterSyncCollector;
import org.pragmatica.aether.metrics.ClusterSyncScheduler;
import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.aether.metrics.DrainSubject;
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
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;

import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.B;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.C;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.BOUND;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.LEADER;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.LEADER_ID;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;
import static org.assertj.core.api.Assertions.assertThat;

/// Shared fixtures of the drain-pin tests of #3980 D1 round 3b: a ledger whose head A is bound to a process token, a node over that ledger with its own
/// registry and boot-token memory (one per process, as `AetherNode` wires it), the leader's real ping dispatch over a registry, and a receiver.
final class PinProbes {
    static final long TOKEN = 7L;
    static final long NEW_BOOT = 8L;
    private static final Epoch EPOCH = Epoch.epoch(1L, 5L, 0L);

    private PinProbes() {}

    static Budget budget() {
        return Budget.budget(Set.of(A, B, C), Set.of(A, B, C));
    }

    static Promise<Unit> accept(DrainLedgerWriter writer, NodeId target, Origin origin) {
        return writer.accept(target, origin, AcceptId.acceptId(UUID.randomUUID()), writer.lifeOf(target), TargetRole.WORKER,
                             PinProbes::budget, Floor::none);
    }

    private static Map<AetherKey, AetherValue> entries(LedgerIssuerHarness h) {
        return h.ledger().map(l -> Map.<AetherKey, AetherValue>of(DrainLedgerKey.INSTANCE, l)).or(Map.of());
    }

    /// The pings the leader's real dispatch sends to `peer`, over `registry`'s pins and term; `exactStore` makes them carry a drain view.
    static List<ClusterSyncPing> leaderPingsTo(LedgerIssuerHarness h, DrainCommandRegistry registry, NodeId peer, boolean exactStore) {
        var network = Mockito.mock(ClusterNetwork.class);

        Mockito.when(network.connectedPeers()).thenReturn(Set.of(peer));
        var leaderCollector = ClusterSyncCollector.clusterSyncCollector(LEADER_ID, network);
        var scheduler = ClusterSyncScheduler.clusterSyncScheduler(LEADER_ID, network, leaderCollector, TimeSpan.timeSpan(1).seconds(),
                                                                  () -> 5L, 3, () -> EPOCH, PeerObservationStore.peerObservationStore(),
                                                                  PeriodicObservationConfig.defaultConfig(), () -> true);

        scheduler.setDrainPins(registry::pins, registry::currentTerm);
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

    /// How many times a node `self` running boot `ownBootToken` runs its drain command on `pings`.
    static int drainsOf(NodeId self, long ownBootToken, List<ClusterSyncPing> pings) {
        var runs = new AtomicInteger();
        var collector = ClusterSyncCollector.clusterSyncCollector(self, Mockito.mock(ClusterNetwork.class));

        collector.setMetricsProducerEligibility(_ -> true);
        collector.setPingAuthority(LEADER_ID::equals, LEADER_ID::equals);
        collector.setDrainCommandHandler(runs::incrementAndGet);
        collector.setSelfBootToken(() -> ownBootToken);
        pings.forEach(collector::onClusterSyncPing);

        return runs.get();
    }

    /// The previous leader (the fixture's writer, boot-token memory A=7) accepted A then B: A is the head, bound to token 7 in the ledger.
    static LedgerIssuerHarness headAccepted() {
        var h = new LedgerIssuerHarness();
        var writer = h.writer();

        h.admitted(A, TOKEN);
        h.admitted(B, TOKEN);
        assertThat(accept(writer, A, Origin.OPERATOR).await(BOUND).isSuccess()).as("instrument: A accepted").isTrue();
        assertThat(accept(writer, B, Origin.OPERATOR).await(BOUND).isSuccess()).as("instrument: B accepted").isTrue();
        assertThat(queueTargets(h.ledger())).as("instrument: A is the head").isEqualTo(List.of(A, B));
        assertThat(h.ledger().unwrap().queue().getFirst().processToken()).as("instrument: head bound to token 7 in the ledger").isEqualTo(TOKEN);

        return h;
    }

    /// Another node (its own boot-token memory and drain registry) over the same ledger and membership.
    record Successor(DrainLedgerWriter writer, DrainCommandRegistry registry) {}

    static Successor successor(LedgerIssuerHarness h, BootTokens tokens, Supplier<Option<MembershipFsm>> membership, LongSupplier leadership) {
        var registry = DrainCommandRegistry.drainCommandRegistry();

        registry.bindSubject(DrainSubject.drainSubject(node -> Option.option(h.fsm.memberIncarnations().get(node)).or(0L)));
        var writer = DrainLedgerWriter.drainLedgerWriter(h::ledger,
                                                         () -> Option.some(LEADER),
                                                         h.applier(),
                                                         tokens,
                                                         registry,
                                                         membership,
                                                         leadership);

        return new Successor(writer, registry);
    }
}
