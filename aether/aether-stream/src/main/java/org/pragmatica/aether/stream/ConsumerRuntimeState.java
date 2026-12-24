// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

import org.pragmatica.aether.slice.ConsumerConfig;
import org.pragmatica.aether.slice.ConsumerConfig.ErrorStrategy;
import org.pragmatica.aether.stream.consumer.TransactionalCursorCommit;
import org.pragmatica.aether.stream.forward.RefusalBackoff;
import org.pragmatica.aether.stream.forward.StreamForwardError;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.generation.RewindEpoch;
import org.pragmatica.aether.stream.segment.ConsumerCursorStore;
import org.pragmatica.aether.stream.segment.ConsumerCursorStore.Cursor;
import org.pragmatica.aether.stream.segment.ConsumerCursorStore.CommitOutcome;
import org.pragmatica.aether.stream.segment.SegmentError;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.JitterUtil;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.utility.warning.OperatorWarnings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


final class ConsumerRuntimeState implements StreamConsumerRuntime {
    private static final System.Logger LOG = System.getLogger(ConsumerRuntimeState.class.getName());
    private static final long MIN_POLL_MS = 1L;
    private static final long MAX_POLL_MS = 50L;
    private static final int MAX_POLL_BATCH = 100;
    private static final int DEFAULT_MAX_RETRIES = 5;
    private static final long BASE_BACKOFF_MS = 100;
    private static final long MAX_BACKOFF_MS = 10_000;
    private static final long CONSUMER_TIMEOUT_MS = 60_000L;
    private static final long IDLE_CHECK_INTERVAL_MS = 10_000L;
    /// #654: bounds the final-commit batch in [#close] so a wedged or slow consensus write cannot
    /// hold node shutdown. Well under [org.pragmatica.consensus.rabia.ProtocolConfig#DEFAULT_APPLY_TIMEOUT]
    /// (30s) — a commit that would still succeed given the full apply timeout is treated as failed
    /// for THIS shutdown and reported via [#cursorCommitFailureCount] / [ConsumerState#lastCursorCommitFailure]
    /// rather than holding the node. [design intent — unverified: 5s is not derived from a measured
    /// commit-latency distribution, it is a judgment call reviewed and accepted for this fix].
    private static final TimeSpan CURSOR_COMMIT_SHUTDOWN_BOUND = timeSpan(5).seconds();
    /// #1266: bound on one dead-letter append. The partition's loop is HELD while the append is
    /// unresolved, so an append that never settles (a replication barrier that never answers) would hold
    /// it forever; a timed-out append takes the same retry-with-backoff path as a failed one. A timed-out
    /// append can still land later, and the retry then writes a SECOND entry for the same event: the DLQ
    /// is at-least-once per event and duplicates are possible. Nothing deduplicates them today —
    /// `DeadLetterEntry` carries no messageId; `DlqEnvelope.messageId` is only a candidate key, and only
    /// for topic streams. 30s matches the declarative handler timeout and the consensus apply timeout.
    /// [design intent — unverified: not derived from a measured DLQ-append latency.]
    static final TimeSpan DEAD_LETTER_APPEND_TIMEOUT = timeSpan(30).seconds();
    private static final Cause NULL_PROMISE = Causes.cause("Foreign call returned null instead of a promise");
    /// #1934: the operator-facing lines of a consumer's escaped passes (the first escape of a run with its frames, the
    /// warning and its end) go through slf4j, the logger [OperatorWarnings] writes to.
    private static final Logger ESCAPE_LOG = LoggerFactory.getLogger(ConsumerRuntimeState.class);
    /// #1934: the wait before the pass after the first escaped pass of a run: the old poll-backoff cap, so a single
    /// throw is retried no later than before. Each further escape doubles it up to [#ESCAPE_BACKOFF_CAP_MS].
    static final long ESCAPE_BACKOFF_FIRST_MS = 50L;
    /// #1934: the longest wait between escaped passes. A pass that throws on every attempt then costs one attempt per
    /// cap instead of about 17 a second. [design intent — unverified: 10 s is a guess, not derived from a measured
    /// recovery time; it bounds how late a consumer resumes after a transient throw clears.]
    static final long ESCAPE_BACKOFF_CAP_MS = 10_000L;
    /// #1934: consecutive escaped passes after which `stream-consumer-drain-failing` is raised; about 1.5 s of
    /// continuous throwing at the backoff above. [design intent — unverified: 5 is a guess; an escape is a defect,
    /// not a routine condition, so a short run is already worth an operator's attention.]
    static final int ESCAPES_BEFORE_WARNING = 5;
    /// #1239: a periodic commit waits for nothing — the single-flight slot already keeps periodic
    /// commits apart, and a detach flush cancels the consumer before it is issued.
    /// rev1272 F6: bound on one PERIODIC cursor commit. With one periodic commit in flight per consumer, a
    /// commit that never settles would hold the slot forever and absorb every later checkpoint. Past the
    /// bound the commit's own promise fails (`Promise.timeout` fails the original), so it is counted and
    /// reported like any failed commit, and the retry commits the latest cursor. A timed-out commit can
    /// still land late at the store; since every commit carries the monotonic cursor as it stood at
    /// issue, a late one can step the stored cursor back by at most the progress made since — bounded
    /// redelivery, never loss. Same 5s as [#CURSOR_COMMIT_SHUTDOWN_BOUND]. [design intent — unverified:
    /// not derived from a measured commit-latency distribution.]
    private static final TimeSpan PERIODIC_COMMIT_BOUND = timeSpan(5).seconds();
    private static final Promise<CommitOutcome> NO_PREDECESSOR = Promise.success(CommitOutcome.persisted());
    /// #1403: how long a graceful detach flush ([#flushCursorForKey]) waits for the consumer's in-flight advance — a
    /// delivery whose handler is running or has returned, a retry, a dead-letter append — before it commits the cursor
    /// as it stands. A handler that returned advances within microseconds; the bound exists for one that has not
    /// returned. At the bound the flush commits the pre-delivery cursor (that event is redelivered on reattach,
    /// at-least-once) and logs a WARNING naming the offset. Kept well under [#CURSOR_COMMIT_SHUTDOWN_BOUND] so a
    /// [#close] flush still commits inside the shutdown bound. [design intent — unverified: 1s is a judgment call,
    /// not derived from a measured handler-latency distribution.]
    static final TimeSpan DETACH_ADVANCE_BOUND = timeSpan(1).seconds();
    /// #1960: how long a same-key re-subscription waits for the detach flushes still held on this node
    /// ([#loadCursorAndStart]) before it fetches its cursor anyway. The flush's store commit has no bound of its own, so
    /// without this a wedged commit parks the successor forever. Past the bound the successor starts, the condition is
    /// raised as `stream-consumer-detach-wait-exceeded`, and the late flush, if it ever lands, is refused at consensus
    /// by the scoped advance-only arm (#1961). [guess: 30s, not derived from a measured commit-latency distribution;
    /// well above [#PERIODIC_COMMIT_BOUND] so a slow but live commit is still waited for.]
    static final TimeSpan DETACH_WAIT_BOUND = timeSpan(30).seconds();

    private static final Consumer<CheckpointIssuePoint> NO_CHECKPOINT_ISSUE_PROBE = _ -> {};

    private static final Logger WARNINGS_LOG = LoggerFactory.getLogger(ConsumerRuntimeState.class);

    private final StreamPartitionManager partitionManager;
    private final DeadLetterHandler dlHandler;
    private final Option<ConsumerCursorStore> cursorStore;
    private final Option<TransactionalCursorCommit> transactionalCommit;
    private final PartitionReader reader;
    private final TimeSpan deadLetterAppendTimeout;
    /// #1873: where a consumer's re-seek after a replaced lineage, and #1934's run of escaped delivery passes and its
    /// end, are reported to the operator, late-bound.
    private volatile OperatorWarningSink operatorWarnings = OperatorWarningSink.logOnly();
    /// #1934: the clock the escape backoff is measured on (milliseconds), and where the pass after the backoff and the dead-letter append retry (#2914) are
    /// scheduled. Seams so the backoff's growth is pinned without waiting for it.
    private final LongSupplier clockMs;
    private final DelayedTask delayedTasks;
    /// #2574: the refused-read hold of each consumer loop ([#parkAfterRefusal]).
    private final RefusalBackoff<ConsumerKey> refusalBackoff = RefusalBackoff.refusalBackoff();
    private final ConcurrentHashMap<ConsumerKey, ConsumerState> consumers = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ScheduledFuture<?> idleConsumerChecker;
    private final AtomicLong trailingCommitTimersArmed = new AtomicLong(0);
    /// #654: node-wide count of cursor commits (final flush or periodic checkpoint) that resolved
    /// with a failure or never settled at all ([#reportIfUnsettled]). One counted incident per commit:
    /// whichever of [#reportIfUnsettled], [#onCursorCommitFailure], or [#reportIfLocalOnly] first wins
    /// that commit's own [TrackedCommit#reported] token increments this counter; every other one of
    /// those three that later fires for the SAME commit does not (see [#reportCommitOutcome]).
    /// Survives a consumer's removal from [#consumers] at detach, which a per-consumer-only field could
    /// not. Exposed via [#cursorCommitFailureCount].
    private final AtomicLong cursorCommitFailureCount = new AtomicLong(0);
    /// #654 round 4: every [#observedCommit] invocation — final-detach commit or periodic checkpoint —
    /// registers its [TrackedCommit] here for the life of that ONE commit and removes it on resolution,
    /// so [#finalCommitsSettled] can snapshot every commit in flight at close, not just the fresh
    /// final commits it is about to issue. A periodic [#checkpointIfNeeded] commit still unresolved when
    /// close starts is registered from an earlier call and would otherwise be invisible to the bound
    /// entirely: `closed` only stops NEW poll cycles ([#pollCycle]), it never drains a commit already
    /// issued.
    private final Set<TrackedCommit> inFlightCommits = ConcurrentHashMap.newKeySet();

    /// #1403 (v-str-1914 F1): the graceful detaches of one key whose flush is still pending — held behind the old
    /// consumer's in-flight advance for up to [#DETACH_ADVANCE_BOUND] — per key. A re-subscription of the same key on
    /// this node fetches its cursor only after the last of them settles ([#loadCursorAndStart]), so an old flush can
    /// never land after the successor's own commits and move the group's cursor backwards.
    private final ConcurrentHashMap<ConsumerKey, PendingDetaches> pendingDetachFlushes = new ConcurrentHashMap<>();

    /// #3283: the consumer state holding each key's open `stream-consumer-cursor-unreadable` episode. The episode belongs to
    /// the key, not to one consumer: a successor re-subscribed during the same outage (a new assignment epoch, a restart for
    /// a rewind) takes it over without a second raise. Only a live state that starts closes it, or a cancelled or closed
    /// state that still holds it ([#applyCursorAndStart]).
    private final ConcurrentHashMap<ConsumerKey, ConsumerState> cursorFetchEpisodes = new ConcurrentHashMap<>();

    /// One promise and a counter per key, never a chain of promises: resolving a nested chain recurses once per link
    /// (v-str-1914 N1: a StackOverflowError at ~20k links), this is O(1) however many detaches pile up. The counter is
    /// touched only inside `compute`, which is atomic per key.
    private static final class PendingDetaches {
        final Promise<CommitOutcome> settled = Promise.promise();
        /// #1960: one `stream-consumer-detach-wait-exceeded` per held group, however many successors outwait it.
        private final AtomicBoolean boundExceeded = new AtomicBoolean(false);
        private int pending = 1;

        boolean claimBoundExceeded() {
            return boundExceeded.compareAndSet(false, true);
        }

        PendingDetaches added() {
            pending++;

            return this;
        }

        boolean released() {
            return --pending == 0;
        }
    }

    /// Test-only seam (#1355), run by [#issueCheckpoint] at each [CheckpointIssuePoint]. Volatile because the
    /// issuing thread is a delivery continuation or the shared scheduler, which already exist when a test
    /// installs it; one volatile read per checkpoint is nothing.
    private volatile Consumer<CheckpointIssuePoint> checkpointIssueProbe = NO_CHECKPOINT_ISSUE_PROBE;
    /// #1960: [#DETACH_WAIT_BOUND], shortened by [DetachAwaitsInFlightAdvanceTest] through [#detachWaitBound(TimeSpan)].
    private volatile TimeSpan detachWaitBound = DETACH_WAIT_BOUND;

    ConsumerRuntimeState(StreamPartitionManager partitionManager, DeadLetterHandler dlHandler) {
        this(partitionManager, dlHandler, none(), none());
    }

    ConsumerRuntimeState(StreamPartitionManager partitionManager,
                         DeadLetterHandler dlHandler,
                         Option<ConsumerCursorStore> cursorStore) {
        this(partitionManager, dlHandler, cursorStore, none());
    }

    ConsumerRuntimeState(StreamPartitionManager partitionManager,
                         DeadLetterHandler dlHandler,
                         Option<ConsumerCursorStore> cursorStore,
                         Option<TransactionalCursorCommit> transactionalCommit) {
        this(partitionManager,
             dlHandler,
             cursorStore,
             transactionalCommit,
             StreamConsumerRuntime.localPartitionReader(partitionManager),
             DEAD_LETTER_APPEND_TIMEOUT);
    }

    ConsumerRuntimeState(StreamPartitionManager partitionManager,
                         DeadLetterHandler dlHandler,
                         Option<ConsumerCursorStore> cursorStore,
                         Option<TransactionalCursorCommit> transactionalCommit,
                         PartitionReader reader) {
        this(partitionManager, dlHandler, cursorStore, transactionalCommit, reader, DEAD_LETTER_APPEND_TIMEOUT);
    }

    /// Package-private seam: the dead-letter append bound, shortened by [StreamConsumerRuntimeTest].
    ConsumerRuntimeState(StreamPartitionManager partitionManager,
                         DeadLetterHandler dlHandler,
                         Option<ConsumerCursorStore> cursorStore,
                         Option<TransactionalCursorCommit> transactionalCommit,
                         PartitionReader reader,
                         TimeSpan deadLetterAppendTimeout) {
        this(partitionManager,
             dlHandler,
             cursorStore,
             transactionalCommit,
             reader,
             deadLetterAppendTimeout,
             System::currentTimeMillis,
             SharedScheduler::schedule);
    }

    /// #1934: the clock and scheduler seams of the escape backoff.
    ConsumerRuntimeState(StreamPartitionManager partitionManager,
                         DeadLetterHandler dlHandler,
                         Option<ConsumerCursorStore> cursorStore,
                         Option<TransactionalCursorCommit> transactionalCommit,
                         PartitionReader reader,
                         TimeSpan deadLetterAppendTimeout,
                         LongSupplier clockMs,
                         DelayedTask delayedTasks) {
        this.partitionManager = partitionManager;
        this.dlHandler = dlHandler;
        this.cursorStore = cursorStore;
        this.transactionalCommit = transactionalCommit;
        this.reader = StreamConsumerRuntime.refusingZeroReadEpoch(reader);
        this.deadLetterAppendTimeout = deadLetterAppendTimeout;
        this.clockMs = clockMs;
        this.delayedTasks = delayedTasks;
        this.idleConsumerChecker = SharedScheduler.scheduleAtFixedRate(this::periodicConsumerCheck,
                                                                       TimeSpan.timeSpan(IDLE_CHECK_INTERVAL_MS).millis());
    }

    @Override
    public Result<Unit> subscribe(String streamName, int partition, ConsumerConfig config, ConsumerCallback callback) {
        return subscribe(streamName, partition, config, callback, IdlePolicy.REAP_WHEN_IDLE);
    }

    @Override
    public Result<Unit> subscribe(String streamName,
                                  int partition,
                                  ConsumerConfig config,
                                  ConsumerCallback callback,
                                  IdlePolicy idlePolicy) {
        return subscribeWith(streamName, partition, config, callback, idlePolicy, none());
    }

    @Override
    public Result<Unit> subscribe(String streamName,
                                  int partition,
                                  ConsumerConfig config,
                                  ConsumerCallback callback,
                                  IdlePolicy idlePolicy,
                                  ConsumerFence fence) {
        return subscribeWith(streamName, partition, config, callback, idlePolicy, some(fence));
    }

    @SuppressWarnings("JBCT-NULL-01")
    private Result<Unit> subscribeWith(String streamName,
                                       int partition,
                                       ConsumerConfig config,
                                       ConsumerCallback callback,
                                       IdlePolicy idlePolicy,
                                       Option<ConsumerFence> fence) {
        if (closed.get()) {
            return StreamError.General.CONSUMER_RUNTIME_CLOSED.result();
        }

        var key = ConsumerKey.consumerKey(streamName, partition, config.groupId());
        var state = ConsumerState.consumerState(config, callback, 0L, idlePolicy, fence);

        if (consumers.putIfAbsent(key, state) != null) {
            return StreamError.General.CONSUMER_ALREADY_SUBSCRIBED.result();
        }

        loadCursorAndStart(key, state);

        return success(unit());
    }

    @Override
    public List<SubscriptionSnapshot> subscriptions() {
        return consumers.entrySet()
                        .stream()
                        .map(entry -> toSnapshot(entry.getKey(),
                                                 entry.getValue()))
                        .toList();
    }

    @Override
    public long cursorCommitFailureCount() {
        return cursorCommitFailureCount.get();
    }

    private static SubscriptionSnapshot toSnapshot(ConsumerKey key, ConsumerState state) {
        return new SubscriptionSnapshot(key.streamName(),
                                        key.partition(),
                                        key.groupId(),
                                        state.cursor(),
                                        state.isStalled(),
                                        state.idlePolicy(),
                                        state.lastCursorCommitFailure(),
                                        state.isDeadLetterInFlight(),
                                        state.isRetryInFlight(),
                                        state.isAwaitingCursorFetch(),
                                        state.epoch());
    }

    @Override
    public Result<Unit> unsubscribe(String streamName, int partition, String consumerGroup) {
        var key = ConsumerKey.consumerKey(streamName, partition, consumerGroup);
        var held = holdDetach(key);

        return option(consumers.remove(key)).toResult(StreamError.General.CONSUMER_NOT_FOUND)
                     .onSuccess(state -> cleanupConsumer(key, state, held))
                     .onFailure(_ -> releaseDetach(key, held))
                     .mapToUnit();
    }

