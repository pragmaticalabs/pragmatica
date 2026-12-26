// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.aether.api.AlertManager;
import org.pragmatica.aether.api.ManagementServer;
import org.pragmatica.aether.config.TimeoutsConfig.ClusterTimeouts;
import org.pragmatica.aether.config.WorkerConfig;
import org.pragmatica.aether.deployment.cluster.DrainReason;
import org.pragmatica.aether.deployment.drain.InFlightRequestTracker;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.deployment.membership.ntt.DrainProcedure;
import org.pragmatica.aether.deployment.membership.ntt.PresenceSampler;
import org.pragmatica.aether.deployment.membership.ntt.QuorumLossDetector;
import org.pragmatica.aether.metrics.ClusterSyncCollector;
import org.pragmatica.aether.metrics.ClusterSyncScheduler;
import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.aether.metrics.NodeReportedState;
import org.pragmatica.aether.metrics.fsm.ClusterSyncContext;
import org.pragmatica.aether.metrics.fsm.ClusterSyncState;
import org.pragmatica.aether.metrics.observation.PeerObservationStore;
import org.pragmatica.aether.node.AetherNodeConfig;
import org.pragmatica.aether.node.CoreAdmission;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeDepartureKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureCause;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureState;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ProcessIncarnation;
import org.pragmatica.aether.stream.replication.ReplicaSetController;
import org.pragmatica.aether.worker.health.WorkerAdmission;
import org.pragmatica.aether.worker.isolation.CoreAbsenceDetector;
import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPing;
import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPong;
import org.pragmatica.cluster.node.WorkerNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.leader.LeaderManager;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.statemachine.Fsm;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mockito;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// #4678: a departed worker that still reaches a core loses its instances after `core_absence`, because that core falls silent. A real worker
/// collector and a real core collector talk over an in-memory network; the core's gate is the one `MembershipAssembly.membershipJournal` wires,
/// the worker's fence is a real [CoreAbsenceDetector], and time moves only when a test ticks it.
class DepartedWorkerFenceTest {
    private static final NodeId CORE = new NodeId("core-1");
    private static final NodeId OTHER_CORE = new NodeId("core-2");
    private static final NodeId WORKER = new NodeId("worker-1");
    private static final TimeSpan TICK = timeSpan(1).seconds();
    private static final int CORE_ABSENCE_TICKS = 10;
    /// `core_absence`, plus the ping that was the last contact, plus the tick that evaluates the window.
    private static final int FENCE_BOUND_TICKS = CORE_ABSENCE_TICKS + 2;
    /// Real time: `DrainProcedure` runs its timer on the shared scheduler.
    private static final TimeSpan DRAIN_GRACE = timeSpan(300).millis();
    private static final Epoch EPOCH = Epoch.epoch(0L, 1, 0);

    private final AtomicLong nanos = new AtomicLong();
    private final List<Runnable> timers = new ArrayList<>();
    private final Map<AetherKey, AetherValue> store = new HashMap<>();
    private final MembershipFsm membershipFsm = MembershipFsm.membershipFsm();
    private final ClusterNetwork coreNetwork = network(WORKER);
    private final ClusterSyncCollector core = ClusterSyncCollector.clusterSyncCollector(CORE, coreNetwork);
    private final ClusterSyncContext corePings = context(CORE, coreNetwork, core);

    private final AtomicReference<NodeReportedState> workerState = new AtomicReference<>(NodeReportedState.READY);
    private final AtomicInteger pingsToWorker = new AtomicInteger();
    private final AtomicReference<String> lastReport = new AtomicReference<>("");

    private WorkerSide worker;

    private record WorkerSide(ClusterSyncCollector collector, ClusterSyncContext pings, CoreAbsenceDetector fence, AtomicInteger fences) {}

    @BeforeEach
    void setUp() {
        MembershipAssembly.membershipJournal(journalInputs(core, Option.none()));
        worker = startWorker();
    }

    @Test
    void admittedWorker_isNeverFenced_whileOneCoreAnswers() {
        ticks(3 * FENCE_BOUND_TICKS);
        assertThat(worker.fence().isArmed()).isTrue();
        assertThat(worker.fences()).hasValue(0);
    }

    @ParameterizedTest
    @EnumSource(value = DepartureCause.class, names = {"NODE_REMOVED", "WORKER_LEAVE", "STALE"})
    void departedWorker_isFencedWithinTheBound_whileOneCoreIsReachable(DepartureCause cause) {
        ticks(5);
        depart(WORKER, cause);
        ticks(FENCE_BOUND_TICKS);
        assertThat(worker.fences()).hasValue(1);
    }

