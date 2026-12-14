// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

import org.pragmatica.aether.metrics.fsm.ClusterSyncContext;
import org.pragmatica.aether.metrics.fsm.ClusterSyncState;
import org.pragmatica.aether.metrics.observation.PeerObservationStore;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPing;
import org.pragmatica.cluster.metrics.DirectoryVersion;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DrainView;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.NetworkServiceMessage.Broadcast;
import org.pragmatica.consensus.net.NetworkServiceMessage.ConnectNode;
import org.pragmatica.consensus.net.NetworkServiceMessage.DisconnectNode;
import org.pragmatica.consensus.net.NetworkServiceMessage.ListConnectedNodes;
import org.pragmatica.consensus.net.NetworkServiceMessage.Send;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.Server;
import org.pragmatica.statemachine.Fsm;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.net.WriteOutcome;

import static org.assertj.core.api.Assertions.assertThat;


/// Membership v2 (B5a, broadcast model) — leader→core DRAIN carried as the GLOBAL `drainNodes`
/// set on a single uniform broadcast ping. Three concerns: the leader-local `DrainCommandRegistry`,
/// the dispatch-side stamping in `ClusterSyncContext.broadcastPing`, and the receive-side handler
/// invocation in `ClusterSyncCollector.onClusterSyncPing` (self-check `drainNodes.contains(self)`).
class DrainCommandPlumbingTest {
    private static final NodeId SELF = NodeId.nodeId("self").unwrap();
    private static final NodeId PEER_A = NodeId.nodeId("peer-a").unwrap();
    private static final NodeId PEER_B = NodeId.nodeId("peer-b").unwrap();
    private static final NodeId LEADER = NodeId.nodeId("leader").unwrap();

    @Nested
    class Registry {
        @Test
        void projectExactly_thenIsDrainRequested_isTrue() {
            var registry = DrainCommandRegistry.drainCommandRegistry();

            registry.projectExactly(Option.some(DrainCommandRegistry.Head.head(PEER_A, DrainCommandRegistry.Requester.OPERATOR, 1L, 1L)), 1L);
            assertThat(registry.isDrainRequested(PEER_A)).isTrue();
            assertThat(registry.isDrainRequested(PEER_B)).isFalse();
            assertThat(registry.drainTargets()).containsExactly(PEER_A);
        }
    }

    @Nested
    class Dispatch {
        @Test
        void broadcastPing_supplierHasTargets_pingCarriesDrainNodes() {
            var network = new RecordingNetwork();
            var ctx = buildContext(network, () -> Set.of(PEER_A));

            ctx.broadcastPing(Epoch.epoch(0L, 1L, 0L), 1L);
            assertThat(network.sentPings).hasSize(1);
            assertThat(network.sentPings.get(0).drainNodes()).containsOnlyKeys(PEER_A);
            assertThat(network.broadcastPings).as("role-scoped unicast — no global metrics broadcast").isEmpty();
        }

        @Test
        void broadcastPing_supplierEmpty_pingCarriesEmptyDrainNodes() {
            var network = new RecordingNetwork();
            var ctx = buildContext(network, Set::of);

            ctx.broadcastPing(Epoch.epoch(0L, 1L, 0L), 1L);
            assertThat(network.sentPings).hasSize(1);
            assertThat(network.sentPings.get(0).drainNodes()).isEmpty();
        }

        @Test
        void broadcastPing_pinsOfAnotherLeadershipTerm_pingCarriesNoPins() {
            var network = new RecordingNetwork();
            var ctx = buildContext(network, () -> Set.of(PEER_A));

            ctx.setDrainPins(() -> DrainPins.drainPins(TERM, Map.of(PEER_A, 7L)), () -> TERM + 1);
            ctx.broadcastPing(Epoch.epoch(0L, 1L, 0L), 1L);
            assertThat(network.sentPings).hasSize(1);
            assertThat(network.sentPings.get(0).drainNodes()).as("pins projected in an earlier term are not shipped (C3)").isEmpty();
        }

