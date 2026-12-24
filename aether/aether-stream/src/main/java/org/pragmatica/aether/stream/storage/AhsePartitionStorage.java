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
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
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
import org.pragmatica.storage.AppendLog.WalRecord;
import org.pragmatica.storage.StorageInstance;

import static org.pragmatica.aether.stream.storage.PartitionStorageError.Closed.closed;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.CursorExpired.cursorExpired;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.CutBelowSealed.cutBelowSealed;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.CutPending.cutPending;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.LIMIT_NOT_POSITIVE;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.OFFSET_BELOW_ZERO;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.NothingToSeal.nothingToSeal;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.RecordExceedsBlock.recordExceedsBlock;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.RecordUnattributed.recordUnattributed;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.RestartUnfinished.restartUnfinished;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.SealAboveCommitted.sealAboveCommitted;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.SealRangeIncomplete.sealRangeIncomplete;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.SealedBlockMissing.sealedBlockMissing;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.SyncOvertakenByCut.syncOvertakenByCut;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.TailGap.tailGap;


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
///
/// Seals, reclaims and cuts run one at a time ([#exclusive]): seals and reclaims share ONE anchor, and a cut inside a seal would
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
    /// The sparse mini-index stride of the blocks this storage writes `[provisional: tuned with the block size by #3947]`.
    static final int MINI_INDEX_STRIDE = 64;

    private final StorageInstance storage;
    private final AppendLog log;
    private final StreamUid streamUid;
    private final int partition;
    private final AnchorName anchorName;
    private final AtomicReference<SealedExtent> extent;

    private final AtomicReference<Promise<Unit>> tail = new AtomicReference<>(Promise.success(Unit.unit()));

    private final Object appendLock = new Object();
    private final AtomicInteger pendingCuts = new AtomicInteger();  // cuts called and not over yet: no append is accepted meanwhile
    private long lastWriteSeq;  // guarded by appendLock
    private volatile long cutSeq = -1;  // the last write sequence when a cut last removed records: no sync through it is confirmed
    private volatile boolean closed;  // set before the log is closed
    private volatile Supplier<Result<Unit>> tailWindowProbe = Result::unitResult;  // test seam: runs between a read's look at the extent and its scan of the log tail
    private volatile Supplier<Result<Unit>> epochWindowProbe = Result::unitResult;  // test seam: runs between a scan of the log and the look at its records' epochs

    private AhsePartitionStorage(StorageInstance storage,
                                 AppendLog log,
                                 StreamUid streamUid,
                                 int partition,
                                 AnchorName anchorName,
                                 AtomicReference<SealedExtent> extent) {
        this.storage = storage;
        this.log = log;
        this.streamUid = streamUid;
        this.partition = partition;
        this.anchorName = anchorName;
        this.extent = extent;
    }

    /// Opens partition `partition` of stream `streamUid` on `storage`: its log, and its anchor block index as the surviving
    /// volumes hold it. Fails, closing the log, when the log's owner-epoch history holds a key this storage did not write or
    /// when the anchor is unreadable.
    static Promise<AhsePartitionStorage> open(StorageInstance storage, StreamUid streamUid, int partition) {
        return Result.all(StreamNames.logName(streamUid, partition).flatMap(storage::openLog),
                          StreamNames.anchorName(streamUid, partition))
                     .map(Opened::opened)
                     .async()
                     .flatMap(opened -> recovered(storage, streamUid, partition, opened));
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
        return log.commit(writeSeq)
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

        return exclusive(() -> cutFrom(extent.get(), fromOffset)).withResult(_ -> pendingCuts.decrementAndGet());
    }

    /// Not available yet: refused before anything is touched.
    @Override
    public Promise<Long> restartAt(long lowOffset, Option<OwnerEpoch> lastEpoch) {
        return restartUnfinished(StreamNames.uidText(streamUid), partition).promise();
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
        return extent.get()
                     .anchorVersion();
    }

    @Override
    public LogBounds bounds() {
        long generation;
        LogBounds snapshot;
        // A loop, not a retry by recursion: a cut or compaction holds the generation odd for as long as it takes (C-A2B-FENCE), and
        // the stack depth must not depend on that.
        do {
            generation = log.cutGeneration();
            snapshot = snapshot(generation);
        } while (!settled(generation));

        return snapshot;
    }

    private boolean settled(long generation) {
        return generation % 2 == 0 && log.cutGeneration() == generation;
    }

    @Contract
    @Override
    public void close() {
        closed = true;
        log.close();
    }

    // ---- read
    @Override
    public Promise<ReadSlice> read(long fromOffset, int maxRecords, int maxBytes) {
        return Result.all(Verify.ensure(fromOffset, Verify.Is::nonNegative, OFFSET_BELOW_ZERO),
                          Verify.ensure(maxRecords, Verify.Is::positive, LIMIT_NOT_POSITIVE),
                          Verify.ensure(maxBytes, Verify.Is::positive, LIMIT_NOT_POSITIVE))
                     .map(Limits::limits)
                     .async()
                     .flatMap(limits -> readFrom(extent.get(),
                                                 limits));
    }

    private Promise<ReadSlice> readFrom(SealedExtent seen, Limits limits) {
        return limits.fromOffset() < seen.lowOffset()
               ? cursorExpired(limits.fromOffset(), seen.lowOffset()).promise()
               : candidates(seen, limits).fold(this::unlessClosed)
                           .flatMap(found -> answered(seen, limits, found));
    }

    private Promise<List<StoredRecord>> candidates(SealedExtent seen, Limits limits) {
        return limits.fromOffset() <= seen.sealedEnd()
               ? sealedRecords(seen, limits)
               : Promise.promise(() -> tailRecords(limits));
    }

    private Result<List<StoredRecord>> tailRecords(Limits limits) {
        return tailWindowProbe.get()
                              .flatMap(_ -> uncut(() -> tailPage(limits)));
    }

    private Result<List<StoredRecord>> tailPage(Limits limits) {
        return log.readRange(limits.fromOffset(),
                             limits.maxRecords(),
                             0L,
                             AppendLog.NO_HELD_BOUND)
                  .flatMap(page -> storedRecords(page.records()));
    }

    /// The records `scan` answers, their epochs included, are of one state of the log: a cut or compaction between the scan and
    /// the look at the epochs would pair a removed record with the epoch of its successor.
    private Result<List<StoredRecord>> uncut(Supplier<Result<List<StoredRecord>>> scan) {
        var before = log.cutGeneration();
        var scanned = scan.get();
        var after = log.cutGeneration();

        return after == before
               ? scanned
               : new CutRaced(before, after).result();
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
    private Promise<ReadSlice> answered(SealedExtent seen, Limits limits, List<StoredRecord> found) {
        var run = found.subList(0, countWithin(found, limits));

        return run.isEmpty()
               ? withoutRun(seen, extent.get(), limits, found)
               : ReadSlice.readSlice(limits.fromOffset(),
                                     run,
                                     run.getLast().offset() + 1)
                          .async();
    }

    /// Each repeat needs an extent that moved on, so a read never loops on damage. `live` is read after the scan or the `get`, and
    /// the extent is published before a compaction or a delete starts, so what either removed is visible in `live`.
    private Promise<ReadSlice> withoutRun(SealedExtent seen,
                                          SealedExtent live,
                                          Limits limits,
                                          List<StoredRecord> found) {
        return live.movedOnFrom(seen)
               ? readFrom(live, limits)
               : unmoved(seen, limits, found).async();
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

    private Result<List<StoredRecord>> storedRecords(List<WalRecord> records) {
        return epochWindowProbe.get()
                               .flatMap(_ -> Result.allOf(records.stream().map(this::storedRecord)));
    }

    private Result<StoredRecord> storedRecord(WalRecord record) {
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
                     .flatMap(_ -> exclusive(() -> sealFrom(extent.get(),
                                                            toOffset)));
    }

    private Promise<BlockIndexEntry> sealFrom(SealedExtent current, long toOffset) {
        var fromOffset = current.sealedEnd() + 1;

        return packed(fromOffset, toOffset).async()
                     .flatMap(packed -> storeBlock(current, packed))
                     .flatMap(entry -> log.truncate(entry.endOffset())
                                          .async()
                                          .map(_ -> entry));
    }

    private Promise<BlockIndexEntry> storeBlock(SealedExtent current, PackedBlock packed) {
        return storage.seal(log,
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
                      .flatMap(entry -> indexed(current, entry));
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

    private Result<PackedBlock> packed(long fromOffset, long toOffset) {
        return Verify.ensure(toOffset,
                             Verify.Is::lessThanOrEqualTo,
                             log.durableOffset(),
                             _ -> nothingToSeal(fromOffset, toOffset))
                     .flatMap(_ -> count(fromOffset, toOffset))
                     .flatMap(count -> uncut(() -> sealPage(fromOffset, count)))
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

    private Result<List<StoredRecord>> sealPage(long fromOffset, int count) {
        return log.readRange(fromOffset, count, 0L, AppendLog.NO_HELD_BOUND)
                  .flatMap(page -> sealRecords(count,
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

    private Result<List<StoredRecord>> sealRecords(int expected, List<WalRecord> found) {
        return found.size() == expected
               ? storedRecords(found)
               : sealRangeIncomplete(expected, found.size()).result();
    }

    // ---- reclaim
    @Override
    public Promise<Long> reclaimBefore(long floorOffset) {
        return Verify.ensure(floorOffset, Verify.Is::nonNegative, OFFSET_BELOW_ZERO)
                     .async()
                     .flatMap(floor -> exclusive(() -> reclaim(extent.get(),
                                                               floor)));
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
        return writeAnchor(current, plan.remaining(), plan.lowFloor()).flatMap(published -> deleteAll(plan.dropped()).map(_ -> published.lowOffset()));
    }

    private Promise<Unit> deleteAll(List<BlockIndexEntry> dropped) {
        return Promise.allOf(dropped.stream().map(entry -> storage.deleteRef(entry.refName())).toList()).flatMap(results -> Result.allOf(results.stream())
                                                                                                                                  .mapToUnit()
                                                                                                                                  .async());
    }

    // ---- anchor
    /// Writes `index` as the next anchor version, durably on every durable tier, and only then publishes it as the in-memory
    /// mirror. The write is of the reclaim class: a seal truncates and retention deletes only after it, so on a full volume it must
    /// not be refused as an ordinary write. A failed `putReclaimAnchor` burns the version (see the type) and publishes nothing; an `encode` failure skips a version
    /// harmlessly, since no tier ever held it. Publishing and burning are dependent
    /// transforms of the chain, never `onSuccess`/`onFailure`: those are independent actions that run asynchronously, so
    /// the caller could see the write's outcome before the mirror reflects it.
    private Promise<SealedExtent> writeAnchor(SealedExtent current, AnchorBlockIndex index, long lowFloor) {
        var version = current.anchorVersion() + 1;

        return AnchorBlockIndexCodec.encode(index)
                                    .async()
                                    .flatMap(bytes -> whenOpen(() -> storage.putReclaimAnchor(anchorName, version, bytes)))
                                    .mapError(cause -> burned(version, cause))
                                    .map(_ -> SealedExtent.sealedExtent(index, version, lowFloor))
                                    .map(this::published);
    }

    private SealedExtent published(SealedExtent next) {
        extent.set(next);

        return next;
    }

    private Cause burned(long version, Cause cause) {
        extent.updateAndGet(current -> current.burned(version));

        return cause;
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
            return noPendingCut().flatMap(_ -> writeNext(key, timestampMs, payload));
        }
    }

    private Result<List<AppendResult>> appendAll(EpochKey key, List<RawRecord> records) {
        synchronized (appendLock) {
            return noPendingCut().flatMap(_ -> writeAll(key, records));
        }
    }

    /// The caller holds `appendLock`: a cut called later takes the lock before it cuts, so it sees every write admitted here.
    private Result<Unit> noPendingCut() {
        return pendingCuts.get() == 0
               ? Result.unitResult()
               : cutPending(StreamNames.uidText(streamUid), partition).result();
    }

    /// The caller holds `appendLock`.
    private Result<List<AppendResult>> writeAll(EpochKey key, List<RawRecord> records) {
        var written = new ArrayList<AppendResult>(records.size());

        return records.stream()
                      .reduce(Result.unitResult(),
                              (prior, record) -> prior.flatMap(_ -> writeInto(written, key, record)),
                              (first, _) -> first)
                      .map(_ -> List.copyOf(written));
    }

    /// The caller holds `appendLock`. A failure stops the batch: the `reduce` above runs no later write.
    private Result<Unit> writeInto(List<AppendResult> written, EpochKey key, RawRecord record) {
        return writeNext(key,
                         record.timestampMs(),
                         record.payload()).map(written::add)
                        .mapToUnit();
    }

    /// The caller holds `appendLock`: the next offset and its write are one step.
    private Result<AppendResult> writeNext(EpochKey key, long timestampMs, byte[] payload) {
        var offset = nextOffset();

        return log.write(offset, payload, timestampMs, key, OwnerEpochKeys.ORDER)
                  .map(this::tracked)
                  .flatMap(writeSeq -> AppendResult.appendResult(offset, writeSeq));
    }

    /// The caller holds `appendLock`.
    private long tracked(long writeSeq) {
        lastWriteSeq = writeSeq;

        return writeSeq;
    }

    private long nextOffset() {
        return Math.max(log.lastOffset(),
                        extent.get().sealedEnd()) + 1;
    }

    private static Result<Long> aboveSealed(SealedExtent current, long fromOffset) {
        var sealedEnd = current.sealedEnd();

        return fromOffset > sealedEnd
               ? Result.success(fromOffset)
               : cutBelowSealed(fromOffset, sealedEnd).result();
    }

    private Result<Long> cut(long fromOffset) {
        synchronized (appendLock) {
            var high = nextOffset();

            if (fromOffset < high) {
                cutSeq = lastWriteSeq;
            }

            return log.truncateSuffix(fromOffset - 1)
                      .map(_ -> Math.min(fromOffset, high));
        }
    }

    private LogBounds snapshot(long generation) {
        var current = extent.get();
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
    private static Promise<AhsePartitionStorage> recovered(StorageInstance storage,
                                                           StreamUid streamUid,
                                                           int partition,
                                                           Opened opened) {
        return knownEpochs(opened.log()).async()
                          .flatMap(_ -> storage.latestAnchor(opened.anchorName()))
                          .flatMap(found -> anchored(found).async())
                          .flatMap(anchored -> extentOf(opened.log(),
                                                        anchored).async())
                          .map(mirror -> assembled(storage, streamUid, partition, opened, mirror))
                          .onFailure(_ -> closeQuietly(opened.log()));
    }

    private static AhsePartitionStorage assembled(StorageInstance storage,
                                                  StreamUid streamUid,
                                                  int partition,
                                                  Opened opened,
                                                  SealedExtent mirror) {
        var holder = new AtomicReference<>(mirror);

        opened.log().withSealedFloor(() -> holder.get()
                                                 .sealedEnd());

        return new AhsePartitionStorage(storage, opened.log(), streamUid, partition, opened.anchorName(), holder);
    }

    private static Result<Unit> knownEpochs(AppendLog log) {
        return Result.allOf(log.epochHistory().stream().map(start -> OwnerEpochKeys.epochOf(start.key()))).mapToUnit();
    }

    private static Result<Anchored> anchored(Option<Anchor> found) {
        return found.fold(() -> Result.success(Anchored.anchored(AnchorBlockIndex.empty(), 0L)),
                          anchor -> AnchorBlockIndexCodec.decode(anchor.value()).map(index -> Anchored.anchored(index,
                                                                                                                anchor.version())));
    }

    /// With no block indexed the lowest readable offset is where the log's first record is (0 for a log that holds none).
    private static Result<SealedExtent> extentOf(AppendLog log, Anchored anchored) {
        return anchored.index()
                       .entries()
                       .isEmpty()
               ? log.readRange(0L, 1, 0L, AppendLog.NO_HELD_BOUND)
                    .map(page -> SealedExtent.sealedExtent(anchored.index(),
                                                           anchored.version(),
                                                           firstOffset(page.records())))
               : Result.success(SealedExtent.sealedExtent(anchored.index(),
                                                          anchored.version(),
                                                          anchored.index().entries().getFirst().baseOffset()));
    }

    private static long firstOffset(List<WalRecord> records) {
        return Option.from(records.stream().findFirst())
                     .map(WalRecord::offset)
                     .or(0L);
    }

    @Contract
    private static void closeQuietly(AppendLog log) {
        log.close();
    }

    private record Opened(AppendLog log, AnchorName anchorName) {
        static Opened opened(AppendLog log, AnchorName anchorName) {
            return new Opened(log, anchorName);
        }
    }

    private record Anchored(AnchorBlockIndex index, long version) {
        static Anchored anchored(AnchorBlockIndex index, long version) {
            return new Anchored(index, version);
        }
    }

    /// A read's validated arguments.
    private record Limits(long fromOffset, int maxRecords, int maxBytes) {
        static Limits limits(long fromOffset, int maxRecords, int maxBytes) {
            return new Limits(fromOffset, maxRecords, maxBytes);
        }
    }
}
