// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.stream.storage.PartitionStorageError.BlockUnreadable;
import org.pragmatica.aether.stream.storage.PartitionStorageError.RecordsNotConsecutive;
import org.pragmatica.aether.stream.storage.PartitionStorageError.Truncated;
import org.pragmatica.aether.stream.storage.PartitionStorageError.UnknownFormat;
import org.pragmatica.lang.Cause;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.stream.storage.BlockFixtures.block;
import static org.pragmatica.aether.stream.storage.BlockFixtures.encoded;
import static org.pragmatica.aether.stream.storage.BlockFixtures.failureOf;
import static org.pragmatica.aether.stream.storage.BlockFixtures.header;
import static org.pragmatica.aether.stream.storage.BlockFixtures.record;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.MINI_INDEX_MISMATCH;


/// [StreamBlockCodec#page] serves what a full decode followed by the read limits serves (#4381), and refuses an index entry or a
/// record that is not where the header says. `BASE` is not a multiple of `STRIDE`, so an offset is never its own place by luck.
class StreamBlockCodecPageTest {
    private static final long BASE = 1_001;
    private static final int COUNT = 200;
    private static final int STRIDE = 64;
    private static final int PAYLOAD = 9;
    private static final int FRAME = StreamBlockCodec.RECORD_FIXED_BYTES + PAYLOAD;
    private static final int NO_LIMIT = Integer.MAX_VALUE;

    private final StreamBlock block = block(BASE, COUNT, PAYLOAD, STRIDE);

    @Nested
    class SameAsAFullDecode {
        @Test
        void page_servesTheDecodedRecords_fromEveryOffset() {
            for (var from = BASE; from < BASE + COUNT; from++) {
                assertSameAsDecode(block, from, NO_LIMIT, NO_LIMIT);
            }
        }

        @Test
        void page_servesTheDecodedRecords_firstMiddleAndLastOffset_underARecordLimit() {
            for (var from : List.of(BASE, BASE + 100, BASE + COUNT - 1)) {
                for (var maxRecords : List.of(1, 63, 64, 65, COUNT, COUNT + 1)) {
                    assertSameAsDecode(block, from, maxRecords, NO_LIMIT);
                }
            }
        }

        @Test
        void page_servesTheDecodedRecords_firstMiddleAndLastOffset_underAByteLimit() {
            for (var from : List.of(BASE, BASE + 100, BASE + COUNT - 1)) {
                for (var maxBytes : List.of(1, PAYLOAD - 1, PAYLOAD, PAYLOAD + 1, 3 * PAYLOAD - 1, 3 * PAYLOAD, COUNT * PAYLOAD)) {
                    assertSameAsDecode(block, from, NO_LIMIT, maxBytes);
                }
            }
        }

        @Test
        void page_servesTheDecodedRecords_whateverTheStride() {
            for (var stride : List.of(1, 7, COUNT, COUNT + 1, Integer.MAX_VALUE)) {
                var strided = block(BASE, COUNT, PAYLOAD, stride);

                for (var from : List.of(BASE, BASE + 6, BASE + 7, BASE + 100, BASE + COUNT - 1)) {
                    assertSameAsDecode(strided, from, 10, NO_LIMIT);
                }
            }
        }

        @Test
        void page_servesTheDecodedRecords_zeroBytePayloads() {
            assertSameAsDecode(block(BASE, COUNT, 0, STRIDE), BASE + 70, 5, 1);
        }

        @Test
        void page_servesAFirstRecordAboveTheByteLimit_alone() {
            assertThat(offsets(page(block, BASE + 100, NO_LIMIT, PAYLOAD - 1))).containsExactly(BASE + 100);
        }

        @Test
        void page_isEmpty_outsideTheBlocksRange() {
            assertThat(page(block, BASE - 1, NO_LIMIT, NO_LIMIT)).isEmpty();
            assertThat(page(block, BASE + COUNT, NO_LIMIT, NO_LIMIT)).isEmpty();
        }
    }

