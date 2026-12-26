// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.ntt;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongConsumer;
import java.util.function.Supplier;

import org.pragmatica.aether.config.TimeoutsConfig.ClusterTimeouts;
import org.pragmatica.aether.deployment.cluster.DrainReason;
import org.pragmatica.aether.deployment.drain.InFlightRequestTracker;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.lang.utils.Time;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// Unified drain procedure (membership v2 spec §8.2). A single irreversible sequence
/// regardless of trigger source: stop accepting new app-layer work, await the
/// [`InFlightRequestTracker`] to quiesce (bounded by a grace deadline), emit one
/// SWIM `LEAVE` for accelerated peer departure, then `Runtime.halt(2)`.
///
/// **Replaces** the Phase 1 `SelfDrainCoordinator` + `ConsensusDrainCoordinator` +
/// `OrphanSelfDrainChecker` triad — all of which braided trigger detection (φ-accrual,
/// 1Hz visibility tick, orphan slot-binding check, Rabia-paused) with the actual drain
/// execution. Phase 2b extracts execution only: triggers are owned upstream
/// (`LocalQuorumWatcher` for quorum-loss; the operator/CTM path delivers a `DRAIN`
/// command on the leader↔node heartbeat per spec §7.5.4 — there is no KV drain record).
/// This class observes nothing — it just runs the procedure when called.
///
/// **State machine (single CAS guard).**
/// ```text
///   INACTIVE  ── initiate(reason) ─────▶  DRAINING  ── performExit() ──▶  EXITED
///                                             │
///                                             └── re-trigger → no-op (single-shot), except that the first
///                                                 CORE_ABSENCE may bring the end of the drain forward (#3374)
/// ```
///
/// **Invariants.**
///   - `initiate` is idempotent / single-shot: the CAS to `DRAINING` runs at most once,
///     so a flurry of triggers (quorum loss + Rabia paused + operator drain) produces
///     exactly one drain.
///   - `jvmExit` runs exactly once. The grace-deadline fork and the tracker-quiesced fork
///     both funnel through `performExit()`'s `DRAINING → EXITED` CAS. The tracker-quiesced fork
///     additionally waits on the graceful-departure push (issue #427) via a two-flag gate; the
///     grace-deadline fork ignores both flags, so the push can never gate the halt beyond grace.
///     The push gets a [DrainWindow] whose deadline is the end of the drain as known when the push starts, less a
///     halt slack (#2034), so it resolves, and reports its [DepartureOutcome], before the grace fork fires. That end is
///     the drain start plus the grace, or the end core absence set if that is earlier (#3374). A core absence that
///     arrives while the push runs ends the drain before the push's deadline: no outcome is reported then.
///   - No KV / consensus dependency. A partition victim cannot rely on consensus to drain
///     itself; the procedure runs purely off node-local state.
///   - The SWIM `LEAVE` emit is wrapped in a no-throw guard at the caller (`Runnable`).
///     If the emitter throws, the drain still progresses to exit — the node is about to
///     halt regardless.
public final class DrainProcedure {
    private static final Logger log = LoggerFactory.getLogger(DrainProcedure.class);
    /// The longest a production drain runs before it forces the exit: the drain grace of every factory that takes none, the production
    /// one included. Public because the leader's DEPARTING timeout of an acknowledged drain must outlast it (`MembershipFsm`).
    public static final TimeSpan DEFAULT_DRAIN_TIMEOUT = timeSpan(30).seconds();
    /// One instance, because [#coreAbsenceEndNanos] is compared and set by reference.
    private static final Option<Long> NO_CORE_ABSENCE = Option.none();
    /// The default hold answer: today's quiesced exit, until a source is bound.
    private static final Supplier<HoldAnswer> NOT_HELD = () -> HoldAnswer.NOT_HELD;

    /// The push-settled emitter of the factories that carry no node-reported-state holder: they exist for tests and hosts with no
    /// holder to latch. Production builds through the hold-aware factory, where the emitter is a required argument.
    private static final Consumer<DepartureOutcome> NO_PUSH_SETTLED = _ -> {};

    /// The read deadline of the factories whose hosts have no store to close. Production builds through the hold-aware factory, where
    /// the deadline sink is a required argument.
    private static final LongConsumer NO_READ_DEADLINE = _ -> {};

