// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.util.List;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.stream.storage.PartitionStorageError.EndBeforeBase;
import org.pragmatica.aether.stream.storage.PartitionStorageError.MaxTimestampMismatch;
import org.pragmatica.aether.stream.storage.PartitionStorageError.RecordCountMismatch;
import org.pragmatica.aether.stream.storage.PartitionStorageError.RecordCountTooLarge;
import org.pragmatica.aether.stream.storage.PartitionStorageError.RecordsNotConsecutive;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.stream.storage.BlockFixtures.PARTITION;
import static org.pragmatica.aether.stream.storage.BlockFixtures.UID;
import static org.pragmatica.aether.stream.storage.BlockFixtures.failureOf;
import static org.pragmatica.aether.stream.storage.BlockFixtures.header;
import static org.pragmatica.aether.stream.storage.BlockFixtures.record;
import static org.pragmatica.aether.stream.storage.BlockFixtures.timestampOf;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.OFFSET_BELOW_ZERO;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.PARTITION_BELOW_ZERO;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.STRIDE_NOT_POSITIVE;


class StreamBlockTest {
    @Nested
    class Header {
        @Test
        void streamBlockHeader_refusesEndBelowBase() {
            assertThat(failureOf(StreamBlockHeader.streamBlockHeader(UID, PARTITION, 5, 4, 0, 64))).isInstanceOf(EndBeforeBase.class);
        }

        @Test
        void streamBlockHeader_refusesNegativeBase() {
            assertThat(failureOf(StreamBlockHeader.streamBlockHeader(UID, PARTITION, -1, 4, 0, 64))).isEqualTo(OFFSET_BELOW_ZERO);
        }

        @Test
        void streamBlockHeader_refusesNegativePartition() {
            assertThat(failureOf(StreamBlockHeader.streamBlockHeader(UID, -1, 0, 4, 0, 64))).isEqualTo(PARTITION_BELOW_ZERO);
        }

        @Test
        void streamBlockHeader_refusesNonPositiveStride() {
            assertThat(failureOf(StreamBlockHeader.streamBlockHeader(UID, PARTITION, 0, 4, 0, 0))).isEqualTo(STRIDE_NOT_POSITIVE);
        }

        @Test
        void streamBlockHeader_refusesRangeBeyondIntRecords() {
            assertThat(failureOf(StreamBlockHeader.streamBlockHeader(UID, PARTITION, 0, Integer.MAX_VALUE, 0, 64)))
                .isInstanceOf(RecordCountTooLarge.class);
        }

        @Test
        void streamBlockHeader_acceptsTheWidestCountableRange() {
            var widest = StreamBlockHeader.streamBlockHeader(UID, PARTITION, 0, Integer.MAX_VALUE - 1L, 0, 64).unwrap();

            assertThat(widest.recordCount()).isEqualTo(Integer.MAX_VALUE);
        }

        @Test
        void streamBlockHeader_acceptsASingleOffsetRange() {
            assertThat(header(9, 9, 0, 64).recordCount()).isEqualTo(1);
        }
    }

    @Nested
    class Content {
        @Test
        void streamBlock_refusesRecordCountNotTheRange() {
            var cause = failureOf(StreamBlock.streamBlock(header(10, 12, timestampOf(11), 64),
                                                          List.of(record(10, 1), record(11, 1))));

            assertThat(cause).isInstanceOfSatisfying(RecordCountMismatch.class,
                                                     mismatch -> assertThat(mismatch.actual()).isEqualTo(2));
        }

        @Test
        void streamBlock_refusesOffsetsNotConsecutive() {
            var cause = failureOf(StreamBlock.streamBlock(header(10, 11, timestampOf(12), 64),
                                                          List.of(record(10, 1), record(12, 1))));

            assertThat(cause).isInstanceOf(RecordsNotConsecutive.class);
        }

        @Test
        void streamBlock_refusesMaxTimestampNotTheRecords() {
            var cause = failureOf(StreamBlock.streamBlock(header(10, 11, 1L, 64), List.of(record(10, 1), record(11, 1))));

            assertThat(cause).isInstanceOf(MaxTimestampMismatch.class);
        }

        @Test
        void streamBlock_acceptsTheBlock_whenAllInvariantsHold() {
            var block = StreamBlock.streamBlock(header(10, 11, timestampOf(11), 64), List.of(record(10, 1), record(11, 1)));

            assertThat(block.unwrap().records()).hasSize(2);
        }
    }
}
