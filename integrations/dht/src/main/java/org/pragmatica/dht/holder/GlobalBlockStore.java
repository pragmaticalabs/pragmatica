// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.pragmatica.dht.Partition;
import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.storage.BlockId;
import org.pragmatica.storage.StorageTier;

import static org.pragmatica.dht.holder.HolderError.BlockMissing.blockMissing;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Result.unitResult;


/// The `dht-global` block store (stub: compile-only, in memory, no journal, no await; the real one lands with the fix commit).
public final class GlobalBlockStore implements BlockStore {
    private final ConcurrentMap<BlockId, GcStamp> stamps = new ConcurrentHashMap<>();
    private final StorageTier disk;

    private GlobalBlockStore(StorageTier disk) {
        this.disk = disk;
    }

    /// The store of `partition` over `tiers`, its stamp journal under `journalDirectory`, each tier call awaited at most
    /// `callTimeout`.
    public static Result<GlobalBlockStore> globalBlockStore(Partition partition,
                                                            Path journalDirectory,
                                                            List<StorageTier> tiers,
                                                            TimeSpan callTimeout) {
        return Result.success(new GlobalBlockStore(tiers.getFirst()));
    }

    /// The same over exactly one disk-role tier of any type, with the journal's forcer injectable: the seam of tests.
    static Result<GlobalBlockStore> globalBlockStore(Partition partition,
                                                     Path journalDirectory,
                                                     StorageTier disk,
                                                     TimeSpan callTimeout,
                                                     StampJournal.Forcer forcer) {
        return Result.success(new GlobalBlockStore(disk));
    }

    /// The stamp of block `blockId`, as the journal holds it.
    public Option<GcStamp> stampOf(BlockId blockId) {
        return option(stamps.get(blockId));
    }

    @Override
    public Result<Unit> put(BlockId blockId, byte[] payload, GcStamp stamp) {
        stamps.put(blockId, stamp);

        return unitResult();
    }

    @Override
    public Result<Unit> bump(BlockId blockId, GcStamp stamp) {
        return option(stamps.computeIfPresent(blockId, (_, _) -> stamp)).toResult(blockMissing(blockId))
                     .mapToUnit();
    }

    @Override
    public Result<Unit> drop(BlockId blockId) {
        stamps.remove(blockId);

        return unitResult();
    }

    @Override
    public Result<byte[]> read(BlockId blockId) {
        return blockMissing(blockId).result();
    }
}