    /// How long before the grace deadline the departure legs must resolve (#2034): time to log the outcome and reach the
    /// quiesced-fork exit before the grace fork forces it. [taste, marked: settle by forge drain timings]
    static final TimeSpan HALT_SLACK = timeSpan(1).seconds();

    /// Default push for triggers that carry no DHT data (or hosts without a DHT layer): an
    /// already-settled success, so the quiesced-fork exit gate never waits on it (issue #427).
    private static final Function<DrainWindow, Promise<DepartureOutcome>> NO_DEPARTURE_PUSH = _ -> Promise.success(DepartureOutcome.COMPLETED);

    public enum DrainState {
        INACTIVE,
        DRAINING,
        EXITED
    }

    private final InFlightRequestTracker tracker;
    private final Runnable swimLeaveEmitter;
    private final Consumer<DrainReason> drainInitiatedEmitter;
    private final Function<DrainWindow, Promise<DepartureOutcome>> departurePush;
    private final Runnable jvmExit;
    private final TimeSpan drainTimeout;
    /// The hold seam (D1 C3): read ONCE, when the departure push settles. NOT_HELD there takes the quiesced exit; HELD or
    /// UNKNOWN forgo it for good (the answer is never re-read) and only the grace fork exits. The grace fork never reads it,
    /// as it ignores both flags above. Every factory but the hold-aware one defaults it to NOT_HELD.
    private final Supplier<HoldAnswer> holdAnswer;
    /// Invoked once, from [#onPushSettled], after the outcome is recorded and before the quiesced-exit check, with that outcome: the
    /// node's `SETTLED` report (#3413 P6) is set here, and from no other path. Takes the outcome so a consumer of the settle cannot
    /// receive it without the at-risk fact (#3980 D2). Total by contract (a holder latch).
    private final Consumer<DepartureOutcome> pushSettledEmitter;
    /// Closes this node's DHT store to reads from the given [Time#nanos] on (#4457); an earlier deadline wins. Given the end of
    /// the grace window when the drain starts, and the core-absence end when a core absence sets one, so a node paused past the earlier
    /// of the two answers no read even before [#onGraceExpired] runs. Given the present time at the end of the push, before
    /// [#pushSettledEmitter] reports it, and at the exit, before the SWIM leave and the halt. So no peer learns from this node that it
    /// is gone while it still answers reads. Total by contract (it sets a deadline).
    private final LongConsumer storageReadDeadline;
    private final AtomicReference<DrainState> state = new AtomicReference<>(DrainState.INACTIVE);
    /// Why this node is draining, set by the single winning [#initiate] BEFORE anything the drain triggers
    /// (the drainee's consensus going passive happens synchronously inside it). Null until initiated.
    private final AtomicReference<DrainReason> initiatedReason = new AtomicReference<>();

    /// The push this drain episode runs, chosen by the single winning [#initiate] from its reason ([#pushFor]): the configured
    /// `departurePush` for a COMMANDED drain, an already-settled no-op for every local halt. The one place a data push is decided.
    private final AtomicReference<Function<DrainWindow, Promise<DepartureOutcome>>> episodePush = new AtomicReference<>(NO_DEPARTURE_PUSH);

    /// Two-condition exit gate (issue #427): [#performExit] via the quiesced fork runs only once BOTH
    /// the in-flight tracker has drained AND the graceful-departure push has settled (acks in, or its
    /// own bounded budget expired). The grace-deadline fork ([#onGraceExpired]) ignores both flags —
    /// it is the hard backstop, so the push can never gate the halt beyond the grace window.
    private final AtomicBoolean trackerDrained = new AtomicBoolean(false);
    private final AtomicBoolean pushSettled = new AtomicBoolean(false);
    /// Third condition of the quiesced exit (#4715): set at once, or, for a commanded drain with a [#settledReportWait], when the
    /// `SETTLED` report has been answered to a ping or that wait has passed.
    private final AtomicBoolean reportReleased = new AtomicBoolean(false);
    private volatile Option<TimeSpan> settledReportWait = Option.none();
    /// The drain clock, captured by the single winning [#initiate] (#2034): monotonic for the deadline, wall clock for the
    /// event subject.
    private volatile long drainStartNanos;
    private volatile long drainStartMillis;
    /// When the core-absence grace ends (monotonic), set by the first [DrainReason#CORE_ABSENCE] of this drain and never changed after.
    private final AtomicReference<Option<Long>> coreAbsenceEndNanos = new AtomicReference<>(NO_CORE_ABSENCE);

