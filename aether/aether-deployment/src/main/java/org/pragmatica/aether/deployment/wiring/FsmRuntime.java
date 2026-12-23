// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// What the two deployment FSM interpreters share (phase-3 design 3): one mailbox, one consumer thread, the timer map that thread owns, the
/// revision watermark of the last snapshot, and the `Close` protocol. The interpreters compose; they decide nothing: every spec rule stays
/// in the pure FSMs (`M/`, `F2/`).
///
/// **Who runs what.** Producers only enqueue ([#deliver], [#deliverKv], [#requestEntry]); [#handle] runs on the consumer thread and
/// nowhere else. A completion callback (a settled write, a finished local op) enqueues a settlement and never calls `step`.
///
/// **The core drop rule (design 4.4).** A KV-sourced input is dropped if it is replay-flagged (a restore never runs while the engine is
/// ACTIVE, so the burst carries install-time values and would regress keys) or if its revision is at or below the revision of the last
/// snapshot (the snapshot already contains it). Both are counted `inputs_total{result=dropped_replay|dropped_revision}`. A worker's interpreter
/// runs the [ReplayRule#WORKER] rule instead: a replay-flagged input is a fact, deduplicated by the same revision (design D8).
///
/// **A worker's install resets the watermark (CTO ruling D8, know `5b4db3a518`).** On a worker every replica snapshot install (an incarnation
/// change, `AHEAD`, any `restoreCommittedSnapshot`, a `restoreSnapshot` of the metadata channel) is a new snapshot for the node FSM. The install
/// itself signals it ([#installedAt], fed by `KVStore.onReplayStart`, ahead of the burst and also when the burst is empty): the watermark becomes the
/// install's revision, whether it is above or below the old one, and the burst, the replay-flagged inputs that follow, is stepped as the
/// authoritative diff. The burst stays open until the next input that is not replay-flagged or the next entry snapshot. A later install signal at
/// the revision of the last install read (or of the entry snapshot) is that install again and changes nothing; a replay-flagged input outside an
/// open burst is judged by the watermark like any other. Named limits: a different install at the same revision as the last one read is taken for
/// it, because the signal carries no incarnation tag; and a worker whose process restarted holds nothing for `ReplicaApplier.admits` to order against.
/// Within one process and one lineage a snapshot below what the replica holds (a lagging core, #2776) is refused before it reaches the store, so no
/// regressed burst is stepped from it (#3359).
///
/// **A failed step is repaired here, once, for both FSMs (#3886).** [#handle] is the one place below the generic `FsmMailbox` catch that sees every
/// item of either FSM fail, M1 (the step threw: the old model is kept, the step's own clears are lost) and M2 (the dispatch threw after the commit:
/// the model says "queued/armed/in-flight" and the effect that would clear it was dropped). A guard latch whose clear rides in the lost step or
/// effect then never opens again, so the FSM is deaf to its own TICK. Nothing here knows a latch: a failed item makes the model untrustworthy, so
/// the runtime (1) says so to the operator ([#stepFailed]), and (2) re-derives the model from the committed store ([#rederive]) one
/// [#recoveryDelayMs] later, as an item of its own. The delay is the one pacing: a poison input that fails again after every re-derivation costs one
/// re-derivation and one warning per period, never a hot loop. A failure during the re-derivation schedules the next one.
abstract class FsmRuntime<I, K, A> {
    private static final Logger log = LoggerFactory.getLogger(FsmRuntime.class);
    /// How long a stop waits for an interpreter (design 7, 2b; the cluster's stop bound): `[guess: 10 s; settled by E-07]`.
    public static final long STOP_WAIT_MS = 10_000L;
    /// How long the mailbox is joined once the consumer has reached `Close`: it exits at once, so this only bounds a consumer that stalls after it.
    private static final long JOIN_MS = 5_000L;
    /// The default recovery period (#3886).
    static final long RECOVERY_DELAY_MS = 30_000L;
    /// No install has been read yet: no revision is negative.
    private static final long NO_INSTALL = -1L;