    /// #1271: removes the consumer WITHOUT a final flush — its assignment is gone, so the store would
    /// refuse the flush, and nothing it could write belongs to this node any more.
    @Override
    public Result<Unit> abandon(String streamName, int partition, String consumerGroup) {
        var key = ConsumerKey.consumerKey(streamName, partition, consumerGroup);

        return option(consumers.remove(key)).toResult(StreamError.General.CONSUMER_NOT_FOUND)
                     .onSuccess(state -> detachWithoutFlush(key, state))
                     .mapToUnit();
    }

    /// Cancel FIRST (#1239): a cancelled consumer issues no further periodic commit, so the detach flush
    /// — chained behind any periodic commit still in flight ([#flushCursorForKey]) — is the last commit
    /// this consumer ever makes. A consumer whose commit was already refused as `Fenced` (#1271) skips
    /// the flush: it is no longer the assignee, and the store would refuse it the same way. So does one whose final
    /// commit [#flushCursors] has already issued (#4259).
    private void cleanupConsumer(ConsumerKey key, ConsumerState state, PendingDetaches held) {
        checkpointIssueProbe.accept(CheckpointIssuePoint.DETACH_UNREGISTERED);
        detachWithoutFlush(key, state);
        flushFinalCursor(key, state).withResult(_ -> releaseDetach(key, held));
    }

    /// #1403 (v-str-1914 F1, R2): counted BEFORE the consumer leaves [#consumers], so a same-key re-subscription that
    /// sees the key free also sees the pending detach — the flush itself is only issued after the removal, and a store
    /// that blocks its caller would otherwise leave a window with neither. Counted, never replaced: a later detach
    /// whose flush is already settled must not release a successor while an earlier flush is still held.
    private PendingDetaches holdDetach(ConsumerKey key) {
        return pendingDetachFlushes.compute(key,
                                            (_, current) -> current == null
                                                            ? new PendingDetaches()
                                                            : current.added());
    }

    /// The last release of a key removes its entry and settles the promise a waiting successor holds.
    private void releaseDetach(ConsumerKey key, PendingDetaches held) {
        var remaining = pendingDetachFlushes.compute(key,
                                                     (_, current) -> current.released()
                                                                     ? null
                                                                     : current);

        if (remaining == null) {
            held.settled.succeed(CommitOutcome.persisted());
        }
    }

    private void detachWithoutFlush(ConsumerKey key, ConsumerState state) {
        state.cancel();
        endEscapeRunOnCancel(key, state);
        endEpisodesOnCancel(key, state);
        removePushListener(key, state);
    }

    @Override
    public Option<Long> cursorPosition(String streamName, int partition, String consumerGroup) {
        var key = ConsumerKey.consumerKey(streamName, partition, consumerGroup);

        return option(consumers.get(key)).map(ConsumerState::cursor);
    }

    /// Test seam (#1388): how many cursor commits are registered in flight right now. A store stub reads it
    /// from inside `commit()` to pin that a commit is registered BEFORE its own store call.
    int inFlightCommitCount() {
        return inFlightCommits.size();
    }

    /// Test seam (rev1285d F1): whether this consumer's retry hold is set. Package-private for
    /// [StreamConsumerRuntimeTest], whose dead-letter sink reads it at append time — the only moment
    /// at which the hold ordering in [#handleRetryFailureAgain] is observable.
    boolean isRetryInFlight(String streamName, int partition, String consumerGroup) {
        var key = ConsumerKey.consumerKey(streamName, partition, consumerGroup);

        return option(consumers.get(key)).map(ConsumerState::isRetryInFlight)
                     .or(false);
    }

    @Override
    public Option<TransactionalCursorCommit> transactionalCursorCommit() {
        return transactionalCommit;
    }

    @Override
    public DeadLetterHandler deadLetterHandler() {
        return dlHandler;
    }

    /// Safe after [#flushCursors]: every step repeated here ends at once on a consumer it has already ended.
    @Contract
    @Override
    public void close() {
        flushCursors(CURSOR_COMMIT_SHUTDOWN_BOUND).await();
        consumers.forEach(this::detachWithoutFlush);
        consumers.clear();
    }

    /// `closed` is what stops new batches, periodic commits and subscriptions; the cancel stops the rest of a running batch.
    @Override
    public Promise<Unit> flushCursors(TimeSpan bound) {
        if (!closed.compareAndSet(false, true)) {
            return Promise.unitPromise();
        }

        idleConsumerChecker.cancel(false);
        consumers.forEach(this::detachWithoutFlush);
        consumers.forEach(this::flushFinalCursor);

        return finalCommitsSettled(bound);
    }

    /// One final commit per consumer, whichever of [#flushCursors] and [#cleanupConsumer] comes first. A fenced consumer has none.
    private Promise<CommitOutcome> flushFinalCursor(ConsumerKey key, ConsumerState state) {
        return state.isFenced() || !state.claimFinalFlush()
               ? Promise.success(CommitOutcome.persisted())
               : flushCursorForKey(key, state);
    }

    /// #654: batches every consumer's final cursor commit into one bounded wait so a slow or wedged
    /// consensus write cannot hold node stop past `bound` — this runs inside
    /// the #488 ordering window, while [#partitionManager] and the cursor store are still alive.
    /// Each commit's [#observedCommit] handlers are attached BEFORE batching, so a commit that resolves
    /// after the bound still reaches its own [#onCursorCommitFailure] / [#reportIfLocalOnly] path when
    /// it settles — but that is not enough on its own: the documented contract ([#close]'s own javadoc,
    /// `management-api.md`'s redelivery paragraph) says a commit that has not settled within the bound
    /// counts as failed for THIS shutdown even if it later succeeds, and a plain success carries no
    /// failure for those handlers to observe, so a merely SLOW commit would otherwise go uncounted
    /// forever. [#reportIfUnsettled] closes that gap: right when the bound expires, every commit still
    /// unresolved at that instant is marked directly, independent of how it eventually resolves.
    ///
    /// #654 round 4: the batch awaited here is a snapshot of [#inFlightCommits] taken AFTER issuing
    /// every consumer's final commit — not the list of final commits alone. A periodic
    /// [#checkpointIfNeeded] commit fired moments before close started, still unresolved, is registered
    /// in that same set by [#observedCommit] and is bound-awaited (and, if still unsettled, reported)
    /// exactly like a final commit: nothing about the bound cares which call site issued a commit, only
    /// whether it is still open when the bound expires.
    ///
    /// A detach that has left [#consumers] may not have registered its commit yet, so the join also takes every held detach
    /// ([#pendingDetachFlushes]), which settles only after its commit, and the report re-reads the set when the bound expires.
    ///
    /// FER: a commit that fails or is still open at the bound does not stop the shutdown. It is counted and logged, and the consumer
    /// redelivers from its last committed cursor (at-least-once).
    private Promise<Unit> finalCommitsSettled(TimeSpan bound) {
        var detaching = pendingDetachFlushes.values().stream().map(detaches -> detaches.settled);
        var committing = inFlightCommits.stream().map(TrackedCommit::commit);

        return Promise.allOf(Stream.concat(detaching, committing).toList())
                      .timeout(bound)
                      .fold(joined -> joined.fold(_ -> unsettledReported(bound),
                                                  _ -> Promise.unitPromise()));
    }

    private Promise<Unit> unsettledReported(TimeSpan bound) {
        inFlightCommits.forEach(tracked -> reportIfUnsettled(tracked, bound));

        return Promise.unitPromise();
    }

    /// #654 round 4: a commit still unresolved the instant [#finalCommitsSettled]'s bound expires is
    /// reported through [#reportCommitOutcome] exactly as a genuine failure would be — "gave up waiting"
    /// rather than an observed cause — racing on the SAME per-commit [TrackedCommit#reported] token that
    /// [#onCursorCommitFailure] and [#reportIfLocalOnly] use for this same commit if it later settles.
    /// Whichever of the three gets there first owns the one increment and the one ERROR line; the other
    /// two, if they still fire afterward for this SAME commit, log WARNING instead.
    ///
    /// The COUNTER ([#cursorCommitFailureCount]) and the per-consumer DETAIL TEXT
    /// ([ConsumerState#recordCursorCommitFailure]) carry different guarantees here. The counter cannot
    /// be decremented by a later settle: once incremented for this commit it stays incremented, because
    /// a commit that has not settled within the bound counts as failed for THIS shutdown even if it
    /// later succeeds (see [#close]'s own javadoc, `management-api.md`'s redelivery paragraph). The
    /// detail text has no such protection: [#onCursorCommitFailure] and [#reportIfLocalOnly] are the
    /// SAME `observedCommit`-attached handlers already waiting on this promise, and when they eventually
    /// fire they overwrite "unsettled at shutdown bound" with a more precise cause (`local commit: ...`
    /// / `checkpoint publish: ...`) — the exact cause is new information even when the count is not.
    /// That overwrite is NOT provably unobservable: [#subscriptions] can still read
    /// [ConsumerState#lastCursorCommitFailure] for this commit's consumer right up until [#close]
    /// finishes removing it from [#consumers] a few statements later — the window is real, just brief.
    /// The detail text carries no rollback guarantee across that window; only the counter is protected.
    private void reportIfUnsettled(TrackedCommit tracked, TimeSpan bound) {
        if (tracked.commit().isResolved()) {
            return;
        }

        reportCommitOutcome(tracked,
                            "unsettled at shutdown bound",
                            "Cursor commit unsettled at the {0}ms shutdown bound for consumer group {1} on stream {2} partition {3}",
                            bound.millis(),
                            tracked.key().groupId(),
                            tracked.key().streamName(),
                            tracked.key().partition());
    }

    /// #654 round 4: the single place all three paths that can observe a commit's outcome —
    /// [#reportIfUnsettled] (bound expiry), [#onCursorCommitFailure] (a genuine local-commit failure),
    /// and [#reportIfLocalOnly] (a recovered checkpoint-publish failure) — funnel through to record the
    /// detail text, decide the increment, and log. The dedup token lives on the COMMIT
    /// ([TrackedCommit#reported]), not the consumer, so two commits sharing one [ConsumerState] (a
    /// periodic checkpoint still in flight when [#close] issues that same consumer's final commit) are
    /// reported independently instead of racing over one shared per-consumer flag.
    ///
    /// Whichever caller wins [AtomicBoolean#compareAndSet] is the FIRST report for this commit: it
    /// increments [#cursorCommitFailureCount] once and logs at ERROR. Every later call for the SAME
    /// commit — a bound report arriving after the commit already resolved, or a resolution arriving
    /// after the bound already reported it — loses the CAS, does not increment again, and logs at
    /// WARNING instead, so the ERROR-line count and the counter never disagree: exactly one ERROR and
    /// one increment per unsettled commit, ever. The detail text is recorded unconditionally either way.
    private void reportCommitOutcome(TrackedCommit tracked, String detail, String errorTemplate, Object... errorArgs) {
        tracked.state().recordCursorCommitFailure(detail);
        if (tracked.reported().compareAndSet(false, true)) {
            cursorCommitFailureCount.incrementAndGet();
            LOG.log(System.Logger.Level.ERROR, errorTemplate, errorArgs);
        } else {
            LOG.log(System.Logger.Level.WARNING,
                    "Late resolution of an already-reported cursor commit for consumer group {0} on stream {1} partition {2}: {3}",
                    tracked.key().groupId(),
                    tracked.key().streamName(),
                    tracked.key().partition(),
                    detail);
        }
    }

    /// #654 round 4: pairs one commit's promise with the (key, state) [#reportCommitOutcome] logs and
    /// records against, and [#reported] — the per-COMMIT dedup token that lets this commit's bound
    /// report ([#reportIfUnsettled]) and its own eventual resolution ([#onCursorCommitFailure] /
    /// [#reportIfLocalOnly]) race safely for ownership of the single increment. Round 3's token lived on
    /// [ConsumerState] instead, shared by every commit that consumer ever issues; a periodic
    /// [#checkpointIfNeeded] commit still in flight when [#close] issues that SAME consumer's final
    /// commit shared that one flag, so a genuine failure on the periodic commit could be silently
    /// uncounted (already "spent" by the final commit's bound report) or double-counted (a race between
    /// the bound check and the commit's own resolution).
    private record TrackedCommit(ConsumerKey key,
                                 ConsumerState state,
                                 Promise<CommitOutcome> commit,
                                 AtomicBoolean reported) {}

    @Contract
    private void periodicConsumerCheck() {
        reapIdleConsumers(System.currentTimeMillis());
        revalidatePushAttachments();
    }

    /// #1238: a push consumer is driven only by its ring's append listener, and releasing that ring on
    /// role loss (`StreamPartitionManager.completeRelease` -> `OffHeapRingBuffer.close`, which clears
    /// every listener) does not detach the consumer — the assignment can keep it here (the HRW pick over
    /// slice-bearing nodes does not depend on this node's replica role). Left alone it has neither a
    /// listener nor a poller and never delivers again. This check re-attaches any consumer whose ring is
    /// no longer the partition's current one: to the new ring if it re-materialized, else to the poll
    /// loop, whose reader forwards to the owner. Runs on the idle-check tick, so recovery is bounded by
    /// [#IDLE_CHECK_INTERVAL_MS]. Package-private seam for [StreamConsumerRuntimeTest].
    @Contract
    void revalidatePushAttachments() {
        if (closed.get()) {
            return;
        }

        consumers.forEach(this::reattachIfRingReplaced);
    }

    private void reattachIfRingReplaced(ConsumerKey key, ConsumerState state) {
        if (state.isCancelled() || state.pushBuffer().isEmpty() || attachedToCurrentRing(key, state)) {
            return;
        }

        LOG.log(System.Logger.Level.INFO,
                "Partition ring for {0}[{1}] was released under consumer group {2}; re-attaching",
                key.streamName(),
                key.partition(),
                key.groupId());
        removePushListener(key, state);
        subscribePushOrPoll(key, state);
    }

    private boolean attachedToCurrentRing(ConsumerKey key, ConsumerState state) {
        return partitionManager.partitionBuffer(key.streamName(),
                                                key.partition())
                               .flatMap(current -> state.pushBuffer()
                                                        .filter(attached -> attached == current))
                               .isPresent();
    }

    /// Time-injected seam: the reap threshold is 60s, so a test that waited for wall-clock would be
    /// both slow and flaky. Package-private for [StreamConsumerRuntimeTest].
    @Contract
    void reapIdleConsumers(long now) {
        if (closed.get()) {
            return;
        }

        consumers.forEach((key, state) -> reapIfIdleConsumer(key, state, now));
    }

    /// rev1285d N1: a consumer still retrying its subscribe-time cursor fetch has not STARTED, so its
    /// `lastPollTime` is the construction time — without the flag check it reads as idle after 60s and
    /// is reaped, which also stops the fetch retry ([#retryCursorFetch] checks `isCancelled`).
    private void reapIfIdleConsumer(ConsumerKey key, ConsumerState state, long now) {
        if (state.idlePolicy() == IdlePolicy.KEEP_UNTIL_UNSUBSCRIBED || state.isAwaitingCursorFetch()) {
            return;
        }

        var elapsed = now - state.lastPollTime();

        if (elapsed <= CONSUMER_TIMEOUT_MS) {
            return;
        }

        LOG.log(System.Logger.Level.INFO, "Auto-unsubscribed idle consumer {0} (no poll for {1}ms)", key, elapsed);
        unsubscribe(key.streamName(), key.partition(), key.groupId());
    }

    /// #1403 (v-str-1914 F1): the fetch waits for the detach flushes of the same key still pending on this node, so the
    /// successor resumes from the old consumer's final cursor and no detach flush lands after it starts. Not covered by
    /// this gate: a periodic commit that outlived its own `PERIODIC_COMMIT_BOUND` is abandoned by the flush's chain, and
    /// its store write can still land late. Its consensus checkpoint is refused by the applier's scoped advance-only arm
    /// (#1961: a lower offset inside the same `(rewind epoch, owner epoch)` scope, or any offset in an older scope, does
    /// not land, while an operator rewind or a KIP-320 re-seek mints a newer scope and still does). The node-local cursor
    /// ref is a plain replace and can still be lowered; a resume ranks it against the cluster cursor by (epoch, offset).
    ///
    /// #1960: the wait is bounded by [#DETACH_WAIT_BOUND] ([#awaitPendingDetaches]); a flush still held at the bound is
    /// exactly the late commit the #1961 arm refuses at consensus.
    private void loadCursorAndStart(ConsumerKey key, ConsumerState state) {
        cursorStore.onPresent(store -> awaitPendingDetaches(key, state).onResult(_ -> fetchCursorAndStart(store,
                                                                                                          key,
                                                                                                          state,
                                                                                                          1)))
                   .onEmpty(() -> startConsumer(key, state));
    }

    /// #1960 (I-33): the successor is marked awaiting-cursor-fetch BEFORE it waits on the gate, so the idle reaper
    /// ([#reapIfIdleConsumer]) never removes a successor that has not started because an old flush is held.
    private Promise<Unit> awaitPendingDetaches(ConsumerKey key, ConsumerState state) {
        state.markAwaitingCursorFetch();

        return option(pendingDetachFlushes.get(key)).fold(Promise::unitPromise,
                                                          detaches -> boundedDetachWait(key, state, detaches));
    }

    /// #1960: settles when the held flushes of `key` settle, or at [#detachWaitBound] — which is WARNed and raised
    /// ([#detachWaitExceeded]). Waits on its own promise, never on `settled`, because a timeout fails the promise it is
    /// attached to, and `settled` is shared by every successor of the key.
    private Promise<Unit> boundedDetachWait(ConsumerKey key, ConsumerState state, PendingDetaches detaches) {
        var waiter = Promise.<Unit> promise();
        var bound = detachWaitBound;

        detaches.settled.withResult(_ -> waiter.succeed(unit()));

        return waiter.timeout(bound)
                     .fold(result -> result.fold(_ -> detachWaitExceeded(key, state, detaches, bound),
                                                 _ -> Promise.unitPromise()));
    }

    /// #1960: the successor proceeds past a held flush. Raised once per held group, and only while a successor is still
    /// waiting to start (not cancelled: [#close] cancels every registered consumer, so a closed runtime raises nothing);
    /// its recovery is raised when the held flush settles. A flush that never settles is never
    /// recovered: the condition stands, and [#close] reports the commit unsettled at its shutdown bound.
    private Promise<Unit> detachWaitExceeded(ConsumerKey key,
                                             ConsumerState state,
                                             PendingDetaches detaches,
                                             TimeSpan bound) {
        if (!state.isCancelled() && detaches.claimBoundExceeded()) {
            warnDetachWaitExceeded(key, bound);
            detaches.settled.onResult(_ -> raiseDetachWaitSettled(key));
        }

        return Promise.unitPromise();
    }

