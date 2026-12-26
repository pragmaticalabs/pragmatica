// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import org.pragmatica.lang.Option;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// What a partition storage knows of its sealed side, as ONE immutable value so a reader never sees the index and the
/// anchor version disagree: the in-memory mirror of the anchor block index, the version the anchor was last written at
/// (or burned at, see [AhsePartitionStorage]), and `lowFloor`, the lowest readable offset while the index is empty. `isBurned`
/// says that an anchor write failed since the last one that succeeded: a restart may find an anchor other than `index`.
/// `mark` is the one every anchor written from this extent carries on.
///
/// The factory is total: the index is a validated [AnchorBlockIndex] already, and a version or floor has no invariant of
/// its own to check here.
record SealedExtent(AnchorBlockIndex index, long anchorVersion, long lowFloor, Option<LogMark> mark, boolean isBurned) {
    static SealedExtent sealedExtent(AnchorBlockIndex index, long anchorVersion, long lowFloor, Option<LogMark> mark) {
        return new SealedExtent(index, anchorVersion, lowFloor, mark, false);
    }

    /// The lowest readable offset: the first block's base, or the floor when no block is indexed.
    long lowOffset() {
        return index.entries()
                    .isEmpty()
               ? lowFloor
               : index.entries()
                      .getFirst()
                      .baseOffset();
    }

    /// The highest sealed offset, `lowFloor - 1` when no block is indexed (`-1` for a log that never sealed).
    long sealedEnd() {
        return index.entries()
                    .isEmpty()
               ? lowFloor - 1
               : index.entries()
                      .getLast()
                      .endOffset();
    }

    /// Whether this extent says something else about the data than `seen` did. A burned version alone does not: it moves the
    /// anchor version and neither the index nor the floor. Nor does the mark, which says nothing about a record.
    boolean movedOnFrom(SealedExtent seen) {
        return lowFloor != seen.lowFloor || !index.equals(seen.index);
    }

    /// This extent with the anchor version consumed up to `version`: a failed anchor write may be visible on some tier at
    /// that version, so the next write must not reuse it with another value.
    SealedExtent burned(long version) {
        return new SealedExtent(index, Math.max(anchorVersion, version), lowFloor, mark, true);
    }

    SealedExtent marked(LogMark next) {
        return new SealedExtent(index, anchorVersion, lowFloor, some(next), isBurned);
    }

    SealedExtent unmarked() {
        return new SealedExtent(index, anchorVersion, lowFloor, none(), isBurned);
    }
}
