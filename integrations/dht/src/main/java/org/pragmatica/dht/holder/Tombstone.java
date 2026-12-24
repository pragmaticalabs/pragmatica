// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import org.pragmatica.dht.api.DelSeq;
import org.pragmatica.dht.api.GcStamp;


/// The tombstone of a deleted block (the model's `hTombs` entry, DhtDataPlane.tla): the delete that wrote it and that
/// delete's sweep stamp. A put at or below `gcStamp` is stale (DP:378); a collection at or above `delSeq` drops it.
public record Tombstone(DelSeq delSeq, GcStamp gcStamp) {
    public static Tombstone tombstone(DelSeq delSeq, GcStamp gcStamp) {
        return new Tombstone(delSeq, gcStamp);
    }
}