    @Contract
    private void warnDetachWaitExceeded(ConsumerKey key, TimeSpan bound) {
        OperatorWarnings.raise(WARNINGS_LOG,
                               operatorWarnings,
                               OperatorWarningCode.STREAM_CONSUMER_DETACH_WAIT_EXCEEDED,
                               consumerSubject(key),
                               "Consumer group {} on {}[{}] re-subscribed on this node starts without waiting further for the "
                              + "previous consumer's detach flush, which has not settled within {}ms. If that commit lands later "
                              + "with a lower cursor, the cluster checkpoint refuses it (#1961); the node-local cursor can still "
                              + "be lowered, and a resume ranks both by (epoch, offset)",
                               key.groupId(),
                               key.streamName(),
                               key.partition(),
                               bound.millis());
    }

    @Contract
    private void raiseDetachWaitSettled(ConsumerKey key) {
        OperatorWarnings.raise(WARNINGS_LOG,
                               operatorWarnings,
                               OperatorWarningCode.STREAM_CONSUMER_DETACH_WAIT_SETTLED,
                               consumerSubject(key),
                               "Consumer group {} on {}[{}]: the previous consumer's held detach flush has settled",
                               key.groupId(),
                               key.streamName(),
                               key.partition());
    }

    /// Test-only seam (#1960): shortens [#DETACH_WAIT_BOUND] so the bound is pinned without waiting 30s.
    @Contract
    void detachWaitBound(TimeSpan bound) {
        detachWaitBound = bound;
    }

    /// rev1272 F7: the fetch is LIFTED. A store whose `fetch` threw used to escape out of `subscribe` with
    /// the consumer already registered and never started, so every re-subscribe was refused as already
    /// subscribed. A failed fetch — thrown or returned — is retried with backoff until the store answers
    /// or the consumer goes away; the consumer then starts from the cursor the store holds. It no longer
    /// starts from offset 0 on a failed fetch, which replayed the whole retained partition.
    @Contract
    private void fetchCursorAndStart(ConsumerCursorStore store, ConsumerKey key, ConsumerState state, int attempt) {
        state.markAwaitingCursorFetch();
        lifted(() -> fetchResumeCursor(store, state, key)).onResult(result -> applyCursorAndStart(result,
                                                                                                  store,
                                                                                                  key,
                                                                                                  state,
                                                                                                  attempt));
    }

    /// The stored cursor. It is NOT clamped to the partition's head: it carries the owner epoch it was read under, so the first
    /// read of a resumed consumer is validated like any other (#1873, KIP-320). A cursor above the head of a replaced lineage is
    /// answered with the typed [StreamError.EpochDiverged] and re-seeks, and a resume against an owner that is down or not yet
    /// activated takes the ordinary poll-failure backoff; the only retry loop left here is the cursor store's own.
    private Promise<Option<Cursor>> fetchResumeCursor(ConsumerCursorStore store, ConsumerState state, ConsumerKey key) {
        return fetchCursor(store, state, key.groupId(), key.streamName(), key.partition());
    }

    /// #1271: a fenced consumer resumes only from a cursor written under ITS assignment epoch — and, #1333,
    /// under the rewind epoch that cursor carries. An unfenced consumer has no assignment and cannot have
    /// been rewound, so its cursor is [Cursor#unrewound].
    private static Promise<Option<Cursor>> fetchCursor(ConsumerCursorStore store,
                                                       ConsumerState state,
                                                       String groupId,
                                                       String streamName,
                                                       int partition) {
        return state.fence()
                    .fold(() -> store.fetch(groupId, streamName, partition)
                                     .map(offset -> offset.map(Cursor::unrewound)),
                          fence -> store.fetchCursor(groupId,
                                                     streamName,
                                                     partition,
                                                     fence.epoch()));
    }

    @Contract
    private void applyCursorAndStart(Result<Option<Cursor>> result,
                                     ConsumerCursorStore store,
                                     ConsumerKey key,
                                     ConsumerState state,
                                     int attempt) {
        if (closed.get() || state.isCancelled()) {
            endCursorFetchEpisodeOnCancel(key, state);

            return;
        }

        result.onSuccess(cursor -> startFromCursor(key, state, cursor))
              .onFailure(cause -> retryCursorFetch(store, key, state, attempt, cause));
    }

    /// #1333: the consumer runs — and commits — under the epoch its cursor was fetched with, so a report
    /// derived from its commits is stamped with the rewind that positioned it, never with whatever epoch
    /// is current when the commit happens to resolve.
    @Contract
    private void startFromCursor(ConsumerKey key, ConsumerState state, Option<Cursor> cursor) {
        state.clearAwaitingCursorFetch();
        cursor.onPresent(state::resumeAt);
        startConsumer(key, state);
        endCursorFetchEpisode(key, state);
    }

    @Contract
    private void retryCursorFetch(ConsumerCursorStore store,
                                  ConsumerKey key,
                                  ConsumerState state,
                                  int attempt,
                                  Cause cause) {
        LOG.log(System.Logger.Level.WARNING,
                "Cursor fetch for consumer group {0} on {1}[{2}] failed (attempt {3}); retrying before start: {4}",
                key.groupId(),
                key.streamName(),
                key.partition(),
                attempt,
                cause.message());
        openCursorFetchEpisode(key, state, cause);
        SharedScheduler.schedule(() -> fetchCursorAndStart(store, key, state, attempt + 1),
                                 TimeSpan.timeSpan(computeBackoff(Math.min(attempt, 30))).millis());
    }

    /// #3283: a failed fetch of a live state makes it the key's holder. Raised only when no state held the episode: a
    /// successor whose fetch fails while its predecessor's episode is open takes that episode over.
    @Contract
    void openCursorFetchEpisode(ConsumerKey key, ConsumerState state, Cause cause) {
        if (cursorFetchEpisodes.put(key, state) == null) {
            reportCursorUnreadable(key, cause);
        }
    }

    /// #3283: a state that started closes the key's episode, whichever state opened it. One cancelled between its fetch and
    /// its start did not start, so it closes the episode as a cancelled state does.
    /// Package-private with [#openCursorFetchEpisode]: that window lies between two cancel checks, so only
    /// `ConsumerCursorFetchEpisodeTest` can force it.
    @Contract
    void endCursorFetchEpisode(ConsumerKey key, ConsumerState state) {
        if (!state.cursorInitialized()) {
            endCursorFetchEpisodeOnCancel(key, state);
        } else if (cursorFetchEpisodes.remove(key) != null) {
            reportCursorReadable(key, "a fetch read the cursor and the consumer started from it");
        }
    }

    /// #3283: a cancelled or closed state closes the episode only while it still holds it; one taken over by a successor
    /// stays open for the successor. It never reports a start: it does not start.
    @Contract
    private void endCursorFetchEpisodeOnCancel(ConsumerKey key, ConsumerState state) {
        if (cursorFetchEpisodes.remove(key, state)) {
            reportCursorReadable(key,
                                 "the consumer was cancelled while its fetch was failing; it no longer retries here");
        }
    }

    /// #3283: once per episode of a key ([#openCursorFetchEpisode]); [#reportCursorReadable] closes it. Between the two, no
    /// consumer of the key has started: every holder's fetch failed, and a state that started would have closed it.
    @Contract
    private void reportCursorUnreadable(ConsumerKey key, Cause cause) {
        OperatorWarnings.raise(WARNINGS_LOG,
                               operatorWarnings,
                               OperatorWarningCode.STREAM_CONSUMER_CURSOR_UNREADABLE,
                               consumerSubject(key),
                               "Consumer group {} on {}[{}] has not started: its cursor fetch failed and is retried with backoff; it "
                              + "does not start at the reset point instead: {}",
                               key.groupId(),
                               key.streamName(),
                               key.partition(),
                               cause.message());
    }

    @Contract
    private void reportCursorReadable(ConsumerKey key, String outcome) {
        OperatorWarnings.raise(WARNINGS_LOG,
                               operatorWarnings,
                               OperatorWarningCode.STREAM_CONSUMER_CURSOR_READABLE,
                               consumerSubject(key),
                               "Consumer group {} on {}[{}] cursor fetch is no longer failing: {}",
                               key.groupId(),
                               key.streamName(),
                               key.partition(),
                               outcome);
    }

    private void startConsumer(ConsumerKey key, ConsumerState state) {
        if (closed.get() || state.isCancelled()) {
            return;
        }

        state.markCursorInitialized();
        subscribePushOrPoll(key, state);
    }

    /// #654: the final commit for one consumer at detach (either interactive [#unsubscribe] or batch
    /// [#close]). [#observedCommit] registers the commit into [#inFlightCommits] before returning it,
    /// which is how [#finalCommitsSettled] bound-awaits it — not this method's return value, which
    /// [#cleanupConsumer]'s call discards on purpose: a single interactive detach does not gate node
    /// shutdown, so nothing there needs to await it, and the failure is already logged/counted inside
    /// [#observedCommit] regardless of who awaits.
    ///
    /// #1239: chained behind the consumer's periodic commit if one is still in flight, so the two never
    /// overlap for one key — the final commit is issued only once the periodic one settles, and carries
    /// the cursor as it stands then. It is registered in [#inFlightCommits] immediately, so a periodic
    /// commit that never settles leaves BOTH counted as unsettled at the shutdown bound.
    ///
    /// #1403: and behind the consumer's in-flight advance ([#afterInFlightAdvance]), bounded by
    /// [#DETACH_ADVANCE_BOUND], so an event whose handler completed before the detach is committed past rather than
    /// redelivered on reattach. The flush is chained, never awaited here, so a handler that detaches its own consumer
    /// cannot wait on itself.
    private Promise<CommitOutcome> flushCursorForKey(ConsumerKey key, ConsumerState state) {
        if (!state.cursorInitialized()) {
            return Promise.success(CommitOutcome.persisted());
        }

        return observedCommit(key,
                              state,
                              afterInFlightAdvance(key, state).fold(_ -> state.periodicCommit()));
    }

    /// #1403: settles once the consumer's in-flight advance has landed — at once when none is in flight, or when the
    /// cursor is already past it — or when [#DETACH_ADVANCE_BOUND] expires, which is WARNed: the flush then commits the
    /// cursor before that offset, and the event is redelivered on reattach. Waits on its own promise, never on the
    /// slot's, because a timeout fails the promise it is attached to.
    private Promise<Unit> afterInFlightAdvance(ConsumerKey key, ConsumerState state) {
        var inFlight = state.inFlightAdvance();

        if (state.cursor() > inFlight.offset()) {
            return Promise.unitPromise();
        }

        var waiter = Promise.<Unit> promise();

        inFlight.done().withResult(waiter::resolve);

        return waiter.timeout(DETACH_ADVANCE_BOUND)
                     .fold(result -> result.fold(_ -> advanceUnsettledAtDetach(key,
                                                                               state,
                                                                               inFlight.offset()),
                                                 _ -> Promise.unitPromise()));
    }

    private static Promise<Unit> advanceUnsettledAtDetach(ConsumerKey key, ConsumerState state, long offset) {
        LOG.log(System.Logger.Level.WARNING,
                "Detach of consumer group {0} on {1}[{2}]: the delivery of offset {3} did not complete within {4}ms; committing cursor {5}, so offset {3} is redelivered on reattach",
                key.groupId(),
                key.streamName(),
                key.partition(),
                offset,
                DETACH_ADVANCE_BOUND.millis(),
                state.cursor());

        return Promise.unitPromise();
    }

    /// #1403: the slot is settled by its own owner once the advance (or the failure handling that replaces it) has run.
    @Contract
    private static void settledAfter(ConsumerState.InFlightAdvance inFlight, Runnable work) {
        work.run();
        inFlight.settle();
    }

    private void subscribePushOrPoll(ConsumerKey key, ConsumerState state) {
        partitionManager.partitionBuffer(key.streamName(),
                                         key.partition())
                        .onPresent(buffer -> registerPushListener(buffer, key, state))
                        .onEmpty(() -> scheduleNextPoll(key, state));
    }

    /// #1238: the listener only reports FUTURE appends, so the loop is kicked once right after it is
    /// installed — events already in the ring (a restart resuming behind the head, a warm-up event
    /// published before attach) are delivered now instead of waiting for the next append.
    private void registerPushListener(OffHeapRingBuffer buffer, ConsumerKey key, ConsumerState state) {
        LongConsumer listener = _ -> onAppend(key, state);

        state.pushAttachment(buffer, listener);
        buffer.addAppendListener(listener);
        detachIfCancelledMeanwhile(key, state);
        requestDrain(key, state);
    }

    /// Review rev1272 F3: a re-attach ([#reattachIfRingReplaced]) can race [#unsubscribe]. `cancel()` runs
    /// BEFORE the unsubscribe's listener removal, so re-checking it AFTER installing closes the window:
    /// either the unsubscribe's removal sees this attachment, or this check sees the cancellation and
    /// removes it (removing twice is harmless).
    private void detachIfCancelledMeanwhile(ConsumerKey key, ConsumerState state) {
        if (state.isCancelled()) {
            removePushListener(key, state);
        }
    }

    /// Detaches from the ring the listener was REGISTERED on, not whatever ring the partition resolves
    /// to now — after a release and re-materialization those differ (#1238).
    private void removePushListener(ConsumerKey key, ConsumerState state) {
        state.pushBuffer().onPresent(buffer -> state.pushListener()
                                                    .onPresent(buffer::removeAppendListener));
        state.clearPushAttachment();
    }

    private void checkpointIfNeeded(ConsumerKey key, ConsumerState state) {
        if (state.shouldCheckpoint()) {
            requestCheckpoint(key, state);
        }
    }

    /// #1239: the periodic checkpoint is a single-flight loop per consumer. A request made while a commit
    /// is in flight (or waiting out a retry backoff) only marks one pending; whoever holds the slot then
    /// commits the cursor as it stands AT ISSUE time, so requests coalesce to the latest cursor and two
    /// periodic commits for one key can never land out of order. Delivery never waits on any of this —
    /// the commit's outcome is observed on its own continuation (#654's non-gating property).
    @Contract
    private void requestCheckpoint(ConsumerKey key, ConsumerState state) {
        state.markCheckpointPending();
        if (state.tryStartCheckpoint()) {
            issueCheckpoint(key, state);
        }
    }

    /// #1355: the slot a detach flush chains behind ([#flushCursorForKey]) is handed a fresh promise FIRST —
    /// before the cancellation check and before the store call — so a flush reading it at any point during
    /// this issue finds the commit it must wait for. Assigning it after [#observedCommit] returned left the
    /// previous, settled commit in the slot while the store call had already been made, the [TrackedCommit]
    /// registered, three handlers attached and the timeout armed; a flush arriving in that window was issued
    /// at once, beside this commit. Assigning before the check also closes the narrower interleaving
    /// check(not cancelled) → `cancel()` → flush reads the settled slot → this commit is issued anyway.
    /// On the bail path nothing is issued, so the slot is settled at once — only its SETTLEMENT is read
    /// (`predecessor.fold(_ -> …)`), never its value. The slot resolves inline from the chain
    /// (`withResult`), ahead of the asynchronous [#afterCheckpoint] event, so it never lags the commit.
    @Contract
    private void issueCheckpoint(ConsumerKey key, ConsumerState state) {
        Promise<CommitOutcome> periodic = Promise.promise();

        state.periodicCommit(periodic);
        checkpointIssueProbe.accept(CheckpointIssuePoint.SLOT_ASSIGNED);
        if (closed.get() || state.isCancelled() || state.isFenced()) {
            periodic.succeed(CommitOutcome.persisted());
            state.finishCheckpoint();

            return;
        }

        state.clearCheckpointPending();
        checkpointIssueProbe.accept(CheckpointIssuePoint.BEFORE_STORE_CALL);
        observedCommit(key, state, NO_PREDECESSOR).timeout(PERIODIC_COMMIT_BOUND)
                      .withResult(periodic::resolve)
                      .onResult(result -> afterCheckpoint(key, state, result));
    }

    /// Test-only seam (#1355): install a probe that [#issueCheckpoint] runs at each [CheckpointIssuePoint] —
    /// the points at which a detach flush must already find the slot holding this commit. A probe that parks
    /// the issuing thread there while the test detaches the consumer makes the race deterministic instead
    /// of scheduler-dependent. Production never touches it.
    @Contract
    void checkpointIssueProbe(Consumer<CheckpointIssuePoint> probe) {
        checkpointIssueProbe = probe;
    }

    /// Where [#issueCheckpoint] runs the test-only [#checkpointIssueProbe] (#1355).
    enum CheckpointIssuePoint {
        /// After the slot holds this commit, before the cancellation check.
        SLOT_ASSIGNED,
        /// After the cancellation check, before the store call.
        BEFORE_STORE_CALL,
        /// #4259: a detach has left [#consumers] and has not yet registered its final commit.
        DETACH_UNREGISTERED
    }

    /// Retries on a failed commit AND on a [CommitOutcome.LocalOnly] one: a commit whose cluster
    /// checkpoint did not land has not persisted the cursor where failover reads it (#1239).
    @Contract
    private void afterCheckpoint(ConsumerKey key, ConsumerState state, Result<CommitOutcome> result) {
        result.onSuccess(outcome -> checkpointSettled(key, state, outcome)).onFailure(_ -> retryCheckpoint(key, state));
    }

    @Contract
    private void checkpointSettled(ConsumerKey key, ConsumerState state, CommitOutcome outcome) {
        switch (outcome) {
            case CommitOutcome.Persisted _ -> checkpointPersisted(key, state);
            case CommitOutcome.LocalOnly _ -> retryCheckpoint(key, state);
            case CommitOutcome.Fenced _ -> state.finishCheckpoint();
        }
    }

