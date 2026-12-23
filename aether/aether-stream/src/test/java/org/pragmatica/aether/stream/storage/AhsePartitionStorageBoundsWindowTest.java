// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.storage.AppendLogSeams;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.stream.storage.StreamsFixture.appendDurable;

/// C-A2B-FENCE item 3 (#4201): [AhsePartitionStorage#bounds] waits out an odd cut generation in a loop, so the stack depth does not
/// depend on how long the odd window lasts. The cut is held open for half a second; a recursing reader burns the stack of a
/// small-stack thread in that time, a looping one answers the post-cut bounds.
class AhsePartitionStorageBoundsWindowTest {
    private static final long HOLD_MILLIS = 500L;
    private static final long SMALL_STACK_BYTES = 256L * 1024;

    @TempDir
    Path root;

    private StreamsFixture fixture;
    private AhsePartitionStorage storage;

    @BeforeEach
    void open() {
        fixture = StreamsFixture.over(root);
        storage = fixture.open();
    }

    @AfterEach
    void close() {
        storage.close();
    }

    @Test
    @Timeout(30)
    void boundsDuringALongOddWindow_returnsThePostCutBounds_withoutStackGrowth() throws InterruptedException {
        appendDurable(storage, 5);
        var entered = new CountDownLatch(1);
        var answer = new AtomicReference<LogBounds>();
        var thrown = new AtomicReference<Throwable>();

        AppendLogSeams.holdCutOpen(fixture.log(), entered, HOLD_MILLIS);

        var cutter = new Thread(() -> storage.truncateFrom(3), "cutter");
        var reader = new Thread(null, () -> readBounds(answer, thrown), "reader", SMALL_STACK_BYTES);

        cutter.start();
        assertThat(entered.await(10, TimeUnit.SECONDS)).as("control: the cut reached its window").isTrue();
        assertThat(fixture.log().cutGeneration() % 2).as("control: the generation is odd while the cut is held").isEqualTo(1L);
        reader.start();
        reader.join(TimeUnit.SECONDS.toMillis(20));
        cutter.join(TimeUnit.SECONDS.toMillis(10));

        assertThat(thrown.get()).as("the reader neither recursed out of its stack nor failed").isNull();
        assertThat(answer.get()).as("the reader returned").isNotNull();
        assertThat(answer.get().cutGeneration() % 2).as("the answer is of an even generation").isZero();
        assertThat(answer.get().highOffset()).as("the answer is the post-cut bounds").isEqualTo(3L);
    }

    private void readBounds(AtomicReference<LogBounds> answer, AtomicReference<Throwable> thrown) {
        try {
            answer.set(storage.bounds());
        } catch (Throwable t) {
            thrown.set(t);
        }
    }
}
