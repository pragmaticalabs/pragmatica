// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.cluster.fsm2.Timing;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterEffect;
import org.pragmatica.aether.deployment.cluster.fsm2.RoutedEvent;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.testlogging.LogCapture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.ORDERS;

/// #3886: a failed step must leave the cluster FSM able to run the next pass, and must say so to the operator.
///
/// Every scenario runs through the production path (`ClusterRig`: the real `ClusterFsm`, `FsmMailbox`, `FsmTimers`, `ClusterFsmInterpreter`,
/// `Submitter`, `KVStore`) in production order: the failing step is the one the FSM itself queued, the next input is the timer the FSM itself armed.
/// Two throw windows are driven (`facts-f3886a.md` 0): M1, the step throws (the interpreter keeps the old state); M2, the dispatch throws after the
/// state was committed (the step's later effects, `Enqueue` among them, are dropped).
///
/// The repair is one recovery period (the tick, 30 s) after the failed step: the runtime re-derives the model from the committed store (`FsmRuntime`).
/// Each latch of the facts list has a test that drives the failure and then a tick period, and asserts what the latch used to block.
///
/// The M1 throw lands at the first line of `ClusterFsm#step` (the clock read): `ClusterFsm` is final and no seam reaches the inside of a pass
/// (`Settings#jitter` is read only from an input step). The kept state is the same wherever the throw lands, because the step's copy is discarded.
class ClusterFsmFailedStepLatchTest {
    /// Lane L7h: the leader heartbeat timer (1 s) is a step of its own; this test's controls count steps and injected failures under the
    /// manual clock, so its heartbeat interval lies far beyond every advance it makes.
    /// The waits here look as late as they did before the module's waits looked at once. NOT awaited by [ClusterRig#settle()], and relied on
    /// by these tests: the outcome of each answered submission has been delivered and stepped, so the planted fault has fired before the
    /// clock is moved.
    private static ClusterRig rig() {
        return new ClusterRig().lookingLate(Duration.ofMillis(100));
    }

    private static final Timing QUIET_HEARTBEAT = Timing.DEFAULT.withHeartbeatInterval(3_600_000L);

    private static final String PASSES = "aether_deployment_fsm_reconcile_passes_total";
    private static final String STEP_FAILED_LOG = "failed on an input and continues";
    private static final String FAILED = OperatorWarningCode.DEPLOYMENT_FSM_STEP_FAILED.code();
    private static final String RECOVERED = OperatorWarningCode.DEPLOYMENT_FSM_STEP_RECOVERED.code();
    private static final long TICK_MS = 30_000L;

    private static boolean writesGoals(List<KVCommand<AetherKey>> batch) {
        return batch.stream()
                    .anyMatch(command -> command instanceof KVCommand.LeaderTransaction<?, ?> tx
                                         && tx.mutations().stream().anyMatch(mutation -> mutation.key() instanceof AetherKey.SliceDesiredKey));
    }

    private static long goalBatches(ClusterRig rig) {
        return rig.cluster.applied.stream().filter(ClusterFsmFailedStepLatchTest::writesGoals).count();
    }

    private static long warnings(ClusterRig rig, String code) {
        synchronized (rig.sunk) {
            return rig.sunk.stream().filter(ClusterEffect.Warn.class::isInstance).map(ClusterEffect.Warn.class::cast).filter(warn -> warn.code().equals(code)).count();
        }
    }

    private static long failedSteps(LogCapture logs) {
        return logs.entries().stream().filter(line -> line.message().contains(STEP_FAILED_LOG)).count();
    }

    /// The POST_ACTIVATION timer (2 s) and then the TICK timer (30 s), each followed by a barrier so the consumer has handled what the timer queued.
    /// The recovery of a step that failed at time zero is due at the same 30 s as the first TICK.
    private static void postActivationThenTick(ClusterRig rig) {
        rig.clock.advance(2_000);
        rig.settle();
        rig.clock.advance(TICK_MS - 2_000);
        rig.settle();
    }

    // -- reconcileQueued, M1: the pass step throws (Reconcile.java:62 clears it on the step's copy) -----------------------------------------

