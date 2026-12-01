// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceStatus;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.cluster.DrainE4World.A;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.ID;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.KIND;
import static org.pragmatica.aether.deployment.cluster.DrainE4World.T0;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// G31 reds (#3413 P13a), from verification lane 1: the tick has a production caller (F1), a marker is visible only in the tenure that issued it (R1, M4), a stale completion runs nothing (E43, M5). Each test states the property it pins.
class DrainE4G31Test {
    private static final Duration SETTLE = Duration.ofSeconds(10);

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

    /// Caller (iv) in PRODUCTION: G25 rows 12 and 22 claim a sighted head whose instance disappears without a reap event is granted on a later tick.
    /// Nothing here calls e4Recheck(); only the manager's own re-check timer (started by activate, 750 ms in this world) can read the head.
    /// Pinned invariant: the answer is set before the timer can read, and the await is on a SIGHTING (e4Sightings), not on a read: a read that
    /// met the default NotFound answer records no sighting, so waiting on reads let the test switch to NotFound with nothing sighted.
    @Test
    void f1_theProductionRecheckTimerReadsTheStartedHead_andGrantsAfterASighting() {
        world.answerFound(InstanceStatus.RUNNING, false);
        world.timerLive();
        await().atMost(SETTLE).until(() -> !world.ctm()
                                                 .e4Sightings()
                                                 .isEmpty());
        world.answerNotFound();
        await().atMost(SETTLE).until(() -> !world.terminatedSubmits()
                                                 .isEmpty());
    }

    /// G26 invariant: a marker is a read issued in the CURRENT tenure. A tick that derived its key in tenure e and puts its issue after a
    /// re-activation's clear must not leave an e-keyed marker that makes the new tenure's first tick skip (16c's property).
    @Test
    void r1_aTickDerivedBeforeAReactivation_leavesNoOldTenureMarkerInTheNewTenure() throws Exception {
        world.answerHeld();
        var inner = world.ctm().drainLedgerReader().get();
        var tickThread = new AtomicReference<Thread>();
        var calls = new AtomicInteger();
        var inside = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        world.ctm()
             .setDrainLedgerReader(() -> {
                                       if (Thread.currentThread() == tickThread.get() && calls.incrementAndGet() == 2) {
                                           inside.countDown();
                                           awaitQuietly(release);
                                       }

                                       return inner.get();
                                   });
        try (var pool = Executors.newSingleThreadExecutor()) {
            var tick = pool.submit(() -> {
                tickThread.set(Thread.currentThread());
                world.ctm()
                     .e4Recheck();
            });

            assertThat(inside.await(10, TimeUnit.SECONDS)).as("the tick reached deriveKey's ledger read after capturing the epoch")
                      .isTrue();
            world.reactivate();
            release.countDown();
            tick.get(10, TimeUnit.SECONDS);
        }

        world.heldTick();
        var current = world.ctm().drainTenure();

        assertThat(world.ctm().e4Issues().get(A)).as("a marker is in place after the new tenure's first tick")
                  .isNotNull();
        assertThat(world.ctm().e4Issues().get(A).key().epoch()).as("G26: the marker in force is a read issued in the current tenure %d, never the old tenure's".formatted(current))
                  .isEqualTo(current);
    }

    /// E4-3 / G26 M3: a completion whose key's tenure is no longer in force is dropped (no write, NO ANSWER) before E4-4. A NotFound for a sighted
    /// key, completing after a deactivate, must not reach E4-5's liveness question.
    @Test
    void e43_aStaleNotFoundCompletion_isDroppedBeforeTheAnswer() {
        world.answerFound(InstanceStatus.RUNNING, false);
        world.tick();
        assertThat(world.ctm().e4Sightings()).as("precondition: the key is sighted").hasSize(1);
        var asksBefore = world.livenessAsks();

        world.answerWith(id -> {
            world.ctm()
                 .deactivate();

            return EnvironmentError.instanceNotFound(new InstanceId(id)).promise();
        });
        world.tick();
        assertThat(world.submits()).as("no submit (E4-6 holds regardless)").isEmpty();
        assertThat(world.livenessAsks()).as("E4-3: the stale completion is dropped before the answer, so E4-5 is never asked")
                  .isEqualTo(asksBefore);
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