    /// The trigger counters reset only here, on a commit that SUCCEEDED. A request absorbed while that
    /// commit was in flight is honoured one checkpoint interval later rather than immediately, which
    /// keeps the commit rate at the configured cadence instead of one commit per commit latency — and
    /// still lands the tail of a burst that ended while the commit was outstanding.
    @Contract
    private void checkpointPersisted(ConsumerKey key, ConsumerState state) {
        state.resetCheckpointCounters();
        state.resetCheckpointAttempts();
        state.finishCheckpoint();
        if (state.isCheckpointPending() && state.tryStartCheckpoint()) {
            scheduleCheckpoint(key, state, state.checkpointInterval());
        }
    }

    /// A failed periodic commit keeps the slot and retries with backoff until it persists or the
    /// consumer goes away (FER: the failure is already counted and surfaced by [#observedCommit]; the
    /// retry is what moves the persisted cursor forward on a partition that receives no further event).
    /// Each retry re-reads the cursor, so it commits the newest value, never the one that failed.
    @Contract
    private void retryCheckpoint(ConsumerKey key, ConsumerState state) {
        var attempt = Math.min(state.incrementCheckpointAttempts(), 30);

        scheduleCheckpoint(key,
                           state,
                           TimeSpan.timeSpan(computeBackoff(attempt)).millis());
    }

    @Contract
    private void scheduleCheckpoint(ConsumerKey key, ConsumerState state, TimeSpan delay) {
        SharedScheduler.schedule(() -> issueCheckpoint(key, state), delay);
    }

    /// #654: the single place that performs a cursor commit and observes its outcome — shared by the
    /// detach paths ([#flushCursorForKey]) and the periodic path ([#checkpointIfNeeded]), closing the
    /// discard defect for both call sites at once. A missing [#cursorStore] (no persistence configured)
    /// has nothing to commit and nothing to fail, so it resolves as persisted rather than going through
    /// [#onCursorCommitFailure]. `predecessor` is the commit this one must not overlap (#1239).
    private Promise<CommitOutcome> observedCommit(ConsumerKey key,
                                                  ConsumerState state,
                                                  Promise<CommitOutcome> predecessor) {
        return cursorStore.map(store -> issueTrackedCommit(key, state, store, predecessor))
                          .or(Promise.success(CommitOutcome.persisted()));
    }

    /// #654 round 2: clears the consumer's recorded failure OPTIMISTICALLY at the start of the attempt,
    /// not on the outer promise's success — a store composed of sub-stages (e.g. the node's
    /// cluster-aware store) can settle this promise successfully with a [CommitOutcome.LocalOnly]
    /// outcome, and [#reportIfLocalOnly] runs from the same `.onSuccess` that would otherwise have
    /// cleared it, so clearing there would erase what it just recorded.
    ///
    /// #654 round 4 (JBCT): extracted out of [#observedCommit]'s `cursorStore.map` lambda, which had
    /// grown into a five-statement block. Mints THIS commit's [TrackedCommit] — and its own dedup token
    /// — right here, the one entry point shared by both call sites via [#observedCommit], and registers
    /// it into [#inFlightCommits] before the commit can possibly resolve, so a `store.commit(...)` that
    /// resolves synchronously never leaves a stale entry behind (the registration happens before
    /// `onResult` is even attached).
    ///
    /// #1239: the store call waits for `predecessor` to settle (either way) and reads the cursor THEN;
    /// the tracked promise is the whole chain, so it is registered and bound-awaited from the moment it
    /// is requested.
    ///
    /// #1388: registered BEFORE the store call, not after it. `store.commit(...)` runs inline on this thread
    /// when `predecessor` is already settled (the periodic path), and a [#close] running concurrently takes
    /// its [#finalCommitsSettled] snapshot the moment the store answers — with the registration after
    /// the call, a store that stalls (or a thread descheduled between the call and the `add`) left that
    /// commit out of the snapshot, so it was neither bound-awaited nor counted for this shutdown. The
    /// [TrackedCommit] therefore carries a handle minted before the chain exists, settled from the chain as
    /// a regular completion (`withResult`, immediate on resolution).
    ///
    /// #1401: the outcome is counted with `with*()` too, attached BEFORE the handle's `withResult`.
    /// Attachment order is execution order: `with*()` actions run inline in the resolver's frame, in the
    /// order attached and before any dependent or join; `on*()` handlers are dispatched asynchronously.
    /// With the count on an `onFailure`, a periodic commit whose own [#PERIODIC_COMMIT_BOUND] timeout
    /// settled its handle just before [#close]'s bound was skipped there (correctly — settled) while its
    /// increment landed after the caller had already read the count. Counted first, nothing that sees the
    /// handle settled — the bound's `allOf` join above all — can see the count still short. A chain a
    /// synchronously-failing store has already settled runs them inline at attachment, as before.
    private Promise<CommitOutcome> issueTrackedCommit(ConsumerKey key,
                                                      ConsumerState state,
                                                      ConsumerCursorStore store,
                                                      Promise<CommitOutcome> predecessor) {
        state.clearCursorCommitFailure();
        var tracked = new TrackedCommit(key, state, Promise.promise(), new AtomicBoolean(false));

        inFlightCommits.add(tracked);
        var commit = predecessor.fold(_ -> lifted(() -> commitCursor(store, key, state)));
        // Attachment order is execution order (Promise.processActions): count, then unregister, then settle
        // the handle — all inline in the frame that resolves `commit`, none on an async event.
        commit.withSuccess(outcome -> reportIfLocalOnly(tracked, outcome));
        commit.withFailure(cause -> onCursorCommitFailure(tracked, cause));
        commit.withResult(_ -> inFlightCommits.remove(tracked));
        commit.withResult(tracked.commit()::resolve);

        return commit;
    }

    /// #1271: a fenced consumer commits under ITS assignment epoch, so the store can refuse it once the
    /// assignment has moved — and, #1333, under the rewind epoch it resumed with, so a report derived from
    /// the commit is stamped with the rewind that positioned it and the applier can refuse a zombie's
    /// pre-rewind checkpoint. An unfenced consumer commits the plain offset.
    private static Promise<CommitOutcome> commitCursor(ConsumerCursorStore store,
                                                       ConsumerKey key,
                                                       ConsumerState state) {
        return state.fence()
                    .fold(() -> store.commit(key.groupId(),
                                             key.streamName(),
                                             key.partition(),
                                             state.cursor()),
                          fence -> store.commit(key.groupId(),
                                                key.streamName(),
                                                key.partition(),
                                                state.cursor(),
                                                fence.epoch(),
                                                state.epoch(),
                                                state.storedOwnerEpoch()));
    }

    /// #654 round 2 / #1239: `commit(...)` settled successfully but its cluster checkpoint did not land —
    /// the cause arrives on THIS commit's outcome, so it can never be read against another commit — and
    /// is folded into the same surface a local-commit failure uses. #654 round 4: routes through
    /// [#reportCommitOutcome] on the SAME per-commit token [#reportIfUnsettled] and
    /// [#onCursorCommitFailure] use for this commit, so a local-only outcome arriving after the bound
    /// already reported this commit unsettled logs WARNING, not a second ERROR, and does not increment
    /// [#cursorCommitFailureCount] again.
    private void reportIfLocalOnly(TrackedCommit tracked, CommitOutcome outcome) {
        switch (outcome) {
            case CommitOutcome.LocalOnly(var cause) -> reportCheckpointRecovered(tracked, cause.message());
            case CommitOutcome.Fenced(var detail) -> reportFenced(tracked, detail);
            case CommitOutcome.Persisted _ -> {}
        }
    }

    /// #1271: the store refused a commit because this node no longer holds the consumer assignment.
    /// Not a failure to retry or count — a verdict: delivery stops at the next pass (the fence is
    /// latched here, before any later pass can read it) and the node's reconcile detaches without a
    /// final flush.
    private void reportFenced(TrackedCommit tracked, String detail) {
        tracked.state().markFenced();
        tracked.state().recordCursorCommitFailure("fenced: " + detail);
        LOG.log(System.Logger.Level.WARNING,
                "Cursor commit refused — consumer assignment moved away from this node; delivery stopped for consumer group {0} on stream {1} partition {2}: {3}",
                tracked.key().groupId(),
                tracked.key().streamName(),
                tracked.key().partition(),
                detail);
    }

    private void reportCheckpointRecovered(TrackedCommit tracked, String detail) {
        reportCommitOutcome(tracked,
                            "checkpoint publish: " + detail,
                            "Cursor commit checkpoint-publish recovered for consumer group {0} on stream {1} partition {2}: {3}",
                            tracked.key().groupId(),
                            tracked.key().streamName(),
                            tracked.key().partition(),
                            detail);
    }

    /// #654 round 4: routes through [#reportCommitOutcome] on the SAME per-commit token
    /// [#reportIfUnsettled] and [#reportIfLocalOnly] use for this commit — a local-commit failure
    /// arriving after the bound already reported this commit unsettled logs WARNING, not a second ERROR,
    /// and does not increment [#cursorCommitFailureCount] again; the exact failure cause is still
    /// recorded, since it is new information even when the count is not.
    private void onCursorCommitFailure(TrackedCommit tracked, Cause cause) {
        reportCommitOutcome(tracked,
                            "local commit: " + cause.message(),
                            "Cursor commit (local) failed for consumer group {0} on stream {1} partition {2}: {3}",
                            tracked.key().groupId(),
                            tracked.key().streamName(),
                            tracked.key().partition(),
                            cause.message());
    }

    private void scheduleNextPoll(ConsumerKey key, ConsumerState state) {
        if (state.isCancelled()) {
            return;
        }

        var delay = TimeSpan.timeSpan(state.currentPollMs.get()).millis();
        var future = SharedScheduler.schedule(() -> pollAndReschedule(key, state), delay);

        state.scheduledFuture(future);
    }

    /// Poll-mode tick: a TRIGGER for the consumer's one delivery loop ([#requestDrain]), then the next
    /// tick. Reads cannot stack on one offset — the #535 hazard of a routed read's network round trip —
    /// because a tick that lands while a pass is running only marks the loop dirty (#1238).
    @Contract
    private void pollAndReschedule(ConsumerKey key, ConsumerState state) {
        requestDrain(key, state);
        scheduleNextPoll(key, state);
    }

    /// Push-listener entry point, run synchronously on the NOTIFYING thread — the appender today, the
    /// ring's per-partition notifier once #1258 lands. It only requests a drain, which never runs a handler
    /// on this thread; a pass already running for this consumer picks the new event up instead of a
    /// second cycle starting beside it (#1238).
    @Contract
    private void onAppend(ConsumerKey key, ConsumerState state) {
        requestDrain(key, state);
    }

    /// #1238: the single entry to the consumer's delivery loop — push notifications, poll ticks, subscribe,
    /// and the release of a retry or dead-letter hold all come through here. `dirty` records that there
    /// may be something new to read; only the caller that flips `running` false->true starts a pass, so
    /// at most one pass per (group, partition) runs at any instant and nothing ever delivers one offset
    /// twice concurrently. The pass itself is DISPATCHED ([#continueDrain]), never run on the caller: the
    /// caller may be the ring's notifying thread, where an inline handler can re-enter the publish path
    /// (a handler that publishes to another partition — the #1258 deadlock) or stall every later
    /// notification for the partition, or a subscriber, which must not run slice code synchronously.
    ///
    /// #1934: while a run of escaped passes is backing off, a trigger only marks the loop dirty; the pass after the
    /// backoff is started by [#resumeAfterEscapeBackoff]. Without that, a push-mode consumer whose pass throws on every
    /// attempt ran one pass per append.
    @Contract
    private void requestDrain(ConsumerKey key, ConsumerState state) {
        state.markDirty();
        if (state.inEscapeBackoff(clockMs.getAsLong())) {
            return;
        }

        if (state.tryStartDrain()) {
            continueDrain(key, state);
        }
    }

    /// One pass of the loop. `dirty` is cleared BEFORE the read, so an append that lands after the read
    /// re-arms it and [#afterDrainPass] runs another pass rather than stranding that event.
    ///
    /// Review rev1272 F1: the pass ALWAYS ends in [#afterDrainPass], which is what releases `running`.
    /// The synchronous part of the cycle runs inside a lift ([#guardedCycle]) — the finally-equivalent for
    /// this task body — and every foreign call reached asynchronously (handler, read continuation,
    /// delivery outcome, cursor store) is lifted where it is made, because a throw inside a Promise
    /// continuation escapes on the resolving thread and the pass would never settle. A literal `finally`
    /// here would be wrong: the pass usually continues after this method returns, and releasing `running`
    /// then would start a second pass beside it.
    @Contract
    private void drainPass(ConsumerKey key, ConsumerState state) {
        if (state.inEscapeBackoff(clockMs.getAsLong())) {
            yieldToBackoff(key, state);

            return;
        }

        state.clearDirty();
        vmBoundedCycle(key, state).onResult(result -> afterDrainPass(key, state, result));
    }

    /// #2875: a trigger that passed [#requestDrain]'s backoff check just before a pass parked the loop wins `running` the
    /// moment that pass releases it, so a pass could start INSIDE the hold and re-read at once (a first hold measured 0 ms).
    /// The check is repeated here, once the pass owns `running`: it releases the loop untouched (`dirty` stays set) and the
    /// park's end re-drives it. If the park ended while this pass held `running`, [#requestDrain] re-starts the loop, because
    /// the park's own re-drive found `running` taken.
    @Contract
    private void yieldToBackoff(ConsumerKey key, ConsumerState state) {
        state.finishDrain();
        requestDrain(key, state);
    }

    /// #1367: since #1311 `Result.lift` rethrows a [VirtualMachineError] instead of mapping it, so one thrown out of
    /// [#pollCycle] escapes [#guardedCycle] before any pass promise exists, and `running` would stay set until restart
    /// — every later trigger only marking the loop dirty. Same convention as `OffHeapRingBuffer.notifyGuarded`: a
    /// [StackOverflowError] is the pass's own runaway recursion, recovered once the stack unwinds, so it is a failed
    /// pass like any other throw ([PassEscape], then [#afterFailedPass]); every other `VirtualMachineError` means
    /// the JVM itself is failing, so the loop is released the way a failed pass releases it and the error propagates.
    /// The consumer is not stopped either way: its next trigger runs a pass. Only the SYNCHRONOUS escape is caught
    /// here, never one from the pass's continuation, which may already have released or re-scheduled the loop.
    @SuppressWarnings("JBCT-EX-01")
    private Promise<Boolean> vmBoundedCycle(ConsumerKey key, ConsumerState state) {
        try {
            return guardedCycle(key, state);
        } catch (StackOverflowError overflow) {
            return PassEscape.passEscape(overflow).promise();
        } catch (VirtualMachineError fatal) {
            afterFailedPass(key, state, PassEscape.passEscape(fatal));

            throw fatal;
        }
    }

    /// The pass's escape boundary: anything thrown synchronously out of [#pollCycle] — a reader that
    /// throws instead of returning a failed promise, say — becomes a failed pass instead of escaping the
    /// scheduler task with `running` still set. #1934: the throw is kept with its frames ([PassEscape]) and reported by
    /// [#afterEscapedPass].
    private Promise<Boolean> guardedCycle(ConsumerKey key, ConsumerState state) {
        return Result.lift(PassEscape::passEscape,
                           () -> pollCycle(key, state))
                     .async()
                     .flatMap(cycle -> cycle);
    }

    @Contract
    private void afterDrainPass(ConsumerKey key, ConsumerState state, Result<Boolean> pass) {
        pass.onSuccess(batchFull -> afterCompletedPass(key, state, batchFull))
            .onFailure(cause -> afterFailedPass(key, state, cause));
    }

    /// Repeat while the read came back full (more is waiting behind it — the ring notifies ONCE per
    /// `appendBatch`) or while an append arrived during the pass; otherwise release the loop. The
    /// re-check of `dirty` after releasing closes the window in which an append saw `running` still set
    /// and left the work to this pass.
    @Contract
    private void afterCompletedPass(ConsumerKey key, ConsumerState state, boolean batchFull) {
        refusalBackoff.sent(key);
        if (batchFull) {
            continueDrain(key, state);

            return;
        }

        releaseDrain(key, state);
    }

    /// Review rev1272 F2: a push-mode consumer is re-driven only by appends, so a pass whose READ failed
    /// — the subscribe kick's included — would strand everything already in the ring until the next
    /// append. It is re-requested after the poll backoff instead; poll mode's own tick already does that.
    @Contract
    private void afterFailedPass(ConsumerKey key, ConsumerState state, Cause cause) {
        if (cause instanceof PassEscape escape) {
            afterEscapedPass(key, state, escape);

            return;
        }

        logPollFailure(key, cause);
        if (StreamForwardError.isRefusal(cause)) {
            parkAfterRefusal(key, state, refusalBackoff.refused(key));

            return;
        }

        refusalBackoff.sent(key);
        releaseDrain(key, state);
        if (state.pushBuffer().isPresent() && !state.isCancelled() && !closed.get()) {
            SharedScheduler.schedule(() -> requestDrain(key, state),
                                     TimeSpan.timeSpan(state.currentPollMs.get()).millis());
        }
    }

    /// #1934: a pass that THREW (a defect, unlike a failed read) backs off exponentially from [#ESCAPE_BACKOFF_FIRST_MS]
    /// to [#ESCAPE_BACKOFF_CAP_MS], and the loop stays parked until the backoff ends, whatever triggers arrive. A run is
    /// reported once on each transition: its first escape is WARNed with the thrown frames, the
    /// [#ESCAPES_BEFORE_WARNING]th raises `stream-consumer-drain-failing`, and the escapes in between and after are
    /// DEBUG. The run ends at the next successful read ([#endEscapeRun]).
    @Contract
    private void afterEscapedPass(ConsumerKey key, ConsumerState state, PassEscape escape) {
        var escapes = state.recordEscape(clockMs.getAsLong());
        var delayMs = escapeBackoffMs(escapes);

        state.escapeBackoffUntil(clockMs.getAsLong() + delayMs);
        state.adjustPollInterval(false);
        reportEscape(key, state, escape, escapes, delayMs);
        state.finishDrain();
        if (!state.isCancelled() && !closed.get()) {
            delayedTasks.schedule(() -> resumeAfterEscapeBackoff(key, state),
                                  TimeSpan.timeSpan(delayMs).millis());
        }
    }