    /// How the departure push ended; empty until it settles (and for ever if the grace fork halts first).
    private final AtomicReference<Option<DepartureOutcome>> departureOutcome = new AtomicReference<>(Option.none());

    private DrainProcedure(InFlightRequestTracker tracker,
                           Runnable swimLeaveEmitter,
                           Consumer<DrainReason> drainInitiatedEmitter,
                           Function<DrainWindow, Promise<DepartureOutcome>> departurePush,
                           Runnable jvmExit,
                           TimeSpan drainTimeout,
                           Supplier<HoldAnswer> holdAnswer,
                           Consumer<DepartureOutcome> pushSettledEmitter,
                           LongConsumer storageReadDeadline) {
        this.tracker = tracker;
        this.swimLeaveEmitter = swimLeaveEmitter;
        this.drainInitiatedEmitter = drainInitiatedEmitter;
        this.departurePush = departurePush;
        this.jvmExit = jvmExit;
        this.drainTimeout = drainTimeout;
        this.holdAnswer = holdAnswer;
        this.pushSettledEmitter = pushSettledEmitter;
        this.storageReadDeadline = storageReadDeadline;
    }

    /// Canonical factory. Production wiring passes
    /// `Runtime.getRuntime()::halt` (bound via lambda to `() -> Runtime.getRuntime().halt(2)`);
    /// in-JVM hosts (Forge / Ember) pass a host-managed shutdown hook. The
    /// `swimLeaveEmitter` may be a no-op runnable in Phase 2b — the wiring of the
    /// SWIM `LEAVE` acceleration belongs in Phase 6 (spec §8.2 step 3).
    public static DrainProcedure drainProcedure(InFlightRequestTracker tracker,
                                                Runnable swimLeaveEmitter,
                                                Runnable jvmExit,
                                                TimeSpan drainTimeout) {
        return new DrainProcedure(tracker,
                                  swimLeaveEmitter,
                                  reason -> {},
                                  NO_DEPARTURE_PUSH,
                                  jvmExit,
                                  drainTimeout,
                                  NOT_HELD,
                                  NO_PUSH_SETTLED,
                                  NO_READ_DEADLINE);
    }

    /// Factory variant that additionally takes a best-effort `drainInitiatedEmitter`, invoked once
    /// at the INACTIVE→DRAINING transition (single-shot, preserved by the CAS gate). The node owns
    /// the emit of a `SelfDrainInitiated` cluster event there; the deployment module stays free of
    /// any `ClusterEvent` dependency by accepting only a `Consumer<DrainReason>`. A throwing emitter
    /// does not interrupt the drain.
    public static DrainProcedure drainProcedure(InFlightRequestTracker tracker,
                                                Runnable swimLeaveEmitter,
                                                Consumer<DrainReason> drainInitiatedEmitter,
                                                Runnable jvmExit) {
        return new DrainProcedure(tracker,
                                  swimLeaveEmitter,
                                  drainInitiatedEmitter,
                                  NO_DEPARTURE_PUSH,
                                  jvmExit,
                                  DEFAULT_DRAIN_TIMEOUT,
                                  NOT_HELD,
                                  NO_PUSH_SETTLED,
                                  NO_READ_DEADLINE);
    }

    /// Production factory (issue #427) that additionally takes a bounded, best-effort
    /// `departurePush` — the leaving node's supplier of a `Promise<Unit>` that pushes its held DHT
    /// chunks to their new replicas and settles when the pushes are acknowledged or its own budget
    /// expires. The quiesced-fork exit waits for it (alongside the in-flight tracker); the
    /// grace-deadline fork does not, so it never gates the halt beyond the grace window. The supplier
    /// is invoked once the in-flight tracker has QUIESCED (post-quiesce, so the chunk snapshot follows
    /// the last in-flight write); a synchronous throw is isolated and the drain proceeds as if the
    /// push had settled.
    public static DrainProcedure drainProcedure(InFlightRequestTracker tracker,
                                                Runnable swimLeaveEmitter,
                                                Consumer<DrainReason> drainInitiatedEmitter,
                                                Supplier<Promise<Unit>> departurePush,
                                                Runnable jvmExit) {
        return drainProcedure(tracker,
                              swimLeaveEmitter,
                              drainInitiatedEmitter,
                              departurePush,
                              jvmExit,
                              DEFAULT_DRAIN_TIMEOUT);
    }

