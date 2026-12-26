// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.aether.stream.storage.PartitionStorageError.RecordCountTooLarge;
import org.pragmatica.aether.stream.storage.LogMark.CatchUpUnfinished;
import org.pragmatica.aether.stream.storage.LogMark.Unrecognized;
import org.pragmatica.aether.stream.storage.PartitionAnchor.IndexOnly;
import org.pragmatica.aether.stream.storage.PartitionAnchor.Restarting;
import org.pragmatica.aether.stream.storage.PartitionAnchor.Settled;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.Verify;
import org.pragmatica.storage.Anchor;
import org.pragmatica.storage.AnchorName;
import org.pragmatica.storage.AppendLog;
import org.pragmatica.storage.AppendLog.EpochKey;
import org.pragmatica.storage.AppendLog.WalError.CutRaced;
import org.pragmatica.storage.AppendLog.WalError.LogDamaged;
import org.pragmatica.storage.AppendLog.WalRecord;
import org.pragmatica.storage.StorageInstance;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.aether.stream.storage.LogMark.CatchUpUnfinished.catchUpUnfinished;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.Closed.closed;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.CursorExpired.cursorExpired;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.CutBelowSealed.cutBelowSealed;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.CutPending.cutPending;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.LIMIT_NOT_POSITIVE;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.OFFSET_BELOW_ZERO;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.LogUnreadable.logUnreadable;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.MarkUnrecognized.markUnrecognized;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.NothingToSeal.nothingToSeal;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.RecordExceedsBlock.recordExceedsBlock;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.RecordUnattributed.recordUnattributed;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.RestartUnfinished.restartUnfinished;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.SealAboveCommitted.sealAboveCommitted;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.SealRangeIncomplete.sealRangeIncomplete;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.SealedBlockMissing.sealedBlockMissing;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.SyncOvertakenByCut.syncOvertakenByCut;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.TailGap.tailGap;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// [PartitionStorage] over one `streams` storage instance (streams spec 4.1, 4.2): the live tail is the partition's
/// append log, a sealed range is one immutable block, and the ordered block list lives in one durable anchor.
///
/// Edges. Every offset in [LogBounds] is an EXCLUSIVE edge, "the first offset not in": `lowOffset` is the lowest readable
/// offset, `sealedOffset` the first unsealed one, `durableOffset` the first one not known durable, `highOffset` the next one
/// to be appended, so an empty log reads `(0, 0, 0, 0)`. This is a marked choice, not the spec's: P1 left the edges open.
///
/// Order is the guarantee, one enforcer each:
/// - A seal never loses the only copy ([#seal]): the block is durable (`StorageInstance#seal`), then the anchor naming it is
///   durable, then, and only then, the log is truncated. All three are one Promise chain.
/// - The anchor never names a deleted block ([#reclaimBefore]): the anchor without the dropped blocks is durable before any
///   `deleteRef`. The in-memory mirror is published between the two, so a reader below the new low offset is refused and
///   never reaches a block about to be deleted.
/// - No silent skip ([#read]): an answer is one run of offsets from `fromOffset`. An offset below `lowOffset` fails with
///   [PartitionStorageError.CursorExpired] (N-11). A read that a seal, compaction or reclaim overtook starts again from the live
///   extent, if the compaction (a seal's included) ended before the scan of the log tail; one that overlaps the scan is
///   `CutRaced` (below). A record missing from an extent that did not move on is damage, a typed failure. A read is empty only
///   at the log's end.
/// - An open does not search the log ([#open]): damage in the middle of it is noticed at the first read of it, and until then
///   the copy counts by its end ([#bounds]).
///
/// Seals, reclaims, cuts and restarts run one at a time ([#exclusive]): seals and reclaims share ONE anchor, and a cut inside a seal would
/// remove records the seal is about to name. An append is refused while a cut waits or runs ([PartitionStorageError.CutPending]).
/// An anchor version whose write failed may be
/// visible on some tier ("treat the version of a failed put as possibly visible"), so it is burned: the next write goes to a
/// higher version and never rewrites the burned one with another value.
///
/// Reads of the log tail surface a concurrent suffix cut, or a compaction that overlaps the scan, as the log's `CutRaced`
/// failure; the caller retries.
/// A failed [#appendBatch] leaves the records it had already written in the log (written, never synced or acknowledged):
/// the log's failures are fail-stops or refusals of the owner's own order, which end the owner's term.
public final class AhsePartitionStorage implements PartitionStorage {
    private static final Logger LOG = LoggerFactory.getLogger(AhsePartitionStorage.class);
    /// The sparse mini-index stride of the blocks this storage writes `[provisional: tuned with the block size by #3947]`.
    static final int MINI_INDEX_STRIDE = 64;

    private final StorageInstance storage;
    private final StreamUid streamUid;
    private final int partition;
    private final AnchorName anchorName;
    private final AtomicReference<LiveLog> live;

    private final AtomicReference<Promise<Unit>> tail = new AtomicReference<>(Promise.success(Unit.unit()));

    private final Object appendLock = new Object();
    private final AtomicInteger pendingCuts = new AtomicInteger();  // cuts called and not over yet: no append is accepted meanwhile
    private long lastWriteSeq;  // guarded by appendLock
    private volatile long cutSeq = -1;  // the last write sequence when a cut last removed records: no sync through it is confirmed
    private volatile boolean closed;  // set before the log is closed
    private final Object reopenLock = new Object();
    private Option<AppendLog> reopened = Option.none();  // guarded by reopenLock: the log the last restart opened, live only once it is over
    private volatile Supplier<Result<Unit>> tailWindowProbe = Result::unitResult;  // test seam: runs between a read's look at the extent and its scan of the log tail
    private volatile Supplier<Result<Unit>> epochWindowProbe = Result::unitResult;  // test seam: runs between a scan of the log and the look at its records' epochs

