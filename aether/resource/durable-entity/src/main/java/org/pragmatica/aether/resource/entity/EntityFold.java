// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.entity;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.NullReturn;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.Unit.unit;


/// A keyspace's in-memory state, per partition, derived entirely from its durable log (#345 I3).
///
/// The log is the truth and this is a cache of it. Everything below follows from taking that literally:
/// a partition serves nothing until it has been rebuilt, a rebuild that cannot see the whole log fails
/// rather than serving what it has, and a record that reached the log is applied here even if the
/// caller was told the write did not meet its durability target.
///
/// ## Values stay encoded
/// Each key maps to the SAME bytes the log carries. Applying a replayed record costs no decode, and a
/// checkpoint writes bytes already in hand; only a read decodes, exactly as before I3. Holding decoded
/// objects would move that cost onto every write and every replayed record — the wrong direction, since
/// replay is what has to be fast when a partition is recovering.
///
/// ## Pending timers fold the same way (#345 I4)
/// A key's pending timers are folded from the same records in the same order as its state, so the timer
/// wheel a new owner rebuilds is derived from the log rather than handed over — there is nothing to hand
/// over. A fire is ONE record that both consumes the token and upserts the post-fire state, which is what
/// makes replay of a fired timer produce the fired state instead of re-arming it.
final class EntityFold {
    private static final Logger LOG = LoggerFactory.getLogger(EntityFold.class);
    private static final int REPLAY_BATCH = 512;
    private static final int PENDING_SWEEP_AT = 1024;

    private final String keyspace;
    private final EntityLogSubstrate substrate;
    private final ConcurrentHashMap<Integer, PartitionFold> partitions = new ConcurrentHashMap<>();

    /// See [#readyWindowProbe(Consumer)]. Deliberately NOT volatile: it is set before any concurrent caller
    /// starts, and `Thread.start` publishes it.
    private Consumer<ReadyWindow> readyWindowProbe = _ -> {};

    private EntityFold(String keyspace, EntityLogSubstrate substrate) {
        this.keyspace = keyspace;
        this.substrate = substrate;
    }

    static EntityFold entityFold(String keyspace, EntityLogSubstrate substrate) {
        return new EntityFold(keyspace, substrate);
    }

    /// One timer still waiting to fire.
    ///
    /// @param fireAtEpochMillis wall-clock instant stamped by the committed OWNER when the schedule was
    ///                          appended
    /// @param command           the encoded command to apply on expiry — held encoded for the same reason
    ///                          state is
    record PendingTimer(long fireAtEpochMillis, byte[] command) {}

    /// A timer whose instant has passed, as handed to the tick that will fire it.
    ///
    /// @param key     the entity key, in the rendered form the log and the fold use
    /// @param token   the timer's identity within that key
    /// @param command the encoded command to apply
    record DueTimer(String key, String token, byte[] command) {}

    /// One partition's rebuild coordination, and the fold it currently PUBLISHES.
    ///
    /// The coordination and the contents are separate objects, and the separation is a durability
    /// requirement rather than tidiness. A rebuild SEEDS a fold from a checkpoint — it installs the
    /// checkpoint's contents and sets the watermark to the checkpoint's offset — and a rebuild can be
    /// re-entered on a partition that is already serving: [#runCatchUp] drops the memo when the log no
    /// longer retains what the fold needs, and [#completeRebuild] drops it on failure. Meanwhile
    /// operations on other keys are already past their readiness gate and still appending.
    ///
    /// Seeding the LIVE fold in that window loses durable records in the one way that stays invisible. A
    /// record the append path had just applied is wiped by the seed, and the watermark is then set in the
    /// same breath, so the fold CLAIMS to have applied it and no catch-up ever re-reads it. A checkpoint
    /// taken from that state makes the loss permanent: the checkpoint pins retention above the offset,
    /// the log copy becomes reclaimable, and a durably-logged timer simply stops firing.
    ///
    /// So a rebuild never touches the published fold. It fills a FRESH [FoldedPartition] and publishes it
    /// with a single reference write, only once the replay has succeeded. Readers therefore see the whole
    /// old fold or the whole new one and never a half-seeded one; a failed rebuild leaves the old fold
    /// serving instead of a gutted one; and records the append path applied to the old instance reach the
    /// new one from the LOG — by the replay when they sit below its head, by the next [#caughtUp] when
    /// they sit above it.
    private static final class PartitionFold {
        private final AtomicReference<FoldedPartition> published;

        private PartitionFold(long generation) {
            this.published = new AtomicReference<>(new FoldedPartition(generation));
        }

        private final AtomicReference<Promise<Unit>> rebuild = new AtomicReference<>();
        private final AtomicReference<Promise<Unit>> catchUp = new AtomicReference<>();
    }

    /// One partition's folded contents at some offset watermark: what a read answers from, and what a
    /// checkpoint records. `timers` maps key to token to the timer pending under it; a key with no pending
    /// timer keeps an empty inner map rather than being removed, which costs one entry per key that ever
    /// held a timer and buys a `computeIfAbsent`-free cancel path. [#timersSnapshot] drops the empties, so
    /// an empty inner map never reaches a checkpoint.
    ///
    /// An instance is mutated in place only by the append path and by catch-up, and both only ever move it
    /// FORWARD. It is never seeded in place — see [PartitionFold] for why that distinction carries the
    /// durability guarantee.
    ///
    /// `keyApplied` holds, per key, the newest offset applied to it that the watermark does not yet cover
    /// — the per-key half of the stale-apply guard; see [#applyInKeyOrder]. An entry is dropped once the
    /// watermark covers it — at once by [#forgetCovered], or by the next [#checkpointCandidate] for an
    /// offset that parked — so the map tracks keys written above the watermark, not every key ever written.
    private static final class FoldedPartition {
        /// #2087 B4-cut: the log's cut count when this fold's build began ([EntityLogSubstrate#cutGeneration]). A fold whose generation
        /// differs from the log's current one may hold records a cut removed: it is never served and never checkpointed.
        private final long generation;

        private FoldedPartition(long generation) {
            this.generation = generation;
        }

        private final Map<String, byte[]> state = new ConcurrentHashMap<>();
        private final Map<String, Map<String, PendingTimer>> timers = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, Long> keyApplied = new ConcurrentHashMap<>();
        private final ConcurrentSkipListSet<Long> appliedAhead = new ConcurrentSkipListSet<>();
        private final AtomicLong appliedThrough = new AtomicLong(-1L);
        /// #2087: per key, the newest offset applied that was NOT yet committed when it was applied (above the log's visible
        /// position). A client read of such a key waits for that offset to commit ([#getCommitted]); the owner's own sequencing
        /// reads the state directly and ignores this map. Entries leave when a read finds them committed, or in the sweep that
        /// runs whenever the map outgrows [#PENDING_SWEEP_AT], so the map tracks the unacknowledged window, not every key.
        private final ConcurrentHashMap<String, Long> pending = new ConcurrentHashMap<>();
        /// #3445: per offset applied while NOT yet committed, what its key held just before. [#encodedThrough] rolls these back, so a
        /// checkpoint holds nothing a failover may still replace. An entry leaves once its offset commits ([#forgetCommittedImages]).
        private final ConcurrentSkipListMap<Long, BeforeImage> beforeImages = new ConcurrentSkipListMap<>();
    }

    /// Everything one record can change — every op touches exactly one key — as it was before that record: the key's state and its timers.
    private record BeforeImage(String key, Option<byte[]> state, Map<String, PendingTimer> timers) {
        private static BeforeImage beforeImage(FoldedPartition data, String key) {
            return new BeforeImage(key,
                                   Option.option(data.state.get(key)),
                                   Option.option(data.timers.get(key)).map(Map::copyOf).or(Map.of()));
        }

        @Contract
        private void restoreInto(Map<String, byte[]> stateCopy, Map<String, Map<String, PendingTimer>> timersCopy) {
            state.onPresent(value -> stateCopy.put(key, value)).onEmpty(() -> stateCopy.remove(key));
            if (timers.isEmpty()) {
                timersCopy.remove(key);
            } else {
                timersCopy.put(key, timers);
            }
        }
    }

