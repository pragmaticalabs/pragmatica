// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/// #3886 round 2, the recovery of `FsmRuntime` itself (the one place both FSMs share), driven through a stub FSM and a manual clock.
///
/// R2 (ruling 3: no latch outlives a throw) has its real assertion here. R4, the episode of a persistent failure, is pinned at the event stream in
/// `ClusterFsmFailureEpisodeEventStreamTest` of the node module. A PIN is an enabled test of behaviour that is correct and that a planted bug (a02, a03,
/// a05, a06, a08, a13, a16, a17 of the v3886b matrix) used to survive.
class FsmRuntimeRecoveryLatchTest {
    private static final long PERIOD = FsmRuntime.RECOVERY_DELAY_MS;

    static final class OnceThrowingClock implements FsmTimers.TimerService {
        final ManualTimerService delegate = new ManualTimerService();
        final AtomicBoolean throwNext = new AtomicBoolean(true);

        @Override
        public Runnable schedule(Runnable body, long delayMs) {
            if (throwNext.compareAndSet(true, false)) {
                throw new RejectedExecutionException("injected: the scheduler refuses once (v3886a)");
            }

            return delegate.schedule(body, delayMs);
        }
    }

    static final class Failing extends FsmRuntime<String, String, Unit> {
        final List<String> steps = Collections.synchronizedList(new ArrayList<>());
        final List<String> failed = Collections.synchronizedList(new ArrayList<>());
        /// Calls of `rederive()`: the repair itself, whether or not the operator is told.
        final AtomicInteger rederiveCalls = new AtomicInteger();
        /// While set, `stepFailed` (the operator's FAILED) throws, as a sink that refuses would.
        volatile boolean stepFailedThrows;
        /// While set, the entry throws, so the failed item is an `Entry`, which `itemName` names by its class.
        volatile boolean entryThrows;
        /// While set, `rederive()` throws, as a repair that itself fails (R4: the repair's failure is not a step).
        volatile boolean rederiveThrows;
        /// Whether the FSM is active after a step, as the interpreters report it to `stepCommitted`: false models Dormant.
        volatile boolean live = true;
        /// Calls of `episodeClosed()`: RECOVERED events.
        final AtomicInteger closed = new AtomicInteger();

        Failing(FsmTimers.TimerService clock) {
            super("deploy-fsm-v3886a", clock);
        }

        @Override
        Unit step(String input) {
            if (input.startsWith("fail")) {
                throw new IllegalStateException("injected step failure (v3886a)");
            }

            steps.add(input);

            return stepCommitted(live);
        }

        @Override
        Unit entry(boolean reconcile) {
            if (entryThrows) {
                throw new IllegalStateException("injected entry failure (v3886c)");
            }

            return stepCommitted(live);
        }

        @Override
        Unit fired(String id, Unit attachment) {
            return Unit.unit();
        }

        @Override
        Unit count(String input, String result) {
            return Unit.unit();
        }

        @Override
        Unit closing() {
            return Unit.unit();
        }

        @Override
        Unit stepFailed(String input, Cause cause) {
            failed.add(input);
            if (stepFailedThrows) {
                throw new IllegalStateException("injected: the sink refuses the FAILED event (v3886c)");
            }

            return Unit.unit();
        }

        @Override
        Unit rederive() {
            rederiveCalls.incrementAndGet();
            if (rederiveThrows) {
                throw new IllegalStateException("injected: the repair fails (R4)");
            }

            return Unit.unit();
        }

        @Override
        Unit episodeClosed() {
            closed.incrementAndGet();

            return Unit.unit();
        }
    }

    private static void awaitStep(Failing fsm, String marker) {
        fsm.deliver(marker);
        await().atMost(Duration.ofSeconds(10)).until(() -> fsm.steps.contains(marker));
    }

    // -- R2: the repair's own latch (ruling 3: no latch outlives a throw) -------------------------------------------------------------------

    /// The first recovery's schedule throws, then a second failure arrives. Returns the recoveries armed after the second failure.
    private static int recoveriesArmedAfterASecondFailure() {
        var clock = new OnceThrowingClock();
        var fsm = new Failing(clock);

        fsm.start();
        try {
            fsm.deliver("fail-1");
            awaitStep(fsm, "ok-1");

            assertThat(clock.throwNext.get()).as("control: the first recovery schedule threw").isFalse();

            fsm.deliver("fail-2");
            awaitStep(fsm, "ok-2");

            assertThat(fsm.failed).as("control: the second failure reached the runtime").isNotEmpty();

            return clock.delegate.entries.size();
        } finally {
            fsm.close();
        }
    }