    private AhsePartitionStorage(StorageInstance storage,
                                 StreamUid streamUid,
                                 int partition,
                                 AnchorName anchorName,
                                 AtomicReference<LiveLog> live) {
        this.storage = storage;
        this.streamUid = streamUid;
        this.partition = partition;
        this.anchorName = anchorName;
        this.live = live;
    }

    /// Opens partition `partition` of stream `streamUid` on `storage`: its log, and its anchor block index as the surviving
    /// volumes hold it. Fails, closing the log, when the log's owner-epoch history holds a key this storage did not write or
    /// when the anchor is unreadable.
    static Promise<AhsePartitionStorage> open(StorageInstance storage, StreamUid streamUid, int partition) {
        return Result.all(StreamNames.logName(streamUid, partition).flatMap(storage::openLog),
                          StreamNames.anchorName(streamUid, partition))
                     .map((log, anchorName) -> Opened.opened(streamUid, partition, log, anchorName))
                     .async()
                     .flatMap(opened -> recovered(storage, opened));
    }

    // ---- append
    @Override
    public Result<AppendResult> append(OwnerEpoch epoch, long timestampMs, byte[] payload) {
        return OwnerEpochKeys.keyOf(epoch).flatMap(key -> appendOne(key, timestampMs, payload));
    }

    @Override
    public Result<List<AppendResult>> appendBatch(OwnerEpoch epoch, List<RawRecord> records) {
        return OwnerEpochKeys.keyOf(epoch).flatMap(key -> appendAll(key, records));
    }

    @Override
    public Promise<Long> sync(long writeSeq) {
        var current = live.get();

        return current.log()
                      .commit(writeSeq - current.seqBase())
                      .flatMap(_ -> confirmed(writeSeq).async());
    }

    /// Looked at after the commit: a cut sets `cutSeq` before it touches the log, so a commit that resolved against the shortened
    /// log sees it. A record that survived the cut is refused too; `bounds()` tells what is durable.
    private Result<Long> confirmed(long writeSeq) {
        var overtakenThrough = cutSeq;

        return writeSeq > overtakenThrough
               ? Result.success(writeSeq)
               : syncOvertakenByCut(writeSeq, overtakenThrough).result();
    }

    @Override
    public Promise<Long> truncateFrom(long fromOffset) {
        return Verify.ensure(fromOffset, Verify.Is::nonNegative, OFFSET_BELOW_ZERO)
                     .async()
                     .flatMap(this::cutInTurn);
    }

    /// Appends are refused from this call until the cut is over, whatever its outcome: the count drops before the caller sees it.
    private Promise<Long> cutInTurn(long fromOffset) {
        pendingCuts.incrementAndGet();

        return exclusive(() -> whenReady(current -> cutFrom(current.extent(), fromOffset))).withResult(_ -> pendingCuts.decrementAndGet());
    }

    private Promise<Long> cutFrom(SealedExtent current, long fromOffset) {
        return aboveSealed(current, fromOffset).async()
                          .flatMap(_ -> withoutBurnedAnchor(current))
                          .flatMap(_ -> cut(fromOffset).async());
    }

    /// An anchor whose write failed may be visible and name a block over the records this cut removes: a restart would serve that
    /// block in place of the records appended after the cut. So the current index is written above it before anything is cut.
    private Promise<SealedExtent> withoutBurnedAnchor(SealedExtent current) {
        return current.isBurned()
               ? writeAnchor(current, current.index(), current.lowFloor())
               : Promise.success(current);
    }

    long anchorVersion() {
        return live.get()
                   .extent()
                   .anchorVersion();
    }

    @Override
    public LogBounds bounds() {
        LiveLog seen;
        long generation;
        LogBounds snapshot;
        // A loop, not a retry by recursion: a cut or compaction holds the generation odd for as long as it takes (C-A2B-FENCE), and
        // the stack depth must not depend on that.
        do {
            seen = live.get();
            generation = seen.generation();
            snapshot = snapshot(seen, generation);
        } while (!settled(seen, generation));

        return snapshot;
    }

    private boolean settled(LiveLog seen, long generation) {
        return generation % 2 == 0
               && live.get() == seen
               && seen.generation() == generation;
    }

    @Contract
    @Override
    public void close() {
        closed = true;
        synchronized (reopenLock) {
            live.get().log().close();
            reopened.onPresent(AppendLog::close);
        }
    }

    // ---- read
    @Override
    public Promise<ReadSlice> read(long fromOffset, int maxRecords, int maxBytes) {
        return Result.all(Verify.ensure(fromOffset, Verify.Is::nonNegative, OFFSET_BELOW_ZERO),
                          Verify.ensure(maxRecords, Verify.Is::positive, LIMIT_NOT_POSITIVE),
                          Verify.ensure(maxBytes, Verify.Is::positive, LIMIT_NOT_POSITIVE))
                     .map(Limits::limits)
                     .async()
                     .flatMap(limits -> readFrom(live.get(),
                                                 limits));
    }

    private Promise<ReadSlice> readFrom(LiveLog seen, Limits limits) {
        return seen.restarting()
               ? unfinishedRestart().promise()
               : readLive(seen, limits);
    }

    private Promise<ReadSlice> readLive(LiveLog seen, Limits limits) {
        var lowOffset = seen.extent().lowOffset();

        return limits.fromOffset() < lowOffset
               ? cursorExpired(limits.fromOffset(), lowOffset).promise()
               : candidates(seen, limits).fold(this::unlessClosed)
                           .flatMap(found -> answered(seen, limits, found));
    }

    private Promise<List<StoredRecord>> candidates(LiveLog seen, Limits limits) {
        return limits.fromOffset() <= seen.extent()
                                          .sealedEnd()
               ? sealedRecords(seen.extent(), limits)
               : Promise.promise(() -> tailRecords(seen, limits));
    }

