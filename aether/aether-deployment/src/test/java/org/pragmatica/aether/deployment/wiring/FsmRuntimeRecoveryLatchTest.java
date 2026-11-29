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

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/// #3886 round 2, the recovery of `FsmRuntime` itself (the one place both FSMs share), driven through a stub FSM and a manual clock.
///
/// Two kinds of test sit here. A TRIPWIRE asserts what the code does TODAY for a defect the CTO ruled on (R2: the `recoveryPending` latch; R4, the episode of a
/// persistent failure, is pinned at the event stream in `ClusterFsmFailureEpisodeEventStreamTest` of the node module); the real assertion sits beside it as a `@Disabled` test with the same scenario, and the tripwire's message
/// says which one to enable. A PIN is an enabled test of behaviour that is correct today and that a planted bug (a02, a03, a05, a06, a08, a13,
/// a16, a17 of the v3886b matrix) used to survive.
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

        Failing(FsmTimers.TimerService clock) {
            super("deploy-fsm-v3886a", clock);
        }

        @Override
        Unit step(String input) {
            if (input.startsWith("fail")) {
                throw new IllegalStateException("injected step failure (v3886a)");
            }

            steps.add(input);

            return Unit.unit();
        }

        @Override
        Unit entry(boolean reconcile) {
            if (entryThrows) {
                throw new IllegalStateException("injected entry failure (v3886c)");
            }

            return Unit.unit();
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

            return Unit.unit();
        }

        @Override
        Unit rederived() {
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
    void aRecoveryScheduleThatThrows_tripwire_recoveryPendingStillLatches() {
        assertThat(recoveriesArmedAfterASecondFailure())
            .as("TRIPWIRE #3886 R2: recoveryPending is still set before clock.schedule, so a throwing schedule latches it and no recovery is armed. "
                + "When the latch is fixed this fails with 1: delete this test and enable aRecoveryScheduleThatThrows_aLaterFailure_stillSchedulesARecovery")
            .isZero();
    }

    @Disabled("#3886 R2 (CTO ruling 3): enable when recoveryPending cannot outlive a throwing schedule; delete aRecoveryScheduleThatThrows_tripwire_recoveryPendingStillLatches")
    @Test
    void aRecoveryScheduleThatThrows_aLaterFailure_stillSchedulesARecovery() {
        assertThat(recoveriesArmedAfterASecondFailure())
            .as("a failure after a recovery schedule that threw must still arm a recovery; recoveryPending latched instead")
            .isEqualTo(1);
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
