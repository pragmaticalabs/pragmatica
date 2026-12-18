// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.storage.BlockId;

import static org.pragmatica.dht.holder.HolderError.BlockMissing.blockMissing;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Result.unitResult;


/// The holder's port to its stored blocks: a block's payload with its stamp, written durably. [GlobalHolder] calls it
/// inside an atomic region, before the region's state change and before any acknowledgement, so what it acknowledged
/// is stored. D9 implements it over the local disk tier; [#inMemoryBlockStore] is the in-memory port D4 runs over.
public interface BlockStore {
    /// Store `payload` as block `blockId` at `stamp`, replacing any copy.
    Result<Unit> put(BlockId blockId, byte[] payload, GcStamp stamp);
    /// Raise the stored stamp of block `blockId` to `stamp`; [HolderError.BlockMissing] when it is not stored.
    Result<Unit> bump(BlockId blockId, GcStamp stamp);
    /// Drop block `blockId`; dropping an absent block succeeds.
    Result<Unit> drop(BlockId blockId);
    /// The payload of block `blockId`; [HolderError.BlockMissing] when it is not stored.
    Result<byte[]> read(BlockId blockId);

    static InMemoryBlockStore inMemoryBlockStore() {
        return InMemoryBlockStore.inMemoryBlockStore(new ConcurrentHashMap<>());
    }

    /// One stored block: its payload and its stamp.
    record StoredBlock(byte[] payload, GcStamp stamp) {
        public static StoredBlock storedBlock(byte[] payload, GcStamp stamp) {
            return new StoredBlock(payload, stamp);
        }
    }

    /// The block store over a map. Payloads are copied in and out, so a caller's array never aliases a stored block.
    record InMemoryBlockStore(ConcurrentMap<BlockId, StoredBlock> blocks) implements BlockStore {
        public static InMemoryBlockStore inMemoryBlockStore(ConcurrentMap<BlockId, StoredBlock> blocks) {
            return new InMemoryBlockStore(blocks);
        }

        @Override
        public Result<Unit> put(BlockId blockId, byte[] payload, GcStamp stamp) {
            blocks.put(blockId,
                       StoredBlock.storedBlock(payload.clone(), stamp));

            return unitResult();
        }

        @Override
        public Result<Unit> bump(BlockId blockId, GcStamp stamp) {
            return option(blocks.computeIfPresent(blockId,
                                                  (_, stored) -> StoredBlock.storedBlock(stored.payload(),
                                                                                         stamp))).toResult(blockMissing(blockId))
                         .mapToUnit();
        }

        @Override
        public Result<Unit> drop(BlockId blockId) {
            blocks.remove(blockId);

            return unitResult();
        }

        @Override
        public Result<byte[]> read(BlockId blockId) {
            return stored(blockId).map(stored -> stored.payload()
                                                       .clone())
                         .toResult(blockMissing(blockId));
        }

        /// The stored block, if any: payload and stamp, for inspection.
        public Option<StoredBlock> stored(BlockId blockId) {
            return option(blocks.get(blockId));
        }
    }
}