    private Result<List<StoredRecord>> tailRecords(LiveLog seen, Limits limits) {
        return tailWindowProbe.get()
                              .flatMap(_ -> uncut(seen,
                                                  () -> tailPage(seen.log(),
                                                                 limits)));
    }

    private Result<List<StoredRecord>> tailPage(AppendLog log, Limits limits) {
        return log.readIndexed(limits.fromOffset(),
                               limits.maxRecords())
                  .mapError(cause -> readFailure(limits.fromOffset(),
                                                 cause))
                  .flatMap(page -> storedRecords(log,
                                                 page.records()));
    }

    /// Damage is named by what the caller asked for; every other failure of the log is answered as it is.
    private Cause readFailure(long fromOffset, Cause cause) {
        return cause instanceof LogDamaged
               ? logUnreadable(StreamNames.uidText(streamUid), partition, fromOffset, cause)
               : cause;
    }

    /// The records `scan` answers, their epochs included, are of one state of `seen`'s log: a cut or compaction between the scan and
    /// the look at the epochs would pair a removed record with the epoch of its successor. A restart empties the same file and later
    /// appends to it, but only after `live` says so, so a scan that met either finds another `live` here.
    private Result<List<StoredRecord>> uncut(LiveLog seen, Supplier<Result<List<StoredRecord>>> scan) {
        var before = seen.generation();
        var scanned = scan.get();
        var now = live.get();

        return now.generation() == before && now.log() == seen.log() && !now.restarting()
               ? scanned
               : new CutRaced(before, now.generation()).result();
    }

    @Contract
    void tailWindowProbe(Supplier<Result<Unit>> probe) {
        tailWindowProbe = probe;
    }

    @Contract
    void epochWindowProbe(Supplier<Result<Unit>> probe) {
        epochWindowProbe = probe;
    }

    /// The records of the block that holds `fromOffset`, from there on; none when the index or the storage has no such block.
    private Promise<List<StoredRecord>> sealedRecords(SealedExtent seen, Limits limits) {
        return seen.index()
                   .blockFor(limits.fromOffset())
                   .fold(() -> Promise.success(List.of()),
                         entry -> storage.get(entry.blockId())
                                         .flatMap(found -> blockRecords(found, limits)));
    }

    private static Promise<List<StoredRecord>> blockRecords(Option<byte[]> found, Limits limits) {
        return found.fold(() -> Result.success(List.<StoredRecord> of()),
                          bytes -> decodedRecords(bytes, limits))
                    .async();
    }

    private static Result<List<StoredRecord>> decodedRecords(byte[] bytes, Limits limits) {
        return StreamBlockCodec.decode(bytes).map(block -> recordsFrom(block, limits));
    }

    private static List<StoredRecord> recordsFrom(StreamBlock block, Limits limits) {
        return block.records()
                    .stream()
                    .filter(record -> record.offset() >= limits.fromOffset())
                    .toList();
    }

    /// The one check of every answer, sealed or tail: a run that starts at `fromOffset` is served, also when a reclaim has
    /// dropped its block since; without one, the live extent decides.
    private Promise<ReadSlice> answered(LiveLog seen, Limits limits, List<StoredRecord> found) {
        var run = found.subList(0, countWithin(found, limits));

        return run.isEmpty()
               ? withoutRun(seen, live.get(), limits, found)
               : ReadSlice.readSlice(limits.fromOffset(),
                                     run,
                                     run.getLast().offset() + 1)
                          .async();
    }

    /// Each repeat needs a log or extent that moved on, so a read never loops on damage. `now` is read after the scan or the `get`, and
    /// the extent is published before a compaction or a delete starts, so what either removed is visible in `now`.
    private Promise<ReadSlice> withoutRun(LiveLog seen, LiveLog now, Limits limits, List<StoredRecord> found) {
        return now.movedOnFrom(seen)
               ? readFrom(now, limits)
               : unmoved(seen.extent(), limits, found).async();
    }

    private static Result<ReadSlice> unmoved(SealedExtent seen, Limits limits, List<StoredRecord> found) {
        return limits.fromOffset() <= seen.sealedEnd()
               ? sealedBlockMissing(limits.fromOffset()).result()
               : tailEnd(limits, found);
    }

    /// An empty scan of a log that no compaction overtook is the log's end: the log itself fails a scan that stops below what it
    /// has appended (`LogDamaged`). A record above `fromOffset` is a gap below that end.
    private static Result<ReadSlice> tailEnd(Limits limits, List<StoredRecord> found) {
        return found.isEmpty()
               ? ReadSlice.readSlice(limits.fromOffset(), List.of(), limits.fromOffset())
               : tailGap(limits.fromOffset(),
                         found.getFirst().offset()).result();
    }

    /// The length of the run of consecutive offsets that starts at `fromOffset`, none when the first candidate is another offset:
    /// at most `maxRecords`, and at most `maxBytes` of payload, but a record larger than the byte limit is still returned alone,
    /// or a reader could never pass it.
    private static int countWithin(List<StoredRecord> candidates, Limits limits) {
        var bytes = 0L;
        var count = 0;

        while (count < candidates.size() && candidates.get(count).offset() == limits.fromOffset() + count && count < limits.maxRecords() && (count == 0 || bytes + candidates.get(count)
                                                                                                                                                                             .payloadLength() <= limits.maxBytes())) {
            bytes += candidates.get(count).payloadLength();
            count++;
        }

        return count;
    }

    private Result<List<StoredRecord>> storedRecords(AppendLog log, List<WalRecord> records) {
        return epochWindowProbe.get()
                               .flatMap(_ -> Result.allOf(records.stream().map(record -> storedRecord(log, record))));
    }

    private static Result<StoredRecord> storedRecord(AppendLog log, WalRecord record) {
        return log.attributedEpoch(record.offset())
                  .toResult(recordUnattributed(record.offset()))
                  .flatMap(OwnerEpochKeys::epochOf)
                  .map(epoch -> StoredRecord.storedRecord(record.offset(),
                                                          epoch,
                                                          record.timestampMillis(),
                                                          record.payload()));
    }

