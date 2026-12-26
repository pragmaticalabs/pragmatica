// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.pragmatica.aether.api.AlertManager;
import org.pragmatica.aether.config.TimeoutsConfig;
import org.pragmatica.aether.config.WorkerConfig;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.deployment.membership.ntt.DrainProcedure;
import org.pragmatica.aether.deployment.membership.ntt.LeaderReconciler;
import org.pragmatica.aether.deployment.membership.ntt.QuorumLossDetector;
import org.pragmatica.aether.deployment.membership.ntt.QuorumLossIntent;
import org.pragmatica.aether.invoke.InvocationHandler;
import org.pragmatica.aether.metrics.ClusterSyncCollector;
import org.pragmatica.aether.metrics.ClusterSyncPongSignalFan;
import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.aether.metrics.NodeReportedState;
import org.pragmatica.aether.metrics.NodeReportedStateHolder;
import org.pragmatica.aether.node.AetherNodeConfig;
import org.pragmatica.aether.node.health.CoreSwimHealthDetector;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CommunityPlacementOperationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.PlacementOperationPhase;
import org.pragmatica.aether.slice.kvstore.SliceRowSource;
import org.pragmatica.aether.worker.governor.CommunityPlacementMessage;
import org.pragmatica.cluster.node.WorkerNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.dht.DHTRebalancer;
import org.pragmatica.dht.DHTTopologyListener;
import org.pragmatica.dht.DeparturePushReport;
import org.pragmatica.dht.DepartureWindow;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.utils.Time;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.testing.Pause;
import org.pragmatica.utility.warning.OperatorWarningSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// M-A through the PRODUCTION trigger entry points: data moves only under a commanded drain, and the reason each trigger hands to
/// `DrainProcedure` is what decides it. `DrainAssemblyPushSettledWiringTest` pins the enforcer by calling `drainProcedure().initiate(reason)`;
/// these tests deliver the trigger event to the listener `DrainAssembly` itself registers, so a literal changed at the registration site
/// (`quorumLossDrain`'s chain, its core-absence listener, `drainInfrastructure`'s movement callback) turns one of them red.
/// Mutations: QUORUM_LOSS -> COMMANDED in the quorum-loss chain; CORE_ABSENCE -> COMMANDED in the core-absence listener; a non-COMMANDED
/// reason in the community coordinator's drain callback.
class DrainAssemblyTriggerWiringTest {
    private static final NodeId SELF = new NodeId("node-1");
    private static final NodeId CORE = new NodeId("core");
    private static final String OPERATION_ID = "move";

    @Test
    void quorumLossIntent_throughTheProductionChain_exitsAndSettles_withoutStartingTheDhtPush() {
        var fixture = new Fixture();
        var detector = Mockito.mock(QuorumLossDetector.class);
        var drain = fixture.quorumLossDrain(detector, Mockito.mock(ClusterSyncCollector.class));
        var listener = captured(detector);

        assertThat(listener).isSameAs(drain.quorumLossChain());

        listener.accept(new QuorumLossIntent(0L, 1, 2));

        fixture.assertExitedAndSettled();
        fixture.assertNoDhtPush();
        drain.coreAbsenceDetector().stop();
    }

    @Test
    void coreAbsenceEvent_throughTheProductionListener_exitsAndSettles_withoutStartingTheDhtPush() {
        var fixture = new Fixture();
        var collector = Mockito.mock(ClusterSyncCollector.class);
        var drain = fixture.quorumLossDrain(Mockito.mock(QuorumLossDetector.class), collector);
        var pingObserver = ArgumentCaptor.forClass(Runnable.class);

        Mockito.verify(collector).setCorePingObserver(pingObserver.capture());
        pingObserver.getValue().run();

        fixture.assertExitedAndSettled();
        fixture.assertNoDhtPush();
        assertThat(drain.coreAbsenceDetector().isFenced()).isTrue();
        drain.coreAbsenceDetector().stop();
    }

    /// #3374: the reason the listener hands over decides the grace, so CORE_ABSENCE changed to any other reason here exits only at 30 s.
    @Test
    void coreAbsenceEvent_withWorkThatNeverEnds_exitsAtTheShortGrace() {
        var fixture = new Fixture();
        var collector = Mockito.mock(ClusterSyncCollector.class);
        var drain = fixture.quorumLossDrain(Mockito.mock(QuorumLossDetector.class), collector);
        var pingObserver = ArgumentCaptor.forClass(Runnable.class);

        fixture.infrastructure.inFlightTrackerForDrain().enter();
        Mockito.verify(collector).setCorePingObserver(pingObserver.capture());
        pingObserver.getValue().run();

        await().atMost(12, TimeUnit.SECONDS).untilAsserted(() -> assertThat(fixture.exits.get()).isEqualTo(1));
        drain.coreAbsenceDetector().stop();
    }

