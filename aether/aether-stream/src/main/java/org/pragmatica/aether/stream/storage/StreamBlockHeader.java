// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.aether.stream.storage.PartitionStorageError.RecordCountTooLarge;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;

import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.PARTITION_BELOW_ZERO;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.STRIDE_NOT_POSITIVE;


/// The fixed head of a sealed block: which partition's records it holds, the inclusive offset range `[baseOffset,
/// endOffset]`, the largest record timestamp, and the stride of the block's sparse mini-index (one entry per
/// `miniIndexStride` records, stored so a block stays readable if the stride a writer picks changes).
///
/// The record count is the range's size and is not stored: one fact, one place.
public record StreamBlockHeader(StreamUid streamUid,
                                int partition,
                                long baseOffset,
                                long endOffset,
                                long maxTimestampMs,
                                int miniIndexStride) {
    /// `0 <= baseOffset <= endOffset`, the range holds at most [Integer#MAX_VALUE] records, `partition >= 0` and
    /// `miniIndexStride >= 1`. Fails fast with the first violation as a single typed cause: a block decode reports it as
    /// it is.
    public static Result<StreamBlockHeader> streamBlockHeader(StreamUid streamUid,
                                                              int partition,
                                                              long baseOffset,
                                                              long endOffset,
                                                              long maxTimestampMs,
                                                              int miniIndexStride) {
        return Verify.ensure(partition, Verify.Is::nonNegative, PARTITION_BELOW_ZERO)
                     .flatMap(() -> Verify.ensure(miniIndexStride, Verify.Is::positive, STRIDE_NOT_POSITIVE))
                     .flatMap(() -> countable(baseOffset, endOffset))
                     .map(() -> new StreamBlockHeader(streamUid,
                                                      partition,
                                                      baseOffset,
                                                      endOffset,
                                                      maxTimestampMs,
                                                      miniIndexStride));
    }

    /// The number of records the range holds.
    public int recordCount() {
        return (int)(endOffset - baseOffset + 1);
    }

    private static Result<Long> countable(long baseOffset, long endOffset) {
        return OffsetRange.distance(baseOffset, endOffset).flatMap(distance -> Verify.ensure(distance,
                                                                                             Verify.Is::lessThan,
                                                                                             (long) Integer.MAX_VALUE,
                                                                                             RecordCountTooLarge.FACTORY));
    }
}
