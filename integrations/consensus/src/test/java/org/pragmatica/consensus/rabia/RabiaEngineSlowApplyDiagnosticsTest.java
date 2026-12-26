/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.pragmatica.consensus.rabia;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.rabia.RabiaEngineApplyContainmentTest.PoisonStateMachine;
import org.pragmatica.consensus.rabia.RabiaEngineApplyContainmentTest.TestClusterNetwork;
import org.pragmatica.consensus.rabia.RabiaEngineApplyContainmentTest.TestCommand;
import org.pragmatica.consensus.rabia.RabiaEngineApplyContainmentTest.TestTopologyManager;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.lang.Option;

import org.pragmatica.testing.PollUntil;
import java.time.Duration;
import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #1117 — what the consensus engine tells an operator about a stalled commit.
///
/// Three runs (Heavy 35647686220, 35552814436 and a local probe) share one signature: a `SLOW-APPLY ms=10002` on the
/// new leader's single consensus worker, then a node-side write or the leader's outcome write that is never answered
/// (`ApplyTimeout 30000ms`). The `SLOW-APPLY` line says how long, not where; and nothing exposed how long a batch had
/// been waiting or how many applies had timed out. These pins cover the three signals added for that: the running
/// task's stack, the oldest pending batch's age, and the apply-timeout count.
class RabiaEngineSlowApplyDiagnosticsTest {
    private static final NodeId NODE_1 = nodeId("node-1").unwrap();
    private static final org.pragmatica.serialization.SliceCodec SERIALIZER =
        TestSerializers.stringCommandSerializer(TestCommand.class, TestCommand::value, TestCommand::new);
    private static final NodeId NODE_2 = nodeId("node-2").unwrap();
    private static final NodeId NODE_3 = nodeId("node-3").unwrap();
    private static final int CLUSTER_SIZE = 3;

    private TestTopologyManager topologyManager;
    private TestClusterNetwork network;
    private RecordingMetrics metrics;
    private RabiaEngine<TestCommand> engine;

    @BeforeEach
    void setUp() {
        topologyManager = new TestTopologyManager(NODE_1, CLUSTER_SIZE);
        network = new TestClusterNetwork();
        metrics = new RecordingMetrics();
    }

    @AfterEach
    void tearDown() {
        engine.stop().await();
    }

    private void engine(ProtocolConfig config) {
        engine = new RabiaEngine<>(topologyManager, network, new PoisonStateMachine(), config, metrics, false, RabiaPersistence.inMemory());
    }

    @Test
    void aTaskRunningPastTheThreshold_isReportedWithTheStackOfTheCallHoldingTheWorker_exactlyOnce() throws Exception {
        engine(ProtocolConfig.testConfig());
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        engine.safeExecuteForTesting(() -> blockedInTheCallUnderTest(entered, release));
        awaitParkedInTheCall(entered);

        try {
            var report = engine.slowTaskCheckForTesting(System.nanoTime() + timeSpan(2).seconds().nanos());

            assertThat(report.isPresent())
                .as("a task that has held the worker for 2 s must be reported while it is still running")
                .isTrue();
            assertThat(report.unwrap())
                .as("the report must name the call the worker is blocked in, not only how long it has been blocked")
                .contains("blockedInTheCallUnderTest");
            assertThat(engine.slowTaskCheckForTesting(System.nanoTime() + timeSpan(3).seconds().nanos()).isPresent())
                .as("one task is reported once, however long it keeps running")
                .isFalse();
        } finally {
            release.countDown();
        }

        awaitIdle();

        assertThat(engine.slowTaskCheckForTesting(System.nanoTime() + timeSpan(10).seconds().nanos()).isPresent())
            .as("an idle worker has nothing to report")
            .isFalse();
    }

