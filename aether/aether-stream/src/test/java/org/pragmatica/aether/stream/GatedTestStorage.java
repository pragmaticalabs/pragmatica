// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import java.nio.file.Path;
import java.util.List;

import org.pragmatica.lang.Option;
import org.pragmatica.storage.AnchorRetention;
import org.pragmatica.storage.AppendLog;
import org.pragmatica.storage.MemoryTier;
import org.pragmatica.storage.MetadataStore;
import org.pragmatica.storage.StorageInstance;
import org.pragmatica.storage.WritePolicy;
import org.pragmatica.storage.WriterGate;

/// A storage instance whose logs, under `dir`, hold their permits of `gate`: what a node gives its stream manager.
final class GatedTestStorage {
    private static final int ONE_MB = 1 << 20;

    private GatedTestStorage() {}

    static StorageInstance gatedStorage(Path dir, WriterGate gate) {
        return StorageInstance.storageInstance("streams",
                                               List.of(MemoryTier.memoryTier(ONE_MB)),
                                               MetadataStore.inMemoryMetadataStore("streams"),
                                               WritePolicy.WRITE_THROUGH,
                                               Option.some(dir),
                                               AppendLog.TornTailSink.logOnly(),
                                               _ -> {},
                                               ONE_MB,
                                               AnchorRetention.DEFAULT,
                                               gate);
    }
}