    @Nested
    class TheView {
        @Test
        void page_leavesTheViewAsItWas_andReadsItAgain() {
            var view = ByteBuffer.wrap(encoded(block)).asReadOnlyBuffer();
            var first = StreamBlockCodec.page(view, BASE + 70, 5, NO_LIMIT).unwrap();

            assertThat(view.position()).isZero();
            assertThat(view.limit()).isEqualTo(view.capacity());
            assertThat(StreamBlockCodec.page(view, BASE + 70, 5, NO_LIMIT).unwrap()).isEqualTo(first);
        }

        @Test
        void page_readsBetweenThePositionAndTheLimit() {
            var bytes = encoded(block);
            var wider = ByteBuffer.allocate(bytes.length + 20).put(7, bytes).position(7).limit(7 + bytes.length);

            assertThat(offsets(StreamBlockCodec.page(wider, BASE + 70, 2, NO_LIMIT).unwrap())).containsExactly(BASE + 70, BASE + 71);
        }

        @Test
        void page_copiesThePayloads() {
            var bytes = encoded(block);
            var served = StreamBlockCodec.page(ByteBuffer.wrap(bytes), BASE + 70, 1, NO_LIMIT).unwrap();

            Arrays.fill(bytes, (byte) 0);

            assertThat(served).containsExactly(record(BASE + 70, PAYLOAD));
        }
    }

    @Nested
    class Refused {
        @Test
        void page_refusesAnIndexPosition_outsideTheRecords() {
            for (var position : List.of(Integer.MIN_VALUE, -1, 0, StreamBlockCodec.HEADER_BYTES - 1, indexStart(), Integer.MAX_VALUE)) {
                assertThat(refusal(BASE + 70, frame -> frame.putInt(entryAt(1) + 8, position))).as("position %d", position)
                                                                                                .isEqualTo(MINI_INDEX_MISMATCH);
            }
        }

        @Test
        void page_refusesAnIndexEntry_namingAnotherOffset() {
            assertThat(refusal(BASE + 70, frame -> frame.putLong(entryAt(1), BASE + STRIDE + 1))).isEqualTo(MINI_INDEX_MISMATCH);
        }

        /// The entry and the frame it points at agree with each other, and both are of another place.
        @Test
        void page_refusesAnIndexEntry_ofAnotherPlace() {
            assertThat(refusal(BASE + 70, frame -> frame.putLong(entryAt(1), BASE)
                                                        .putInt(entryAt(1) + 8, recordAt(0)))).isEqualTo(MINI_INDEX_MISMATCH);
        }

        @Test
        void page_refusesAnEntryCount_otherThanTheHeadersOwn() {
            for (var count : List.of(-1, 0, 3, 5)) {
                assertThat(refusal(BASE, frame -> frame.putInt(indexStart(), count))).as("count %d", count)
                                                                                     .isEqualTo(MINI_INDEX_MISMATCH);
            }
        }

        @Test
        void page_refusesAHeader_whoseIndexDoesNotFitTheFrame() {
            assertThat(refusal(BASE, frame -> frame.putInt(45, 1).putLong(29, BASE + 1_000_000))).isEqualTo(MINI_INDEX_MISMATCH);
        }

        @Test
        void page_refusesAnIndexPosition_ofAnotherRecord() {
            var cause = refusal(BASE + 64, frame -> frame.putInt(entryAt(1) + 8, recordAt(65)));

            assertThat(cause).isEqualTo(RecordsNotConsecutive.recordsNotConsecutive(BASE + 64, BASE + 65));
        }

        @Test
        void page_refusesARecordPassedOver_atAnotherOffset() {
            var cause = refusal(BASE + 70, frame -> frame.putLong(recordAt(67), 5L));

            assertThat(cause).isEqualTo(RecordsNotConsecutive.recordsNotConsecutive(BASE + 67, 5));
        }

        @Test
        void page_refusesARecordServed_atAnotherOffset() {
            var cause = refusal(BASE + 70, frame -> frame.putLong(recordAt(72), BASE + 73));

            assertThat(cause).isEqualTo(RecordsNotConsecutive.recordsNotConsecutive(BASE + 72, BASE + 73));
        }

