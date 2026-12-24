// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.DelSeq;
import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.dht.api.RingView;
import org.pragmatica.storage.BlockId;


/// One record of a partition's holder journal (D9b-1, ruling G1): every change to a [HolderState] field is one record,
/// all in one log per partition, so the log's order is the one total order of the holder's committed changes (map F5).
/// Replay folds the records in order through the same [HolderState] transitions the regions use. In-process only; the
/// journal frame is the one durable form ([StampJournal]).
public sealed interface StateRecord {
    /// A record the holder writes through [BlockStore#journal]: the changes that write no block payload. PUT, BUMP and
    /// DROP are written by the block calls themselves ([BlockStore#put], [BlockStore#bump], [BlockStore#drop]).
    sealed interface Direct extends StateRecord {}

    /// Block `blockId` is stored at `stamp` (HolderReceivePut, HolderApplyRepair).
    record Put(BlockId blockId, GcStamp stamp) implements StateRecord {
        public static Put put(BlockId blockId, GcStamp stamp) {
            return new Put(blockId, stamp);
        }
    }

    /// The stamp of the stored block `blockId` rose to `stamp` (D2-N1).
    record Bump(BlockId blockId, GcStamp stamp) implements StateRecord {
        public static Bump bump(BlockId blockId, GcStamp stamp) {
            return new Bump(blockId, stamp);
        }
    }

    /// Block `blockId` is no longer listed: the repair undo's inverse of its PUT.
    record Drop(BlockId blockId) implements StateRecord {
        public static Drop drop(BlockId blockId) {
            return new Drop(blockId);
        }
    }

    /// The delete at `delSeq` of block `blockId` in sweep `gcStamp` (HolderApplyDelete). It implies the DROP of the block
    /// when it covers the block's live stamp ([#covers]).
    record Delete(BlockId blockId, DelSeq delSeq, GcStamp gcStamp) implements Direct {
        public static Delete delete(BlockId blockId, DelSeq delSeq, GcStamp gcStamp) {
            return new Delete(blockId, delSeq, gcStamp);
        }

        public static Delete delete(StorageMutation.Delete mutation) {
            return delete(mutation.blockId(), mutation.delSeq(), mutation.gcStamp());
        }

        /// DP:418, the one rule for both the holder's live map and the store's listing: a live copy at a stamp not above
        /// the delete's is dropped by it.
        public boolean covers(GcStamp liveStamp) {
            return liveStamp.compareTo(gcStamp) <= 0;
        }

        public StorageMutation.Delete mutation() {
            return StorageMutation.Delete.delete(delSeq, blockId, gcStamp);
        }
    }

    /// The holder crossed into incarnation `nextInc` (HolderApplyIncarnationClose).
    record IncarnationClose(long nextInc) implements Direct {
        public static IncarnationClose incarnationClose(long nextInc) {
            return new IncarnationClose(nextInc);
        }
    }

    /// Tombstones up to `target` are collected (HolderCollectTombstones).
    record Collect(DelSeq target) implements Direct {
        public static Collect collect(DelSeq target) {
            return new Collect(target);
        }
    }

    /// The holder adopted `view`, in full (HolderApplyRingView, genesis; ruling G5).
    record View(RingView view) implements Direct {
        public static View view(RingView view) {
            return new View(view);
        }
    }

    /// Peer `node` reported applied prefix `prefix` (HolderApplyRepair; ruling G4 (b)). Appended unforced: it becomes
    /// durable with the next forced record.
    record Peer(NodeId node, DelSeq prefix) implements Direct {
        public static Peer peer(NodeId node, DelSeq prefix) {
            return new Peer(node, prefix);
        }
    }

    /// The active tombstone of block `blockId`: written only into a generation's snapshot by compaction (C-D9B-2 G6),
    /// never appended after it.
    record Tomb(BlockId blockId, Tombstone tombstone) implements StateRecord {
        public static Tomb tomb(BlockId blockId, Tombstone tombstone) {
            return new Tomb(blockId, tombstone);
        }

        public static Tomb tomb(BlockId blockId, DelSeq delSeq, GcStamp gcStamp) {
            return tomb(blockId, Tombstone.tombstone(delSeq, gcStamp));
        }
    }

    /// The stamp of one uncollected delete of the current incarnation, in index order after the collection floor: written
    /// only into a generation's snapshot by compaction (C-D9B-2 G6, G7), never appended after it.
    record DelStamp(GcStamp stamp) implements StateRecord {
        public static DelStamp delStamp(GcStamp stamp) {
            return new DelStamp(stamp);
        }
    }
}
