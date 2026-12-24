// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;

import java.util.List;

import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionEpochStart;
import org.pragmatica.aether.slice.stream.OwnerEpoch;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionEpochStart.partitionEpochStart;
import static org.pragmatica.aether.stream.engine.LocalLog.localLog;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;


class LocalLogTest {
    private static final PartitionEpochStart FIRST = start(1, 0);
    private static final PartitionEpochStart SECOND = start(2, 4);

    private static PartitionEpochStart start(long seq, long offset) {
        return partitionEpochStart(epoch(seq), offset);
    }

    private static OwnerEpoch epoch(long seq) {
        return OwnerEpoch.ownerEpoch(1, seq).unwrap();
    }

    private static LocalLog durableLog(long low, long high, PartitionEpochStart... history) {
        return localLog(low, high, high, high, List.of(history));
    }

    @Test
    void epochAt_readsTheLastStartAtOrBelowTheOffset() {
        var log = durableLog(0, 9, FIRST, SECOND);

        assertThat(log.epochAt(-1)).isEqualTo(none());
        assertThat(log.epochAt(3)).isEqualTo(some(epoch(1)));
        assertThat(log.epochAt(4)).isEqualTo(some(epoch(2)));
        assertThat(log.epochAt(9)).isEqualTo(some(epoch(2)));
    }

    /// Epoch 2 began at 4, so what epoch 1 wrote from 4 on was never committed. The promise covered those records and goes with them.
    @Test
    void alignedTo_cutsTheRecordsALaterEpochReplaced() {
        assertThat(durableLog(0, 9, FIRST).alignedTo(List.of(FIRST, SECOND))).isEqualTo(localLog(0, 3, 3, 3, List.of(FIRST, SECOND)));
    }

    @Test
    void alignedTo_keepsTheWholeLog_whenTheLaterEpochBeganAtItsEnd() {
        assertThat(durableLog(0, 3, FIRST).alignedTo(List.of(FIRST, SECOND))).isEqualTo(localLog(0, 3, 3, 3, List.of(FIRST, SECOND)));
        assertThat(durableLog(0, 9, FIRST, SECOND).alignedTo(List.of(FIRST, SECOND, start(3, 10))).highOffset()).isEqualTo(9);
    }

    /// Epoch 2 wrote records here and lost to epoch 3, which began below them.
    @Test
    void alignedTo_cutsARunInTheMiddleOfTheHistory() {
        var log = durableLog(0, 9, FIRST, SECOND);

        assertThat(log.alignedTo(List.of(FIRST, SECOND, start(3, 6))).highOffset()).isEqualTo(5);
        assertThat(log.alignedTo(List.of(FIRST, start(3, 2))).highOffset()).isEqualTo(1);
    }

    /// The log holds no record below its low offset, so a cut below it leaves the log empty and never moves the low offset.
    @Test
    void alignedTo_emptiesALogThatBeginsAboveTheCut() {
        var log = durableLog(6, 9, FIRST).alignedTo(List.of(FIRST, SECOND));

        assertThat(log.lowOffset()).isEqualTo(6);
        assertThat(log.highOffset()).isEqualTo(5);
    }

    @Test
    void alignedTo_dropsTheRecordsNotYetDurable_andKeepsAPromiseAboveThem() {
        assertThat(localLog(0, 9, 7, 8, List.of(FIRST)).alignedTo(List.of(FIRST))).isEqualTo(localLog(0, 7, 7, 8, List.of(FIRST)));
    }

    /// The promise stays, because nothing tells whether a later epoch replaced those records.
    @Test
    void alignedTo_cutsALogThatBeginsWithRecordsOfUnknownEpoch_andKeepsThePromise() {
        assertThat(durableLog(0, 5).alignedTo(List.of(FIRST))).isEqualTo(localLog(0, -1, -1, 5, List.of(FIRST)));
        assertThat(durableLog(2, 9, SECOND).alignedTo(List.of(FIRST, SECOND))).isEqualTo(localLog(2, 1, 1, 9, List.of(FIRST, SECOND)));
        assertThat(durableLog(4, 9, SECOND).alignedTo(List.of(FIRST, SECOND))).isEqualTo(durableLog(4, 9, FIRST, SECOND));
    }

    /// The log lost the records from 3 on. Those a later epoch replaced are not missing; those it kept still are.
    @Test
    void alignedTo_lowersThePromise_whenALaterEpochReplacedOnlyLostRecords() {
        assertThat(localLog(0, 3, 3, 5, List.of(FIRST)).alignedTo(List.of(FIRST, SECOND))).isEqualTo(durableLog(0, 3, FIRST, SECOND));
        assertThat(localLog(0, 2, 2, 5, List.of(FIRST)).alignedTo(List.of(FIRST, SECOND)).isBelowPromise()).isTrue();
        assertThat(localLog(0, 2, 2, 3, List.of(FIRST, SECOND)).alignedTo(List.of(FIRST, start(3, 3)))).isEqualTo(durableLog(0,
                                                                                                                               2,
                                                                                                                               FIRST,
                                                                                                                               start(3, 3)));
    }

    @Test
    void synced_staysWithinTheLog_andNeverMovesBack() {
        var log = localLog(0, 9, 5, 5, List.of(FIRST));

        assertThat(log.synced(20).durableOffset()).isEqualTo(9);
        assertThat(log.synced(3).durableOffset()).isEqualTo(5);
        assertThat(log.synced(8).isSynced()).isFalse();
        assertThat(log.synced(9).isSynced()).isTrue();
    }

    @Test
    void restartedAt_keepsThePromiseAndTheHistory() {
        var log = durableLog(0, 9, FIRST, SECOND).restartedAt(20);

        assertThat(log).isEqualTo(localLog(20, 19, 19, 9, List.of(FIRST, SECOND)));
        assertThat(log.epochAt(19)).isEqualTo(some(epoch(2)));
        assertThat(log.isBelowPromise()).isFalse();
    }

    @Test
    void promised_neverMovesBack() {
        assertThat(localLog(0, 9, 7, -1, List.of()).promised().promisedOffset()).isEqualTo(7);
        assertThat(localLog(0, 5, 5, 8, List.of()).promised().promisedOffset()).isEqualTo(8);
        assertThat(localLog(0, 5, 5, 8, List.of()).isBelowPromise()).isTrue();
    }
}
