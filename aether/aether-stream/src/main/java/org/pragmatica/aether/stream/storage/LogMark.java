// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.util.HexFormat;

import org.pragmatica.aether.slice.stream.OwnerEpoch;


/// Why a partition's log does not count as a copy of the partition, kept durably beside the log ([PartitionStorage#mark]).
///
/// [PartitionStorage#restartAt] sets it, on every durable tier before the first byte of the log goes, and only
/// [PartitionStorage#catchUpFinished] removes it. A log whose mark this build cannot read is a marked log.
public sealed interface LogMark {
    /// The log was restarted on the decision of `orderedBy`, and has not yet been filled again from the partition's records.
    record CatchUpUnfinished(OwnerEpoch orderedBy) implements LogMark {
        static CatchUpUnfinished catchUpUnfinished(OwnerEpoch orderedBy) {
            return new CatchUpUnfinished(orderedBy);
        }
    }

    /// A mark of a version or a reason this build does not know. `hexImage` is its persisted form, which every later anchor write
    /// repeats unchanged.
    record Unrecognized(String hexImage) implements LogMark {
        static Unrecognized unrecognized(byte[] image) {
            return new Unrecognized(HexFormat.of().formatHex(image));
        }

        byte[] image() {
            return HexFormat.of().parseHex(hexImage);
        }
    }
}
