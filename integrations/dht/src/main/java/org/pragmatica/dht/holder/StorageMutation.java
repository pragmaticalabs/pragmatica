// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import org.pragmatica.dht.api.DelSeq;
import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.dht.api.RingVersion;
import org.pragmatica.storage.BlockId;


/// Every change to a holder's stored data, applied only through [GlobalHolder#applyStorageMutation]. In-process only;
/// no wire form. Ring views, crash and restart are not storage mutations and have their own entry points.
public sealed interface StorageMutation {
    /// A client's put of one block (the model's `PutBlock`, DP:368-400): addressed to `ringVersion`, at the client's
    /// sweep stamp `gcStamp`.
    record Put(RingVersion ringVersion, GcStamp gcStamp, BlockId blockId, byte[] payload) implements StorageMutation {
        public static Put put(RingVersion ringVersion, GcStamp gcStamp, BlockId blockId, byte[] payload) {
            return new Put(ringVersion, gcStamp, blockId, payload);
        }
    }

    /// One delete of the ring's delete order (the model's `DeleteEvent`, DP:403-421) at position `delSeq`, issued in
    /// sweep `gcStamp`.
    record Delete(DelSeq delSeq, BlockId blockId, GcStamp gcStamp) implements StorageMutation {
        public static Delete delete(DelSeq delSeq, BlockId blockId, GcStamp gcStamp) {
            return new Delete(delSeq, blockId, gcStamp);
        }
    }

    /// The close of incarnation `prevInc` after its delete `lastIdx`; deletes continue under `nextInc` (DP:353-366).
    record IncarnationClose(long prevInc, long lastIdx, long nextInc) implements StorageMutation {
        public static IncarnationClose incarnationClose(long prevInc, long lastIdx, long nextInc) {
            return new IncarnationClose(prevInc, lastIdx, nextInc);
        }
    }

    /// A peer's digest to repair from (DP:438-468).
    record Repair(Digest digest) implements StorageMutation {
        public static Repair repair(Digest digest) {
            return new Repair(digest);
        }
    }

    /// Collect the tombstones up to `target` of the current incarnation (DP:470-495).
    record Collect(DelSeq target) implements StorageMutation {
        public static Collect collect(DelSeq target) {
            return new Collect(target);
        }
    }
}