    @Test
    void theWatchdogReportsARunningSlowTaskOnItsOwn_withoutAnyoneAskingForTheCheck() throws Exception {
        engine(ProtocolConfig.testConfig());
        var reports = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        engine.slowTaskSinkForTesting(reports::add);
        var submitNanos = System.nanoTime();

        engine.safeExecuteForTesting(() -> blockedInTheCallUnderTest(entered, release));
        awaitParkedInTheCall(entered);
        var parkedNanos = System.nanoTime();

        try {
            var deadline = System.nanoTime() + timeSpan(8).seconds().nanos();

            while (reports.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }

            assertThat(reports)
                .as("the scheduled watchdog must find the task once it has run past one second")
                .hasSize(1);
            var report = reports.getFirst();

            assertThat(report).containsPattern("queueDepth=\\d+ ms=\\d+ thread=.* stack:");
            assertThat(report).as("the report carries frames, not just its header").containsPattern("stack:\\n\\tat ");

            // The watchdog samples no earlier than begin() + 1 s >= submitNanos + 1 s. A worker that parked before that
            // is parked at the sample, so the stack must name the blocking call; a worker that parked later (a slow
            // runner) may be sampled during start-up, and only the shape above holds.
            if (parkedNanos < submitNanos + RabiaEngine.SLOW_TASK_STACK_THRESHOLD_NANOS) {
                assertThat(report).as("parked before the earliest possible sample: the stack names the call").contains("blockedInTheCallUnderTest");
            }
        } finally {
            release.countDown();
        }
    }

    @Test
    void aTaskThatFinished_isNeverReportedLater() throws Exception {
        engine(ProtocolConfig.testConfig());

        engine.safeExecuteForTesting(() -> {});
        awaitIdle();

        assertThat(engine.slowTaskCheckForTesting(System.nanoTime() + timeSpan(10).seconds().nanos()).isPresent())
            .as("a task that ended long ago must not be reported as still running")
            .isFalse();
    }

    @Test
    void theThresholdIsOneSecond_aTaskIsReportedJustPastItAndNotJustBefore() throws Exception {
        assertThat(RabiaEngine.SLOW_TASK_STACK_THRESHOLD_NANOS).isEqualTo(1_000_000_000L);
        engine(ProtocolConfig.testConfig());
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var beforeSubmit = System.nanoTime();

        engine.safeExecuteForTesting(() -> blockedInTheCallUnderTest(entered, release));
        awaitParkedInTheCall(entered);
        var afterEntered = System.nanoTime();

        try {
            assertThat(engine.slowTaskCheckForTesting(beforeSubmit + 900_000_000L).isPresent())
                .as("running for at most 0.9 s: not slow yet")
                .isFalse();
            assertThat(engine.slowTaskCheckForTesting(afterEntered + 1_100_000_000L).isPresent())
                .as("running for at least 1.1 s: reported")
                .isTrue();
        } finally {
            release.countDown();
        }
    }

    @Test
    void stoppingTheEngine_cancelsTheWatchdog() throws Exception {
        engine(ProtocolConfig.testConfig());
        engine.safeExecuteForTesting(() -> {});
        awaitIdle();

        assertThat(engine.slowTaskWatchdogRunningForTesting()).as("armed by the first task").isTrue();

        engine.stop().await();

        assertThat(engine.slowTaskWatchdogRunningForTesting())
            .as("a stopped engine must not keep a 250 ms fixed-rate task alive")
            .isFalse();
    }

    @Test
    void aYoungTask_isNotReported() throws Exception {
        engine(ProtocolConfig.testConfig());
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        engine.safeExecuteForTesting(() -> blockedInTheCallUnderTest(entered, release));
        awaitParkedInTheCall(entered);

        try {
            assertThat(engine.slowTaskCheckForTesting(System.nanoTime()).isPresent())
                .as("a task that has just started is not slow")
                .isFalse();
        } finally {
            release.countDown();
        }
    }

    @Test
    void theOldestPendingBatchAge_isReadFromTheEngineWhenTheSinkIsRead_notPushedOnArrival() throws Exception {
        engine(ProtocolConfig.testConfig());

        assertThat(metrics.oldestPendingAgeMs.get())
            .as("the engine registers its probe with the sink at construction")
            .isNotNull();
        assertThat(metrics.oldestPendingAgeMs.get().getAsLong()).as("nothing pending").isZero();

        activate();
        engine.apply(List.of(new TestCommand("never-decided")));
        Thread.sleep(300);

        assertThat(metrics.oldestPendingAgeMs.get().getAsLong())
            .as("a batch no peer ever votes on keeps ageing between reads; a value pushed only on arrival would read 0")
            .isGreaterThanOrEqualTo(200L);
    }