    /// Resolve once `partition` is serving. Callers gate every read and write on this.
    ///
    /// The rebuild is memoized per partition with a compare-and-set, so concurrent operations on
    /// different keys of the same partition trigger exactly ONE replay and all wait on it. A failed
    /// rebuild clears the memo so a later call retries — the conditions that fail a fold (an incomplete
    /// local log, a gap that a later checkpoint closes) are ones that can genuinely resolve later, and
    /// latching the failure forever would turn a transient state into a permanent outage.
    Promise<Unit> ready(int partition) {
        var fold = partitionFold(partition);

        dropIfCut(partition, fold);
        var existing = fold.rebuild.get();

        if (existing != null) {
            return existing;
        }

        readyWindowProbe.accept(ReadyWindow.EMPTY_SLOT_READ);
        var started = Promise.<Unit> promise();
        // Lost the CAS: the winner's rebuild may ALREADY have failed and cleared the slot — synchronously,
        // inside its own call, for a partition not held — so re-reading it here could return null (#1268,
        // the sibling of #701's fix in caughtUp). Re-entering re-reads under the same guards as a fresh call.
        if (!fold.rebuild.compareAndSet(null, started)) {
            readyWindowProbe.accept(ReadyWindow.CAS_LOST);

            return ready(partition);
        }
        // A synchronous throw out of rebuild would otherwise escape BETWEEN the won CAS and the onResult
        // attach, leaving the slot holding a promise nothing will ever resolve — every later caller then
        // waits on it forever (#1268). Lifting converts the throw into a resolved failure through the same
        // completion, which also clears the slot.
        Result.lift(() -> rebuild(partition, fold))
              .onSuccess(run -> run.onResult(result -> completeRebuild(fold, started, result)))
              .onFailure(cause -> completeRebuild(fold,
                                                  started,
                                                  cause.result()));

        return started;
    }

    /// The two points inside [#ready] a test needs to stand in: after the slot was read EMPTY (so the
    /// caller will attempt the compare-and-set), and after that compare-and-set was LOST.
    enum ReadyWindow {
        EMPTY_SLOT_READ,
        CAS_LOST
    }

    /// Test-only seam (#1268): lets a test hold a caller inside [#ready]'s windows while another caller
    /// wins the memo and its rebuild fails, which makes the lost-CAS race deterministic instead of
    /// scheduler-dependent. Must be installed before any concurrent caller starts. Production never
    /// touches it.
    @Contract
    void readyWindowProbe(Consumer<ReadyWindow> probe) {
        readyWindowProbe = probe;
    }

    /// #2087 B4-cut: the log was CUT since the published fold was built, so the fold may hold records the cut removed (the probe: a
    /// key whose cut write was still served). The rebuild memo is dropped so the next access rebuilds from the surviving log; until the new
    /// fold is published every client read refuses ([#getCommitted]) and no stale fold is checkpointed. The cut is the event: nothing here
    /// polls on a timer.
    /// Whether `data` was built under the log's CURRENT identity, with no cut in progress: the log's value is even (odd means a cut is
    /// between "begun" and "done") and equal to the one `data` was built under.
    private boolean isCurrent(int partition, FoldedPartition data) {
        var current = substrate.cutGeneration(keyspace, partition);

        return (current & 1L) == 0L && data.generation == current;
    }

    private void dropIfCut(int partition, PartitionFold fold) {
        if (!isCurrent(partition, fold.published.get())) {
            fold.rebuild.set(null);
            fold.catchUp.set(null);
        }
    }

    private static void completeRebuild(PartitionFold fold, Promise<Unit> started, Result<Unit> result) {
        result.onFailure(_ -> fold.rebuild.set(null));
        started.resolve(result);
    }

    /// The current encoded state of `key`, or [Option#none] when it is absent. Only valid after [#ready].
    Option<byte[]> get(int partition, String key) {
        return Option.option(publishedFold(partition).state.get(key));
    }

    /// #2087: record that `key` holds an applied record at `offset` the log has not committed yet. Called after every successful
    /// apply (append, catch-up, replay), so a promoted owner's inherited tail and a replica's unacknowledged records are tracked
    /// the same way as the owner's own writes. An offset already committed is not recorded.
    @Contract
    private void notePending(int partition, FoldedPartition data, String key, long offset) {
        if (offset > substrate.committedOffset(keyspace, partition)) {
            data.pending.merge(key, offset, Math::max);
            if (data.pending.size() > PENDING_SWEEP_AT) {
                var committed = substrate.committedOffset(keyspace, partition);

                data.pending.values().removeIf(recorded -> recorded <= committed);
            }
        }
    }

    /// Apply `record`, first keeping what its key held when the log has not committed `offset` yet (#3445). Every apply path goes through here.
    ///
    /// The image is recorded BEFORE the state is written: a checkpoint copies the contents first and reads the images after, so a write its copy
    /// saw always has its image there, unless the offset has committed since, in which case the write may stay. `putIfAbsent`, because catch-up can
    /// meet an offset the append path is applying at the same moment: the first image is the one from before the record.
    private Result<Unit> applyTracked(int partition, FoldedPartition data, EntityLogRecord record, long offset) {
        if (offset > forgetCommittedImages(partition, data)) {
            data.beforeImages.putIfAbsent(offset,
                                          BeforeImage.beforeImage(data, record.key()));
        }

        return applyToState(data, record);
    }

    /// Drop the images of offsets that have committed, so the map tracks the unacknowledged window; answers the committed position it used.
    private long forgetCommittedImages(int partition, FoldedPartition data) {
        var committed = substrate.committedOffset(keyspace, partition);

        data.beforeImages.headMap(committed, true).clear();

        return committed;
    }

    /// The state of `key` a CLIENT read may see (#2087): only what the log has committed. A key whose newest applied record is
    /// still above the committed position waits, bounded by [EntityLogSubstrate#commitWait], for that record to commit and is
    /// then answered; if it does not commit in time the read fails [EntityLogError.NotYetCommitted] (transient) rather than
    /// reveal a value a failover could still replace. Every other key is answered at once. Only valid after [#ready].
    Promise<Option<byte[]>> getCommitted(int partition, String key) {
        var data = publishedFold(partition);

        if (!isCurrent(partition, data)) {
            return new EntityLogError.FoldInProgress(keyspace, partition).promise();
        }

        var offset = data.pending.get(key);

        if (offset == null) {
            return Promise.success(get(partition, key));
        }

        if (offset <= substrate.committedOffset(keyspace, partition)) {
            data.pending.remove(key, offset);

            return Promise.success(get(partition, key));
        }

        return substrate.awaitCommitted(keyspace,
                                        partition,
                                        offset,
                                        substrate.commitWait())
                        .fold(result -> result.fold(_ -> new EntityLogError.NotYetCommitted(keyspace, partition, offset).<Option<byte[]>> promise(),
                                                    _ -> getCommitted(partition, key)));
    }

    /// Whether `token` is STILL pending on `key`. Two callers, one question: a cancel appends a record
    /// only when there is something to cancel, and a fire re-asks this inside the key's serialization
    /// tail so a timer another tick already consumed is not fired twice.
    boolean isTimerPending(int partition, String key, String token) {
        return Option.option(publishedFold(partition).timers.get(key))
                     .map(timers -> timers.containsKey(token))
                     .or(false);
    }

    /// Every timer on `partition` whose instant is at or before `nowMillis`. Only valid after [#ready] —
    /// a partition that has not been rebuilt answers EMPTY, which is honest ("this node knows of no
    /// pending timer here") and is why the tick drives readiness before asking.
    ///
    /// The instant is compared with `<=` so a timer scheduled with zero delay is due immediately rather
    /// than one tick later.
    List<DueTimer> dueTimers(int partition, long nowMillis) {
        return publishedFold(partition).timers.entrySet()
                            .stream()
                            .flatMap(entry -> dueForKey(entry.getKey(),
                                                        entry.getValue(),
                                                        nowMillis))
                            .toList();
    }

