// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.util.List;
import java.util.Set;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.RingView;
import org.pragmatica.dht.api.RingViewStore;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.storage.BlockId;

import static org.pragmatica.dht.holder.HolderError.BlockFileMissing.blockFileMissing;
import static org.pragmatica.dht.holder.HolderError.CheckpointDamaged.checkpointDamaged;
import static org.pragmatica.dht.holder.HolderError.General.JOURNAL_WITHOUT_VIEW;
import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.Result.unitResult;


/// Boot and restart replay of one partition's holder (D9b map section 2, steps 4-6, without the anchor, which is
/// D9b-2's): the holder state is re-derived from the journal a [BlockStore] was opened over, and from nothing else.
///
/// 1. The first record is the genesis VIEW. An empty journal at boot gets one: the constructor's view, applied through
///    the D-I9 fence and appended forced. A non-empty journal's views win over the constructor's (G5); an empty journal
///    at restart is refused ([HolderError.General#JOURNAL_WITHOUT_VIEW]), because the state would come from memory.
/// 2. Every later record is folded in order through the SAME [HolderState] transitions the regions use, and a VIEW
///    through the same fresh [RingViewStore] fence, so the rebuilt fence refuses every view older than the last one.
///    Replay never consults Core KV, so it never lowers the holder below its durable view or prefix (D-L3, D4-N1).
/// 3. Every live block is reached through its entry ([BlockStore#exists]); a missing file is
///    [HolderError.BlockFileMissing] and the holder stays down. No directory is scanned, so a file with no entry is
///    never seen (C-D9-LAYOUT-1).
///
/// Why this is the state the holder acknowledged: every region whose result is visible forces its record before it
/// returns (G11), and all records share one order (G1), so a crash loses at most an unacknowledged suffix and the fold
/// is the state after a prefix of the committed regions (map F5).
final class HolderReplay {
    private static final Cause SNAPSHOT_RECORD_IN_TAIL = checkpointDamaged("the journal tail",
                                                                           "a snapshot-only record follows the snapshot");

    private HolderReplay() {}

    /// The replayed state and the D-I9 fence rebuilt with it.
    record Replayed(HolderState state, RingViewStore views) {
        static Replayed replayed(HolderState state, RingViewStore views) {
            return new Replayed(state, views);
        }

        Replayed withState(HolderState next) {
            return replayed(next, views);
        }
    }

    /// The state `store`'s journal holds for holder `self`, every live block reached; `genesis` starts an empty journal.
    static Result<Replayed> replayed(NodeId self, Option<RingView> genesis, BlockStore store) {
        return store.replayed()
                    .isEmpty()
               ? started(genesis, store)
               : folded(self, store.replayed()).flatMap(replayed -> reached(replayed, store));
    }

    private static Result<Replayed> started(Option<RingView> genesis, BlockStore store) {
        return genesis.toResult(JOURNAL_WITHOUT_VIEW)
                      .flatMap(HolderReplay::fencedGenesis)
                      .flatMap(replayed -> journaledGenesis(replayed, store));
    }

    /// The genesis VIEW is forced before the holder exists, so no later record can precede it.
    private static Result<Replayed> journaledGenesis(Replayed replayed, BlockStore store) {
        return store.journal(StateRecord.View.view(replayed.state().view()))
                    .map(_ -> replayed);
    }

    private static Result<Replayed> fencedGenesis(RingView genesis) {
        var views = RingViewStore.ringViewStore();

        return views.applyView(genesis)
                    .map(view -> Replayed.replayed(HolderState.genesis(view),
                                                   views));
    }

    private static Result<Replayed> folded(NodeId self, List<StateRecord> records) {
        return genesisOf(records.getFirst()).flatMap(start -> foldedAfter(self,
                                                                          start,
                                                                          records.subList(1, records.size())));
    }

    private static Result<Replayed> genesisOf(StateRecord first) {
        return first instanceof StateRecord.View view
               ? fencedGenesis(view.view())
               : JOURNAL_WITHOUT_VIEW.result();
    }

    private static Result<Replayed> foldedAfter(NodeId self, Replayed start, List<StateRecord> records) {
        var replayed = success(start);

        for (var record : records) {
            replayed = replayed.flatMap(current -> applied(self, current, record));
        }

        return replayed;
    }

    /// One record through the transition its region commits.
    private static Result<Replayed> applied(NodeId self, Replayed current, StateRecord record) {
        var state = current.state();

        return switch (record) {
            case StateRecord.Put put -> success(current.withState(state.withLive(put.blockId(), put.stamp())));
            case StateRecord.Bump bump -> success(current.withState(state.withLive(bump.blockId(), bump.stamp())));
            case StateRecord.Drop drop -> success(current.withState(state.withDropped(drop.blockId())));
            case StateRecord.Delete delete -> success(current.withState(state.withDelete(self, delete.mutation())));
            case StateRecord.IncarnationClose close -> success(current.withState(state.withIncarnation(self,
                                                                                                       close.nextInc())));
            case StateRecord.Collect collect -> success(current.withState(state.withCollected(collect.target())));
            case StateRecord.View view -> current.views().applyView(view.view()).map(state::withView).map(current::withState);
            case StateRecord.Peer peer -> success(current.withState(state.withPeerPrefix(peer.node(), peer.prefix())));
            case StateRecord.Tomb _, StateRecord.DelStamp _ -> SNAPSHOT_RECORD_IN_TAIL.result();
        };
    }

    private static Result<Replayed> reached(Replayed replayed, BlockStore store) {
        return everyFileReached(replayed.state().live().keySet(),
                                store).map(_ -> replayed);
    }

    /// One block at a time, stopping at the first missing file, so the cause is that block's [HolderError.BlockFileMissing].
    private static Result<Unit> everyFileReached(Set<BlockId> live, BlockStore store) {
        return live.stream()
                   .reduce(Result.unitResult(),
                           (reached, blockId) -> reached.flatMap(_ -> fileOf(blockId, store)),
                           HolderReplay::bothReached);
    }

    /// The combiner of the sequential reduce in [#everyFileReached]; the first missing file is the cause.
    private static Result<Unit> bothReached(Result<Unit> first, Result<Unit> second) {
        return first.flatMap(_ -> second);
    }

    private static Result<Unit> fileOf(BlockId blockId, BlockStore store) {
        return store.exists(blockId)
                    .flatMap(exists -> present(blockId, exists));
    }

    private static Result<Unit> present(BlockId blockId, boolean exists) {
        return exists
               ? unitResult()
               : blockFileMissing(blockId).result();
    }
}
