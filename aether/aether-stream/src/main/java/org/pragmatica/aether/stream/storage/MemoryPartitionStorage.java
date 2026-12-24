// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.TerminalOperation;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.storage.StorageInstance;
import org.pragmatica.storage.TierLevel;

import static org.pragmatica.aether.stream.storage.LogMark.CatchUpUnfinished.catchUpUnfinished;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.Closed.closed;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.CursorExpired.cursorExpired;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.DurableInstanceRefused.durableInstanceRefused;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.LIMIT_NOT_POSITIVE;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.OFFSET_BELOW_ZERO;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.PARTITION_BELOW_ZERO;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.MemoryConfig.BYTE_CAP_NOT_POSITIVE;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.MemoryConfig.CHUNK_BYTES_NOT_POSITIVE;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.ReadOvertakenByRestart.readOvertakenByRestart;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.SyncOvertakenByCut.syncOvertakenByCut;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.TruncateBelowSealed.truncateBelowSealed;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.Unit.unit;


/// [PartitionStorage] of a memory-only stream over a `memory` [StorageInstance] (streams spec 4.2 "Memory-Only Streams").
///
/// Records collect in a chunk buffer of at most `chunkBytes` of payload; the record that would overflow it first seals
/// the chunk as one [StreamBlock] into the instance with `putRef`, and the block joins the in-memory [AnchorBlockIndex]
/// (no anchor is persisted). The byte cap is on the sealed blocks' `blockBytes` together: after each seal the oldest
/// blocks beyond it are released with `deleteRef`, the newest block alone included when it does not fit. The open chunk
/// is bounded by `chunkBytes` and not counted against the cap.
///
/// **No durability claim.** The factory refuses an instance with a tier that is not at [TierLevel#MEMORY] (invariant 1;
/// [StorageInstance] exposes tier levels through `tierInfo`, and a tier's own `isDurable` is not readable from it). The
/// level is the proxy: a tier at a disk or remote level is refused whether or not it is durable.
///
/// **Offsets.** `lowOffset` is the first kept offset and `highOffset` the next offset to assign (exclusive), so an empty
/// log is `(0, 0, 0, 0)`. `sealedOffset` is the exclusive end of the sealed blocks, and `durableOffset` is `highOffset`:
/// the spec makes `sync` "immediate for MEMORY" (4.1), so every appended record counts as durable at once. A memory
/// stream lives only as long as this object: a new one over a fresh instance starts empty, with no phantom offsets,
/// because no state outlives the object (invariant 3).
///
/// **One lock.** `writeLock` guards `append`, `appendBatch`, `truncateFrom`, `reclaimBefore`, `close` and the snapshot a
/// read takes; the chunk is touched under it only, and `close` sets the closed flag under it, so an append that loses the
/// race to `close` answers [PartitionStorageError.Closed] instead of writing to a released buffer (invariant 2). The
/// members that change the storage settle `putRef` and `deleteRef` inside the lock with a bounded wait: the instance is
/// memory-only, so both settle at once, and the lock is what keeps the chunk, the index and the instance in step.
/// [LogBounds] is one immutable value replaced under the lock, so `bounds()` is a snapshot without taking it.
///
/// A failed `appendBatch` leaves the records before the failing one appended: each record is its own step.
public final class MemoryPartitionStorage implements PartitionStorage {
    public static final int DEFAULT_CHUNK_BYTES = 1 << 20;
    private static final TimeSpan SETTLE_BOUND = TimeSpan.timeSpan(10).seconds();

    private final StorageInstance instance;
    private final StreamUid streamUid;
    private final int partition;
    private final long maxBytes;
    private final int chunkBytes;
    private final TimeSpan settleBound;
    private final ReentrantLock writeLock = new ReentrantLock();
    /// The open chunk: touched under `writeLock` only.
    private final List<StoredRecord> chunk = new ArrayList<>();
    /// Replaced under `writeLock` only; immutable, so a reader without the lock sees one consistent state.
    private volatile Log log;
    /// The last write sequence when a cut last removed records, -1 before any: touched under `writeLock` only.
    private long cutSeq = -1;
    /// Set under `writeLock` only, before the restart it belongs to is visible.
    private volatile Option<LogMark> mark = none();

    private MemoryPartitionStorage(StorageInstance instance,
                                   StreamUid streamUid,
                                   int partition,
                                   long maxBytes,
                                   int chunkBytes,
                                   TimeSpan settleBound,
                                   Log log) {
        this.instance = instance;
        this.streamUid = streamUid;
        this.partition = partition;
        this.maxBytes = maxBytes;
        this.chunkBytes = chunkBytes;
        this.settleBound = settleBound;
        this.log = log;
    }