    private static Stream<DueTimer> dueForKey(String key, Map<String, PendingTimer> timers, long nowMillis) {
        return timers.entrySet()
                     .stream()
                     .filter(entry -> entry.getValue()
                                           .fireAtEpochMillis() <= nowMillis)
                     .map(entry -> new DueTimer(key,
                                                entry.getKey(),
                                                entry.getValue().command()));
    }

    /// Apply a record that IS in the log at `offset`.
    ///
    /// Called on the write path after the append resolved an offset, and on the replay path for every
    /// record read back. It is deliberately called even when the replication barrier afterwards fails:
    /// the record is in the log, a recovering node WILL replay it, and refusing to apply it here would
    /// leave this node's view disagreeing with the log it is serving from. The caller still learns the
    /// write missed its durability target — that is the promise's job, not this map's.
    ///
    /// The published fold is read ONCE, so the record and the watermark step land on the SAME instance and
    /// the watermark can never claim an offset whose record went to a different one. An offset the
    /// instance already covers is skipped: a rebuild that published while this append was in flight has
    /// already replayed it FROM THE LOG, along with everything after it, so re-applying would regress a
    /// key the replay has since advanced. This is the apply-or-account rule [#applyCaughtUp] states, on
    /// the other side of the same race. The skip is decided inside [#applyInKeyOrder], under the key's own
    /// guard, so the check and the write are atomic (#1241); a skipped offset is covered already, so
    /// accounting it again is a no-op.
    ///
    /// The apply can fail only on a timer record whose payload this build cannot parse, which on THIS
    /// path means bytes this same process encoded moments ago — a build defect, not data it met. The
    /// caller's promise already reports the append's outcome, so nothing is propagated here — but the
    /// watermark is NOT advanced past the failure (#701): a watermark that steps over an unapplied
    /// record asserts coverage the fold does not have, and everything downstream trusts that claim.
    /// Holding it makes the failure compose into the existing honest machinery instead of a silent
    /// permanent divergence: the checkpoint candidate cannot advance past the record (so the
    /// retention floor HOLDS and the log copy stays replayable), and the next [#caughtUp] gate finds
    /// the fold behind head and replays the record through the path that DOES propagate the failure
    /// — reads refuse loudly rather than serving state missing a committed write. The outage mode,
    /// named and bounded: that partition refuses reads and freezes its checkpoint from the poison
    /// offset until a build that can apply the record replays it (restart/catch-up) — bounded by the
    /// held retention floor, never by luck.
    @Contract
    void apply(int partition, long offset, EntityLogRecord record) {
        var data = publishedFold(partition);

        applyInKeyOrder(partition, data, record, offset).onSuccess(_ -> advanceApplied(data, offset))
                       .onSuccess(_ -> forgetCovered(data,
                                                     record.key(),
                                                     offset))
                       .onSuccess(_ -> notePending(partition,
                                                   data,
                                                   record.key(),
                                                   offset))
                       .onFailure(cause -> logUnapplicable(offset, record, cause));
    }

    /// The append path's write: apply `record` unless the watermark covers `offset` or the key already
    /// holds a NEWER offset from this path, with the check and the write made atomic per key by running
    /// both inside `keyApplied.compute` for that key (#1241).
    ///
    /// The race it guards: an append-path `apply(N)` that stalls between being called and writing, while
    /// `N+1` for the same key is applied, would write `N`'s state over `N+1`'s; the watermark does not move
    /// for it, so nothing ever re-applies `N+1`, and the next checkpoint persists the regression. With the
    /// apply a step of the append's chain the entity's per-key serialization already orders one key's
    /// appends, so this is defence in depth rather than the fix itself.
    ///
    /// Skipping a superseded record loses nothing, because the append path applies ONE key's offsets in
    /// order and only this path writes `keyApplied`. So a key holding an offset newer than `N` got it after
    /// `N`'s apply had already run, and the late arrival is a duplicate. The offset is still ACCOUNTED by
    /// the caller. That argument needs `N`'s apply to have SUCCEEDED, which the append path cannot promise
    /// — so catch-up, the path that must replay a failed record (#701), does not go through this guard;
    /// see [#applyCaughtUp].
    ///
    /// Catch-up writes no per-key entry, so the watermark is what refuses a stale apply of an offset
    /// catch-up has already applied, and what lets [#forgetCovered] drop an entry once the watermark
    /// covers it.
    private Result<Unit> applyInKeyOrder(int partition, FoldedPartition data, EntityLogRecord record, long offset) {
        var outcome = new AtomicReference<>(Result.unitResult());

        data.keyApplied.compute(record.key(),
                                (_, applied) -> applyUnlessSuperseded(partition, data, record, offset, applied, outcome));

        return outcome.get();
    }

    /// The `compute` remapping for [#applyInKeyOrder]. Returns the offset the key now holds, or the
    /// previous value unchanged — `null` when there was none, which leaves the key absent, per the
    /// `ConcurrentHashMap#compute` contract. A failed apply leaves the entry as it was.
    @NullReturn
    private Long applyUnlessSuperseded(int partition,
                                       FoldedPartition data,
                                       EntityLogRecord record,
                                       long offset,
                                       Long applied,
                                       AtomicReference<Result<Unit>> outcome) {
        if (isSuperseded(data, offset, Option.option(applied))) {
            return applied;
        }

        outcome.set(applyTracked(partition, data, record, offset));

        return outcome.get()
                      .isSuccess()
               ? Long.valueOf(offset)
               : applied;
    }

    private static boolean isSuperseded(FoldedPartition data, long offset, Option<Long> applied) {
        return offset <= data.appliedThrough.get() || applied.filter(newest -> newest >= offset)
                                                             .isPresent();
    }

    /// Drop the key's entry once the watermark covers it — see [#applyInKeyOrder] for why that is safe. A
    /// conditional remove, so an entry a newer apply has since replaced is left alone. An offset that
    /// PARKED is not covered yet and keeps its entry; [#checkpointCandidate] sweeps those.
    private static Unit forgetCovered(FoldedPartition data, String key, long offset) {
        if (offset <= data.appliedThrough.get()) {
            data.keyApplied.remove(key, offset);
        }

        return unit();
    }

    /// Package-private test hook (#2087): how many keys are tracked as holding a record the log has not committed.
    int pendingKeys(int partition) {
        return publishedFold(partition).pending.size();
    }

    /// Package-private test hook (#3445): how many uncommitted offsets have their before-image kept.
    int keptBeforeImages(int partition) {
        return publishedFold(partition).beforeImages.size();
    }

    /// Package-private test hook: how many keys hold a per-key offset above the watermark.
    int trackedKeyOffsets(int partition) {
        return publishedFold(partition).keyApplied.size();
    }

    @Contract
    private void logUnapplicable(long offset, EntityLogRecord record, Cause cause) {
        LOG.error("Entity keyspace '{}' could not apply its OWN {} record for key '{}' at offset {}: {}"
                 + " — the applied watermark HOLDS below this record (#701): this partition's checkpoint is"
                 + " frozen here (the retention floor holds, so the log copy stays replayable) and the next"
                 + " read gate will replay the record and refuse loudly rather than serve state missing a"
                 + " committed write. Recovery: deploy a build that can apply the record (or repair it) and"
                 + " restart/catch-up replays it from the retained log",
                  keyspace,
                  record.op(),
                  record.key(),
                  offset,
                  cause.message());
    }

    private static Result<Unit> applyToState(FoldedPartition data, EntityLogRecord record) {
        return switch (record.op()) {
            case UPSERT -> success(applyUpsert(data, record));
            case DELETE -> success(applyDelete(data, record.key()));
            case TIMER_SCHEDULE -> record.timerPayload().map(payload -> applyTimerSchedule(data, record.key(), payload));
            case TIMER_CANCEL -> record.timerPayload().map(payload -> applyTimerCancel(data,
                                                                                       record.key(),
                                                                                       payload.token()));
            case TIMER_FIRE -> record.timerPayload().map(payload -> applyTimerFire(data, record.key(), payload));
        };
    }

