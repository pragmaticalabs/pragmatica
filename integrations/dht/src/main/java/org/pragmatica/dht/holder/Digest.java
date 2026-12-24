// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.util.Map;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.DelSeq;
import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.dht.api.RingVersion;
import org.pragmatica.storage.BlockId;


/// One holder's partition digest (the model's `Digest` message, DP:429-431): its ring version, its gap-free applied
/// delete prefix, and every block it holds live with that block's stamp and payload. In-process only; no wire form.
public record Digest(NodeId from, RingVersion ringVersion, DelSeq delSeq, Map<BlockId, LiveBlock> live) {
    public Digest {
        live = Map.copyOf(live);
    }

    public static Digest digest(NodeId from, RingVersion ringVersion, DelSeq delSeq, Map<BlockId, LiveBlock> live) {
        return new Digest(from, ringVersion, delSeq, live);
    }

    /// One live block of a digest: its stamp and its payload.
    public record LiveBlock(GcStamp stamp, byte[] payload) {
        public static LiveBlock liveBlock(GcStamp stamp, byte[] payload) {
            return new LiveBlock(stamp, payload);
        }
    }
}
