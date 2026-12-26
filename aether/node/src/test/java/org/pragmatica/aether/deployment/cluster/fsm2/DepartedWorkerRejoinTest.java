// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import org.pragmatica.aether.config.TimeoutsConfig;
import org.pragmatica.aether.controller.ControlLoop;
import org.pragmatica.aether.deployment.membership.fsm.MemberDescriptor;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.deployment.membership.fsm.WorkerJoinDecision;
import org.pragmatica.aether.metrics.ClusterSyncCollector;
import org.pragmatica.aether.metrics.NodeReportedState;
import org.pragmatica.aether.metrics.NodeReportedStateHolder;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.AetherNodeConfig;
import org.pragmatica.aether.node.DhtReplicationSettlement;
import org.pragmatica.aether.node.DhtWriterStaleWatch;
import org.pragmatica.aether.node.ObservedIncarnation;
import org.pragmatica.aether.node.assembly.WorkerHierarchyAssembly;
import org.pragmatica.aether.node.assembly.WorkerHierarchyAssembly.WorkerMetadataInputs;
import org.pragmatica.aether.node.health.CoreSwimHealthDetector;
import org.pragmatica.aether.node.health.DepartedWorkerGate;
import org.pragmatica.aether.node.health.WorkerEndpointDirectory;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.CapacityReservationKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityReservationPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityReservationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureCause;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureState;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.aether.worker.governor.GovernorAnnouncer;
import org.pragmatica.aether.worker.health.CommunityMemberDirectory;
import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPing;
import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPong;
import org.pragmatica.cluster.node.ForwardingClusterNode;
import org.pragmatica.cluster.node.SwitchableClusterNode;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderManager;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.dht.DHTNode;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.messaging.Message;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.serialization.SliceCodec;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;


/// #4678 (C-4678-J3 am3): a new process under the id of a departed worker, whose token the leader does not know, is not admitted during the hold,
/// and its join is not kept across the hold's end. The leader's admission probe joins it then: the real cluster FSM and store, the real probe as
/// `WorkerHierarchyAssembly.workerMetadata` wires it, the real membership and the real ping and pong handling of both processes.
/// Scope: the re-join holds for an id the leader's membership does not hold Dead (here it never knew the worker) and whose capacity reservation
/// is still held. An id it holds Dead is never admitted again, also after the hold: the new process needs a new id.
/// Not covered: the boot-token check of the transport and of SWIM, which does not run here; what releases a capacity reservation (the
/// capacity lifecycle does not run here); the tests check that nothing in this path does.
class DepartedWorkerRejoinTest {
    private static final String COMMUNITY = "c1";
    private static final long STEP_MS = 100L;
    private static final long PROCESS_START_MS = 5_000L;

    private static final long HOLD_MS = TimeoutsConfig.ClusterTimeouts.clusterTimeouts().workerStopBound().millis();

    private static final long PING_MS = TimeoutsConfig.ClusterTimeouts.clusterTimeouts().pingInterval().millis();

    /// The probe ticks half an interval off the FSM's own seconds, so the state between the hold's end and the next probe is seen.
    private static final long PING_PHASE_MS = PING_MS / 2;
    private static final long GIVE_UP_MS = HOLD_MS + 20_000L;
    private static final long NEW_PROCESS_TOKEN = 0x4678L;
    private static final long OLD_PROCESS_TOKEN = 0x1111L;
    /// Healthy evidence enough to pass the membership's up hysteresis.
    private static final int ADMISSION_EVIDENCE = 5;
    private static final long NEVER = -1L;
    private static final Set<Class<?>> STORE_NOTIFICATIONS = Set.of(ValuePut.class, ValueRemove.class);

    private static final CapacityReservationValue RESERVATION = new CapacityReservationValue("hetzner",
                                                                                             "binding",
                                                                                             "worker",
                                                                                             CapacityReservationPhase.OBSERVED);

