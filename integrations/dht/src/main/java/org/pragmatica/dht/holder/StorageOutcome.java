// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.util.Set;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.DelSeq;
import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.storage.BlockId;


/// What an applied [StorageMutation] did. A mutation the holder refuses is a [HolderError] instead.
public sealed interface StorageOutcome {
    /// The put is stored, or was already present (the model's `PutAck`): acknowledged at `effStamp`.
    record PutAck(BlockId blockId, GcStamp reqGcStamp, GcStamp effStamp) implements StorageOutcome {
        public static PutAck putAck(BlockId blockId, GcStamp reqGcStamp, GcStamp effStamp) {
            return new PutAck(blockId, reqGcStamp, effStamp);
        }
    }

    /// The delete at `delSeq` is applied and is the holder's new applied prefix.
    record DeleteApplied(DelSeq delSeq) implements StorageOutcome {
        public static DeleteApplied deleteApplied(DelSeq delSeq) {
            return new DeleteApplied(delSeq);
        }
    }

    /// The holder crossed into incarnation `nextInc`.
    record IncarnationCrossed(long nextInc) implements StorageOutcome {
        public static IncarnationCrossed incarnationCrossed(long nextInc) {
            return new IncarnationCrossed(nextInc);
        }
    }

    /// The digest from `from` is applied: its prefix is recorded as `peerPrefix` and the blocks in `adopted` are now live.
    record Repaired(NodeId from, DelSeq peerPrefix, Set<BlockId> adopted) implements StorageOutcome {
        public Repaired {
            adopted = Set.copyOf(adopted);
        }

        public static Repaired repaired(NodeId from, DelSeq peerPrefix, Set<BlockId> adopted) {
            return new Repaired(from, peerPrefix, adopted);
        }
    }

    /// Tombstones up to `gcFloor` are collected; the holder's collected stamp rose with them.
    record Collected(DelSeq gcFloor) implements StorageOutcome {
        public static Collected collected(DelSeq gcFloor) {
            return new Collected(gcFloor);
        }
    }
}