    @Test
    void aRecoveryScheduleThatThrows_aLaterFailure_stillSchedulesARecovery() {
        assertThat(recoveriesArmedAfterASecondFailure())
            .as("a failure after a recovery schedule that threw must still arm a recovery; recoveryPending latched instead")
            .isEqualTo(1);
    }

    // -- R4: one failure episode, closed only by a successful live step after the repair (ruling 2, invariant E) -----------------------------

    /// A failure while Dormant, its recovery, and a step while still Dormant: nothing closes. Then the FSM is live and one step closes it, once.
    @Test
    void aStepWhileDormant_closesNoEpisode_theFirstLiveStepAfterTheRepair_closesItOnce() {
        var clock = new ManualTimerService();
        var fsm = new Failing(clock);

        fsm.live = false;
        fsm.start();
        try {
            fsm.deliver("fail-1");
            awaitStep(fsm, "ok-1");
            clock.advance(PERIOD);
            awaitStep(fsm, "ok-2");

            assertThat(fsm.rederiveCalls.get()).as("control: the recovery ran").isEqualTo(1);
            assertThat(fsm.closed.get()).as("a recovery that ran and a step while Dormant close nothing").isZero();

            fsm.live = true;
            awaitStep(fsm, "ok-3");
            await().atMost(Duration.ofSeconds(10)).until(() -> fsm.closed.get() == 1);
            awaitStep(fsm, "ok-4");

            assertThat(fsm.closed.get()).as("one successful live step closes the episode, once").isEqualTo(1);
        } finally {
            fsm.close();
        }
    }

    /// A step that succeeds BEFORE the repair ran proves nothing about the model the failure may have latched: the episode stays open.
    @Test
    void aSuccessBeforeTheRepair_closesNothing() {
        var clock = new ManualTimerService();
        var fsm = new Failing(clock);

        fsm.start();
        try {
            fsm.deliver("fail-1");
            awaitStep(fsm, "ok-1");
            awaitStep(fsm, "ok-2");

            assertThat(fsm.rederiveCalls.get()).as("control: the repair has not run").isZero();
            assertThat(fsm.closed.get()).as("a success before the repair closes nothing").isZero();
        } finally {
            fsm.close();
        }
    }

    /// The persistent failure is the ENTRY; an unrelated input succeeds after the repair, and again: the episode is not recovered by it (a poison tick is
    /// not cured because some other input succeeded between two ticks). The next successful entry closes it, once.
    @Test
    void aSuccessOfAnotherKind_closesNothing_aSuccessOfTheKindThatFailed_closesIt() {
        var clock = new ManualTimerService();
        var fsm = new Failing(clock);

        fsm.entryThrows = true;
        fsm.start();
        try {
            fsm.requestEntry(false);
            awaitStep(fsm, "ok-1");
            clock.advance(PERIOD);
            awaitStep(fsm, "ok-2");
            awaitStep(fsm, "ok-3");

            assertThat(fsm.rederiveCalls.get()).as("control: the repair ran").isEqualTo(1);
            assertThat(fsm.closed.get()).as("an unrelated input that succeeded after the repair does not recover an entry that keeps failing").isZero();

            fsm.entryThrows = false;
            fsm.requestEntry(false);
            await().atMost(Duration.ofSeconds(10)).until(() -> fsm.closed.get() == 1);
            awaitStep(fsm, "ok-4");

            assertThat(fsm.closed.get()).as("the entry that succeeds closes the episode, once").isEqualTo(1);
            assertThat(fsm.failed).as("control: the one episode was reported once").hasSize(1);
        } finally {
            fsm.close();
        }
    }