    private static Unit applyUpsert(FoldedPartition data, EntityLogRecord record) {
        data.state.put(record.key(), record.state());

        return unit();
    }

    /// A tombstone clears the key's PENDING TIMERS along with its state (spec §5.1 — delete auto-cancels).
    /// Leaving them would arm a fire against a key that no longer exists, once per tick forever: the fire
    /// would find no state, consume the timer, and log an error that named a deletion nobody made a
    /// mistake about.
    private static Unit applyDelete(FoldedPartition data, String key) {
        data.state.remove(key);
        data.timers.remove(key);

        return unit();
    }

    private static Unit applyTimerSchedule(FoldedPartition data, String key, EntityLogRecord.TimerPayload payload) {
        data.timers.computeIfAbsent(key,
                                    _ -> new ConcurrentHashMap<>())
                   .put(payload.token(),
                        new PendingTimer(payload.fireAtEpochMillis(),
                                         payload.body()));

        return unit();
    }

    /// Idempotent by construction: removing a token that is not there is a no-op. That is what makes a
    /// replayed cancel safe, a caller's second cancel safe, and the consume-on-failure record safe when a
    /// fire already removed the token.
    private static Unit applyTimerCancel(FoldedPartition data, String key, String token) {
        Option.option(data.timers.get(key)).onPresent(timers -> timers.remove(token));

        return unit();
    }

    /// ONE record, so the token leaving the pending set and the post-fire state landing are the same
    /// event. Split across two records there would be an offset between them at which a crash re-arms a
    /// timer whose command was already applied — an at-least-once timer wearing a one-shot API.
    private static Unit applyTimerFire(FoldedPartition data, String key, EntityLogRecord.TimerPayload payload) {
        applyTimerCancel(data, key, payload.token());
        data.state.put(key, payload.body());

        return unit();
    }

    /// Advance the contiguous watermark: an offset only counts once every offset below it has landed.
    ///
    /// Applied offsets arrive OUT OF ORDER, because concurrent writes to different keys of one partition
    /// append concurrently and their appends resolve in whatever order the log and the replication barrier
    /// allow. Offset 7 can therefore be applied while 5 is still outstanding.
    ///
    /// Tracking the maximum would be wrong in the one way that loses data silently: a checkpoint claiming
    /// 7 makes recovery resume at 8, and offset 5 — a real, durable, committed mutation — is skipped
    /// forever. So out-of-order offsets are parked in `appliedAhead` and the watermark only steps forward
    /// while the next offset is actually present.
    ///
    /// The drain is a CAS-with-max rather than a lock: `ConcurrentSkipListSet#remove` is atomic, so two
    /// threads can never claim the same offset, and accumulating with [Math#max] means a thread that read
    /// a stale base can never push the watermark backwards.
    private static void advanceApplied(FoldedPartition data, long offset) {
        if (offset <= data.appliedThrough.get()) {
            return;
        }

        data.appliedAhead.add(offset);
        drain(data);
    }

    /// Two threads racing the drain can leave an offset parked — one adds it just after the other has
    /// already tested for it — so the drain is re-run by the CHECKPOINT readers,
    /// [#checkpointableThrough] and [#checkpointCandidate]. They are periodic, which bounds how long a
    /// parked offset can hold the watermark back to one checkpoint interval rather than forever.
    ///
    /// The other readers of the watermark do NOT drain, and that is safe in one direction only. The
    /// [#caughtUp] gate and [#runCatchUp]'s replay bound read it raw, so a parked offset reads as
    /// further BEHIND than the fold really is — the fold re-reads records it has already applied, and
    /// [#applyCaughtUp] discards them. Erring that way costs a re-read; erring the other way would skip
    /// a record.
    private static void drain(FoldedPartition data) {
        var advanced = data.appliedThrough.get();

        while (data.appliedAhead.remove(advanced + 1)) {
            advanced++;
        }

        var settled = data.appliedThrough.accumulateAndGet(advanced, Math::max);

        data.appliedAhead.headSet(settled + 1).clear();
    }

    /// The highest offset every record at or below which is applied to `state` — the only offset a
    /// checkpoint may honestly claim. Re-drains first; see [#drain].
    ///
    /// Answers for the fold published RIGHT NOW. A caller that also needs the contents must not read them
    /// separately — see [#checkpointCandidate], which is the only safe pairing.
    long checkpointableThrough(int partition) {
        var data = publishedFold(partition);

        drain(data);

        return committedClaim(partition, data);
    }

    /// A checkpoint may claim only COMMITTED offsets (#2087): a claim above the committed position would pin retention above records a failover
    /// may still replace. The contents are held to the same line by [#encodedThrough] (#3445).
    private long committedClaim(int partition, FoldedPartition data) {
        if (!isCurrent(partition, data)) {
            return -1L;
        }

        return Math.min(data.appliedThrough.get(), substrate.committedOffset(keyspace, partition));
    }

    /// The two halves of a checkpoint, both read from ONE published fold.
    ///
    /// @param throughOffset the offset the checkpoint may claim
    /// @param snapshot      the encoded contents: every record through that offset, and beyond it only records the log has committed
    /// @param generation    the [EntityLogSubstrate#cutGeneration] the fold was built under
    record CheckpointCandidate(long throughOffset, byte[] snapshot, Option<byte[]> lineage, long generation) {}

    /// A checkpoint for `partition` that claims MORE than `notAbove`, or [Option#none] when there is none —
    /// either because the fold has not advanced past `notAbove`, or because this node has nothing to say
    /// about the partition at all: a partition never folded here answers a watermark of `-1`, which
    /// correctly means "no claim", not "checkpointed through offset 0". A caller with no floor passes `-1`.
    ///
    /// The floor is checked BEFORE the contents are copied and encoded (#1269). Checked after, as the
    /// driver's advancement guard alone did, every tick paid a full copy and encode of every folded
    /// partition — owner and replica alike — only to discard it whenever the partition was idle. A fold of a log since created again or
    /// cut is refused there too (#1657): no floor bounds it, and it would be encoded on every tick until a read rebuilds it.
    ///
    /// The offset and the contents come from the SAME [FoldedPartition], and that is the entire reason this
    /// exists beside [#checkpointableThrough] and [#snapshot]. Read as two calls, a rebuild publishing
    /// between them pairs one instance's offset with another instance's contents — and the UNSAFE direction
    /// is reachable, because a rebuild's replay stops at the log head it read when it started while the
    /// outgoing instance keeps advancing on the append path past that head. The pairing then files contents
    /// folded through 100 under a claim of 102, and records 101 and 102 are lost permanently: recovery
    /// resumes at 103, and the checkpoint pins retention above 102 so the log copies become reclaimable.
    /// Capturing the instance once removes that pairing rather than narrowing it.
    ///
    /// Within one instance the skew can only run the safe way: [#drain] settles the watermark first and the
    /// contents are read after, so the snapshot is at or AHEAD of the offset it is filed under. Recovery
    /// handles that direction for a record that STAYS in the log, because replaying a record already present
    /// in the snapshot is idempotent for every op. It does not handle a record a failover REPLACED: replaying
    /// the replacement undoes nothing. So records above the claim that were not committed when applied are
    /// rolled back out of the contents ([#encodedThrough], #3445), and only committed ones may run ahead.
    ///
    /// It also sweeps the per-key offsets the settled watermark now covers — the entries of offsets that
    /// PARKED when applied, which [#forgetCovered] could not drop at the time. Periodic like the re-drain,
    /// so such an entry outlives its coverage by at most one checkpoint interval.
    Option<CheckpointCandidate> checkpointCandidate(int partition, long notAbove) {
        var data = publishedFold(partition);

        drain(data);
        var through = data.appliedThrough.get();

        data.keyApplied.values().removeIf(applied -> applied <= through);
        forgetCommittedImages(partition, data);
        var claim = committedClaim(partition, data);

        return claim < 0L || claim <= notAbove || !isCurrent(partition, data)
               ? Option.none()
               : candidate(partition, data, claim);
    }