    /// #2574 (CTO, know 89e17399a9): a read the transport did not send (FORWARD-lane backpressure) fails at once, where it
    /// used to wait out the 2 s read timeout, and the poll tick (50 ms at most) or the next append would re-read at once
    /// on the congested lane. The loop is parked instead for the consumer's [RefusalBackoff] hold -- 250 ms doubling to
    /// 4 s, jittered, per (group, partition) because each consumer loop re-reads on its own; reset once a pass is not
    /// refused -- exactly as an escaped pass parks it: triggers meanwhile only mark it dirty, and the park's end re-drives it.
    @Contract
    private void parkAfterRefusal(ConsumerKey key, ConsumerState state, TimeSpan hold) {
        var untilMs = clockMs.getAsLong() + hold.millis();

        state.adjustPollInterval(false);
        state.escapeBackoffUntil(untilMs);
        state.finishDrain();
        if (!state.isCancelled() && !closed.get()) {
            delayedTasks.schedule(() -> resumeAfterRefusalPark(key, state, untilMs), hold);
        }
    }

    /// Ends THIS park only. A scheduler that wakes late finds that a poll tick already ran a pass once the park expired by
    /// the clock, and that the pass may have parked again; clearing that newer park would let the next pass re-read at once.
    @Contract
    private void resumeAfterRefusalPark(ConsumerKey key, ConsumerState state, long untilMs) {
        if (state.endEscapeBackoff(untilMs)) {
            requestDrain(key, state);
        }
    }

    /// The backoff after the `escapes`th consecutive escaped pass.
    static long escapeBackoffMs(int escapes) {
        return Math.min(ESCAPE_BACKOFF_FIRST_MS << Math.min(escapes - 1, 20), ESCAPE_BACKOFF_CAP_MS);
    }

    /// Ends the backoff explicitly rather than by the clock, so a scheduler that wakes a millisecond early cannot leave
    /// a push-mode consumer parked with no further trigger.
    @Contract
    private void resumeAfterEscapeBackoff(ConsumerKey key, ConsumerState state) {
        state.escapeBackoffUntil(0L);
        requestDrain(key, state);
    }

    @Contract
    private void reportEscape(ConsumerKey key, ConsumerState state, PassEscape escape, int escapes, long delayMs) {
        if (escapes == 1) {
            ESCAPE_LOG.warn("Delivery pass for {}[{}] group {} threw {}; retrying with backoff from {} ms up to {} ms. Top frames: {}",
                            key.streamName(),
                            key.partition(),
                            key.groupId(),
                            escape.thrown(),
                            delayMs,
                            ESCAPE_BACKOFF_CAP_MS,
                            escape.framesText());
        } else if (escapes == ESCAPES_BEFORE_WARNING) {
            OperatorWarnings.raise(ESCAPE_LOG,
                                   operatorWarnings,
                                   OperatorWarningCode.STREAM_CONSUMER_DRAIN_FAILING,
                                   consumerSubject(key),
                                   "Consumer group {} on {}[{}] delivers nothing: its last {} delivery passes threw {} over {} ms; it "
                                  + "retries every {} ms at most. Top frames: {}",
                                   key.groupId(),
                                   key.streamName(),
                                   key.partition(),
                                   escapes,
                                   escape.thrown(),
                                   clockMs.getAsLong() - state.escapeRunStartMs(),
                                   ESCAPE_BACKOFF_CAP_MS,
                                   escape.framesText());
            // Marked only AFTER the raise, so a cancel's own hook that runs before it finds the run unreported and raises no
            // recovery ahead of the failure it would end. A cancel that landed meanwhile has nobody left to end the alert
            // just raised, so it is ended here, exactly once: `endEscapeRun` reports the run as reported only to
            // whichever of this recheck and the cancel's hook gets there first.
            state.markEscapeRunReported();
            if (state.isCancelled()) {
                var lastedMs = clockMs.getAsLong() - state.escapeRunStartMs();

                if (state.endEscapeRun()) {
                    raiseCancelledRecovery(key, escapes, lastedMs);
                }
            }
        } else {
            ESCAPE_LOG.debug("Delivery pass for {}[{}] group {} threw again ({} in a row), next pass in {} ms: {}",
                             key.streamName(),
                             key.partition(),
                             key.groupId(),
                             escapes,
                             delayMs,
                             escape.thrown());
        }
    }

    /// #1934: a successful read ends a run of escaped passes. The operator hears it is over only if they were told it
    /// started.
    @Contract
    private void endEscapeRun(ConsumerKey key, ConsumerState state) {
        endEscapeRun(key, state, false);
    }

    /// A consumer cancelled (detached, abandoned, idle-reaped, or the runtime closed) while its failing alert stands
    /// would leave that alert open for good, so its end is reported too, with the reason (owner rule: every operator-facing
    /// condition gets a recovery).
    @Contract
    private void endEscapeRunOnCancel(ConsumerKey key, ConsumerState state) {
        endEscapeRun(key, state, true);
    }

    @Contract
    private void endEscapeRun(ConsumerKey key, ConsumerState state, boolean cancelled) {
        var escapes = state.escapeRunLength();

        if (escapes == 0) {
            return;
        }

        var lastedMs = clockMs.getAsLong() - state.escapeRunStartMs();
        var reported = state.endEscapeRun();

        if (reported && cancelled) {
            raiseCancelledRecovery(key, escapes, lastedMs);
        } else if (reported) {
            OperatorWarnings.raise(ESCAPE_LOG,
                                   operatorWarnings,
                                   OperatorWarningCode.STREAM_CONSUMER_DRAIN_RESTORED,
                                   consumerSubject(key),
                                   "Consumer group {} on {}[{}] delivers again: a pass read the partition after {} consecutive "
                                  + "passes threw over {} ms.",
                                   key.groupId(),
                                   key.streamName(),
                                   key.partition(),
                                   escapes,
                                   lastedMs);
        } else if (cancelled) {
            ESCAPE_LOG.info("Consumer group {} on {}[{}] was cancelled during a run of {} escaped passes that was never reported",
                            key.groupId(),
                            key.streamName(),
                            key.partition(),
                            escapes);
        } else {
            ESCAPE_LOG.info("Delivery pass for {}[{}] group {} succeeded after {} that threw",
                            key.streamName(),
                            key.partition(),
                            key.groupId(),
                            escapes);
        }
    }

    private void raiseCancelledRecovery(ConsumerKey key, int escapes, long lastedMs) {
        OperatorWarnings.raise(ESCAPE_LOG,
                               operatorWarnings,
                               OperatorWarningCode.STREAM_CONSUMER_DRAIN_RESTORED,
                               consumerSubject(key),
                               "Consumer group {} on {}[{}] was cancelled while its delivery passes were failing ({} consecutive "
                              + "passes threw over {} ms): it no longer delivers or retries here; the failure alert is over.",
                               key.groupId(),
                               key.streamName(),
                               key.partition(),
                               escapes,
                               lastedMs);
    }

    private static String consumerSubject(ConsumerKey key) {
        return key.streamName() + "[" + key.partition() + "]/" + key.groupId();
    }

    @Contract
    private void releaseDrain(ConsumerKey key, ConsumerState state) {
        state.finishDrain();
        if (state.isDirty() && state.tryStartDrain()) {
            continueDrain(key, state);
        }
    }

    /// Every pass runs on its own [SharedScheduler] task — a virtual thread per task body — never inline.
    /// For the first pass that keeps handlers off the requester's thread (see [#requestDrain]); for every
    /// further pass it also keeps the stack flat: `onResult` on an ALREADY-resolved promise (a local read
    /// plus a handler that returns a completed promise) runs its action on the calling stack, so an
    /// inline continuation would recurse once per batch and a deep backlog could overflow it.
    @Contract
    private void continueDrain(ConsumerKey key, ConsumerState state) {
        SharedScheduler.schedule(() -> drainPass(key, state),
                                 TimeSpan.timeSpan(0).millis());
    }

    /// One poll cycle: read the partition, then deliver what came back. The returned promise resolves
    /// when the cycle is DONE, with `true` when the read filled a whole batch and more may be waiting.
    /// It fails only when the READ failed; a DELIVERY failure is handled by the consumer's error strategy
    /// ([#handleDeliveryFailure]) and deliberately never surfaces here, so a handler error cannot be
    /// mistaken for an unreachable partition. A held consumer (stalled, retry backoff, dead-letter append
    /// in flight) reads nothing and reports `false`, so the loop idles until the hold's owner re-drives it.
    ///
    /// #1271: a fenced subscription also reads nothing while [ConsumerState#deliveryAdmitted] is false —
    /// re-checked on EVERY pass, so the node stops delivering at its next pass once its committed-state
    /// mirror shows the assignment has moved, not at the next reconcile tick.
    private Promise<Boolean> pollCycle(ConsumerKey key, ConsumerState state) {
        if (closed.get() || state.isCancelled() || state.isStalled() || state.isDeliveryHeld() || !state.deliveryAdmitted()) {
            return Promise.success(false);
        }

        state.touchLastPollTime();

        return reader.readFrom(key.streamName(),
                               key.partition(),
                               state.cursor(),
                               MAX_POLL_BATCH,
                               state.readEpoch())
                     .fold(result -> lifted(() -> result.fold(cause -> pollFailed(key, state, cause),
                                                              read -> pollSucceeded(key, state, read))));
    }

    /// The events are served under the owner epoch `read.ownerEpoch()` (#1730 phase 2 / #1873): the consumer adopts it, so
    /// its next read is checked against the lineage these offsets belong to. A reader that reports none (a local or
    /// legacy reader) leaves the epoch as it was.
    private Promise<Boolean> pollSucceeded(ConsumerKey key,
                                           ConsumerState state,
                                           StreamPartitionManager.EpochRead read) {
        state.adoptOwnerEpoch(read.ownerEpoch());
        endHoleEpisode(key, state, HoleEnd.READ);
        endExpiryEpisode(key, state, ExpiryEnd.READ);
        trackBehindRing(key, state, read.position());

        return pollSucceeded(key, state, read.events(), moreBehindTheRing(read));
    }

    /// #2201 C-16: a read served from the sealed tier can be short without the consumer being caught up: the tier stops at
    /// the end of a contiguous run (before a hole), at the visible bound, or after a sealed prefix whose ring continuation
    /// failed. A cursor below the ring tail always has the ring above it, so a tier read that delivered something continues
    /// the drain like a full batch; otherwise a push consumer would wait there for the next append. An empty tier read does
    /// not continue (nothing is visible yet; the next advance wakes it).
    private static boolean moreBehindTheRing(StreamPartitionManager.EpochRead read) {
        return read.fromTier() && !read.events()
                                       .isEmpty();
    }

    private Promise<Boolean> pollSucceeded(ConsumerKey key,
                                           ConsumerState state,
                                           List<OffHeapRingBuffer.RawEvent> events,
                                           boolean moreBehindTheRing) {
        endEscapeRun(key, state);
        state.adjustPollInterval(!events.isEmpty());

        return deliverEvents(key, state, events).map(_ -> events.size() >= MAX_POLL_BATCH)
                            .onSuccess(batchFull -> commitRewoundCatchUp(key, state, batchFull || moreBehindTheRing))
                            .map(batchFull -> batchFull || moreBehindTheRing);
    }

    /// #1333 (review MEDIUM): a consumer resumed under a REWOUND epoch replays to the head, and a clean
    /// replay lands entirely inside the checkpoint cadence — so the committed cursor would sit at the
    /// rewind offset until the next event, and the groups route would show the rebuilt projection LIVE
    /// against a cursor that never moved. The first pass that returns a NON-full batch is the catch-up
    /// (push mode never issues an empty read after the backlog); one checkpoint is requested then, through
    /// the same single-flight request a dead letter uses. Not while a hold is set: a batch cut short by a
    /// failed delivery is not caught up, and the dead-letter path requests its own.
    @Contract
    private void commitRewoundCatchUp(ConsumerKey key, ConsumerState state, boolean batchFull) {
        if (!batchFull && !state.isDeliveryHeld() && state.consumeRewoundCatchUp()) {
            requestCheckpoint(key, state);
        }
    }

    /// Back off on failure too, not just on an empty successful read.
    ///
    /// `currentPollMs` starts at `MIN_POLL_MS` (1ms) and previously only ever grew on a successful
    /// read, so a consumer whose partition is not materialized locally — `readLocal` fails with
    /// `PARTITION_NOT_LOCAL` — rescheduled every millisecond forever, ~1000 wakeups/s per consumer,
    /// each on its own virtual thread. The declarative path (#488) can enter that window legitimately:
    /// HRW can name this node OWNER of a partition whose ring is still materializing, so the poll path
    /// is reachable before the push listener exists.
    ///
    /// #2201 C-16: a read below the ring tail that the sealed tier could not serve has three named outcomes. In flight
    /// (`SealInFlight`) is transient by design: a failed pass, no operator event. Reclaimed (`CursorExpired`) moves the
    /// cursor forward ([#forwardReset]). A hole (`SealedRangeMissing`) is waited at and the operator is told ([#waitAtHole]).
    /// Every other cause, an unreadable tier included, is a failed pass: the consumer never resets on a cause it cannot
    /// name.
    private Promise<Boolean> pollFailed(ConsumerKey key, ConsumerState state, Cause cause) {
        return switch (cause) {
            case StreamError.EpochDiverged diverged -> rewind(key, state, diverged);
            case StreamError.CursorExpired expired -> forwardReset(key, state, expired);
            case SegmentError.SealedRangeMissing missing -> waitAtHole(key, state, missing);
            case SegmentError.SealInFlight inFlight -> failedPass(state, inFlight);
            default -> failedPass(state, cause);
        };
    }

    private static Promise<Boolean> failedPass(ConsumerState state, Cause cause) {
        state.adjustPollInterval(false);

        return cause.promise();
    }

    /// #2201 C-16: the partition's owner no longer holds the records at the cursor (in its ring or its sealed tier; the
    /// expected cause is retention reclaiming them before the group read them), so the group moves forward to the earliest
    /// offset the owner still holds; waiting would stall it forever, silently. The trigger is what the serving node holds,
    /// not a proof of retention: a tier holding nothing at or above the cursor expires at the ring tail the same way (CTO
    /// ruling on v-2211 N-1: the traced failover, catch-up and restart paths found no gap where the owner lacks a range that
    /// exists elsewhere). This is the
    /// single carve-out of `865e181df5` (redelivery, never skip), recorded by the owner's ruling `e3aa3b9b94` (Q9 A): the
    /// reclaimed range is never delivered, and the skip is raised as `stream-consumer-cursor-expired` (CRITICAL, Q11 A) naming
    /// the range, and closed by `stream-consumer-cursor-resumed` once the cursor is re-established (owner ruling 2026-10-28 on
    /// Q11). Not a rewind: no rewind epoch is minted. The new position and its lineage arrive together (r2b): the expiry carries the
    /// owner epoch the refused read was admitted under, and the consumer adopts it in the same step that moves the cursor,
    /// as a delivered read does; an expiry that carries none (ZERO: the answering node held no ownership record, so no epoch start was
    /// judged) leaves the position with no recorded lineage, which reads as unknown and may re-read, never skip. The move is made only from the
    /// offset the failed read was issued at, so a rewind or an epoch re-seek that moved the cursor meanwhile wins and the
    /// stale expiry is a failed pass. The new cursor is checkpointed at once (I-10), so a restart or a failover resumes at it
    /// instead of at the reclaimed offset, which would expire and be raised again.
    private Promise<Boolean> forwardReset(ConsumerKey key, ConsumerState state, StreamError.CursorExpired expired) {
        var requested = expired.requestedOffset();
        var earliest = expired.tailOffset();

        if (!state.resetForward(requested, earliest, expired.ownerEpoch())) {
            return failedPass(state, expired);
        }

        endHoleEpisode(key, state, HoleEnd.RECLAIMED);
        warnCursorExpired(key, requested, earliest);
        openExpiryEpisode(key, state, earliest);
        requestCheckpoint(key, state);

        return Promise.success(true);
    }

    @Contract
    private void warnCursorExpired(ConsumerKey key, long requested, long earliest) {
        OperatorWarnings.raise(WARNINGS_LOG,
                               operatorWarnings,
                               OperatorWarningCode.STREAM_CONSUMER_CURSOR_EXPIRED,
                               expirySubject(key, earliest),
                               "Consumer group {} on {}[{}] skipped {} records at offsets [{}, {}): they are no longer held by this "
                              + "partition's owner (reclaimed by retention) and the group had not read them. Its cursor moved "
                              + "forward from {} to {}, the earliest offset the owner holds; those records will not be delivered",
                               key.groupId(),
                               key.streamName(),
                               key.partition(),
                               earliest - requested,
                               requested,
                               earliest,
                               requested,
                               earliest);
    }

    /// The expiry episode is recorded only AFTER its warning is raised, so no recovery can precede it (the reason
    /// [#openHoleEpisode] gives). An earlier expiry that no read resumed from is ended as moved. A cancel hook that ran first
    /// leaves the episode unrecorded, and this call raises its recovery itself, exactly once.
    @Contract
    private void openExpiryEpisode(ConsumerKey key, ConsumerState state, long earliest) {
        var replaced = state.openExpiryEpisode(earliest);

        if (replaced == ConsumerState.EXPIRY_CANCELLED) {
            raiseCursorResumed(key, earliest, ExpiryEnd.CANCELLED);
        } else {
            raiseCursorResumed(key, replaced, ExpiryEnd.MOVED);
        }
    }

    /// How a `stream-consumer-cursor-expired` episode ended; its recovery message says which.
    enum ExpiryEnd {
        READ("a read from the offset it moved to succeeded"),
        MOVED("the cursor moved again before a read from it succeeded"),
        CANCELLED("the consumer was cancelled before a read from it succeeded");
        private final String text;
        ExpiryEnd(String text) {
            this.text = text;
        }
    }

    @Contract
    private void endExpiryEpisode(ConsumerKey key, ConsumerState state, ExpiryEnd end) {
        raiseCursorResumed(key, state.endExpiryEpisode(), end);
    }

    @Contract
    private void raiseCursorResumed(ConsumerKey key, long earliest, ExpiryEnd end) {
        if (earliest < 0) {
            return;
        }

        OperatorWarnings.raise(WARNINGS_LOG,
                               operatorWarnings,
                               OperatorWarningCode.STREAM_CONSUMER_CURSOR_RESUMED,
                               expirySubject(key, earliest),
                               "Consumer group {} on {}[{}] has its cursor re-established after it expired to offset {}: {}. "
                              + "The skipped range stays undelivered",
                               key.groupId(),
                               key.streamName(),
                               key.partition(),
                               earliest,
                               end.text);
    }

