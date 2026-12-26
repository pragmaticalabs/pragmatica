// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.ntt;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

import org.pragmatica.aether.deployment.cluster.DrainReason;
import org.pragmatica.aether.deployment.drain.InFlightRequestTracker;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.TokenCompare;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.Time;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// D1 C3: the hold-answer seam in [DrainProcedure]'s quiesced exit gate. The types are pinned arm by arm; the gate is pinned by
/// the supplier being consulted (positive control) and by the exit happening only on NOT_HELD. The grace fork must ignore it.
class HoldAnswerSeamTest {
    private static final DrainReason TEST_REASON = DrainReason.COMMANDED;
    private static final Duration SETTLE = Duration.ofMillis(400);

    @Nested
    class Types {
        @Test
        void compare_zeroOnEitherSide_isUnknown() {
            assertThat(TokenCompare.compare(0, 7)).isEqualTo(TokenCompare.UNKNOWN);
            assertThat(TokenCompare.compare(7, 0)).isEqualTo(TokenCompare.UNKNOWN);
            assertThat(TokenCompare.compare(0, 0)).isEqualTo(TokenCompare.UNKNOWN);
        }

        @Test
        void compare_knownTokens_equalOrDifferent() {
            assertThat(TokenCompare.compare(5, 5)).isEqualTo(TokenCompare.KNOWN_EQUAL);
            assertThat(TokenCompare.compare(5, 6)).isEqualTo(TokenCompare.KNOWN_DIFFERENT);
        }

        @Test
        void strongest_allNinePairs_pickHigherRank() {
            var h = HoldAnswer.HELD;
            var n = HoldAnswer.NOT_HELD;
            var u = HoldAnswer.UNKNOWN;

            assertThat(HoldAnswer.strongest(h, h)).isEqualTo(h);
            assertThat(HoldAnswer.strongest(h, u)).isEqualTo(h);
            assertThat(HoldAnswer.strongest(h, n)).isEqualTo(h);
            assertThat(HoldAnswer.strongest(u, h)).isEqualTo(h);
            assertThat(HoldAnswer.strongest(u, u)).isEqualTo(u);
            assertThat(HoldAnswer.strongest(u, n)).isEqualTo(u);
            assertThat(HoldAnswer.strongest(n, h)).isEqualTo(h);
            assertThat(HoldAnswer.strongest(n, u)).isEqualTo(u);
            assertThat(HoldAnswer.strongest(n, n)).isEqualTo(n);
        }

        @Test
        void holdAnswer_declaredOrderEndsWithUnknown() {
            assertThat(HoldAnswer.values()).containsExactly(HoldAnswer.HELD, HoldAnswer.NOT_HELD, HoldAnswer.UNKNOWN);
        }

        @Test
        void drainEpisode_carriesNodeAndProcessToken() {
            var node = NodeId.nodeId("node-a").unwrap();
            var episode = DrainEpisode.drainEpisode(node, 42L);

            assertThat(episode.node()).isEqualTo(node);
            assertThat(episode.processToken()).isEqualTo(42L);
        }

        @Test
        void notHeld_answersNotHeldForAnyEpisode() {
            var node = NodeId.nodeId("node-a").unwrap();

            assertThat(HoldAnswerSource.notHeld().holdAnswer(DrainEpisode.drainEpisode(node, 0))).isEqualTo(HoldAnswer.NOT_HELD);
            assertThat(HoldAnswerSource.notHeld().holdAnswer(DrainEpisode.drainEpisode(node, 9))).isEqualTo(HoldAnswer.NOT_HELD);
        }
    }

    @Nested
    class Gate {
        @Test
        void defaultFactory_exitsAtQuiescence_asBefore() {
            var exits = new AtomicInteger(0);
            var procedure = DrainProcedure.drainProcedure(InFlightRequestTracker.inFlightRequestTracker(),
                                                          () -> {},
                                                          reason -> {},
                                                          window -> Promise.success(DepartureOutcome.COMPLETED),
                                                          exits::incrementAndGet);

            procedure.initiate(TEST_REASON);
            await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> assertThat(exits.get()).isEqualTo(1));
        }

