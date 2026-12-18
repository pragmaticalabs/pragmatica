// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.util.List;

import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.lang.Result;


/// A range of log records packed for `StorageInstance#seal`: the encoded block, the ref name it is stored under, and the
/// range and largest timestamp its index entry records. The bytes are the block's, handed over as they are (a seal takes the
/// array and does not change it), so no copy is kept here.
record PackedBlock(long fromOffset, long toOffset, long maxTimestampMs, String refName, byte[] bytes) {
    /// The block of `records`, which must be the log's records of `[fromOffset, toOffset]`: the header and the block checks
    /// refuse any other.
    static Result<PackedBlock> packedBlock(StreamUid streamUid,
                                           int partition,
                                           long fromOffset,
                                           long toOffset,
                                           List<StoredRecord> records) {
        var maxTimestampMs = records.stream().mapToLong(StoredRecord::timestampMs).max().orElse(Long.MIN_VALUE);

        return StreamBlockHeader.streamBlockHeader(streamUid,
                                                   partition,
                                                   fromOffset,
                                                   toOffset,
                                                   maxTimestampMs,
                                                   AhsePartitionStorage.MINI_INDEX_STRIDE)
                                .flatMap(header -> StreamBlock.streamBlock(header, records))
                                .flatMap(StreamBlockCodec::encode)
                                .map(bytes -> new PackedBlock(fromOffset,
                                                              toOffset,
                                                              maxTimestampMs,
                                                              StreamNames.blockRefName(streamUid,
                                                                                       partition,
                                                                                       fromOffset,
                                                                                       toOffset),
                                                              bytes));
    }
}
