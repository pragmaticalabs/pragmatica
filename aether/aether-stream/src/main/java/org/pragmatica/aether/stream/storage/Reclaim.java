// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.util.List;

import org.pragmatica.lang.Result;


/// What a reclaim below a floor removes: the `dropped` blocks (every block that ends below the floor; a block that holds the
/// floor or anything above it stays whole), the `remaining` index, and the low floor once they are gone.
///
/// The last block is never dropped, even when it ends below the floor. The anchor holds the block index and nothing else, so
/// an empty index would forget where the sealed range ended: after a restart the log would accept an append at an offset that
/// was already served, and a read below the old low offset would be an empty success instead of an expired cursor (N-11). The
/// cost is at most one retained block per partition `[marked guess: the alternative is a floor field in the anchor frame,
/// a P1 format change]`.
record Reclaim(List<BlockIndexEntry> dropped, AnchorBlockIndex remaining, long lowFloor) {
    static Result<Reclaim> reclaim(SealedExtent current, long floor) {
        var entries = current.index().entries();
        var cut = Math.min(endingBelow(entries, floor),
                           Math.max(entries.size() - 1, 0));
        var dropped = entries.subList(0, cut);

        return AnchorBlockIndex.anchorBlockIndex(entries.subList(cut, entries.size())).map(index -> new Reclaim(dropped,
                                                                                                                index,
                                                                                                                lowFloorAfter(current,
                                                                                                                              dropped)));
    }

    /// The index is ordered, so the blocks that end below the floor are a prefix.
    private static int endingBelow(List<BlockIndexEntry> entries, long floor) {
        return (int) entries.stream()
                            .filter(entry -> entry.endOffset() < floor)
                            .count();
    }

    private static long lowFloorAfter(SealedExtent current, List<BlockIndexEntry> dropped) {
        return dropped.isEmpty()
               ? current.lowFloor()
               : dropped.getLast()
                        .endOffset() + 1;
    }
}