    // ---- seal
    /// Seals `[sealedOffset, toOffset]` of the log into one block: the block is durable, then the anchor naming it is
    /// durable, then the log is truncated through the block's end. Resolves with the index entry of the new block. `toOffset` must
    /// be durable in the log; a seal of nothing fails with [PartitionStorageError.NothingToSeal].
    ///
    /// One call seals one block, and a block never exceeds the instance's maximum block size ([StorageInstance#maxBlockBytes]):
    /// where the packed range would, the block ends at the last record that fits. The entry's `endOffset` may therefore be below
    /// `toOffset`; the records above it stay in the log, and the caller seals again. A record that fits no block even alone is
    /// refused with [PartitionStorageError.RecordExceedsBlock], and nothing is offered to the instance.
    ///
    /// A seal never covers a record above the committed offset: `toOffset` above `committedOffset` is refused with
    /// [PartitionStorageError.SealAboveCommitted]. Both offsets are inclusive, and -1 says that nothing is committed. The caller
    /// passes the value it committed itself (a follower: the one it learned from the owner), never its own log end: this storage
    /// knows what is durable here and cannot know what is committed.
    ///
    /// A failure before the anchor is durable leaves the records in the log, and so readable; a failure of the truncate
    /// leaves the block indexed and the records in the log, which the next seal and any restart tolerate.
    public Promise<BlockIndexEntry> seal(long toOffset, long committedOffset) {
        return Verify.ensure(toOffset,
                             Verify.Is::lessThanOrEqualTo,
                             committedOffset,
                             _ -> sealAboveCommitted(toOffset, committedOffset))
                     .async()
                     .flatMap(_ -> exclusive(() -> whenReady(current -> sealFrom(current, toOffset))));
    }

    private Promise<BlockIndexEntry> sealFrom(LiveLog current, long toOffset) {
        var fromOffset = current.extent().sealedEnd() + 1;

        return packed(current, fromOffset, toOffset).async()
                     .flatMap(packed -> storeBlock(current, packed))
                     .flatMap(entry -> current.log()
                                              .truncate(entry.endOffset())
                                              .async()
                                              .map(_ -> entry));
    }

    private Promise<BlockIndexEntry> storeBlock(LiveLog current, PackedBlock packed) {
        return storage.seal(current.log(),
                            packed.fromOffset(),
                            packed.toOffset(),
                            packed.refName(),
                            packed.bytes())
                      .flatMap(id -> BlockIndexEntry.blockIndexEntry(packed.fromOffset(),
                                                                     packed.toOffset(),
                                                                     packed.maxTimestampMs(),
                                                                     id,
                                                                     packed.refName(),
                                                                     packed.bytes().length)
                                                    .async())
                      .flatMap(entry -> indexed(current.extent(),
                                                entry));
    }

    private Promise<BlockIndexEntry> indexed(SealedExtent current, BlockIndexEntry entry) {
        return current.index()
                      .append(entry)
                      .async()
                      .flatMap(index -> writeAnchor(current,
                                                    index,
                                                    current.lowFloor()))
                      .map(_ -> entry);
    }

    private Result<PackedBlock> packed(LiveLog current, long fromOffset, long toOffset) {
        return Verify.ensure(toOffset,
                             Verify.Is::lessThanOrEqualTo,
                             current.log().durableOffset(),
                             _ -> nothingToSeal(fromOffset, toOffset))
                     .flatMap(_ -> count(fromOffset, toOffset))
                     .flatMap(count -> uncut(current,
                                             () -> sealPage(current.log(),
                                                            fromOffset,
                                                            count)))
                     .flatMap(records -> packedPrefix(fromOffset, records));
    }

    /// The block of the longest prefix of `records`, the log's records from `fromOffset`, that fits the instance's maximum block
    /// size.
    private Result<PackedBlock> packedPrefix(long fromOffset, List<StoredRecord> records) {
        return Verify.ensure(StreamBlockCodec.fittingRecords(records,
                                                             MINI_INDEX_STRIDE,
                                                             storage.maxBlockBytes()),
                             Verify.Is::positive,
                             _ -> exceedsBlock(records.getFirst()))
                     .flatMap(count -> PackedBlock.packedBlock(streamUid,
                                                               partition,
                                                               fromOffset,
                                                               fromOffset + count - 1,
                                                               records.subList(0, count)));
    }

    private Cause exceedsBlock(StoredRecord record) {
        return recordExceedsBlock(record.offset(),
                                  StreamBlockCodec.singleRecordBytes(record, MINI_INDEX_STRIDE),
                                  storage.maxBlockBytes());
    }

    private Result<List<StoredRecord>> sealPage(AppendLog log, long fromOffset, int count) {
        return log.readRange(fromOffset, count, 0L, AppendLog.NO_HELD_BOUND)
                  .flatMap(page -> sealRecords(log,
                                               count,
                                               page.records()));
    }

    private static Result<Integer> count(long fromOffset, long toOffset) {
        return fromOffset > toOffset
               ? nothingToSeal(fromOffset, toOffset).result()
               : OffsetRange.distance(fromOffset, toOffset)
                            .flatMap(distance -> Verify.ensure(distance,
                                                               Verify.Is::lessThan,
                                                               (long) Integer.MAX_VALUE,
                                                               RecordCountTooLarge.FACTORY))
                            .map(distance -> distance.intValue() + 1);
    }

    private Result<List<StoredRecord>> sealRecords(AppendLog log, int expected, List<WalRecord> found) {
        return found.size() == expected
               ? storedRecords(log, found)
               : sealRangeIncomplete(expected, found.size()).result();
    }

