// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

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

    /// The live blocks, and `lowFloor`, the lowest offset while there is none.
    record Settled(AnchorBlockIndex index, long lowFloor) implements PartitionAnchor {
        static Settled settled(AnchorBlockIndex index, long lowFloor) {
            return new Settled(index, lowFloor);
        }
    }

    /// The log is being emptied to begin at `start`: whatever the log and the blocks of `index` still hold is discarded, and an open
    /// that finds this anchor finishes the discard before it answers.
    record Restarting(AnchorBlockIndex index, LogStart start) implements PartitionAnchor {
        static Restarting restarting(AnchorBlockIndex index, LogStart start) {
            return new Restarting(index, start);
        }
    }
}
