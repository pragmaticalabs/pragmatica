// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.util.List;

import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.storage.StorageInstance;

/// STUB for the red-first commit of streams W1 P3: accepts everything, stores nothing, reports phantom offsets. Replaced
/// by the real implementation in the next commit.
public final class MemoryPartitionStorage implements PartitionStorage {
    public static final int DEFAULT_CHUNK_BYTES = 1 << 20;

    private MemoryPartitionStorage() {}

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
        return Result.success(new MemoryPartitionStorage());
    }

    @Override
    public Result<AppendResult> append(OwnerEpoch epoch, long timestampMs, byte[] payload) {
        return AppendResult.appendResult(0, 0);
    }

    @Override
    public Result<List<AppendResult>> appendBatch(OwnerEpoch epoch, List<RawRecord> records) {
        return Result.success(List.of());
    }

    @Override
    public Promise<Long> sync(long writeSeq) {
        return Promise.success(writeSeq);
    }

    @Override
    public Promise<ReadSlice> read(long fromOffset, int maxRecords, int maxBytes) {
        return ReadSlice.readSlice(fromOffset, List.of(), fromOffset).async();
    }

    @Override
    public Result<Long> truncateFrom(long fromOffset) {
        return Result.success(fromOffset);
    }

    @Override
    public Promise<Long> reclaimBefore(long floorOffset) {
        return Promise.success(floorOffset);
    }

    @Override
    public LogBounds bounds() {
        return new LogBounds(0, 0, 7, 7, Option.none(), 0);
    }

    @Override
    public void close() {}
}