    // ---- reclaim
    @Override
    public Promise<Long> reclaimBefore(long floorOffset) {
        return Verify.ensure(floorOffset, Verify.Is::nonNegative, OFFSET_BELOW_ZERO)
                     .async()
                     .flatMap(floor -> exclusive(() -> whenReady(current -> reclaim(current.extent(),
                                                                                    floor))));
    }

    private Promise<Long> reclaim(SealedExtent current, long floor) {
        return Reclaim.reclaim(current, floor)
                      .async()
                      .flatMap(plan -> plan.dropped()
                                           .isEmpty()
                                       ? Promise.success(current.lowOffset())
                                       : dropped(current, plan));
    }

    /// The anchor first, then the blocks: no anchor, durable or in memory, names a block once `deleteRef` is running for it.
    private Promise<Long> dropped(SealedExtent current, Reclaim plan) {
        return writeAnchor(current, plan.remaining(), plan.lowFloor()).flatMap(published -> deleteAll(plan.dropped(),
                                                                                                      this::deleteWhileOpen).map(_ -> published.lowOffset()));
    }

    private static Promise<Unit> deleteAll(List<BlockIndexEntry> dropped, Fn1<Promise<Unit>, BlockIndexEntry> delete) {
        return Promise.allOf(dropped.stream().map(delete::apply).toList()).flatMap(results -> Result.allOf(results.stream())
                                                                                                    .mapToUnit()
                                                                                                    .async());
    }

    /// `closed` is looked at before each delete, because a block name is only the partition and the offsets: a storage that opened the
    /// partition after [#close] may have sealed the same offsets again. A delete that passed the look just before the close still
    /// runs, so the caller's rule in [PartitionStorage] is what keeps such a block. A delete left out by a restart is done by the next
    /// open; one left out by a reclaim leaves an unnamed block behind, as a crash there does.
    private Promise<Unit> deleteWhileOpen(BlockIndexEntry entry) {
        return whenOpen(() -> storage.deleteRef(entry.refName()));
    }

    // ---- restart
    /// The durable steps, in order: the anchor says that the log is being emptied to begin at `lowOffset` and carries the mark (the
    /// commit point), the log is emptied, `lastEpoch` is recorded for the offset before `lowOffset`, the sealed blocks are deleted,
    /// the anchor says that the restart is over and carries the mark on. An open after a crash before the first step finds the old log; after any later one it finishes the rest
    /// ([#recovered]). The new log and its extent are published together, after the last step.
    ///
    /// Appends are refused from this call until the restart is over. A failure once it has begun leaves the partition refusing
    /// everything but another restart and `close`: the first anchor may be visible although its write failed, so the next open could
    /// discard what was appended after it.
    @Override
    public Promise<Long> restartAt(long lowOffset, Option<OwnerEpoch> lastEpoch, OwnerEpoch orderedBy) {
        return LogStart.logStart(lowOffset, lastEpoch)
                       .async()
                       .flatMap(start -> restartInTurn(start,
                                                       catchUpUnfinished(orderedBy)));
    }

    @Override
    public Option<LogMark> mark() {
        return live.get()
                   .extent()
                   .mark();
    }

    /// Written also when no mark is known: an earlier removal that failed may be on some tiers only, and an open that found it there
    /// knows of no mark. A failure keeps the mark in memory, so the next anchor write puts it back on every tier.
    @Override
    public Promise<Unit> catchUpFinished() {
        return exclusive(() -> whenReady(current -> withoutMark(current.extent())));
    }

    private Promise<Unit> withoutMark(SealedExtent current) {
        return removable(current.mark()).async()
                        .flatMap(_ -> writeAnchor(current.unmarked(),
                                                  current.index(),
                                                  current.lowFloor()))
                        .mapToUnit();
    }

    private Result<Unit> removable(Option<LogMark> mark) {
        return mark.fold(Result::unitResult, this::knownReason);
    }

    private Result<Unit> knownReason(LogMark mark) {
        return switch (mark) {
            case CatchUpUnfinished _ -> Result.unitResult();
            case Unrecognized _ -> markUnrecognized(StreamNames.uidText(streamUid), partition).result();
        };
    }

    private Promise<Long> restartInTurn(LogStart start, LogMark mark) {
        pendingCuts.incrementAndGet();

        return exclusive(() -> restart(restartBegun(mark), start, mark)).withResult(_ -> pendingCuts.decrementAndGet());
    }

    /// Before the first durable step: no sync of an earlier write is confirmed any more, and no read of the old tail is answered.
    private LiveLog restartBegun(LogMark mark) {
        synchronized (appendLock) {
            cutSeq = lastWriteSeq;

            return live.updateAndGet(current -> current.restartBegun(mark));
        }
    }

    private Promise<Long> restart(LiveLog old, LogStart start, LogMark mark) {
        return announced(old.extent(),
                         start,
                         mark).flatMap(_ -> reopened(old.log()).async())
                        .flatMap(next -> restartedOn(next,
                                                     old.extent().index(),
                                                     start));
    }

    /// The version is consumed whatever the outcome, and the index in memory stays: a repeated restart deletes the same blocks.
    private Promise<SealedExtent> announced(SealedExtent current, LogStart start, LogMark mark) {
        var version = current.anchorVersion() + 1;

        return putAnchor(version,
                         Restarting.restarting(current.index(), start, mark)).map(_ -> consumed(version));
    }

    /// The log refuses a cut below what it has discarded since it was opened, so it is emptied after a fresh open. `reopenLock` orders
    /// this with [#close]: once that has returned, this storage neither opens the log file nor writes to it, so another storage
    /// opened over the same file keeps what it appends.
    private Result<AppendLog> reopened(AppendLog old) {
        synchronized (reopenLock) {
            old.close();

            return closed
                   ? closedPartition().result()
                   : StreamNames.logName(streamUid, partition)
                                .flatMap(storage::openLog)
                                .onSuccess(log -> reopened = Option.some(log));
        }
    }

