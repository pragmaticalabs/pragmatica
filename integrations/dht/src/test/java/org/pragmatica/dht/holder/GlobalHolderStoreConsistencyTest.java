// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.dht.holder.BlockStore.InMemoryBlockStore;
import org.pragmatica.dht.holder.Digest.LiveBlock;
import org.pragmatica.dht.holder.StorageOutcome.Repaired;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.storage.BlockId;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.holder.HolderFixtures.A;
import static org.pragmatica.dht.holder.HolderFixtures.B;
import static org.pragmatica.dht.holder.HolderFixtures.C;
import static org.pragmatica.dht.holder.HolderFixtures.block;
import static org.pragmatica.dht.holder.HolderFixtures.bytes;
import static org.pragmatica.dht.holder.HolderFixtures.deleteOf;
import static org.pragmatica.dht.holder.HolderFixtures.digestFrom;
import static org.pragmatica.dht.holder.HolderFixtures.gs;
import static org.pragmatica.dht.holder.HolderFixtures.putOf;
import static org.pragmatica.dht.holder.HolderFixtures.succeeded;
import static org.pragmatica.dht.holder.HolderFixtures.view;

/// The class invariant of [GlobalHolder]: after every region returns, the block store holds a payload for block b iff
/// the committed state lists b live, at the same stamp. Each test fails one store call of one region; the table of
/// every `store.` call and what it leaves is oss `s58/facts-d4fix1.md`.
class GlobalHolderStoreConsistencyTest {
    private static final Set<org.pragmatica.consensus.NodeId> ABC = Set.of(A, B, C);

    /// A store that fails the named calls without effect and otherwise writes through to `inner`: puts and bumps of the
    /// named blocks, and the DELETE records of the named blocks.
    record FailingStore(InMemoryBlockStore inner,
                        Set<BlockId> failPut,
                        Set<BlockId> failBump,
                        Set<BlockId> failDelete) implements BlockStore {
        static FailingStore failingStore(InMemoryBlockStore inner,
                                         Set<BlockId> failPut,
                                         Set<BlockId> failBump,
                                         Set<BlockId> failDelete) {
            return new FailingStore(inner, failPut, failBump, failDelete);
        }

        @Override
        public Result<Unit> put(BlockId blockId, byte[] payload, GcStamp stamp) {
            return failPut.contains(blockId)
                   ? HolderError.BlockMissing.blockMissing(blockId).result()
                   : inner.put(blockId, payload, stamp);
        }

        @Override
        public Result<Unit> bump(BlockId blockId, GcStamp stamp) {
            return failBump.contains(blockId)
                   ? HolderError.BlockMissing.blockMissing(blockId).result()
                   : inner.bump(blockId, stamp);
        }

        @Override
        public Result<Unit> drop(BlockId blockId) {
            return inner.drop(blockId);
        }

        @Override
        public Result<byte[]> read(BlockId blockId) {
            return inner.read(blockId);
        }

        @Override
        public Result<Unit> journal(StateRecord.Direct record) {
            return record instanceof StateRecord.Delete delete && failDelete.contains(delete.blockId())
                   ? HolderError.BlockMissing.blockMissing(delete.blockId()).result()
                   : inner.journal(record);
        }

        @Override
        public List<StateRecord> replayed() {
            return inner.replayed();
        }

        @Override
        public Result<Boolean> exists(BlockId blockId) {
            return inner.exists(blockId);
        }

        @Override
        public Result<BlockStore> reopened() {
            return inner.reopened();
        }

        @Override
        public Result<Unit> quiesced() {
            return inner.quiesced();
        }

        @Override
        public Option<Checkpoint> checkpoint() {
            return inner.checkpoint();
        }

        @Override
        public boolean compactionDue() {
            return inner.compactionDue();
        }

        @Override
        public Result<Unit> compacted(HolderState state) {
            return inner.compacted(state);
        }
    }

    private static GlobalHolder holderOver(BlockStore store) {
        return GlobalHolder.globalHolder(A, view(1, 1, ABC), store).unwrap();
    }

    private static FailingStore failing(InMemoryBlockStore inner, Set<BlockId> put, Set<BlockId> bump, Set<BlockId> delete) {
        return FailingStore.failingStore(inner, put, bump, delete);
    }

    /// Item 1, `storeAdopted` (a later put fails): the payloads the earlier puts stored must not outlive the failed region.
    @Test
    void applyRepair_leavesNoPayload_whenALaterPutOfTheSameRepairFails() {
        var inner = BlockStore.inMemoryBlockStore();
        var holder = holderOver(failing(inner, Set.of(block("z")), Set.of(), Set.of()));
        var live = new HashMap<BlockId, LiveBlock>();

        live.put(block("y"), LiveBlock.liveBlock(gs(1), bytes("y")));
        live.put(block("z"), LiveBlock.liveBlock(gs(1), bytes("z")));

        assertThat(holder.applyStorageMutation(digestFrom(B, 1, 0, live)).isFailure()).isTrue();
        assertThat(holder.state().live()).isEmpty();
        assertThat(inner.blocks()).as("store after the failed repair").isEmpty();
    }