    private static String expirySubject(ConsumerKey key, long earliest) {
        return consumerSubject(key) + "@" + earliest;
    }

    /// #2201 C-16: the cursor is inside a hole of the sealed range, above what retention reclaimed. The range may be about to
    /// land (a seal in flight, a repair), so the cursor does not move: the pass fails with the poll backoff, and the operator
    /// is told once per `(group, partition, offset)`. The episode ends when a read from the offset succeeds, when the cursor
    /// moves off it (a rewind, or [#forwardReset] if the tier comes to answer `CursorExpired` there), or at cancel. Retention
    /// never reclaims at or above a hole: its bound is capped at the contiguous sealed watermark, which stops below the hole
    /// (`RetentionEnforcer.findExpiredSegments`), so an unfilled hole holds the group until the range is repaired.
    private Promise<Boolean> waitAtHole(ConsumerKey key, ConsumerState state, SegmentError.SealedRangeMissing missing) {
        if (state.holeEpisodeAt() != missing.fromOffset()) {
            endHoleEpisode(key, state, HoleEnd.MOVED);
            openHoleEpisode(key, state, missing);
        }

        return failedPass(state, missing);
    }

    /// The episode is recorded only AFTER its warning is raised, so a cancel's hook never raises the recovery ahead of it:
    /// the opener first CLAIMS the episode (the hook sees a claim as "no episode yet" and raises nothing), warns, then
    /// publishes the offset. A publish that finds the cancel hook already ran means the opener owes the recovery itself, and
    /// raises it, exactly once. The cancel is sticky in the same word, so a pass that was already in flight when the consumer
    /// was cancelled cannot claim a new episode, and two passes cannot both claim one (#2211 round 5).
    @Contract
    private void openHoleEpisode(ConsumerKey key, ConsumerState state, SegmentError.SealedRangeMissing missing) {
        if (state.claimHoleEpisode()) {
            warnSealedRangeMissing(key, missing);
            if (!state.publishHoleEpisode(missing.fromOffset())) {
                raiseHoleEnd(key, missing.fromOffset(), HoleEnd.CANCELLED);
            }
        }
    }

    @Contract
    private void warnSealedRangeMissing(ConsumerKey key, SegmentError.SealedRangeMissing missing) {
        OperatorWarnings.raise(WARNINGS_LOG,
                               operatorWarnings,
                               OperatorWarningCode.STREAM_CONSUMER_SEALED_RANGE_MISSING,
                               holeSubject(key, missing.fromOffset()),
                               "Consumer group {} on {}[{}] waits at offset {}: offsets [{}, {}] are in no sealed segment while "
                              + "offset {} is sealed (a hole in the sealed range). The cursor does not move; the group retries "
                              + "until the range is repaired (retention does not reclaim past a hole)",
                               key.groupId(),
                               key.streamName(),
                               key.partition(),
                               missing.fromOffset(),
                               missing.fromOffset(),
                               missing.nextSealedOffset() - 1,
                               missing.nextSealedOffset());
    }

    /// How a `stream-consumer-sealed-range-missing` episode ended; its recovery message says which.
    enum HoleEnd {
        READ("a read from that offset succeeded"),
        RECLAIMED("the tier answered the offset as reclaimed and the cursor moved forward"),
        MOVED("the cursor moved off it"),
        CANCELLED("the consumer was cancelled while waiting at it");
        private final String text;
        HoleEnd(String text) {
            this.text = text;
        }
    }

    @Contract
    private void endHoleEpisode(ConsumerKey key, ConsumerState state, HoleEnd end) {
        raiseHoleEnd(key, state.endHoleEpisode(), end);
    }

    @Contract
    private void raiseHoleEnd(ConsumerKey key, long holeAt, HoleEnd end) {
        if (holeAt == ConsumerState.NO_HOLE) {
            return;
        }

        OperatorWarnings.raise(WARNINGS_LOG,
                               operatorWarnings,
                               OperatorWarningCode.STREAM_CONSUMER_SEALED_RANGE_RESTORED,
                               holeSubject(key, holeAt),
                               "Consumer group {} on {}[{}] no longer waits at the hole at offset {}: {}",
                               key.groupId(),
                               key.streamName(),
                               key.partition(),
                               holeAt,
                               end.text);
    }

    private static String holeSubject(ConsumerKey key, long holeAt) {
        return consumerSubject(key) + "@" + holeAt;
    }

    /// #2201 C-16, owner ruling Q10 A: `stream-consumer-behind-ring` means literally that a read needed the sealed tier
    /// because the cursor is below the ring tail. One WARNING per `(group, partition)` episode, at the first read served from
    /// the tier, and one INFO recovery at the first read served from the ring again. A new `earliest` group on a stream with
    /// sealed history raises one pair by design. Nothing is raised per poll.
    ///
    /// #2223: a read whose ring tail was not known (the owner's ring was closing) names neither side, so it leaves the
    /// episode as it was.
    @Contract
    private void trackBehindRing(ConsumerKey key,
                                 ConsumerState state,
                                 StreamPartitionManager.EpochRead.Position position) {
        switch (position) {
            case TIER -> openBehindRingIfClaimed(key, state);
            case RING -> closeBehindRingIfLeft(key, state);
            case UNKNOWN -> {}
        }
    }

    @Contract
    private void openBehindRingIfClaimed(ConsumerKey key, ConsumerState state) {
        if (state.claimBehindRing()) {
            openBehindRingEpisode(key, state);
        }
    }

    @Contract
    private void closeBehindRingIfLeft(ConsumerKey key, ConsumerState state) {
        if (state.leaveBehindRing()) {
            raiseBackInRing(key, "a read was served from the ring again");
        }
    }

    /// Claimed, then warned, then published, for the reason [#openHoleEpisode] gives.
    @Contract
    private void openBehindRingEpisode(ConsumerKey key, ConsumerState state) {
        warnBehindRing(key, state.cursor());
        if (!state.publishBehindRing()) {
            raiseBackInRing(key, "the consumer was cancelled while behind it");
        }
    }

    @Contract
    private void warnBehindRing(ConsumerKey key, long cursor) {
        OperatorWarnings.raise(WARNINGS_LOG,
                               operatorWarnings,
                               OperatorWarningCode.STREAM_CONSUMER_BEHIND_RING,
                               consumerSubject(key),
                               "Consumer group {} on {}[{}] is behind the ring: its cursor {} is below the partition's ring tail, "
                              + "so its reads are served from the sealed tier until it catches up",
                               key.groupId(),
                               key.streamName(),
                               key.partition(),
                               cursor);
    }

    @Contract
    private void raiseBackInRing(ConsumerKey key, String reason) {
        OperatorWarnings.raise(WARNINGS_LOG,
                               operatorWarnings,
                               OperatorWarningCode.STREAM_CONSUMER_BACK_IN_RING,
                               consumerSubject(key),
                               "Consumer group {} on {}[{}] is no longer behind the ring: {}",
                               key.groupId(),
                               key.streamName(),
                               key.partition(),
                               reason);
    }

    /// A consumer cancelled while behind the ring, waiting at a hole or before a read resumed it from an expiry would leave
    /// that alert open for good, so its end is reported too (owner rule: every operator-facing condition gets a recovery), as
    /// [#endEscapeRunOnCancel] does.
    @Contract
    private void endEpisodesOnCancel(ConsumerKey key, ConsumerState state) {
        if (state.cancelBehindRing()) {
            raiseBackInRing(key, "the consumer was cancelled while behind it");
        }

        raiseHoleEnd(key, state.cancelHoleEpisode(), HoleEnd.CANCELLED);
        raiseCursorResumed(key, state.cancelExpiryEpisode(), ExpiryEnd.CANCELLED);
    }

    /// #1873 (KIP-320): the owner replaced the lineage this consumer's cursor belongs to (a restart without a WAL, a
    /// failover to a replica that held less): it began its epoch at `resumeAt` and assigned the offsets above it again. The
    /// consumer re-reads from there under the new epoch, so the new records at those offsets are delivered instead of
    /// skipped. Records this group processed in the replaced lineage are gone from the log, and the operator is told once
    /// per lineage. The next pass runs at once: the cursor moved, so more may be waiting. How far back is the owner's bound
    /// for the lineage the position belongs to (r2b): the start of the first epoch after it, or the lowest kept start for a
    /// position with no recorded lineage. A group that began at the ring tail was positioned under the owner's epoch by the
    /// expiry that moved it, so no later epoch's start lies below it unless the lineage really changed after it began.
    private Promise<Boolean> rewind(ConsumerKey key, ConsumerState state, StreamError.EpochDiverged diverged) {
        var from = state.cursor();
        var resume = Math.min(from, diverged.resumeAt());

        state.rewindTo(resume, diverged.ownerEpoch());
        if (resume < from) {
            endHoleEpisode(key, state, HoleEnd.MOVED);
            endExpiryEpisode(key, state, ExpiryEnd.MOVED);
            announceRewind(key, from, resume, diverged);
        }

        return Promise.success(true);
    }

    /// Only a re-seek that moves the cursor is announced, and only as a loss witness when the committed record PROVES a loss
    /// (`provenLossFrom`: an exactly known start of a later epoch below the cursor). Otherwise the owner gave a bound at or below
    /// every offset that may have been re-assigned (the record folded the starts that would decide it): the group may re-read
    /// records that were never lost, so it is logged, not raised to the operator.
    @Contract
    private void announceRewind(ConsumerKey key, long from, long resume, StreamError.EpochDiverged diverged) {
        if (diverged.lossProven()) {
            warnRewound(key, from, diverged);

            return;
        }

        LOG.log(System.Logger.Level.INFO,
                "Consumer group {0} on {1}[{2}] was at offset {3}; the partition's recorded epoch history cannot place its epoch "
               + "exactly; it re-reads from {4} under epoch {5} (records may be redelivered; no loss is proven)",
                key.groupId(),
                key.streamName(),
                key.partition(),
                from,
                resume,
                diverged.ownerEpoch());
    }

    @Contract
    private void warnRewound(ConsumerKey key, long from, StreamError.EpochDiverged diverged) {
        OperatorWarnings.raise(WARNINGS_LOG,
                               operatorWarnings,
                               OperatorWarningCode.STREAM_CONSUMER_REWOUND,
                               key.groupId()
                              + ":" + key.streamName()
                              + "[" + key.partition()
                              + "]@" + diverged.ownerEpoch(),
                               "Consumer group {} on {}[{}] was at offset {} when the partition's lineage was replaced: epoch {} began at offset {}; "
                              + "it re-reads from {}. Records this group processed at offsets [{}, {}) belong to the replaced lineage "
                              + "and are no longer in the log; the records now at those offsets are delivered",
                               key.groupId(),
                               key.streamName(),
                               key.partition(),
                               from,
                               diverged.ownerEpoch(),
                               diverged.provenLossFrom(),
                               diverged.resumeAt(),
                               diverged.provenLossFrom(),
                               from);
    }

    /// Late-bind the operator-warning sink (#1873). `AetherNode` wires the cluster one; the default is log-only. Set once at
    /// wiring.
    @Contract
    @Override
    public void operatorWarnings(OperatorWarningSink sink) {
        this.operatorWarnings = sink;
    }

    private Promise<Unit> deliverEvents(ConsumerKey key, ConsumerState state, List<OffHeapRingBuffer.RawEvent> events) {
        return deliverNextEvent(key, state, events, 0).fold(_ -> Promise.unitPromise());
    }

    private Promise<Unit> deliverNextEvent(ConsumerKey key,
                                           ConsumerState state,
                                           List<OffHeapRingBuffer.RawEvent> events,
                                           int index) {
        if (index >= events.size() || state.isCancelled() || state.isStalled() || state.isDeliveryHeld()) {
            return Promise.unitPromise();
        }

        return deliverSingleEvent(key, state, events.get(index)).flatMap(_ -> deliverNextEvent(key,
                                                                                               state,
                                                                                               events,
                                                                                               index + 1));
    }

    /// #1238: the outcome is folded INSIDE the chain. `onSuccess`/`onFailure` on a still-pending promise
    /// are dispatched to another thread while `flatMap` dependents run inline, so the old side-effect
    /// form let the next event's delivery start before this one's cursor advance — and let a failure's
    /// hold ([#handleRetry], [#appendDeadLetterThenAdvance]) be set after the pass had already moved on.
    ///
    /// #1403: the delivery holds the consumer's in-flight-advance slot from the handler call until its outcome (the
    /// cursor advance, or the error strategy) has run, so a detach flush issued in between commits after it.
    ///
    /// #1960 (F10): the slot is claimed in one step with the cancel check ([ConsumerState#claimAdvance]). A delivery
    /// whose cancel check passed before a detach, but whose slot was claimed after the detach flush read it, committed
    /// the cursor before this event and then delivered it, so the successor delivered it again.
    private Promise<Unit> deliverSingleEvent(ConsumerKey key, ConsumerState state, OffHeapRingBuffer.RawEvent event) {
        return state.claimAdvance(event.offset())
                    .fold(Promise::unitPromise,
                          inFlight -> deliverClaimed(key, state, event, inFlight));
    }

    private Promise<Unit> deliverClaimed(ConsumerKey key,
                                         ConsumerState state,
                                         OffHeapRingBuffer.RawEvent event,
                                         ConsumerState.InFlightAdvance inFlight) {
        return invokeHandler(state, event).fold(result -> lifted(() -> deliveryOutcome(key, state, event, result)))
                            .withResult(_ -> inFlight.settle());
    }

    /// Review rev1272 F1: the handler is code this runtime does not own. A SYNCHRONOUS throw from it is a
    /// failed delivery, handled by the error strategy (retry, then dead-letter) like any other — never an
    /// exception escaping the pass.
    private static Promise<Unit> invokeHandler(ConsumerState state, OffHeapRingBuffer.RawEvent event) {
        return lifted(() -> state.callback()
                                 .onEvent(event.offset(),
                                          event.data(),
                                          event.timestamp()));
    }

    /// Flattens a promise-returning call whose synchronous throw must surface as a failed promise — the
    /// `Result.lift(...).async().flatMap(...)` idiom `StreamConsumerManager` uses for the topic-envelope
    /// decode.
    ///
    /// #1266 review: a foreign call that returns `null` instead of a promise is a failure of that call
    /// too — a handler returning `null` is a failed delivery (retry, then dead-letter), never a null that
    /// blows up later inside the pass.
    ///
    /// #1367: a [StackOverflowError] thrown by the call is that call's own runaway recursion, recovered once its stack
    /// unwinds (the `OffHeapRingBuffer.notifyGuarded` convention), so it is a failure of that call too. Since #1311
    /// `Result.lift` rethrows it, and it escaped every holder of a flag set before the call: a retry left its retry
    /// hold set and wedged the consumer, a dead-letter sink its dead-letter hold, and a handler on the delivery pass
    /// bypassed the error strategy, so SKIP never dead-lettered the event. Every other `VirtualMachineError` (out of
    /// memory, internal error) still propagates: the JVM itself is failing.
    @SuppressWarnings("JBCT-EX-01")
    private static <T> Promise<T> lifted(Functions.ThrowingFn0<Promise<T>> call) {
        try {
            return Result.lift(call)
                         .flatMap(ConsumerRuntimeState::nonNullPromise)
                         .async()
                         .flatMap(promise -> promise);
        } catch (StackOverflowError overflow) {
            return PassEscape.overflowedCall(overflow).promise();
        }
    }

    private static <T> Result<Promise<T>> nonNullPromise(Promise<T> promise) {
        return option(promise).toResult(NULL_PROMISE);
    }

    private Promise<Unit> deliveryOutcome(ConsumerKey key,
                                          ConsumerState state,
                                          OffHeapRingBuffer.RawEvent event,
                                          Result<Unit> result) {
        return result.fold(cause -> deliveryFailed(key, state, event, cause), _ -> deliverySucceeded(key, state, event));
    }

    private Promise<Unit> deliverySucceeded(ConsumerKey key, ConsumerState state, OffHeapRingBuffer.RawEvent event) {
        advanceCursor(key, state, event.offset());

        return Promise.unitPromise();
    }

    /// Applies the error strategy (which sets any hold synchronously) and keeps the failure, so the rest
    /// of this batch is not delivered past the failed event.
    private Promise<Unit> deliveryFailed(ConsumerKey key,
                                         ConsumerState state,
                                         OffHeapRingBuffer.RawEvent event,
                                         Cause cause) {
        handleDeliveryFailure(key, state, event, cause.message());

        return cause.promise();
    }

    private void advanceCursor(ConsumerKey key, ConsumerState state, long offset) {
        state.advanceCursor(offset + 1);
        state.resetRetryCount();
        state.incrementEventsSinceCheckpoint();
        checkpointIfNeeded(key, state);
        armTrailingCommit(key, state);
    }

    /// #1385 (I-31): [#checkpointIfNeeded] runs only from a delivery, so a burst that ends inside the cadence was never
    /// committed and an ungraceful move replayed it from the start. The first ack after a commit arms one timer for one
    /// cadence; when it fires, a cursor still ahead of the last commit has its commit REQUESTED (the store's verdict is the
    /// outcome). Armed once and released when it fires, so a busy consumer holds one timer, never one per ack.
    @Contract
    private void armTrailingCommit(ConsumerKey key, ConsumerState state) {
        if (state.claimTrailingCommit()) {
            trailingCommitTimersArmed.incrementAndGet();
            SharedScheduler.schedule(() -> trailingCommit(key, state), state.checkpointInterval());
        }
    }

    /// Test seam (#1385): how many trailing-commit timers were scheduled over this runtime's life. One per burst, never one
    /// per ack.
    long trailingCommitTimersArmed() {
        return trailingCommitTimersArmed.get();
    }

    @Contract
    private void trailingCommit(ConsumerKey key, ConsumerState state) {
        state.releaseTrailingCommit();
        if (state.hasUncommittedEvents()) {
            requestCheckpoint(key, state);
        }
    }

    private void handleDeliveryFailure(ConsumerKey key,
                                       ConsumerState state,
                                       OffHeapRingBuffer.RawEvent event,
                                       String errorMessage) {
        switch (state.errorStrategy()) {
            case RETRY -> handleRetry(key, state, event, errorMessage);
            case SKIP -> handleSkip(key, state, event, errorMessage);
            case STALL -> handleStall(key, state, event, errorMessage);
        }
    }

