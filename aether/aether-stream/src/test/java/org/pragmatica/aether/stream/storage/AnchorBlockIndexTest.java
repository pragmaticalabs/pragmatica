// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.util.List;

import org.pragmatica.lang.Option;
import org.pragmatica.storage.BlockId;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.stream.storage.BlockFixtures.failureOf;
import static org.pragmatica.aether.stream.storage.IndexFixtures.blockIdOf;
import static org.pragmatica.aether.stream.storage.IndexFixtures.entry;
import static org.pragmatica.aether.stream.storage.IndexFixtures.indexOf;
import static org.pragmatica.aether.stream.storage.IndexFixtures.unequal;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.EndBeforeBase.endBeforeBase;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.BLOCK_BYTES_NOT_POSITIVE;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.BLOCK_HASH_LENGTH;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.OFFSET_BELOW_ZERO;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.REF_NAME_INVALID;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.IndexGap.indexGap;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.IndexOutOfOrder.indexOutOfOrder;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.IndexOverlap.indexOverlap;
import static org.assertj.core.api.Assertions.assertThat;


class AnchorBlockIndexTest {
    @Nested
    class Order {
        @Test
        void append_acceptsContiguousEntries() {
            var index = indexOf(entry(0, 9, 10)).append(entry(10, 14, 10))
                               .flatMap(found -> found.append(entry(15, 15, 10)))
                               .unwrap();

            assertThat(index.entries()).extracting(BlockIndexEntry::baseOffset).containsExactly(0L, 10L, 15L);
        }

        @Test
        void append_toAnEmptyIndex_acceptsAnyFirstBase_afterRetentionDroppedTheFront() {
            assertThat(AnchorBlockIndex.empty().append(entry(500, 509, 10)).unwrap().entries()).hasSize(1);
        }

        @Test
        void append_refusesAGap() {
            assertThat(failureOf(indexOf(entry(0, 9, 10)).append(entry(12, 20, 10)))).isEqualTo(indexGap(10, 12));
        }

        @Test
        void append_refusesAGapOfOne() {
            assertThat(failureOf(indexOf(entry(0, 9, 10)).append(entry(11, 20, 10)))).isEqualTo(indexGap(10, 11));
        }

        @Test
        void append_refusesAnOverlap_baseInsideThePreviousRange() {
            assertThat(failureOf(indexOf(entry(0, 9, 10)).append(entry(5, 20, 10)))).isEqualTo(indexOverlap(9, 5));
        }

        @Test
        void append_refusesAnOverlap_baseEqualToThePreviousEnd() {
            assertThat(failureOf(indexOf(entry(0, 9, 10)).append(entry(9, 20, 10)))).isEqualTo(indexOverlap(9, 9));
        }

        @Test
        void append_refusesAnOverlap_baseEqualToThePreviousBase() {
            assertThat(failureOf(indexOf(entry(0, 9, 10)).append(entry(0, 20, 10)))).isEqualTo(indexOverlap(9, 0));
        }

        @Test
        void append_refusesADecreasingBase() {
            assertThat(failureOf(indexOf(entry(10, 19, 10)).append(entry(4, 5, 10)))).isEqualTo(indexOutOfOrder(10, 4));
        }

        @Test
        void append_leavesTheIndexUnchanged_whenRefused() {
            var index = indexOf(entry(0, 9, 10));

            assertThat(index.append(entry(12, 20, 10)).isFailure()).isTrue();
            assertThat(index.entries()).hasSize(1);
        }

        @Test
        void anchorBlockIndex_refusesAGapInTheList() {
            assertThat(failureOf(AnchorBlockIndex.anchorBlockIndex(List.of(entry(0, 9, 10),
                                                                           entry(10, 19, 10),
                                                                           entry(25, 30, 10))))).isEqualTo(indexGap(20,
                                                                                                                    25));
        }

        @Test
        void anchorBlockIndex_refusesAnOverlapInTheList() {
            assertThat(failureOf(AnchorBlockIndex.anchorBlockIndex(List.of(entry(0, 9, 10), entry(8, 19, 10))))).isEqualTo(indexOverlap(9,
                                                                                                                                        8));
        }

