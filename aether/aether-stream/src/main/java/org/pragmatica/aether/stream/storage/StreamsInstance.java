// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.nio.file.Path;
import java.util.List;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.storage.LocalDiskTier;
import org.pragmatica.storage.MemoryTier;
import org.pragmatica.storage.MetadataStore;
import org.pragmatica.storage.RemoteTier;
import org.pragmatica.storage.StorageInstance;
import org.pragmatica.storage.StorageTier;
import org.pragmatica.storage.WritePolicy;

import static org.pragmatica.aether.stream.storage.PartitionStorageError.TierRefused.tierRefused;


/// The `streams` storage instance of the new path (streams spec 4.2), built ONLY from `MemoryTier`, `LocalDiskTier` and
/// `RemoteTier` (I-11, ruling Q12 (a): zero DHT writes). The tier level cannot carry this check: `DhtStorageTier` and
/// `RemoteTier` both report `TierLevel.REMOTE` (DhtStorageTier.java:204-205, RemoteTier.java:347-348), so the builder
/// names the three concrete types and refuses every other [StorageTier]. [AhsePartitionStorageFactory] accepts only an
/// instance built here, and the constructor is private, so no other path reaches it.
public final class StreamsInstance {
    private final StorageInstance instance;

    private StreamsInstance(StorageInstance instance) {
        this.instance = instance;
    }

    /// The instance over `tiers`, write-through, with its append logs under `logRoot`; the first tier that is not one of the
    /// three allowed types refuses the build.
    public static Result<StreamsInstance> streamsInstance(String name,
                                                          List<StorageTier> tiers,
                                                          MetadataStore metadataStore,
                                                          Path logRoot) {
        return allowed(tiers).map(allowedTiers -> StorageInstance.storageInstance(name,
                                                                                  allowedTiers,
                                                                                  metadataStore,
                                                                                  WritePolicy.WRITE_THROUGH,
                                                                                  Option.some(logRoot)))
                      .map(StreamsInstance::new);
    }

    /// The instance the partition storages of this stream path read and write through.
    StorageInstance storage() {
        return instance;
    }

    private static Result<List<StorageTier>> allowed(List<StorageTier> tiers) {
        return firstRefused(tiers).fold(() -> Result.success(tiers),
                                        tier -> tierRefused(tier.getClass().getName()).result());
    }

    private static Option<StorageTier> firstRefused(List<StorageTier> tiers) {
        return Option.from(tiers.stream().filter(tier -> !isAllowed(tier)).findFirst());
    }

    private static boolean isAllowed(StorageTier tier) {
        return tier instanceof MemoryTier || tier instanceof LocalDiskTier || tier instanceof RemoteTier;
    }
}