    /// The repair fails twice while the entry is what failed: the repair's failure reports nothing and does not change what the episode waits for, so an
    /// unrelated step still closes nothing and the entry that succeeds closes it, once.
    @Test
    void aFailedRepair_keepsTheAwaitedKind_andReportsNothing() {
        var clock = new ManualTimerService();
        var fsm = new Failing(clock);

        fsm.entryThrows = true;
        fsm.rederiveThrows = true;
        fsm.start();
        try {
            fsm.requestEntry(false);
            awaitStep(fsm, "ok-1");
            await().atMost(Duration.ofSeconds(10)).until(() -> fsm.failed.size() == 1);
            clock.advance(PERIOD);
            await().atMost(Duration.ofSeconds(10)).until(() -> fsm.rederiveCalls.get() == 1);
            awaitStep(fsm, "ok-2");
            clock.advance(PERIOD);
            await().atMost(Duration.ofSeconds(10)).until(() -> fsm.rederiveCalls.get() == 2);
            fsm.rederiveThrows = false;
            awaitStep(fsm, "ok-3");
            clock.advance(PERIOD);
            await().atMost(Duration.ofSeconds(10)).until(() -> fsm.rederiveCalls.get() == 3);
            awaitStep(fsm, "ok-4");

            assertThat(fsm.rederiveCalls.get()).as("control: the repair failed twice, then ran").isEqualTo(3);
            assertThat(fsm.failed).as("the repair's failures are inside the episode: one FAILED").hasSize(1);
            assertThat(fsm.closed.get()).as("an unrelated step after the repair does not close an episode awaiting the entry").isZero();

            fsm.entryThrows = false;
            fsm.requestEntry(false);
            await().atMost(Duration.ofSeconds(10)).until(() -> fsm.closed.get() == 1);

            assertThat(fsm.closed.get()).as("the entry that succeeds closes the episode, once").isEqualTo(1);
        } finally {
            fsm.close();
        }
    }

    /// The FAILED report was lost (the sink threw), so the episode is still CLEAR when the repair fails: that failure reports, and the episode then waits
    /// for any live step, which closes it once the repair has run.
    @Test
    void aFailedRepairOnAClearEpisode_reports_andAnyLiveStepAfterTheRepairCloses() {
        var clock = new ManualTimerService();
        var fsm = new Failing(clock);

        fsm.stepFailedThrows = true;
        fsm.rederiveThrows = true;
        fsm.start();
        try {
            fsm.deliver("fail-1");
            awaitStep(fsm, "ok-1");
            fsm.stepFailedThrows = false;
            clock.advance(PERIOD);
            await().atMost(Duration.ofSeconds(10)).until(() -> fsm.rederiveCalls.get() == 1);
            awaitStep(fsm, "ok-2");
            await().atMost(Duration.ofSeconds(10)).until(() -> fsm.failed.size() == 2);

            assertThat(fsm.failed).as("the lost report and the failed repair each reported: the episode was CLEAR both times").hasSize(2);

            fsm.rederiveThrows = false;
            clock.advance(PERIOD);
            await().atMost(Duration.ofSeconds(10)).until(() -> fsm.rederiveCalls.get() == 2);
            awaitStep(fsm, "ok-3");
            await().atMost(Duration.ofSeconds(10)).until(() -> fsm.closed.get() == 1);

            assertThat(fsm.closed.get()).as("the repair that ran and the live step after it close the episode, once").isEqualTo(1);
        } finally {
            fsm.close();
        }
    }

    /// An item that runs no step (a drain marker) changes nothing, in either state: CLEAR stays CLEAR and OPEN stays OPEN(entry), with the event counts as
    /// they were, even after the repair ran. OPEN's state is read by consequence: an unrelated step still closes nothing, the entry still closes it.
    @Test
    void anItemThatRunsNoStep_changesNeitherStateNorEventCount_inClearOrOpen() throws Exception {
        var clock = new ManualTimerService();
        var fsm = new Failing(clock);

        fsm.start();
        try {
            fsm.drain().await();
            awaitStep(fsm, "ok-0");

            assertThat(fsm.closed.get()).as("CLEAR: an idle item and a step close nothing").isZero();
            assertThat(fsm.failed).as("CLEAR: an idle item reports nothing").isEmpty();

            fsm.entryThrows = true;
            fsm.requestEntry(false);
            awaitStep(fsm, "ok-1");
            clock.advance(PERIOD);
            await().atMost(Duration.ofSeconds(10)).until(() -> fsm.rederiveCalls.get() == 1);
            fsm.drain().await();

            assertThat(fsm.closed.get()).as("OPEN, repair ran: an idle item closes nothing").isZero();
            assertThat(fsm.failed).as("OPEN: an idle item reports nothing").hasSize(1);

            awaitStep(fsm, "ok-2");

            assertThat(fsm.closed.get()).as("OPEN is still OPEN(entry) after the idle item: an unrelated step closes nothing").isZero();

            fsm.entryThrows = false;
            fsm.requestEntry(false);
            await().atMost(Duration.ofSeconds(10)).until(() -> fsm.closed.get() == 1);

            assertThat(fsm.failed).as("the one episode was reported once").hasSize(1);
        } finally {
            fsm.close();
        }
    }