    /// The leader removes the record after the hold of `workerStopBound` (`DepartureHoldTest`), and from then on the core pings the worker again:
    /// its fence has fired by then.
    @ParameterizedTest
    @EnumSource(value = DepartureCause.class, names = {"WORKER_LEAVE", "STALE"})
    void departedWorker_isFenced_beforeItsRecordIsRemoved(DepartureCause cause) {
        ticks(5);
        depart(WORKER, cause);
        ticks((int) (ClusterTimeouts.clusterTimeouts().workerStopBound().millis() / TICK.millis()));
        store.remove(new NodeDepartureKey(WORKER));
        assertThat(core.isDepartedWorker(WORKER)).as("control: the core is in contact again").isFalse();
        ticks(FENCE_BOUND_TICKS);
        assertThat(worker.fences()).hasValue(1);
    }

    @Test
    void staleWorker_isFencedWithinTheBound_whileTheCoreProbesItEveryTick() {
        ticks(5);
        depart(WORKER, DepartureCause.STALE);
        for (var tick = 0; tick < FENCE_BOUND_TICKS; tick++) {
            probe(WORKER);
            tick();
        }

        assertThat(worker.fences()).hasValue(1);
    }

    @Test
    void staleWorker_isPingedAndAnsweredAgain_onceItsProbeAnswerAdmittedIt() {
        depart(WORKER, DepartureCause.STALE);
        worker = startWorker();
        var admission = WorkerAdmission.workerAdmission(WORKER::equals,
                                                        this::probe,
                                                        (peer, _) -> admit(peer),
                                                        nanos::get,
                                                        timeSpan(30).seconds(),
                                                        1);

        core.addPongListener(pong -> admission.recordPong(pong.sender(), pong.lifecycleState(), pong.incarnation(), pong.observation()));
        ticks(3);
        assertThat(worker.fence().isArmed()).as("control: no contact before the admission").isFalse();
        admission.request(WORKER);
        ticks(3 * FENCE_BOUND_TICKS);
        assertThat(worker.fence().isArmed()).as("the core is in contact again").isTrue();
        assertThat(worker.fences()).hasValue(0);
    }

    /// The refill counts on the fence, so a worker that was not recorded as an acknowledged drainer gets no ping after its record, also when its
    /// last report was `DRAINING`: its own drain timer may end later than the fence.
    @ParameterizedTest
    @EnumSource(value = DepartureCause.class, names = {"NODE_REMOVED", "WORKER_LEAVE", "STALE"})
    void departedWorkerThatWasDraining_getsNoPing_andIsFencedWithinTheBound(DepartureCause cause) {
        workerState.set(NodeReportedState.DRAINING);
        ticks(5);
        assertThat(lastReport).as("control: the core got the drain report").hasValue(NodeReportedState.DRAINING.name());
        assertThat(pingsToWorker).as("control: pinged before its record").hasPositiveValue();
        depart(WORKER, cause);
        pingsToWorker.set(0);
        ticks(FENCE_BOUND_TICKS);
        assertThat(pingsToWorker).hasValue(0);
        assertThat(worker.fences()).hasValue(1);
    }

    /// #4715: the leader learns the end of an acknowledged drain only from an answer to its ping.
    /// The gate lets the ping through; a worker that is no longer a drain target is not pinged by the assembled node, and
    /// the leader then waits for the drain bound.
    @Test
    void acknowledgedDrain_isPingedUntilItAnsweredSettled() {
        workerState.set(NodeReportedState.DRAINING);
        ticks(5);
        depart(WORKER, DepartureCause.SELF_SHUTDOWN);
        pingsToWorker.set(0);
        ticks(FENCE_BOUND_TICKS);
        assertThat(pingsToWorker).hasValue(FENCE_BOUND_TICKS);
        assertThat(core.reportedSettled(WORKER)).as("still draining").isFalse();
        workerState.set(NodeReportedState.SETTLED);
        tick();
        assertThat(core.reportedSettled(WORKER)).isTrue();
        assertThat(worker.fences()).hasValue(0);
    }

    /// The drain of 30 s with the death recorded at 15 s: the fence must not cut the acknowledged drain short.
    @Test
    void acknowledgedDrain_isNotFenced_whileTheWorkerFinishesIt() {
        ticks(15);
        depart(WORKER, DepartureCause.SELF_SHUTDOWN);
        ticks(15);
        assertThat(worker.fences()).hasValue(0);
    }