        @Test
        void broadcastPing_noCurrentTerm_pingCarriesNoPins() {
            var network = new RecordingNetwork();
            var ctx = buildContext(network, () -> Set.of(PEER_A));

            ctx.setDrainPins(() -> DrainPins.drainPins(DrainPins.NO_TERM, Map.of(PEER_A, 7L)), () -> DrainPins.NO_TERM);
            ctx.broadcastPing(Epoch.epoch(0L, 1L, 0L), 1L);
            assertThat(network.sentPings.get(0).drainNodes()).as("outside any term nothing is shipped, even pins of 'no term'").isEmpty();
        }

        @Test
        void broadcastPing_pinsOfTheCurrentTerm_pingCarriesNodeAndToken() {
            var network = new RecordingNetwork();
            var ctx = buildContext(network, () -> Set.of());

            ctx.setDrainPins(() -> DrainPins.drainPins(TERM, Map.of(PEER_A, 7L)), () -> TERM);
            ctx.broadcastPing(Epoch.epoch(0L, 1L, 0L), 1L);
            assertThat(network.sentPings.get(0).drainNodes()).containsExactlyEntriesOf(Map.of(PEER_A, 7L));
        }

        @Test
        void broadcastPing_defaultConstruction_pingCarriesEmptyDrainNodes() {
            var network = new RecordingNetwork();
            var ctx = buildContextDefault(network);

            ctx.broadcastPing(Epoch.epoch(0L, 1L, 0L), 1L);
            assertThat(network.sentPings).hasSize(1);
            assertThat(network.sentPings.get(0).drainNodes()).isEmpty();
        }
    }

    /// #3413 P10a (G11): what a NON-core peer, a worker, is sent. The leader's ping to a peer that is not a metrics recipient is
    /// the local ping, and it carries the drain set exactly when the sender is the leader (`buildMetricsPing`'s
    /// `carriesAuthority` is `isLeader()` there). Whether such a peer is pinged at all is the eligibility rule pinned in
    /// `DrainSetReachTripwireTest` (aether-node). Facts: `oss/internal/s56/facts-i3413-p10a.md`, G11.
    @Nested
    class WorkerReach {
        @Test
        void broadcastPing_nonCoreRecipientFromTheLeader_carriesTheWholeDrainSetAndAuthority() {
            var network = new RecordingNetwork();
            var ctx = buildContext(network, () -> Set.of(PEER_A, PEER_B));

            ctx.setMetricsRecipient(_ -> false);
            ctx.broadcastPing(Epoch.epoch(0L, 1L, 0L), 1L);
            assertThat(network.sentPings).hasSize(1);
            assertThat(network.sentPings.get(0).carriesAuthority()).isTrue();
            assertThat(network.sentPings.get(0).drainNodes()).containsOnlyKeys(PEER_A, PEER_B);
        }

        @Test
        void broadcastPing_nonCoreRecipientFromANonLeader_carriesNoDrainSet() {
            var network = new RecordingNetwork();
            var ctx = buildContext(network, () -> Set.of(PEER_A, PEER_B), () -> false);

            ctx.setMetricsRecipient(_ -> false);
            ctx.broadcastPing(Epoch.epoch(0L, 1L, 0L), 1L);
            assertThat(network.sentPings).hasSize(1);
            assertThat(network.sentPings.get(0).carriesAuthority()).isFalse();
            assertThat(network.sentPings.get(0).drainNodes()).isEmpty();
        }
    }

    @Nested
    class Receive {
        @Test
        void onClusterSyncPing_drainNodesContainsSelf_invokesHandler() {
            var network = new RecordingNetwork();
            var collector = ClusterSyncCollector.clusterSyncCollector(SELF, network);
            collector.setMetricsProducerEligibility(_ -> true);

            collector.setPingAuthority(LEADER::equals, LEADER::equals);
            var calls = new AtomicInteger();

            collector.setDrainCommandHandler(calls::incrementAndGet);
            collector.onClusterSyncPing(drainPing());
            assertThat(calls.get()).isEqualTo(1);
        }