    /// Fully-explicit variant of the issue #427 factory with a caller-supplied drain grace window.
    public static DrainProcedure drainProcedure(InFlightRequestTracker tracker,
                                                Runnable swimLeaveEmitter,
                                                Consumer<DrainReason> drainInitiatedEmitter,
                                                Supplier<Promise<Unit>> departurePush,
                                                Runnable jvmExit,
                                                TimeSpan drainTimeout) {
        return new DrainProcedure(tracker,
                                  swimLeaveEmitter,
                                  drainInitiatedEmitter,
                                  completedAfter(departurePush),
                                  jvmExit,
                                  drainTimeout,
                                  NOT_HELD,
                                  NO_PUSH_SETTLED,
                                  NO_READ_DEADLINE);
    }

    /// The #2034 production factory: the departure push receives the [DrainWindow] (absolute deadline, drain start, halt flag)
    /// and reports its [DepartureOutcome]. Otherwise as the `Supplier` factory above, which adapts to this one with an outcome of
    /// [DepartureOutcome#COMPLETED] (Forge and Ember hosts keep using it unchanged).
    public static DrainProcedure drainProcedure(InFlightRequestTracker tracker,
                                                Runnable swimLeaveEmitter,
                                                Consumer<DrainReason> drainInitiatedEmitter,
                                                Function<DrainWindow, Promise<DepartureOutcome>> departurePush,
                                                Runnable jvmExit) {
        return drainProcedure(tracker,
                              swimLeaveEmitter,
                              drainInitiatedEmitter,
                              departurePush,
                              jvmExit,
                              DEFAULT_DRAIN_TIMEOUT);
    }

    /// Fully-explicit variant of the #2034 factory with a caller-supplied drain grace window.
    public static DrainProcedure drainProcedure(InFlightRequestTracker tracker,
                                                Runnable swimLeaveEmitter,
                                                Consumer<DrainReason> drainInitiatedEmitter,
                                                Function<DrainWindow, Promise<DepartureOutcome>> departurePush,
                                                Runnable jvmExit,
                                                TimeSpan drainTimeout) {
        return new DrainProcedure(tracker,
                                  swimLeaveEmitter,
                                  drainInitiatedEmitter,
                                  departurePush,
                                  jvmExit,
                                  drainTimeout,
                                  NOT_HELD,
                                  NO_PUSH_SETTLED,
                                  NO_READ_DEADLINE);
    }

    /// The hold-aware factory (D1 C3): as the #2034 factory with the default drain grace window, plus the [HoldAnswer] source
    /// consulted at the quiesced exit, and the `pushSettledEmitter` run when the departure push settles (required: the node's
    /// `SETTLED` report hangs on it), and the `storageReadDeadline` that closes the DHT store to reads (#4457). The existing factories
    /// keep today's behaviour (NOT_HELD, no emitter, no store to close).
    public static DrainProcedure drainProcedure(InFlightRequestTracker tracker,
                                                Runnable swimLeaveEmitter,
                                                Consumer<DrainReason> drainInitiatedEmitter,
                                                Function<DrainWindow, Promise<DepartureOutcome>> departurePush,
                                                Runnable jvmExit,
                                                Supplier<HoldAnswer> holdAnswer,
                                                Consumer<DepartureOutcome> pushSettledEmitter,
                                                LongConsumer storageReadDeadline) {
        return drainProcedure(tracker,
                              swimLeaveEmitter,
                              drainInitiatedEmitter,
                              departurePush,
                              jvmExit,
                              DEFAULT_DRAIN_TIMEOUT,
                              holdAnswer,
                              pushSettledEmitter,
                              storageReadDeadline);
    }

    /// Fully-explicit variant of the hold-aware factory with a caller-supplied drain grace window. Package-private: production
    /// uses the hold-aware factory above, and tests in this package need the short grace.
    static DrainProcedure drainProcedure(InFlightRequestTracker tracker,
                                         Runnable swimLeaveEmitter,
                                         Consumer<DrainReason> drainInitiatedEmitter,
                                         Function<DrainWindow, Promise<DepartureOutcome>> departurePush,
                                         Runnable jvmExit,
                                         TimeSpan drainTimeout,
                                         Supplier<HoldAnswer> holdAnswer,
                                         Consumer<DepartureOutcome> pushSettledEmitter,
                                         LongConsumer storageReadDeadline) {
        return new DrainProcedure(tracker,
                                  swimLeaveEmitter,
                                  drainInitiatedEmitter,
                                  departurePush,
                                  jvmExit,
                                  drainTimeout,
                                  holdAnswer,
                                  pushSettledEmitter,
                                  storageReadDeadline);
    }

