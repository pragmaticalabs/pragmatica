// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.loadbalancer;

import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.OwnerLifetime;
import org.pragmatica.utility.react.ReactExecutor;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.utility.warning.OperatorWarnings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Unit.unit;


/// Sends the load balancer the state one leadership wants now, never a single change (#4548).
///
/// One call at a time, apart from a call already given up. [#stateChanged] sends at once when no call is running; changes during a
/// call lead to exactly one call after it.
///
/// FER: a call that failed, or had no answer within [#ANSWER_BOUND], is repeated with the state of that moment, after 10 s doubling to
/// 5 min, without end while this leadership lasts. A change does not wait for that timer. A call given up may still
/// change the balancer after a newer one, also when it fails (it may have done a part), so its late answer counts as a change.
/// The second failure in a row raises `load-balancer-update-failed`; the next success or [#close] raises its recovery. The three durations and the second failure are guesses: provider answer times would settle them.
///
/// Every field is read and written under `lock`. A warning is raised under it too, so a recovery cannot pass its warning.
final class BalancerStateSender {
    static final TimeSpan ANSWER_BOUND = TimeSpan.timeSpan(30).seconds();
    private static final Logger log = LoggerFactory.getLogger(BalancerStateSender.class);
    private static final Cause NO_ANSWER = Causes.cause("no answer within " + ANSWER_BOUND.millis() + " ms");
    private static final String SUBJECT = "load-balancer";
    private static final int WARN_AT = 2;
    private static final long RETRY_BASE_SECONDS = 10L;
    private static final long RETRY_CAP_SECONDS = 300L;
    /// 10 s doubled five times is past the cap; without this bound the shift would wrap after 60 failures.
    private static final int MAX_DOUBLINGS = 5;

    private final ReactExecutor react;
    private final OwnerLifetime lifetime;
    private final Supplier<OperatorWarningSink> warnings;
    private final Supplier<Promise<Unit>> sendWantedState;
    private final ReentrantLock lock = new ReentrantLock();
    private boolean changed;
    private boolean running;
    /// The number of the latest call: an answer or a timer of an earlier one is told by it.
    private long latest;
    private int failures;
    /// The bound of the running call, or the repeat of the failed one.
    private Option<OwnerLifetime.Handle> timer = Option.none();

    private BalancerStateSender(ReactExecutor react,
                                OwnerLifetime lifetime,
                                Supplier<OperatorWarningSink> warnings,
                                Supplier<Promise<Unit>> sendWantedState) {
        this.react = react;
        this.lifetime = lifetime;
        this.warnings = warnings;
        this.sendWantedState = sendWantedState;
    }

    /// `sendWantedState` builds the state when it is called and hands it to the provider; it runs on `react`, behind its gate.
    static BalancerStateSender balancerStateSender(ReactExecutor react,
                                                   OwnerLifetime lifetime,
                                                   Supplier<OperatorWarningSink> warnings,
                                                   Supplier<Promise<Unit>> sendWantedState) {
        return new BalancerStateSender(react, lifetime, warnings, sendWantedState);
    }

    /// Call it after the change is visible to `sendWantedState`.
    Unit stateChanged() {
        return locked(this::markChanged);
    }

    /// The end of the leadership: nothing is sent after it, except by a call that was just being handed to the provider. An open
    /// warning is closed because the next leader sends the whole state.
    Unit close() {
        return locked(this::end);
    }

    private Unit locked(Runnable step) {
        lock.lock();
        try {
            step.run();
        } finally {
            lock.unlock();
        }

        return unit();
    }

    @Contract
    private void end() {
        lifetime.end();
        running = false;
        settle("this node no longer manages the balancer, the next leader sends the whole state");
    }

    @Contract
    private void markChanged() {
        changed = true;
        sendIfChanged();
    }

    @Contract
    private void sendIfChanged() {
        if (changed && !running && !lifetime.isEnded()) {
            send();
        }
    }

    /// The bound is armed before the hand-over, so a call the gate drops is repeated too. The hand-over is last: an inline
    /// executor answers inside it.
    @Contract
    private void send() {
        var call = ++latest;

        changed = false;
        running = true;
        arm(ANSWER_BOUND, () -> giveUp(call));
        react.react("load balancer state", () -> run(call));
    }

    @Contract
    private void run(long call) {
        if (isRunning(call)) {
            sendWantedState.get().withResult(result -> locked(() -> answered(call, result)));
        }
    }

    private boolean isRunning(long call) {
        lock.lock();
        try {
            return running && call == latest;
        } finally {
            lock.unlock();
        }
    }

    /// A bound that fires past its cancel is no answer of the provider and does nothing.
    @Contract
    private void giveUp(long call) {
        if (isRunning(call)) {
            answered(call, NO_ANSWER.result());
        }
    }

    /// A late failure of the latest call needs no call at once: its repeat is armed.
    @Contract
    private void answered(long call, Result<Unit> result) {
        if (running && call == latest) {
            running = false;
            disarm();
            result.onSuccess(_ -> accepted()).onFailure(this::failed);
        } else if (call != latest || result.isSuccess()) {
            markChanged();
        }
    }

    @Contract
    private void accepted() {
        settle("the provider accepted the present state");
        sendIfChanged();
    }

    /// The warning comes before the next call, whose success would settle it.
    @Contract
    private void failed(Cause cause) {
        var call = latest;

        failures++;
        log.error("Failed to update the load balancer (failure {} in a row): {}", failures, cause.message());
        raiseAtSecondFailure(cause);
        arm(retryDelay(failures), () -> repeat(call));
        sendIfChanged();
    }

    @Contract
    private void raiseAtSecondFailure(Cause cause) {
        if (failures == WARN_AT) {
            OperatorWarnings.raise(log,
                                   warnings.get(),
                                   OperatorWarningCode.LOAD_BALANCER_UPDATE_FAILED,
                                   SUBJECT,
                                   "The load balancer may hold departed nodes or miss serving ones: two updates in a row failed, the update is repeated: {}",
                                   cause);
        }
    }

    @Contract
    private void settle(String reason) {
        if (failures >= WARN_AT) {
            OperatorWarnings.raise(log,
                                   warnings.get(),
                                   OperatorWarningCode.LOAD_BALANCER_UPDATE_SETTLED,
                                   SUBJECT,
                                   "The failed load balancer update ended: {}",
                                   reason);
        }

        failures = 0;
    }

    /// A repeat that fires past its cancel finds a newer call and does nothing.
    @Contract
    private void repeat(long call) {
        if (call == latest) {
            markChanged();
        }
    }

    /// One timer at a time.
    @Contract
    private void arm(TimeSpan delay, Runnable step) {
        disarm();
        timer = Option.some(lifetime.schedule(_ -> locked(step), delay));
    }

    @Contract
    private void disarm() {
        timer.onPresent(OwnerLifetime.Handle::cancel);
        timer = Option.none();
    }

    private static TimeSpan retryDelay(int failures) {
        var doublings = Math.min(failures - 1, MAX_DOUBLINGS);

        return TimeSpan.timeSpan(Math.min(RETRY_BASE_SECONDS << doublings, RETRY_CAP_SECONDS)).seconds();
    }
}
