// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.config;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import org.pragmatica.aether.slice.Watched;
import org.pragmatica.config.DynamicConfigurationProvider;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn0;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.TerminalOperation;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarnings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Unit.unit;


/// One `Watched` registration: its delivery state machine.
///
/// Deliveries are serial: one drain at a time, on a virtual thread, binding the section's record against one
/// consistent configuration state and handing it to the callback when it differs from the last value tried.
/// A trigger only records the highest sequence number and schedules the drain; it never binds and never calls
/// user code (the applier thread that raises it holds the KV mutation lock).
///
/// **C-CONFIG-REDELIVER.** A read the overlay gave up on ([DynamicConfigurationProvider#OVERLAY_KEPT_CHANGING]) delivers
/// nothing and settles nothing: it is tried again, after pauses that grow up to one second, until a state has been read
/// or the subscription is released. The writes that defeated the read need not cover this section, so no later trigger
/// can be counted on. An operator event is raised only once the reads have been failing for
/// [WatchEnvironment#readPatience].
///
/// **C-4712-WAIT.** Registration waits the same way on the caller's thread, but for at most
/// [WatchEnvironment#readPatience] in total; then it fails with [ConfigWatchError.WritesKeptOverlapping].
///
/// Life: REGISTERING (the registration bind and callback run on the caller's thread; triggers are only
/// recorded) -> ACTIVE -> RELEASED. `release()` returns only after no new delivery can start; a delivery already
/// running is awaited through the Promise it returns.
final class ConfigSubscription<T> implements Watched.Subscription {
    private static final Logger log = LoggerFactory.getLogger(ConfigSubscription.class);
    private static final String BIND_PHASE = "bind";
    private static final String CALLBACK_PHASE = "callback";
    private static final long FIRST_PAUSE_NANOS = 10_000_000L;
    private static final long MAX_PAUSE_NANOS = 1_000_000_000L;

    private enum State {
        REGISTERING,
        ACTIVE,
        RELEASED
    }

    private final WatchEnvironment env;
    private final String owner;
    private final String section;
    private final Fn0<Result<T>> bind;
    private final Fn1<Promise<Unit>, T> callback;
    private final AtomicLong pending = new AtomicLong(-1);
    private final AtomicLong staleDropped = new AtomicLong();
    private final AtomicBoolean drainScheduled = new AtomicBoolean();
    private final Object gate = new Object();
    // Guarded by gate.
    private State state = State.REGISTERING;
    private Option<Promise<Unit>> inFlight = Option.none();
    private volatile long deliveredRev = -1;
    private volatile long lastAsOf = -1;
    private volatile Option<T> lastAttempted = Option.none();
    // The phase ("bind" or "callback") of the failure run in progress, if any. Touched by the registration thread
    // before ACTIVE and by the one drain thread after; never concurrently.
    private volatile Option<String> failingPhase = Option.none();

    ConfigSubscription(WatchEnvironment env,
                       String owner,
                       String section,
                       Fn0<Result<T>> bind,
                       Fn1<Promise<Unit>, T> callback) {
        this.env = env;
        this.owner = owner;
        this.section = section;
        this.bind = bind;
        this.callback = callback;
    }

    // ---------------------------------------------------------------- registration
    /// r3-r5: bind, run the registration delivery, then go ACTIVE and catch up on anything that arrived meanwhile.
    Result<ConfigSubscription<T>> register(long baseline) {
        return bindForRegistration().flatMap(value -> registrationDelivery(value, baseline))
                                  .map(_ -> activate());
    }

    private Result<T> bindForRegistration() {
        var run = new GiveUpRun();
        var bound = bindNow();

        while (gaveUp(bound) && !isReleased() && !run.lasted(env.readPatience())) {
            LockSupport.parkNanos(run.nextPauseWithin(env.readPatience()));
            bound = bindNow();
        }

        return gaveUp(bound)
               ? registrationGaveUp()
               : bound;
    }

    private Result<T> registrationGaveUp() {
        return isReleased()
               ? ConfigWatchError.releasedWhileRegistering(section).result()
               : ConfigWatchError.writesKeptOverlapping(section).result();
    }

    /// The same gate as a drained delivery: nothing starts once released, and a `release` waits for the callback.
    private Result<Unit> registrationDelivery(T value, long baseline) {
        if (!beginDelivery(State.REGISTERING)) {
            return ConfigWatchError.releasedWhileRegistering(section).result();
        }

        lastAttempted = some(value);
        deliveredRev = baseline;
        try {
            return invoke(value);
        } finally {
            endDelivery();
        }
    }

