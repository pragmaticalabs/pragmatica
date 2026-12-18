// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.util.List;

import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;

import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.NEXT_OFFSET_BELOW_FROM;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.OFFSET_BELOW_ZERO;


/// What a read returns: the `records` found from `fromOffset` and the `nextOffset` to ask for next. An empty slice is a
/// slice: `nextOffset` then says where the reader stands.
public record ReadSlice(long fromOffset, List<StoredRecord> records, long nextOffset) {
    public ReadSlice {
        records = List.copyOf(records);
    }

    /// `fromOffset` is at least 0 and `nextOffset` is not below it.
    public static Result<ReadSlice> readSlice(long fromOffset, List<StoredRecord> records, long nextOffset) {
        return Verify.ensure(fromOffset, Verify.Is::nonNegative, OFFSET_BELOW_ZERO)
                     .flatMap(from -> Verify.ensure(nextOffset,
                                                    Verify.Is::greaterThanOrEqualTo,
                                                    from,
                                                    NEXT_OFFSET_BELOW_FROM))
                     .map(next -> new ReadSlice(fromOffset, records, next));
    }
}