    /// Failures inside an open episode, before and after its repair, report nothing: ONE FAILED for the episode.
    @Test
    void failuresInsideAnOpenEpisode_reportOnce() {
        var clock = new ManualTimerService();
        var fsm = new Failing(clock);

        fsm.start();
        try {
            fsm.deliver("fail-1");
            fsm.deliver("fail-2");
            awaitStep(fsm, "ok-1");
            clock.advance(PERIOD);
            fsm.deliver("fail-3");
            awaitStep(fsm, "ok-2");

            assertThat(fsm.rederiveCalls.get()).as("control: the repair ran between the failures").isEqualTo(1);
            assertThat(fsm.failed).as("one episode, one FAILED, however many inputs failed in it").hasSize(1);
        } finally {
            fsm.close();
        }
    }

    /// Episode table, OPEN(k) + a step of ANOTHER kind failed -> OPEN(its kind): an input fails, then the entry fails inside the same episode. The
    /// episode now awaits the entry: a successful input after the repair closes nothing, the successful entry closes it, once (v3886d mutant vi).
    @Test
    void anInputFailsThenAnEntryFails_theEpisodeAwaitsTheLatestFailedKind() {
        var clock = new ManualTimerService();
        var fsm = new Failing(clock);

        fsm.start();
        try {
            fsm.deliver("fail-1");
            await().atMost(Duration.ofSeconds(10)).until(() -> fsm.failed.size() == 1);
            fsm.entryThrows = true;
            fsm.requestEntry(false);
            awaitStep(fsm, "ok-0");
            clock.advance(PERIOD);
            await().atMost(Duration.ofSeconds(10)).until(() -> fsm.rederiveCalls.get() == 1);
            awaitStep(fsm, "ok-1");

            assertThat(fsm.rederiveCalls.get()).as("control: the repair ran").isEqualTo(1);
            assertThat(fsm.closed.get()).as("a successful input closes nothing: the episode awaits the entry that failed last").isZero();

            fsm.entryThrows = false;
            fsm.requestEntry(false);
            await().atMost(Duration.ofSeconds(10)).until(() -> fsm.closed.get() == 1);
            awaitStep(fsm, "ok-2");

            assertThat(fsm.closed.get()).as("the entry that succeeds closes the episode, once").isEqualTo(1);
            assertThat(fsm.failed).as("control: the entry's failure inside the episode reported nothing").hasSize(1);
        } finally {
            fsm.close();
        }
    }

    // -- R7 pins: planted bugs the v3886b matrix survived -----------------------------------------------------------------------------------

    /// a02 (guard forced true: no recovery is ever armed) and a03 (guard never set: one recovery per failure): two failures inside one period arm ONE.
    @Test
    void twoFailuresInOnePeriod_armOneRecovery_andRunItOnce() {
        var clock = new ManualTimerService();
        var fsm = new Failing(clock);

        fsm.start();
        try {
            fsm.deliver("fail-1");
            fsm.deliver("fail-2");
            awaitStep(fsm, "ok-1");

            assertThat(fsm.steps).as("control: both failing inputs were handled before the barrier step").containsExactly("ok-1");
            assertThat(clock.entries).as("one recovery armed for two failures in one period").hasSize(1);

            clock.advance(PERIOD);
            awaitStep(fsm, "ok-2");

            assertThat(fsm.rederiveCalls.get()).as("the one recovery ran once").isEqualTo(1);
        } finally {
            fsm.close();
        }
    }

