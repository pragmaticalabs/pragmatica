// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.retention;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.RetentionCombinator;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.RetentionPolicy;
import org.pragmatica.aether.slice.stream.ConsumerGroupId;
import org.pragmatica.aether.stream.storage.BlockIndexEntry;
import org.pragmatica.lang.Option;
import org.pragmatica.storage.BlockId;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.stream.retention.RetentionController.computeReclaimFloor;
import static org.assertj.core.api.Assertions.assertThat;

/// The failing inputs of streams lane R (plan 311-349): each states the floor `computeReclaimFloor` must return.
class RetentionControllerTest {
    private static final long NOW = 10_000L;
    private static final long MAX_AGE = 1_000L;
    private static final long EXPIRED = 5_000L;
    private static final long FRESH = 9_500L;
    private static final ConsumerGroupId GROUP = ConsumerGroupId.consumerGroupId("ns", "g", Option.none());
    private static final ConsumerGroupId OTHER = ConsumerGroupId.consumerGroupId("ns", "h", Option.none());

    /// Blocks `[0, 1199]` expired and `[1200, 1499]` fresh: the time floor is 1200.
    private static final List<BlockIndexEntry> TIME_BLOCKS = List.of(block(0, 1_199, EXPIRED, 100),
                                                                     block(1_200, 1_499, FRESH, 100));

    private static BlockIndexEntry block(long base, long end, long maxTimestampMs, int bytes) {
        return BlockIndexEntry.blockIndexEntry(base,
                                               end,
                                               maxTimestampMs,
                                               BlockId.blockId(("block-" + base).getBytes(StandardCharsets.UTF_8))
                                                      .unwrap(),
                                               "ref-" + base,
                                               bytes)
                              .unwrap();
    }

    private static RetentionPolicy time(RetentionCombinator combinator) {
        return RetentionPolicy.retentionPolicy(Option.some(MAX_AGE), Option.none(), Option.none(), false, combinator);
    }

    private static RetentionPolicy untilConsumed() {
        return RetentionPolicy.retentionPolicy(Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               true,
                                               RetentionCombinator.ANY);
    }

    private static RetentionPolicy count(long maxCount) {
        return RetentionPolicy.retentionPolicy(Option.none(),
                                               Option.none(),
                                               Option.some(maxCount),
                                               false,
                                               RetentionCombinator.ANY);
    }

    private static RetentionPolicy size(long maxBytes) {
        return RetentionPolicy.retentionPolicy(Option.none(),
                                               Option.some(maxBytes),
                                               Option.none(),
                                               false,
                                               RetentionCombinator.ANY);
    }

    private static long floor(RetentionPolicy policy,
                              List<BlockIndexEntry> blocks,
                              Option<Long> entity,
                              Map<ConsumerGroupId, Long> committed,
                              Map<ConsumerGroupId, Long> backedUp,
                              boolean backup,
                              long sealedThrough,
                              long currentLow) {
        return computeReclaimFloor(policy, blocks, entity, committed, backedUp, backup, sealedThrough, currentLow, NOW);
    }

    @Test
    void timeRetentionStopsAtTheBackedUpCursor_r1() {
        var floor = floor(time(RetentionCombinator.ANY),
                          TIME_BLOCKS,
                          Option.none(),
                          Map.of(GROUP, 1_000L),
                          Map.of(GROUP, 400L),
                          true,
                          1_500,
                          0);

        assertThat(floor).isEqualTo(400L);
    }

    @Test
    void untilConsumedStopsAtTheBackedUpCursor_r4() {
        var floor = floor(untilConsumed(),
                          TIME_BLOCKS,
                          Option.none(),
                          Map.of(GROUP, 1_000L),
                          Map.of(GROUP, 400L),
                          true,
                          1_500,
                          0);

        assertThat(floor).isEqualTo(400L);
    }

    @Test
    void stalledGroupDoesNotPinTimeRetention_r2() {
        var floor = floor(time(RetentionCombinator.ANY),
                          TIME_BLOCKS,
                          Option.none(),
                          Map.of(GROUP, 300L),
                          Map.of(GROUP, 300L),
                          true,
                          1_500,
                          0);

        assertThat(floor).isEqualTo(1_200L);
    }

