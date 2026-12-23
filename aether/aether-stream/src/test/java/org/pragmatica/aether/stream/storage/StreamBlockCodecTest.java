// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.stream.storage.PartitionStorageError.BlockUnreadable;
import org.pragmatica.aether.stream.storage.PartitionStorageError.ChecksumMismatch;
import org.pragmatica.aether.stream.storage.PartitionStorageError.MaxTimestampMismatch;
import org.pragmatica.aether.stream.storage.PartitionStorageError.RecordsNotConsecutive;
import org.pragmatica.aether.stream.storage.PartitionStorageError.TrailingBytes;
import org.pragmatica.aether.stream.storage.PartitionStorageError.Truncated;
import org.pragmatica.aether.stream.storage.PartitionStorageError.UnknownFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.stream.storage.BlockFixtures.block;
import static org.pragmatica.aether.stream.storage.BlockFixtures.encoded;
import static org.pragmatica.aether.stream.storage.BlockFixtures.failureOf;
import static org.pragmatica.aether.stream.storage.BlockFixtures.header;
import static org.pragmatica.aether.stream.storage.BlockFixtures.record;
import static org.pragmatica.aether.stream.storage.BlockFixtures.resealed;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.MINI_INDEX_MISMATCH;


class StreamBlockCodecTest {
    private static final int EIGHT_MIB = 8 * 1024 * 1024;

    @Nested
    class RoundTrip {
        @Test
        void decode_returnsTheBlock_singleRecord() {
            var original = block(7, 1, 16, 64);

            assertThat(StreamBlockCodec.decode(encoded(original)).unwrap()).isEqualTo(original);
        }

        @Test
        void decode_returnsTheBlock_zeroBytePayloads() {
            var original = block(0, 3, 0, 64);

            assertThat(StreamBlockCodec.decode(encoded(original)).unwrap()).isEqualTo(original);
        }

        @Test
        void decode_returnsTheBlock_manyRecordsAcrossMiniIndexStrides() {
            var original = block(1_000, 200, 9, 64);

            assertThat(StreamBlockCodec.decode(encoded(original)).unwrap()).isEqualTo(original);
        }

        @Test
        void decode_returnsTheBlock_strideLargerThanTheBlock() {
            var original = block(5, 3, 2, 1_000);

            assertThat(StreamBlockCodec.decode(encoded(original)).unwrap()).isEqualTo(original);
        }

        @Test
        void decode_returnsTheBlock_nearEightMiB() {
            var payload = EIGHT_MIB - 105 - 100;
            var original = block(0, 1, payload, 64);
            var bytes = encoded(original);

            assertThat(bytes.length).isBetween(EIGHT_MIB - 1_024, EIGHT_MIB);
            assertThat(StreamBlockCodec.decode(bytes).unwrap()).isEqualTo(original);
        }

        @Test
        void decode_returnsTheBlock_manyMegabyteRecords() {
            var original = block(40, 8, EIGHT_MIB / 8 - 120, 3);
            var bytes = encoded(original);

            assertThat(bytes.length).isBetween(EIGHT_MIB - 1_024, EIGHT_MIB);
            assertThat(StreamBlockCodec.decode(bytes).unwrap()).isEqualTo(original);
        }
    }

    @Nested
    class Layout {
        @Test
        void encode_writesTheDocumentedLayout_singleRecord() {
            var bytes = encoded(block(7, 1, 5, 64));
            var buffer = ByteBuffer.wrap(bytes);

            assertThat(bytes.length).isEqualTo(49 + 36 + 5 + 4 + 12 + 4);
            assertThat(buffer.get(0)).isEqualTo((byte) 1);
            assertThat(buffer.getLong(1)).isEqualTo(BlockFixtures.UID.high());
            assertThat(buffer.getLong(9)).isEqualTo(BlockFixtures.UID.low());
            assertThat(buffer.getInt(17)).isEqualTo(BlockFixtures.PARTITION);
            assertThat(buffer.getLong(21)).isEqualTo(7L);
            assertThat(buffer.getLong(29)).isEqualTo(7L);
            assertThat(buffer.getLong(37)).isEqualTo(BlockFixtures.timestampOf(7));
            assertThat(buffer.getInt(45)).isEqualTo(64);
            assertThat(buffer.getLong(49)).isEqualTo(7L);
            assertThat(buffer.getInt(49 + 32)).isEqualTo(5);
            assertThat(buffer.getInt(49 + 36 + 5)).isEqualTo(1);
            assertThat(buffer.getLong(49 + 36 + 5 + 4)).isEqualTo(7L);
            assertThat(buffer.getInt(49 + 36 + 5 + 4 + 8)).isEqualTo(49);
        }