    /// A storage of `streamUid`'s `partition` over `instance`, capped at `maxBytes` of sealed blocks, or the refusal of
    /// an instance that is not memory-only.
    public static Result<MemoryPartitionStorage> memoryPartitionStorage(StorageInstance instance,
                                                                        StreamUid streamUid,
                                                                        int partition,
                                                                        long maxBytes) {
        return memoryPartitionStorage(instance, streamUid, partition, maxBytes, DEFAULT_CHUNK_BYTES);
    }

    static Result<MemoryPartitionStorage> memoryPartitionStorage(StorageInstance instance,
                                                                 StreamUid streamUid,
                                                                 int partition,
                                                                 long maxBytes,
                                                                 int chunkBytes) {
        return memoryPartitionStorage(instance, streamUid, partition, maxBytes, chunkBytes, SETTLE_BOUND);
    }

    /// The seam of the settle-bound test: a shorter `settleBound` makes an instance that never settles observable.
    static Result<MemoryPartitionStorage> memoryPartitionStorage(StorageInstance instance,
                                                                 StreamUid streamUid,
                                                                 int partition,
                                                                 long maxBytes,
                                                                 int chunkBytes,
                                                                 TimeSpan settleBound) {
        return memoryOnly(instance).flatMap(_ -> Verify.ensure(partition, Verify.Is::nonNegative, PARTITION_BELOW_ZERO))
                         .flatMap(_ -> Verify.ensure(maxBytes, Verify.Is::positive, BYTE_CAP_NOT_POSITIVE))
                         .flatMap(_ -> Verify.ensure(chunkBytes, Verify.Is::positive, CHUNK_BYTES_NOT_POSITIVE))
                         .flatMap(_ -> Log.empty())
                         .map(empty -> new MemoryPartitionStorage(instance,
                                                                  streamUid,
                                                                  partition,
                                                                  maxBytes,
                                                                  chunkBytes,
                                                                  settleBound,
                                                                  empty));
    }

    @Override
    public Result<AppendResult> append(OwnerEpoch epoch, long timestampMs, byte[] payload) {
        return locked(() -> openLog().flatMap(current -> appendTo(current, epoch, timestampMs, payload)));
    }

    @Override
    public Result<List<AppendResult>> appendBatch(OwnerEpoch epoch, List<RawRecord> records) {
        return locked(() -> appendAll(epoch, records));
    }

    /// Immediate: a memory stream has nothing to wait for (spec 4.1, "immediate for MEMORY"). A write a cut covered is refused, as
    /// [AhsePartitionStorage] does.
    @Override
    public Promise<Long> sync(long writeSeq) {
        return locked(() -> openLog().flatMap(_ -> confirmed(writeSeq))).async();
    }

    private Result<Long> confirmed(long writeSeq) {
        return writeSeq > cutSeq
               ? success(writeSeq)
               : syncOvertakenByCut(writeSeq, cutSeq).result();
    }

    @Override
    public Promise<ReadSlice> read(long fromOffset, int maxRecords, int maxBytes) {
        return Limits.limits(maxRecords, maxBytes)
                     .flatMap(limits -> readingOf(fromOffset, limits))
                     .async()
                     .flatMap(this::collect);
    }

    /// Cuts the unsealed tail only: sealed blocks are immutable, so a cut below the sealed offset is refused. A cut at or
    /// above the high offset cuts nothing and leaves the cut generation alone.
    @Override
    public Promise<Long> truncateFrom(long fromOffset) {
        return locked(() -> openLog().flatMap(current -> cutAt(current, fromOffset))).async();
    }

    /// Releases the blocks that end below `floorOffset`: a block is dropped whole or kept whole, so the new low offset
    /// can be below the floor.
    @Override
    public Promise<Long> reclaimBefore(long floorOffset) {
        return locked(() -> openLog().flatMap(current -> dropping(current,
                                                                  endingBelow(current, floorOffset)))).map(Log::low)
                     .async();
    }

    /// Under the lock, so an append, a cut and the snapshot of a read see the old log or the new one. The old blocks are released
    /// after the empty log is published.
    @Override
    public Promise<Long> restartAt(long lowOffset, Option<OwnerEpoch> lastEpoch, OwnerEpoch orderedBy) {
        return LogStart.logStart(lowOffset, lastEpoch)
                       .flatMap(start -> locked(() -> openLog().flatMap(current -> restarted(current, start, orderedBy))))
                       .async();
    }

