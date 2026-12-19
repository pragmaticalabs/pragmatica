// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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


/// Boot and restart replay of one partition's holder (D9b map section 2, steps 4-6): the holder state is re-derived from
/// the checkpoint and journal a [BlockStore] was opened over, and from nothing else.
///
/// 0. With a checkpoint (C-D9B-2 G2, G6), the state starts from the anchor and its generation's snapshot, the inverse of
///    [HolderState#snapshot]: the anchor's view through a fresh D-I9 fence, the snapshot's PUT, TOMB, DSTAMP and PEER
///    records into the maps and the delete-stamp list, the anchor's prefix, floor and collected stamp as they are. Any
///    other kind inside the snapshot is [HolderError.CheckpointDamaged]. The records after the snapshot then fold as in
///    step 2, and an empty tail is the checkpoint's state. Steps 1 and 2 below are the path without a checkpoint.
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

    private static final Cause NON_SNAPSHOT_RECORD = checkpointDamaged("the generation snapshot",
                                                                       "it holds a record no snapshot is written with");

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

    /// The state `store`'s checkpoint and journal hold for holder `self`, every live block reached; `genesis` starts an
    /// empty journal without a checkpoint.
    static Result<Replayed> replayed(NodeId self, Option<RingView> genesis, BlockStore store) {
        return store.checkpoint()
                    .fold(() -> journaled(self, genesis, store),
                          checkpoint -> checkpointed(self, checkpoint, store));
    }

    private static Result<Replayed> journaled(NodeId self, Option<RingView> genesis, BlockStore store) {
        return store.replayed()
                    .isEmpty()
               ? started(genesis, store)
               : folded(self, store.replayed()).flatMap(replayed -> reached(replayed, store));
    }

    private static Result<Replayed> checkpointed(NodeId self, BlockStore.Checkpoint checkpoint, BlockStore store) {
        return restored(checkpoint).flatMap(start -> foldedAfter(self,
                                                                 start,
                                                                 store.replayed()))
                       .flatMap(replayed -> reached(replayed, store));
    }

    /// The anchor's view through a fresh fence, then the state the anchor and the snapshot hold.
    private static Result<Replayed> restored(BlockStore.Checkpoint checkpoint) {
        var views = RingViewStore.ringViewStore();

        return views.applyView(checkpoint.anchor().view())
                    .flatMap(view -> snapshotState(checkpoint, view))
                    .map(state -> Replayed.replayed(state, views));
    }

    private static Result<HolderState> snapshotState(BlockStore.Checkpoint checkpoint, RingView view) {
        return checkpoint.snapshot()
                         .stream()
                         .allMatch(HolderReplay::snapshotKind)
               ? success(stateOf(checkpoint.anchor(), view, checkpoint.snapshot()))
               : NON_SNAPSHOT_RECORD.result();
    }

    private static boolean snapshotKind(StateRecord record) {
        return record instanceof StateRecord.Put || record instanceof StateRecord.Tomb || record instanceof StateRecord.DelStamp || record instanceof StateRecord.Peer;
    }

    /// A key written twice keeps its later record; a snapshot is written with each key once ([HolderState#snapshot]).
    private static HolderState stateOf(PartitionCheckpointAnchor anchor, RingView view, List<StateRecord> snapshot) {
        return HolderState.holderState(view,
                                       ofKind(snapshot, StateRecord.Put.class).collect(Collectors.toMap(StateRecord.Put::blockId,
                                                                                                        StateRecord.Put::stamp,
                                                                                                        (_, later) -> later)),
                                       ofKind(snapshot, StateRecord.Tomb.class).collect(Collectors.toMap(StateRecord.Tomb::blockId,
                                                                                                         StateRecord.Tomb::tombstone,
                                                                                                         (_, later) -> later)),
                                       anchor.appliedDelPrefix(),
                                       ofKind(snapshot, StateRecord.DelStamp.class).map(StateRecord.DelStamp::stamp)
                                             .toList(),
                                       ofKind(snapshot, StateRecord.Peer.class).collect(Collectors.toMap(StateRecord.Peer::node,
                                                                                                         StateRecord.Peer::prefix,
                                                                                                         (_, later) -> later)),
                                       anchor.gcFloor(),
                                       anchor.collectedGcStamp());
    }

    private static <T extends StateRecord> Stream<T> ofKind(List<StateRecord> records, Class<T> kind) {
        return records.stream()
                      .filter(kind::isInstance)
                      .map(kind::cast);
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
            case StateRecord.View view -> current.views().applyView(view.view()).map(adopted -> state.withView(self,
                                                                                                               adopted)).map(current::withState);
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