    /// The candidate for `claim`: the encoded contents and the lineage of the log record at `claim`, read together. A cut between the two would pair
    /// contents folded from the removed records with the new lineage's identity, so the fold must still be the current one afterwards.
    private Option<CheckpointCandidate> candidate(int partition, FoldedPartition data, long claim) {
        var snapshot = encodedThrough(data, claim);
        var lineage = substrate.lineageAt(keyspace, partition, claim);

        return isCurrent(partition, data)
               ? Option.some(new CheckpointCandidate(claim, snapshot, lineage, data.generation))
               : Option.none();
    }

    /// The final fold of a closed parent, captured from ONE published instance: the contents, the offset they are claimed through
    /// and the lineage of the log record at that offset.
    ///
    /// @param through  the offset the capture claims, equal to the `lastOffset` the caller closed the parent at
    /// @param snapshot the encoded contents, folded through exactly `through`
    /// @param lineage  the identity of the log record at `through` as the substrate answers it, none when the substrate keeps no lineage or cannot read the record (`through` of `-1` included only for a substrate that answers none there; the production substrate answers some)
    record Capture(long through, byte[] snapshot, Option<byte[]> lineage) {}

    /// Why [#capture] answered no capture. Typed so a caller can tell a fold that is not ready from one that moved.
    sealed interface CaptureRefusal extends Cause {
        /// This partition's rebuild has not resolved successfully, so an empty fold cannot be told from an unbuilt one.
        record NotReady(int partition) implements CaptureRefusal {
            @Override
            public String message() {
                return "Entity partition " + partition + " has no successful rebuild; its fold cannot be captured";
            }
        }

        /// The log's head is not the closed parent's last offset: records exist above it, or the caller's offset is above the log.
        record LogEndMismatch(int partition, long head, long lastOffset) implements CaptureRefusal {
            @Override
            public String message() {
                return "Entity partition " + partition + " log head " + head + " is not the closed offset " + lastOffset;
            }
        }

        /// The fold's applied watermark is not exactly the closed offset: below, records are missing; above, records past the close are in it.
        record AppliedMismatch(int partition, long applied, long lastOffset) implements CaptureRefusal {
            @Override
            public String message() {
                return "Entity partition " + partition
                     + " fold applied through " + applied
                     + " is not the closed offset " + lastOffset;
            }
        }

        /// The log has not committed the closed offset, so a failover could still replace records the capture would claim.
        record NotCommitted(int partition, long committed, long lastOffset) implements CaptureRefusal {
            @Override
            public String message() {
                return "Entity partition " + partition
                     + " log committed through " + committed
                     + ", below the closed offset " + lastOffset;
            }
        }

        /// The log was cut since the fold was built, or a cut is in progress.
        record Cut(int partition) implements CaptureRefusal {
            @Override
            public String message() {
                return "Entity partition " + partition
                     + " log was cut since its fold was built; the fold may hold removed records";
            }
        }
    }

    /// One capture of the final fold of a closed parent, answering `lastOffset` as the log's end, or a typed [CaptureRefusal].
    /// It never saves and never offers a checkpoint: the caller decides what to do with the capture.
    ///
    /// It does not drive [#ready] or [#caughtUp]. The partition's rebuild memo must already have resolved successfully: an unbuilt fold
    /// with `lastOffset == -1` would otherwise read as an EMPTY capture, which is honest only after a successful rebuild.
    ///
    /// The published fold is taken ONCE. Before the copy it must be applied through exactly `lastOffset` (equality, never at-or-above:
    /// a fold past the close holds records the parent never closed over), its log head must be exactly `lastOffset`, it must be committed
    /// through `lastOffset` and current; all four are re-read after the copy and any change refuses, so the contents and the lineage belong
    /// to one unchanged fold. It never reads the checkpoint pointer and never goes through [#checkpointCandidate] or [#committedClaim],
    /// which answer a claim, not a capture.
    ///
    /// The invariant the after-check carries: a capture of `lastOffset` is accepted only if, read AFTER the copy, the log head and the applied
    /// watermark both equal `lastOffset`. [#apply] runs only for a record already in the log, so any state write the copy could have seen
    /// (completed, parked out of order, or still in flight before its watermark step) has already moved the head; the head re-read refuses
    /// all three, and no separate check of parked offsets is needed.
    Result<Capture> capture(int partition, long lastOffset) {
        var fold = partitionFold(partition);

        return rebuilt(partition, fold).flatMap(_ -> logEndsAt(partition, lastOffset))
                      .flatMap(_ -> captureOf(partition,
                                              fold.published.get(),
                                              lastOffset));
    }

    private Result<Unit> rebuilt(int partition, PartitionFold fold) {
        var memo = fold.rebuild.get();

        return memo != null && memo.isResolved() && settledResult(memo).isSuccess()
               ? success(unit())
               : new CaptureRefusal.NotReady(partition).result();
    }

    private Result<Unit> logEndsAt(int partition, long lastOffset) {
        var head = substrate.headOffset(keyspace, partition);

        return head == lastOffset
               ? success(unit())
               : new CaptureRefusal.LogEndMismatch(partition, head, lastOffset).result();
    }

    private Result<Capture> captureOf(int partition, FoldedPartition data, long lastOffset) {
        drain(data);

        return stableAt(partition, data, lastOffset).flatMap(_ -> copied(partition, data, lastOffset));
    }

    private Result<Capture> copied(int partition, FoldedPartition data, long lastOffset) {
        var snapshot = encodedFold(data);
        var lineage = substrate.lineageAt(keyspace, partition, lastOffset);

        return stableAt(partition, data, lastOffset).map(_ -> new Capture(lastOffset, snapshot, lineage));
    }

    /// Whether `data` is applied through exactly `lastOffset`, the log head is exactly `lastOffset`, the log is committed through it, and
    /// `data` is current. Run before and after the copy; the after-run reads the head after the copy, so a record whose state write the copy saw refuses.
    private Result<Unit> stableAt(int partition, FoldedPartition data, long lastOffset) {
        var applied = data.appliedThrough.get();

        if (applied != lastOffset) {
            return new CaptureRefusal.AppliedMismatch(partition, applied, lastOffset).result();
        }

        return logEndsAt(partition, lastOffset).flatMap(_ -> committedAndCurrent(partition, data, lastOffset));
    }

    private Result<Unit> committedAndCurrent(int partition, FoldedPartition data, long lastOffset) {
        var committed = substrate.committedOffset(keyspace, partition);

        if (committed < lastOffset) {
            return new CaptureRefusal.NotCommitted(partition, committed, lastOffset).result();
        }

        return isCurrent(partition, data)
               ? success(unit())
               : new CaptureRefusal.Cut(partition).result();
    }

