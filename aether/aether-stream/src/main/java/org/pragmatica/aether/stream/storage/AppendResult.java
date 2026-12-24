// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;

import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.COUNT_BELOW_ZERO;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.OFFSET_BELOW_ZERO;


/// What an append reports: the `offset` the record was given and the `writeSeq` that [PartitionStorage#sync(long)]
/// waits on.
public record AppendResult(long offset, long writeSeq) {
    public static Result<AppendResult> appendResult(long offset, long writeSeq) {
        return Result.all(Verify.ensure(offset, Verify.Is::nonNegative, OFFSET_BELOW_ZERO),
                          Verify.ensure(writeSeq, Verify.Is::nonNegative, COUNT_BELOW_ZERO))
                     .map(AppendResult::new);
    }
}