    /// Item 1, "a Delete of a non-live stored block": after the failed repair the delete of y finds no payload to leave behind.
    @Test
    void applyDelete_leavesNoPayload_afterARepairThatFailedPartWay() {
        var inner = BlockStore.inMemoryBlockStore();
        var holder = holderOver(failing(inner, Set.of(block("z")), Set.of(), Set.of()));
        var live = new HashMap<BlockId, LiveBlock>();

        live.put(block("y"), LiveBlock.liveBlock(gs(1), bytes("y")));
        live.put(block("z"), LiveBlock.liveBlock(gs(1), bytes("z")));
        holder.applyStorageMutation(digestFrom(B, 1, 0, live));

        succeeded(holder.applyStorageMutation(deleteOf(1, "y", 1)));

        assertThat(holder.state().tombstone(block("y")).isPresent()).isTrue();
        assertThat(inner.stored(block("y")).isPresent()).as("y after the delete").isFalse();
        assertThat(inner.blocks()).as("store after the delete").isEmpty();
    }

    /// Item 1, `storeAdopted` (the first put fails): nothing was written, the repair is refused whole.
    @Test
    void applyRepair_leavesStoreAndStateUnchanged_whenTheOnlyPutFails() {
        var inner = BlockStore.inMemoryBlockStore();
        var holder = holderOver(failing(inner, Set.of(block("z")), Set.of(), Set.of()));
        var before = holder.state();

        assertThat(holder.applyStorageMutation(digestFrom(B, 1, 0, Map.of(block("z"), LiveBlock.liveBlock(gs(1), bytes("z"))))).isFailure()).isTrue();
        assertThat(holder.state()).isEqualTo(before);
        assertThat(inner.blocks()).isEmpty();
    }

    /// Item 1, `storeNew` (the put fails): nothing stored, nothing live.
    @Test
    void receivePut_storesNothingAndGoesNotLive_whenThePutFails() {
        var inner = BlockStore.inMemoryBlockStore();
        var holder = holderOver(failing(inner, Set.of(block("x")), Set.of(), Set.of()));

        assertThat(holder.applyStorageMutation(putOf("x", 1, 1)).isFailure()).isTrue();
        assertThat(holder.state().live()).isEmpty();
        assertThat(inner.blocks()).isEmpty();
    }

    /// Item 1, `bumpThenAck` (the bump fails): the block keeps the stamp the state lists.
    @Test
    void receivePut_keepsStoredAndLiveStamp_whenTheBumpFails() {
        var inner = BlockStore.inMemoryBlockStore();
        var holder = holderOver(failing(inner, Set.of(), Set.of(block("x")), Set.of()));

        succeeded(holder.applyStorageMutation(putOf("x", 1, 1)));
        succeeded(holder.applyRingView(view(1, 2, ABC)));

        assertThat(holder.applyStorageMutation(putOf("x", 1, 1)).isFailure()).isTrue();
        assertThat(holder.state().liveStamp(block("x")).unwrap()).isEqualTo(gs(1));
        assertThat(inner.stored(block("x")).unwrap().stamp()).isEqualTo(gs(1));
    }

    /// Item 1, `recordDelete` (the DELETE record, which drops the covered block, fails): the block stays stored and live,
    /// the delete is not recorded.
    @Test
    void applyDelete_keepsBlockLiveAndStoredAndRecordsNothing_whenTheDeleteRecordFails() {
        var inner = BlockStore.inMemoryBlockStore();
        var holder = holderOver(failing(inner, Set.of(), Set.of(), Set.of(block("x"))));

        succeeded(holder.applyStorageMutation(putOf("x", 1, 1)));

        assertThat(holder.applyStorageMutation(deleteOf(1, "x", 1)).isFailure()).isTrue();
        assertThat(holder.state().liveStamp(block("x")).unwrap()).isEqualTo(gs(1));
        assertThat(holder.state().tombstone(block("x")).isPresent()).isFalse();
        assertThat(inner.stored(block("x")).unwrap().stamp()).isEqualTo(gs(1));
    }

    /// Item 3 of v4165a (verifier probe): one corrupt block among good ones: the good are adopted, the corrupt one is neither
    /// live nor stored.
    @Test
    void applyRepair_adoptsGoodBlocks_skipsCorruptOne_whenOneOfSeveralDoesNotHash() {
        var store = BlockStore.inMemoryBlockStore();
        var holder = holderOver(store);
        var live = new HashMap<BlockId, LiveBlock>();

        live.put(block("g1"), LiveBlock.liveBlock(gs(1), bytes("g1")));
        live.put(block("g2"), LiveBlock.liveBlock(gs(1), bytes("g2")));
        live.put(block("bad"), LiveBlock.liveBlock(gs(1), bytes("not-bad")));

        var repaired = (Repaired) succeeded(holder.applyStorageMutation(digestFrom(B, 1, 0, live)));

        assertThat(repaired.adopted()).containsExactlyInAnyOrder(block("g1"), block("g2"));
        assertThat(holder.state().live()).containsOnlyKeys(block("g1"), block("g2"));
        assertThat(store.stored(block("bad")).isPresent()).isFalse();
        assertThat(store.blocks()).containsOnlyKeys(block("g1"), block("g2"));
    }
}