    /// Apply every log record past the watermark, so the fold reflects the log's CURRENT head — records
    /// this node appended AND records replication landed behind its back (#596 review S1).
    ///
    /// Without this, a fold was fed by exactly one thing after its rebuild: the owner's own append path.
    /// A REPLICA's fold was therefore frozen at rebuild time — `BOUNDED_STALE` there served a snapshot,
    /// not a bounded lag — and a replica later PROMOTED kept the frozen view, mutating on top of stale
    /// state and silently dropping every record replicated after its rebuild. Catch-up on access closes
    /// both: staleness becomes replication lag, and a new owner's first operation drains the gap before
    /// it serves or mutates anything.
    ///
    /// One runner per partition; joiners wait and RE-CHECK rather than applying concurrently, because two
    /// interleaved appliers could write one key's older state over its newer one. The skip rules inside
    /// the batch protect the owner's hot path the same way: an offset at or below the watermark, or
    /// parked in `appliedAhead`, was already applied by the append path — re-applying its state could
    /// regress a key the owner has since advanced, so it is only ACCOUNTED, never re-applied.
    ///
    /// The published fold is read ONCE and carried through the whole run, so a rebuild publishing
    /// mid-catch-up cannot leave half the batch on one instance and half on another. Such a run applies
    /// to an instance nobody reads any more, which costs work and loses nothing: the re-check on the next
    /// call sees the new instance's watermark and drains the gap against it.
    Promise<Unit> caughtUp(int partition) {
        var fold = partitionFold(partition);
        var data = fold.published.get();
        var head = substrate.headOffset(keyspace, partition);

        if (data.appliedThrough.get() >= head) {
            return Promise.unitPromise();
        }

        var running = fold.catchUp.get();

        if (running != null) {
            return running.flatMap(_ -> caughtUp(partition));
        }

        var started = Promise.<Unit> promise();
        // Lost the CAS: another runner won — and may ALREADY have completed and nulled the slot, so
        // re-reading it here can NPE (#701). Re-entering re-checks the watermark (the winner may have
        // finished the work outright) and re-reads the slot under the same guards as any fresh call.
        if (!fold.catchUp.compareAndSet(null, started)) {
            return caughtUp(partition);
        }
        // A synchronous throw out of runCatchUp would otherwise escape BETWEEN the won CAS and the
        // onResult attach, leaving the slot holding a promise nothing will ever resolve — every
        // later caller then waits on it forever (#701's liveness sibling: same window, hang instead
        // of NPE). Lifting converts the throw into a resolved failure through the same completion.
        Result.lift(() -> runCatchUp(partition, fold, data, head))
              .onSuccess(run -> run.onResult(result -> completeCatchUp(fold, started, result)))
              .onFailure(cause -> completeCatchUp(fold,
                                                  started,
                                                  cause.result()));

        return started;
    }

    private static void completeCatchUp(PartitionFold fold, Promise<Unit> started, Result<Unit> result) {
        fold.catchUp.set(null);
        started.resolve(result);
    }

    /// A fold whose watermark has fallen behind what the log still RETAINS cannot be caught up record by
    /// record — the missing records are gone from here, and only the (necessarily newer) checkpoint can
    /// bridge them. Clearing the rebuild memo makes the next access re-run the full rebuild; the failure
    /// returned here is transient, exactly like [EntityLogError.FoldInProgress].
    ///
    /// Clearing the memo on a LIVE partition is safe only because the rebuild it re-arms builds a fresh
    /// fold and publishes it whole; see [PartitionFold].
    private Promise<Unit> runCatchUp(int partition, PartitionFold fold, FoldedPartition data, long head) {
        var from = data.appliedThrough.get() + 1;

        if (from > head) {
            return Promise.unitPromise();
        }

        if (substrate.earliestRetainedOffset(keyspace, partition) > from) {
            fold.rebuild.set(null);

            return new EntityLogError.FoldInProgress(keyspace, partition).promise();
        }

        return chaseBatches(partition, from, head, (at, records) -> catchUpStep(partition, data, at, records));
    }

    /// One catch-up batch, answering the next offset to read. An empty read below the head is a replication gap still
    /// in flight, not corruption — transient, unlike the rebuild replay's refusal, because a replica's ring fills as
    /// replication lands.
    private Result<Long> catchUpStep(int partition, FoldedPartition data, long from, List<byte[]> records) {
        if (records.isEmpty()) {
            return new EntityLogError.FoldInProgress(keyspace, partition).result();
        }

        var offset = from;

        for (var raw : records) {
            var applyAt = offset;
            var applied = EntityLogRecord.decode(raw).flatMap(record -> applyCaughtUp(partition, data, record, applyAt).onSuccess(_ -> notePending(partition,
                                                                                                                                                   data,
                                                                                                                                                   record.key(),
                                                                                                                                                   applyAt)));

            if (applied instanceof Result.Failure<Unit>(var cause)) {
                return new EntityLogError.FoldFailed(keyspace, partition, cause).result();
            }

            offset++;
        }

        return success(offset);
    }

    /// Apply-or-account: state is written ONLY for an offset the append path has not already applied.
    /// `remove` on the parked set is atomic, so exactly one side ever accounts an offset; either way the
    /// watermark advances monotonically via max. Timer records are subject to the SAME skip — re-applying
    /// a schedule the append path already applied would be harmless, but re-applying one the owner has
    /// since cancelled would resurrect a consumed timer.
    ///
    /// The write deliberately does NOT go through the append path's per-key guard, [#applyInKeyOrder].
    /// That guard skips an offset once the key holds a newer one, which is sound only if the older apply
    /// succeeded. When it failed (#701) — an unapplicable record at `N`, then a successful append of `N+1`
    /// for the same key — the guard would account `N` as superseded, and the watermark and checkpoint
    /// would step over a committed record nothing applied. Here that record is replayed and its failure
    /// refuses the gate. Catch-up needs no per-key check of its own: it applies in log order from the
    /// watermark and accounts each offset as it goes, and that watermark is what the append-path guard
    /// re-checks, so a late append-path apply cannot land over what catch-up wrote.
    private Result<Unit> applyCaughtUp(int partition, FoldedPartition data, EntityLogRecord record, long offset) {
        return offset > data.appliedThrough.get() && !data.appliedAhead.remove(offset)
               ? applyTracked(partition, data, record, offset).onSuccess(_ -> account(data, offset))
               : success(account(data, offset));
    }

    private static Unit account(FoldedPartition data, long offset) {
        data.appliedThrough.accumulateAndGet(offset, Math::max);

        return unit();
    }

    /// The encoded fold of `partition` as applied, uncommitted records included. A caller writing a checkpoint
    /// wants [#checkpointCandidate] instead, which reads both halves from one instance and leaves those out.
    byte[] snapshot(int partition) {
        return encodedFold(publishedFold(partition));
    }

    private static byte[] encodedFold(FoldedPartition data) {
        return EntityFoldSnapshot.encode(Map.copyOf(data.state), timersSnapshot(data));
    }

    /// The encoded contents for a checkpoint claiming `claim` (#3445): the fold with every record above the claim that was uncommitted when applied
    /// rolled back, newest first, so each key ends as it was before its OLDEST such record. The copy is taken before the images are read; see
    /// [#applyTracked] for why that order is what makes it safe beside a concurrent apply. The live fold is not touched.
    private static byte[] encodedThrough(FoldedPartition data, long claim) {
        var state = new HashMap<>(data.state);
        var timers = new HashMap<>(timersSnapshot(data));

        data.beforeImages.tailMap(claim, false)
                         .descendingMap()
                         .values()
                         .forEach(image -> image.restoreInto(state, timers));

        return EntityFoldSnapshot.encode(state, timers);
    }

    /// Keys whose timers have all fired or been cancelled keep an empty inner map (see [FoldedPartition]);
    /// they are dropped here so a checkpoint stays proportional to timers that actually exist.
    private static Map<String, Map<String, PendingTimer>> timersSnapshot(FoldedPartition data) {
        return data.timers.entrySet()
                          .stream()
                          .filter(entry -> !entry.getValue()
                                                 .isEmpty())
                          .collect(Collectors.toMap(Map.Entry::getKey,
                                                    entry -> Map.copyOf(entry.getValue())));
    }

    private PartitionFold partitionFold(int partition) {
        return partitions.computeIfAbsent(partition,
                                          _ -> new PartitionFold(substrate.cutGeneration(keyspace, partition)));
    }

    private FoldedPartition publishedFold(int partition) {
        return partitionFold(partition).published.get();
    }