    private final NodeId restarted = node("worker-1");
    private final NodeId survivor = node("worker-2");
    private final ActivationDirectiveKey directive = new ActivationDirectiveKey(restarted);
    private final CapacityReservationKey reservation = new CapacityReservationKey(restarted);
    private final ClusterNetwork network = network();

    private final ClusterSyncCollector leader = ClusterSyncCollector.clusterSyncCollector(FsmHarness.SELF, network);

    private final MembershipFsm membership = MembershipFsm.membershipFsm();
    private final List<Runnable> pingTasks = new ArrayList<>();
    private Option<ClusterSyncCollector> newProcess = Option.none();
    private long nowMs;
    private final MbWorld w = world();

    // Red when: nothing joins a new process of a departed worker's id after the hold (the pending join is dropped there), or its reservation is
    // released on the way, which would also end the probe's authorization (#4678).
    @Test
    void newProcessOfADepartedWorker_isAdmittedByTheProbe_withinOnePingIntervalOfTheHoldsEnd() {
        runTo(PROCESS_START_MS);
        startNewProcess();
        w.h.deliver(new ClusterInput.WorkerJoin(restarted, Admission.UNKNOWN));
        var releasedAt = runUntil(() -> w.recordOf(restarted)
                                         .isEmpty());

        assertThat(releasedAt).as("the record stands for the whole hold, then goes")
                  .isBetween(HOLD_MS, HOLD_MS + PING_MS);
        assertThat(w.present(directive)).as("the join from the hold is not kept: nothing directs the process yet")
                  .isFalse();
        assertThat(w.stored(reservation)).as("the capacity reservation at the hold's end")
                  .isEqualTo(Option.some(RESERVATION));
        var admittedAt = runUntil(() -> w.present(directive) && w.counts(restarted));

        assertThat(admittedAt).as("admitted again; the hold ended at %d ms", releasedAt)
                  .isBetween(releasedAt, releasedAt + PING_MS);
        assertThat(w.recordOf(restarted).map(NodeDepartureValue::state)).as("and not departed")
                  .isNotEqualTo(Option.some(DepartureState.DEPARTED));
        assertThat(w.stored(reservation)).as("the capacity reservation after the re-join")
                  .isEqualTo(Option.some(RESERVATION));
    }

    // Red when: a new process under an id the leader's own membership holds Dead is admitted again, during the hold or after it (#4678).
    @Test
    void newProcessUnderAnIdTheLeaderHoldsDead_isNotAdmitted_alsoAfterTheHold() {
        declareDead();
        runTo(PROCESS_START_MS);
        startNewProcess();
        w.h.deliver(new ClusterInput.WorkerJoin(restarted, Admission.UNKNOWN));
        var releasedAt = runUntil(() -> w.recordOf(restarted)
                                         .isEmpty());

        assertThat(releasedAt).as("the record stands for the whole hold, then goes")
                  .isBetween(HOLD_MS, HOLD_MS + PING_MS);
        var refusedAtTheHoldsEnd = membership.refusedProcessEvidenceCount();
        var admittedAt = runUntil(() -> w.present(directive) || w.counts(restarted));

        assertThat(admittedAt).as("never admitted; the hold ended at %d ms, watched until %d ms", releasedAt, GIVE_UP_MS)
                  .isEqualTo(NEVER);
        assertThat(membership.refusedProcessEvidenceCount()).as("control: the process answered the probe after the hold and was refused")
                  .isGreaterThan(refusedAtTheHoldsEnd);
        assertThat(membership.memberStates()).as("the id stays Dead").containsEntry(restarted, "Dead");
        assertThat(w.stored(reservation)).as("control: the capacity reservation is still held, so it is not what keeps the process out")
                  .isEqualTo(Option.some(RESERVATION));
    }

    /// The leader's membership knew the worker, then took the departure: the member is Dead before the new process starts.
    private void declareDead() {
        var info = workerInfo();

        membership.onMemberDescriptor(info);
        for (var i = 0; i < ADMISSION_EVIDENCE; i++) {
            membership.onWorkerAdmissionHealthy(restarted, OLD_PROCESS_TOKEN, MemberDescriptor.fromNodeInfo(info));
        }

        assertThat(membership.countedMembers()).as("control: the worker was a counted member").contains(restarted);
        membership.onSwimDeparted(restarted, 1L);
        assertThat(membership.memberStates()).as("control: the worker is Dead").containsEntry(restarted, "Dead");
    }