        @Test
        void anchorBlockIndex_refusesADecreasingBaseInTheList() {
            assertThat(failureOf(AnchorBlockIndex.anchorBlockIndex(List.of(entry(10, 19, 10), entry(0, 5, 10))))).isEqualTo(indexOutOfOrder(10,
                                                                                                                                            0));
        }

        @Test
        void anchorBlockIndex_acceptsTheEmptyList() {
            assertThat(AnchorBlockIndex.anchorBlockIndex(List.of()).unwrap()).isEqualTo(AnchorBlockIndex.empty());
        }
    }

    @Nested
    class Entry {
        private static final String NAME = "stream/x/p0/b0-9";

        @Test
        void blockIndexEntry_refusesEndBelowBase() {
            assertThat(failureOf(BlockIndexEntry.blockIndexEntry(10, 9, 0, blockIdOf(10), NAME, 1))).isEqualTo(endBeforeBase(10,
                                                                                                                             9));
        }

        @Test
        void blockIndexEntry_acceptsASingleOffsetRange() {
            assertThat(BlockIndexEntry.blockIndexEntry(10, 10, 0, blockIdOf(10), NAME, 1).isSuccess()).isTrue();
        }

        @Test
        void blockIndexEntry_refusesANegativeBase() {
            assertThat(failureOf(BlockIndexEntry.blockIndexEntry(-1, 9, 0, blockIdOf(0), NAME, 1))).isEqualTo(OFFSET_BELOW_ZERO);
        }

        @Test
        void blockIndexEntry_refusesBlockBytesBelowOne() {
            assertThat(failureOf(BlockIndexEntry.blockIndexEntry(0, 9, 0, blockIdOf(0), NAME, 0))).isEqualTo(BLOCK_BYTES_NOT_POSITIVE);
            assertThat(failureOf(BlockIndexEntry.blockIndexEntry(0, 9, 0, blockIdOf(0), NAME, -5))).isEqualTo(BLOCK_BYTES_NOT_POSITIVE);
        }

        @Test
        void blockIndexEntry_refusesABlockIdThatIsNot32Bytes() {
            assertThat(failureOf(BlockIndexEntry.blockIndexEntry(0, 9, 0, new BlockId(new byte[31]), NAME, 1))).isEqualTo(BLOCK_HASH_LENGTH);
        }

        @Test
        void blockIndexEntry_refusesABlankOrOversizedRefName() {
            assertThat(failureOf(BlockIndexEntry.blockIndexEntry(0, 9, 0, blockIdOf(0), "", 1))).isEqualTo(REF_NAME_INVALID);
            assertThat(failureOf(BlockIndexEntry.blockIndexEntry(0, 9, 0, blockIdOf(0), "  ", 1))).isEqualTo(REF_NAME_INVALID);
            assertThat(failureOf(BlockIndexEntry.blockIndexEntry(0, 9, 0, blockIdOf(0), "x".repeat(65_536), 1))).isEqualTo(REF_NAME_INVALID);
        }

        @Test
        void blockIndexEntry_acceptsTheLargestRefName() {
            assertThat(BlockIndexEntry.blockIndexEntry(0, 9, 0, blockIdOf(0), "x".repeat(65_535), 1).isSuccess()).isTrue();
        }
    }

    @Nested
    class Lookup {
        @Test
        void blockFor_findsTheBlockHoldingTheOffset_atEveryEdge() {
            var index = unequal();

            assertThat(index.blockFor(0)).isEqualTo(Option.some(entry(0, 9, 100)));
            assertThat(index.blockFor(9)).isEqualTo(Option.some(entry(0, 9, 100)));
            assertThat(index.blockFor(10)).isEqualTo(Option.some(entry(10, 19, 1_000)));
            assertThat(index.blockFor(25)).isEqualTo(Option.some(entry(20, 29, 10)));
            assertThat(index.blockFor(39)).isEqualTo(Option.some(entry(30, 39, 10)));
        }

        @Test
        void blockFor_answersNone_aboveTheLastEnd() {
            assertThat(unequal().blockFor(40)).isEqualTo(Option.none());
            assertThat(unequal().blockFor(Long.MAX_VALUE)).isEqualTo(Option.none());
        }