    /// `next` is closed in a dependent step of the chain, so that a caller who restarts again finds the file free.
    private Promise<Long> restartedOn(AppendLog next, AnchorBlockIndex discarded, LogStart start) {
        return emptied(streamUid, partition, next, discarded, start, this::deleteWhileOpen).flatMap(_ -> concluded(start))
                      .map(extent -> restarted(next, extent))
                      .mapError(cause -> closedAfter(next, cause));
    }

    private Promise<SealedExtent> concluded(LogStart start) {
        var current = live.get().extent();
        var version = current.anchorVersion() + 1;

        return putAnchor(version,
                         Settled.settled(AnchorBlockIndex.empty(), start.lowOffset(), current.mark())).map(_ -> emptyExtent(version,
                                                                                                                            start.lowOffset(),
                                                                                                                            current.mark()));
    }

    private static SealedExtent emptyExtent(long version, long lowFloor, Option<LogMark> mark) {
        return SealedExtent.sealedExtent(AnchorBlockIndex.empty(), version, lowFloor, mark);
    }

    private long restarted(AppendLog next, SealedExtent extent) {
        synchronized (appendLock) {
            next.withSealedFloor(this::sealedEnd);
            live.updateAndGet(current -> current.restarted(next, extent, lastWriteSeq));
        }

        return extent.lowOffset();
    }

    private static Cause closedAfter(AppendLog log, Cause cause) {
        log.close();

        return cause;
    }

    /// The steps between the two anchors. Each can run again after a crash or a failure: an empty log is cut to empty, which also
    /// empties the epoch history the next step writes, and deleting an absent reference succeeds. A restart gives up every record, so
    /// a damaged log is emptied here; [#truncateFrom] refuses it. What goes is logged first: nothing else tells an operator about it later.
    private static Promise<Unit> emptied(StreamUid streamUid,
                                         int partition,
                                         AppendLog log,
                                         AnchorBlockIndex discarded,
                                         LogStart start,
                                         Fn1<Promise<Unit>, BlockIndexEntry> delete) {
        LOG.warn("Discarding the log of partition {} of stream {}: {}; it begins again at offset {}",
                 partition,
                 StreamNames.uidText(streamUid),
                 heldRange(log, discarded),
                 start.lowOffset());

        return log.discardAll()
                  .flatMap(_ -> start.lastEpoch()
                                     .fold(Result::unitResult,
                                           epoch -> epochBefore(log, start, epoch)))
                  .async()
                  .flatMap(_ -> deleteAll(discarded.entries(),
                                          delete));
    }

    /// The offsets the log and the blocks hold, for the operator. The first record of a damaged log may be unreadable, which does not
    /// stop the discard.
    private static String heldRange(AppendLog log, AnchorBlockIndex discarded) {
        var blocks = discarded.entries();

        return blocks.isEmpty()
               ? log.readRange(0L, 1, 0L, AppendLog.NO_HELD_BOUND)
                    .fold(_ -> "offsets (unreadable) to " + log.lastOffset(),
                          page -> tailRange(log,
                                            page.records()))
               : "offsets " + blocks.getFirst()
                                    .baseOffset()
                + " to " + Math.max(log.lastOffset(),
                                    blocks.getLast().endOffset());
    }

    private static String tailRange(AppendLog log, List<WalRecord> first) {
        return first.isEmpty()
               ? "it holds no record"
               : "offsets " + first.getFirst()
                                   .offset() + " to " + log.lastOffset();
    }

    private static Result<Unit> epochBefore(AppendLog log, LogStart start, OwnerEpoch epoch) {
        return OwnerEpochKeys.keyOf(epoch).flatMap(key -> log.recordEpochStart(key,
                                                                               start.lowOffset() - 1,
                                                                               OwnerEpochKeys.ORDER));
    }

    // ---- anchor
    /// Writes `index`, with the mark of `current`, as the next anchor version, durably on every durable tier, and only then publishes it as the in-memory
    /// mirror. The write is of the reclaim class: a seal truncates and retention deletes only after it, so on a full volume it must
    /// not be refused as an ordinary write. A failed `putReclaimAnchor` burns the version (see the type) and publishes nothing; an `encode` failure skips a version
    /// harmlessly, since no tier ever held it. Publishing and burning are dependent
    /// transforms of the chain, never `onSuccess`/`onFailure`: those are independent actions that run asynchronously, so
    /// the caller could see the write's outcome before the mirror reflects it.
    private Promise<SealedExtent> writeAnchor(SealedExtent current, AnchorBlockIndex index, long lowFloor) {
        var version = current.anchorVersion() + 1;

        return putAnchor(version,
                         Settled.settled(index,
                                         lowFloor,
                                         current.mark())).map(_ -> SealedExtent.sealedExtent(index,
                                                                                             version,
                                                                                             lowFloor,
                                                                                             current.mark()))
                        .map(this::published);
    }

    private Promise<Unit> putAnchor(long version, PartitionAnchor anchor) {
        return PartitionAnchorCodec.encode(anchor)
                                   .async()
                                   .flatMap(bytes -> whenOpen(() -> writeEncoded(storage, anchorName, version, bytes)))
                                   .mapError(cause -> burned(version, cause));
    }

    /// The one call that writes an anchor of a partition, for a seal, a reclaim, a restart and an open alike.
    private static Promise<Unit> writeEncoded(StorageInstance storage,
                                              AnchorName anchorName,
                                              long version,
                                              byte[] anchor) {
        return storage.putReclaimAnchor(anchorName, version, anchor);
    }

    private SealedExtent published(SealedExtent next) {
        live.updateAndGet(current -> current.withExtent(next));

        return next;
    }

    private Cause burned(long version, Cause cause) {
        consumed(version);

        return cause;
    }

    private SealedExtent consumed(long version) {
        return live.updateAndGet(current -> current.withExtent(current.extent().burned(version)))
                   .extent();
    }