    /// The first pass (the one `Rebuild` queued) throws; then the POST_ACTIVATION timer and the TICK arrive. Returns the passes that ran.
    private static long aPassStepThrows_thenATick(ClusterRig rig, LogCapture logs) {
        rig.failStepOf("Reconcile");
        rig.activateUnsettled();
        rig.awaitThat(() -> failedSteps(logs) == 1);
        rig.settle();

        assertThat(rig.countOf("Reconcile")).as("control: the failed step was the pass").isZero();
        assertThat((long) rig.counter(PASSES)).as("control: no pass ran before the recovery period").isZero();

        postActivationThenTick(rig);
        rig.settle();

        assertThat(failedSteps(logs)).as("control: exactly one step failed and the mailbox continued").isEqualTo(1);

        return (long) rig.counter(PASSES);
    }

    @Test
    void aPassStepThrows_thenATick_aPassRunsOnTheTick() {
        try (var logs = LogCapture.capture(FsmRuntime.class, Level.ALL, false);
             var rig = rig()) {
            assertThat(aPassStepThrows_thenATick(rig, logs)).as("a pass runs after a pass step failed").isGreaterThanOrEqualTo(1);
        }
    }

    // -- reconcileQueued, M2: the dispatch throws after the commit (Reconcile.java:35 sets it, the Enqueue effect is dropped) ----------------

    /// The `KvPut` step of a target commits `reconcileQueued = true`; its first effect throws in the sink, so the `Enqueue(Reconcile)` never leaves.
    /// Returns the passes that ran after that step.
    private static long aDispatchThrowsAfterTheCommit_thenATick(ClusterRig rig, LogCapture logs) {
        rig.activate();
        var before = (long) rig.counter(PASSES);

        rig.failNextSink();
        rig.target(ORDERS, 1);
        rig.settle();

        assertThat(rig.countOf("KvPut")).as("control: the KvPut step did not finish (its dispatch threw)").isZero();
        assertThat((long) rig.counter(PASSES) - before).as("control: no pass ran before the recovery period").isZero();

        postActivationThenTick(rig);
        rig.settle();

        assertThat(failedSteps(logs)).as("control: exactly one dispatch failed and the mailbox continued").isEqualTo(1);

        return (long) rig.counter(PASSES) - before;
    }

    @Test
    void aDispatchThrowsAfterTheCommit_thenATick_aPassRunsOnTheTick() {
        try (var logs = LogCapture.capture(FsmRuntime.class, Level.ALL, false);
             var rig = rig()) {
            assertThat(aDispatchThrowsAfterTheCommit_thenATick(rig, logs)).as("a pass runs after a step's dispatch failed").isGreaterThanOrEqualTo(1);
        }
    }

    // -- flushQueued, M1: the flush step throws (Outbox.java:209 clears it on the step's copy) ---------------------------------------------

    /// A target is committed; the pass derives the goal intents and queues a flush; the flush step throws. Then the timers (passes) run. Returns the
    /// goal batches the engine received.
    private static long aFlushStepThrows_thenTheTimers(ClusterRig rig, LogCapture logs, Consumer<ClusterRig> targetAndSettle) {
        // The second barrier is behind the activation's own pass, which the first one can overtake.
        rig.activate().settle();
        rig.failStepOf("Flush");
        targetAndSettle.accept(rig);

        assertThat(rig.countOf("Flush")).as("control: the failed step was the flush").isZero();
        assertThat(goalBatches(rig)).as("control: no goal was written before the recovery period").isZero();

        postActivationThenTick(rig);
        rig.awaitThat(() -> goalBatches(rig) >= 1);

        assertThat(failedSteps(logs)).as("control: exactly one step failed and the mailbox continued").isEqualTo(1);

        return goalBatches(rig);
    }

    @Test
    void aFlushStepThrows_thenTheTimers_theIntentsAreWritten() {
        try (var logs = LogCapture.capture(FsmRuntime.class, Level.ALL, false);
             var rig = rig()) {
            assertThat(aFlushStepThrows_thenTheTimers(rig, logs, r -> r.target(ORDERS, 2).settle())).as("the goal intents are written by a later flush")
                                                                                                    .isGreaterThanOrEqualTo(1);
        }
    }