    private ConfigSubscription<T> activate() {
        synchronized (gate) {
            state = state == State.REGISTERING
                    ? State.ACTIVE
                    : state;
        }

        scheduleDrain();

        return this;
    }

    // ---------------------------------------------------------------- triggers
    /// Records a change, if this subscription's section covers `key`. Never blocks, never binds.
    Unit triggerIfCovers(String key, long seq, long asOf) {
        return covers(key)
               ? trigger(seq, asOf)
               : unit();
    }

    private boolean covers(String key) {
        return key.equals(section) || key.startsWith(section + ".");
    }

    Unit trigger(long seq, long asOf) {
        return seq <= deliveredRev
               ? dropStale(seq)
               : record(seq, asOf);
    }

    private Unit dropStale(long seq) {
        staleDropped.incrementAndGet();
        log.debug("Config watch {}/{}: stale trigger {} dropped (delivered {})", owner, section, seq, deliveredRev);

        return unit();
    }

    private Unit record(long seq, long asOf) {
        lastAsOf = asOf;
        pending.accumulateAndGet(seq, Math::max);
        scheduleDrain();

        return unit();
    }

    long staleDropped() {
        return staleDropped.get();
    }

    long deliveredRev() {
        return deliveredRev;
    }

    // ---------------------------------------------------------------- drain
    private boolean isActive() {
        synchronized (gate) {
            return state == State.ACTIVE;
        }
    }

    /// "Drain scheduled" is one flag claimed by CAS in every scheduler (a trigger, or the catch-up after
    /// registration): a plain read would let two of them start two concurrent drains.
    private Unit scheduleDrain() {
        if (isActive() && pending.get() > deliveredRev && drainScheduled.compareAndSet(false, true)) {
            Thread.ofVirtual().name("config-watch-" + section).start(this::drain);
        }

        return unit();
    }

    @Contract
    private void drain() {
        try {
            deliverPending();
        } finally {
            drainScheduled.set(false);
            // A trigger that landed after the loop's last look but before the flag cleared saw the flag set and
            // scheduled nothing: look once more.
            scheduleDrain();
        }
    }

    private Unit deliverPending() {
        var target = pending.get();
        var run = new GiveUpRun();

        while (target > deliveredRev && beginDelivery(State.ACTIVE)) {
            if (deliverThenSettle(target)) {
                run = new GiveUpRun();
            } else {
                // Outside the delivery: a release does not wait for the pause.
                pauseAfterGiveUp(run, target);
            }

            target = pending.get();
        }

        return unit();
    }

    private boolean isReleased() {
        synchronized (gate) {
            return state == State.RELEASED;
        }
    }

    private static <T> boolean gaveUp(Result<T> bound) {
        return bound.fold(DynamicConfigurationProvider.OVERLAY_KEPT_CHANGING::equals, _ -> false);
    }

    private Unit pauseAfterGiveUp(GiveUpRun run, long target) {
        if (run.becameSlow(env.readPatience())) {
            bindFailed(DynamicConfigurationProvider.OVERLAY_KEPT_CHANGING, target);
        }

        LockSupport.parkNanos(run.nextPause());

        return unit();
    }

    /// One unbroken run of given-up reads. Confined to the thread that reads.
    private static final class GiveUpRun {
        private final long started = System.nanoTime();
        private long pause = FIRST_PAUSE_NANOS;
        private boolean reported;

        /// True once, when the run has lasted `limit`.
        boolean becameSlow(TimeSpan limit) {
            if (reported || !lasted(limit)) {
                return false;
            }

            reported = true;

            return true;
        }

        boolean lasted(TimeSpan limit) {
            return System.nanoTime() - started >= limit.nanos();
        }

        /// [#nextPause], cut short so that the run is looked at again when `limit` is reached.
        long nextPauseWithin(TimeSpan limit) {
            return Math.min(nextPause(),
                            limit.nanos() - (System.nanoTime() - started));
        }

        long nextPause() {
            var current = pause;

            pause = Math.min(pause * 2, MAX_PAUSE_NANOS);

            return current;
        }
    }

    private boolean beginDelivery(State required) {
        synchronized (gate) {
            if (state != required) {
                return false;
            }

            inFlight = some(Promise.promise());

            return true;
        }
    }

    private Unit endDelivery() {
        synchronized (gate) {
            inFlight.onPresent(done -> done.succeed(unit()));
            inFlight = Option.none();
        }

        return unit();
    }