    @Override
    public Option<LogMark> mark() {
        return mark;
    }

    /// Nothing is durable here, so the mark lives as long as this object. It was set by this object too, so it is never one this
    /// build cannot read.
    @Override
    public Promise<Unit> catchUpFinished() {
        return locked(() -> openLog().map(_ -> marked(none()))).async();
    }

    @Override
    public LogBounds bounds() {
        return log.bounds();
    }

    @Contract
    @Override
    public void close() {
        locked(this::closing);
    }

    private <T> T locked(Supplier<T> action) {
        writeLock.lock();
        try {
            return action.get();
        } finally {
            writeLock.unlock();
        }
    }

    private Result<Log> openLog() {
        return log.closed()
               ? closed(StreamNames.uidText(streamUid), partition).result()
               : success(log);
    }

    private Log publish(Log next) {
        log = next;

        return next;
    }

    // --- Append ---
    private Result<AppendResult> appendTo(Log current, OwnerEpoch epoch, long timestampMs, byte[] payload) {
        var record = StoredRecord.storedRecord(current.next(), epoch, timestampMs, payload);

        return roomFor(current, record).flatMap(ready -> ready.appended(record))
                      .map(next -> buffered(next, record))
                      .flatMap(published -> AppendResult.appendResult(record.offset(),
                                                                      published.writeSeq()));
    }

    private Result<List<AppendResult>> appendAll(OwnerEpoch epoch, List<RawRecord> records) {
        var outcome = success((List<AppendResult>) new ArrayList<AppendResult>(records.size()));

        for (var raw : records) {
            outcome = outcome.flatMap(done -> appendOne(epoch, raw, done));
        }

        return outcome;
    }

    private Result<List<AppendResult>> appendOne(OwnerEpoch epoch, RawRecord raw, List<AppendResult> done) {
        return append(epoch, raw.timestampMs(), raw.payload()).map(appended -> collected(done, appended));
    }

    private static List<AppendResult> collected(List<AppendResult> done, AppendResult appended) {
        done.add(appended);

        return done;
    }

    private Result<Log> roomFor(Log current, StoredRecord record) {
        return chunk.isEmpty() || current.chunkBytes() + record.payloadLength() <= chunkBytes
               ? success(current)
               : sealAndCap(current);
    }

    private Log buffered(Log next, StoredRecord record) {
        chunk.add(record);

        return publish(next);
    }

    // --- Seal and cap ---
    private Result<Log> sealAndCap(Log current) {
        return sealedBlock().flatMap(this::stored)
                          .flatMap(entry -> current.sealedWith(entry,
                                                               lastChunkEpoch()))
                          .map(this::emptied)
                          .flatMap(this::enforceCap);
    }

    private Option<OwnerEpoch> lastChunkEpoch() {
        return chunk.isEmpty()
               ? none()
               : some(chunk.getLast().epoch());
    }

    private Result<StreamBlock> sealedBlock() {
        var records = List.copyOf(chunk);
        var maxTimestamp = records.stream().mapToLong(StoredRecord::timestampMs).max().orElse(0L);

        return StreamBlockHeader.streamBlockHeader(streamUid,
                                                   partition,
                                                   records.getFirst().offset(),
                                                   records.getLast().offset(),
                                                   maxTimestamp,
                                                   StreamBlockCodec.DEFAULT_STRIDE)
                                .flatMap(header -> StreamBlock.streamBlock(header, records));
    }

    private Result<BlockIndexEntry> stored(StreamBlock block) {
        var header = block.header();
        var refName = StreamNames.blockRefName(streamUid, partition, header.baseOffset(), header.endOffset());

        return StreamBlockCodec.encode(block).flatMap(bytes -> entryOf(header, refName, bytes));
    }

    private Result<BlockIndexEntry> entryOf(StreamBlockHeader header, String refName, byte[] bytes) {
        return settle(instance.putRef(refName, bytes)).flatMap(id -> BlockIndexEntry.blockIndexEntry(header.baseOffset(),
                                                                                                     header.endOffset(),
                                                                                                     header.maxTimestampMs(),
                                                                                                     id,
                                                                                                     refName,
                                                                                                     bytes.length));
    }

    private Log emptied(Log sealed) {
        chunk.clear();

        return publish(sealed);
    }

