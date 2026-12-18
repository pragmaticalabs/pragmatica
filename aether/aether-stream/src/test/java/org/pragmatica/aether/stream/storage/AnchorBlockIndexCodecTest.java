// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import org.pragmatica.aether.stream.storage.PartitionStorageError.ChecksumMismatch;
import org.pragmatica.aether.stream.storage.PartitionStorageError.IndexUnreadable;
import org.pragmatica.aether.stream.storage.PartitionStorageError.TrailingBytes;
import org.pragmatica.aether.stream.storage.PartitionStorageError.Truncated;
import org.pragmatica.aether.stream.storage.PartitionStorageError.UnknownFormat;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.stream.storage.BlockFixtures.failureOf;
import static org.pragmatica.aether.stream.storage.BlockFixtures.resealed;
import static org.pragmatica.aether.stream.storage.IndexFixtures.blockIdOf;
import static org.pragmatica.aether.stream.storage.IndexFixtures.encoded;
import static org.pragmatica.aether.stream.storage.IndexFixtures.entry;
import static org.pragmatica.aether.stream.storage.IndexFixtures.indexOf;
import static org.pragmatica.aether.stream.storage.IndexFixtures.rawFrame;
import static org.pragmatica.aether.stream.storage.IndexFixtures.unchecked;
import static org.pragmatica.aether.stream.storage.IndexFixtures.unequal;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.EndBeforeBase.endBeforeBase;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.BLOCK_BYTES_NOT_POSITIVE;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.IndexGap.indexGap;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.IndexOutOfOrder.indexOutOfOrder;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.IndexOverlap.indexOverlap;
import static org.assertj.core.api.Assertions.assertThat;


class AnchorBlockIndexCodecTest {
    @Nested
    class RoundTrip {
        @Test
        void decode_returnsTheIndex_empty() {
            assertThat(AnchorBlockIndexCodec.decode(encoded(AnchorBlockIndex.empty())).unwrap()).isEqualTo(AnchorBlockIndex.empty());
        }

        @Test
        void decode_returnsTheIndex_singleEntry() {
            var original = indexOf(entry(7, 7, 123));

            assertThat(AnchorBlockIndexCodec.decode(encoded(original)).unwrap()).isEqualTo(original);
        }

        @Test
        void decode_returnsTheIndex_unequalBlockSizes() {
            assertThat(AnchorBlockIndexCodec.decode(encoded(unequal())).unwrap()).isEqualTo(unequal());
        }

        @Test
        void decode_returnsTheIndex_afterRetentionDroppedTheFront() {
            var original = indexOf(entry(5_000, 5_999, 8_388_608), entry(6_000, 6_999, 8_388_608));

            assertThat(AnchorBlockIndexCodec.decode(encoded(original)).unwrap()).isEqualTo(original);
        }

        @Test
        void decode_returnsTheIndex_manyEntries() {
            var index = AnchorBlockIndex.empty();

            for (var base = 0L; base < 5_000; base += 10) {
                index = index.append(entry(base, base + 9, 1 + (int) base)).unwrap();
            }

            assertThat(AnchorBlockIndexCodec.decode(encoded(index)).unwrap()).isEqualTo(index);
        }

        @Test
        void decode_returnsTheIndex_multiByteAndLargestRefNames() {
            var multiByte = BlockIndexEntry.blockIndexEntry(0, 9, 1L, blockIdOf(0), "stream/\u00e9\u4e2d/p0/b0-9", 5).unwrap();
            var largest = BlockIndexEntry.blockIndexEntry(10, 19, 2L, blockIdOf(10), "y".repeat(65_535), 6).unwrap();
            var original = indexOf(multiByte, largest);

            assertThat(AnchorBlockIndexCodec.decode(encoded(original)).unwrap()).isEqualTo(original);
        }

        /// The decoder accepts exactly the encoder's image: encode, decode, encode again gives the same bytes.
        @Test
        void encode_isStable_overDecode_unequalBlockSizesAndMultiByteRefNames() {
            var multiByte = BlockIndexEntry.blockIndexEntry(0, 9, 1L, blockIdOf(0), "stream/\u00e9\u4e2d/p0/b0-9", 5).unwrap();
            var larger = BlockIndexEntry.blockIndexEntry(10, 19, 2L, blockIdOf(10), "\u20ac/p0/b10-19", 1_000).unwrap();
            var plain = entry(20, 29, 70);

            for (var original : List.of(indexOf(multiByte, larger, plain), unequal())) {
                var first = encoded(original);
                var second = encoded(AnchorBlockIndexCodec.decode(first).unwrap());

                assertThat(second).isEqualTo(first);
            }
        }