    /// #4622: no barrier input can absorb a planted fault. The barrier is delivered from inside the pass step, so it is queued AHEAD of the flush that
    /// step enqueues; the fault still lands on the flush.
    @Test
    void aBarrierDeliveredInsideThePass_doesNotAbsorbTheFlushFault() {
        try (var logs = LogCapture.capture(FsmRuntime.class, Level.ALL, false);
             var rig = rig()) {
            assertThat(aFlushStepThrows_thenTheTimers(rig, logs, r -> r.targetSettledFromInsideThePass(ORDERS, 2))).as("the goal intents are written by a later flush")
                                                                                                                    .isGreaterThanOrEqualTo(1);
        }
    }

    // -- flushQueued, M2 with effect 3 of 3: the dispatch throws on the 2nd effect, the Enqueue(Flush) behind it is lost --------------------

    /// The pass step derives the goal intents and ends with `Enqueue(Flush)`; its 2nd sink effect throws, so that `Enqueue(Flush)` (effect 3 of the
    /// step's tail) is dropped after the state committed `flushQueued = true`. Returns the goal batches the engine received.
    private static long aPassDispatchThrowsOnItsSecondEffect_thenTheTimers(ClusterRig rig, LogCapture logs) {
        rig.activate();
        rig.failSinkOf("Reconcile", 2);
        rig.target(ORDERS, 2);
        rig.settle();

        assertThat(failedSteps(logs)).as("control: the pass dispatch failed on its second effect").isEqualTo(1);
        assertThat(goalBatches(rig)).as("control: the lost Enqueue(Flush) left the intents unwritten before the recovery period").isZero();

        postActivationThenTick(rig);
        rig.awaitThat(() -> goalBatches(rig) >= 1);

        return goalBatches(rig);
    }

    @Test
    void aPassDispatchThrowsOnItsSecondEffect_thenTheTimers_theLostFlushIsRederived() {
        try (var logs = LogCapture.capture(FsmRuntime.class, Level.ALL, false);
             var rig = rig()) {
            assertThat(aPassDispatchThrowsOnItsSecondEffect_thenTheTimers(rig, logs)).as("the intents whose Enqueue(Flush) was dropped are written").isGreaterThanOrEqualTo(1);
        }
    }

    // -- timers (the TICK chain), M1: the TICK step throws (Lifecycle.java:231 removes the timer, :247 re-arms it, both in the discarded step) ----

    /// The TICK step throws. Then two more tick periods pass. Returns the Timer steps that finished after the failed one.
    private static long aTickStepThrows_thenTwoTickPeriods(ClusterRig rig, LogCapture logs) {
        rig.activate();
        rig.clock.advance(2_000);
        rig.settle();
        rig.failNextStep();
        rig.clock.advance(TICK_MS - 2_000);
        rig.settle();

        var timersBefore = rig.countOf("Timer");
        var passesBefore = (long) rig.counter(PASSES);

        rig.clock.advance(TICK_MS);
        rig.settle();
        rig.clock.advance(TICK_MS);
        rig.settle();

        assertThat(failedSteps(logs)).as("control: exactly one step failed and the mailbox continued").isEqualTo(1);
        assertThat(timersBefore).as("control: only the POST_ACTIVATION timer finished before the failed TICK").isEqualTo(1);
        assertThat(passesBefore).as("control: the passes before the failed TICK were the activation's and the POST_ACTIVATION's").isEqualTo(2);

        return rig.countOf("Timer") - timersBefore;
    }

    @Test
    void aTickStepThrows_thenTwoTickPeriods_theTickFiresAgain() {
        try (var logs = LogCapture.capture(FsmRuntime.class, Level.ALL, false);
             var rig = new ClusterRig(QUIET_HEARTBEAT)) {
            assertThat(aTickStepThrows_thenTwoTickPeriods(rig, logs)).as("the new incarnation fires its POST_ACTIVATION and its TICK").isGreaterThanOrEqualTo(2);
        }
    }

    // -- a Rebuild that never arrived: the Activate step committed Rebuilding, the snapshot read threw -------------------------------------------

    @Test
    void aSnapshotReadThrowsOnActivation_thenATickPeriod_theFsmIsActive() {
        try (var rig = rig()) {
            rig.failNextSnapshot = true;
            rig.activate();

            assertThat(rig.isActive()).as("control: the failed snapshot read left the FSM resting in Rebuilding").isFalse();

            rig.clock.advance(TICK_MS);
            rig.settle();
            rig.awaitThat(rig::isActive);

            assertThat(rig.isActive()).as("the recovery re-read the snapshot and delivered the Rebuild").isTrue();
        }
    }