    private Result<Log> enforceCap(Log sealed) {
        var floor = sealed.index().lowestBaseWithin(maxBytes).or(Long.MAX_VALUE);

        return dropping(sealed,
                        sealed.index().entries().stream().filter(entry -> entry.baseOffset() < floor).toList());
    }

    private static List<BlockIndexEntry> endingBelow(Log current, long floorOffset) {
        return current.index()
                      .entries()
                      .stream()
                      .filter(entry -> entry.endOffset() < floorOffset)
                      .toList();
    }

    /// Drops `dropped`, a prefix of the index, out of the index first and then releases their refs, so a reader that
    /// consults the index afterwards answers [PartitionStorageError.CursorExpired] and never meets a missing block.
    private Result<Log> dropping(Log current, List<BlockIndexEntry> dropped) {
        return dropped.isEmpty()
               ? success(current)
               : current.withoutBlocks(dropped.size())
                        .map(this::publish)
                        .map(next -> released(next, dropped));
    }

    private Log released(Log next, List<BlockIndexEntry> dropped) {
        dropped.forEach(this::release);

        return next;
    }

    /// Releases one block ref, then deletes the block itself: a memory instance runs no collector, so a released block would
    /// hold its bytes until the instance dies. FER (degrade forward): a release that fails leaves the block in the memory tier, out of the
    /// index and unreachable, until the instance shuts down; the stream goes on within its cap, which counts the index and
    /// not the tier. `close` is void, so it cannot report one either. Pinned by `cap_whoseReleaseFails_stillExpires...`
    /// and `close_whoseReleaseFails_stillClosesTheStorage`.
    private Unit release(BlockIndexEntry entry) {
        return settle(instance.deleteRef(entry.refName()).flatMap(_ -> instance.delete(entry.blockId()))).or(unit());
    }

    /// Blocking is correct here: [PartitionStorage#append] answers `Result`, and a memory instance settles `putRef` and
    /// `deleteRef` at once. The bound turns a tier that does not settle into a typed failure.
    @TerminalOperation
    private <T> Result<T> settle(Promise<T> promise) {
        return promise.await(settleBound);
    }

    // --- Truncate and close ---
    private Result<Long> cutAt(Log current, long fromOffset) {
        var sealed = current.bounds().sealedOffset();

        return fromOffset >= current.next()
               ? success(current.next())
               : fromOffset < sealed
                 ? truncateBelowSealed(fromOffset, sealed).result()
                 : truncated(current, fromOffset);
    }

    private Result<Long> truncated(Log current, long fromOffset) {
        var kept = chunk.stream().filter(record -> record.offset() < fromOffset).toList();

        return current.cut(fromOffset, kept)
                      .map(next -> cutTo(next, kept))
                      .map(Log::next);
    }

    private Log cutTo(Log next, List<StoredRecord> kept) {
        chunk.clear();
        chunk.addAll(kept);
        cutSeq = next.writeSeq();

        return publish(next);
    }

    private Result<Long> restarted(Log current, LogStart start, OwnerEpoch orderedBy) {
        return current.restartedAt(start)
                      .onSuccessRun(() -> marked(some(catchUpUnfinished(orderedBy))))
                      .map(next -> cutTo(next,
                                         List.of()))
                      .map(next -> released(next,
                                            current.index().entries()))
                      .map(Log::next);
    }

    private Unit marked(Option<LogMark> next) {
        mark = next;

        return unit();
    }

    private Unit closing() {
        var current = log;

        return current.closed()
               ? unit()
               : shut(current);
    }

    private Unit shut(Log current) {
        chunk.clear();
        publish(current.closedCopy());
        current.index().entries().forEach(this::release);

        return unit();
    }

    // --- Read ---
    private Result<Reading> readingOf(long fromOffset, Limits limits) {
        return locked(() -> Verify.ensure(fromOffset, Verify.Is::nonNegative, OFFSET_BELOW_ZERO)
                                  .flatMap(() -> openLog())
                                  .flatMap(current -> viewOf(current, fromOffset, limits)));
    }

    private Result<Reading> viewOf(Log current, long fromOffset, Limits limits) {
        return fromOffset < current.low()
               ? cursorExpired(fromOffset, current.low()).result()
               : success(Reading.reading(fromOffset, limits, blocksFrom(current, fromOffset), tailFrom(fromOffset)));
    }

    private static List<BlockIndexEntry> blocksFrom(Log current, long fromOffset) {
        return current.index()
                      .entries()
                      .stream()
                      .filter(entry -> entry.endOffset() >= fromOffset)
                      .toList();
    }