        @Test
        void page_refusesAPayloadLength_negativeOrPastTheRecords() {
            var lengthField = StreamBlockCodec.RECORD_FIXED_BYTES - 4;

            for (var length : List.of(-1, Integer.MIN_VALUE, Integer.MAX_VALUE)) {
                assertThat(refusal(BASE + 70, frame -> frame.putInt(recordAt(67) + lengthField, length))).as("passed over, %d", length)
                                                                                                         .isInstanceOf(BlockUnreadable.class);
                assertThat(refusal(BASE + 70, frame -> frame.putInt(recordAt(70) + lengthField, length))).as("served, %d", length)
                                                                                                         .isInstanceOf(BlockUnreadable.class);
            }
        }

        /// The last record's payload would run into the mini-index: its bytes are never served as a payload.
        @Test
        void page_refusesAPayload_thatRunsIntoTheIndex() {
            var last = recordAt(COUNT - 1) + StreamBlockCodec.RECORD_FIXED_BYTES - 4;

            assertThat(refusal(BASE + COUNT - 1, frame -> frame.putInt(last, PAYLOAD + 1))).isInstanceOf(BlockUnreadable.class);
        }

        @Test
        void page_refusesAnOwnerEpochBelowOne() {
            assertThat(refusal(BASE + 70, frame -> frame.putLong(recordAt(70) + 8, 0L)).message()).contains("Owner epoch term");
        }

        @Test
        void page_refusesAnUnknownFormat_andAFrameTooShort() {
            assertThat(refusal(BASE, frame -> frame.put(0, (byte) 2))).isInstanceOf(UnknownFormat.class);
            assertThat(failureOf(StreamBlockCodec.page(ByteBuffer.wrap(encoded(block), 0, 56), BASE, 1, 1))).isInstanceOf(Truncated.class);
        }

        @Test
        void page_refusesABlockWithFewerRecordsThanItsRange() {
            var forged = new StreamBlock(header(10, 12, BlockFixtures.timestampOf(11), 64), List.of(record(10, 2), record(11, 2)));

            assertThat(failureOf(StreamBlockCodec.page(ByteBuffer.wrap(encoded(forged)), 10, 3, NO_LIMIT))).isInstanceOf(BlockUnreadable.class);
        }

        private Cause refusal(long from, Consumer<ByteBuffer> damage) {
            var frame = ByteBuffer.wrap(encoded(block));

            assertThat(StreamBlockCodec.page(frame, from, 10, NO_LIMIT).isSuccess()).as("control: served undamaged").isTrue();
            damage.accept(frame);

            return failureOf(StreamBlockCodec.page(frame, from, 10, NO_LIMIT));
        }
    }

    // ---- places in the encoded block
    private static int recordAt(int index) {
        return StreamBlockCodec.HEADER_BYTES + index * FRAME;
    }

    private static int indexStart() {
        return recordAt(COUNT);
    }

    private static int entryAt(int ordinal) {
        return indexStart() + 4 + ordinal * StreamBlockCodec.MINI_INDEX_ENTRY_BYTES;
    }

    // ---- the full decode as the oracle
    private static void assertSameAsDecode(StreamBlock block, long from, int maxRecords, int maxBytes) {
        assertThat(page(block, from, maxRecords, maxBytes)).as("from %d, %d records, %d bytes", from, maxRecords, maxBytes)
                                                           .isNotEmpty()
                                                           .isEqualTo(decodedPage(block, from, maxRecords, maxBytes));
    }

    private static List<StoredRecord> decodedPage(StreamBlock block, long from, int maxRecords, int maxBytes) {
        var served = new ArrayList<StoredRecord>();
        var bytes = 0L;

        for (var record : StreamBlockCodec.decode(encoded(block)).unwrap().records()) {
            if (record.offset() < from) {
                continue;
            }

            bytes += record.payloadLength();

            if (served.size() == maxRecords || !served.isEmpty() && bytes > maxBytes) {
                break;
            }

            served.add(record);
        }

        return served;
    }

    private static List<StoredRecord> page(StreamBlock block, long from, int maxRecords, int maxBytes) {
        return StreamBlockCodec.page(ByteBuffer.wrap(encoded(block)).asReadOnlyBuffer(), from, maxRecords, maxBytes).unwrap();
    }

    private static List<Long> offsets(List<StoredRecord> records) {
        return records.stream().map(StoredRecord::offset).toList();
    }
}