        @Test
        void decode_returnsTheIndex_extremeOffsetsAndTimestamps() {
            var wide = BlockIndexEntry.blockIndexEntry(0,
                                                       Long.MAX_VALUE,
                                                       Long.MIN_VALUE,
                                                       blockIdOf(0),
                                                       "r",
                                                       Integer.MAX_VALUE).unwrap();

            assertThat(AnchorBlockIndexCodec.decode(encoded(indexOf(wide))).unwrap()).isEqualTo(indexOf(wide));
        }
    }

    @Nested
    class Layout {
        @Test
        void encode_writesTheDocumentedLayout_singleEntry() {
            var original = entry(7, 12, 345);
            var bytes = encoded(indexOf(original));
            var name = original.refName().getBytes(StandardCharsets.UTF_8);
            var buffer = ByteBuffer.wrap(bytes);

            assertThat(bytes.length).isEqualTo(1 + 4 + 8 + 8 + 8 + 32 + 4 + name.length + 4 + 4);
            assertThat(buffer.get(0)).isEqualTo((byte) 1);
            assertThat(buffer.getInt(1)).isEqualTo(1);
            assertThat(buffer.getLong(5)).isEqualTo(7L);
            assertThat(buffer.getLong(13)).isEqualTo(12L);
            assertThat(buffer.getLong(21)).isEqualTo(original.maxTimestampMs());
            assertThat(Arrays.copyOfRange(bytes, 29, 61)).isEqualTo(blockIdOf(7).hash());
            assertThat(buffer.getInt(61)).isEqualTo(name.length);
            assertThat(Arrays.copyOfRange(bytes, 65, 65 + name.length)).isEqualTo(name);
            assertThat(buffer.getInt(65 + name.length)).isEqualTo(345);
        }

        @Test
        void encode_agreesWithTheOracleFrame() {
            assertThat(encoded(unequal())).isEqualTo(rawFrame(unequal().entries()));
        }

        @Test
        void encode_writesTheEmptyIndexAsNineBytes() {
            assertThat(encoded(AnchorBlockIndex.empty())).hasSize(9);
        }
    }

    @Nested
    class Integrity {
        @Test
        void decode_refusesEveryFlippedByte_anywhereInTheFrame() {
            var bytes = encoded(unequal());

            for (var position = 0; position < bytes.length; position++) {
                var damaged = bytes.clone();

                damaged[position] ^= 0x01;
                var cause = failureOf(AnchorBlockIndexCodec.decode(damaged));

                assertThat(cause).as("byte %d", position)
                          .isInstanceOfAny(position == 0
                                           ? new Class<?>[]{UnknownFormat.class}
                                           : new Class<?>[]{ChecksumMismatch.class});
            }
        }

        @Test
        void decode_refusesEveryTruncation_ofAFrame() {
            var bytes = encoded(indexOf(entry(0, 9, 10), entry(10, 19, 10)));

            for (var length = 0; length < bytes.length; length++) {
                var cause = failureOf(AnchorBlockIndexCodec.decode(Arrays.copyOf(bytes, length)));

                assertThat(cause).as("length %d", length)
                          .isInstanceOfAny(length < 9
                                           ? new Class<?>[]{Truncated.class}
                                           : new Class<?>[]{ChecksumMismatch.class});
            }
        }

        @Test
        void decode_refusesBytesAfterTheLastEntry() {
            var bytes = encoded(indexOf(entry(0, 9, 10)));
            var padded = Arrays.copyOf(bytes, bytes.length + 3);

            System.arraycopy(bytes, bytes.length - 4, padded, padded.length - 4, 4);
            assertThat(failureOf(AnchorBlockIndexCodec.decode(resealed(padded)))).isInstanceOfSatisfying(TrailingBytes.class,
                                                                                                         cause -> assertThat(cause.count()).isEqualTo(3));
        }

        @Test
        void decode_refusesACountPastTheFrame() {
            var forged = encoded(indexOf(entry(0, 9, 10)));

            ByteBuffer.wrap(forged).putInt(1, 1_000_000);
            assertThat(failureOf(AnchorBlockIndexCodec.decode(resealed(forged)))).isInstanceOf(IndexUnreadable.class);
        }