    /// A legacy push knows nothing of sole copies: whatever it settles with, the outcome is [DepartureOutcome#COMPLETED].
    private static Function<DrainWindow, Promise<DepartureOutcome>> completedAfter(Supplier<Promise<Unit>> departurePush) {
        return _ -> departurePush.get()
                                 .map(_ -> DepartureOutcome.COMPLETED);
    }

    /// Kick off the §8.2 procedure. Single-shot: re-entries while `DRAINING` or `EXITED`
    /// are no-ops by design (the cluster will not change its mind once a node has
    /// decided to halt itself). The reason decides whether data moves ([#pushFor]): only a
    /// `COMMANDED` drain pushes departure data; every other reason is a local halt that stops
    /// serving and exits with the node's copies intact.
    ///
    /// One re-entry counts (#3374, C-3374-WAIT): whichever reason started the drain, the first `CORE_ABSENCE` ends it within
    /// [ClusterTimeouts#CORE_ABSENCE_DRAIN_GRACE], because the core may already be re-placing this worker's slices.
    @Contract
    public void initiate(DrainReason reason) {
        if (state.compareAndSet(DrainState.INACTIVE, DrainState.DRAINING)) {
            startDrain(reason);
        }

        if (reason == DrainReason.CORE_ABSENCE) {
            endWithinCoreAbsenceGrace();
        }
    }

    private void startDrain(DrainReason reason) {
        drainStartNanos = Time.nanos();
        storageReadDeadline.accept(drainStartNanos + drainTimeout.nanos());
        drainStartMillis = Time.millis();
        initiatedReason.set(reason);
        episodePush.set(pushFor(reason));
        log.warn("DrainProcedure: DRAINING (reason={}) — closing tracker gate, configured grace={}ms",
                 reason,
                 drainTimeout.millis());
        emitDrainInitiatedSafely(reason);
        tracker.setAcceptingNewWork(false);
        tracker.onAllDrained(this::onTrackerDrained);
        SharedScheduler.schedule(this::onGraceExpired, drainTimeout);
    }

    /// Adds a second grace timer and leaves the first one running, so the drain ends at the earlier of the two and is never lengthened,
    /// also when this races the start of the drain. The later timer finds the drain `EXITED` and does nothing. A departure push that
    /// starts later gets the time that is left ([#departureWindow]). One already running is cut at the new end, if that is the
    /// earlier one: its own window was longer, and the exit does not wait for it.
    private void endWithinCoreAbsenceGrace() {
        var grace = ClusterTimeouts.CORE_ABSENCE_DRAIN_GRACE;
        var end = Time.nanos() + grace.nanos();

        if (state.get() != DrainState.DRAINING || !coreAbsenceEndNanos.compareAndSet(NO_CORE_ABSENCE, Option.some(end))) {
            return;
        }

        storageReadDeadline.accept(end);
        log.warn("DrainProcedure: core absent — the drain ends in {}ms at the latest", grace.millis());
        warnIfDepartureIsCut(end);
        SharedScheduler.schedule(this::onGraceExpired, grace);
    }

    /// A push cut by the exit never settles, so [#onPushSettled] cannot warn of the data it leaves at risk. Core absence cuts the
    /// departure only if its end is before the configured one. `drainStartNanos` is read after `trackerDrained` is seen true, so it
    /// is set. `pushSettled` covers every departure leg, so a departure that only waits for the movement leg is warned about too.
    /// The core-absence end is set before `trackerDrained` is read here, and [#onTrackerDrained] sets `trackerDrained` before the
    /// push reads that end, so a push with the longer window is always seen. A push that starts at the same moment may be warned
    /// about although it got the shorter one.
    private void warnIfDepartureIsCut(long coreAbsenceEnd) {
        if (trackerDrained.get() && !pushSettled.get() && coreAbsenceEnd - (drainStartNanos + drainTimeout.nanos()) < 0) {
            log.warn("DrainProcedure: the departure is still running and ends with the drain — sole-copy DHT chunk(s) the push has not "
                    + "confirmed by then may be lost");
        }
    }