    /// A `core_absence` above `split_timeout`: the worker's quorum-loss drain starts first, and the fence then ends it early.
    @Test
    void coreAbsenceEvent_afterAQuorumLossDrainStarted_endsItAtTheShortGrace() {
        var fixture = new Fixture();
        var detector = Mockito.mock(QuorumLossDetector.class);
        var collector = Mockito.mock(ClusterSyncCollector.class);
        var drain = fixture.quorumLossDrain(detector, collector);

        fixture.infrastructure.inFlightTrackerForDrain().enter();
        captured(detector).accept(new QuorumLossIntent(0L, 1, 2));
        assertFenceEndsTheRunningDrain(fixture, collector);
        drain.coreAbsenceDetector().stop();
    }

    @Test
    void coreAbsenceEvent_afterACommandedDrainStarted_endsItAtTheShortGrace() {
        var fixture = new Fixture();
        var collector = Mockito.mock(ClusterSyncCollector.class);
        var drain = fixture.quorumLossDrain(Mockito.mock(QuorumLossDetector.class), collector);
        var command = ArgumentCaptor.forClass(Runnable.class);

        fixture.infrastructure.inFlightTrackerForDrain().enter();
        Mockito.verify(collector).setDrainCommandHandler(command.capture());
        command.getValue().run();
        assertFenceEndsTheRunningDrain(fixture, collector);
        drain.coreAbsenceDetector().stop();
    }

    private static void assertFenceEndsTheRunningDrain(Fixture fixture, ClusterSyncCollector collector) {
        var pingObserver = ArgumentCaptor.forClass(Runnable.class);

        assertThat(fixture.infrastructure.drainProcedure().state()).isEqualTo(DrainProcedure.DrainState.DRAINING);
        assertThat(fixture.infrastructure.drainProcedure().isCoreAbsenceDrain()).isFalse();
        Mockito.verify(collector).setCorePingObserver(pingObserver.capture());
        pingObserver.getValue().run();
        await().atMost(12, TimeUnit.SECONDS).untilAsserted(() -> assertThat(fixture.exits.get()).isEqualTo(1));
    }

    @Test
    void quorumLossIntent_withWorkThatNeverEnds_isStillDrainingPastTheShortGrace() {
        var fixture = new Fixture();
        var detector = Mockito.mock(QuorumLossDetector.class);
        var drain = fixture.quorumLossDrain(detector, Mockito.mock(ClusterSyncCollector.class));

        fixture.infrastructure.inFlightTrackerForDrain().enter();
        captured(detector).accept(new QuorumLossIntent(0L, 1, 2));
        Pause.pause(Duration.ofSeconds(8));

        assertThat(fixture.infrastructure.drainProcedure().state()).isEqualTo(DrainProcedure.DrainState.DRAINING);
        assertThat(fixture.exits.get()).isZero();
        drain.coreAbsenceDetector().stop();
    }

    /// The core tier has its own quorum-loss fence: the suppressor `DrainAssembly` sets is all that keeps a silent core out of the 5 s exit.
    @Test
    void coreSilence_onACoreNode_neitherFencesNorDrains() {
        var fixture = new Fixture(coreConfig());
        var collector = Mockito.mock(ClusterSyncCollector.class);
        var drain = fixture.quorumLossDrain(Mockito.mock(QuorumLossDetector.class), collector);
        var pingObserver = ArgumentCaptor.forClass(Runnable.class);

        Mockito.verify(collector).setCorePingObserver(pingObserver.capture());
        pingObserver.getValue().run();
        Pause.pause(Duration.ofSeconds(2));

        assertThat(drain.coreAbsenceDetector().isFenced()).isFalse();
        assertThat(fixture.infrastructure.drainProcedure().state()).isEqualTo(DrainProcedure.DrainState.INACTIVE);
        drain.coreAbsenceDetector().stop();
    }

    /// The DHT leg of an ordinary commanded drain ends 1 s of halt slack and the 10 s movement reserve before the 30 s grace.
    @Test
    void commandedDrain_theDhtPushKeepsTheMovementReserve() {
        assertThat(dhtMillisLeft(new Fixture(), false)).isBetween(15_000L, 19_000L);
    }

