// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.entity;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.CoreError;
import org.pragmatica.lang.io.TimeSpan;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.lang.Promise.promise;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.lang.utils.Causes.cause;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;


/// #4333: concurrent callers of one arc share a round, but only one that has not been submitted yet. A round in
/// flight may be ordered before a write the caller must see, so joining it serves a stale read.
@Timeout(120)
class EntityLinearizableBarrierCoalescingTest {
    private static final TimeSpan LONG = timeSpan(30).seconds();
    private static final TimeSpan SHORT = timeSpan(500).millis();
    private static final String ARC = "entity:accounts";

    @Test
    void awaitRound_seesTheWrite_committedAfterTheRoundInFlightWasSubmitted() {
        var log = new ControlledLog();
        var barrier = EntityLinearizableBarrier.noOpRound(log::submit, LONG);
        var first = barrier.awaitRound(ARC, 0);
        var write = log.commitWrite();
        var read = barrier.awaitRound(ARC, 0).map(_ -> log.applied());

        log.complete(0);
        log.completeEveryRound();
        succeeds(first);
        assertThat(succeeds(read)).as("STALE READ: the read was served from a view older than write %d", write)
                  .isGreaterThanOrEqualTo(write);
    }

    @Test
    void awaitRound_sharesExactlyOneFurtherRound_forAllCallersArrivingDuringAFlight() {
        var log = new ControlledLog();
        var barrier = EntityLinearizableBarrier.noOpRound(log::submit, LONG);
        var first = barrier.awaitRound(ARC, 0);
        var waiting = IntStream.range(0, 64).mapToObj(_ -> barrier.awaitRound(ARC, 0)).toList();

        assertThat(log.submitted()).as("rounds submitted while the first is in flight").isEqualTo(1);
        log.complete(0);
        succeeds(first);
        log.awaitSubmitted(2);
        assertThat(waiting).as("the waiting callers need their own round").noneMatch(Promise::isResolved);
        log.complete(1);
        waiting.forEach(EntityLinearizableBarrierCoalescingTest::succeeds);
        assertThat(log.submitted()).as("rounds for 1 + 64 callers").isEqualTo(2);
    }

    @Test
    void awaitRound_seesTheWrite_committedAfterTheWaitingRoundWasSubmittedInItsTurn() {
        var log = new ControlledLog();
        var barrier = EntityLinearizableBarrier.noOpRound(log::submit, LONG);
        var first = barrier.awaitRound(ARC, 0);
        var second = barrier.awaitRound(ARC, 0);

        log.complete(0);
        succeeds(first);
        log.awaitSubmitted(2);
        var write = log.commitWrite();
        var read = barrier.awaitRound(ARC, 0).map(_ -> log.applied());

        log.complete(1);
        log.completeEveryRound();
        succeeds(second);
        assertThat(succeeds(read)).as("STALE READ: the read was served from a view older than write %d", write)
                  .isGreaterThanOrEqualTo(write);
    }

    @Test
    void awaitRound_startsANewRound_whenTheArcIsIdleAgain() {
        var log = new ControlledLog();
        var barrier = EntityLinearizableBarrier.noOpRound(log::submit, LONG);

        log.completeEveryRound();
        succeeds(barrier.awaitRound(ARC, 0));
        succeeds(barrier.awaitRound(ARC, 0));
        assertThat(log.submitted()).isEqualTo(2);
    }

    @Test
    void awaitRound_doesNotShare_acrossArcs() {
        var log = new ControlledLog();
        var barrier = EntityLinearizableBarrier.noOpRound(log::submit, LONG);
        var rounds = List.of(barrier.awaitRound(ARC, 0), barrier.awaitRound(ARC, 1), barrier.awaitRound("other", 0));

        assertThat(log.submitted()).isEqualTo(3);
        log.completeEveryRound();
        rounds.forEach(EntityLinearizableBarrierCoalescingTest::succeeds);
    }