    /// The snapshot read of the recovery itself throws too, while the FSM still rests in Rebuilding: that is a failed item like any other, it schedules the
    /// next recovery, and the one after it delivers the Rebuild.
    @Test
    void theRecoverysOwnSnapshotReadThrowsWhileRebuilding_thenTwoTickPeriods_theFsmIsActive() {
        try (var logs = LogCapture.capture(FsmRuntime.class, Level.ALL, false);
             var rig = rig()) {
            rig.failNextSnapshot = true;
            rig.failMoreSnapshots = 1;
            rig.activate();
            rig.clock.advance(TICK_MS);
            rig.settle();

            assertThat(rig.isActive()).as("control: the recovery's own read failed, the FSM still rests in Rebuilding").isFalse();
            assertThat(failedSteps(logs)).as("control: the activation and the first recovery failed").isEqualTo(2);

            rig.clock.advance(TICK_MS);
            rig.settle();
            rig.awaitThat(rig::isActive);

            assertThat(rig.isActive()).as("the next recovery delivered the Rebuild").isTrue();
        }
    }

    // -- the operator-visible event of a failed pass ---------------------------------------------------------------------------------------

    /// The first pass throws. Returns the `Warn` effects the sink received (the cluster FSM's operator channel: `EffectTranslator` raises them) with
    /// the failure code, before the recovery period ran.
    private static long aFailedPass_warnings(ClusterRig rig, LogCapture logs) {
        rig.failStepOf("Reconcile");
        rig.activateUnsettled();
        rig.awaitThat(() -> failedSteps(logs) == 1);
        rig.settle();

        assertThat(rig.countOf("Reconcile")).as("control: the failed step was the pass").isZero();

        return warnings(rig, FAILED);
    }

    @Test
    void aPassFails_theOperatorGetsAnEvent() {
        try (var logs = LogCapture.capture(FsmRuntime.class, Level.ALL, false);
             var rig = rig()) {
            assertThat(aFailedPass_warnings(rig, logs)).as("a failed pass emits an operator-visible event, not only a log line").isEqualTo(1);
            assertThat(warnings(rig, RECOVERED)).as("the event stays open until a successful step closes it").isZero();

            rig.clock.advance(TICK_MS);
            rig.settle();
            rig.clock.advance(TICK_MS);
            rig.settle();
            rig.awaitThat(() -> warnings(rig, RECOVERED) == 1);

            assertThat(warnings(rig, FAILED)).as("the re-derivation itself did not fail").isEqualTo(1);
        }
    }

    // -- a poison pass: it throws on every TICK ------------------------------------------------------------------------------------------------

    /// Every pass throws in its dispatch (after its commit). The FSM keeps stepping each TICK and each recovery, one event for the whole episode (R4), and
    /// when the poison is gone the next TICK runs a pass: nothing wedged.
    @Test
    void aPoisonPassThrowsOnEveryTick_theFsmKeepsTrying_andRunsAPassOnceTheCauseIsGone() {
        try (var logs = LogCapture.capture(FsmRuntime.class, Level.ALL, false);
             var rig = rig()) {
            rig.activate();
            var passesBefore = (long) rig.counter(PASSES);

            rig.poison(PASSES);
            postActivationThenTick(rig);
            rig.clock.advance(TICK_MS);
            rig.settle();
            rig.clock.advance(TICK_MS);
            rig.settle();
            rig.settle();

            assertThat(failedSteps(logs)).as("a pass failed at the POST_ACTIVATION, at each TICK and at the recovery's own pass").isGreaterThanOrEqualTo(4);
            assertThat(warnings(rig, FAILED)).as("one episode, one event, however many steps failed in it (R4)").isEqualTo(1);
            assertThat(warnings(rig, RECOVERED)).as("a recovery that ran is not a recovered episode: the poison is still on (R4)").isZero();
            assertThat((long) rig.counter(PASSES)).as("control: no pass completed under the poison").isEqualTo(passesBefore);

            rig.unpoison();
            rig.clock.advance(TICK_MS);
            rig.settle();
            rig.awaitThat(() -> (long) rig.counter(PASSES) > passesBefore);

            assertThat((long) rig.counter(PASSES)).as("the poison is gone and the next TICK ran a pass: the FSM did not wedge").isGreaterThan(passesBefore);
        }
    }
}