    private final String name;
    private final long stopWaitMs;
    private final FsmMailbox<FsmItem<I, K>> mailbox;
    private final FsmTimers<K, A> timers;
    private final AtomicBoolean shutDown = new AtomicBoolean();
    private final AtomicBoolean closeRequested = new AtomicBoolean();
    /// Counted down when the shutdown has run, by whoever ran it; every `close()` caller waits on this one completion.
    private final CountDownLatch stopped = new CountDownLatch(1);
    private final ReplayRule replayRule;
    private final FsmTimers.TimerService clock;
    /// A recovery is scheduled and has not run yet; the consumer's only.
    private boolean recoveryPending;
    /// The failure episode (R4, #3886): [Episode#CLEAR], or open since FAILED was reported and until a successful step of the awaited kind closes it.
    /// The consumer's only.
    private Episode episode = Episode.CLEAR;
    /// The item in hand ran a step to the end of its dispatch, and the FSM is live after it (set by [#stepCommitted]; the consumer's only).
    private boolean stepRan;

    private Runnable cancelRecovery = () -> {};

    private long watermark;
    /// The revision of the last install the FSM has read: the open burst's, or the entry snapshot's. A worker's only (design D8).
    private long installRevision = NO_INSTALL;
    /// Whether the burst of the install at [#installRevision] is still being delivered (a worker's only).
    private boolean burstOpen;

    FsmRuntime(String threadName, FsmTimers.TimerService clock) {
        this(threadName, clock, STOP_WAIT_MS);
    }

    FsmRuntime(String threadName, FsmTimers.TimerService clock, long stopWaitMs) {
        this(threadName, clock, stopWaitMs, ReplayRule.CORE);
    }

    FsmRuntime(String threadName, FsmTimers.TimerService clock, long stopWaitMs, ReplayRule replayRule) {
        this.name = threadName;
        this.clock = clock;
        this.replayRule = replayRule;
        this.stopWaitMs = stopWaitMs;
        this.mailbox = FsmMailbox.fsmMailbox(threadName, this::handle, this::shutdown);
        this.timers = FsmTimers.fsmTimers(clock, tick -> offered(mailbox.offer(new FsmItem.Tick<>(tick)), "Timer"));
    }

    // -- the producers' side ----------------------------------------------------------------------------------------
    @Contract
    public void start() {
        mailbox.start();
    }

    /// Enqueues `input`. `false` only after [#close()].
    public boolean deliver(I input) {
        return offered(mailbox.offer(new FsmItem.Input<>(input)), inputName(input));
    }

    /// Enqueues `input` after removing every queued input `superseded` matches: *drop the older, append the newer* (design 3.1, review M1). The
    /// newer input stays behind everything enqueued before it, so a sample that already lacks a node never overtakes that node's removal.
    public boolean deliverCoalescing(I input, Predicate<I> superseded) {
        return offered(mailbox.offerCoalescing(new FsmItem.Input<>(input), item -> supersedes(item, superseded)),
                       inputName(input));
    }

    private static <I, K> boolean supersedes(FsmItem<I, K> item, Predicate<I> superseded) {
        return item instanceof FsmItem.Input<I, K> queued && superseded.test(queued.input());
    }

    /// Enqueues a KV-sourced `input` stamped by the delivering thread with `KVStore.notificationRevision()` and `KVStore.isReplaying()`.
    public boolean deliverKv(I input, long revision, boolean replay) {
        return offered(mailbox.offer(new FsmItem.Kv<>(input, revision, replay)), inputName(input));
    }

    /// Enqueues a worker's replica snapshot install at `revision`, ahead of the replay-flagged inputs of its burst (design D8). Called by the store's
    /// delivering thread at the start of every replay item, so the order in the mailbox is the order of delivery.
    public boolean installedAt(long revision) {
        return offered(mailbox.offer(new FsmItem.Install<>(revision)), "SnapshotInstall");
    }

    /// Asks the consumer to enter: the consumer snapshots at a revision and steps the entry input, but only while not yet active.
    public boolean requestEntry(boolean reconcile) {
        return offered(mailbox.offer(new FsmItem.Entry<>(reconcile)), "EnterRequested");
    }

