// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import org.pragmatica.lang.Option;


/// What a partition's durable anchor says ([PartitionAnchorCodec] is its persisted form).
sealed interface PartitionAnchor {
    /// The sealed blocks the anchor names: the live ones, or for a [Restarting] the ones to delete.
    AnchorBlockIndex index();

    /// The first persisted form, still read and no longer written: an index alone. With no block indexed, the lowest offset is the
    /// one of the log's first record.
    record IndexOnly(AnchorBlockIndex index) implements PartitionAnchor {
        static IndexOnly indexOnly(AnchorBlockIndex index) {
            return new IndexOnly(index);
        }
    }

    /// The live blocks, and `lowFloor`, the lowest offset while there is none. `mark` is the one the last restart set, until
    /// its catch-up is finished.
    record Settled(AnchorBlockIndex index, long lowFloor, Option<LogMark> mark) implements PartitionAnchor {
        static Settled settled(AnchorBlockIndex index, long lowFloor, Option<LogMark> mark) {
            return new Settled(index, lowFloor, mark);
        }
    }

    /// The log is being emptied to begin at `start`: whatever the log and the blocks of `index` still hold is discarded, and an open
    /// that finds this anchor finishes the discard before it answers. `mark` stays on the emptied log.
    record Restarting(AnchorBlockIndex index, LogStart start, LogMark mark) implements PartitionAnchor {
        static Restarting restarting(AnchorBlockIndex index, LogStart start, LogMark mark) {
            return new Restarting(index, start, mark);
        }
    }
}
