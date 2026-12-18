// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.util.List;

import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;


/// The storage facade of ONE stream partition (streams spec 4.1): the owner appends under its [OwnerEpoch], readers
/// read slices, and the sealed tail is reclaimed. The sealed form of a range of records is a [StreamBlock]
/// ([StreamBlockCodec]); the ordered block list of a partition is its [AnchorBlockIndex].
///
/// Streams Wave 1 lane P1 defines the contract and the two persisted formats only; nothing implements or calls it yet.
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
    Promise<ReadSlice> read(long fromOffset, int maxRecords, int maxBytes);

    /// Cuts the log from `fromOffset` (inclusive) up; resolves with the new high offset.
    Result<Long> truncateFrom(long fromOffset);

    /// Reclaims sealed data below `floorOffset`; resolves with the new low offset.
    Promise<Long> reclaimBefore(long floorOffset);

    /// An atomic snapshot of the six bounds: `(lowOffset, sealedOffset, durableOffset, highOffset, lastEpoch,
    /// cutGeneration)`.
    LogBounds bounds();

    @Contract
    @Override
    void close();
}