    private void handleRetry(ConsumerKey key,
                             ConsumerState state,
                             OffHeapRingBuffer.RawEvent event,
                             String errorMessage) {
        var attempt = state.incrementRetryCount();

        if (attempt >= state.maxRetries()) {
            appendDeadLetterThenAdvance(key, state, event, errorMessage, attempt, 1);

            return;
        }

        var backoffMs = computeBackoff(attempt);
        var delay = TimeSpan.timeSpan(backoffMs).millis();

        state.markRetryInFlight();
        SharedScheduler.schedule(() -> retryDeliverEvent(key, state, event), delay);
    }

    /// #1238: runs while [ConsumerState#isRetryInFlight] holds the loop — the same discipline
    /// [#appendDeadLetterThenAdvance] applies — so an append arriving during the backoff cannot re-read
    /// the un-advanced cursor and deliver this event in parallel with its own retry.
    private void retryDeliverEvent(ConsumerKey key, ConsumerState state, OffHeapRingBuffer.RawEvent event) {
        if (state.isStalled()) {
            return;
        }

        state.claimAdvance(event.offset()).onPresent(inFlight -> retryClaimed(key, state, event, inFlight));
    }

    /// #1960 (F10): runs only under a slot claimed in one step with the cancel check, as [#deliverSingleEvent].
    @Contract
    private void retryClaimed(ConsumerKey key,
                              ConsumerState state,
                              OffHeapRingBuffer.RawEvent event,
                              ConsumerState.InFlightAdvance inFlight) {
        invokeHandler(state, event).onSuccess(_ -> settledAfter(inFlight,
                                                                () -> completeRetry(key, state, event)))
                     .onFailure(cause -> settledAfter(inFlight,
                                                      () -> handleRetryFailureAgain(key,
                                                                                    state,
                                                                                    event,
                                                                                    cause.message())));
    }

    /// Released strictly AFTER the cursor advance, so the pass it re-drives reads past this event.
    private void completeRetry(ConsumerKey key, ConsumerState state, OffHeapRingBuffer.RawEvent event) {
        advanceCursor(key, state, event.offset());
        state.clearRetryInFlight();
        requestDrain(key, state);
    }

    private void handleRetryFailureAgain(ConsumerKey key,
                                         ConsumerState state,
                                         OffHeapRingBuffer.RawEvent event,
                                         String errorMessage) {
        var attempt = state.incrementRetryCount();

        if (attempt >= state.maxRetries()) {
            // rev1285d F1: the dead-letter hold is taken BEFORE the retry hold is released, so the loop
            // is never unheld in between — and the retry hold is released BEFORE the append is issued,
            // because a sink that resolves inline runs completeDeadLetter (and its requestDrain) inside
            // that call. Released after it, the re-drive found the loop still held, read nothing, and
            // the backlog already in the ring sat until the next append.
            state.markDeadLetterInFlight();
            state.clearRetryInFlight();
            appendDeadLetterThenAdvance(key, state, event, errorMessage, attempt, 1);

            return;
        }

        var backoffMs = computeBackoff(attempt);

        SharedScheduler.schedule(() -> retryDeliverEvent(key, state, event),
                                 TimeSpan.timeSpan(backoffMs).millis());
    }

    private void handleSkip(ConsumerKey key,
                            ConsumerState state,
                            OffHeapRingBuffer.RawEvent event,
                            String errorMessage) {
        LOG.log(System.Logger.Level.WARNING,
                "Skipping failed event at {0}[{1}]@{2}: {3}",
                key.streamName(),
                key.partition(),
                event.offset(),
                errorMessage);
        appendDeadLetterThenAdvance(key, state, event, errorMessage, 1, 1);
    }

    private void handleStall(ConsumerKey key,
                             ConsumerState state,
                             OffHeapRingBuffer.RawEvent event,
                             String errorMessage) {
        LOG.log(System.Logger.Level.ERROR,
                "Consumer stalled at {0}[{1}]@{2}: {3}",
                key.streamName(),
                key.partition(),
                event.offset(),
                errorMessage);
        state.stall();
    }

    /// Dead-lettering an event and advancing past it is ONE unit: the cursor moves only after the
    /// sink has accepted the entry (durable-pubsub-spec §9 — no event is skipped past a sink that
    /// has not stored it). While the append is unresolved the partition's delivery loop is held by
    /// [ConsumerState#isDeadLetterInFlight] — without that guard the next poll cycle would re-read
    /// from the un-advanced cursor and re-deliver the exhausted event to the handler. A failed
    /// append retries with backoff indefinitely: capping and advancing anyway would BE the silent
    /// loss this contract exists to prevent; the stall is deliberate and operator-visible via the
    /// held cursor (the §9 `DLQ_STALL` alarm surface arrives with the D3 batch).
    ///
    /// A caller holding ANOTHER hold (the retry hold in [#handleRetryFailureAgain]) releases it before
    /// this call, never after: the sink may resolve inline, and then [#completeDeadLetter]'s re-drive
    /// runs inside this call and must find only the dead-letter hold, which it clears itself.
    private void appendDeadLetterThenAdvance(ConsumerKey key,
                                             ConsumerState state,
                                             OffHeapRingBuffer.RawEvent event,
                                             String errorMessage,
                                             int attemptCount,
                                             int appendAttempt) {
        state.markDeadLetterInFlight();
        state.claimAdvance(event.offset())
             .onPresent(inFlight -> appendClaimed(key, state, event, errorMessage, attemptCount, appendAttempt, inFlight));
    }

    /// #2914: runs only under a slot claimed in one step with the cancel check ([ConsumerState#claimAdvance]), as
    /// [#retryClaimed]. A cancelled consumer therefore appends no dead letter, whether the call came from a delivery
    /// failure or from the backoff timer of [#retryDeadLetterAppend]: after `cancel()` returns, the detach flush has seen
    /// every append that will still run, and a timer firing later does nothing.
    @Contract
    private void appendClaimed(ConsumerKey key,
                               ConsumerState state,
                               OffHeapRingBuffer.RawEvent event,
                               String errorMessage,
                               int attemptCount,
                               int appendAttempt,
                               ConsumerState.InFlightAdvance inFlight) {
        appendDeadLetter(key, event, errorMessage, attemptCount).onSuccess(_ -> settledAfter(inFlight,
                                                                                             () -> completeDeadLetter(key,
                                                                                                                      state,
                                                                                                                      event)))
                        .onFailure(cause -> settledAfter(inFlight,
                                                         () -> retryDeadLetterAppend(key,
                                                                                     state,
                                                                                     event,
                                                                                     errorMessage,
                                                                                     attemptCount,
                                                                                     appendAttempt,
                                                                                     cause)));
    }

    /// #1266: lifted and bounded. A sink that THROWS synchronously used to escape before the callbacks
    /// above were attached, and one whose append never settles held the loop with no timeout — either way
    /// the dead-letter hold was never released and the partition wedged silently and permanently. Both
    /// now arrive as a failure on the returned promise and take [#retryDeadLetterAppend].
    private Promise<Unit> appendDeadLetter(ConsumerKey key,
                                           OffHeapRingBuffer.RawEvent event,
                                           String errorMessage,
                                           int attemptCount) {
        return lifted(() -> dlHandler.append(key.streamName(),
                                             key.partition(),
                                             event.offset(),
                                             key.groupId(),
                                             event.data(),
                                             errorMessage,
                                             attemptCount)).timeout(deadLetterAppendTimeout);
    }

    /// #1333: the advance past a dead-lettered event REQUESTS a checkpoint at once, independent of the
    /// 500ms/1000-event cadence. The committed cursor is the only signal that lets a rebuilding projection
    /// skip a replay offset that never reached its fold. [#advanceCursor] already runs the cadence check,
    /// and for a durable group the retry budget (≥1.5s over 5 attempts) always exceeds the interval, so
    /// there the cadence commits the skip anyway (measured, `DurableProjectionRebuildTest`); a SKIP
    /// strategy or a budget shorter than the interval would wait for the NEXT delivery's advance — whose
    /// write the store refuses `Rebuilding` until then. The request also lands the acks that follow the
    /// dead letter on a partition that then goes quiet: absorbed as PENDING into the in-flight commit, it
    /// schedules the follow-up one interval later. One coalesced consensus round per dead letter, bounded
    /// by the poison count (CTO ruling 3, 2026-09-20); [#requestCheckpoint] never overlaps a periodic
    /// commit already in flight.
    private void completeDeadLetter(ConsumerKey key, ConsumerState state, OffHeapRingBuffer.RawEvent event) {
        advanceCursor(key, state, event.offset());
        requestCheckpoint(key, state);
        state.clearDeadLetterInFlight();
        resumeAfterDeadLetter(key, state);
    }

    /// A push-mode consumer is only ever driven by append notifications, and every notification
    /// that arrived while the dead-letter append was in flight was absorbed by the guard — so
    /// releasing the hold must also re-drive the loop, or events already in the ring sit
    /// undelivered until the NEXT append happens to arrive. Poll-mode consumers resume on their
    /// own schedule and treat this as one extra request on the same loop.
    @Contract
    private void resumeAfterDeadLetter(ConsumerKey key, ConsumerState state) {
        requestDrain(key, state);
    }

    private void retryDeadLetterAppend(ConsumerKey key,
                                       ConsumerState state,
                                       OffHeapRingBuffer.RawEvent event,
                                       String errorMessage,
                                       int attemptCount,
                                       int appendAttempt,
                                       Cause cause) {
        LOG.log(System.Logger.Level.WARNING,
                "Dead-letter append failed for {0}[{1}]@{2} (attempt {3}), holding cursor: {4}",
                key.streamName(),
                key.partition(),
                event.offset(),
                appendAttempt,
                cause.message());
        if (state.isCancelled()) {
            return;
        }
        // computeBackoff shifts 1L << (attempt - 1); an uncapped attempt count overflows the shift
        // at 64 and the min() then picks the negative product, so the argument is clamped below it.
        var cappedAttempt = Math.min(appendAttempt, 30);

        delayedTasks.schedule(() -> appendDeadLetterThenAdvance(key,
                                                                state,
                                                                event,
                                                                errorMessage,
                                                                attemptCount,
                                                                appendAttempt + 1),
                              TimeSpan.timeSpan(computeBackoff(cappedAttempt)).millis());
    }

    private static long computeBackoff(int attempt) {
        var base = Math.min(BASE_BACKOFF_MS * (1L << (attempt - 1)), MAX_BACKOFF_MS);

        return JitterUtil.applyJitter(base, JitterUtil.MIN_FACTOR_DEFAULT, JitterUtil.MAX_FACTOR_DEFAULT);
    }

    private static void logPollFailure(ConsumerKey key, Cause cause) {
        LOG.log(System.Logger.Level.DEBUG,
                "Poll failed for {0}[{1}]: {2}",
                key.streamName(),
                key.partition(),
                cause.message());
    }

    /// #1934: schedules the pass after an escape backoff and (#2914) the dead-letter append retry; [SharedScheduler#schedule] in production.
    @FunctionalInterface
    interface DelayedTask {
        @Contract
        void schedule(Runnable task, TimeSpan delay);
    }

    record ConsumerKey(String streamName, int partition, String groupId) {
        static ConsumerKey consumerKey(String streamName, int partition, String groupId) {
            return new ConsumerKey(streamName, partition, groupId);
        }
    }

    static final class ConsumerState {
        private static final long CHECKPOINT_EVENT_THRESHOLD = 1000;
        static final long NO_HOLE = -1L;
        static final long HOLE_OPENING = -2L;
        static final long HOLE_CANCELLED = -3L;
        static final long NO_EXPIRY = -1L;
        static final long EXPIRY_CANCELLED = -3L;
        static final int RING_NONE = 0;
        static final int RING_OPENING = 1;
        static final int RING_OPEN = 2;
        static final int RING_CANCELLED = 3;

        private final ConsumerConfig config;
        private final ConsumerCallback callback;
        private final IdlePolicy idlePolicy;
        private final AtomicLong cursor;
        private final AtomicLong eventsSinceCheckpoint = new AtomicLong(0);
        /// #1385: the trailing-commit timer is armed.
        private final AtomicBoolean trailingCommitArmed = new AtomicBoolean(false);
        private final AtomicInteger retryCount = new AtomicInteger(0);
        private final AtomicBoolean stalled = new AtomicBoolean(false);
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicBoolean cursorInitialized = new AtomicBoolean(false);
        private final AtomicBoolean deadLetterInFlight = new AtomicBoolean(false);
        /// #1238: a retry of the head event is scheduled — holds the loop like [#deadLetterInFlight].
        private final AtomicBoolean retryInFlight = new AtomicBoolean(false);
        /// rev1272 F7 follow-up: the subscribe-time cursor fetch has not succeeded yet.
        private final AtomicBoolean awaitingCursorFetch = new AtomicBoolean(false);
        /// #1238: a delivery pass is running; only the false->true flip starts one.
        private final AtomicBoolean drainRunning = new AtomicBoolean(false);
        /// #1238: something may have arrived since the running pass read.
        private final AtomicBoolean drainDirty = new AtomicBoolean(false);
        /// #1239: a periodic commit is in flight or waiting out its retry backoff.
        private final AtomicBoolean checkpointInFlight = new AtomicBoolean(false);
        /// #1239: a checkpoint was requested since the in-flight one was issued.
        private final AtomicBoolean checkpointPending = new AtomicBoolean(false);
        private final AtomicInteger checkpointAttempts = new AtomicInteger(0);
        private volatile ScheduledFuture<?> future;
        private volatile LongConsumer pushListenerRef;
        private volatile OffHeapRingBuffer pushBufferRef;
        /// #1239: the latest periodic commit, so a detach flush can chain behind it. #1355: assigned before
        /// that commit's store call is made, and settled on every path that assigned it.
        private volatile Promise<CommitOutcome> periodicCommitRef = NO_PREDECESSOR;
        /// #1403: the latest work that will advance the cursor past `offset` — a delivery, a retry, a dead-letter
        /// append — so a detach flush can chain behind it. Settled by its owner once that work's outcome has run.
        private volatile InFlightAdvance inFlightAdvanceRef = InFlightAdvance.NONE;
        /// #1333: the rewind epoch the cursor was fetched under; every commit of this consumer carries it.
        private volatile RewindEpoch epoch = RewindEpoch.NONE;
        /// #1873 (KIP-320): the OWNER epoch this consumer last read under, as it is checkpointed: ZERO until a read has been
        /// answered under an owner epoch, and for a cursor that recorded none ("lineage unknown", never a claim to read under;
        /// see [#readEpoch]).
        private volatile Epoch ownerEpoch = Epoch.ZERO;
        /// #1333: resumed under a rewound epoch and not yet checkpointed at the head — armed by
        /// [#resumeAt], consumed once by [ConsumerRuntimeState#commitRewoundCatchUp].
        private final AtomicBoolean rewoundCatchUp = new AtomicBoolean(false);
        private final AtomicLong currentPollMs = new AtomicLong(MIN_POLL_MS);
        /// #1934: the current run of escaped passes — its length, when it started, until when the loop is parked, and
        /// whether `stream-consumer-drain-failing` was raised for it.
        private final AtomicInteger escapeRun = new AtomicInteger(0);
        private final AtomicLong escapeRunStartMs = new AtomicLong(0L);
        private final AtomicLong escapeBackoffUntilMs = new AtomicLong(0L);
        private final AtomicBoolean escapeRunReported = new AtomicBoolean(false);
        /// #2201 C-16: the `stream-consumer-behind-ring` episode: NONE, OPENING (claimed, its warning not yet raised), OPEN (a
        /// read was served from the sealed tier and none from the ring since), or CANCELLED (sticky: no episode opens again).
        private final AtomicInteger behindRing = new AtomicInteger(RING_NONE);
        /// #2201 C-16: the offset of the open `stream-consumer-sealed-range-missing` episode, or [#NO_HOLE], [#HOLE_OPENING]
        /// (claimed, its warning not yet raised) or [#HOLE_CANCELLED] (sticky: no episode opens again).
        private final AtomicLong holeEpisodeAt = new AtomicLong(NO_HOLE);
        /// #2201 C-16, owner ruling 2026-10-28 on Q11: the offset the cursor moved to in the open
        /// `stream-consumer-cursor-expired` episode (no read from it has succeeded yet), or [#NO_EXPIRY], or
        /// [#EXPIRY_CANCELLED] (sticky: no episode opens again).
        private final AtomicLong expiryEpisodeAt = new AtomicLong(NO_EXPIRY);
        private final AtomicLong lastCheckpointTime = new AtomicLong(System.currentTimeMillis());
        private final AtomicLong lastPollTime = new AtomicLong(System.currentTimeMillis());
        /// #654: detail of the most recent cursor commit failure for this consumer, cleared on the
        /// next successful commit. Read by [ConsumerRuntimeState#toSnapshot] onto
        /// [StreamConsumerRuntime.SubscriptionSnapshot] while this consumer is still attached — most
        /// useful for a periodic [ConsumerRuntimeState#checkpointIfNeeded] failure, since detach
        /// removes the entry from [ConsumerRuntimeState#consumers] and this per-consumer detail goes
        /// with it. What survives detach is the node-wide [ConsumerRuntimeState#cursorCommitFailureCount].
        private volatile String lastCursorCommitFailure;
        /// #1271: the committed assignment this consumer was admitted under; none for an unfenced one.
        private final Option<ConsumerFence> fence;
        /// #1271: latched once the store refuses a commit as `Fenced` — delivery never resumes.
        private final AtomicBoolean fenced = new AtomicBoolean(false);
        /// #4259: claimed by whoever issues this consumer's final commit, so a stop's flush and the detach after it commit once.
        private final AtomicBoolean finalFlushClaimed = new AtomicBoolean(false);

        private ConsumerState(ConsumerConfig config,
                              ConsumerCallback callback,
                              long initialCursor,
                              IdlePolicy idlePolicy,
                              Option<ConsumerFence> fence) {
            this.config = config;
            this.callback = callback;
            this.idlePolicy = idlePolicy;
            this.cursor = new AtomicLong(initialCursor);
            this.fence = fence;
        }

        static ConsumerState consumerState(ConsumerConfig config,
                                           ConsumerCallback callback,
                                           long initialCursor,
                                           IdlePolicy idlePolicy) {
            return consumerState(config, callback, initialCursor, idlePolicy, Option.none());
        }