    /// #2045: the engine hands the sink its proposal-convergence probes at construction; the first choice is the batch it
    /// would propose, and the counter reads 0 while slots apply.
    @Test
    void theProposalConvergenceProbes_areRegisteredAtConstruction_andReadTheEngine() throws Exception {
        engine(ProtocolConfig.testConfig());

        assertThat(metrics.firstChoiceBatchId.get()).as("registered at construction").isNotNull();
        assertThat(metrics.consecutiveEmptySlots.get().getAsLong()).isZero();
        assertThat(metrics.firstChoiceBatchId.get().get()).as("nothing pending").isEqualTo(Option.none());

        var batch = Batch.create(SERIALIZER, List.of(new TestCommand("first-choice")));
        engine.handleNewBatch(new RabiaProtocolMessage.Asynchronous.NewBatch<>(NODE_2, batch));
        awaitIdle();

        assertThat(metrics.firstChoiceBatchId.get().get()).isEqualTo(Option.some(batch.id().id()));
    }

    /// #2045: the empty-slot counter, decision by decision. It climbs on each slot decided without applying a batch while
    /// something is pending, resets when a slot applies one (even with other batches still queued), restarts from 0 after
    /// slots decided with nothing pending, and reads 0 as soon as the queue empties without a decision.
    @Test
    void theEmptySlotCounter_climbsOnlyWhilePending_resetsOnAnAppliedBatch_andReadsZeroOnceTheQueueEmpties() throws Exception {
        engine(ProtocolConfig.testConfig());
        activate();
        var counter = metrics.consecutiveEmptySlots.get();
        var x = Batch.create(SERIALIZER, List.of(new TestCommand("stuck-head")));
        var y = Batch.create(SERIALIZER, List.of(new TestCommand("agreed-elsewhere")));
        var z = Batch.create(SERIALIZER, List.of(new TestCommand("arrives-later")));
        engine.handleNewBatch(new RabiaProtocolMessage.Asynchronous.NewBatch<>(NODE_2, x));
        awaitIdle();

        emptySlot(0);
        emptySlot(1);
        emptySlot(2);
        assertThat(counter.getAsLong()).as("three empty slots with x pending").isEqualTo(3);

        engine.processDecision(new RabiaProtocolMessage.Synchronous.Decision<>(NODE_2, new Phase(3), StateValue.V1, y));
        awaitIdle();
        assertThat(counter.getAsLong()).as("an applied batch resets the count; x is still pending").isZero();

        emptySlot(4);
        engine.processDecision(new RabiaProtocolMessage.Synchronous.Decision<>(NODE_2, new Phase(5), StateValue.V1, x));
        awaitIdle();
        emptySlot(6);
        emptySlot(7);
        engine.handleNewBatch(new RabiaProtocolMessage.Asynchronous.NewBatch<>(NODE_3, z));
        awaitIdle();
        assertThat(counter.getAsLong()).as("slots decided with nothing pending do not count").isZero();

        emptySlot(8);
        emptySlot(9);
        assertThat(counter.getAsLong()).isEqualTo(2);
        engine.handleBatchCommitted(new RabiaProtocolMessage.Asynchronous.BatchCommitted(NODE_2, z.id(), z.correlationIds(), SubmissionOutcome.applied()));
        awaitIdle();
        assertThat(counter.getAsLong()).as("the queue emptied without a decision").isZero();
    }

    private void emptySlot(long slot) throws InterruptedException {
        engine.processDecision(new RabiaProtocolMessage.Synchronous.Decision<>(NODE_2, new Phase(slot), StateValue.V0, Batch.emptyBatch()));
        awaitIdle();
    }

