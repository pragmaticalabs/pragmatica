// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.deployment.membership.fsm.WorkerJoinDecision;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.InstanceType;
import org.pragmatica.aether.environment.ProvisionSpec;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterPhase;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.MembershipView;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.testing.PollUntil;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #3754 lane (b1), the gate, grace and monitor rows (TB4, TB4r, TB4s, TB5', TB5c, TB5d, TB5f, TB5h, TB5m, TB5u) and the ABA rows (TB5l, TB5a). Every witness answer is
/// driven through a sink double that holds the request open and answers it through the real [DrainSink#synchronous] adapter, or
/// through a recording answer, so the manager's own gate, entry and grace timer are exercised and the pending map is never read
/// or written directly. The registry is a set the sink adds to and the DRAIN-command clear removes from, as the production
/// registry behaves.
class ClusterTopologyManagerDrainFenceTest {
    private static final NodeId SELF = nodeId("node-self").unwrap();
    private static final NodeId TARGET = nodeId("node-a").unwrap();
    private static final NodeInfo INFO_SELF = NodeInfo.nodeInfo(SELF, NodeAddress.nodeAddress("localhost", 5000).unwrap());
    private static final HlcTimestamp HLC = new HlcTimestamp(HlcTimestamp.pack(1L, 0), SELF);
    private static final Cause WITNESS_REFUSED = Causes.cause("witness refused");
    private static final Cause SINK_FAILED = Causes.cause("sink failed after the gate ran");
    private static final NodeId CONTROL = nodeId("node-control").unwrap();
    private static final Duration DEADLINE = Duration.ofSeconds(10);
    private static final TimeSpan LONG_GRACE = timeSpan(1).hours();

    private final Set<NodeId> registry = ConcurrentHashMap.newKeySet();
    private final CopyOnWriteArrayList<NodeId> registryAdds = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<NodeId> fsmCalls = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<NodeId> clears = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<NodeId> terminated = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<Boolean> fsmHeldTheMonitor = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<Boolean> decisionHeldTheMonitor = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<Boolean> writeHeldTheMonitor = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<Boolean> gateReportedTheMonitor = new CopyOnWriteArrayList<>();
    private DrainGate gateUnderTest;
    private ClusterTopologyManager ctm;

    @BeforeEach
    void resetRecordings() {
        registry.clear();
        registryAdds.clear();
        fsmCalls.clear();
        clears.clear();
        terminated.clear();
        fsmHeldTheMonitor.clear();
        decisionHeldTheMonitor.clear();
        writeHeldTheMonitor.clear();
        gateReportedTheMonitor.clear();
    }

    /// TB4: a refused witness leaves no entry and no timer, so the grace expiry reaps nothing; a second drain opens its own request.
    @Test
    void refusedWitness_leavesNoEntryAndNoTimer_graceExpiryReapsNothing() {
        var sink = witnessSink(this::addToRegistry);

        ctm = newCtm(sink, timeSpan(300).millis());
        var outcome = ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND);

        var start = System.nanoTime();

        sink.refuse(0, WITNESS_REFUSED);
        assertThat(outcome.await()).isEqualTo(WITNESS_REFUSED.<Unit>result());
        waitUntilElapsed(start, Duration.ofMillis(200));

        var control = ctm.drainNode(CONTROL, DrainReason.OPERATOR_COMMAND);

        sink.accept(1);
        assertThat(control.await().isSuccess()).isTrue();
        awaitCleared();