        @Test
        void onClusterSyncPing_drainNodesAbsentSelf_doesNotInvokeHandler() {
            var network = new RecordingNetwork();
            var collector = ClusterSyncCollector.clusterSyncCollector(SELF, network);
            collector.setMetricsProducerEligibility(_ -> true);

            collector.setPingAuthority(LEADER::equals, LEADER::equals);
            var calls = new AtomicInteger();

            collector.setDrainCommandHandler(calls::incrementAndGet);
            collector.onClusterSyncPing(otherDrainPing());
            assertThat(calls.get()).isZero();
        }

        @Test
        void onClusterSyncPing_emptyDrainNodes_doesNotInvokeHandler() {
            var network = new RecordingNetwork();
            var collector = ClusterSyncCollector.clusterSyncCollector(SELF, network);
            collector.setMetricsProducerEligibility(_ -> true);

            collector.setPingAuthority(LEADER::equals, LEADER::equals);
            var calls = new AtomicInteger();

            collector.setDrainCommandHandler(calls::incrementAndGet);
            collector.onClusterSyncPing(nonePing());
            assertThat(calls.get()).isZero();
        }

        @Test
        void onClusterSyncPing_repeatedDrain_invokesHandlerEachTime() {
            var network = new RecordingNetwork();
            var collector = ClusterSyncCollector.clusterSyncCollector(SELF, network);
            collector.setMetricsProducerEligibility(_ -> true);

            collector.setPingAuthority(LEADER::equals, LEADER::equals);
            var calls = new AtomicInteger();

            collector.setDrainCommandHandler(calls::incrementAndGet);
            collector.onClusterSyncPing(drainPing());
            collector.onClusterSyncPing(drainPing());
            assertThat(calls.get()).isEqualTo(2);
        }

        /// Issue #1818: the departure push runs off the drain handler and reads the co-drainers from
        /// `commandedDrainNodes`, so the ping's whole drain set must be visible when the handler runs.
        @Test
        void onClusterSyncPing_coDrainers_commandedDrainNodesHoldsTheWholeSetWhenTheHandlerRuns() {
            var network = new RecordingNetwork();
            var collector = ClusterSyncCollector.clusterSyncCollector(SELF, network);
            collector.setMetricsProducerEligibility(_ -> true);

            collector.setPingAuthority(LEADER::equals, LEADER::equals);
            var seenByHandler = new AtomicReference<Set<NodeId>>(Set.of());

            collector.setDrainCommandHandler(() -> seenByHandler.set(collector.commandedDrainNodes()));
            collector.onClusterSyncPing(coDrainPing(LEADER));
            assertThat(seenByHandler.get()).containsExactlyInAnyOrder(SELF, PEER_A);
        }

        /// #2014: a FOLLOWER (not targeted) must still learn the drain set, so its DEAD edge reads a planned
        /// departure as one. Deleting the observer call in `handleDrainCommand` turns this red.
        @Test
        void onClusterSyncPing_drainSetNotTargetingSelf_stillReachesTheObserver() {
            var network = new RecordingNetwork();
            var collector = ClusterSyncCollector.clusterSyncCollector(SELF, network);
            collector.setMetricsProducerEligibility(_ -> true);

            collector.setPingAuthority(LEADER::equals, LEADER::equals);
            var seen = new AtomicReference<Set<NodeId>>(Set.of());

            collector.setDrainSetObserver(seen::set);
            collector.onClusterSyncPing(otherDrainPing());
            assertThat(seen.get()).isNotEmpty().doesNotContain(SELF);
        }