        /// The size arithmetic against the encoder itself, over the mini-index step at 4 and 8 records.
        @Test
        void fittingRecords_isTheLongestPrefixTheEncoderPutsInTheLimit() {
            var records = BlockFixtures.block(0, 10, 4, 4).records();

            for (var count = 1; count <= 9; count++) {
                var exact = StreamBlockCodec.encode(BlockFixtures.block(0, count, 4, 4)).unwrap().length;

                assertThat(StreamBlockCodec.fittingRecords(records, 4, exact)).as("limit of %d records", count).isEqualTo(count);
                assertThat(StreamBlockCodec.fittingRecords(records, 4, exact - 1)).as("one byte less").isEqualTo(count - 1);
            }

            assertThat(StreamBlockCodec.fittingRecords(records, 4, Integer.MAX_VALUE)).isEqualTo(10);
        }

        @Test
        void miniIndex_hasOneEntryPerStrideRecords_startingAtTheFirst() {
            var entries = StreamBlockCodec.miniIndex(block(100, 5, 4, 2));

            assertThat(entries).containsExactly(MiniIndexEntry.miniIndexEntry(100, 49),
                                                MiniIndexEntry.miniIndexEntry(102, 49 + 2 * 40),
                                                MiniIndexEntry.miniIndexEntry(104, 49 + 4 * 40));
        }
    }

    @Nested
    class Integrity {
        @Test
        void decode_refusesEveryFlippedByte_anywhereInTheFrame() {
            var bytes = encoded(block(10, 3, 6, 2));

            for (var position = 0; position < bytes.length; position++) {
                var damaged = bytes.clone();
                damaged[position] ^= 0x01;

                var cause = failureOf(StreamBlockCodec.decode(damaged));

                assertThat(cause).as("byte %d", position)
                                 .isInstanceOfAny(position == 0
                                                  ? new Class<?>[] {UnknownFormat.class}
                                                  : new Class<?>[] {ChecksumMismatch.class});
            }
        }

        @Test
        void decode_refusesEveryTruncation_ofAFrame() {
            var bytes = encoded(block(10, 3, 6, 2));

            for (var length = 0; length < bytes.length; length++) {
                var cause = failureOf(StreamBlockCodec.decode(Arrays.copyOf(bytes, length)));

                assertThat(cause).as("length %d", length)
                                 .isInstanceOfAny(length < 57
                                                  ? new Class<?>[] {Truncated.class}
                                                  : new Class<?>[] {ChecksumMismatch.class});
            }
        }

        @Test
        void decode_refusesBlock_recordOffsetsNotConsecutive() {
            var skipping = List.of(record(10, 2), record(12, 2), record(13, 2));
            var forged = new StreamBlock(header(10, 12, BlockFixtures.timestampOf(13), 64), skipping);

            assertThat(failureOf(StreamBlockCodec.decode(encoded(forged)))).isInstanceOfSatisfying(RecordsNotConsecutive.class,
                                                                                                   cause -> {
                                                                                                       assertThat(cause.expected()).isEqualTo(11L);
                                                                                                       assertThat(cause.actual()).isEqualTo(12L);
                                                                                                   });
        }

        @Test
        void decode_refusesBlock_firstRecordNotAtBaseOffset() {
            var shifted = List.of(record(11, 2), record(12, 2));
            var forged = new StreamBlock(header(10, 11, BlockFixtures.timestampOf(12), 64), shifted);

            assertThat(failureOf(StreamBlockCodec.decode(encoded(forged)))).isInstanceOf(RecordsNotConsecutive.class);
        }

