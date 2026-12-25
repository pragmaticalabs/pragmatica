// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;

import java.util.List;

import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionEpochStart;
import org.pragmatica.aether.slice.stream.OwnerEpoch;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.stream.engine.PositionVerdict.Invalid.invalid;
import static org.pragmatica.aether.stream.engine.PositionVerdict.NotJudged.notJudged;
import static org.pragmatica.aether.stream.engine.PositionVerdict.Valid.valid;
import static org.pragmatica.aether.stream.engine.StoredPosition.storedPosition;
import static org.pragmatica.aether.stream.engine.StoredPosition.throughOffset;
import static org.assertj.core.api.Assertions.assertThat;


/// A position from a log that was replaced is never reported valid. `TERM` is the present term unless a test says otherwise; a start names the first
/// offset of its epoch.
class StoredPositionTest {
    private static final long TERM = 7;
    private static final long NEXT_TERM = 8;

    private static OwnerEpoch epoch(long term, long seq) {
        return OwnerEpoch.ownerEpoch(term, seq).unwrap();
    }

    private static PartitionEpochStart start(long term, long seq, long offset) {
        return PartitionEpochStart.partitionEpochStart(epoch(term, seq), offset);
    }

    @Test
    void startOfItsOwnEpochBelowIt_isValid() {
        assertThat(storedPosition(epoch(TERM, 2), 500).judge(List.of(start(TERM, 1, 0), start(TERM, 2, 100)), TERM)).isEqualTo(valid(500));
    }

    @Test
    void startOfAnEarlierEpochBelowIt_isValid() {
        assertThat(storedPosition(epoch(TERM, 2), 500).judge(List.of(start(TERM, 1, 100)), TERM)).isEqualTo(valid(500));
    }

    @Test
    void laterStartBelowIt_isInvalidFromThatStart() {
        assertThat(storedPosition(epoch(TERM, 1), 500).judge(List.of(start(TERM, 1, 0), start(TERM, 2, 499)), TERM)).isEqualTo(invalid(499));
    }

    @Test
    void laterStartAtItsNextOffset_isValid() {
        assertThat(storedPosition(epoch(TERM, 1), 500).judge(List.of(start(TERM, 1, 0), start(TERM, 2, 500)), TERM)).isEqualTo(valid(500));
    }

    /// The record at the start offset is the first one the later epoch wrote, so a position that covers it names a replaced record.
    @Test
    void laterStartAtTheLastCoveredOffset_isInvalid() {
        assertThat(throughOffset(epoch(TERM, 1), 500).judge(List.of(start(TERM, 1, 0), start(TERM, 2, 500)), TERM)).isEqualTo(invalid(500));
    }

    @Test
    void laterStartJustAboveTheLastCoveredOffset_isValid() {
        assertThat(throughOffset(epoch(TERM, 1), 499).judge(List.of(start(TERM, 1, 0), start(TERM, 2, 500)), TERM)).isEqualTo(valid(500));
    }

    @Test
    void severalLaterStarts_theLowestIsTheEffectiveOffset() {
        var starts = List.of(start(TERM, 1, 0), start(TERM, 2, 100), start(TERM, 3, 200), start(TERM, 4, 300));

        assertThat(storedPosition(epoch(TERM, 1), 500).judge(starts, TERM)).isEqualTo(invalid(100));
        assertThat(storedPosition(epoch(TERM, 2), 500).judge(starts, TERM)).isEqualTo(invalid(200));
        assertThat(storedPosition(epoch(TERM, 1), 150).judge(starts, TERM)).as("only one of them lies below it").isEqualTo(invalid(100));
    }

    @Test
    void noStartOfThePresentTerm_isNotJudged() {
        var restored = List.of(start(TERM, 1, 0), start(TERM, 2, 100));

        assertThat(storedPosition(epoch(TERM, 2), 500).judge(restored, NEXT_TERM)).as("nothing committed since the restore").isEqualTo(notJudged());
        assertThat(storedPosition(epoch(TERM, 1), 500).judge(restored, NEXT_TERM)).as("a known later start decides nothing yet").isEqualTo(notJudged());
        assertThat(storedPosition(epoch(TERM, 1), 0).judge(List.of(), TERM)).as("no start at all").isEqualTo(notJudged());
    }

    /// The log was lost and the cluster restored: the first start of the present term is what makes the old position invalid. The new term's seq
    /// starts over, so the term decides the order.
    @Test
    void firstStartOfThePresentTerm_makesThePositionOfTheLostLogInvalid() {
        var lost = List.of(start(TERM, 1, 0), start(TERM, 9, 100), start(NEXT_TERM, 1, 100));

        assertThat(storedPosition(epoch(TERM, 9), 500).judge(lost, NEXT_TERM)).isEqualTo(invalid(100));
    }

    /// The control: the log survived, so the new term starts where the old one ended.
    @Test
    void firstStartOfThePresentTermAtTheEndOfASurvivingLog_keepsThePositionValid() {
        var kept = List.of(start(TERM, 1, 0), start(NEXT_TERM, 1, 800));

        assertThat(storedPosition(epoch(TERM, 1), 500).judge(kept, NEXT_TERM)).isEqualTo(valid(500));
    }
}