        /// #2014: absence is how a cancelled drain is noticed, so an EMPTY authoritative set must reach the
        /// observer too. Re-adding an `isEmpty()` guard turns this red.
        @Test
        void onClusterSyncPing_emptyDrainSet_reachesTheObserver() {
            var network = new RecordingNetwork();
            var collector = ClusterSyncCollector.clusterSyncCollector(SELF, network);
            collector.setMetricsProducerEligibility(_ -> true);

            collector.setPingAuthority(LEADER::equals, LEADER::equals);
            var seen = new AtomicReference<Set<NodeId>>(null);

            collector.setDrainSetObserver(seen::set);
            collector.onClusterSyncPing(nonePing());
            assertThat(seen.get()).isNotNull().isEmpty();
        }

        @Test
        void onClusterSyncPing_nonAuthoritativeDrainSet_doesNotReachTheObserver() {
            var network = new RecordingNetwork();
            var collector = ClusterSyncCollector.clusterSyncCollector(SELF, network);
            collector.setMetricsProducerEligibility(_ -> true);

            collector.setPingAuthority(LEADER::equals, LEADER::equals);
            var calls = new AtomicInteger();

            collector.setDrainSetObserver(_ -> calls.incrementAndGet());
            collector.onClusterSyncPing(coDrainPing(PEER_B));
            assertThat(calls.get()).isZero();
        }

        @Test
        void onClusterSyncPing_nonAuthoritativeSender_doesNotRecordTheDrainSet() {
            var network = new RecordingNetwork();
            var collector = ClusterSyncCollector.clusterSyncCollector(SELF, network);
            collector.setMetricsProducerEligibility(_ -> true);

            collector.setPingAuthority(LEADER::equals, LEADER::equals);
            collector.onClusterSyncPing(coDrainPing(PEER_B));
            assertThat(collector.commandedDrainNodes()).isEmpty();
        }
    }

    /// The leader's authority ping naming SELF, with a view whose head is SELF (#3980 D1: the receiver acts only on the head of the ping's own view).
    private static ClusterSyncPing drainPing() {
        return withView(LEADER, Set.of(SELF), SELF);
    }

    /// A ping carrying `drainNodes` and a one-entry view headed by `head`.
    private static ClusterSyncPing withView(NodeId sender, Set<NodeId> drainNodes, NodeId head) {
        var entry = OpenDrain.openDrain(head, AcceptId.acceptId(UUID.randomUUID()), 7L, Origin.OPERATOR, true, Option.none(), 1L);

        return new ClusterSyncPing(sender,
                                   Map.of(),
                                   0L,
                                   0L,
                                   0L,
                                   0L,
                                   Set.of(),
                                   drainNodes.stream().collect(java.util.stream.Collectors.toMap(node -> node, node -> 0L)),
                                   Map.of(),
                                   Set.of(),
                                   true,
                                   true,
                                   DirectoryVersion.NONE,
                                   Option.none(),
                                   Option.some(DrainView.drainView(1L, List.of(entry), List.of())));
    }

    private static ClusterSyncPing otherDrainPing() {
        return new ClusterSyncPing(LEADER,
                                   Map.of(),
                                   0L,
                                   0L,
                                   0L,
                                   0L,
                                   Set.of(),
                                   Map.of(PEER_A, 0L),
                                   Map.of(),
                                   Set.of(),
                                   true,
                                   true);
    }

    private static ClusterSyncPing coDrainPing(NodeId sender) {
        return withView(sender, Set.of(SELF, PEER_A), SELF);
    }

    private static ClusterSyncPing nonePing() {
        return new ClusterSyncPing(LEADER, Map.of(), 0L, 0L, 0L, 0L, Set.of(), Map.of(), Map.of(), Set.of(), true, true);
    }

    /// The leadership term of every pin this fixture publishes and of the node itself: the same, so the pins ship.
    private static final long TERM = 3L;

    private static Map<NodeId, Long> tokensOf(Set<NodeId> nodes) {
        return nodes.stream().collect(java.util.stream.Collectors.toMap(node -> node, node -> 0L));
    }