        @Test
        void notHeldSupplier_exitsAtQuiescence() {
            var exits = new AtomicInteger(0);
            var procedure = procedure(exits, () -> HoldAnswer.NOT_HELD, timeSpan(30).seconds());

            procedure.initiate(TEST_REASON);
            await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> assertThat(exits.get()).isEqualTo(1));
        }

        @Test
        void heldSupplier_noExit_afterTrackerAndPushSettle() {
            var exits = new AtomicInteger(0);
            var asked = new AtomicInteger(0);
            var procedure = procedure(exits, () -> counted(asked, HoldAnswer.HELD), timeSpan(30).seconds());

            procedure.initiate(TEST_REASON);
            assertWaits(procedure, exits, asked);
        }

        @Test
        void unknownSupplier_noQuiescedExit() {
            var exits = new AtomicInteger(0);
            var asked = new AtomicInteger(0);
            var procedure = procedure(exits, () -> counted(asked, HoldAnswer.UNKNOWN), timeSpan(30).seconds());

            procedure.initiate(TEST_REASON);
            assertWaits(procedure, exits, asked);
        }

        @Test
        void graceExpiry_exitsEvenWhenHeld() {
            var exits = new AtomicInteger(0);
            var asked = new AtomicInteger(0);
            var procedure = procedure(exits, () -> counted(asked, HoldAnswer.HELD), timeSpan(150).millis());

            procedure.initiate(TEST_REASON);
            await().atMost(2, TimeUnit.SECONDS)
                 .untilAsserted(() -> {
                                    assertThat(exits.get()).isEqualTo(1);
                                    assertThat(procedure.state()).isEqualTo(DrainProcedure.DrainState.EXITED);
                                });
        }

        @Test
        void holdReleasedAfterPushSettles_isNotSeen_exitComesAtGrace() {
            var exits = new AtomicInteger(0);
            var asked = new AtomicInteger(0);
            var answer = new AtomicReference<>(HoldAnswer.HELD);
            var procedure = procedure(exits, () -> counted(asked, answer.get()), timeSpan(2).seconds());

            procedure.initiate(TEST_REASON);
            await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> assertThat(asked.get()).isEqualTo(1));
            answer.set(HoldAnswer.NOT_HELD);
            // TRIPWIRE: pins the C3 contract (one read, at push settle). Fails when a re-read exists.
            await().during(SETTLE)
                 .atMost(Duration.ofSeconds(2))
                 .untilAsserted(() -> assertThat(exits.get())
                     .as("enable the re-read arm when D2 binds a real HoldAnswerSource")
                     .isZero());
            await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertThat(exits.get()).isEqualTo(1));
            assertThat(asked.get()).as("the supplier is read once per drain, never again").isEqualTo(1);
        }

        @Test
        @Disabled("enable the re-read arm when D2 binds a real HoldAnswerSource: a hold released after the push settled takes the quiesced exit")
        void holdReleasedAfterPushSettles_exitsBeforeGrace() {
            var exits = new AtomicInteger(0);
            var asked = new AtomicInteger(0);
            var answer = new AtomicReference<>(HoldAnswer.HELD);
            var procedure = procedure(exits, () -> counted(asked, answer.get()), timeSpan(5).seconds());

            procedure.initiate(TEST_REASON);
            await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> assertThat(asked.get()).isGreaterThanOrEqualTo(1));
            answer.set(HoldAnswer.NOT_HELD);
            await().atMost(3, TimeUnit.SECONDS).untilAsserted(() -> assertThat(exits.get()).isEqualTo(1));
        }

        @Test
        void graceFork_neverReadsTheSupplier() {
            var exits = new AtomicInteger(0);
            var asked = new AtomicInteger(0);
            var procedure = DrainProcedure.drainProcedure(InFlightRequestTracker.inFlightRequestTracker(),
                                                          () -> {},
                                                          reason -> {},
                                                          window -> Promise.<DepartureOutcome>promise(),
                                                          exits::incrementAndGet,
                                                          timeSpan(200).millis(),
                                                          () -> counted(asked, HoldAnswer.HELD),
                                                          _ -> {},
                                                          _ -> {});

            procedure.initiate(TEST_REASON);
            await().atMost(3, TimeUnit.SECONDS).untilAsserted(() -> assertThat(exits.get()).isEqualTo(1));
            await().during(SETTLE)
                 .atMost(Duration.ofSeconds(2))
                 .untilAsserted(() -> assertThat(asked.get()).as("the grace fork must not consult the hold seam").isZero());
        }

        @Test
        void supplier_isNotReadBeforeThePushSettles() {
            var exits = new AtomicInteger(0);
            var asked = new AtomicInteger(0);
            var push = Promise.<DepartureOutcome>promise();
            var procedure = DrainProcedure.drainProcedure(InFlightRequestTracker.inFlightRequestTracker(),
                                                          () -> {},
                                                          reason -> {},
                                                          window -> push,
                                                          exits::incrementAndGet,
                                                          timeSpan(30).seconds(),
                                                          () -> counted(asked, HoldAnswer.NOT_HELD),
                                                          _ -> {},
                                                          _ -> {});

            procedure.initiate(TEST_REASON);
            await().during(SETTLE)
                 .atMost(Duration.ofSeconds(2))
                 .untilAsserted(() -> assertThat(asked.get()).as("no read while the push is pending").isZero());
            push.succeed(DepartureOutcome.COMPLETED);
            await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> assertThat(exits.get()).isEqualTo(1));
            assertThat(asked.get()).isEqualTo(1);
        }

        /// #3413 P6: the push-settled emitter runs once, when the push settles and not before, and whatever the hold answer says.
        /// Mutation: never run the emitter in `onPushSettled`, or run it from `initiate`.
        @Test
        void pushSettledEmitter_runsOnceWhenThePushSettles_evenWhenHeld() {
            var settled = new AtomicInteger(0);
            var push = Promise.<DepartureOutcome>promise();
            var procedure = DrainProcedure.drainProcedure(InFlightRequestTracker.inFlightRequestTracker(),
                                                          () -> {},
                                                          reason -> {},
                                                          window -> push,
                                                          () -> {},
                                                          () -> HoldAnswer.HELD,
                                                          _ -> settled.incrementAndGet(),
                                                          _ -> {});

            procedure.initiate(TEST_REASON);
            await().during(SETTLE)
                 .atMost(Duration.ofSeconds(5))
                 .untilAsserted(() -> assertThat(settled.get()).as("no emit while the push is pending").isZero());
            push.succeed(DepartureOutcome.COMPLETED);
            await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertThat(settled.get()).isEqualTo(1));
        }

        /// #4457: the grace deadline is set when the drain starts, before anything else hears of the drain; the store is closed at the
        /// present time when the push settles, before the node reports it, and again before the SWIM leave and the exit.
        @Test
        void readDeadline_isGraceAtTheStart_thenNowBeforeTheSettledReport_andBeforeTheLeave() {
            var events = new CopyOnWriteArrayList<String>();
            var push = Promise.<DepartureOutcome>promise();
            var startedAt = System.nanoTime();
            var procedure = readClosingProcedure(events, push, timeSpan(30).seconds(), startedAt);

            procedure.initiate(TEST_REASON);
            await().during(SETTLE)
                 .atMost(Duration.ofSeconds(5))
                 .untilAsserted(() -> assertThat(events).as("reads stay open while the push is pending")
                                                        .containsExactly("close at grace", "drain initiated"));
            push.succeed(DepartureOutcome.COMPLETED);
            await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertThat(events).contains("exit"));
            assertThat(events).containsExactly("close at grace", "drain initiated", "close now", "settled", "close now", "leave", "exit");
        }

        /// #4457: the grace fork halts with the push still pending: no settle closed the store, so the exit does, before the leave.
        @Test
        void graceFork_withThePushPending_closesReadsBeforeTheLeaveAndTheExit() {
            var events = new CopyOnWriteArrayList<String>();
            var procedure = readClosingProcedure(events, Promise.promise(), timeSpan(2).seconds(), System.nanoTime());

            procedure.initiate(TEST_REASON);
            await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertThat(events).contains("exit"));
            assertThat(events).containsExactly("close at grace", "drain initiated", "close now", "leave", "exit");
        }

        private static DrainProcedure readClosingProcedure(List<String> events,
                                                           Promise<DepartureOutcome> push,
                                                           TimeSpan grace,
                                                           long startedAt) {
            return DrainProcedure.drainProcedure(InFlightRequestTracker.inFlightRequestTracker(),
                                                 () -> events.add("leave"),
                                                 _ -> events.add("drain initiated"),
                                                 _ -> push,
                                                 () -> events.add("exit"),
                                                 grace,
                                                 () -> HoldAnswer.NOT_HELD,
                                                 _ -> events.add("settled"),
                                                 deadline -> events.add(closing(deadline, startedAt, grace)));
        }

        /// The grace deadline lies in the future when it is set; a close at the present time is already past when it is read here.
        private static String closing(long deadline, long startedAt, TimeSpan grace) {
            if (deadline <= System.nanoTime()) {
                return "close now";
            }

            return deadline >= startedAt + grace.nanos() && deadline <= System.nanoTime() + grace.nanos()
                   ? "close at grace"
                   : "close at a wrong time";
        }

        /// #3980 D2: the emitter receives how the push ended, and a failed or thrown push is AT_RISK, never COMPLETED; the exit is unchanged.
        /// Mutation: pass `COMPLETED` (or nothing) to the emitter; revert `result.or(...)` or `kickoffFailed` to `COMPLETED`.
        @Test
        void pushSettledEmitter_receivesTheOutcome_andAFailedOrThrownPushIsAtRisk_whileTheDrainStillExits() {
            assertThat(emittedFor(window -> Promise.success(DepartureOutcome.COMPLETED))).as("clean push")
                                                                                       .isEqualTo(DepartureOutcome.COMPLETED);
            assertThat(emittedFor(window -> Promise.success(DepartureOutcome.COMPLETED_WITH_DATA_AT_RISK))).as("push reports at risk")
                                                                                                         .isEqualTo(DepartureOutcome.COMPLETED_WITH_DATA_AT_RISK);
            assertThat(emittedFor(window -> Causes.cause("push failed").<DepartureOutcome>promise())).as("failed push")
                                                                                                    .isEqualTo(DepartureOutcome.COMPLETED_WITH_DATA_AT_RISK);
            assertThat(emittedFor(Gate::throwingPush)).as("thrown push")
                                                                    .isEqualTo(DepartureOutcome.COMPLETED_WITH_DATA_AT_RISK);
        }

        private static Promise<DepartureOutcome> throwingPush(DrainWindow window) {
            throw new IllegalStateException("push threw");
        }

        /// The outcome the emitter saw for `push`, after the drain exited (the quiesced exit is not gated on the outcome).
        private static DepartureOutcome emittedFor(Function<DrainWindow, Promise<DepartureOutcome>> push) {
            var emitted = new AtomicReference<DepartureOutcome>();
            var exits = new AtomicInteger();
            var procedure = DrainProcedure.drainProcedure(InFlightRequestTracker.inFlightRequestTracker(),
                                                          () -> {},
                                                          reason -> {},
                                                          push,
                                                          exits::incrementAndGet,
                                                          () -> HoldAnswer.NOT_HELD,
                                                          emitted::set,
                                                          _ -> {});

            procedure.initiate(TEST_REASON);
            await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertThat(exits.get()).isEqualTo(1));

            return emitted.get();
        }

        private static void assertWaits(DrainProcedure procedure, AtomicInteger exits, AtomicInteger asked) {
            // Positive control: the gate was reached and asked, so the missing exit comes from the answer, not from an unsettled push.
            await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> assertThat(asked.get()).isGreaterThanOrEqualTo(1));
            await().during(SETTLE)
                 .atMost(Duration.ofSeconds(2))
                 .untilAsserted(() -> {
                                    assertThat(exits.get()).isZero();
                                    assertThat(procedure.state()).isEqualTo(DrainProcedure.DrainState.DRAINING);
                                });
        }

        private static HoldAnswer counted(AtomicInteger asked, HoldAnswer answer) {
            asked.incrementAndGet();

            return answer;
        }

        private static DrainProcedure procedure(AtomicInteger exits, Supplier<HoldAnswer> answer, TimeSpan grace) {
            return DrainProcedure.drainProcedure(InFlightRequestTracker.inFlightRequestTracker(),
                                                 () -> {},
                                                 reason -> {},
                                                 window -> Promise.success(DepartureOutcome.COMPLETED),
                                                 exits::incrementAndGet,
                                                 grace,
                                                 answer,
                                                 _ -> {},
                                                 _ -> {});
        }
    }

    /// The hold-aware factory DrainAssembly calls: its supplier is the gate, and its grace window is the default 30 s, which the
    /// push's [DrainWindow] deadline (grace less HALT_SLACK) reveals.
    @Nested
    class HoldAwareFactory {
        @Test
        void heldSupplier_isConsulted_andForgoesTheQuiescedExit() {
            var exits = new AtomicInteger(0);
            var asked = new AtomicInteger(0);
            var procedure = DrainProcedure.drainProcedure(InFlightRequestTracker.inFlightRequestTracker(),
                                                          () -> {},
                                                          reason -> {},
                                                          window -> Promise.success(DepartureOutcome.COMPLETED),
                                                          exits::incrementAndGet,
                                                          () -> Gate.counted(asked, HoldAnswer.HELD),
                                                          _ -> {},
                                                          _ -> {});

            procedure.initiate(TEST_REASON);
            await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> assertThat(asked.get()).isEqualTo(1));
            await().during(SETTLE)
                 .atMost(Duration.ofSeconds(2))
                 .untilAsserted(() -> assertThat(exits.get()).as("a HELD answer through the factory must forgo the quiesced exit").isZero());
        }

        @Test
        void window_isDefaultGraceLessHaltSlack() {
            var remainingNanos = new AtomicReference<Long>();
            var procedure = DrainProcedure.drainProcedure(InFlightRequestTracker.inFlightRequestTracker(),
                                                          () -> {},
                                                          reason -> {},
                                                          window -> settledAt(remainingNanos, window),
                                                          () -> {},
                                                          () -> HoldAnswer.NOT_HELD,
                                                          _ -> {},
                                                          _ -> {});

            procedure.initiate(TEST_REASON);
            await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> assertThat(remainingNanos.get()).isNotNull());
            // default grace 30 s less HALT_SLACK 1 s = 29 s from the drain start; the push runs within the first seconds.
            assertThat(TimeUnit.NANOSECONDS.toMillis(remainingNanos.get())).isBetween(27_000L, 29_000L);
        }

        private static Promise<DepartureOutcome> settledAt(AtomicReference<Long> remainingNanos, DrainWindow window) {
            remainingNanos.set(window.legsDeadlineNanos() - Time.nanos());

            return Promise.success(DepartureOutcome.COMPLETED);
        }
    }
}