    @Test
    void countRetentionDuringAnOutageIsNotClamped_r3() {
        var floor = floor(count(100),
                          TIME_BLOCKS,
                          Option.none(),
                          Map.of(GROUP, 1_000L),
                          Map.of(GROUP, 400L),
                          true,
                          1_500,
                          0);

        assertThat(floor).isEqualTo(1_400L);
    }

    @Test
    void entityCheckpointClampsThePolicyFloor() {
        var blocks = List.of(block(0, 899, EXPIRED, 100), block(900, 1_499, FRESH, 100));
        var floor = floor(time(RetentionCombinator.ANY), blocks, Option.some(500L), Map.of(), Map.of(), false, 1_500, 0);

        assertThat(floor).isEqualTo(500L);
    }

    @Test
    void floorNeverFallsBelowTheCurrentLow() {
        var floor = floor(time(RetentionCombinator.ANY), TIME_BLOCKS, Option.none(), Map.of(), Map.of(), false, 1_500, 1_300);

        assertThat(floor).isEqualTo(1_300L);
    }

    @Test
    void floorNeverRisesAboveSealedThrough() {
        var floor = floor(time(RetentionCombinator.ANY), TIME_BLOCKS, Option.none(), Map.of(), Map.of(), false, 800, 0);

        assertThat(floor).isEqualTo(800L);
    }

    @Test
    void sizeRetentionSumsTheBlockBytesOfTheIndex() {
        var blocks = List.of(block(0, 9, EXPIRED, 100),
                             block(10, 19, EXPIRED, 1_000),
                             block(20, 29, EXPIRED, 10),
                             block(30, 39, EXPIRED, 10));
        // 20 + 1000 bytes do not fit in 500: the kept blocks are [20, 29] and [30, 39]; an equal-size estimate keeps one.
        var floor = floor(size(500), blocks, Option.none(), Map.of(), Map.of(), true, 40, 0);

        assertThat(floor).isEqualTo(20L);
    }

    @Test
    void anyTakesTheHighestDeclaredFloor() {
        var policy = RetentionPolicy.retentionPolicy(Option.some(MAX_AGE),
                                                     Option.none(),
                                                     Option.some(600L),
                                                     false,
                                                     RetentionCombinator.ANY);

        assertThat(floor(policy, TIME_BLOCKS, Option.none(), Map.of(), Map.of(), false, 1_500, 0)).isEqualTo(1_200L);
    }

    @Test
    void allTakesTheLowestDeclaredFloor() {
        var policy = RetentionPolicy.retentionPolicy(Option.some(MAX_AGE),
                                                     Option.none(),
                                                     Option.some(600L),
                                                     false,
                                                     RetentionCombinator.ALL);

        assertThat(floor(policy, TIME_BLOCKS, Option.none(), Map.of(), Map.of(), false, 1_500, 0)).isEqualTo(900L);
    }

    @Test
    void untilConsumedTakesTheSlowestGroup() {
        var floor = floor(untilConsumed(),
                          TIME_BLOCKS,
                          Option.none(),
                          Map.of(GROUP, 1_000L, OTHER, 700L),
                          Map.of(),
                          false,
                          1_500,
                          0);

        assertThat(floor).isEqualTo(700L);
    }

    @Test
    void emptyInputsReturnTheCurrentLow() {
        assertThat(floor(time(RetentionCombinator.ANY), List.of(), Option.none(), Map.of(), Map.of(), true, 0, 7)).isEqualTo(7L);
        assertThat(floor(untilConsumed(), List.of(), Option.none(), Map.of(), Map.of(), true, 1_500, 7)).isEqualTo(7L);
        assertThat(floor(size(10), List.of(), Option.none(), Map.of(), Map.of(), true, 0, 7)).isEqualTo(7L);
    }

    @Test
    void aPolicyDeclaringNothingReclaimsNothing() {
        var policy = RetentionPolicy.retentionPolicy(Option.none(), Option.none(), Option.none(), false, RetentionCombinator.ANY);

        assertThat(floor(policy, TIME_BLOCKS, Option.none(), Map.of(), Map.of(), false, 1_500, 250)).isEqualTo(250L);
    }
}