    /// The window of a push that starts now. It ends [#HALT_SLACK] before the drain does: at the configured grace, or at the
    /// core-absence grace if that ends earlier. The core-absence end is read once, so the deadline and its cause always agree.
    private DrainWindow departureWindow() {
        var configuredEnd = drainStartNanos + drainTimeout.nanos();

        return coreAbsenceEndNanos.get()
                                  .filter(end -> end - configuredEnd < 0)
                                  .map(end -> DrainWindow.coreAbsenceWindow(end - HALT_SLACK.nanos(),
                                                                            drainStartMillis,
                                                                            this::hasExited))
                                  .or(() -> DrainWindow.drainWindow(configuredEnd - HALT_SLACK.nanos(),
                                                                    drainStartMillis,
                                                                    this::hasExited));
    }

    private boolean hasExited() {
        return state.get() == DrainState.EXITED;
    }

    /// M-A (membership.md section 7.2): a node pushes departure data only under a COMMANDED drain, where the committed authority
    /// has placed the copies elsewhere. A local halt (`QUORUM_LOSS`, `CORE_ABSENCE`, `DIRECTIVE_RETIRED`, and any other reason) only
    /// stops serving: it pushes nothing and narrows no replica set, so its copies stay intact (`NoLastCopyLoss`). The no-op push
    /// settles [DepartureOutcome#COMPLETED] at once, so the quiesced-fork exit gate and the `SETTLED` report are unchanged.
    private Function<DrainWindow, Promise<DepartureOutcome>> pushFor(DrainReason reason) {
        return reason == DrainReason.COMMANDED
               ? departurePush
               : NO_DEPARTURE_PUSH;
    }

    /// Kick off the bounded graceful-departure push (issue #427, D1). Started ONLY from the
    /// tracker-quiesced continuation ([#onTrackerDrained]) — after in-flight accepted requests have
    /// completed — so the chunk enumeration snapshots storage AFTER the last in-flight write lands,
    /// never concurrently with it. The [DrainWindow] bounds it (#2034); `onResult` fires on settle and
    /// flips the `pushSettled` gate. A synchronous throw from the push, or a failed push, is isolated
    /// and counts as [DepartureOutcome#COMPLETED_WITH_DATA_AT_RISK] — the drain must proceed regardless (FER: degrade forward, the exit
    /// gates are unchanged; the guarantee earned is that "not every page was acked" is never read as a clean `COMPLETED`, #3980 D2).
    private void startDeparturePush() {
        runDeparturePushSafely().onResult(result -> onPushSettled(result.or(DepartureOutcome.COMPLETED_WITH_DATA_AT_RISK)));
    }

    private Promise<DepartureOutcome> runDeparturePushSafely() {
        var window = departureWindow();

        return Result.lift(Causes::fromThrowable,
                           () -> episodePush.get()
                                            .apply(window))
                     .fold(DrainProcedure::kickoffFailed, promise -> promise);
    }

    private static Promise<DepartureOutcome> kickoffFailed(Cause cause) {
        log.warn("DrainProcedure: departure push kickoff failed: {} — drain proceeds, data at risk", cause.message());

        return Promise.success(DepartureOutcome.COMPLETED_WITH_DATA_AT_RISK);
    }

    /// Best-effort `SelfDrainInitiated` emit. A throwing emitter does not interrupt the drain — the
    /// emit is purely observability, not a correctness requirement (same philosophy as the SWIM
    /// LEAVE emit). Single-shot: only reached once, immediately after the CAS to DRAINING.
    private void emitDrainInitiatedSafely(DrainReason reason) {
        Result.lift(Causes::fromThrowable,
                    () -> drainInitiatedEmitter.accept(reason))
              .onFailure(cause -> log.warn("DrainProcedure: SelfDrainInitiated emit failed: {} — drain proceeds",
                                           cause.message()));
    }

    /// Whether this node is draining because the leader COMMANDED it (a planned operator or controller drain,
    /// #2014). False for `QUORUM_LOSS` and every other reason: a node that drains because it LOST quorum is
    /// exactly the node whose `QuorumLost` must stay loud.
    public boolean isCommandedDrain() {
        return state.get() != DrainState.INACTIVE && initiatedReason.get() == DrainReason.COMMANDED;
    }

