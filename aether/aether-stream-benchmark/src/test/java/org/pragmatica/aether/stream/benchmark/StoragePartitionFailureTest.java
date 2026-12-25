// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.benchmark;

import java.util.List;

import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.stream.storage.AppendResult;
import org.pragmatica.aether.stream.storage.LogBounds;
import org.pragmatica.aether.stream.storage.LogMark;
import org.pragmatica.aether.stream.storage.PartitionStorage;
import org.pragmatica.aether.stream.storage.RawRecord;
import org.pragmatica.aether.stream.storage.ReadSlice;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;


/// A failing storage must stop a benchmark: a failed `append`, `appendBatch` or `sync` that returned normally would be
/// measured as a fast success.
class StoragePartitionFailureTest {
    private static final Cause REFUSED = Causes.cause("refused by the test storage");

    @Test
    void append_storageRefusesAppend_throws() {
        var partition = StoragePartition.storagePartition(storage(REFUSED.result(), Promise.success(0L)));

        assertThatThrownBy(() -> partition.append(new byte[8], 1L)).hasMessageContaining(REFUSED.message());
    }

    @Test
    void appendBatch_storageRefusesAppend_throws() {
        var partition = StoragePartition.storagePartition(storage(REFUSED.result(), Promise.success(0L)));

        assertThatThrownBy(() -> partition.appendBatch(List.of(new byte[8]), new long[]{1L})).hasMessageContaining(REFUSED.message());
    }

    @Test
    void commit_storageFailsSync_throws() {
        var partition = StoragePartition.storagePartition(storage(Result.success(new AppendResult(0L, 1L)),
                                                                  REFUSED.promise()));
        var commit = partition.append(new byte[8], 1L);

        assertThatThrownBy(commit::await).hasMessageContaining(REFUSED.message());
    }

    @Test
    void commit_storageSucceeds_returnsOffset() {
        var partition = StoragePartition.storagePartition(storage(Result.success(new AppendResult(7L, 1L)),
                                                                  Promise.success(1L)));

        assertThat(partition.append(new byte[8], 1L).await()).isEqualTo(7L);
    }

    private static PartitionStorage storage(Result<AppendResult> appended, Promise<Long> synced) {
        return new StubStorage(appended, synced);
    }

    private record StubStorage(Result<AppendResult> appended, Promise<Long> synced) implements PartitionStorage {
        @Override
        public Result<AppendResult> append(OwnerEpoch epoch, long timestampMs, byte[] payload) {
            return appended;
        }

        @Override
        public Result<List<AppendResult>> appendBatch(OwnerEpoch epoch, List<RawRecord> records) {
            return appended.map(result -> List.of(result));
        }

        @Override
        public Promise<Long> sync(long writeSeq) {
            return synced;
        }

        @Override
        public Promise<ReadSlice> read(long fromOffset, int maxRecords, int maxBytes) {
            return REFUSED.promise();
        }

        @Override
        public Promise<Long> truncateFrom(long fromOffset) {
            return REFUSED.promise();
        }

        @Override
        public Promise<Long> reclaimBefore(long floorOffset) {
            return REFUSED.promise();
        }

        @Override
        public Promise<Long> restartAt(long lowOffset, Option<OwnerEpoch> lastEpoch, OwnerEpoch orderedBy) {
            return REFUSED.promise();
        }

        @Override
        public Option<LogMark> mark() {
            return Option.none();
        }

        @Override
        public Promise<Unit> catchUpFinished() {
            return REFUSED.promise();
        }

        @Override
        public LogBounds bounds() {
            return Require.fail("bounds() is not used by the benchmark");
        }

        @Contract
        @Override
        public void close() {}
    }
}