    private long runUntil(BooleanSupplier reached) {
        while (!reached.getAsBoolean()) {
            if (nowMs >= GIVE_UP_MS) {
                return NEVER;
            }

            step();
        }

        return nowMs;
    }

    private void runTo(long targetMs) {
        while (nowMs < targetMs) {
            step();
        }
    }

    private void step() {
        w.h.advance(STEP_MS);
        nowMs += STEP_MS;
        if (nowMs % PING_MS == PING_PHASE_MS) {
            pingTasks.forEach(Runnable::run);
        }
    }

    // -- the leader ----------------------------------------------------------------------------------------------------------
    private MbWorld world() {
        var world = MbWorld.worldWithFloor(1, CORE_1)
                           .workersUnadmitted(COMMUNITY,
                                              5,
                                              Set.of(restarted, survivor),
                                              restarted,
                                              survivor)
                           .record(restarted,
                                   DepartureState.DEPARTED,
                                   1L,
                                   MbWorld.tokenOf(restarted),
                                   DepartureCause.WORKER_LEAVE);

        world.admit(survivor, MbWorld.tokenOf(survivor));
        world.h.seedQuietly(reservation, RESERVATION);
        leader.setDepartedWorkers(DepartedWorkerGate.departedWorkerGate(world::recordOf, _ -> false));
        assemble(world);

        return world.activate()
                    .announce(COMMUNITY, survivor, survivor);
    }

    /// The production assembly, with its ping-interval ticks kept for [#step] instead of the shared scheduler.
    private void assemble(MbWorld world) {
        var entries = new ArrayList<MessageRouter.Entry<?>>();

        try (var scheduler = Mockito.mockStatic(SharedScheduler.class)) {
            scheduler.when(() -> SharedScheduler.scheduleAtFixedRate(any(Runnable.class),
                                                                     any(TimeSpan.class)))
                     .thenAnswer(call -> scheduled(call.getArgument(0),
                                                   call.getArgument(1)));
            WorkerHierarchyAssembly.workerMetadata(inputs(world, entries));
        }

        assertThat(pingTasks).as("control: the assembly schedules ticks at the ping interval").isNotEmpty();
        entries.forEach(entry -> followStore(world, entry));
    }

    /// The entries that follow the store's own notifications, among them the community directory's.
    private static <T extends Message> void followStore(MbWorld world, MessageRouter.Entry<T> entry) {
        entry.entries()
             .filter(route -> STORE_NOTIFICATIONS.contains(route.first()))
             .forEach(route -> world.h.router.addRoute(route.first(),
                                                       route.last()));
    }

    private ScheduledFuture<?> scheduled(Runnable task, TimeSpan interval) {
        if (interval.millis() == PING_MS) {
            pingTasks.add(task);
        }

        return mock(ScheduledFuture.class);
    }

    @SuppressWarnings("unchecked")
    private WorkerMetadataInputs inputs(MbWorld world, ArrayList<MessageRouter.Entry<?>> entries) {
        return new WorkerMetadataInputs(config(),
                                        world.h.store,
                                        clusterNode(),
                                        mock(SliceCodec.class),
                                        mock(DHTNode.class),
                                        new AetherNode.EpochSources(ObservedIncarnation.observedIncarnation(1L),
                                                                    new AtomicLong(),
                                                                    () -> Epoch.ZERO,
                                                                    () -> Epoch.ZERO),
                                        mock(HlcClock.class),
                                        1L,
                                        new AtomicReference<DHTConfig>(),
                                        mock(SwitchableClusterNode.class),
                                        mock(DhtReplicationSettlement.class),
                                        mock(DhtWriterStaleWatch.class),
                                        mock(ForwardingClusterNode.class),
                                        new AtomicReference<Supplier<Set<NodeId>>>(),
                                        this::joined,
                                        _ -> Promise.unitPromise(),
                                        leader,
                                        new AtomicReference<BooleanSupplier>(),
                                        mock(NodeReportedStateHolder.class),
                                        () -> Epoch.ZERO,
                                        world.h.aggregator,
                                        mock(ControlLoop.class),
                                        () -> {},
                                        mock(WorkerEndpointDirectory.class),
                                        new AtomicReference<GovernorAnnouncer>(),
                                        CommunityMemberDirectory.communityMemberDirectory(),
                                        entries,
                                        mock(CoreSwimHealthDetector.class),
                                        membership,
                                        Supplier::get);
    }

