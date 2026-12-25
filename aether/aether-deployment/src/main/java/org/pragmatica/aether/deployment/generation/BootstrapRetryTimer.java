// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.generation;

import java.util.concurrent.ScheduledFuture;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;


/// The one-shot retry timer of [BootstrapModule] (#4585): at most one retry is pending, and none survives the leadership term it
/// was scheduled in or the module's stop.
///
/// Every leadership edge ([#nextTerm]) and the stop ([#stop]) cancel the pending retry and end the current term. A cancel can lose
/// to a retry that is already firing, so the term, not the cancel, is what makes that retry void: the holder reads [#isCurrent]
/// when the retry runs and asks [#startWrite] before it submits a write. A stop is terminal.
///
/// Every operation holds this object's monitor, so a retry that fires while [#schedule] is still recording it waits for the record.
/// The retry itself runs outside the monitor.
final class BootstrapRetryTimer {
    static final TimeSpan INITIAL_BACKOFF = TimeSpan.timeSpan(500L).millis();
    static final TimeSpan MAX_BACKOFF = TimeSpan.timeSpan(30L).seconds();

    private final BootstrapModule.RetryScheduler scheduler;
    private Option<Pending> pending = Option.none();
    private TimeSpan nextBackoff = INITIAL_BACKOFF;
    private long term;
    private long lastRetryId;
    private boolean stopped;

    private record Pending(long id, ScheduledFuture<?> future) {
        static Pending pending(long id, ScheduledFuture<?> future) {
            return new Pending(id, future);
        }
    }

    private BootstrapRetryTimer(BootstrapModule.RetryScheduler scheduler) {
        this.scheduler = scheduler;
    }

    static BootstrapRetryTimer bootstrapRetryTimer(BootstrapModule.RetryScheduler scheduler) {
        return new BootstrapRetryTimer(scheduler);
    }

    synchronized long term() {
        return term;
    }

    synchronized boolean isCurrent(long candidate) {
        return ! stopped && candidate == term;
    }

    /// Ends the current term on a leadership edge and returns the new one.
    synchronized long nextTerm() {
        reset();
        term++;

        return term;
    }

    /// Clears a write of `ofTerm` for submission, and cancels the pending retry, whose place that write takes. False once `ofTerm` has
    /// ended. The backoff goes on: a failure of the write is retried after the next step, not after the first one.
    synchronized boolean startWrite(long ofTerm) {
        if (!isCurrent(ofTerm)) {
            return false;
        }

        cancelPending();

        return true;
    }

    /// A write of `ofTerm` succeeded: the next failure starts the backoff again. The pending retry stays, because it can belong to a
    /// later write that failed.
    @Contract
    synchronized void restartBackoff(long ofTerm) {
        if (isCurrent(ofTerm)) {
            nextBackoff = INITIAL_BACKOFF;
        }
    }

    @Contract
    private void reset() {
        cancelPending();
        nextBackoff = INITIAL_BACKOFF;
    }

    @Contract
    private void cancelPending() {
        pending.onPresent(retry -> retry.future()
                                        .cancel(false));
        pending = Option.none();
    }

    @Contract
    synchronized void stop() {
        reset();
        stopped = true;
    }

    /// Schedules `retry` after the next backoff, unless `ofTerm` has ended or a retry is already pending.
    @Contract
    synchronized void schedule(long ofTerm, Runnable retry) {
        if (!isCurrent(ofTerm) || pending.isPresent()) {
            return;
        }

        var id = ++lastRetryId;

        pending = Option.some(Pending.pending(id, scheduler.schedule(() -> fire(id, retry), nextBackoff)));
        nextBackoff = backoffAfter(nextBackoff);
    }

    @Contract
    private void fire(long id, Runnable retry) {
        if (claim(id)) {
            retry.run();
        }
    }

    /// False for a retry whose cancel came too late to keep it from firing.
    private synchronized boolean claim(long id) {
        var claimed = pending.filter(retry -> retry.id() == id).isPresent();

        if (claimed) {
            pending = Option.none();
        }

        return claimed;
    }

    private static TimeSpan backoffAfter(TimeSpan current) {
        var doubled = current.nanos() * 2;

        return doubled >= MAX_BACKOFF.nanos()
               ? MAX_BACKOFF
               : TimeSpan.timeSpan(doubled).nanos();
    }
}