    /// Whatever the delivery does, the in-flight Promise is completed (a `release` waits on it). The sequence is marked
    /// delivered (the drain must not spin on a delivery that failed hard) unless the read gave up.
    ///
    /// @return false when the read gave up: the same sequence is still to be delivered
    private boolean deliverThenSettle(long target) {
        var settled = true;

        try {
            settled = deliver(target);

            return settled;
        } finally {
            if (settled) {
                deliveredRev = target;
            }

            endDelivery();
        }
    }

    private boolean deliver(long target) {
        var bound = bindNow();

        if (gaveUp(bound)) {
            return false;
        }

        bound.onFailure(cause -> bindFailed(cause, target)).onSuccess(value -> deliverBound(value, target));

        return true;
    }

    private Unit deliverBound(T value, long target) {
        return lastAttempted.filter(value::equals)
                            .isPresent()
               ? unchangedAfterBind()
               : tryCallback(value, target);
    }

    /// The record bound equal to the one last handed to the callback: nothing to deliver. If the failure being
    /// recovered was the BIND, this good bind is the recovery; a callback failure is NOT recovered by an equal
    /// bind (that value is not retried), only by a callback that succeeds.
    private Unit unchangedAfterBind() {
        return failingPhase.filter(BIND_PHASE::equals)
                           .isPresent()
               ? recovered()
               : unit();
    }

    private Unit tryCallback(T value, long target) {
        lastAttempted = some(value);
        invoke(value).onSuccess(_ -> recovered()).onFailure(cause -> callbackFailed(cause, target));

        return unit();
    }

    // ---------------------------------------------------------------- binding and callback
    /// The record bound from one consistent configuration state. The binder is the slice's generated bind expression
    /// plus its value-object factory; JBCT says they never throw, nothing enforces it on the config path, and a throw
    /// here would kill the drain. So a throw IS a bind failure: the previous record stays, one event, the next change
    /// is delivered.
    private Result<T> bindNow() {
        return env.readProtocol()
                  .atomically(this::bindContained)
                  .flatMap(bound -> bound);
    }

    private Result<T> bindContained() {
        return Result.lift(Causes::fromThrowable, bind::apply).flatMap(bound -> bound);
    }

    /// Contained callback: everything but a `VirtualMachineError` becomes a failure, and the Promise it returns is
    /// awaited for at most the callback timeout. Never retried.
    private Result<Unit> invoke(T value) {
        return Result.lift(Causes::fromThrowable,
                           () -> callback.apply(value))
                     .flatMap(this::awaitCallback);
    }

    @TerminalOperation
    private Result<Unit> awaitCallback(Promise<Unit> callbackPromise) {
        return callbackPromise.await(env.callbackTimeout());
    }

    // ---------------------------------------------------------------- events
    private Unit bindFailed(Cause cause, long target) {
        return failed(BIND_PHASE, cause, target);
    }

    private Unit callbackFailed(Cause cause, long target) {
        return failed(CALLBACK_PHASE, cause, target);
    }

    /// One operator event on the OK -> failed transition; a repeat failure only logs.
    private Unit failed(String phase, Cause cause, long target) {
        if (failingPhase.isPresent()) {
            log.error("Config watch {} failed again in {} at applySeq {}: {}", subject(), phase, target, cause.message());

            return unit();
        }

        failingPhase = some(phase);

        return OperatorWarnings.raise(log,
                                      env.sink().get(),
                                      OperatorWarningCode.CONFIG_WATCH_CALLBACK_FAILED,
                                      subject(),
                                      "Config watch {} failed in {} at applySeq {} (asOf {}): {}",
                                      subject(),
                                      phase,
                                      target,
                                      lastAsOf,
                                      cause);
    }

    /// The first good delivery after a failure.
    private Unit recovered() {
        if (failingPhase.isEmpty()) {
            return unit();
        }

        failingPhase = Option.none();

        return OperatorWarnings.raise(log,
                                      env.sink().get(),
                                      OperatorWarningCode.CONFIG_WATCH_CALLBACK_RECOVERED,
                                      subject(),
                                      "Config watch {} delivering normally again",
                                      subject());
    }

    private String subject() {
        return owner + "/" + section;
    }

    // ---------------------------------------------------------------- release
    /// No delivery starts after this returns. A delivery already running is awaited through the returned Promise;
    /// the wait is bounded by the callback timeout, which bounds that delivery's callback.
    @Override
    public Promise<Unit> release() {
        synchronized (gate) {
            state = State.RELEASED;

            return inFlight.or(Promise::unitPromise);
        }
    }

    /// A failed registration: nothing was ever delivered through this subscription.
    Unit abandon() {
        synchronized (gate) {
            state = State.RELEASED;
        }

        return unit();
    }
}