    /// #2045: a Decision strips only its own correlation ids; the leftover keeps the batch's local arrival time, and the
    /// queue gauge follows each strip, down to 0 once the leftover commits too.
    @Test
    void aLeftoverAfterACommit_keepsItsArrivalAge_andTheQueueGaugeFollows() throws Exception {
        engine(ProtocolConfig.testConfig());
        activate();
        var c1 = Batch.create(SERIALIZER, List.of(new TestCommand("two-submissions")));
        var c2 = ScheduledCluster.anotherSubmissionUnderTheSameId(c1);
        engine.handleNewBatch(new RabiaProtocolMessage.Asynchronous.NewBatch<>(NODE_2, c1));
        engine.handleNewBatch(new RabiaProtocolMessage.Asynchronous.NewBatch<>(NODE_3, c2));
        Thread.sleep(300);

        engine.processDecision(new RabiaProtocolMessage.Synchronous.Decision<>(NODE_2, Phase.ZERO, StateValue.V1, c1));
        awaitIdle();

        assertThat(metrics.pendingBatches.get()).as("c2 is still a request").isEqualTo(1);
        assertThat(metrics.oldestPendingAgeMs.get().getAsLong()).as("the leftover keeps its arrival time").isGreaterThanOrEqualTo(250L);

        engine.processDecision(new RabiaProtocolMessage.Synchronous.Decision<>(NODE_2, new Phase(1), StateValue.V1, c2));
        awaitIdle();

        assertThat(metrics.pendingBatches.get()).isZero();
        assertThat(metrics.oldestPendingAgeMs.get().getAsLong()).as("nothing pending").isZero();
    }

    @Test
    void withTwoBatchesPending_theAgeIsTheOlderOnes() throws Exception {
        engine(ProtocolConfig.testConfig());
        activate();
        engine.apply(List.of(new TestCommand("older")));
        Thread.sleep(500);
        engine.apply(List.of(new TestCommand("younger")));
        awaitIdle();

        assertThat(metrics.oldestPendingAgeMs.get().getAsLong())
            .as("the OLDEST pending batch is reported; the younger one is about 50 ms old, the older about 550 ms")
            .isGreaterThanOrEqualTo(450L)
            .as("milliseconds, not microseconds or seconds: about 550 ms, nowhere near 5 s")
            .isLessThan(5_000L);
    }

    @Test
    void aBatchLearnedFromAPeer_ageCountsFromLocalReceipt_notFromTheOriginatorsClock() throws Exception {
        engine(ProtocolConfig.testConfig());
        activate();
        var local = Batch.create(SERIALIZER, List.of(new TestCommand("foreign-clock")));
        // The originator's nanoTime has another origin: a stamp from an hour "ago" (or in the future) is what a peer's
        // JVM produces relative to this one.
        var fromAPeer = new Batch<>(local.id(), local.correlationIds(), System.nanoTime() - 3_600_000_000_000L, local.commands());

        engine.handleNewBatch(new RabiaProtocolMessage.Asynchronous.NewBatch<>(NODE_2, fromAPeer));
        Thread.sleep(300);

        assertThat(metrics.oldestPendingAgeMs.get().getAsLong())
            .as("received 300 ms ago, whatever the sender's clock said; the creation stamp would read an hour")
            .isBetween(250L, 5_000L);

        var future = Batch.create(SERIALIZER, List.of(new TestCommand("future-clock")));
        var fromTheFuture = new Batch<>(future.id(), future.correlationIds(), System.nanoTime() + 3_600_000_000_000L, future.commands());

        engine.handleNewBatch(new RabiaProtocolMessage.Asynchronous.NewBatch<>(NODE_3, fromTheFuture));

        assertThat(metrics.oldestPendingAgeMs.get().getAsLong())
            .as("a stamp from the future must neither hide the older batch nor poison the reading")
            .isBetween(250L, 5_000L);
    }

    @Test
    void aBatchLearnedFromAPeersProposal_ageCountsFromLocalReceipt_too() throws Exception {
        engine(ProtocolConfig.testConfig());
        activate();
        var local = Batch.create(SERIALIZER, List.of(new TestCommand("proposed-by-a-peer")));
        var fromAPeer = new Batch<>(local.id(), local.correlationIds(), System.nanoTime() - 3_600_000_000_000L, local.commands());

        engine.processPropose(new RabiaProtocolMessage.Synchronous.Propose<>(NODE_2, Phase.ZERO, fromAPeer));
        Thread.sleep(300);

        assertThat(metrics.oldestPendingAgeMs.get().getAsLong())
            .as("learned from a Propose 300 ms ago; the peer's creation stamp would read an hour")
            .isBetween(250L, 5_000L);
    }

