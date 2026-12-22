// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.Verify;


/// The fixed time constants of the cluster FSM, in milliseconds (wall) unless named otherwise. Defaults are the
/// spec's; tests override single values.
///
/// - `postActivation` and `tick`: the two timers `Rebuild` schedules (C1, NT-07).
/// - `retryBase` / `retryMax`: R-3.3.7 `min(2^(n-1), 30)` seconds, scaled by the injected jitter.
/// - `awaitedTarget`: the bound of the awaited-target watch and of the target re-drive, 1 per 2 min (6.2).
/// - `departingReread`: one consensus timeout, the re-read period of an unresolved C17 / C17s (R-4.3.0).
/// - `rebalanceHysteresisTicks`: how many consecutive imbalanced ticks precede a rebalance move.
/// - `drainStep`: the pacing of the drain loops.
/// - `applyDeadline` / `applySchemaPauseMax` (ms, R-4.1.7, #970): the unpaused time an open apply may stay unresolved, and the most time
///   its open schema gate may pause that clock. A non-positive `applyDeadline` is an unreadable bound: the apply is then never
///   terminated, only re-driven (the failure direction is re-drive, never condemn).
/// - `drainTimeout` (ms, membership `drain_timeout`): how long a ring's drain head may push; a committed `DRAINING` record's
///   `deadlineMs` is the time it became head plus this. `pushLeaseWindow` (ms, membership A-6): the deposed head's push-lease
///   window, which a leader activating over a committed fence waits in full. The spec gives neither a value; both defaults are
///   marked guesses, and lane L7, which schedules the drain timers, owns their final values.
/// - `joinTimeout` (ms, membership `join_timeout`, spec 7.2.1 rows `ADMITTED -> DEPARTED` and `-> ADMITTED`): how long an
///   `ADMITTED` record waits for a valid `NodeReady` before the leader departs it `NONE_NEVER_JOINED`; the deadline is the
///   record's `phaseEnteredAtMs` plus this (lane L7c). The spec gives no value: 2 min is a marked guess, one awaited-target
///   bound. An admitted node is already running (it offered its boot token), so the window covers only storage and QUIC
///   readiness and the NodeReady resends. It stays below `MembershipStepUnarmedTripwireTest`'s 5 min join span, which
///   would otherwise pass without the timeout firing.
/// - `nodeReadyResend` (ms, lane L7c): how often an `ADMITTED` node re-sends its `NodeReady` (`NodeReadySender`). The model sends
///   once and keeps the message until the leader consumes it; the code's transport drops it while no leader FSM is active, and
///   the resend stands in for that retention. The spec gives no value: 5 s is a marked guess, about 24 sends inside the 2 min
///   `joinTimeout`.
/// - `suspicionReport` (ms): how often a core reports the cores it holds failed to the leader; a held report expires after
///   [#SUSPICION_EXPIRY_REPORTS] of them ([#suspicionExpiry]). `suspicionHold` (ms): how long a voter must have held its own
///   quorum before it names anybody. A verdict reached while the voter was itself cut off is stale until its peers had time to
///   refute it, so the hold is never below [#suspicionHoldFloor]; the 3 s share for the peer's own report to clear is a marked
///   guess. Nothing in production sends a report yet.
/// - `heartbeatInterval` (ms, membership N-3): the leader's idle quorum heartbeat, one `HeartbeatTick` per interval (lane L7h).
public record Timing(long postActivation,
                     long tick,
                     long retryBase,
                     long retryMax,
                     int maxRetries,
                     long awaitedTarget,
                     long departingReread,
                     int rebalanceHysteresisTicks,
                     long drainStep,
                     long applyDeadline,
                     long applySchemaPauseMax,
                     long drainTimeout,
                     long pushLeaseWindow,
                     long joinTimeout,
                     long nodeReadyResend,
                     long heartbeatInterval,
                     long suspicionReport,
                     long suspicionHold) {
    /// How many report intervals a held suspicion report counts for.
    public static final int SUSPICION_EXPIRY_REPORTS = 3;
    /// The time SWIM takes to converge after a heal (ms).
    private static final long SWIM_CONVERGENCE = 5_000L;
    /// The period at which membership offers a refused rejoin again (ms): `MembershipFsm.REJOIN_REOFFER`.
    private static final long REJOIN_REOFFER = 2_000L;

    private static final Fn1<Cause, Long> HOLD_BELOW_FLOOR = Causes.forOneValue("The suspicion hold must be at least %s ms");

    private static final Cause NON_POSITIVE_REPORT = Causes.cause("The suspicion report interval must be positive");

    public static final Timing DEFAULT = new Timing(2_000L,
                                                    30_000L,
                                                    1_000L,
                                                    30_000L,
                                                    5,
                                                    120_000L,
                                                    30_000L,
                                                    2,
                                                    2_000L,
                                                    900_000L,
                                                    7_200_000L,
                                                    300_000L,
                                                    30_000L,
                                                    120_000L,
                                                    5_000L,
                                                    1_000L,
                                                    1_000L,
                                                    10_000L);

    public static Timing timing() {
        return DEFAULT;
    }

    public Timing withTick(long value) {
        return new Timing(postActivation,
                          value,
                          retryBase,
                          retryMax,
                          maxRetries,
                          awaitedTarget,
                          departingReread,
                          rebalanceHysteresisTicks,
                          drainStep,
                          applyDeadline,
                          applySchemaPauseMax,
                          drainTimeout,
                          pushLeaseWindow,
                          joinTimeout,
                          nodeReadyResend,
                          heartbeatInterval,
                          suspicionReport,
                          suspicionHold);
    }

    public Timing withAwaitedTarget(long value) {
        return new Timing(postActivation,
                          tick,
                          retryBase,
                          retryMax,
                          maxRetries,
                          value,
                          departingReread,
                          rebalanceHysteresisTicks,
                          drainStep,
                          applyDeadline,
                          applySchemaPauseMax,
                          drainTimeout,
                          pushLeaseWindow,
                          joinTimeout,
                          nodeReadyResend,
                          heartbeatInterval,
                          suspicionReport,
                          suspicionHold);
    }

    public Timing withApplyDeadline(long value) {
        return new Timing(postActivation,
                          tick,
                          retryBase,
                          retryMax,
                          maxRetries,
                          awaitedTarget,
                          departingReread,
                          rebalanceHysteresisTicks,
                          drainStep,
                          value,
                          applySchemaPauseMax,
                          drainTimeout,
                          pushLeaseWindow,
                          joinTimeout,
                          nodeReadyResend,
                          heartbeatInterval,
                          suspicionReport,
                          suspicionHold);
    }

    public Timing withApplySchemaPauseMax(long value) {
        return new Timing(postActivation,
                          tick,
                          retryBase,
                          retryMax,
                          maxRetries,
                          awaitedTarget,
                          departingReread,
                          rebalanceHysteresisTicks,
                          drainStep,
                          applyDeadline,
                          value,
                          drainTimeout,
                          pushLeaseWindow,
                          joinTimeout,
                          nodeReadyResend,
                          heartbeatInterval,
                          suspicionReport,
                          suspicionHold);
    }

    public Timing withHeartbeatInterval(long value) {
        return new Timing(postActivation,
                          tick,
                          retryBase,
                          retryMax,
                          maxRetries,
                          awaitedTarget,
                          departingReread,
                          rebalanceHysteresisTicks,
                          drainStep,
                          applyDeadline,
                          applySchemaPauseMax,
                          drainTimeout,
                          pushLeaseWindow,
                          joinTimeout,
                          nodeReadyResend,
                          value,
                          suspicionReport,
                          suspicionHold);
    }

    /// The suspicion timings, replaced together because the floor of the hold depends on the report interval. Fails on a
    /// non-positive interval and on a hold below [#suspicionHoldFloor].
    public Result<Timing> withSuspicion(long report, long hold) {
        return Verify.ensure(report, Verify.Is::positive, NON_POSITIVE_REPORT)
                     .map(Timing::suspicionHoldFloor)
                     .filter(HOLD_BELOW_FLOOR, floor -> hold >= floor)
                     .map(_ -> withSuspicionTimings(report, hold));
    }

    /// The least hold (ms) that outlasts the refutation of a stale verdict: SWIM convergence, one rejoin re-offer, and the
    /// expiry of the reports sent before the heal.
    public static long suspicionHoldFloor(long report) {
        return SWIM_CONVERGENCE + REJOIN_REOFFER + SUSPICION_EXPIRY_REPORTS * report;
    }

    /// How long a held suspicion report counts (ms).
    public long suspicionExpiry() {
        return SUSPICION_EXPIRY_REPORTS * suspicionReport;
    }

    private Timing withSuspicionTimings(long report, long hold) {
        return new Timing(postActivation,
                          tick,
                          retryBase,
                          retryMax,
                          maxRetries,
                          awaitedTarget,
                          departingReread,
                          rebalanceHysteresisTicks,
                          drainStep,
                          applyDeadline,
                          applySchemaPauseMax,
                          drainTimeout,
                          pushLeaseWindow,
                          joinTimeout,
                          nodeReadyResend,
                          heartbeatInterval,
                          report,
                          hold);
    }
}