    /// Design 7 (2a): resolves once the consumer has handled everything enqueued before this call and [#drained()] holds. Already resolved when
    /// the interpreter is closed (nothing is left to wait for; the offer is counted `result=closed`), and when the consumer was never started
    /// (#3173): a node refused or stopped before `start()` has no consumer to take the marker, so a marker would only wait out the stop bound
    /// while the node lingers past the cluster's own stop bound. Nothing was stepped, so no local op is owed either and [#drained()] is skipped.
    public Promise<Unit> drain() {
        if (!mailbox.started()) {
            return Promise.unitPromise();
        }

        var reached = Promise.<Unit> promise();

        return offered(mailbox.offer(new FsmItem.Barrier<>(reached)), "Drain")
               ? reached.flatMap(_ -> drained())
               : Promise.unitPromise();
    }

    /// What must also hold when the consumer has reached a [#drain()] marker. The node interpreter adds that its local ops have run.
    Promise<Unit> drained() {
        return Promise.unitPromise();
    }

    /// Design 4.4, B14: the committed snapshot was restored under this interpreter.
    @Contract
    public boolean stateRestored() {
        return offered(mailbox.offer(new FsmItem.Restored<>()), "StateRestored");
    }

    /// Design 7 (2c): an offer after Close is discarded and counted `inputs_total{result=closed}`.
    private boolean offered(boolean accepted, String input) {
        if (!accepted) {
            count(input, "closed");
        }

        return accepted;
    }

    /// How many timers are armed; read on a quiescent interpreter (tests), since the map belongs to the consumer.
    int armedTimers() {
        return timers.size();
    }

    /// `aether_deployment_fsm_mailbox_depth{fsm}`.
    public int mailboxDepth() {
        return mailbox.depth();
    }

    /// `Close` only (design 7, 2c): cancels every timer and stops the consumer. A write in flight is failed by the engine at its own stop;
    /// its settlement arrives at a closed mailbox and is dropped, because no consumer remains to step it.
    ///
    /// **Bounded (2b, W-27).** The wait for the consumer to reach `Close` is `stopWaitMs`, and that is the whole bound: a consumer that did not
    /// reach it is stuck in an input (an inline `Route` subscriber, P3-Q19), so the mailbox is not joined a second time.
    @Contract
    public void close() {
        closed(stopWaitMs, () -> JOIN_MS).onFailure(this::warnNotClosed);
    }

    /// As [#close()], with the caller's bound for the whole call, the wait for `Close` and the join behind it (#4259): the caller's thread is
    /// free again within `boundMs`. `0` requests the close and waits for nothing. The failure says that the consumer had not reached `Close`
    /// by then; it still shuts down as it exits.
    public Result<Unit> closeWithin(long boundMs) {
        var deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(boundMs);

        return closed(boundMs, () -> millisLeft(deadline)).onFailure(this::warnNotClosed);
    }