    /// The core keeps answering an acknowledged drainer, so only the drain's own timer can end it: work that never finishes does not keep the
    /// worker alive.
    @Test
    void acknowledgedDrain_exitsAtItsOwnEnd_whileTheCoreKeepsAnswering() {
        var exits = new AtomicInteger();
        var tracker = InFlightRequestTracker.inFlightRequestTracker();

        tracker.enter();
        ticks(5);
        DrainProcedure.drainProcedure(tracker, () -> {}, exits::incrementAndGet, DRAIN_GRACE).initiate(DrainReason.COMMANDED);
        depart(WORKER, DepartureCause.SELF_SHUTDOWN);
        ticks(FENCE_BOUND_TICKS);
        await().atMost(10, TimeUnit.SECONDS)
               .until(() -> exitedAfterTick(exits));
        assertThat(worker.fence().isArmed()).as("control: the core was in contact").isTrue();
        assertThat(worker.fences()).hasValue(0);
    }

    private boolean exitedAfterTick(AtomicInteger exits) {
        tick();

        return exits.get() == 1;
    }

    @Test
    void membershipJournal_gatesDepartedWorkersButNoCore() {
        depart(WORKER, DepartureCause.NODE_REMOVED);
        depart(OTHER_CORE, DepartureCause.NODE_REMOVED);
        assertThat(core.isDepartedWorker(WORKER)).isTrue();
        assertThat(core.isDepartedWorker(OTHER_CORE)).isFalse();
        membershipFsm.onSwimDeparted(OTHER_CORE, 2L);
        assertThat(membershipFsm.memberStates()).as("control: the core is dead").containsEntry(OTHER_CORE, "Dead");
        assertThat(core.isDepartedWorker(OTHER_CORE)).as("a dead core is still a core").isFalse();
    }

    @Test
    void membershipJournal_gatesNobodyOnAWorkerNode() {
        var governor = ClusterSyncCollector.clusterSyncCollector(CORE, coreNetwork);

        MembershipAssembly.membershipJournal(journalInputs(governor, Option.some(Mockito.mock(WorkerConfig.class))));
        depart(WORKER, DepartureCause.NODE_REMOVED);
        assertThat(governor.isDepartedWorker(WORKER)).isFalse();
    }

    private void ticks(int count) {
        for (var tick = 0; tick < count; tick++) {
            tick();
        }
    }

    private void tick() {
        nanos.addAndGet(TICK.nanos());
        corePings.broadcastPing(EPOCH, 1);
        worker.pings().broadcastPing(EPOCH, 1);
        var due = List.copyOf(timers);

        timers.clear();
        due.forEach(Runnable::run);
    }

    private void probe(NodeId peer) {
        coreNetwork.send(peer, ClusterSyncPing.observationProbe(CORE));
    }

    private void depart(NodeId node, DepartureCause cause) {
        store.put(new NodeDepartureKey(node), departure(DepartureState.DEPARTED, Option.some(cause)));
    }

    private void admit(NodeId node) {
        store.put(new NodeDepartureKey(node), departure(DepartureState.ADMITTED, Option.none()));
    }

    private static NodeDepartureValue departure(DepartureState state, Option<DepartureCause> cause) {
        return new NodeDepartureValue(state, 1L, new ProcessIncarnation(1L, 1L), cause, 1L);
    }

    private WorkerSide startWorker() {
        var network = network(CORE);
        var collector = ClusterSyncCollector.clusterSyncCollector(WORKER, network);
        var fence = CoreAbsenceDetector.coreAbsenceDetector(timeSpan(CORE_ABSENCE_TICKS).seconds(), TICK, nanos::get, this::schedule);
        var fences = new AtomicInteger();

        timers.clear();
        fence.setCoreAbsenceListener(_ -> fences.incrementAndGet());
        fence.setFenceSuppressor(() -> false);
        fence.start();
        collector.setPingAuthority(CORE::equals, CORE::equals);
        collector.setCorePingObserver(fence::recordCorePing);
        collector.setNodeReportedStateSupplier(workerState::get);

        return new WorkerSide(collector, context(WORKER, network, collector), fence, fences);
    }

    private ScheduledFuture<?> schedule(Runnable task, TimeSpan delay) {
        timers.add(task);

        return Mockito.mock(ScheduledFuture.class);
    }

    /// A network whose only connected peer is `peer`; a send is delivered to that peer's collector before it returns.
    private ClusterNetwork network(NodeId peer) {
        var network = Mockito.mock(ClusterNetwork.class);

        when(network.connectedPeers()).thenReturn(Set.of(peer));
        when(network.send(any(), any())).thenAnswer(call -> deliver(call.getArgument(0), call.getArgument(1)));

        return network;
    }

