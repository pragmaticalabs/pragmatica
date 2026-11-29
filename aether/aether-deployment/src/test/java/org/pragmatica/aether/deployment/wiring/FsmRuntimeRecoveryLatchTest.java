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

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/// #3886 round 2, the recovery of `FsmRuntime` itself (the one place both FSMs share), driven through a stub FSM and a manual clock.
///
/// R2 (CTO ruling 3: no latch outlives a throw) has a TRIPWIRE (enabled, asserts what the code does TODAY, its message names the real test to
/// enable) and the real assertion beside it as a `@Disabled` test over the same scenario.
class FsmRuntimeRecoveryLatchTest {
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

            return Unit.unit();
        }

        @Override
        Unit rederive() {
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
}