    /// What is left until `deadline` ([System#nanoTime]), never negative.
    public static long millisLeft(long deadline) {
        return Math.max(0L,
                        TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
    }

    private Result<Unit> closed(long waitMs, LongSupplier joinMs) {
        return mailbox.onConsumerThread() || mailbox.retireIfConsumerless()
               ? closedHere()
               : closedByConsumer(waitMs, joinMs);
    }

    private Result<Unit> closedHere() {
        shutdown();
        mailbox.close();

        return Result.unitResult();
    }

    private Result<Unit> closedByConsumer(long waitMs, LongSupplier joinMs) {
        return requestShutdown(waitMs).onSuccess(_ -> mailbox.closeWithin(joinMs.getAsLong()))
                              .onFailure(_ -> mailbox.closeWithin(0L));
    }

    // -- the consumer's side ----------------------------------------------------------------------------------------
    /// One item, on the consumer thread. `Close` is outside the repair: a failed stop is not a model to re-derive.
    private void handle(FsmItem<I, K> item) {
        if (item instanceof FsmItem.Close<I, K> close) {
            shutdown();
            mailbox.close();
            close.done().countDown();
        } else {
            Result.lift(Causes::fromThrowable, () -> processed(item)).onFailure(cause -> failed(item, cause));
        }
    }

    /// One item, and the close of the episode it may complete. A close whose sink throws leaves the episode open: the item is a failed item, and the
    /// next successful step closes it.
    private void processed(FsmItem<I, K> item) {
        stepRan = false;
        process(item);
        closeEpisode(item);
    }

    /// FER with a repair (#3886): the consumer survives and the failed input is lost, as before; the model it may have left latched is re-derived
    /// by [#recovered] one period later. The recovery is scheduled BEFORE the event is emitted, so a sink that throws cannot cost the repair.
    private void failed(FsmItem<I, K> item, Cause cause) {
        log.error("{} failed on an input and continues: {}", name, cause.message());
        recoveryDue();
        openEpisode(item, cause);
    }

    /// R4 (#3886, invariant E): a persistent failure is ONE episode. Only the failure that finds it CLEAR reports; the ones inside it are logged, still
    /// schedule their repair, and name the step whose success closes it ([#failedKind]). The episode opens only once the report has returned, so a sink
    /// that throws loses nothing: the next failure reports.
    private void openEpisode(FsmItem<I, K> item, Cause cause) {
        if (!episode.open()) {
            stepFailed(itemName(item), cause);
        }

        episode = episode.afterFailure(failedKind(item));
    }

    /// The step an item's failure waits for: its own kind, except the repair's, which waits for the kind that failed before it.
    private static <I, K> Option<String> failedKind(FsmItem<I, K> item) {
        return item instanceof FsmItem.Recover<I, K>
               ? Option.none()
               : Option.some(itemName(item));
    }

    /// R4 (#3886): the episode closes only on a successful step OF THE AWAITED KIND: the item returned normally, ran a step to the end of its dispatch,
    /// the FSM is live after it, and the repair the failure scheduled has run (a success before the repair proves nothing about a latched model). A
    /// recovery is never that step ([#recovered] clears it), nothing is while Dormant, and a success of another kind is not evidence: a poison tick
    /// does not recover because an unrelated input succeeded between two ticks. `[guess: the item's name is the kind; a failing kind that never occurs
    /// again keeps the episode open until it does]`.
    private void closeEpisode(FsmItem<I, K> item) {
        if (stepRan && !recoveryPending && episode.closesOn(itemName(item))) {
            episodeClosed();
            episode = Episode.CLEAR;
        }
    }

    /// The episode's state, one table (R4, #3886):
    ///
    /// | state | outcome | next | event |
    /// |---|---|---|---|
    /// | CLEAR | a step failed | OPEN(its kind) | FAILED |
    /// | CLEAR | the repair failed (the report was lost) | OPEN(any) | FAILED |
    /// | OPEN(k) | a step failed | OPEN(its kind) | none |
    /// | OPEN(k) | the repair failed | OPEN(k) | none |
    /// | OPEN(k) | a live step of kind k, repair done | CLEAR | RECOVERED |
    /// | OPEN(k) | a live step of kind k, repair pending | OPEN(k) | none |
    /// | OPEN(k) | a live step of another kind | OPEN(k) | none |
    /// | OPEN(k) | a Dormant step, the repair that ran, or no step | OPEN(k) | none |
    /// | CLEAR | anything but a failure | CLEAR | none |
    ///
    /// `kind` is empty for OPEN(any): any live step closes it.
    private record Episode(boolean open, Option<String> kind) {
        static final Episode CLEAR = new Episode(false, Option.none());

        Episode afterFailure(Option<String> failedKind) {
            return failedKind.isPresent() || !open
                   ? new Episode(true, failedKind)
                   : this;
        }

        boolean closesOn(String stepKind) {
            return open && kind.map(stepKind::equals)
                               .or(true);
        }
    }

    /// The latch is set only once the schedule has returned: a schedule that throws leaves nothing latched, so the next failure arms the recovery (R2, #3886).
    private void recoveryDue() {
        if (!recoveryPending) {
            cancelRecovery = clock.schedule(() -> mailbox.offer(new FsmItem.Recover<>()), recoveryDelayMs());
            recoveryPending = true;
        }
    }

    /// The recovery item: re-derive. It tells the operator nothing: a recovery that ran is not a recovered episode (R4, #3886), and the steps it runs are
    /// not evidence of one. A re-derivation that throws is a failed item like any other, and schedules the next.
    private Unit recovered() {
        recoveryPending = false;
        var rederived = rederive();

        stepRan = false;

        return rederived;
    }

    private static String itemName(FsmItem<?, ?> item) {
        return switch (item) {
            case FsmItem.Input<?, ?> input -> inputName(input.input());
            case FsmItem.Kv<?, ?> kv -> inputName(kv.input());
            default -> item.getClass().getSimpleName();
        };
    }

    private void process(FsmItem<I, K> item) {
        switch (item) {
            case FsmItem.Input<I, K> input -> step(input.input());
            case FsmItem.Kv<I, K> kv -> keyValue(kv);
            case FsmItem.Install<I, K> install -> installSignal(install.revision());
            case FsmItem.Tick<I, K> tick -> tick(tick.tick());
            case FsmItem.Entry<I, K> entry -> entry(entry.reconcile());
            case FsmItem.Barrier<I, K> barrier -> barrier.reached().succeed(Unit.unit());
            case FsmItem.Restored<I, K>_ -> restored();
            case FsmItem.Recover<I, K>_ -> recovered();
            case FsmItem.Close<I, K>_ -> {}
        }
    }

    private void keyValue(FsmItem.Kv<I, K> kv) {
        burstOpen = burstOpen && kv.replay();
        if (kv.replay() && replayRule == ReplayRule.CORE) {
            count(inputName(kv.input()), "dropped_replay");
        } else if (kv.replay() && burstOpen) {
            stepAt(kv.input(), kv.revision());
        } else if (kv.revision() <= watermark) {
            count(inputName(kv.input()), "dropped_revision");
        } else {
            stepAt(kv.input(), kv.revision());
        }
    }

    /// A worker's replica install at `revision` (design D8): its burst is the authoritative diff, and what follows dedupes against `revision`. The
    /// install already read (the last one's, or the entry snapshot's) is not opened again. A core never installs under an ACTIVE interpreter, and
    /// the store's listener is not registered there.
    private void installSignal(long revision) {
        if (replayRule == ReplayRule.WORKER && revision != installRevision) {
            watermark = revision;
            installRevision = revision;
            burstOpen = true;
        }
    }

    private void tick(FsmTimers.Tick<K> tick) {
        timers.claim(tick)
              .onPresent(attachment -> fired(tick.id(),
                                             attachment))
              .onEmpty(() -> count("Timer", "dropped_superseded"));
    }

    /// Once: on the consumer at `Close`, on the consumer as it exits after a `close()` whose wait expired, or on the caller when no consumer is
    /// alive. Never on a caller while the consumer thread is alive: the timer map and the FSM state belong to the consumer.
    private void shutdown() {
        if (shutDown.compareAndSet(false, true)) {
            cancelRecovery.run();
            closing();
            timers.close();
            stopped.countDown();
        }
    }

    /// The first caller enqueues the `Close` marker; every caller waits on the same completion, so concurrent callers neither wait out the timeout
    /// for a marker nobody will take nor log a stop timeout the first caller did not have.
    ///
    /// FER: a wait that is interrupted is logged and `close` goes on to stop the consumer anyway; the guarantee is that `close` always
    /// returns, the cost is that timers may not have been cancelled by the consumer before it stops (the map is dropped with the runtime).
    private Result<Unit> requestShutdown(long waitMs) {
        if (closeRequested.compareAndSet(false, true)) {
            mailbox.offer(new FsmItem.Close<>(stopped));
        }

        return Result.lift(Causes::fromThrowable,
                           () -> stopped.await(waitMs, TimeUnit.MILLISECONDS))
                     .mapError(this::interrupted)
                     .flatMap(reached -> reachedClose(reached, waitMs));
    }

    /// The wait is bounded (design 7, 2b): on expiry the consumer is still inside an input; it shuts down as it exits.
    private Result<Unit> reachedClose(boolean reached, long waitMs) {
        return reached
               ? Result.unitResult()
               : CloseNotReached.closeNotReached(name, waitMs).result();
    }

    private Cause interrupted(Cause cause) {
        return Causes.cause("Interrupted while closing " + name + ": " + cause.message());
    }

    @Contract
    private void warnNotClosed(Cause cause) {
        log.warn("{}", cause.message());
    }

    /// The consumer was still inside an input when the wait for its `Close` ended.
    record CloseNotReached(String interpreter, long waitedMs) implements Cause {
        static CloseNotReached closeNotReached(String interpreter, long waitedMs) {
            return new CloseNotReached(interpreter, waitedMs);
        }

        @Override
        public String message() {
            return "deployment-fsm-stop-timeout " + interpreter
                 + " did not reach Close within " + waitedMs
                 + " ms; it shuts down when its current input returns";
        }
    }

    // -- for the subclasses (consumer thread only) -------------------------------------------------------------------
    final FsmTimers<K, A> timers() {
        return timers;
    }

    final Unit offerLast(I input) {
        mailbox.offer(new FsmItem.Input<>(input));

        return Unit.unit();
    }

    /// The snapshot at `revision` was taken: everything stamped at or below it is already in it. On a worker it is also the install the FSM has
    /// read, so a burst at `revision` that follows it is that install's, and deduplicated.
    final Unit snapshotTakenAt(long revision) {
        watermark = Math.max(watermark, revision);
        installRevision = revision;
        burstOpen = false;

        return Unit.unit();
    }

    static String inputName(Object input) {
        return input.getClass()
                    .getSimpleName();
    }

    /// Steps `input` and dispatches its effects.
    abstract Unit step(I input);

    /// Steps a KV-sourced `input` notified at `revision` of the store. The node FSM has no use for it; the cluster FSM judges what it holds
    /// against the snapshot that follows (R5, #3886).
    Unit stepAt(I input, long revision) {
        return step(input);
    }

    /// The consumer was asked to enter.
    abstract Unit entry(boolean reconcile);
    /// A timer the FSM armed fired and is still the live one.
    abstract Unit fired(K id, A attachment);

    /// The committed snapshot was restored (B14). The node FSM needs nothing: a restore is bracketed by the genuine quorum edges, and its replay
    /// burst is dropped by the core rule (design 4.4).
    Unit restored() {
        return count("StateRestored", "ignored");
    }

    /// Counts an input the interpreter dropped before the FSM saw it: `inputs_total{input, result}`.
    abstract Unit count(String input, String result);
    /// The FSM is being closed; its pure state needs no further step unless the subclass says so.
    abstract Unit closing();
    /// A failure episode opened (#3886): the operator-visible event, through the interpreter's own sink. `input` names the item, `cause` what it threw.
    /// Called once per episode, by [#openEpisode] only.
    abstract Unit stepFailed(String input, Cause cause);
    /// The model is re-derived from the committed store (#3886), the way the FSM's own entry derives it, and nothing latched by the failed step
    /// survives. Throws like any step; a throw schedules the next attempt. It reports nothing: a recovery is not a success (R4).
    abstract Unit rederive();
    /// The episode closed: a step succeeded after the repair ran. Closes the event of [#stepFailed]. Called by [#closeEpisode] only.
    abstract Unit episodeClosed();

    /// A step ran to the end of its dispatch (a throw never gets here). `live` is whether the FSM is active after it: a Dormant FSM's step proves
    /// nothing. The last step of an item decides, so a deactivate-then-activate item is judged by its activation.
    final Unit stepCommitted(boolean live) {
        stepRan = live;

        return Unit.unit();
    }

    /// One recovery period: the pacing between a failed item and the re-derivation (and between two re-derivations of a poison input). `[guess: the
    /// cluster FSM's default tick period, the cadence at which it re-derives its work anyway]`.
    long recoveryDelayMs() {
        return RECOVERY_DELAY_MS;
    }
}