    private Promise<WriteOutcome> deliver(NodeId peer, Object message) {
        var receiver = CORE.equals(peer)
                       ? core
                       : worker.collector();

        switch (message) {
            case ClusterSyncPing ping -> deliverPing(peer, receiver, ping);
            case ClusterSyncPong pong -> deliverPong(receiver, pong);
            default -> {}
        }

        return Promise.success(new WriteOutcome.Sent(peer));
    }

    private void deliverPing(NodeId peer, ClusterSyncCollector receiver, ClusterSyncPing ping) {
        if (WORKER.equals(peer)) {
            pingsToWorker.incrementAndGet();
        }

        receiver.onClusterSyncPing(ping);
    }

    private void deliverPong(ClusterSyncCollector receiver, ClusterSyncPong pong) {
        if (WORKER.equals(pong.sender())) {
            lastReport.set(pong.lifecycleState());
        }

        receiver.onClusterSyncPong(pong);
    }

    private static ClusterSyncContext context(NodeId self, ClusterNetwork network, ClusterSyncCollector collector) {
        var created = new AtomicReference<ClusterSyncContext>();

        Fsm.<ClusterSyncState, ClusterFsmEvent> fsm("departed-worker",
                                                    fsm -> {
                                                        created.set(new ClusterSyncContext(fsm,
                                                                                           self,
                                                                                           network,
                                                                                           collector,
                                                                                           TimeSpan.timeSpan(1).hours(),
                                                                                           () -> 1L,
                                                                                           3,
                                                                                           () -> EPOCH,
                                                                                           PeerObservationStore.peerObservationStore()));

                                                        return created.get().dormant();
                                                    });

        return created.get();
    }

    @SuppressWarnings("unchecked")
    private KVStore<AetherKey, AetherValue> kvStore() {
        var kvStore = (KVStore<AetherKey, AetherValue>) Mockito.mock(KVStore.class);

        when(kvStore.get(any())).thenAnswer(call -> Option.option(store.get(call.<AetherKey> getArgument(0))));
        when(kvStore.getTyped(any(), any())).thenAnswer(call -> Option.option(store.get(call.<AetherKey> getArgument(0))));

        return kvStore;
    }

    @SuppressWarnings("unchecked")
    private MembershipAssembly.MembershipJournalInputs journalInputs(ClusterSyncCollector collector, Option<WorkerConfig> workerConfig) {
        var config = Mockito.mock(AetherNodeConfig.class);
        var coreNodes = List.of(NodeInfo.nodeInfo(CORE, new NodeAddress("127.0.0.1", 9001)),
                                NodeInfo.nodeInfo(OTHER_CORE, new NodeAddress("127.0.0.1", 9002)));

        when(config.self()).thenReturn(CORE);
        when(config.workerConfig()).thenReturn(workerConfig);
        when(config.topology()).thenReturn(new TopologyConfig(CORE, 5, timeSpan(1).seconds(), timeSpan(10).seconds(), coreNodes));
        var clusterNode = (WorkerNode<KVCommand<AetherKey>>) Mockito.mock(WorkerNode.class);
        var topologyObserver = Mockito.mock(TopologyObserver.class);
        var leaderManager = Mockito.mock(LeaderManager.class);
        var router = MessageRouter.DelegateRouter.delegate();

        router.replaceDelegate(MessageRouter.mutable());
        when(leaderManager.leader()).thenReturn(Option.none());
        when(clusterNode.leaderManager()).thenReturn(leaderManager);
        when(clusterNode.topologyManager()).thenReturn(topologyObserver);
        when(clusterNode.network()).thenReturn(coreNetwork);
        when(clusterNode.voterConfiguration()).thenReturn(Option.none());
        when(topologyObserver.inQuorum()).thenReturn(() -> true);

        return new MembershipAssembly.MembershipJournalInputs(config,
                                                              router,
                                                              kvStore(),
                                                              clusterNode,
                                                              Mockito.mock(HlcClock.class),
                                                              Mockito.mock(GenerationSnapshotSource.class),
                                                              collector,
                                                              MirrorWriters.over(DrainCommandRegistry.drainCommandRegistry()),
                                                              Mockito.mock(ClusterSyncScheduler.class),
                                                              Mockito.mock(CoreAdmission.class),
                                                              AlertManager.readOnly(kvStore()),
                                                              new AtomicReference<ReplicaSetController>(),
                                                              new AtomicReference<Option<ManagementServer>>(Option.none()),
                                                              new AtomicReference<QuorumLossDetector>(),
                                                              new ArrayList<>(),
                                                              Mockito.mock(PresenceSampler.class),
                                                              membershipFsm);
    }
}