    /// Runs `operation` after every earlier exclusive operation has finished, whatever its outcome, unless the storage is closed.
    private <T> Promise<T> exclusive(Supplier<Promise<T>> operation) {
        var done = Promise.<Unit> promise();

        return tail.getAndSet(done)
                   .recover(_ -> Unit.unit())
                   .flatMap(_ -> whenOpen(operation))
                   .onResultRun(() -> release(done));
    }

    @Contract
    private static void release(Promise<Unit> done) {
        done.succeed(Unit.unit());
    }

    /// Runs `operation` on the live log, unless a restart of it is unfinished. The caller is inside [#exclusive], so what
    /// `operation` is given stays the live log until it is done.
    private <T> Promise<T> whenReady(Fn1<Promise<T>, LiveLog> operation) {
        return ready().async()
                    .flatMap(operation);
    }

    private Result<LiveLog> ready() {
        var current = live.get();

        return current.restarting()
               ? unfinishedRestart().result()
               : Result.success(current);
    }

    private PartitionStorageError.RestartUnfinished unfinishedRestart() {
        return restartUnfinished(StreamNames.uidText(streamUid), partition);
    }

    private <T> Promise<T> whenOpen(Supplier<Promise<T>> operation) {
        return closed
               ? closedPartition().promise()
               : operation.get();
    }

    private <T> Promise<T> unlessClosed(Result<T> outcome) {
        return closed
               ? closedPartition().promise()
               : outcome.async();
    }

    private PartitionStorageError.Closed closedPartition() {
        return closed(StreamNames.uidText(streamUid), partition);
    }

    // ---- log
    private Result<AppendResult> appendOne(EpochKey key, long timestampMs, byte[] payload) {
        synchronized (appendLock) {
            return noPendingCut().flatMap(current -> writeNext(current, key, timestampMs, payload));
        }
    }

    private Result<List<AppendResult>> appendAll(EpochKey key, List<RawRecord> records) {
        synchronized (appendLock) {
            return noPendingCut().flatMap(current -> writeAll(current, key, records));
        }
    }

    /// The caller holds `appendLock`: a cut called later takes the lock before it cuts, so it sees every write admitted here.
    private Result<LiveLog> noPendingCut() {
        return pendingCuts.get() == 0
               ? ready()
               : cutPending(StreamNames.uidText(streamUid), partition).result();
    }

    /// The caller holds `appendLock`.
    private Result<List<AppendResult>> writeAll(LiveLog current, EpochKey key, List<RawRecord> records) {
        var written = new ArrayList<AppendResult>(records.size());

        return records.stream()
                      .reduce(Result.unitResult(),
                              (prior, record) -> prior.flatMap(_ -> writeInto(current, written, key, record)),
                              (first, _) -> first)
                      .map(_ -> List.copyOf(written));
    }

    /// The caller holds `appendLock`. A failure stops the batch: the `reduce` above runs no later write.
    private Result<Unit> writeInto(LiveLog current, List<AppendResult> written, EpochKey key, RawRecord record) {
        return writeNext(current,
                         key,
                         record.timestampMs(),
                         record.payload()).map(written::add)
                        .mapToUnit();
    }

    /// The caller holds `appendLock`: the next offset and its write are one step.
    private Result<AppendResult> writeNext(LiveLog current, EpochKey key, long timestampMs, byte[] payload) {
        var offset = current.nextOffset();

        return current.log()
                      .write(offset, payload, timestampMs, key, OwnerEpochKeys.ORDER)
                      .map(logSeq -> tracked(current.seqBase() + logSeq))
                      .flatMap(writeSeq -> AppendResult.appendResult(offset, writeSeq));
    }

    /// The caller holds `appendLock`.
    private long tracked(long writeSeq) {
        lastWriteSeq = writeSeq;

        return writeSeq;
    }

    private long sealedEnd() {
        return live.get()
                   .extent()
                   .sealedEnd();
    }

    private static Result<Long> aboveSealed(SealedExtent current, long fromOffset) {
        var sealedEnd = current.sealedEnd();

        return fromOffset > sealedEnd
               ? Result.success(fromOffset)
               : cutBelowSealed(fromOffset, sealedEnd).result();
    }

    private Result<Long> cut(long fromOffset) {
        synchronized (appendLock) {
            var current = live.get();
            var high = current.nextOffset();

            if (fromOffset < high) {
                cutSeq = lastWriteSeq;
            }

            return current.log()
                          .truncateSuffix(fromOffset - 1)
                          .map(_ -> Math.min(fromOffset, high));
        }
    }

    private static LogBounds snapshot(LiveLog seen, long generation) {
        var log = seen.log();
        var current = seen.extent();
        var sealedEnd = current.sealedEnd();
        // Every key in the history was checked at open and every later one is written through OwnerEpochKeys, so a present key
        // always decodes and the option below is never lossy.
        var lastEpoch = log.lastEpochKey().flatMap(key -> OwnerEpochKeys.epochOf(key).option());
        // Total by construction: every offset is max(.., -1) + 1, so at least 0, and a generation is never negative.
        return LogBounds.logBounds(current.lowOffset(),
                                   sealedEnd + 1,
                                   Math.max(log.durableOffset(),
                                            sealedEnd) + 1,
                                   Math.max(log.lastOffset(),
                                            sealedEnd) + 1,
                                   lastEpoch,
                                   generation)
                        .unwrap();
    }

    // ---- open
    private static Promise<AhsePartitionStorage> recovered(StorageInstance storage, Opened opened) {
        return knownEpochs(opened.log()).async()
                          .flatMap(_ -> storage.latestAnchor(opened.anchorName()))
                          .flatMap(found -> anchored(found).async())
                          .flatMap(anchored -> extentOf(storage, opened, anchored))
                          .map(mirror -> assembled(storage, opened, mirror))
                          .mapError(cause -> closedAfter(opened.log(),
                                                         cause));
    }