    /// Load the checkpoint, prove the log between it and the head is readable HERE, then replay it — all
    /// into a fold NOTHING is reading, which is published only once the replay has succeeded.
    private Promise<Unit> rebuild(int partition, PartitionFold fold) {
        if (!substrate.holdsPartition(keyspace, partition)) {
            return new EntityLogError.PartitionNotHeld(keyspace, partition).promise();
        }

        if (!substrate.localLogComplete(keyspace, partition)) {
            return new EntityLogError.FoldInProgress(keyspace, partition).promise();
        }

        var building = new FoldedPartition(substrate.cutGeneration(keyspace, partition));

        return usableCheckpoint(partition).flatMap(checkpoint -> restoreThenReplay(partition, building, checkpoint))
                               .flatMap(_ -> publishUnlessCut(partition, fold, building));
    }

    /// The checkpoint to seed from, validated HERE, at its point of use (#1533): a checkpoint pointer is
    /// cluster state and comes back with a KV backup restore, while the log it points into is this node's
    /// and may not have survived. A pointer whose block cannot be read or decoded, or whose `throughOffset`
    /// lies beyond this node's complete local log head (the log restarted), is ignored and the partition
    /// folds from its log instead.
    ///
    /// Ignoring it is safe (forward recovery, not a silent loss): [#replayFrom]'s gap check still refuses
    /// to fold when the log below the head is not all readable here, so a skipped checkpoint can cost a
    /// longer replay or a refused fold — never state missing committed records.
    private Promise<Option<SeedCheckpoint>> usableCheckpoint(int partition) {
        return substrate.loadCheckpointOutcome(keyspace, partition)
                        .map(outcome -> seedFrom(partition, outcome))
                        .recover(cause -> unreadableCheckpoint(partition, cause));
    }

    /// #3303 A0b: the typed answer of the substrate. An `Unreadable` checkpoint (a committed pointer whose block is lost, failed to fetch
    /// or cannot be decoded) folds from the log exactly as an absent one does (forward recovery; [#replayFrom]'s gap check still
    /// refuses a fold that would miss committed records); the difference is that it is named in the log, not silent.
    private Option<SeedCheckpoint> seedFrom(int partition, EntityLogSubstrate.CheckpointLoad outcome) {
        return switch (outcome) {
            case EntityLogSubstrate.CheckpointLoad.Loaded(var checkpoint) -> seedable(partition, checkpoint);
            case EntityLogSubstrate.CheckpointLoad.Absent() -> Option.none();
            case EntityLogSubstrate.CheckpointLoad.Unreadable(var cause, var blockIdHex) -> unreadableBlock(partition,
                                                                                                            cause,
                                                                                                            blockIdHex);
        };
    }

    private Option<SeedCheckpoint> unreadableBlock(int partition,
                                                   EntityLogSubstrate.UnreadableCause cause,
                                                   String blockIdHex) {
        LOG.warn("Entity keyspace '{}' partition {}: the checkpoint block {} is unreadable ({}); ignoring the checkpoint and folding"
                + " from the log",
                 keyspace,
                 partition,
                 blockIdHex,
                 cause);

        return Option.none();
    }

    /// #2087 B4-cut: a checkpoint is usable only over the lineage it was taken over. It records the identity of the log records ending at its
    /// claim ([EntityLogSubstrate#lineageAt]); [EntityLogSubstrate#lineageHolds] compares this node's copy with it.
    ///   - No lineage recorded, on a substrate that records one: the checkpoint was written by code that did not, so it cannot be told from one
    ///     taken over a lineage a cut has since removed. It is discarded and the fold is rebuilt from the log (a rebuild costs time, never state).
    ///   - Recorded: the substrate decides. A claim at or below the sealed floor is accepted without validation, because a cut is refused at or
    ///     below that floor (`requireAboveSealedFloor`), so the region cannot have been cut. Anywhere above it the copy validates over whatever
    ///     records of the window it still holds, the claim record included, and a copy that cannot vouch for the owner epoch (it keeps no epoch
    ///     history) or holds no such record discards the checkpoint: the digest alone can false-match there.
    private boolean lineageHolds(int partition, EntityLogSubstrate.EntityCheckpoint checkpoint) {
        return ! substrate.recordsLineage() || checkpoint.lineage()
                                                         .map(recorded -> substrate.lineageHolds(keyspace,
                                                                                                 partition,
                                                                                                 checkpoint.throughOffset(),
                                                                                                 recorded))
                                                         .or(false);
    }

    private Option<SeedCheckpoint> seedable(int partition, EntityLogSubstrate.EntityCheckpoint checkpoint) {
        var head = substrate.headOffset(keyspace, partition);

        if (checkpoint.throughOffset() > head) {
            LOG.warn("Entity keyspace '{}' partition {}: the checkpoint claims offset {} but this node's complete log"
                    + " ends at {} (the log restarted); ignoring the checkpoint and folding from the log",
                     keyspace,
                     partition,
                     checkpoint.throughOffset(),
                     head);

            return Option.none();
        }

        if (!lineageHolds(partition, checkpoint)) {
            LOG.warn("Entity keyspace '{}' partition {}: the checkpoint at offset {} was taken over a different lineage than the record this"
                    + " node's log holds there (the log was cut and grew again); ignoring the checkpoint and folding from the log",
                     keyspace,
                     partition,
                     checkpoint.throughOffset());

            return Option.none();
        }

        return EntityFoldSnapshot.decode(checkpoint.snapshot())
                                 .map(snapshot -> new SeedCheckpoint(checkpoint.throughOffset(),
                                                                     snapshot))
                                 .onFailure(cause -> LOG.warn("Entity keyspace '{}' partition {}: the checkpoint at offset {}"
                                                             + " cannot be decoded ({}); ignoring it and folding from the log",
                                                              keyspace,
                                                              partition,
                                                              checkpoint.throughOffset(),
                                                              cause.message()))
                                 .option();
    }

    private Option<SeedCheckpoint> unreadableCheckpoint(int partition, Cause cause) {
        LOG.warn("Entity keyspace '{}' partition {}: the checkpoint cannot be read ({}); ignoring it and folding from"
                + " the log",
                 keyspace,
                 partition,
                 cause.message());

        return Option.none();
    }

    /// A checkpoint that passed [#usableCheckpoint]: decoded, and within this node's log.
    private record SeedCheckpoint(long throughOffset, EntityFoldSnapshot.FoldedState snapshot) {}

    /// The single reference write that makes a rebuilt fold visible. Everything before it ran on an
    /// instance no reader could reach, so there is no window in which a partition serves a fold that is
    /// seeded but not yet replayed.
    ///
    /// Last writer wins, and the published fold's coverage may therefore go BACKWARDS: a rebuild replays
    /// only to the head it read when it started, while the outgoing instance keeps advancing on the append
    /// path, and two rebuilds racing (both [#runCatchUp] and [#completeRebuild] clear the memo with a plain
    /// `set`) can land out of order.
    ///
    /// For READS that costs staleness and nothing else — every operation passes [#caughtUp] after
    /// [#ready], which drains the new instance to the log head before it serves anything.
    ///
    /// For CHECKPOINTS it would cost more than staleness, and the guard is not here. A regressed fold
    /// files an honest but LOWER claim, and the substrate publishes checkpoint pointers with a blind put,
    /// so that lower pointer would replace a higher one whose retention floor had already let the log
    /// below it be reclaimed — leaving the records in between nowhere. [EntityCheckpointDriver] therefore
    /// refuses to write a checkpoint that does not advance the last one it wrote. The pairing half is
    /// here, in [#checkpointCandidate]; the monotonicity half is there, because only the writer knows what
    /// it last published.
    /// A fold built while the log was being cut would publish records the cut removed: it is discarded and the rebuild retried.
    private Promise<Unit> publishUnlessCut(int partition, PartitionFold fold, FoldedPartition built) {
        return isCurrent(partition, built)
               ? Promise.success(publish(fold, built))
               : new EntityLogError.FoldInProgress(keyspace, partition).promise();
    }

    private static Unit publish(PartitionFold fold, FoldedPartition built) {
        fold.published.set(built);

        return unit();
    }

    private Promise<Unit> restoreThenReplay(int partition,
                                            FoldedPartition building,
                                            Option<SeedCheckpoint> checkpoint) {
        checkpoint.onPresent(c -> seed(building, c.snapshot(), c.throughOffset()));

        return replayFrom(partition,
                          building,
                          checkpoint.map(c -> c.throughOffset() + 1).or(0L));
    }