    /// a05 (delay 0) and a06 (delay 1 ms): the node's recovery is armed one `RECOVERY_DELAY_MS` out, and nothing re-derives a millisecond early.
    @Test
    void aFailure_armsTheRecoveryOneRecoveryDelayOut_andItRunsNotEarlier() {
        var clock = new ManualTimerService();
        var fsm = new Failing(clock);

        fsm.start();
        try {
            fsm.deliver("fail-1");
            awaitStep(fsm, "ok-1");

            assertThat(clock.entries).as("control: one recovery armed").hasSize(1);
            assertThat(clock.entries.getFirst().delayMs).as("the recovery is armed RECOVERY_DELAY_MS out (the node's period)").isEqualTo(PERIOD);

            clock.advance(PERIOD - 1);
            awaitStep(fsm, "ok-2");

            assertThat(fsm.rederiveCalls.get()).as("nothing re-derives before the period has passed").isZero();

            clock.advance(1);
            awaitStep(fsm, "ok-3");

            assertThat(fsm.rederiveCalls.get()).as("the recovery runs when the period has passed").isEqualTo(1);
        } finally {
            fsm.close();
        }
    }

    /// a08 (event before schedule): a sink that refuses the FAILED event must not cost the repair.
    @Test
    void aFailedEventThatThrows_theRecoveryIsStillArmed() {
        var clock = new ManualTimerService();
        var fsm = new Failing(clock);

        fsm.stepFailedThrows = true;
        fsm.start();
        try {
            fsm.deliver("fail-1");
            awaitStep(fsm, "ok-1");

            assertThat(fsm.failed).as("control: stepFailed was reached and threw").hasSize(1);
            assertThat(clock.entries).as("the recovery was armed before the event, so the throw did not cost it").hasSize(1);
        } finally {
            fsm.close();
        }
    }

    /// a06 (`RECOVERY_DELAY_MS` = 1 ms): the pacing tests above are written against the constant, so they follow it down to a hot loop; the VALUE is
    /// pinned here, at the cluster's default tick (`Timing.DEFAULT`, 30 s).
    @Test
    void theRecoveryPeriod_isThirtySeconds() {
        assertThat(FsmRuntime.RECOVERY_DELAY_MS).as("the node's recovery period is 30 s, the same as the cluster's default tick: not a hot loop").isEqualTo(30_000L);
    }

    /// a13 (`cancelRecovery` dropped from the shutdown): closing the runtime cancels the recovery it armed.
    @Test
    void closingTheRuntime_cancelsTheArmedRecovery() {
        var clock = new ManualTimerService();
        var fsm = new Failing(clock);

        fsm.start();
        fsm.deliver("fail-1");
        awaitStep(fsm, "ok-1");

        assertThat(clock.entries).as("control: one recovery armed").hasSize(1);
        assertThat(clock.entries.getFirst().cancelled).as("control: not cancelled while the runtime runs").isFalse();

        fsm.close();

        assertThat(clock.entries.getFirst().cancelled).as("close cancels the armed recovery").isTrue();
    }

    /// The name the FAILED event gives the one item that failed, in a runtime of its own (one failure per runtime: the name of a later failure of
    /// the same episode is not the question).
    private static String failedNameOf(Consumer<Failing> failure) {
        var fsm = new Failing(new ManualTimerService());

        fsm.entryThrows = true;
        fsm.start();
        try {
            failure.accept(fsm);
            await().atMost(Duration.ofSeconds(10)).until(() -> !fsm.failed.isEmpty());

            return fsm.failed.getFirst();
        } finally {
            fsm.close();
        }
    }

    /// a16 (default name ""), a17 (`Kv` case dropped to the default): the FAILED event names the failed input: an `Input` and a `Kv` by the input's class,
    /// anything else by the item's class.
    @Test
    void theFailedEvent_namesAnInputByItsClass() {
        assertThat(failedNameOf(fsm -> fsm.deliver("fail-input"))).isEqualTo("String");
    }

    @Test
    void theFailedEvent_namesAKvInputByItsClass() {
        assertThat(failedNameOf(fsm -> fsm.deliverKv("fail-kv", 1L, false))).isEqualTo("String");
    }

    @Test
    void theFailedEvent_namesAnyOtherItemByItsItemClass() {
        assertThat(failedNameOf(fsm -> fsm.requestEntry(false))).isEqualTo("Entry");
    }
}
