// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.util.List;
import java.util.stream.IntStream;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;

import static org.pragmatica.aether.stream.storage.PartitionStorageError.MaxTimestampMismatch.maxTimestampMismatch;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.RecordCountMismatch.recordCountMismatch;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.RecordsNotConsecutive.recordsNotConsecutive;


/// A sealed immutable block: a [StreamBlockHeader] and the records of its range (streams spec 4.2). The ONE enforcer of
/// the block's content invariants is [#streamBlock]: the record count equals the header's range, the record offsets are
/// consecutive from the base offset, and the header's maximum timestamp is the records'. [StreamBlockCodec#decode] builds
/// every block through it, so a decoded block cannot break them either.
///
/// The canonical constructor stays public, as a record's must be; building a block through it skips these checks.
public record StreamBlock(StreamBlockHeader header, List<StoredRecord> records) {
    public StreamBlock {
        records = List.copyOf(records);
    }

    public static Result<StreamBlock> streamBlock(StreamBlockHeader header, List<StoredRecord> records) {
        return countMatches(header, records).flatMap(counted -> consecutive(header, counted))
                           .flatMap(ordered -> timestampMatches(header, ordered))
                           .map(checked -> new StreamBlock(header, checked));
    }

    private static Result<List<StoredRecord>> countMatches(StreamBlockHeader header, List<StoredRecord> records) {
        return Verify.ensure(records,
                             found -> found.size() == header.recordCount(),
                             found -> recordCountMismatch(header.recordCount(), found.size()));
    }

    private static Result<List<StoredRecord>> consecutive(StreamBlockHeader header, List<StoredRecord> records) {
        return firstBreak(header, records).fold(() -> Result.success(records),
                                                index -> recordsNotConsecutive(header.baseOffset() + index,
                                                                               records.get(index)
                                                                                      .offset()).result());
    }

    private static Option<Integer> firstBreak(StreamBlockHeader header, List<StoredRecord> records) {
        return Option.from(IntStream.range(0, records.size())
                                    .filter(index -> records.get(index)
                                                            .offset() != header.baseOffset() + index)
                                    .boxed()
                                    .findFirst());
    }

    private static Result<List<StoredRecord>> timestampMatches(StreamBlockHeader header, List<StoredRecord> records) {
        return Verify.ensure(records,
                             found -> maxTimestampOf(found) == header.maxTimestampMs(),
                             found -> maxTimestampMismatch(header.maxTimestampMs(), maxTimestampOf(found)));
    }

    private static long maxTimestampOf(List<StoredRecord> records) {
        return records.stream()
                      .mapToLong(StoredRecord::timestampMs)
                      .max()
                      .orElse(Long.MIN_VALUE);
    }
}
