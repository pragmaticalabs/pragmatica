// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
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


/// The holder's port to its stored blocks and its journal: a block's payload with its stamp, and every change to the
/// holder's state as one [StateRecord] of one ordered journal (D9b-1, ruling G1), written durably. [GlobalHolder] calls it
/// inside an atomic region, before the region's state change and before any acknowledgement, so what it acknowledged
/// is stored. The records a store was opened over ([#replayed]) are what boot and restart replay. D9 implements it over
/// the local disk tier; [#inMemoryBlockStore] is the in-memory port D4 runs over.
public interface BlockStore {
    /// Store `payload` as block `blockId` at `stamp`, replacing any copy, and record it (PUT).
    Result<Unit> put(BlockId blockId, byte[] payload, GcStamp stamp);
    /// Raise the stored stamp of block `blockId` to `stamp` (BUMP); [HolderError.BlockMissing] when it is not stored.
    Result<Unit> bump(BlockId blockId, GcStamp stamp);
    /// Drop block `blockId` (DROP); dropping an absent block succeeds and records nothing. A store over files forces the
    /// record before it unlinks the file; an unlink failure the tier contract does not list (a timeout, an interrupt, any
    /// unlisted exception) is [HolderError.OutcomeUnknown] (C-D9B-UNLINK, am2).
    Result<Unit> drop(BlockId blockId);
    /// The payload of block `blockId`; [HolderError.BlockMissing] when it is not stored.
    Result<byte[]> read(BlockId blockId);
    /// Record `record` in order after every earlier record; a DELETE that covers a stored block drops it.
    Result<Unit> journal(StateRecord.Direct record);
    /// The records the store's journal held when the store was opened, in order, after the checkpoint's snapshot when
    /// there is one ([#checkpoint]).
    List<StateRecord> replayed();
    /// Whether the payload of block `blockId` exists, judged by the payload itself and not by any record (replay's
    /// reach of an entry, C-D9-LAYOUT-1).
    Result<Boolean> exists(BlockId blockId);
    /// Every tier call this store issued has settled, a timed-out one included; the retryable
    /// [HolderError.StoreNotQuiesced] when one has not within the store's bound (C-D9B-UNLINK.am1). Restart calls it
    /// before [#reopened], so no late call of this store lands after the replay.
    Result<Unit> quiesced();
    /// The store opened again over the same durable data, after this one is closed: its [#replayed] is what that data
    /// holds now (G11). This store is not used again.
    Result<BlockStore> reopened();
    /// The checkpoint the store was opened over: the newest anchor and its generation's snapshot records, after which
    /// [#replayed] holds the generation's tail; none when no compaction ever committed (C-D9B-2 G2, G6).
    Option<Checkpoint> checkpoint();
    /// Whether the journal's tail has outgrown its snapshot enough to compact (C-D9B-MECH G10); asked after each region.
    boolean compactionDue();
    /// Fold the journal into a new generation whose snapshot is `state`, then commit it with the generation's anchor
    /// (C-D9B-2; map section 3). `state` must be what the journal holds: the holder calls it under its monitor, after a
    /// region committed.
    Result<Unit> compacted(HolderState state);

    static InMemoryBlockStore inMemoryBlockStore() {
        return InMemoryBlockStore.inMemoryBlockStore(new ConcurrentHashMap<>());
    }

    /// A committed generation's anchor and the records of its snapshot, in order.
    record Checkpoint(PartitionCheckpointAnchor anchor, List<StateRecord> snapshot) {
        public static Checkpoint checkpoint(PartitionCheckpointAnchor anchor, List<StateRecord> snapshot) {
            return new Checkpoint(anchor, List.copyOf(snapshot));
        }
    }

    /// One stored block: its payload and its stamp.
    record StoredBlock(byte[] payload, GcStamp stamp) {
        public static StoredBlock storedBlock(byte[] payload, GcStamp stamp) {
            return new StoredBlock(payload, stamp);
        }
    }

    /// The block store over a map, with its journal as a list shared by every reopening. Payloads are copied in and out,
    /// so a caller's array never aliases a stored block.
    record InMemoryBlockStore(ConcurrentMap<BlockId, StoredBlock> blocks,
                              List<StateRecord> records,
                              List<StateRecord> replayed) implements BlockStore {
        public static InMemoryBlockStore inMemoryBlockStore(ConcurrentMap<BlockId, StoredBlock> blocks) {
            return inMemoryBlockStore(blocks, Collections.synchronizedList(new ArrayList<>()));
        }

        /// The store over `blocks` whose journal is `records`, opened now: it replays what `records` holds.
        public static InMemoryBlockStore inMemoryBlockStore(ConcurrentMap<BlockId, StoredBlock> blocks,
                                                            List<StateRecord> records) {
            return new InMemoryBlockStore(blocks, records, List.copyOf(records));
        }

        @Override
        public Result<Unit> put(BlockId blockId, byte[] payload, GcStamp stamp) {
            blocks.put(blockId,
                       StoredBlock.storedBlock(payload.clone(), stamp));

            return recorded(StateRecord.Put.put(blockId, stamp));
        }

        @Override
        public Result<Unit> bump(BlockId blockId, GcStamp stamp) {
            return option(blocks.computeIfPresent(blockId,
                                                  (_, stored) -> StoredBlock.storedBlock(stored.payload(),
                                                                                         stamp))).toResult(blockMissing(blockId))
                         .flatMap(_ -> recorded(StateRecord.Bump.bump(blockId, stamp)));
        }

        @Override
        public Result<Unit> drop(BlockId blockId) {
            return option(blocks.remove(blockId)).fold(() -> unitResult(), _ -> recorded(StateRecord.Drop.drop(blockId)));
        }

        @Override
        public Result<byte[]> read(BlockId blockId) {
            return stored(blockId).map(stored -> stored.payload()
                                                       .clone())
                         .toResult(blockMissing(blockId));
        }

        @Override
        public Result<Unit> journal(StateRecord.Direct record) {
            return switch (record) {
                case StateRecord.Delete delete -> deleted(delete);
                case StateRecord.IncarnationClose _, StateRecord.Collect _, StateRecord.View _, StateRecord.Peer _ -> recorded(record);
            };
        }

        private Result<Unit> deleted(StateRecord.Delete delete) {
            stored(delete.blockId()).filter(stored -> delete.covers(stored.stamp()))
                  .onPresent(_ -> blocks.remove(delete.blockId()));

            return recorded(delete);
        }

        private Result<Unit> recorded(StateRecord record) {
            records.add(record);

            return unitResult();
        }

        @Override
        public List<StateRecord> replayed() {
            return replayed;
        }

        @Override
        public Result<Boolean> exists(BlockId blockId) {
            return Result.success(blocks.containsKey(blockId));
        }

        /// No tier, so nothing is ever in flight.
        @Override
        public Result<Unit> quiesced() {
            return unitResult();
        }

        @Override
        public Result<BlockStore> reopened() {
            return Result.success(inMemoryBlockStore(blocks, records));
        }

        /// The in-memory journal is never compacted: it lives only as long as the process, so it has no generations, no
        /// anchor and no checkpoint (the D4 port; compaction is the durable store's, [GlobalBlockStore]).
        @Override
        public Option<Checkpoint> checkpoint() {
            return Option.none();
        }

        @Override
        public boolean compactionDue() {
            return false;
        }

        @Override
        public Result<Unit> compacted(HolderState state) {
            return unitResult();
        }

        /// The stored block, if any: payload and stamp, for inspection.
        public Option<StoredBlock> stored(BlockId blockId) {
            return option(blocks.get(blockId));
        }
    }
}