    /// The movement leg waits for a core this worker has lost, so the time that is left goes to the reachable peers.
    @Test
    void commandedDrain_thenCoreAbsence_theDhtPushGetsTheTimeThatIsLeft() {
        assertThat(dhtMillisLeft(new Fixture(), true)).isBetween(1_000L, 4_000L);
    }

    /// Commands the drain with a request in flight, loses the core if asked, ends the request; the milliseconds the DHT push then has.
    private static long dhtMillisLeft(Fixture fixture, boolean coreAbsent) {
        var collector = Mockito.mock(ClusterSyncCollector.class);
        var drain = fixture.quorumLossDrain(Mockito.mock(QuorumLossDetector.class), collector);
        var command = ArgumentCaptor.forClass(Runnable.class);
        var window = ArgumentCaptor.forClass(DepartureWindow.class);

        fixture.infrastructure.inFlightTrackerForDrain().enter();
        Mockito.verify(collector).setDrainCommandHandler(command.capture());
        command.getValue().run();
        if (coreAbsent) {
            loseTheCore(fixture, collector);
        }

        fixture.infrastructure.inFlightTrackerForDrain().exit();
        Mockito.verify(fixture.rebalancer, Mockito.timeout(5000)).pushOnDeparture(window.capture(), any(), any(), any());
        drain.coreAbsenceDetector().stop();

        return TimeUnit.NANOSECONDS.toMillis(window.getValue().deadlineNanos() - Time.nanos());
    }

    /// The fence flag is raised before the listener runs, so the drain's own answer is what shows that the core absence arrived.
    private static void loseTheCore(Fixture fixture, ClusterSyncCollector collector) {
        var pingObserver = ArgumentCaptor.forClass(Runnable.class);

        Mockito.verify(collector).setCorePingObserver(pingObserver.capture());
        pingObserver.getValue().run();
        await().atMost(5, TimeUnit.SECONDS).until(() -> fixture.infrastructure.drainProcedure().isCoreAbsenceDrain());
    }

    /// No worker section, and a core role in the topology: what `configuredWorker` answers `false` for.
    private static AetherNodeConfig coreConfig() {
        var config = Fixture.config();
        var topology = Mockito.mock(TopologyConfig.class);
        var self = NodeInfo.nodeInfo(SELF, NodeAddress.nodeAddress("localhost", 5000).unwrap(), Map.of(NodeInfo.LABEL_ROLE, "core"));

        when(topology.coreNodes()).thenReturn(List.of(self));
        when(config.workerConfig()).thenReturn(Option.none());
        when(config.topology()).thenReturn(topology);

        return config;
    }

    @Test
    void movementDrain_throughTheCommunityCoordinator_startsTheDhtPush() {
        var fixture = new Fixture();
        var communityDrain = fixture.infrastructure.communityDrain();

        communityDrain.onRequest(new CommunityPlacementMessage.DrainRequested(CORE, OPERATION_ID));

        Mockito.verify(fixture.rebalancer, Mockito.timeout(5000)).pushOnDeparture(any(), any(), any(), any());
    }

    @SuppressWarnings("unchecked")
    private static Consumer<QuorumLossIntent> captured(QuorumLossDetector detector) {
        var listener = (ArgumentCaptor<Consumer<QuorumLossIntent>>) (ArgumentCaptor<?>) ArgumentCaptor.forClass(Consumer.class);

        Mockito.verify(detector).setQuorumLossListener(listener.capture());

        return listener.getValue();
    }

    /// The production `drainInfrastructure` over a mocked rebalancer, with the store answering the leader and this node's placement operation.
    private static final class Fixture {
        final NodeReportedStateHolder holder = NodeReportedStateHolder.nodeReportedStateHolder(() -> true);
        final AtomicInteger exits = new AtomicInteger();
        final DHTRebalancer rebalancer = Mockito.mock(DHTRebalancer.class);
        final AetherNodeConfig config;
        final KVStore<AetherKey, AetherValue> kvStore = kvStore();
        final WorkerNode<KVCommand<AetherKey>> clusterNode = clusterNode();
        final ClusterSyncPongSignalFan pongFan = Mockito.mock(ClusterSyncPongSignalFan.class);
        final DrainAssembly.Infrastructure infrastructure;

        Fixture() {
            this(config());
        }

        Fixture(AetherNodeConfig config) {
            this.config = config;
            when(rebalancer.pushOnDeparture(any(), any(), any(), any())).thenReturn(Promise.<DeparturePushReport>promise());
            infrastructure = DrainAssembly.drainInfrastructure(infrastructureInputs());
        }