    /// The probe's join, as `MembershipInputs.onWorkerJoin` delivers it.
    private void joined(WorkerJoinDecision decision) {
        w.h.deliver(new ClusterInput.WorkerJoin(decision.nodeId(),
                                                w.admissionOf(decision.nodeId())));
    }

    private static AetherNodeConfig config() {
        var config = mock(AetherNodeConfig.class);
        var topology = mock(TopologyConfig.class);

        when(topology.coreNodes()).thenReturn(List.of());
        when(config.self()).thenReturn(FsmHarness.SELF);
        when(config.topology()).thenReturn(topology);
        when(config.timeouts()).thenReturn(TimeoutsConfig.timeoutsConfig());
        when(config.workerConfig()).thenReturn(Option.none());
        when(config.environment()).thenReturn(Option.none());

        return config;
    }

    @SuppressWarnings("unchecked")
    private RabiaNode<KVCommand<AetherKey>> clusterNode() {
        var leadership = mock(LeaderManager.class);
        var clusterNode = (RabiaNode<KVCommand<AetherKey>>) mock(RabiaNode.class);

        when(leadership.isLeader()).thenReturn(true);
        when(clusterNode.leaderManager()).thenReturn(leadership);
        when(clusterNode.isActive()).thenReturn(true);
        when(clusterNode.self()).thenReturn(FsmHarness.SELF);
        when(clusterNode.network()).thenReturn(network);

        return clusterNode;
    }

    // -- the new process and the network ---------------------------------------------------------------------------------------
    private void startNewProcess() {
        var process = ClusterSyncCollector.clusterSyncCollector(restarted, network);

        process.setMembershipIncarnationSupplier(() -> NEW_PROCESS_TOKEN);
        process.setNodeReportedStateSupplier(() -> NodeReportedState.READY);
        newProcess = Option.some(process);
        membership.onMemberDescriptor(workerInfo());
    }

    private NodeInfo workerInfo() {
        return NodeInfo.nodeInfo(restarted,
                                 NodeAddress.nodeAddress("localhost", 7001).unwrap(),
                                 Map.of(NodeInfo.LABEL_ROLE, "worker"));
    }

    /// A send reaches the addressed process before it returns; the survivor and a process not started yet answer nothing.
    private ClusterNetwork network() {
        var created = mock(ClusterNetwork.class);

        when(created.connectedPeers()).thenReturn(Set.of(restarted));
        when(created.send(any(), any())).thenAnswer(call -> deliver(call.getArgument(0), call.getArgument(1)));

        return created;
    }

    private Promise<WriteOutcome> deliver(NodeId peer, Object message) {
        receiver(peer).onPresent(collector -> receive(collector, message));

        return Promise.success(new WriteOutcome.Sent(peer));
    }

    private Option<ClusterSyncCollector> receiver(NodeId peer) {
        return FsmHarness.SELF.equals(peer)
               ? Option.some(leader)
               : newProcess.filter(_ -> restarted.equals(peer));
    }

    private static void receive(ClusterSyncCollector collector, Object message) {
        switch (message) {
            case ClusterSyncPing ping -> collector.onClusterSyncPing(ping);
            case ClusterSyncPong pong -> collector.onClusterSyncPong(pong);
            default -> {}
        }
    }
}
