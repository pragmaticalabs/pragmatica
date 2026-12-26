// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.util.List;

import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;


/// The storage facade of ONE stream partition (streams spec 4.1): the owner appends under its [OwnerEpoch], readers
/// read slices, and the sealed tail is reclaimed. The sealed form of a range of records is a [StreamBlock]
/// ([StreamBlockCodec]); the ordered block list of a partition is its [AnchorBlockIndex].
///
/// [AhsePartitionStorage] and [MemoryPartitionStorage] implement it; no stream engine calls it yet.
///
/// Who calls what. These are the caller's rules; an implementation is not able to check all of them:
/// - Only the partition's owner appends.
/// - A caller of [#truncateFrom] does not append until its Promise has resolved ([AhsePartitionStorage] refuses such an
///   append with [PartitionStorageError.CutPending]).
/// - Whoever seals ([AhsePartitionStorage#seal], not a member here) seals at or below the committed offset only, and passes
///   the committed offset it holds itself (the owner: the one it committed; a follower: the one it learned from the owner),
///   never its log end: a durable record is not yet a committed one, and a sealed record is not cut any more.
///   Exception: [MemoryPartitionStorage] also seals a full chunk on append, without a committed offset, so a later cut
///   below that seal is refused with [PartitionStorageError.TruncateBelowSealed].
/// - [#close] does not wait. The caller awaits the Promises of the seals, reclaims, cuts and restarts it started before it
///   opens the partition again: a write or a delete of one still running can otherwise discard what the new opening holds.
///
/// Synchronous members fail with a typed [PartitionStorageError] or a storage cause as `Result`; members that wait for a
/// disk or a tier answer with `Promise`.
public interface PartitionStorage extends AutoCloseable {
    /// Appends one record at the log's next offset under `epoch`.
    Result<AppendResult> append(OwnerEpoch epoch, long timestampMs, byte[] payload);
    /// Appends `records` in order, at consecutive offsets, under `epoch`.
    Result<List<AppendResult>> appendBatch(OwnerEpoch epoch, List<RawRecord> records);
    /// Resolves with the write sequence now durable, once `writeSeq` (an [AppendResult#writeSeq()]) is.
    Promise<Long> sync(long writeSeq);
    /// Up to `maxRecords` records, or `maxBytes` of payload, starting at `fromOffset`.
    ///
    /// An open does not search the log: damage in the middle of it is noticed at the first read of it, and until then the copy
    /// counts by its end.
    Promise<ReadSlice> read(long fromOffset, int maxRecords, int maxBytes);
    /// Cuts the log from `fromOffset` (inclusive) up; resolves with the new high offset.
    Promise<Long> truncateFrom(long fromOffset);
    /// Reclaims sealed data below `floorOffset`; resolves with the new low offset.
    Promise<Long> reclaimBefore(long floorOffset);
    /// Discards every record, sealed ones included, and begins the log again at `lowOffset`; resolves with the next offset, which is
    /// `lowOffset`. `lastEpoch` is the epoch of the record before it, none when the caller does not know one; `restartAt(0,
    /// none(), orderedBy)` is a full discard. A write not yet synced is not confirmed any more, and the cut generation moves on.
    ///
    /// The caller does not append until the Promise has resolved. [AhsePartitionStorage] keeps the new start across a reopen; after
    /// a failure once the discard has begun it refuses appends, reads, seals, cuts and reclaims with
    /// [PartitionStorageError.RestartUnfinished], until a restart succeeds. [MemoryPartitionStorage] keeps nothing across a reopen.
    ///
    /// It destroys records, so only a committed decision may order it: `orderedBy` is the epoch of the committed start the caller acts
    /// on. A node that merely opens its log again may not call it, whatever it finds there.
    ///
    /// It may be ordered only when
    /// 1. the committed start of the owner lies above everything this copy holds;
    /// 2. committed retention has passed everything this copy holds; or
    /// 3. a full catch-up replaces the copy, after its removal from the in-sync set has been applied.
    ///
    /// In all three the copy is outside the applied in-sync set, answers no probe and stays outside until the catch-up is done.
    ///
    /// The log is marked [LogMark.CatchUpUnfinished] with `orderedBy` from this call on, durably before the first byte goes, and
    /// across a reopen, until [#catchUpFinished]. While [#mark] answers a mark this copy is no ISR member and answers no probe: what
    /// it lacks was discarded, and says nothing about what was committed. The storage keeps the mark and refuses nothing because of
    /// it; its caller holds the copy back.
    Promise<Long> restartAt(long lowOffset, Option<OwnerEpoch> lastEpoch, OwnerEpoch orderedBy);
    /// Why this log does not count as a copy of the partition, none when it does. A mark this build cannot read is a mark.
    Option<LogMark> mark();
    /// Removes the mark, durably on every durable tier before the Promise resolves: the caller has filled the log again from the
    /// partition's records. A log without a mark succeeds too. No other member removes a mark;
    /// [#restartAt] replaces one, also one this build cannot read, with its own.
    ///
    /// [PartitionStorageError.MarkUnrecognized] refuses to remove a mark this build cannot read. After any other failure [#mark]
    /// still answers it, but a tier may hold the removal already, so a reopen may find the log without a mark.
    Promise<Unit> catchUpFinished();
    /// An atomic snapshot of the six bounds: `(lowOffset, sealedOffset, durableOffset, highOffset, lastEpoch,
    /// cutGeneration)`.
    LogBounds bounds();

    @Contract
    @Override
    void close();
}