        DrainAssembly.QuorumLossDrain quorumLossDrain(QuorumLossDetector detector, ClusterSyncCollector collector) {
            return DrainAssembly.quorumLossDrain(new DrainAssembly.QuorumLossInputs(config,
                                                                                    clusterNode,
                                                                                    Mockito.mock(LeaderReconciler.class),
                                                                                    detector,
                                                                                    Mockito.mock(MembershipFsm.class),
                                                                                    Mockito.mock(CoreSwimHealthDetector.class),
                                                                                    () -> false,
                                                                                    collector,
                                                                                    holder,
                                                                                    infrastructure.drainProcedure(),
                                                                                    Mockito.mock(AlertManager.class),
                                                                                    Mockito.mock(DrainCommandRegistry.class),
                                                                                    Mockito.mock(DrainLedgerWriter.class),
                                                                                    OperatorWarningSink.logOnly(),
                                                                                    kvStore,
                                                                                    Mockito.mock(SliceRowSource.class),
                                                                                    pongFan,
                                                                                    ServingGate.servingGate(SELF)));
        }

        void assertExitedAndSettled() {
            await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertThat(exits.get()).isEqualTo(1));
            await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertThat(holder.current()).isEqualTo(NodeReportedState.SETTLED));
        }

        void assertNoDhtPush() {
            Mockito.verify(rebalancer, Mockito.never()).pushOnDeparture(any(), any(), any(), any());
        }

        @SuppressWarnings("unchecked")
        private DrainAssembly.InfrastructureInputs infrastructureInputs() {
            return new DrainAssembly.InfrastructureInputs(config,
                                                          kvStore,
                                                          clusterNode,
                                                          Mockito.mock(InvocationHandler.class),
                                                          new AtomicReference<BooleanSupplier>(() -> true),
                                                          new AtomicReference<Predicate<NodeId>>(_ -> false),
                                                          Mockito.mock(ClusterSyncCollector.class),
                                                          rebalancer,
                                                          Mockito.mock(DHTTopologyListener.class),
                                                          holder,
                                                          Map.of(),
                                                          exits::incrementAndGet,
                                                          ServingGate.servingGate(SELF));
        }

        /// A worker node (the core-absence fence is armed only for one) whose core-absence window is short enough to elapse in a test.
        private static AetherNodeConfig config() {
            var config = Mockito.mock(AetherNodeConfig.class);
            var timeouts = Mockito.mock(TimeoutsConfig.class);
            var cluster = Mockito.mock(TimeoutsConfig.ClusterTimeouts.class);

            when(cluster.coreAbsence()).thenReturn(timeSpan(150).millis());
            when(cluster.pingInterval()).thenReturn(timeSpan(50).millis());
            when(timeouts.cluster()).thenReturn(cluster);
            when(config.self()).thenReturn(SELF);
            when(config.timeouts()).thenReturn(timeouts);
            when(config.workerConfig()).thenReturn(Option.some(Mockito.mock(WorkerConfig.class)));
            return config;
        }

        @SuppressWarnings("unchecked")
        private static KVStore<AetherKey, AetherValue> kvStore() {
            var store = (KVStore<AetherKey, AetherValue>) Mockito.mock(KVStore.class);

            when(store.getTyped(any(), eq(LeaderValue.class))).thenReturn(Option.some(new LeaderValue(CORE, 7)));
            when(store.getTyped(any(), eq(ActivationDirectiveValue.class))).thenReturn(Option.some(new ActivationDirectiveValue("worker",
                                                                                                                                 "community",
                                                                                                                                 "")));
            when(store.getTyped(any(), eq(CommunityPlacementOperationValue.class))).thenReturn(Option.some(operation()));
            return store;
        }

        @SuppressWarnings("unchecked")
        private static WorkerNode<KVCommand<AetherKey>> clusterNode() {
            var node = (WorkerNode<KVCommand<AetherKey>>) Mockito.mock(WorkerNode.class);

            when(node.network()).thenReturn(Mockito.mock(ClusterNetwork.class));
            return node;
        }

        private static CommunityPlacementOperationValue operation() {
            return new CommunityPlacementOperationValue(OPERATION_ID,
                                                        "community",
                                                        new NodeId("replacement"),
                                                        "west",
                                                        Option.none(),
                                                        "binding",
                                                        Option.some(SELF),
                                                        "east",
                                                        PlacementOperationPhase.DRAIN_REQUESTED,
                                                        new LeaderValue(CORE, 7),
                                                        1,
                                                        1,
                                                        "");
        }
    }
}
