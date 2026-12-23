// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.nio.file.Path;
import java.util.List;

import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.storage.LocalDiskTier;
import org.pragmatica.storage.MemoryTier;
import org.pragmatica.storage.MetadataStore;
import org.pragmatica.storage.StorageInstance;
import org.pragmatica.storage.StorageTier;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// The benchmark module's door to the new storage path. It sits in the product package because
/// [AhsePartitionStorage#open], its seal and [StreamsInstance#storage] are package-private; no product visibility changes.
public final class BenchStores {
    private static final StreamUid UID = StreamUid.streamUid(0x1111L, 0x2222L);
    private static final long DISK_BYTES = 4L << 30;

    private BenchStores() {}

    /// A `streams` instance over `root` (blocks and logs beside each other): one `LocalDiskTier`, plus a `MemoryTier` in front
    /// of it when `memoryTierBytes` is positive. A second call over the same root is a restart over the surviving volumes.
    public static Volume volume(Path root, long memoryTierBytes) {
        var disk = LocalDiskTier.localDiskTier(root.resolve("blocks"), DISK_BYTES).unwrap().open().unwrap();
        Option<MemoryTier> memory = memoryTierBytes > 0
                                    ? some(MemoryTier.memoryTier(memoryTierBytes))
                                    : none();
        var tiers = memory.map(front -> List.<StorageTier> of(front, disk)).or(List.of(disk));
        var streams = StreamsInstance.streamsInstance("streams",
                                                      tiers,
                                                      MetadataStore.inMemoryMetadataStore("streams"),
                                                      root.resolve("logs"))
                                     .unwrap();

        return new Volume(streams.storage(), memory);
    }

    /// An instance with only a memory tier, as a memory stream uses.
    public static StorageInstance memoryInstance(long bytes) {
        return StorageInstance.storageInstance("memory", List.<StorageTier> of(MemoryTier.memoryTier(bytes)));
    }

    public static PartitionStorage memoryStorage(StorageInstance instance, int partition, long maxBytes) {
        return MemoryPartitionStorage.memoryPartitionStorage(instance, UID, partition, maxBytes).unwrap();
    }

    /// Seals `storage` (which must come from [Volume#open]) up to `toOffset` inclusive: one block. The harness has one copy
    /// and seals only what it has appended, so `toOffset` is also the committed offset it passes.
    public static Promise<BlockIndexEntry> seal(PartitionStorage storage, long toOffset) {
        return ((AhsePartitionStorage) storage).seal(toOffset, toOffset);
    }

    public record Volume(StorageInstance storage, Option<MemoryTier> memory) {
        public PartitionStorage open(int partition) {
            return AhsePartitionStorage.open(storage, UID, partition)
                                       .await()
                                       .unwrap();
        }

        /// Bytes the memory tier holds now; 0 without one.
        public long memoryBytes() {
            return memory.map(MemoryTier::usedBytes)
                         .or(0L);
        }

        @Contract
        public void shutdown() {
            storage.shutdown();
        }
    }
}
