// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.benchmark;

import java.util.List;
import java.util.stream.IntStream;

import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.stream.storage.AppendResult;
import org.pragmatica.aether.stream.storage.PartitionStorage;
import org.pragmatica.aether.stream.storage.RawRecord;
import org.pragmatica.lang.Contract;


/// A [PartitionStorage] driven to its durable point: the commit is `sync(writeSeq)`, which for the AHSE storage is the
/// log's group commit and for the memory storage is immediate (a memory stream is not durable).
final class StoragePartition implements BenchPartition {
    private static final OwnerEpoch EPOCH = OwnerEpoch.ownerEpoch(1L, 1L).unwrap();

    private final PartitionStorage storage;

    private StoragePartition(PartitionStorage storage) {
        this.storage = storage;
    }

    static StoragePartition storagePartition(PartitionStorage storage) {
        return new StoragePartition(storage);
    }

    @Override
    public Commit append(byte[] payload, long timestamp) {
        return commitOf(storage.append(EPOCH, timestamp, payload).unwrap());
    }

    @Override
    public Commit appendBatch(List<byte[]> payloads, long[] timestamps) {
        var records = IntStream.range(0,
                                      payloads.size())
                               .mapToObj(i -> RawRecord.rawRecord(timestamps[i],
                                                                  payloads.get(i)))
                               .toList();

        return commitOf(storage.appendBatch(EPOCH, records).unwrap().getLast());
    }

    private Commit commitOf(AppendResult result) {
        return () -> synced(result);
    }

    private long synced(AppendResult result) {
        storage.sync(result.writeSeq()).await().unwrap();

        return result.offset();
    }

    @Override
    @Contract
    public void close() {
        storage.close();
    }
}
