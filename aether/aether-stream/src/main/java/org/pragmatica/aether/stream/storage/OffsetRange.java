// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;

import static org.pragmatica.aether.stream.storage.PartitionStorageError.EndBeforeBase.endBeforeBase;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.OFFSET_BELOW_ZERO;


/// The one check of an inclusive offset range `[base, end]`, shared by the block header and the index entry.
final class OffsetRange {
    private OffsetRange() {}

    /// `end - base` when `0 <= base <= end`. The distance, not the count: `end - base + 1` overflows for the widest range.
    static Result<Long> distance(long base, long end) {
        return Verify.ensure(base, Verify.Is::nonNegative, OFFSET_BELOW_ZERO)
                     .flatMap(checked -> Verify.ensure(end,
                                                       Verify.Is::greaterThanOrEqualTo,
                                                       checked,
                                                       value -> endBeforeBase(checked, value)))
                     .map(checkedEnd -> checkedEnd - base);
    }
}