    /// Whether this node is dissolving because it lost the core (`CORE_ABSENCE`, #590): a self-initiated fence, not a
    /// catch-up (#2439). True also once a core absence arrived during a drain that another reason started (#3374). False for every
    /// other reason, `COMMANDED` and `QUORUM_LOSS` included, as long as none arrived.
    public boolean isCoreAbsenceDrain() {
        return state.get() != DrainState.INACTIVE && (initiatedReason.get() == DrainReason.CORE_ABSENCE || coreAbsenceEndNanos.get()
                                                                                                                              .isPresent());
    }

    /// Current observability state. Exposed for `/api/status` projections and tests.
    public DrainState state() {
        return state.get();
    }

    private void onTrackerDrained() {
        log.warn("DrainProcedure: in-flight tracker drained — starting departure push");
        trackerDrained.set(true);
        startDeparturePush();
    }

    /// How the departure push ended, once it settled (#2034). Empty before, and when the grace fork halted first.
    public Option<DepartureOutcome> departureOutcome() {
        return departureOutcome.get();
    }

    /// Departure-push settled (acks in, or its bounded window ended). Records and logs the outcome, then flips the second exit
    /// gate, so the outcome is known before `jvmExit` runs. Then closes the store to reads (#4457) and runs the push-settled emitter
    /// with the outcome: the node reports `SETTLED`.
    private void onPushSettled(DepartureOutcome outcome) {
        departureOutcome.set(Option.some(outcome));
        if (outcome == DepartureOutcome.COMPLETED_WITH_DATA_AT_RISK) {
            log.warn("DrainProcedure: drain completed with data at risk — sole-copy DHT chunk(s) unconfirmed on any survivor, or the push failed; "
                    + "halting anyway (see the departure-push report and the dht-departure-sole-copy-at-risk event)");
        }

        pushSettled.set(true);
        storageReadDeadline.accept(Time.nanos());
        pushSettledEmitter.accept(outcome);
        awaitReportThenExit();
    }

    /// Makes a commanded drain stay up, once `SETTLED` is latched, until [#onSettledReportAnswered] or `wait` (#4715): whoever
    /// deletes this machine learns that way that the drain has ended. Unset, the exit does not wait. A core-absence drain never
    /// waits, as it has no one to tell.
    @Contract
    public void awaitSettledReport(TimeSpan wait) {
        settledReportWait = Option.some(wait);
    }

    /// The `SETTLED` report has left this node.
    @Contract
    public void onSettledReportAnswered() {
        reportReleased.set(true);
        maybeExit();
    }

    private void awaitReportThenExit() {
        settledReportWait.filter(_ -> isCommandedDrain() && !isCoreAbsenceDrain())
                         .onPresent(wait -> SharedScheduler.schedule(this::onSettledReportAnswered, wait))
                         .onEmpty(this::onSettledReportAnswered);
    }

    /// Quiesced-fork exit: both the in-flight tracker AND the departure push must have settled, and the hold seam, read once
    /// here when the push settles, must answer NOT_HELD. HELD or UNKNOWN (never NOT_HELD by absence) forgo the quiesced exit:
    /// the answer is not re-read, so only the grace fork exits. The grace-deadline fork bypasses this entirely (see
    /// [#onGraceExpired]).
    private void maybeExit() {
        if (trackerDrained.get() && pushSettled.get() && reportReleased.get() && holdAnswer.get() == HoldAnswer.NOT_HELD) {
            performExit();
        }
    }

    private void onGraceExpired() {
        if (state.get() == DrainState.DRAINING) {
            log.warn("DrainProcedure: grace expired with in-flight={} — forcing exit", tracker.count());
        }

        performExit();
    }

    @Contract
    private void performExit() {
        if (!state.compareAndSet(DrainState.DRAINING, DrainState.EXITED)) {
            return;
        }

        storageReadDeadline.accept(Time.nanos());
        emitSwimLeaveSafely();
        jvmExit.run();
    }

    /// Best-effort SWIM `LEAVE` emit. A throwing emitter does not interrupt the drain —
    /// the node halts regardless (the LEAVE is an *acceleration* of peer-side suspect
    /// aging, not a correctness requirement; suspect→DEAD aging will detect the
    /// halted node anyway).
    private void emitSwimLeaveSafely() {
        Result.lift(Causes::fromThrowable, swimLeaveEmitter::run).onFailure(cause -> log.warn("DrainProcedure: SWIM LEAVE emit failed: {} — drain proceeds",
                                                                                              cause.message()));
    }
}