    private List<StoredRecord> tailFrom(long fromOffset) {
        return chunk.stream()
                    .filter(record -> record.offset() >= fromOffset)
                    .toList();
    }

    private Promise<ReadSlice> collect(Reading reading) {
        return gather(reading, reading.blocks(), List.of()).flatMap(records -> sliceOf(reading, records).async());
    }

    private static Result<ReadSlice> sliceOf(Reading reading, List<StoredRecord> records) {
        return ReadSlice.readSlice(reading.from(),
                                   records,
                                   records.isEmpty()
                                   ? reading.from()
                                   : records.getLast().offset() + 1);
    }

    private Promise<List<StoredRecord>> gather(Reading reading,
                                               List<BlockIndexEntry> pending,
                                               List<StoredRecord> taken) {
        var limits = reading.limits();

        return pending.isEmpty() || limits.reached(taken)
               ? Promise.success(limits.fill(taken, reading.tail(), reading.from()))
               : fetch(pending.getFirst(), reading.from()).flatMap(records -> gather(reading,
                                                                                     pending.subList(1, pending.size()),
                                                                                     limits.fill(taken,
                                                                                                 records,
                                                                                                 reading.from())));
    }

    /// A block the index lists but the instance no longer holds was released after the read took its snapshot, by a reclaim, the
    /// cap, a restart or `close`, the only deleters. An offset below the one the log starts at now has expired;
    /// `close` answers [PartitionStorageError.Closed]. At or above the start only a restart released the block, because the others
    /// move the start past every block they release.
    private Promise<List<StoredRecord>> fetch(BlockIndexEntry entry, long fromOffset) {
        return instance.get(entry.blockId())
                       .flatMap(found -> found.fold(() -> releasedBlock(fromOffset),
                                                    this::decoded));
    }

    private Promise<List<StoredRecord>> releasedBlock(long fromOffset) {
        var current = log;

        return current.closed()
               ? closed(StreamNames.uidText(streamUid), partition).promise()
               : fromOffset < current.low()
                 ? cursorExpired(fromOffset, current.low()).promise()
                 : readOvertakenByRestart(fromOffset).promise();
    }

    private Promise<List<StoredRecord>> decoded(byte[] bytes) {
        return StreamBlockCodec.decode(bytes)
                               .map(StreamBlock::records)
                               .async();
    }

    // --- Memory-only check ---
    private static Result<StorageInstance> memoryOnly(StorageInstance instance) {
        return Verify.ensure(instance,
                             MemoryPartitionStorage::allMemory,
                             found -> durableInstanceRefused(found.name(), levelsOf(found)));
    }

    private static boolean allMemory(StorageInstance instance) {
        var tiers = instance.tierInfo();

        return ! tiers.isEmpty() && tiers.stream()
                                         .allMatch(tier -> tier.level() == TierLevel.MEMORY);
    }

    private static String levelsOf(StorageInstance instance) {
        return instance.tierInfo()
                       .stream()
                       .map(tier -> tier.level()
                                        .name())
                       .toList()
                       .toString();
    }

