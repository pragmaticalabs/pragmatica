// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.storage.BlockId;

import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.BLOCK_BYTES_NOT_POSITIVE;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.BLOCK_HASH_LENGTH;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.REF_NAME_INVALID;


/// One sealed block of a partition as its anchor block index records it (streams spec 4.2, ruling C-STR-P1-1): the
/// inclusive offset range, the largest record timestamp, the block's id and ref name, and `blockBytes`, the size of the
/// block as it was passed to `StorageInstance#seal`, so size retention is computed from the index alone.
public record BlockIndexEntry(long baseOffset,
                              long endOffset,
                              long maxTimestampMs,
                              BlockId blockId,
                              String refName,
                              int blockBytes) {
    static final int HASH_BYTES = 32;
    static final int MAX_REF_NAME_BYTES = 65_535;

    /// `0 <= baseOffset <= endOffset`, `blockBytes >= 1`, a 32-byte block id, and a ref name that is not blank and is at
    /// most 65535 bytes of UTF-8. Fails fast with the first violation as a single typed cause: an index decode reports
    /// it as it is.
    public static Result<BlockIndexEntry> blockIndexEntry(long baseOffset,
                                                          long endOffset,
                                                          long maxTimestampMs,
                                                          BlockId blockId,
                                                          String refName,
                                                          int blockBytes) {
        return OffsetRange.distance(baseOffset, endOffset)
                          .flatMap(() -> Verify.ensure(blockBytes, Verify.Is::positive, BLOCK_BYTES_NOT_POSITIVE))
                          .flatMap(() -> Verify.ensure(blockId, BlockIndexEntry::hashFits, BLOCK_HASH_LENGTH))
                          .flatMap(() -> validName(refName))
                          .map(() -> new BlockIndexEntry(baseOffset,
                                                         endOffset,
                                                         maxTimestampMs,
                                                         blockId,
                                                         refName,
                                                         blockBytes));
    }

    private static Result<String> validName(String refName) {
        return Verify.ensure(refName, Verify.Is::present, REF_NAME_INVALID).flatMap(() -> Verify.ensure(refName,
                                                                                                        Verify.Is::utf8LengthAtMost,
                                                                                                        MAX_REF_NAME_BYTES,
                                                                                                        REF_NAME_INVALID));
    }

    private static boolean hashFits(BlockId blockId) {
        return blockId.hash().length == HASH_BYTES;
    }
}