    /// State AND timers are seeded together, because the checkpoint recorded them together. Seeding only
    /// the state would leave a recovering node with a fold whose keys are current and whose timer wheel is
    /// empty — every timer scheduled before the checkpoint silently dropped, on the one node that took
    /// over, with nothing downstream able to tell.
    ///
    /// `building` is a fold no reader can reach and no append path can touch, so there is nothing to clear
    /// and nothing to race: seeding is a plain fill of an empty instance. That is what makes it atomic
    /// against the append path — not ordering inside this method, but the fact that the instance is
    /// unpublished until [#publish].
    private static Unit seed(FoldedPartition building, EntityFoldSnapshot.FoldedState snapshot, long throughOffset) {
        building.state.putAll(snapshot.state());
        snapshot.timers().forEach((key, timers) -> building.timers.put(key, new ConcurrentHashMap<>(timers)));
        building.appliedThrough.set(throughOffset);

        return unit();
    }

    /// Replay `[from, head]`, refusing when this node cannot see all of it.
    ///
    /// The gap check is the safety core. `from` is where the checkpoint left off; `earliestRetained` is
    /// the oldest offset still readable here. If the second is greater than the first, the records
    /// between them are on no node this one can reach — the previous owner's WAL and sealed segments are
    /// node-local, and a replica's copy lives only in its ring. Folding anyway would produce state
    /// missing committed mutations, and every later read would look perfectly healthy.
    private Promise<Unit> replayFrom(int partition, FoldedPartition building, long from) {
        var head = substrate.headOffset(keyspace, partition);

        if (head < from) {
            return Promise.unitPromise();
        }

        var earliestRetained = substrate.earliestRetainedOffset(keyspace, partition);

        if (earliestRetained > from) {
            return new EntityLogError.FoldFailed(keyspace, partition, gapCause(from, earliestRetained)).promise();
        }

        return chaseBatches(partition, from, head, (at, records) -> replayStep(partition, building, at, head, records));
    }

    private static Cause gapCause(long from, long earliestRetained) {
        return new EntityLogError.MalformedRecord("checkpoint resumes at " + from
                                                 + " but the earliest readable offset here is " + earliestRetained
                                                 + " — the records in between are on no reachable node, so the"
                                                 + " partition cannot be rebuilt without losing committed writes");
    }

    /// One replay batch: applies `records` (read from `from`) in order and answers the next offset to read. An empty
    /// read below the head means the log stopped being readable mid-replay and refuses ([#truncatedCause]).
    private Result<Long> replayStep(int partition,
                                    FoldedPartition building,
                                    long from,
                                    long head,
                                    List<byte[]> records) {
        if (records.isEmpty()) {
            return truncatedCause(partition, from, head).result();
        }

        var offset = from;

        for (var raw : records) {
            var applyAt = offset;
            var applied = EntityLogRecord.decode(raw).flatMap(record -> applyReplayed(partition,
                                                                                      building,
                                                                                      record,
                                                                                      applyAt).onSuccess(_ -> notePending(partition,
                                                                                                                          building,
                                                                                                                          record.key(),
                                                                                                                          applyAt)));

            if (applied instanceof Result.Failure<Unit>(var cause)) {
                return new EntityLogError.FoldFailed(keyspace, partition, cause).result();
            }

            offset++;
        }

        return success(offset);
    }

    /// How one read batch advances a chase: applies the records read from `from`, answers the next offset to read,
    /// or the cause that ends the chase.
    @FunctionalInterface
    private interface BatchStep {
        Result<Long> apply(long from, List<byte[]> records);
    }

    /// Reads `[from, head]` in batches of [#REPLAY_BATCH] and applies each through `step`, as a LOOP rather than a
    /// batch-to-batch continuation (#1395, sibling of #1392). A read that is already settled when it returns (a
    /// memory-tier substrate answers synchronously) used to run its continuation inline, so a chase over k batches
    /// nested k frame groups on the calling thread, about 7 frames per batch: bounded in practice only because
    /// batches are large, while the bound is really the batch count, which grows with history length and shrinks
    /// with batch size. Here a settled read is consumed in place and the loop moves on; only a read still pending
    /// suspends the loop, which resumes on the thread that settles it. Stack depth no longer depends on the batch
    /// count — the same property `SegmentReader.readSegments` got in #1392 and the sealer's drain in #1234.
    /// Callers guarantee `from <= head`.
    private Promise<Unit> chaseBatches(int partition, long from, long head, BatchStep step) {
        var output = Promise.<Unit> promise();

        chase(partition, from, head, step, output);

        return output;
    }

    @Contract
    private void chase(int partition, long from, long head, BatchStep step, Promise<Unit> output) {
        var offset = from;

        while (offset <= head) {
            var at = offset;
            var read = containedRead(partition, at);

            if (!read.isResolved()) {
                read.onResult(result -> resumeChase(result, partition, at, head, step, output));

                return;
            }

            switch (applyBatch(settledResult(read), at, step)) {
                case Result.Failure<Long>(var cause) -> {
                    output.fail(cause);

                    return;
                }
                case Result.Success<Long>(var next) -> offset = next;
            }
        }

        output.succeed(unit());
    }

    /// Continues the chase after a read that settled off-thread; a failed read or step ends it.
    @Contract
    private void resumeChase(Result<List<byte[]>> result,
                             int partition,
                             long at,
                             long head,
                             BatchStep step,
                             Promise<Unit> output) {
        switch (applyBatch(result, at, step)) {
            case Result.Failure<Long>(var cause) -> output.fail(cause);
            case Result.Success<Long>(var next) -> chase(partition, next, head, step, output);
        }
    }

    /// A step that THROWS is a failed step, so the chase ends exactly once on both the inline and the resumed path;
    /// on the resumed path a throw would otherwise be lost in `onResult`'s catch and leave the chase never settled.
    private static Result<Long> applyBatch(Result<List<byte[]>> read, long at, BatchStep step) {
        return read.flatMap(records -> Result.lift(() -> step.apply(at, records)).flatMap(next -> next));
    }

    /// A substrate that THROWS instead of returning a promise is a failed read, for the same reason.
    private Promise<List<byte[]>> containedRead(int partition, long from) {
        return Result.lift(() -> substrate.read(keyspace, partition, from, REPLAY_BATCH)).fold(Cause::promise,
                                                                                               read -> read);
    }

    /// The result of a promise the caller has checked is resolved: `Promise.onResult` runs its consumer inline on a
    /// settled promise, so the holder is filled before this returns. Not `await()`: that is the blocking join, and
    /// this loop never blocks.
    private static <T> Result<T> settledResult(Promise<T> resolved) {
        var holder = new AtomicReference<Result<T>>();

        resolved.onResult(holder::set);

        return holder.get();
    }

    /// Replay applies records strictly in offset order, so the watermark moves with them directly — the
    /// out-of-order parking that [#advanceApplied] handles cannot arise here. The watermark advances only
    /// on a SUCCESSFUL apply, so a payload this build cannot parse fails the fold at the offset it was
    /// met rather than being counted as folded.
    private Result<Unit> applyReplayed(int partition, FoldedPartition building, EntityLogRecord record, long offset) {
        return applyTracked(partition, building, record, offset).onSuccess(_ -> building.appliedThrough.set(offset));
    }

    /// A read that returns nothing while offsets below `head` are still outstanding means the log stopped
    /// being readable mid-replay — retention moving underneath us, or a partition released to another
    /// node. Refusing is the only safe answer: the alternative is a partition that serves state missing
    /// everything from here on.
    private Cause truncatedCause(int partition, long from, long head) {
        return new EntityLogError.FoldFailed(keyspace,
                                             partition,
                                             new EntityLogError.MalformedRecord("log ended at offset " + from
                                                                               + " while replaying toward head " + head));
    }
}