    /// The state of the log between two operations; immutable. `low` is the first kept offset and `next` the next offset
    /// to assign. `bounds` is derived from the rest by [#log], the one place it is built, so it cannot disagree with them.
    private record Log(AnchorBlockIndex index,
                       int chunkBytes,
                       long low,
                       long next,
                       Option<OwnerEpoch> sealedEpoch,
                       Option<OwnerEpoch> lastEpoch,
                       long cutGeneration,
                       long writeSeq,
                       boolean closed,
                       LogBounds bounds) {
        static Result<Log> empty() {
            return log(AnchorBlockIndex.empty(), 0, 0, 0, none(), none(), 0, 0);
        }

        static Result<Log> log(AnchorBlockIndex index,
                               int chunkBytes,
                               long low,
                               long next,
                               Option<OwnerEpoch> sealedEpoch,
                               Option<OwnerEpoch> lastEpoch,
                               long cutGeneration,
                               long writeSeq) {
            return LogBounds.logBounds(low, sealedOffsetOf(index, low), next, next, lastEpoch, cutGeneration).map(bounds -> new Log(index,
                                                                                                                                    chunkBytes,
                                                                                                                                    low,
                                                                                                                                    next,
                                                                                                                                    sealedEpoch,
                                                                                                                                    lastEpoch,
                                                                                                                                    cutGeneration,
                                                                                                                                    writeSeq,
                                                                                                                                    false,
                                                                                                                                    bounds));
        }

        Result<Log> appended(StoredRecord record) {
            return log(index,
                       chunkBytes + record.payloadLength(),
                       low,
                       record.offset() + 1,
                       sealedEpoch,
                       some(record.epoch()),
                       cutGeneration,
                       writeSeq + 1);
        }

        /// The log with the chunk sealed as `entry`: its last record's epoch is now the sealed one.
        Result<Log> sealedWith(BlockIndexEntry entry, Option<OwnerEpoch> epoch) {
            return index.append(entry)
                        .flatMap(extended -> log(extended, 0, low, next, epoch, epoch, cutGeneration, writeSeq));
        }

        /// The log cut at `from`, its chunk now `kept`.
        Result<Log> cut(long from, List<StoredRecord> kept) {
            return log(index,
                       kept.stream().mapToInt(StoredRecord::payloadLength).sum(),
                       low,
                       from,
                       sealedEpoch,
                       kept.isEmpty()
                       ? sealedEpoch
                       : some(kept.getLast().epoch()),
                       cutGeneration + 1,
                       writeSeq);
        }

        /// The log emptied to begin at `start`.
        Result<Log> restartedAt(LogStart start) {
            return log(AnchorBlockIndex.empty(),
                       0,
                       start.lowOffset(),
                       start.lowOffset(),
                       start.lastEpoch(),
                       start.lastEpoch(),
                       cutGeneration + 1,
                       writeSeq);
        }

        /// The log without its first `count` blocks; its low offset is then the first remaining base, or the old sealed
        /// offset when none remains.
        Result<Log> withoutBlocks(int count) {
            var remaining = index.entries().subList(count,
                                                    index.entries().size());

            return AnchorBlockIndex.anchorBlockIndex(remaining).flatMap(trimmed -> log(trimmed,
                                                                                       chunkBytes,
                                                                                       lowOffsetAfter(remaining),
                                                                                       next,
                                                                                       sealedEpoch,
                                                                                       lastEpoch,
                                                                                       cutGeneration,
                                                                                       writeSeq));
        }

        private long lowOffsetAfter(List<BlockIndexEntry> remaining) {
            return remaining.isEmpty()
                   ? bounds.sealedOffset()
                   : remaining.getFirst()
                              .baseOffset();
        }

        Log closedCopy() {
            return new Log(index, chunkBytes, low, next, sealedEpoch, lastEpoch, cutGeneration, writeSeq, true, bounds);
        }

        private static long sealedOffsetOf(AnchorBlockIndex index, long low) {
            return index.entries()
                        .isEmpty()
                   ? low
                   : index.entries()
                          .getLast()
                          .endOffset() + 1;
        }
    }

    /// The most a read returns: `maxRecords` records or `maxBytes` of payload, but never fewer than one record.
    private record Limits(int maxRecords, int maxBytes) {
        static Result<Limits> limits(int maxRecords, int maxBytes) {
            return Result.all(Verify.ensure(maxRecords, Verify.Is::positive, LIMIT_NOT_POSITIVE),
                              Verify.ensure(maxBytes, Verify.Is::positive, LIMIT_NOT_POSITIVE))
                         .map(Limits::new);
        }

        boolean reached(List<StoredRecord> taken) {
            return taken.size() >= maxRecords || payloadBytes(taken) >= maxBytes;
        }

        /// `taken` followed by the `candidates` from `fromOffset` on that still fit.
        List<StoredRecord> fill(List<StoredRecord> taken, List<StoredRecord> candidates, long fromOffset) {
            var result = new ArrayList<>(taken);
            var bytes = payloadBytes(taken);

            for (var candidate : candidates) {
                if (candidate.offset() < fromOffset) {
                    continue;
                }

                if (!result.isEmpty() && (result.size() >= maxRecords || bytes + candidate.payloadLength() > maxBytes)) {
                    break;
                }

                result.add(candidate);
                bytes += candidate.payloadLength();
            }

            return List.copyOf(result);
        }

        private static long payloadBytes(List<StoredRecord> records) {
            return records.stream()
                          .mapToLong(StoredRecord::payloadLength)
                          .sum();
        }
    }

    /// What a read needs from the log, taken under the lock: the blocks that end at or after `from` and the open chunk's
    /// records from there.
    private record Reading(long from, Limits limits, List<BlockIndexEntry> blocks, List<StoredRecord> tail) {
        static Reading reading(long from, Limits limits, List<BlockIndexEntry> blocks, List<StoredRecord> tail) {
            return new Reading(from, limits, blocks, tail);
        }
    }
}