        @Test
        void decode_refusesBlock_fewerRecordsThanTheHeaderRange() {
            var forged = new StreamBlock(header(10, 12, BlockFixtures.timestampOf(11), 64),
                                         List.of(record(10, 2), record(11, 2)));

            assertThat(failureOf(StreamBlockCodec.decode(encoded(forged)))).isInstanceOf(BlockUnreadable.class);
        }

        @Test
        void decode_refusesBlock_headerMaxTimestampNotTheRecords() {
            var forged = new StreamBlock(header(10, 11, 5L, 64), List.of(record(10, 2), record(11, 2)));

            assertThat(failureOf(StreamBlockCodec.decode(encoded(forged)))).isInstanceOf(MaxTimestampMismatch.class);
        }

        @Test
        void decode_refusesBlock_storedMiniIndexNotTheRecordPositions() {
            var bytes = encoded(block(10, 1, 6, 2));
            var forged = bytes.clone();

            ByteBuffer.wrap(forged).putInt(forged.length - 8, 999);

            assertThat(failureOf(StreamBlockCodec.decode(resealed(forged)))).isEqualTo(MINI_INDEX_MISMATCH);
        }

        @Test
        void decode_refusesBlock_bytesAfterTheMiniIndex() {
            var bytes = encoded(block(10, 2, 6, 2));
            var padded = Arrays.copyOf(bytes, bytes.length + 3);

            System.arraycopy(bytes, bytes.length - 4, padded, padded.length - 4, 4);

            assertThat(failureOf(StreamBlockCodec.decode(resealed(padded)))).isInstanceOfSatisfying(TrailingBytes.class,
                                                                                                    cause -> assertThat(cause.count()).isEqualTo(3));
        }

        @Test
        void decode_refusesBlock_ownerEpochBelowOne() {
            var forged = encoded(block(10, 2, 6, 2));

            ByteBuffer.wrap(forged).putLong(49 + 8, 0L);

            assertThat(failureOf(StreamBlockCodec.decode(resealed(forged))).message()).contains("Owner epoch term");
        }

        @Test
        void decode_refusesBlock_payloadLengthPastTheFrame() {
            var forged = encoded(block(10, 2, 6, 2));

            ByteBuffer.wrap(forged).putInt(49 + 32, Integer.MAX_VALUE);

            assertThat(failureOf(StreamBlockCodec.decode(resealed(forged)))).isInstanceOf(BlockUnreadable.class);
        }

        @Test
        void decode_refusesBlock_negativePayloadLength() {
            var forged = encoded(block(10, 2, 6, 2));

            ByteBuffer.wrap(forged).putInt(49 + 32, -1);

            assertThat(failureOf(StreamBlockCodec.decode(resealed(forged)))).isInstanceOf(BlockUnreadable.class);
        }

        @Test
        void decode_refusesBlock_headerRangeCountingBillionsOfRecords() {
            var forged = encoded(block(10, 2, 6, 2));

            ByteBuffer.wrap(forged).putLong(29, Long.MAX_VALUE);

            assertThat(failureOf(StreamBlockCodec.decode(resealed(forged)))).isInstanceOf(PartitionStorageError.RecordCountTooLarge.class);
        }
    }

    @Nested
    class FormatByte {
        @Test
        void decode_refusesUnknownFormat_namingTheByte() {
            var bytes = encoded(block(10, 2, 6, 2));

            for (var unknown : new int[] {0, 2, 127, 128, 255}) {
                var forged = bytes.clone();
                forged[0] = (byte) unknown;

                assertThat(failureOf(StreamBlockCodec.decode(resealed(forged)))).as("format %d", unknown)
                                                                                .isInstanceOfSatisfying(UnknownFormat.class,
                                                                                                        cause -> {
                                                                                                            assertThat(cause.format()).isEqualTo(unknown);
                                                                                                            assertThat(cause.message()).contains(Integer.toString(unknown));
                                                                                                        });
            }
        }
    }
}
