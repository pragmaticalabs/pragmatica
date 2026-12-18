// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;

import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.COUNT_BELOW_ZERO;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.OFFSET_BELOW_ZERO;


/// The six bounds of a partition's log, read as ONE value so they cannot disagree (streams spec 4.1):
/// `(lowOffset, sealedOffset, durableOffset, highOffset, lastEpoch, cutGeneration)`.
///
/// `lastEpoch` is none for a log that never held a record: [OwnerEpoch] refuses a "no owner yet" placeholder (I-9), so
/// absence is an [Option], never a sentinel.
public record LogBounds(long lowOffset,
                        long sealedOffset,
                        long durableOffset,
                        long highOffset,
                        Option<OwnerEpoch> lastEpoch,
                        long cutGeneration) {
    /// Every offset and the cut generation are at least 0. Their order is not checked here: whether each bound is an
    /// inclusive or an exclusive edge belongs to the log that reports them.
    public static Result<LogBounds> logBounds(long lowOffset,
                                              long sealedOffset,
                                              long durableOffset,
                                              long highOffset,
                                              Option<OwnerEpoch> lastEpoch,
                                              long cutGeneration) {
        return Result.all(offset(lowOffset),
                          offset(sealedOffset),
                          offset(durableOffset),
                          offset(highOffset),
                          Verify.ensure(cutGeneration, Verify.Is::nonNegative, COUNT_BELOW_ZERO))
                     .map((low, sealed, durable, high, generation) -> new LogBounds(low,
                                                                                    sealed,
                                                                                    durable,
                                                                                    high,
                                                                                    lastEpoch,
                                                                                    generation));
    }

    private static Result<Long> offset(long value) {
        return Verify.ensure(value, Verify.Is::nonNegative, OFFSET_BELOW_ZERO);
    }
}
