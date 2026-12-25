// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.lang.Unit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.ID;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.KIND;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.T0;

/// The two races of the E4 read marker (#3413 P13a, rows 16f and 16h). They race real threads from a pool of their own, so they run on real time,
/// apart from the rows of [DrainE4AnswerTest], which run on a controlled clock.
class DrainE4AnswerRaceTest {
    /// The bound on a wait for a tick or a marker removal that does not depend on E4's own timeout.
    private static final Duration EXPIRY = Duration.ofSeconds(60);
    private static final int RACE_REPETITIONS = 1000;
    private static final int CONCURRENT_TICKS = 4;

    private DrainE4World world;

    @BeforeEach
    void setUp() {
        world = DrainE4World.drainE4World();
        world.activate();
        world.notShownLive();
        world.startedHead(T0, KIND, ID);
    }

    @AfterEach
    void tearDown() {
        world.ctm().deactivate();
    }

    /// Looks at once and then every millisecond: the default first look and interval of 100 ms would be nearly all of the time of a round.
    private void awaitNoMarker() {
        await().pollDelay(Duration.ZERO)
               .pollInterval(Duration.ofMillis(1))
               .atMost(EXPIRY)
               .until(() -> world.ctm().e4Issues().isEmpty());
    }

    @Test
    void row16h_concurrentTicksOnOneHead_neverTwoReadsInFlight() throws Exception {
        world.answerHeld();

        for (var i = 0; i < RACE_REPETITIONS; i++) {
            awaitNoMarker();
            raceTicks(CONCURRENT_TICKS);
            world.completeAllHeld(InstanceStatus.RUNNING, false);
        }

        assertThat(world.maxOutstanding()).as("row 16h: %d rounds of %d simultaneous ticks, one marker put wins, so one read at a time".formatted(RACE_REPETITIONS,
                                                                                                                                                 CONCURRENT_TICKS))
                                          .isEqualTo(1);
    }

    /// The racing ticks are not awaited: with a held read the winner's promise stays open until the read is completed.
    private void raceTicks(int ticks) throws Exception {
        var gate = new CountDownLatch(1);

        try (var pool = Executors.newFixedThreadPool(ticks)) {
            var started = IntStream.range(0, ticks)
                                   .mapToObj(_ -> pool.submit(() -> startThen(gate, () -> world.ctm().e4Recheck())))
                                                    .toList();

            gate.countDown();

            for (var tick : started) {
                tick.get(EXPIRY.toSeconds(), TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void row16f_theIssueRacingTheCompletion_neverTwoInFlight() throws Exception {
        world.answerHeld();

        for (var i = 0; i < RACE_REPETITIONS; i++) {
            awaitNoMarker();
            world.heldTick();
            raceCompletionAgainstATick(world.heldReads() - 1);
            world.completeAllHeld(InstanceStatus.RUNNING, false);
        }

        assertThat(world.maxOutstanding()).as("row 16f: %d races of a tick against the completion of the read in flight, never two reads open at once".formatted(RACE_REPETITIONS))
                                          .isEqualTo(1);
    }

    /// The racing tick is not awaited: with a held read its promise stays open until the read or its timeout completes it.
    private void raceCompletionAgainstATick(int index) throws Exception {
        var gate = new CountDownLatch(1);

        try (var pool = Executors.newFixedThreadPool(2)) {
            var completion = pool.submit(() -> startThen(gate, () -> world.completeHeld(index, InstanceStatus.RUNNING, false)));
            var tick = pool.submit(() -> startThen(gate, () -> world.ctm().e4Recheck()));

            gate.countDown();
            completion.get(EXPIRY.toSeconds(), TimeUnit.SECONDS);
            tick.get(EXPIRY.toSeconds(), TimeUnit.SECONDS);
        }
    }

    private static Unit startThen(CountDownLatch gate, Runnable action) throws InterruptedException {
        gate.await();
        action.run();

        return Unit.unit();
    }
}