    @Test
    void afterTheEngineIsStoppedAndReset_noStaleArrivalAgeRemains() throws Exception {
        engine(ProtocolConfig.testConfig());
        activate();
        engine.apply(List.of(new TestCommand("pending-at-stop")));
        Thread.sleep(300);

        assertThat(metrics.oldestPendingAgeMs.get().getAsLong()).as("precondition: a pending batch is ageing").isGreaterThanOrEqualTo(250L);

        engine.stop().await();

        assertThat(metrics.oldestPendingAgeMs.get().getAsLong())
            .as("stop resets the pending queue; the arrival stamps must go with it or the gauge reports an age for nothing")
            .isZero();
    }

    @Test
    void aSecondDeliveryOfTheSameBatch_keepsTheEarlierArrival() throws Exception {
        engine(ProtocolConfig.testConfig());
        activate();
        var newBatch = new RabiaProtocolMessage.Asynchronous.NewBatch<>(NODE_2, Batch.create(SERIALIZER, List.of(new TestCommand("redelivered"))));
        engine.handleNewBatch(newBatch);
        Thread.sleep(500);
        engine.handleNewBatch(newBatch);
        awaitIdle();

        assertThat(engine.pendingBatchCountForTesting()).as("precondition: the two deliveries are one pending batch").isEqualTo(1);
        assertThat(metrics.oldestPendingAgeMs.get().getAsLong())
            .as("a merge keeps the earlier arrival: the batch has been waiting about 550 ms, not 50")
            .isGreaterThanOrEqualTo(450L);
    }

    @Test
    void aBatchThatWasDecided_noLongerAges() throws Exception {
        engine(ProtocolConfig.testConfig());
        activate();
        var batch = Batch.create(SERIALIZER, List.of(new TestCommand("decided")));

        engine.processPropose(new RabiaProtocolMessage.Synchronous.Propose<>(NODE_1, Phase.ZERO, batch));
        engine.processPropose(new RabiaProtocolMessage.Synchronous.Propose<>(NODE_2, Phase.ZERO, batch));
        awaitIdle();
        engine.processVoteRound1(new RabiaProtocolMessage.Synchronous.VoteRound1(NODE_2, Phase.ZERO, StateValue.V1));
        engine.processVoteRound1(new RabiaProtocolMessage.Synchronous.VoteRound1(NODE_3, Phase.ZERO, StateValue.V1));
        awaitIdle();
        engine.processVoteRound2(new RabiaProtocolMessage.Synchronous.VoteRound2(NODE_2, Phase.ZERO, StateValue.V1));
        engine.processVoteRound2(new RabiaProtocolMessage.Synchronous.VoteRound2(NODE_3, Phase.ZERO, StateValue.V1));
        awaitIdle();

        assertThat(engine.pendingBatchCountForTesting()).as("precondition: the batch was decided and left pending").isZero();
        assertThat(metrics.oldestPendingAgeMs.get().getAsLong())
            .as("a decided batch must stop counting; a leaked arrival stamp would keep the age growing for ever")
            .isZero();
    }

    @Test
    void anApplyThatIsNeverAnswered_countsOneApplyTimeout() throws Exception {
        var shortApply = ProtocolConfig.protocolConfig(timeSpan(60).seconds(),
                                                       timeSpan(5).seconds(),
                                                       100,
                                                       1000,
                                                       timeSpan(300).millis()).unwrap();

        engine(shortApply);
        activate();

        var outcome = engine.apply(List.of(new TestCommand("never-decided"))).await(timeSpan(5).seconds());

        assertThat(outcome.isFailure()).as("an unanswered apply fails").isTrue();
        assertThat(metrics.applyTimeouts.get())
            .as("and is counted as an apply timeout, which is what separates 'never decided' from 'slow commit'")
            .isEqualTo(1);
    }

    private void activate() throws InterruptedException {
        engine.clusterState(ClusterStateNotification.active());
        PollUntil.pollUntil(engine::isPendingCatchUp, syncing -> syncing, Duration.ofSeconds(5)).assertMet("engine entered Syncing");
        engine.processSyncResponse(new RabiaProtocolMessage.Synchronous.SyncResponse<>(NODE_2, RabiaPersistence.SavedState.empty(), ResponderState.COLD));
        engine.processSyncResponse(new RabiaProtocolMessage.Synchronous.SyncResponse<>(NODE_3, RabiaPersistence.SavedState.empty(), ResponderState.COLD));
        PollUntil.pollUntil(engine::isActive, active -> active, Duration.ofSeconds(5)).assertMet("engine activated");
        awaitIdle();
    }

