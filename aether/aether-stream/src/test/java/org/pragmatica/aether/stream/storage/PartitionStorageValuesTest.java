// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.stream.storage.BlockFixtures.UID;
import static org.pragmatica.aether.stream.storage.BlockFixtures.epoch;
import static org.pragmatica.aether.stream.storage.BlockFixtures.failureOf;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.COUNT_BELOW_ZERO;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.NEXT_OFFSET_BELOW_FROM;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.OFFSET_BELOW_ZERO;


class PartitionStorageValuesTest {
    @Test
    void appendResult_refusesNegativeOffset() {
        assertThat(failureOf(AppendResult.appendResult(-1, 0)).message()).contains(OFFSET_BELOW_ZERO.message());
    }

    @Test
    void appendResult_refusesNegativeWriteSeq() {
        assertThat(failureOf(AppendResult.appendResult(0, -1)).message()).contains(COUNT_BELOW_ZERO.message());
    }

    @Test
    void appendResult_carriesBoth_whenNonNegative() {
        assertThat(AppendResult.appendResult(0, 0).unwrap()).isEqualTo(new AppendResult(0, 0));
    }

    @Test
    void readSlice_refusesNegativeFrom() {
        assertThat(failureOf(ReadSlice.readSlice(-1, List.of(), 0))).isEqualTo(OFFSET_BELOW_ZERO);
    }

    @Test
    void readSlice_refusesNextBelowFrom() {
        assertThat(failureOf(ReadSlice.readSlice(5, List.of(), 4))).isEqualTo(NEXT_OFFSET_BELOW_FROM);
    }

    @Test
    void readSlice_acceptsAnEmptySlice_whereTheReaderStands() {
        assertThat(ReadSlice.readSlice(5, List.of(), 5).unwrap().records()).isEmpty();
    }

    @Test
    void logBounds_refusesAnyNegativeOffset() {
        assertThat(failureOf(LogBounds.logBounds(0, 0, -1, 0, Option.none(), 0)).message()).contains(OFFSET_BELOW_ZERO.message());
    }

    @Test
    void logBounds_refusesNegativeCutGeneration() {
        assertThat(failureOf(LogBounds.logBounds(0, 0, 0, 0, Option.none(), -1)).message()).contains(COUNT_BELOW_ZERO.message());
    }

    @Test
    void logBounds_carriesAllSixFieldsAsOneValue() {
        var bounds = LogBounds.logBounds(1, 2, 3, 4, Option.some(epoch(2, 5)), 6).unwrap();

        assertThat(bounds).isEqualTo(new LogBounds(1, 2, 3, 4, Option.some(epoch(2, 5)), 6));
    }

    @Test
    void streamNames_followTheSpecForm() {
        assertThat(StreamNames.blockRefName(UID, 3, 10, 19)).isEqualTo("stream/00000000-0000-1111-0000-000000002222/p3/b10-19");
        assertThat(StreamNames.anchorName(UID, 3)).isEqualTo("stream/00000000-0000-1111-0000-000000002222/p3/index");
    }
}