        assertThat(clears).as("the control's timer (armed 200 ms after the refusal) expired; a timer armed at the refused decision would have expired first")
                          .containsExactly(CONTROL);
        assertThat(terminated).doesNotContain(TARGET);
        assertThat(registry).doesNotContain(TARGET);

        ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND);

        assertThat(sink.requests()).as("a refused attempt left no entry: the next drain opens its own request, never joins")
                                   .isEqualTo(3);
    }

    /// TB4r: the first attempt's gate ran (its timer is armed) and the sink then failed; a re-drain opens a second attempt that is
    /// still unaccepted when the first timer expires. The first timer must find an attempt it does not own and reap nothing.
    /// The grace timer is the static `SharedScheduler`, so no clock can be injected; instead the order of the expiries is the
    /// witness. A control drain accepted 300 ms after the first arm (a lower-bound wait: a late wake only moves the control
    /// later) expires 300 ms after the first timer, so the control's clear proves the first timer has already run. The one
    /// upper bound, "the second attempt is open before the first timer expires", spans two statements and is asserted, so
    /// a stalled test thread fails loudly instead of passing without exercising the timer.
    @Test
    void failedFirstAttempt_itsTimerDoesNotReapTheSecondAttempt() {
        var sink = witnessSink(this::addToRegistry);
        var grace = Duration.ofMillis(500);

        ctm = newCtm(sink, timeSpan(500).millis());
        var first = ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND);
        var armedAt = System.nanoTime();

        sink.acceptThenFail(0, SINK_FAILED);
        assertThat(first.await()).isEqualTo(SINK_FAILED.<Unit>result());

        var second = ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND);

        assertThat(Duration.ofNanos(System.nanoTime() - armedAt)).as("the second attempt was open before the first timer could expire")
                                                                 .isLessThan(grace);
        waitUntilElapsed(armedAt, Duration.ofMillis(300));

        var control = ctm.drainNode(CONTROL, DrainReason.OPERATOR_COMMAND);

        sink.accept(2);
        assertThat(control.await().isSuccess()).isTrue();
        awaitClearedOf(CONTROL);

        assertThat(clears).as("the first timer expired 300 ms before the control's: it reaped nothing of the second attempt")
                          .containsExactly(CONTROL);
        assertThat(terminated).doesNotContain(TARGET);

        sink.accept(1);

        assertThat(second.await().isSuccess()).as("the second attempt still owned its entry").isTrue();
        awaitClearedOf(TARGET);
        assertThat(clears).as("the second attempt's reap came at its own expiry").containsExactly(CONTROL, TARGET);
    }

    /// TB4s: a drain of a target already in the registry still arms its grace timer: the arm is not conditioned on the write being fresh.
    @Test
    void drainOfATargetAlreadyInTheRegistry_stillArmsItsGraceTimer() {
        var sink = witnessSink(this::addToRegistry);

        registry.add(TARGET);
        ctm = newCtm(sink, timeSpan(150).millis());
        var outcome = ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND);

        sink.accept(0);
        assertThat(outcome.await().isSuccess()).isTrue();
        awaitCleared();

        assertThat(clears).containsExactly(TARGET);
    }

    /// TB5': a join of the id during the witness removes the entry; the accepted witness then finds the gate closed.
    @Test
    void cancelDuringTheWitness_thenAccept_writesNothingAndFailsAttemptCancelled() {
        var sink = witnessSink(this::addToRegistry);

        ctm = newCtm(sink, LONG_GRACE);
        var outcome = ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND);

        ctm.onWorkerJoin(WorkerJoinDecision.workerJoinDecision(TARGET, "worker", HLC));
        sink.accept(0);

        assertThat(outcome.await()).isEqualTo(FenceFailure.AttemptCancelled.attemptCancelled().<Unit>result());
        assertThat(registryAdds).isEmpty();
        assertThat(fsmCalls).isEmpty();
        assertThat(registry).isEmpty();
    }

    /// TB5c: a cancel that arrives while the gate's write runs waits for it (both are one step under the manager's monitor), so the
    /// cancel's registry clear comes after the add; afterwards the registry is empty and the map holds no entry.
    @Test
    void cancelDuringTheGatesWrite_waitsForIt_thenRegistryAndMapAreEmpty() throws InterruptedException {
        var writeEntered = new CountDownLatch(1);
        var releaseWrite = new CountDownLatch(1);
        var sink = witnessSink(target -> addAfterLatch(target, writeEntered, releaseWrite));

        ctm = newCtm(sink, LONG_GRACE);
        ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND);

        var acceptor = startThread(() -> sink.accept(0));

        assertThat(writeEntered.await(5, TimeUnit.SECONDS)).isTrue();

        var canceller = startThread(() -> ctm.onWorkerJoin(WorkerJoinDecision.workerJoinDecision(TARGET, "worker", HLC)));

        PollUntil.pollUntil(canceller::getState, state -> state == Thread.State.BLOCKED, DEADLINE)
                 .assertMet("the cancel is blocked on the manager's monitor");
        assertThat(registry).as("the cancel waits for the write: nothing was cleared yet, nothing was added yet").isEmpty();

        releaseWrite.countDown();
        acceptor.join(5000);
        canceller.join(5000);

        assertThat(acceptor.isAlive() || canceller.isAlive()).isFalse();
        assertThat(registryAdds).containsExactly(TARGET);
        assertThat(registry).as("the cancel's clear ran after the add").isEmpty();
        ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND);
        assertThat(sink.requests()).as("the cancel removed the entry: the next drain opens its own request").isEqualTo(2);
    }

    /// TB5d: `deactivate` + `activate` during the witness leaves the old attempt without an entry, so the accepted witness writes nothing.
    @Test
    void deactivateAndActivateDuringTheWitness_thenAccept_writesNothing() {
        var sink = witnessSink(this::addToRegistry);

        ctm = newCtm(sink, LONG_GRACE);
        var outcome = ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND);

        ctm.deactivate();
        ctm.activate();
        sink.accept(0);

        assertThat(outcome.await()).isEqualTo(FenceFailure.AttemptCancelled.attemptCancelled().<Unit>result());
        assertThat(registryAdds).isEmpty();
        assertThat(fsmCalls).isEmpty();
        assertThat(registry).isEmpty();
    }

    /// TB5f: through the real synchronous adapter the FSM call is made on a thread that does not hold the manager's monitor: not inside
    /// `drainNode`'s step, not inside the gate. The control proves the probe can answer `true`.
    @Test
    void fsmCallThroughTheSynchronousAdapter_isNeverMadeUnderTheManagersMonitor() {
        ctm = newCtm(DrainSink.synchronous(this::addToRegistry, this::observeFsm), LONG_GRACE);

        synchronized (ctm) {
            observeFsm(TARGET);
        }
        assertThat(fsmHeldTheMonitor).as("control: the probe sees a held monitor").containsExactly(true);
        fsmHeldTheMonitor.clear();

        var outcome = ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND);

        assertThat(outcome.await().isSuccess()).as("the adapter did not refuse the request as made under the monitor").isTrue();
        assertThat(registryAdds).containsExactly(TARGET);
        assertThat(fsmHeldTheMonitor).containsExactly(false);
    }

    /// TB5h: the write of an accepted attempt runs under the manager's monitor, and the gate the manager handed to the sink
    /// reports it by the calling thread: the probe is the registry write the manager's own accept calls, so it samples the
    /// monitor from inside the step, never by taking the monitor from the test.
    @Test
    void acceptRunsTheWriteUnderTheManagersMonitor_andTheGateReportsItInside() {
        var sink = witnessSink(this::sampleWrite);

        ctm = newCtm(sink, LONG_GRACE);
        var outcome = ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND);

        gateUnderTest = sink.gate(0);
        assertThat(gateUnderTest.ownerMonitorHeld()).as("outside the manager's step the calling thread holds nothing").isFalse();

        sink.accept(0);

        assertThat(outcome.await().isSuccess()).isTrue();
        assertThat(writeHeldTheMonitor).as("the accept ran the write under the manager's monitor").containsExactly(true);
        assertThat(gateReportedTheMonitor).as("the gate reports the monitor held from inside the write").containsExactly(true);
    }

    /// TB5m (rule M): the decision of a drain runs under the monitor. The probe is the retirement refusal the decision
    /// calls synchronously; it records the monitor by the calling thread, from the decision's own frame.
    @Test
    void drainDecision_readsItsGatesUnderTheManagersMonitor() {
        var sink = witnessSink(this::addToRegistry);

        ctm = newCtm(sink, LONG_GRACE);
        ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND);

        assertThat(decisionHeldTheMonitor).as("decideDrain consulted the refusal, and held the monitor doing it").containsExactly(true);
    }

    /// TB5u (rule M): the failure row's untrack runs under the monitor. It has no outward call to probe, so the monitor is held
    /// by the manager's own accept (blocked in its registry write) while the failure of another attempt is delivered: the
    /// untrack must wait for the monitor, and the failed attempt's entry is gone once it ran.
    @Test
    void failedAttempt_untrackWaitsForTheMonitorAnAcceptHolds() throws InterruptedException {
        var writeEntered = new CountDownLatch(1);
        var releaseWrite = new CountDownLatch(1);
        var sink = witnessSink(target -> addAfterLatch(target, writeEntered, releaseWrite));

        ctm = newCtm(sink, LONG_GRACE);
        var control = ctm.drainNode(CONTROL, DrainReason.OPERATOR_COMMAND);

        ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND);

        var acceptor = startThread(() -> sink.accept(1));

        assertThat(writeEntered.await(5, TimeUnit.SECONDS)).isTrue();

        var failer = startThread(() -> sink.refuse(0, WITNESS_REFUSED));

        PollUntil.pollUntil(failer::getState, state -> state == Thread.State.BLOCKED, DEADLINE)
                 .assertMet("the untrack is blocked on the manager's monitor");

        releaseWrite.countDown();
        acceptor.join(5000);
        failer.join(5000);

        assertThat(acceptor.isAlive() || failer.isAlive()).isFalse();
        assertThat(control.await()).isEqualTo(WITNESS_REFUSED.<Unit>result());
        ctm.drainNode(CONTROL, DrainReason.OPERATOR_COMMAND);
        assertThat(sink.requests()).as("the failed attempt was untracked: the next drain opens its own request").isEqualTo(3);
    }

    /// TB5l (invariant D, ABA): a join cancels attempt 1, a drain opens attempt 2 on the same target, and then the late
    /// failure of attempt 1 arrives. It fails attempt 1's own outcome and must not untrack attempt 2.
    @Test
    void lateFailureOfACancelledAttempt_leavesTheNextAttemptsEntry() {
        var sink = witnessSink(this::addToRegistry);

        ctm = newCtm(sink, LONG_GRACE);
        var first = ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND);

        ctm.onWorkerJoin(WorkerJoinDecision.workerJoinDecision(TARGET, "worker", HLC));
        var second = ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND);

        sink.refuse(0, WITNESS_REFUSED);

        assertThat(first.await()).isEqualTo(WITNESS_REFUSED.<Unit>result());
        ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND);
        assertThat(sink.requests()).as("attempt 2 kept its entry: the third drain joined it").isEqualTo(2);

        sink.accept(1);

        assertThat(second.await().isSuccess()).isTrue();
        assertThat(registryAdds).containsExactly(TARGET);
    }

    /// TB5a (invariant D, ABA), the accept side: the late accept of cancelled attempt 1 meets attempt 2's entry. Its gate must
    /// answer `false`: no write, no FSM call, nothing armed for attempt 2; attempt 2 then writes once on its own accept.
    @Test
    void lateAcceptOfACancelledAttempt_writesNothing_andTheNextAttemptWrites() {
        var sink = witnessSink(this::addToRegistry);

        ctm = newCtm(sink, LONG_GRACE);
        var first = ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND);

        ctm.onWorkerJoin(WorkerJoinDecision.workerJoinDecision(TARGET, "worker", HLC));
        var second = ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND);

        sink.accept(0);

        assertThat(first.await()).isEqualTo(FenceFailure.AttemptCancelled.attemptCancelled().<Unit>result());
        assertThat(registryAdds).as("the late accept wrote nothing for attempt 2").isEmpty();
        assertThat(fsmCalls).isEmpty();

        sink.accept(1);

        assertThat(second.await().isSuccess()).isTrue();
        assertThat(registryAdds).containsExactly(TARGET);
        assertThat(fsmCalls).containsExactly(TARGET);
    }

    private ClusterTopologyManager newCtm(DrainSink sink, TimeSpan grace) {
        var snapshotSource = new StubSnapshotSource();
        var config = new TopologyConfig(SELF, 5, timeSpan(60).seconds(), timeSpan(1).seconds(), List.of(INFO_SELF));
        var observerRouter = quietRouter();
        var observer = TopologyObserver.topologyObserver(config, observerRouter, snapshotSource, TopologyObserver.NEVER_DECOMMISSIONED, observerRouter).unwrap();
        var autoHeal = AutoHealConfig.autoHealConfig(timeSpan(1).millis(), grace).unwrap();
        var manager = ClusterTopologyManager.clusterTopologyManager(observer,
                                                                    new RecordingLifecycleManager(terminated),
                                                                    autoHeal,
                                                                    DeploymentMap.deploymentMap(),
                                                                    snapshotSource,
                                                                    Option::none,
                                                                    commands -> Promise.success(List.of()),
                                                                    () -> ClusterPhase.NORMAL,
                                                                    sink,
                                                                    this::clearCommand,
                                                                    Option::none,
                                                                    MembershipLiveness.UNWIRED);

        manager.setRetirementRefusal(this::sampleDrainDecision);
        manager.setHierarchyStateWriter(HierarchyStateWriter.unavailable());
        manager.activate();
        return manager;
    }

    private WitnessSink witnessSink(Consumer<NodeId> registryAdd) {
        return WitnessSink.witnessSink(registryAdd, this::observeFsm);
    }

    private Option<String> sampleDrainDecision(NodeId target) {
        if (insideMethod("decideDrain")) {
            decisionHeldTheMonitor.add(Thread.holdsLock(ctm));
        }

        return Option.none();
    }

    private void sampleWrite(NodeId target) {
        writeHeldTheMonitor.add(Thread.holdsLock(ctm));
        gateReportedTheMonitor.add(gateUnderTest.ownerMonitorHeld());
        addToRegistry(target);
    }

    private static boolean insideMethod(String name) {
        return StackWalker.getInstance().walk(frames -> frames.anyMatch(frame -> frame.getMethodName().equals(name)));
    }

    private void addToRegistry(NodeId target) {
        registry.add(target);
        registryAdds.add(target);
    }

    private void addAfterLatch(NodeId target, CountDownLatch entered, CountDownLatch release) {
        entered.countDown();
        awaitLatch(release);
        addToRegistry(target);
    }

    private void observeFsm(NodeId target) {
        fsmCalls.add(target);
        fsmHeldTheMonitor.add(Thread.holdsLock(ctm));
    }

    private void clearCommand(NodeId target) {
        registry.remove(target);
        clears.add(target);
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static Thread startThread(Runnable body) {
        var thread = new Thread(body);

        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /// Waits on the monotonic clock until `sinceStart` has passed since `startNanos`: a spacing between two steps, not a guess about the
    /// work: every absence below is asserted against a positive signal (a later timer expiring), never against this wait.
    private static void waitUntilElapsed(long startNanos, Duration sinceStart) {
        PollUntil.pollUntil(() -> Duration.ofNanos(System.nanoTime() - startNanos),
                            elapsed -> elapsed.compareTo(sinceStart) >= 0,
                            DEADLINE)
                 .assertMet("the clock reached " + sinceStart.toMillis() + " ms");
    }

    private void awaitCleared() {
        PollUntil.pollUntil(() -> clears.size(), count -> count > 0, DEADLINE)
                 .assertMet("a grace expiry cleared a DRAIN command");
    }

    private void awaitClearedOf(NodeId target) {
        PollUntil.pollUntil(() -> clears.contains(target), cleared -> cleared, DEADLINE)
                 .assertMet("a grace expiry cleared the DRAIN command of " + target.id());
    }

    private static MessageRouter.MutableRouter quietRouter() {
        var router = MessageRouter.mutable();

        router.addRoute(NetworkServiceMessage.ListConnectedNodes.class, _ -> {});
        return router;
    }

    /// A sink that holds every request open: the test answers it. `accept` answers through the real synchronous adapter, so the gate,
    /// the registry add and the FSM call run exactly as in production; `acceptThenFail` runs only the gate and then fails the request.
    private static final class WitnessSink implements DrainSink {
        private final CopyOnWriteArrayList<Held> held = new CopyOnWriteArrayList<>();
        private final Consumer<NodeId> registryAdd;
        private final DrainSink adapter;

        private WitnessSink(Consumer<NodeId> registryAdd, Consumer<NodeId> fsmCall) {
            this.registryAdd = registryAdd;
            this.adapter = DrainSink.synchronous(registryAdd, fsmCall);
        }

        static WitnessSink witnessSink(Consumer<NodeId> registryAdd, Consumer<NodeId> fsmCall) {
            return new WitnessSink(registryAdd, fsmCall);
        }

        @Override
        public Promise<Unit> request(NodeId target, DrainGate gate) {
            var answer = Promise.<Unit> promise();

            held.add(Held.held(target, gate, answer));
            return answer;
        }

        int requests() {
            return held.size();
        }

        DrainGate gate(int index) {
            return held.get(index).gate();
        }

        void accept(int index) {
            var request = held.get(index);

            request.answer().resolve(adapter.request(request.target(), request.gate()).await());
        }

        void acceptThenFail(int index, Cause cause) {
            var request = held.get(index);

            request.gate().runIfOwned(() -> registryAdd.accept(request.target()));
            request.answer().resolve(cause.<Unit> result());
        }

        void refuse(int index, Cause cause) {
            held.get(index).answer().resolve(cause.<Unit> result());
        }

        private record Held(NodeId target, DrainGate gate, Promise<Unit> answer) {
            static Held held(NodeId target, DrainGate gate, Promise<Unit> answer) {
                return new Held(target, gate, answer);
            }
        }
    }

    private static final class StubSnapshotSource implements GenerationSnapshotSource {
        @Override
        public Option<MembershipView> currentMembershipView() {
            return Option.none();
        }

        @Override
        public long observedRabiaTerm() {
            return 0L;
        }
    }

    /// Records every termination; every node is a plain provider instance.
    private static final class RecordingLifecycleManager implements NodeLifecycleManager {
        private final ReapInventory reapInventory = new ReapInventory();

        private final CopyOnWriteArrayList<NodeId> terminated;

        private RecordingLifecycleManager(CopyOnWriteArrayList<NodeId> terminated) {
            this.terminated = terminated;
        }

        @Override
        public Promise<ActionResult> executeAction(NodeAction action) {
            return Promise.success(new ActionResult.NodeStarted(stubInstance()));
        }

        @Override
        public Promise<InstanceInfo> provisionNode(ProvisionSpec spec) {
            return Promise.success(stubInstance());
        }

        @Override
        public Promise<List<InstanceInfo>> instancesForNode(NodeId node, SourceName source) {
            return reapInventory.listing(node);
        }

        @Override
        public Promise<Unit> terminateNode(ReapTicket ticket, SourceName source) {
            return ticket.issue(() -> reapInventory.terminating(ticket.node(), terminateNode(ticket.node(), source)));
        }

        @Override
        public Promise<Unit> terminateNode(NodeId nodeId) {
            terminated.add(nodeId);
            return Promise.unitPromise();
        }

        @Override
        public boolean isCloudManaged() {
            return false;
        }

        private static InstanceInfo stubInstance() {
            return InstanceInfo.instanceInfo(InstanceId.instanceId("stub").unwrap(),
                                             InstanceStatus.RUNNING,
                                             List.of("127.0.0.1"),
                                             InstanceType.ON_DEMAND).unwrap();
        }
    }
}