        @Test
        void blockFor_answersNone_belowTheFirstBase() {
            var index = indexOf(entry(100, 109, 10), entry(110, 119, 10));

            assertThat(index.blockFor(99)).isEqualTo(Option.none());
            assertThat(index.blockFor(0)).isEqualTo(Option.none());
            assertThat(index.blockFor(100)).isEqualTo(Option.some(entry(100, 109, 10)));
        }

        @Test
        void blockFor_answersNone_forAnEmptyIndex() {
            assertThat(AnchorBlockIndex.empty().blockFor(0)).isEqualTo(Option.none());
        }

        @Test
        void blockFor_findsEveryOffset_ofAManyBlockIndex() {
            var index = AnchorBlockIndex.empty();

            for (var base = 0L; base < 1_000; base += 10) {
                index = index.append(entry(base, base + 9, 10)).unwrap();
            }

            for (var offset = 0L; offset < 1_000; offset++) {
                var found = index.blockFor(offset).unwrap();

                assertThat(found.baseOffset()).as("offset %d", offset).isEqualTo(offset - offset % 10);
            }
        }
    }

    /// C-STR-P1-1: size retention is computed from the index alone. Blocks of UNEQUAL size are the must-fail input: a
    /// budget read as "count x first block size" keeps the wrong suffix.
    @Nested
    class ByteBudget {
        @Test
        void lowestBaseWithin_dropsTheLargeBlock_whenTheBudgetCannotHoldIt() {
            assertThat(unequal().lowestBaseWithin(1_019)).isEqualTo(Option.some(20L));
        }

        @Test
        void lowestBaseWithin_keepsTheLargeBlock_whenTheSuffixFitsExactly() {
            assertThat(unequal().lowestBaseWithin(1_020)).isEqualTo(Option.some(10L));
        }

        @Test
        void lowestBaseWithin_keepsEverything_whenTheWholeIndexFits() {
            assertThat(unequal().lowestBaseWithin(1_120)).isEqualTo(Option.some(0L));
            assertThat(unequal().lowestBaseWithin(Long.MAX_VALUE)).isEqualTo(Option.some(0L));
        }

        @Test
        void lowestBaseWithin_keepsOnlyTheLastBlock_whenOnlyItFits() {
            assertThat(unequal().lowestBaseWithin(10)).isEqualTo(Option.some(30L));
            assertThat(unequal().lowestBaseWithin(19)).isEqualTo(Option.some(30L));
            assertThat(unequal().lowestBaseWithin(20)).isEqualTo(Option.some(20L));
        }

        @Test
        void lowestBaseWithin_answersNone_whenNotEvenTheLastBlockFits() {
            assertThat(unequal().lowestBaseWithin(9)).isEqualTo(Option.none());
            assertThat(unequal().lowestBaseWithin(0)).isEqualTo(Option.none());
            assertThat(unequal().lowestBaseWithin(-1)).isEqualTo(Option.none());
        }

        @Test
        void lowestBaseWithin_answersNone_forAnEmptyIndex() {
            assertThat(AnchorBlockIndex.empty().lowestBaseWithin(1_000)).isEqualTo(Option.none());
        }

        @Test
        void lowestBaseWithin_isNotACountTimesTheFirstBlock_unequalSizesPinTheSuffixSum() {
            var index = indexOf(entry(0, 9, 1_000), entry(10, 19, 1), entry(20, 29, 1), entry(30, 39, 1));

            assertThat(index.lowestBaseWithin(3)).isEqualTo(Option.some(10L));
            assertThat(index.lowestBaseWithin(1_002)).isEqualTo(Option.some(10L));
            assertThat(index.lowestBaseWithin(1_003)).isEqualTo(Option.some(0L));
        }

        @Test
        void lowestBaseWithin_sumsWithoutOverflow_ofManyLargeBlocks() {
            var index = AnchorBlockIndex.empty();

            for (var base = 0L; base < 8; base++) {
                index = index.append(entry(base, base, Integer.MAX_VALUE)).unwrap();
            }

            assertThat(index.lowestBaseWithin(2L * Integer.MAX_VALUE)).isEqualTo(Option.some(6L));
        }
    }
}