    @Test
    void awaitRound_failsOnlyTheCallersOfTheFailedRound_andStartsTheNext() {
        var log = new ControlledLog();
        var barrier = EntityLinearizableBarrier.noOpRound(log::submit, LONG);
        var refusal = cause("round refused");
        var failing = barrier.awaitRound(ARC, 0);
        var waiting = List.of(barrier.awaitRound(ARC, 0), barrier.awaitRound(ARC, 0));

        log.fail(0, refusal);
        failing.await(LONG)
               .onSuccess(_ -> fail("the round failed"))
               .onFailure(cause -> assertThat(cause).isEqualTo(refusal));
        log.awaitSubmitted(2);
        log.complete(1);
        waiting.forEach(EntityLinearizableBarrierCoalescingTest::succeeds);
    }

    @Test
    void awaitRound_failsOnlyTheCallersOfTheTimedOutRound_andStartsTheNext() {
        var log = new ControlledLog();
        var barrier = EntityLinearizableBarrier.noOpRound(log::submit, SHORT);
        var expiring = barrier.awaitRound(ARC, 0);

        log.completeLaterRounds();
        var waiting = List.of(barrier.awaitRound(ARC, 0), barrier.awaitRound(ARC, 0));

        expiring.await(LONG)
                .onSuccess(_ -> fail("the round never completed"))
                .onFailure(cause -> assertThat(cause).isInstanceOf(CoreError.Timeout.class));
        waiting.forEach(EntityLinearizableBarrierCoalescingTest::succeeds);
        // Not an exact count: a stall longer than SHORT before the two later calls gives each its own round.
        assertThat(log.submitted()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void awaitRound_leavesTheOtherCallersAlone_whenOneResolvesItsOwnPromise() {
        var log = new ControlledLog();
        var barrier = EntityLinearizableBarrier.noOpRound(log::submit, LONG);

        barrier.awaitRound(ARC, 0);
        var abandoned = barrier.awaitRound(ARC, 0);
        var waiting = barrier.awaitRound(ARC, 0);

        abandoned.fail(cause("caller gave up"));
        log.complete(0);
        log.awaitSubmitted(2);
        assertThat(waiting.isResolved()).isFalse();
        log.complete(1);
        succeeds(waiting);
    }

    /// Steps chained on a finished caller run inline while its round resolves. The waiting round must be submitted
    /// before that: its timeout starts at submission, so until then its callers wait without a bound.
    @Test
    void awaitRound_submitsTheWaitingRound_whileACallerOfTheFinishedOneIsStillBusy() {
        var log = new ControlledLog();
        var barrier = EntityLinearizableBarrier.noOpRound(log::submit, LONG);
        var release = new CountDownLatch(1);
        var busy = barrier.awaitRound(ARC, 0).map(_ -> holdUntil(release));
        var waiting = barrier.awaitRound(ARC, 0);

        log.complete(0);
        log.awaitSubmitted(2);
        log.complete(1);
        succeeds(waiting);
        release.countDown();
        succeeds(busy);
    }

    /// Arrivals race with completions: every caller is answered, none from a view older than its arrival, and the
    /// arc never has two rounds in flight.
    @Test
    void awaitRound_answersEveryCallerWithAFreshView_underConcurrentArrivalAndCompletion() throws InterruptedException {
        for (int iteration = 0; iteration < 300; iteration++) {
            var log = new ControlledLog();
            var barrier = EntityLinearizableBarrier.noOpRound(log::submitAsync, LONG);
            var stale = new AtomicInteger();
            var reads = new CopyOnWriteArrayList<Promise<Unit>>();
            var start = new CountDownLatch(1);
            var threads = new ArrayList<Thread>();

            for (int caller = 0; caller < 16; caller++) {
                threads.add(Thread.ofVirtual().start(() -> arrive(log, barrier, start, reads, stale)));
            }

            start.countDown();
            for (var thread : threads) {
                thread.join();
            }

            assertThat(reads).hasSize(16 * 8);
            reads.forEach(EntityLinearizableBarrierCoalescingTest::succeeds);
            assertThat(stale.get()).as("STALE READS in iteration %d", iteration).isZero();
            assertThat(log.maxInFlight()).as("rounds in flight at once, iteration %d", iteration).isEqualTo(1);
        }
    }

    private static void arrive(ControlledLog log,
                               EntityLinearizableBarrier barrier,
                               CountDownLatch start,
                               List<Promise<Unit>> reads,
                               AtomicInteger stale) {
        try {
            start.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        for (int i = 0; i < 8; i++) {
            var write = log.commitWrite();

            reads.add(barrier.awaitRound(ARC, 0).map(_ -> countIfStale(log.applied() < write, stale)));
            Thread.yield ();
        }
    }

    private static Unit holdUntil(CountDownLatch release) {
        try {
            release.await(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        return Unit.unit();
    }

    private static Unit countIfStale(boolean isStale, AtomicInteger stale) {
        if (isStale) {
            stale.incrementAndGet();
        }

        return Unit.unit();
    }

    private static <T> T succeeds(Promise<T> promise) {
        return promise.await(LONG)
                      .onFailure(cause -> fail("caller failed: " + cause.message()))
                      .unwrap();
    }

    /// One total order of writes and rounds. A round is ordered when it is submitted; completing it applies
    /// everything ordered up to it on this node, and nothing later.
    private static final class ControlledLog {
        private final AtomicLong ordered = new AtomicLong();
        private final AtomicLong applied = new AtomicLong();
        private final List<Round> rounds = new CopyOnWriteArrayList<>();
        private final AtomicBoolean completing = new AtomicBoolean();
        private final AtomicInteger inFlight = new AtomicInteger();
        private final AtomicInteger maxInFlight = new AtomicInteger();

        private record Round(long position, Promise<List<Object>> outcome) {}

        long commitWrite() {
            return ordered.incrementAndGet();
        }

        long applied() {
            return applied.get();
        }

        int submitted() {
            return rounds.size();
        }

        int maxInFlight() {
            return maxInFlight.get();
        }

        Promise<List<Object>> submit(List<KVCommand<AetherKey>> commands) {
            var round = order(commands);

            if (completing.get()) {
                complete(round);
            }

            return round.outcome();
        }

        Promise<List<Object>> submitAsync(List<KVCommand<AetherKey>> commands) {
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            var round = order(commands);

            Thread.ofVirtual().start(() -> finish(round));

            return round.outcome();
        }

        private void finish(Round round) {
            Thread.yield ();
            inFlight.decrementAndGet();
            complete(round);
        }

        private Round order(List<KVCommand<AetherKey>> commands) {
            assertThat(commands).hasSize(1).first().isInstanceOf(KVCommand.Noop.class);
            var round = new Round(ordered.incrementAndGet(), promise());

            rounds.add(round);

            return round;
        }

        private void complete(Round round) {
            applied.accumulateAndGet(round.position(), Math::max);
            round.outcome().succeed(List.of());
        }

        void complete(int index) {
            complete(rounds.get(index));
        }

        /// Rounds submitted so far stay open.
        void completeLaterRounds() {
            completing.set(true);
        }

        /// The flag first: a round submitted meanwhile either sees it or is already in the list.
        void completeEveryRound() {
            completeLaterRounds();
            rounds.forEach(this::complete);
        }

        void fail(int index, Cause cause) {
            rounds.get(index).outcome().fail(cause);
        }

        void awaitSubmitted(int expected) {
            var deadline = System.nanoTime() + timeSpan(10).seconds().nanos();

            while (rounds.size() < expected && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }

            assertThat(rounds).as("the next round must be submitted").hasSize(expected);
        }
    }
}