        static ConsumerState consumerState(ConsumerConfig config,
                                           ConsumerCallback callback,
                                           long initialCursor,
                                           IdlePolicy idlePolicy,
                                           Option<ConsumerFence> fence) {
            return new ConsumerState(config, callback, initialCursor, idlePolicy, fence);
        }

        Option<ConsumerFence> fence() {
            return fence;
        }

        boolean isFenced() {
            return fenced.get();
        }

        boolean claimFinalFlush() {
            return finalFlushClaimed.compareAndSet(false, true);
        }

        @Contract
        void markFenced() {
            fenced.set(true);
        }

        /// May this consumer deliver right now: not latched fenced, and — when fenced by an assignment —
        /// still the committed assignee as this node's mirror shows it.
        boolean deliveryAdmitted() {
            return ! fenced.get() && fence.map(ConsumerFence::admitted)
                                          .or(true);
        }

        IdlePolicy idlePolicy() {
            return idlePolicy;
        }

        ConsumerCallback callback() {
            return callback;
        }

        ErrorStrategy errorStrategy() {
            return config.errorStrategy();
        }

        int maxRetries() {
            return config.maxRetries() > 0
                   ? config.maxRetries()
                   : DEFAULT_MAX_RETRIES;
        }

        long cursor() {
            return cursor.get();
        }

        /// The owner epoch as it is checkpointed: ZERO stays ZERO, the one stored meaning of "lineage unknown". Never the
        /// epoch of a read; a read takes [#readEpoch].
        Epoch storedOwnerEpoch() {
            return ownerEpoch;
        }

        /// A ZERO owner epoch never becomes a consumer's read epoch (A-06 and F-A1, owner ruling Q2 (a)): the one place a
        /// consumer's read epoch is produced, so the one place the invariant is enforced. [EpochValidation#admit] answers ZERO
        /// as "the reader makes no lineage claim" (a plain forwarded read, the DLQ inspection send it at any offset), so a
        /// consumer whose stored epoch is ZERO reads as [EpochValidation#UNKNOWN_LINEAGE]: judged as older than every kept
        /// start, sent back to the lowest one when its cursor is above it (it may re-read, it never skips). ZERO is stored for
        /// a cursor that recorded no owner epoch (a rebuild's rewind record, a legacy or offset-only cursor) AND for a consumer
        /// whose every read so far was answered with no committed record, positioned from a cursor or not: the lineage of what
        /// it has read is unknown either way. A new group at offset 0 is never above a bound, so it is admitted as before; a
        /// group that began at the ring tail was positioned by an expiry that carried the owner's epoch ([#resetForward]), so it is not
        /// unknown.
        Epoch readEpoch() {
            return ownerEpoch.equals(Epoch.ZERO)
                   ? EpochValidation.UNKNOWN_LINEAGE
                   : ownerEpoch;
        }

        /// A zero epoch is "the reader reported none" and changes nothing.
        @Contract
        void adoptOwnerEpoch(Epoch epoch) {
            if (!epoch.equals(Epoch.ZERO)) {
                ownerEpoch = epoch;
            }
        }

        /// The one place the cursor moves BACKWARDS (#1873): to where the owner's new epoch began, under that epoch. Never
        /// through [#advanceCursor], whose monotonicity is what keeps a late completion from rewinding a checkpoint.
        @Contract
        void rewindTo(long resumeAt, Epoch newEpoch) {
            cursor.set(resumeAt);
            ownerEpoch = newEpoch;
        }

        /// #2201 C-16: the one place the cursor jumps FORWARD past records it never delivered: from `requested`, the offset the
        /// failed read was issued at, to `earliest`, the earliest retained offset, under `ownerEpoch`, the owner epoch the
        /// refused read was admitted under (r2b: the position and its lineage move together, as a delivered read's do). A ZERO
        /// `ownerEpoch` is no lineage: the stored epoch becomes ZERO, which reads as unknown ([#readEpoch]). Refused (false)
        /// when the cursor is no longer at `requested` (a rewind or a re-seek moved it after the read was issued) or when
        /// `earliest` is not above it. The rewind epoch is untouched.
        boolean resetForward(long requested, long earliest, Epoch ownerEpoch) {
            var moved = earliest > requested && cursor.compareAndSet(requested, earliest);

            adoptLineageOfMove(moved, ownerEpoch);

            return moved;
        }

        @Contract
        private void adoptLineageOfMove(boolean moved, Epoch lineage) {
            if (moved) {
                ownerEpoch = lineage;
            }
        }

        /// The offset of the open hole episode, or [#NO_HOLE].
        long holeEpisodeAt() {
            return holeEpisodeAt.get();
        }

        /// Whether this call claimed the right to open a hole episode: false while another opener holds the claim, while one
        /// is open, and for good once the consumer was cancelled.
        boolean claimHoleEpisode() {
            return holeEpisodeAt.get() == NO_HOLE && holeEpisodeAt.compareAndSet(NO_HOLE, HOLE_OPENING);
        }

        /// Records the claimed episode at `holeAt`, after its warning was raised. False when the cancel hook ran meanwhile: the
        /// caller then owes the recovery.
        boolean publishHoleEpisode(long holeAt) {
            return holeEpisodeAt.compareAndSet(HOLE_OPENING, holeAt);
        }

        /// Ends the open hole episode; its offset, or [#NO_HOLE] when none was open (a claim whose warning is not yet raised is
        /// not open). Called on every successful read, so the common case (no episode) is a plain volatile read, not a write.
        long endHoleEpisode() {
            var open = holeEpisodeAt.get();

            return open >= 0 && holeEpisodeAt.compareAndSet(open, NO_HOLE)
                   ? open
                   : NO_HOLE;
        }

        /// The cancel hook's close: the offset of the open episode, or [#NO_HOLE]; either way no episode opens again.
        long cancelHoleEpisode() {
            var previous = holeEpisodeAt.getAndSet(HOLE_CANCELLED);

            return previous >= 0
                   ? previous
                   : NO_HOLE;
        }

        /// Records the expiry episode at `earliest`, after its warning was raised. Returns what it replaced: an earlier
        /// episode's offset (the caller ends it as moved), [#NO_EXPIRY], or [#EXPIRY_CANCELLED] when the cancel hook ran
        /// first. In that last case nothing is recorded and the caller owes the recovery.
        long openExpiryEpisode(long earliest) {
            return expiryEpisodeAt.getAndUpdate(open -> open == EXPIRY_CANCELLED
                                                        ? EXPIRY_CANCELLED
                                                        : earliest);
        }

        /// Ends the open expiry episode; its offset, or [#NO_EXPIRY] when none was open. Called on every successful read,
        /// so the common case (no episode) is a plain volatile read, not a write.
        long endExpiryEpisode() {
            var open = expiryEpisodeAt.get();

            return open >= 0 && expiryEpisodeAt.compareAndSet(open, NO_EXPIRY)
                   ? open
                   : NO_EXPIRY;
        }

        /// The cancel hook's close: the offset of the open expiry episode, or [#NO_EXPIRY]; either way none opens again.
        long cancelExpiryEpisode() {
            var previous = expiryEpisodeAt.getAndSet(EXPIRY_CANCELLED);

            return previous >= 0
                   ? previous
                   : NO_EXPIRY;
        }

        /// Whether this call claimed the right to open a behind-the-ring episode: false while another opener holds the claim,
        /// while one is open, and for good once the consumer was cancelled. Called on every read served from the tier.
        boolean claimBehindRing() {
            return behindRing.get() == RING_NONE && behindRing.compareAndSet(RING_NONE, RING_OPENING);
        }

        /// Records the claimed episode, after its warning was raised. False when the cancel hook ran meanwhile: the caller
        /// then owes the recovery.
        boolean publishBehindRing() {
            return behindRing.compareAndSet(RING_OPENING, RING_OPEN);
        }

        /// Whether this call closed an open behind-the-ring episode. Called on every read served from the ring, so the common
        /// case (no episode) is a plain volatile read.
        boolean leaveBehindRing() {
            return behindRing.get() == RING_OPEN && behindRing.compareAndSet(RING_OPEN, RING_NONE);
        }

        /// The cancel hook's close: whether an episode was open; either way no episode opens again.
        boolean cancelBehindRing() {
            return behindRing.getAndSet(RING_CANCELLED) == RING_OPEN;
        }

        /// Monotonic (#1238): a late retry or dead-letter completion, or a stored cursor fetched after
        /// delivery started, can never move the cursor — and so the checkpointed cursor — backwards.
        @Contract
        void advanceCursor(long offset) {
            cursor.accumulateAndGet(offset, Math::max);
        }

        /// Position this consumer at a fetched cursor, epoch included. Runs once, before delivery
        /// starts ([ConsumerRuntimeState#startFromCursor]), so the monotonic advance is not bypassed
        /// by anything that could have moved the cursor first.
        @Contract
        void resumeAt(Cursor fetched) {
            epoch = fetched.epoch();
            ownerEpoch = fetched.ownerEpoch();
            rewoundCatchUp.set(!fetched.epoch().isNone());
            advanceCursor(fetched.offset());
        }

        RewindEpoch epoch() {
            return epoch;
        }

        boolean consumeRewoundCatchUp() {
            return rewoundCatchUp.getAndSet(false);
        }

        @Contract
        void markCursorInitialized() {
            cursorInitialized.set(true);
        }

        boolean cursorInitialized() {
            return cursorInitialized.get();
        }

        @Contract
        void resetRetryCount() {
            retryCount.set(0);
        }

        @Contract
        void adjustPollInterval(boolean hasData) {
            currentPollMs.set(hasData
                              ? MIN_POLL_MS
                              : Math.min(currentPollMs.get() * 2, MAX_POLL_MS));
        }

        int incrementRetryCount() {
            return retryCount.incrementAndGet();
        }

        int recordEscape(long nowMs) {
            var escapes = escapeRun.incrementAndGet();

            if (escapes == 1) {
                escapeRunStartMs.set(nowMs);
            }

            return escapes;
        }

        int escapeRunLength() {
            return escapeRun.get();
        }

        long escapeRunStartMs() {
            return escapeRunStartMs.get();
        }

        @Contract
        void escapeBackoffUntil(long untilMs) {
            escapeBackoffUntilMs.set(untilMs);
        }

        /// Ends the backoff that runs until `untilMs`; false when a newer one replaced it.
        boolean endEscapeBackoff(long untilMs) {
            return escapeBackoffUntilMs.compareAndSet(untilMs, 0L);
        }

        boolean inEscapeBackoff(long nowMs) {
            return nowMs < escapeBackoffUntilMs.get();
        }

        @Contract
        void markEscapeRunReported() {
            escapeRunReported.set(true);
        }

        /// Ends the run; whether `stream-consumer-drain-failing` had been raised for it.
        boolean endEscapeRun() {
            escapeRun.set(0);
            escapeBackoffUntilMs.set(0L);

            return escapeRunReported.getAndSet(false);
        }

        @Contract
        void incrementEventsSinceCheckpoint() {
            eventsSinceCheckpoint.incrementAndGet();
        }

        /// Time half honors the DECLARED `checkpointInterval` (previously inert — read by nothing;
        /// safe to honor because #576's validator rejects non-default declarative values, so only
        /// the 1s factory default and explicit programmatic values exist). The event half stays at
        /// the class constant: a cadence-dominated bound, tightened per durable-pubsub-spec §7 for
        /// durable-topic groups by their 500ms attach-time interval. Evaluated only from
        /// `ConsumerRuntimeState.advanceCursor`, so this check bounds the cadence while deliveries keep arriving; the tail of a burst
        /// that ends inside the cadence is committed by the trailing timer (`armTrailingCommit`, #1385).
        boolean shouldCheckpoint() {
            return eventsSinceCheckpoint.get() >= CHECKPOINT_EVENT_THRESHOLD || (System.currentTimeMillis() - lastCheckpointTime.get()) >= config.checkpointInterval()
                                                                                                                                                 .millis();
        }

        Promise<CommitOutcome> periodicCommit() {
            return periodicCommitRef;
        }

        InFlightAdvance inFlightAdvance() {
            return inFlightAdvanceRef;
        }

        InFlightAdvance beginAdvance(long offset) {
            var inFlight = InFlightAdvance.inFlightAdvance(offset);

            inFlightAdvanceRef = inFlight;

            return inFlight;
        }

        /// #1960 (F10): claims the in-flight-advance slot for `offset` unless the consumer is cancelled, in one step with
        /// [#cancel] (same monitor). After `cancel()` returns, a detach flush reading [#inFlightAdvance] therefore sees
        /// every delivery that will still run, and no delivery starts that it did not see.
        synchronized Option<InFlightAdvance> claimAdvance(long offset) {
            return cancelled.get()
                   ? none()
                   : some(beginAdvance(offset));
        }

        /// #1403: one unit of work that advances the cursor past `offset` when it completes; `done` settles once its
        /// outcome has run, whichever way it went.
        record InFlightAdvance(long offset, Promise<Unit> done) {
            static final InFlightAdvance NONE = new InFlightAdvance(-1L, Promise.unitPromise());

            static InFlightAdvance inFlightAdvance(long offset) {
                return new InFlightAdvance(offset, Promise.promise());
            }

            @Contract
            void settle() {
                done.succeed(unit());
            }
        }

        @Contract
        void periodicCommit(Promise<CommitOutcome> commit) {
            this.periodicCommitRef = commit;
        }

        TimeSpan checkpointInterval() {
            return config.checkpointInterval();
        }

        boolean tryStartCheckpoint() {
            return checkpointInFlight.compareAndSet(false, true);
        }

        @Contract
        void finishCheckpoint() {
            checkpointInFlight.set(false);
        }

        @Contract
        void markCheckpointPending() {
            checkpointPending.set(true);
        }

        @Contract
        void clearCheckpointPending() {
            checkpointPending.set(false);
        }

        boolean isCheckpointPending() {
            return checkpointPending.get();
        }

        int incrementCheckpointAttempts() {
            return checkpointAttempts.incrementAndGet();
        }

        @Contract
        void resetCheckpointAttempts() {
            checkpointAttempts.set(0);
        }

        @Contract
        void resetCheckpointCounters() {
            eventsSinceCheckpoint.set(0);
            lastCheckpointTime.set(System.currentTimeMillis());
        }

        boolean hasUncommittedEvents() {
            return eventsSinceCheckpoint.get() > 0;
        }

        boolean claimTrailingCommit() {
            return trailingCommitArmed.compareAndSet(false, true);
        }

        @Contract
        void releaseTrailingCommit() {
            trailingCommitArmed.set(false);
        }

        boolean isStalled() {
            return stalled.get();
        }

        /// True while a dead-letter append for this consumer's current head event is unresolved.
        /// Holds the delivery loop so the un-advanced cursor cannot re-deliver the exhausted event
        /// (see [ConsumerRuntimeState#appendDeadLetterThenAdvance]). Cleared strictly AFTER the
        /// cursor advance, so a loop that observes the flag clear always reads the moved cursor.
        boolean isDeadLetterInFlight() {
            return deadLetterInFlight.get();
        }

        @Contract
        void markDeadLetterInFlight() {
            deadLetterInFlight.set(true);
        }

        @Contract
        void clearDeadLetterInFlight() {
            deadLetterInFlight.set(false);
        }

        boolean isRetryInFlight() {
            return retryInFlight.get();
        }

        /// rev1272 F7 follow-up: this consumer has not STARTED, because its cursor fetch has not succeeded
        /// yet and is being retried. Without it a stuck consumer reads as an idle one — cursor 0, nothing
        /// stalled, no holds — which is the confusion the delivery holds exist to remove.
        boolean isAwaitingCursorFetch() {
            return awaitingCursorFetch.get();
        }

        @Contract
        void markAwaitingCursorFetch() {
            awaitingCursorFetch.set(true);
        }

        @Contract
        void clearAwaitingCursorFetch() {
            awaitingCursorFetch.set(false);
        }

        @Contract
        void markRetryInFlight() {
            retryInFlight.set(true);
        }

        @Contract
        void clearRetryInFlight() {
            retryInFlight.set(false);
        }

        /// The loop reads and delivers nothing while an earlier failure of the head event is still
        /// being resolved — by a scheduled retry or by a dead-letter append.
        boolean isDeliveryHeld() {
            return isDeadLetterInFlight() || isRetryInFlight();
        }

        boolean tryStartDrain() {
            return drainRunning.compareAndSet(false, true);
        }

        @Contract
        void finishDrain() {
            drainRunning.set(false);
        }

        @Contract
        void markDirty() {
            drainDirty.set(true);
        }

        @Contract
        void clearDirty() {
            drainDirty.set(false);
        }

        boolean isDirty() {
            return drainDirty.get();
        }

        @Contract
        void stall() {
            stalled.set(true);
        }

        boolean isCancelled() {
            return cancelled.get();
        }

        @Contract
        void scheduledFuture(ScheduledFuture<?> future) {
            this.future = future;
        }

        @Contract
        void pushAttachment(OffHeapRingBuffer buffer, LongConsumer listener) {
            this.pushListenerRef = listener;
            this.pushBufferRef = buffer;
        }

        @Contract
        void clearPushAttachment() {
            this.pushBufferRef = null;
            this.pushListenerRef = null;
        }

        Option<LongConsumer> pushListener() {
            return option(pushListenerRef);
        }

        Option<OffHeapRingBuffer> pushBuffer() {
            return option(pushBufferRef);
        }

        @Contract
        void touchLastPollTime() {
            lastPollTime.set(System.currentTimeMillis());
        }

        long lastPollTime() {
            return lastPollTime.get();
        }

        @Contract
        /// Also releases the delivery holds (#1266 review): a cancelled consumer delivers nothing, so the
        /// holds would only mislead — every outcome, cancellation included, ends with both clear.
        synchronized void cancel() {
            cancelled.set(true);
            retryInFlight.set(false);
            deadLetterInFlight.set(false);
            option(future).onPresent(f -> f.cancel(false));
        }

        Option<String> lastCursorCommitFailure() {
            return option(lastCursorCommitFailure);
        }

        @Contract
        void recordCursorCommitFailure(String detail) {
            lastCursorCommitFailure = detail;
        }

        @Contract
        void clearCursorCommitFailure() {
            lastCursorCommitFailure = null;
        }
    }
}