    private static ClusterSyncContext buildContext(ClusterNetwork network, Supplier<Set<NodeId>> drainTargets) {
        return buildContext(network, drainTargets, () -> true);
    }

    static ClusterSyncContext buildContext(ClusterNetwork network,
                                           Supplier<Set<NodeId>> drainTargets,
                                           BooleanSupplier isLeader) {
        var ctxRef = new AtomicReference<ClusterSyncContext>();
        Function<Fsm<ClusterSyncState, ClusterFsmEvent>, ClusterSyncState> factory = fsm -> {
            var ctx = new ClusterSyncContext(fsm,
                                             SELF,
                                             network,
                                             new NoopClusterSyncCollector(),
                                             TimeSpan.timeSpan(1).hours(),
                                             () -> 1L,
                                             3,
                                             () -> Epoch.epoch(0L, 1L, 0L),
                                             PeerObservationStore.peerObservationStore(),
                                             PeriodicObservationConfig.defaultConfig(),
                                             isLeader,
                                             () -> DrainPins.drainPins(TERM, tokensOf(drainTargets.get())),
                                             () -> TERM);

            ctxRef.set(ctx);

            return ctx.dormant();
        };

        Fsm.fsm("drain-command-test", factory);

        return ctxRef.get();
    }

    private static ClusterSyncContext buildContextDefault(ClusterNetwork network) {
        var ctxRef = new AtomicReference<ClusterSyncContext>();
        Function<Fsm<ClusterSyncState, ClusterFsmEvent>, ClusterSyncState> factory = fsm -> {
            var ctx = new ClusterSyncContext(fsm,
                                             SELF,
                                             network,
                                             new NoopClusterSyncCollector(),
                                             TimeSpan.timeSpan(1).hours(),
                                             () -> 1L,
                                             3,
                                             () -> Epoch.epoch(0L, 1L, 0L),
                                             PeerObservationStore.peerObservationStore());

            ctxRef.set(ctx);

            return ctx.dormant();
        };

        Fsm.fsm("drain-command-default-test", factory);

        return ctxRef.get();
    }

    /// `ClusterNetwork` stub that records every outbound `ClusterSyncPing` — broadcast and unicast
    /// separately so the broadcast model can be asserted (one broadcast, zero per-peer sends).
    static final class RecordingNetwork implements ClusterNetwork {
        final CopyOnWriteArrayList<ClusterSyncPing> sentPings = new CopyOnWriteArrayList<>();
        private final CopyOnWriteArrayList<ClusterSyncPing> broadcastPings = new CopyOnWriteArrayList<>();

        @Override
        public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message) {
            if (message instanceof ClusterSyncPing ping) {
                sentPings.add(ping);
            }

            return Promise.success(new WriteOutcome.Sent(nodeId));
        }

        @Override
        public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message, TimeSpan offlineTtl) {
            return send(nodeId, message);
        }

        @Override
        public <M extends ProtocolMessage> Unit broadcast(M message) {
            if (message instanceof ClusterSyncPing ping) {
                broadcastPings.add(ping);
            }

            return Unit.unit();
        }

        @Override
        public void connect(ConnectNode connectNode) {}

        @Override
        public void disconnect(DisconnectNode disconnectNode) {}

        @Override
        public void listNodes(ListConnectedNodes listConnectedNodes) {}

        @Override
        public void handleSend(Send send) {}

        @Override
        public void handleBroadcast(Broadcast broadcast) {}

        @Override
        public Promise<Unit> start() {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<Unit> stop() {
            return Promise.success(Unit.unit());
        }

        @Override
        public int connectedNodeCount() {
            return 0;
        }

        @Override
        public Set<NodeId> connectedPeers() {
            return Set.of(PEER_A);
        }

        @Override
        public Option<Server> server() {
            return Option.none();
        }
    }
}