        /// The frame carries no entry after the count, so the trailing-bytes check cannot be what refuses it: the count is.
        @Test
        void decode_refusesANegativeCount() {
            var forged = encoded(AnchorBlockIndex.empty());

            ByteBuffer.wrap(forged).putInt(1, -1);
            assertThat(failureOf(AnchorBlockIndexCodec.decode(resealed(forged)))).isInstanceOf(IndexUnreadable.class);
        }

        @Test
        void decode_refusesAMinValueCount() {
            var forged = encoded(AnchorBlockIndex.empty());

            ByteBuffer.wrap(forged).putInt(1, Integer.MIN_VALUE);
            assertThat(failureOf(AnchorBlockIndexCodec.decode(resealed(forged)))).isInstanceOf(IndexUnreadable.class);
        }

        /// `new String(bytes, UTF_8)` would substitute U+FFFD and decode a name the writer never stored.
        @Test
        void decode_refusesARefNameThatIsNotUtf8() {
            var forged = encoded(indexOf(entry(0, 9, 10)));

            forged[65] = (byte) 0xFF;
            assertThat(failureOf(AnchorBlockIndexCodec.decode(resealed(forged)))).isInstanceOf(IndexUnreadable.class);
        }

        @Test
        void decode_refusesARefNameLengthPastTheFrame() {
            var forged = encoded(indexOf(entry(0, 9, 10)));

            ByteBuffer.wrap(forged).putInt(61, Integer.MAX_VALUE);
            assertThat(failureOf(AnchorBlockIndexCodec.decode(resealed(forged)))).isInstanceOf(IndexUnreadable.class);
        }

        @Test
        void decode_refusesANegativeRefNameLength() {
            var forged = encoded(indexOf(entry(0, 9, 10)));

            ByteBuffer.wrap(forged).putInt(61, -1);
            assertThat(failureOf(AnchorBlockIndexCodec.decode(resealed(forged)))).isInstanceOf(IndexUnreadable.class);
        }

        @Test
        void decode_refusesAnEntryWhoseBlockBytesIsBelowOne() {
            var forged = rawFrame(List.of(unchecked(0, 9, 0)));

            assertThat(failureOf(AnchorBlockIndexCodec.decode(forged))).isEqualTo(BLOCK_BYTES_NOT_POSITIVE);
        }
    }

    /// Invariant 1 on the read side: a frame that passes the checksum but breaks the order is refused with the same
    /// typed cause [AnchorBlockIndex#append] gives.
    @Nested
    class Order {
        @Test
        void decode_refusesAGap() {
            var forged = rawFrame(List.of(unchecked(0, 9, 10), unchecked(12, 20, 10)));

            assertThat(failureOf(AnchorBlockIndexCodec.decode(forged))).isEqualTo(indexGap(10, 12));
        }

        @Test
        void decode_refusesAnOverlap() {
            var forged = rawFrame(List.of(unchecked(0, 9, 10), unchecked(9, 20, 10)));

            assertThat(failureOf(AnchorBlockIndexCodec.decode(forged))).isEqualTo(indexOverlap(9, 9));
        }

        @Test
        void decode_refusesADecreasingBase() {
            var forged = rawFrame(List.of(unchecked(10, 19, 10), unchecked(2, 3, 10)));

            assertThat(failureOf(AnchorBlockIndexCodec.decode(forged))).isEqualTo(indexOutOfOrder(10, 2));
        }

        @Test
        void decode_refusesAnEntryEndingBelowItsBase() {
            var forged = rawFrame(List.of(unchecked(10, 9, 10)));

            assertThat(failureOf(AnchorBlockIndexCodec.decode(forged))).isEqualTo(endBeforeBase(10, 9));
        }
    }

    @Nested
    class FormatByte {
        @Test
        void decode_refusesUnknownFormat_namingTheByte() {
            var bytes = encoded(unequal());

            for (var unknown : new int[]{0, 2, 127, 128, 255}) {
                var forged = bytes.clone();

                forged[0] = (byte) unknown;
                assertThat(failureOf(AnchorBlockIndexCodec.decode(resealed(forged)))).as("format %d", unknown)
                          .isInstanceOfSatisfying(UnknownFormat.class,
                                                  cause -> {
                                                      assertThat(cause.format()).isEqualTo(unknown);
                                                      assertThat(cause.message()).contains(Integer.toString(unknown));
                                                  });
            }
        }

        @Test
        void decode_namesTheAnchorBlockIndex_inTheRefusal() {
            var forged = encoded(unequal());

            forged[0] = 9;
            assertThat(failureOf(AnchorBlockIndexCodec.decode(resealed(forged))).message()).contains("anchor block index");
        }
    }
}
