// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.util.List;

import org.pragmatica.lang.Result;


/// What a reclaim below a floor removes: the `dropped` blocks (every block that ends below the floor; a block that holds the
/// floor or anything above it stays whole), the `remaining` index, and the low floor once they are gone.
record Reclaim(List<BlockIndexEntry> dropped, AnchorBlockIndex remaining, long lowFloor) {
    static Result<Reclaim> reclaim(SealedExtent current, long floor) {
        var entries = current.index().entries();
        var dropped = entries.stream().filter(entry -> entry.endOffset() < floor).toList();
        var kept = entries.stream().filter(entry -> entry.endOffset() >= floor).toList();

        return AnchorBlockIndex.anchorBlockIndex(kept)
                               .map(index -> new Reclaim(dropped, index, lowFloorAfter(current, dropped)));
    }

    private static long lowFloorAfter(SealedExtent current, List<BlockIndexEntry> dropped) {
        return dropped.isEmpty()
               ? current.lowFloor()
               : dropped.getLast().endOffset() + 1;
    }
}
