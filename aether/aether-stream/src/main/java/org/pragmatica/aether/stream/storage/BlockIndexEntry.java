// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import org.pragmatica.lang.Result;
import org.pragmatica.storage.BlockId;


/// One sealed block of a partition as its anchor block index records it (streams spec 4.2, ruling C-STR-P1-1): the
/// inclusive offset range, the largest record timestamp, the block's id and ref name, and `blockBytes`, the size of the
/// block as it was passed to `StorageInstance#seal`, so size retention is computed from the index alone.
///
/// RED STUB of the first index commit: the factory checks nothing, so the tests of invariant 1 and of the entry fail
/// here. The next commit replaces it.
public record BlockIndexEntry(long baseOffset,
                              long endOffset,
                              long maxTimestampMs,
                              BlockId blockId,
                              String refName,
                              int blockBytes) {
    public static Result<BlockIndexEntry> blockIndexEntry(long baseOffset,
                                                          long endOffset,
                                                          long maxTimestampMs,
                                                          BlockId blockId,
                                                          String refName,
                                                          int blockBytes) {
        return Result.success(new BlockIndexEntry(baseOffset, endOffset, maxTimestampMs, blockId, refName, blockBytes));
    }
}