    /// The apply worker, recorded by the blocking task so the test can tell WHERE it is rather than that it has started.
    private final AtomicReference<Thread> blockedWorker = new AtomicReference<>();

    private void blockedInTheCallUnderTest(CountDownLatch entered, CountDownLatch release) {
        blockedWorker.set(Thread.currentThread());
        entered.countDown();

        try {
            // a direct call, not a lambda: the first lambda on a cold JVM bootstraps a call site (class generation,
            // seconds on a loaded runner) and a sampler that fires then sees the bootstrap, not this method (#2165)
            release.await();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /// Returns only once the worker is PARKED inside [#blockedInTheCallUnderTest]: `entered` says the task started, not
    /// that it reached the blocking call. Sampling before that (CI run 38189775550) captured the JDK's lambda
    /// bootstrap frames and the assertion that the report names the blocking call failed.
    private void awaitParkedInTheCall(CountDownLatch entered) throws InterruptedException {
        assertThat(entered.await(5, TimeUnit.SECONDS)).as("the blocking task started").isTrue();
        var deadline = System.nanoTime() + timeSpan(10).seconds().nanos();

        while (System.nanoTime() < deadline) {
            var worker = blockedWorker.get();

            if (worker.getState() == Thread.State.WAITING && inTheBlockingCall(worker)) {
                return;
            }

            Thread.sleep(5);
        }

        throw new AssertionError("the worker never parked inside the blocking call: " + java.util.Arrays.toString(blockedWorker.get().getStackTrace()));
    }

    private static boolean inTheBlockingCall(Thread worker) {
        return java.util.Arrays.stream(worker.getStackTrace()).anyMatch(frame -> frame.getMethodName().equals("blockedInTheCallUnderTest"));
    }

    /// Twice: a task may enqueue a follow-up on the same worker (a round-2 quorum enqueues the Decision it made),
    /// and the first settle is already queued ahead of it.
    private void awaitIdle() throws InterruptedException {
        engine.settleForTesting().await(timeSpan(5).seconds());
        engine.settleForTesting().await(timeSpan(5).seconds());
    }

    private static final class RecordingMetrics implements ConsensusMetrics {
        final AtomicReference<LongSupplier> oldestPendingAgeMs = new AtomicReference<>();
        final AtomicReference<LongSupplier> consecutiveEmptySlots = new AtomicReference<>();
        final AtomicReference<Supplier<Option<String>>> firstChoiceBatchId = new AtomicReference<>();
        final AtomicInteger applyTimeouts = new AtomicInteger();
        final AtomicInteger pendingBatches = new AtomicInteger(-1);

        @Override public void registerProposalConvergenceProbes(NodeId nodeId,
                                                                LongSupplier consecutiveEmptySlotsWithPending,
                                                                Supplier<Option<String>> firstChoice) {
            consecutiveEmptySlots.set(consecutiveEmptySlotsWithPending);
            firstChoiceBatchId.set(firstChoice);
        }

        @Override public void recordApplyTimeout(NodeId nodeId) {
            applyTimeouts.incrementAndGet();
        }

        @Override public void registerOldestPendingBatchAgeProbe(NodeId nodeId, LongSupplier ageMs) {
            oldestPendingAgeMs.set(ageMs);
        }

        @Override public void recordDecision(NodeId nodeId, Phase phase, StateValue stateValue) {}

        @Override public void recordProposal(NodeId nodeId, Phase phase) {}

        @Override public void recordVoteRound1(NodeId nodeId, Phase phase, StateValue stateValue) {}

        @Override public void recordVoteRound2(NodeId nodeId, Phase phase, StateValue stateValue) {}

        @Override public void recordSyncAttempt(NodeId nodeId, boolean success) {}

        @Override public void updatePendingBatches(NodeId nodeId, int count) {
            pendingBatches.set(count);
        }
    }
}