    private static AhsePartitionStorage assembled(StorageInstance storage, Opened opened, SealedExtent mirror) {
        var partitionStorage = new AhsePartitionStorage(storage,
                                                        opened.streamUid(),
                                                        opened.partition(),
                                                        opened.anchorName(),
                                                        new AtomicReference<>(LiveLog.liveLog(opened.log(), mirror)));

        opened.log().withSealedFloor(partitionStorage::sealedEnd);

        return partitionStorage;
    }

    private static Result<Unit> knownEpochs(AppendLog log) {
        return Result.allOf(log.epochHistory().stream().map(start -> OwnerEpochKeys.epochOf(start.key()))).mapToUnit();
    }

    private static Result<Anchored> anchored(Option<Anchor> found) {
        return found.fold(() -> Result.success(Anchored.anchored(IndexOnly.indexOnly(AnchorBlockIndex.empty()),
                                                                 0L)),
                          stored -> PartitionAnchorCodec.decode(stored.value()).map(anchor -> Anchored.anchored(anchor,
                                                                                                                stored.version())));
    }

    private static Promise<SealedExtent> extentOf(StorageInstance storage, Opened opened, Anchored anchored) {
        return switch (anchored.anchor()) {
            case IndexOnly(var index) -> indexOnlyExtent(opened.log(), index, anchored.version()).async();
            case Settled(var index, var lowFloor, var mark) when index.entries().isEmpty() -> settledEmpty(storage,
                                                                                                           opened,
                                                                                                           lowFloor,
                                                                                                           mark,
                                                                                                           anchored.version() + 1);
            case Settled(var index, var lowFloor, var mark) -> Promise.success(SealedExtent.sealedExtent(index,
                                                                                                         anchored.version(),
                                                                                                         lowFloor,
                                                                                                         mark));
            case Restarting restarting -> finished(storage, opened, restarting, anchored.version() + 1);
        };
    }

    /// The crash side of [#restart]: the anchor says the log is being emptied, so the steps after it run again before anyone is
    /// answered. It may say so on the one tier that was written before the crash, so it is written to every durable tier again before
    /// the first byte goes: a stop inside the emptying followed by the loss of that tier would leave an emptied log which nothing
    /// says was restarted. A failure fails the open and leaves the anchor, so the next open tries again.
    private static Promise<SealedExtent> finished(StorageInstance storage,
                                                  Opened opened,
                                                  Restarting order,
                                                  long version) {
        return written(storage, opened, version, order).flatMap(_ -> emptied(opened.streamUid(),
                                                                             opened.partition(),
                                                                             opened.log(),
                                                                             order.index(),
                                                                             order.start(),
                                                                             entry -> storage.deleteRef(entry.refName())))
                      .flatMap(_ -> settledEmpty(storage,
                                                 opened,
                                                 order.start().lowOffset(),
                                                 some(order.mark()),
                                                 version + 1));
    }

    /// Writes the anchor of a partition without a sealed block on every durable tier, before the open answers; a failure fails the
    /// open. An open that finds such an anchor writes it again: a stop inside a restart's last write leaves it on some tiers only,
    /// over a tier that still says the log is being emptied. Were that tier the only one left later, an open would discard what was
    /// acknowledged since. An anchor that names a block needs no second write: it was written after an open or a restart that had put
    /// a settled anchor on every tier. Of the reclaim class, because a full volume must not keep a partition from being opened.
    private static Promise<SealedExtent> settledEmpty(StorageInstance storage,
                                                      Opened opened,
                                                      long lowFloor,
                                                      Option<LogMark> mark,
                                                      long version) {
        return written(storage,
                       opened,
                       version,
                       Settled.settled(AnchorBlockIndex.empty(), lowFloor, mark)).map(_ -> emptyExtent(version,
                                                                                                       lowFloor,
                                                                                                       mark));
    }

    private static Promise<Unit> written(StorageInstance storage, Opened opened, long version, PartitionAnchor anchor) {
        return PartitionAnchorCodec.encode(anchor)
                                   .async()
                                   .flatMap(bytes -> writeEncoded(storage,
                                                                  opened.anchorName(),
                                                                  version,
                                                                  bytes));
    }

    /// An anchor without a floor, or none: with no block indexed the lowest readable offset is where the log's first record is (0 for
    /// a log that holds none).
    private static Result<SealedExtent> indexOnlyExtent(AppendLog log, AnchorBlockIndex index, long version) {
        return index.entries()
                    .isEmpty()
               ? log.readRange(0L, 1, 0L, AppendLog.NO_HELD_BOUND)
                    .map(page -> SealedExtent.sealedExtent(index,
                                                           version,
                                                           firstOffset(page.records()),
                                                           none()))
               : Result.success(SealedExtent.sealedExtent(index,
                                                          version,
                                                          index.entries().getFirst().baseOffset(),
                                                          none()));
    }

    private static long firstOffset(List<WalRecord> records) {
        return Option.from(records.stream().findFirst())
                     .map(WalRecord::offset)
                     .or(0L);
    }

    private record Opened(StreamUid streamUid, int partition, AppendLog log, AnchorName anchorName) {
        static Opened opened(StreamUid streamUid, int partition, AppendLog log, AnchorName anchorName) {
            return new Opened(streamUid, partition, log, anchorName);
        }
    }

    private record Anchored(PartitionAnchor anchor, long version) {
        static Anchored anchored(PartitionAnchor anchor, long version) {
            return new Anchored(anchor, version);
        }
    }

    /// A read's validated arguments.
    private record Limits(long fromOffset, int maxRecords, int maxBytes) {
        static Limits limits(long fromOffset, int maxRecords, int maxBytes) {
            return new Limits(fromOffset, maxRecords, maxBytes);
        }
    }
}
