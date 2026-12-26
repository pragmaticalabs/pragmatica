// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.ntt;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongConsumer;

import org.pragmatica.aether.config.TimeoutsConfig.ClusterTimeouts;
import org.pragmatica.aether.deployment.cluster.DrainReason;
import org.pragmatica.aether.deployment.drain.InFlightRequestTracker;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.ConsistentHashRing;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.dht.DHTError;
import org.pragmatica.dht.DHTNode;
import org.pragmatica.dht.storage.MemoryStorageEngine;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Time;
import org.pragmatica.testing.ControlledTime;
import org.pragmatica.testing.PollUntil;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.testlogging.LogCapture;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// Unit coverage for the §8.2 unified drain procedure (Phase 2b replacement for
/// `SelfDrainCoordinator`'s execution surface).
///
/// Scenarios:
///   * `initiate` is single-shot — second invocation is a no-op (CAS guard).
///   * `state()` advances `INACTIVE → DRAINING → EXITED` across one drain.
///   * Tracker gate is closed at `INACTIVE → DRAINING`, and the registered
///     `onAllDrained` callback fires the JVM-exit hook.
///   * A throwing `swimLeaveEmitter` does NOT prevent `jvmExit` from running
///     (drain is uninterruptible by best-effort side effects).
class DrainProcedureTest {
    private static final DrainReason TEST_REASON = DrainReason.COMMANDED;

    @RegisterExtension
    final ControlledTime time = ControlledTime.controlledTime();

    /// Runs every drain a test left running to its end, while time is still held.
    @AfterEach
    void endRunningDrains() {
        time.advance(timeSpan(31).seconds());
    }

    /// #2014: only a COMMANDED drain counts as planned for `QuorumLost` suppression. A QUORUM_LOSS self-drain is the
    /// node that really lost quorum and must stay loud. Returning `true` for every reason turns the second test red.
    @Nested
    class CommandedDrain {
        private DrainProcedure procedure() {
            return DrainProcedure.drainProcedure(InFlightRequestTracker.inFlightRequestTracker(),
                                                 () -> {},
                                                 () -> {},
                                                 timeSpan(5).seconds());
        }

        @Test
        void commanded_isCommandedOnlyAfterInitiate() {
            var procedure = procedure();

            assertThat(procedure.isCommandedDrain()).isFalse();
            procedure.initiate(DrainReason.COMMANDED);
            assertThat(procedure.isCommandedDrain()).isTrue();
        }

        @Test
        void quorumLossAndOtherReasons_areNotCommanded() {
            for (var reason : DrainReason.values()) {
                if (reason == DrainReason.COMMANDED) {
                    continue;
                }

                var procedure = procedure();

                procedure.initiate(reason);
                assertThat(procedure.isCommandedDrain()).as("reason %s", reason).isFalse();
            }
        }
    }

    /// #2439: only a CORE_ABSENCE drain counts as a self-fence for observer-lag suppression. Returning `true` for every
    /// reason turns the second test red.
    @Nested
    class CoreAbsenceDrain {
        private DrainProcedure procedure() {
            return DrainProcedure.drainProcedure(InFlightRequestTracker.inFlightRequestTracker(),
                                                 () -> {},
                                                 () -> {},
                                                 timeSpan(5).seconds());
        }

        @Test
        void coreAbsence_isCoreAbsenceOnlyAfterInitiate() {
            var procedure = procedure();

            assertThat(procedure.isCoreAbsenceDrain()).isFalse();
            procedure.initiate(DrainReason.CORE_ABSENCE);
            assertThat(procedure.isCoreAbsenceDrain()).isTrue();
        }

        @Test
        void commandedQuorumLossAndOtherReasons_areNotCoreAbsence() {
            for (var reason : DrainReason.values()) {
                if (reason == DrainReason.CORE_ABSENCE) {
                    continue;
                }

                var procedure = procedure();

                procedure.initiate(reason);
                assertThat(procedure.isCoreAbsenceDrain()).as("reason %s", reason).isFalse();
            }
        }

        /// #3374: a core absence that ends a drain already running for another reason makes it a self-fence too. The tracker holds work,
        /// so the drain is still running when it arrives.
        @Test
        void coreAbsenceDuringADrainOfAnotherReason_isCoreAbsence() {
            var tracker = InFlightRequestTracker.inFlightRequestTracker();
            var procedure = DrainProcedure.drainProcedure(tracker,
                                                          () -> {},
                                                          () -> {},
                                                          timeSpan(5).seconds());

            tracker.enter();
            procedure.initiate(DrainReason.COMMANDED);
            assertThat(procedure.isCoreAbsenceDrain()).as("control: commanded only").isFalse();
            procedure.initiate(DrainReason.CORE_ABSENCE);
            assertThat(procedure.isCoreAbsenceDrain()).isTrue();
        }
    }

    /// #3374: a worker cut off from the core must stop soon even when a request never ends, because the core may already be
    /// re-placing its slices. The factory gets the 30 s default, so the reason alone decides which grace runs.
    @Nested
    class GraceByReason {
        private static final TimeSpan DEFAULT_GRACE = timeSpan(30).seconds();
        private static final byte[] KEY = "key".getBytes(StandardCharsets.UTF_8);

        @Test
        @Timeout(20)
        void coreAbsence_withWorkThatNeverEnds_exitsAtTheShortGrace_notBefore() {
            var exits = new AtomicInteger(0);
            var procedure = procedureWithWorkInFlight(exits, DEFAULT_GRACE);

            procedure.initiate(DrainReason.CORE_ABSENCE);
            // The grace is given in full.
            time.never(() -> exits.get() > 0, timeSpan(4_999).millis());
            time.until(() -> exits.get() > 0, timeSpan(1).millis());
            assertThat(exits.get()).as("exits within the short grace").isEqualTo(1);
        }

        @Test
        @Timeout(20)
        void everyOtherReason_withWorkThatNeverEnds_isStillDrainingPastTheShortGrace() {
            var exits = new AtomicInteger(0);
            var others = Arrays.stream(DrainReason.values())
                               .filter(reason -> reason != DrainReason.CORE_ABSENCE)
                               .toList();

            others.forEach(reason -> startedWithWorkInFlight(reason, exits, DEFAULT_GRACE));
            time.advance(timeSpan(8).seconds());
            assertThat(others).isNotEmpty();
            assertThat(exits.get()).as("exits of %s", others).isZero();
        }

        /// The drain is single-shot, so a drain that started first for another reason would otherwise keep its own 30 s.
        @Test
        @Timeout(20)
        void coreAbsenceDuringARunningDrainOfAnyReason_endsItWithinTheShortGrace() {
            var exits = new AtomicInteger(0);
            var running = Arrays.stream(DrainReason.values())
                                .filter(reason -> reason != DrainReason.CORE_ABSENCE)
                                .map(reason -> startedWithWorkInFlight(reason, exits, DEFAULT_GRACE))
                                .toList();

            assertThat(running).isNotEmpty();
            running.forEach(procedure -> procedure.initiate(DrainReason.CORE_ABSENCE));
            time.until(() -> exits.get() == running.size(),
                       timeSpan(12).seconds());
            assertThat(exits.get()).isEqualTo(running.size());
        }

        /// The reference drain gets its core absence first, so if the shorter drain were lengthened, the reference would exit first.
        @Test
        @Timeout(30)
        void coreAbsenceDuringADrainWithTwoSecondsLeft_doesNotLengthenIt_andExitsOnce() {
            var exits = new AtomicInteger(0);
            var referenceExits = new AtomicInteger(0);

            startedWithWorkInFlight(DrainReason.CORE_ABSENCE, referenceExits, DEFAULT_GRACE);
            var procedure = startedWithWorkInFlight(DrainReason.COMMANDED, exits, timeSpan(2).seconds());

            procedure.initiate(DrainReason.CORE_ABSENCE);
            time.until(() -> exits.get() == 1, timeSpan(2).seconds());
            assertThat(referenceExits.get()).as("exits at its own earlier end, before the short grace of the reference")
                      .isZero();
            procedure.initiate(DrainReason.CORE_ABSENCE);
            time.advance(timeSpan(6).seconds());
            assertThat(exits.get()).as("a grace that ends after the exit changes nothing").isEqualTo(1);
        }

        /// The end of the drain is read through the window of a push that starts after both events.
        @Test
        @Timeout(20)
        void secondCoreAbsence_changesNothing_andALaterPushSeesTheShortenedEnd() {
            var tracker = InFlightRequestTracker.inFlightRequestTracker();
            var seen = new AtomicReference<DrainWindow>();
            var procedure = DrainProcedure.drainProcedure(tracker,
                                                          () -> {},
                                                          reason -> {},
                                                          window -> neverSettled(seen, window),
                                                          () -> {},
                                                          DEFAULT_GRACE);

            tracker.enter();
            procedure.initiate(DrainReason.COMMANDED);
            var before = Time.nanos();

            procedure.initiate(DrainReason.CORE_ABSENCE);
            var after = Time.nanos();

            time.advance(timeSpan(1_500).millis());
            procedure.initiate(DrainReason.CORE_ABSENCE);
            tracker.exit();
            time.until(() -> seen.get() != null, timeSpan(10).seconds());
            var slack = timeSpan(5).seconds().nanos() - DrainProcedure.HALT_SLACK.nanos();

            assertThat(seen.get().legsDeadlineNanos()).isBetween(before + slack, after + slack);
            assertThat(seen.get().endSetByCoreAbsence()).isTrue();
        }

        /// The drain ends at its own grace, so a push that starts after the core absence must not plan up to the later core-absence end.
        @Test
        @Timeout(10)
        void coreAbsenceNearTheEndOfADrain_aLaterPushKeepsTheDrainsOwnEnd() {
            var grace = timeSpan(2).seconds();
            var tracker = InFlightRequestTracker.inFlightRequestTracker();
            var seen = new AtomicReference<DrainWindow>();
            var procedure = procedureWithPendingPush(tracker, seen, new AtomicInteger(), grace);

            tracker.enter();
            procedure.initiate(DrainReason.COMMANDED);
            var after = Time.nanos();

            procedure.initiate(DrainReason.CORE_ABSENCE);
            tracker.exit();
            time.until(() -> seen.get() != null, timeSpan(5).seconds());
            assertThat(seen.get().legsDeadlineNanos()).isLessThanOrEqualTo(after + grace.nanos() - DrainProcedure.HALT_SLACK.nanos());
            assertThat(seen.get().endSetByCoreAbsence()).as("the drain's own grace set the end").isFalse();
        }

        /// The push keeps the longer window it was given, so the exit comes first and no outcome is ever reported: the log says so.
        @Test
        @Timeout(20)
        void coreAbsenceDuringARunningPush_exitsAtTheShortGrace_warns_andReportsNoOutcome() {
            var exits = new AtomicInteger(0);
            var seen = new AtomicReference<DrainWindow>();
            var procedure = procedureWithPendingPush(InFlightRequestTracker.inFlightRequestTracker(),
                                                     seen,
                                                     exits,
                                                     DEFAULT_GRACE);

            procedure.initiate(DrainReason.COMMANDED);
            time.until(() -> seen.get() != null, timeSpan(5).seconds());
            assertThat(pushCutWarnings(() -> procedure.initiate(DrainReason.CORE_ABSENCE))).isEqualTo(1L);
            time.until(() -> exits.get() == 1, timeSpan(12).seconds());
            assertThat(exits.get()).isEqualTo(1);
            assertThat(procedure.departureOutcome()).as("never reported, so never as completed")
                      .isEqualTo(Option.none());
        }

        /// The drain's own grace ends before the core-absence grace, so the exit does not move and core absence cuts nothing.
        @Test
        @Timeout(10)
        void coreAbsenceNearTheEndOfADrain_duringARunningPush_doesNotWarnOfACutPush() {
            var seen = new AtomicReference<DrainWindow>();
            var procedure = procedureWithPendingPush(InFlightRequestTracker.inFlightRequestTracker(),
                                                     seen,
                                                     new AtomicInteger(),
                                                     timeSpan(2).seconds());

            procedure.initiate(DrainReason.COMMANDED);
            time.until(() -> seen.get() != null, timeSpan(5).seconds());
            assertThat(pushCutWarnings(() -> procedure.initiate(DrainReason.CORE_ABSENCE))).isZero();
        }

        @Test
        void coreAbsenceBeforeThePushStarts_doesNotWarnOfACutPush() {
            var procedure = procedureWithWorkInFlight(new AtomicInteger(0), DEFAULT_GRACE);

            procedure.initiate(DrainReason.COMMANDED);
            assertThat(pushCutWarnings(() -> procedure.initiate(DrainReason.CORE_ABSENCE))).isZero();
        }

        /// #4457: a node that was paused past the core-absence end refuses the read it wakes to, although its end timer has not acted.
        /// The pause is modelled by cutting the procedure off from the store once the core absence has arrived: what its own timers do
        /// later does not reach the store, only the clock moves. Mutation: set no read deadline at the core-absence end.
        @ParameterizedTest
        @EnumSource(value = DrainReason.class, names = {"COMMANDED", "CORE_ABSENCE"})
        void coreAbsenceEnd_passedWhilePaused_theNodeRefusesTheRead_beforeItsTimerActs(DrainReason reason) {
            var paused = new AtomicBoolean(false);
            var node = storingNode();
            var procedure = readClosingProcedureWithWorkInFlight(deadline -> closeUnlessPaused(paused, node, deadline));

            procedure.initiate(reason);
            procedure.initiate(DrainReason.CORE_ABSENCE);
            paused.set(true);
            time.advance(timeSpan(ClusterTimeouts.CORE_ABSENCE_DRAIN_GRACE.millis() - 1).millis());
            assertThat(node.getLocal(KEY).await().isSuccess()).as("before the end the node still answers").isTrue();
            time.advance(timeSpan(2).millis());
            assertThat(node.getLocal(KEY).await()).as("past the end it answers no read")
                      .isEqualTo(DHTError.storageClosedToReads().result());
        }

        private static DHTNode storingNode() {
            var self = new NodeId("node-0");
            var ring = ConsistentHashRing.<NodeId> consistentHashRing();

            ring.addNode(self);
            var node = DHTNode.dhtNode(self, MemoryStorageEngine.memoryStorageEngine(), ring, DHTConfig.SINGLE_NODE);

            assertThat(node.putLocal(KEY, KEY).await().isSuccess()).as("setup: stored").isTrue();

            return node;
        }

        private static void closeUnlessPaused(AtomicBoolean paused, DHTNode node, long deadlineNanos) {
            if (!paused.get()) {
                node.closeToReadsAt(deadlineNanos);
            }
        }

        private static DrainProcedure readClosingProcedureWithWorkInFlight(LongConsumer storageReadDeadline) {
            var tracker = InFlightRequestTracker.inFlightRequestTracker();

            tracker.enter();

            return DrainProcedure.drainProcedure(tracker,
                                                 () -> {},
                                                 _ -> {},
                                                 _ -> Promise.promise(),
                                                 () -> {},
                                                 DEFAULT_GRACE,
                                                 () -> HoldAnswer.NOT_HELD,
                                                 _ -> {},
                                                 storageReadDeadline);
        }

        private static long pushCutWarnings(Runnable action) {
            try (var capture = LogCapture.capture(DrainProcedure.class, Level.WARN, false)) {
                action.run();

                return capture.messages(Level.WARN)
                              .stream()
                              .filter(message -> message.contains("departure is still running"))
                              .count();
            }
        }

        private static DrainProcedure procedureWithPendingPush(InFlightRequestTracker tracker,
                                                               AtomicReference<DrainWindow> seen,
                                                               AtomicInteger exits,
                                                               TimeSpan grace) {
            return DrainProcedure.drainProcedure(tracker,
                                                 () -> {},
                                                 reason -> {},
                                                 window -> neverSettled(seen, window),
                                                 exits::incrementAndGet,
                                                 grace);
        }

        private static Promise<DepartureOutcome> neverSettled(AtomicReference<DrainWindow> seen, DrainWindow window) {
            seen.set(window);

            return Promise.promise();
        }

        private static DrainProcedure startedWithWorkInFlight(DrainReason reason, AtomicInteger exits, TimeSpan grace) {
            var procedure = procedureWithWorkInFlight(exits, grace);

            procedure.initiate(reason);

            return procedure;
        }

        private static DrainProcedure procedureWithWorkInFlight(AtomicInteger exits, TimeSpan grace) {
            var tracker = InFlightRequestTracker.inFlightRequestTracker();

            tracker.enter();

            return DrainProcedure.drainProcedure(tracker,
                                                 () -> {},
                                                 exits::incrementAndGet,
                                                 grace);
        }
    }

    @Nested
    class SingleShot {
        @Test
        void initiate_drainsOnce_andExitsViaTracker() {
            var tracker = InFlightRequestTracker.inFlightRequestTracker();
            var exits = new AtomicInteger(0);
            var leaves = new AtomicInteger(0);
            var procedure = DrainProcedure.drainProcedure(tracker,
                                                          leaves::incrementAndGet,
                                                          exits::incrementAndGet,
                                                          timeSpan(5).seconds());

            assertThat(procedure.state()).isEqualTo(DrainProcedure.DrainState.INACTIVE);
            procedure.initiate(TEST_REASON);
            time.until(() -> exits.get() == 1
                             && leaves.get() == 1
                             && procedure.state() == DrainProcedure.DrainState.EXITED,
                       timeSpan(2).seconds());
            assertThat(exits.get()).isEqualTo(1);
            assertThat(leaves.get()).isEqualTo(1);
            assertThat(procedure.state()).isEqualTo(DrainProcedure.DrainState.EXITED);
            assertThat(tracker.isAcceptingNewWork()).isFalse();
        }

        @Test
        void initiate_isIdempotent_secondInvocationIsNoOp() {
            var tracker = InFlightRequestTracker.inFlightRequestTracker();
            var exits = new AtomicInteger(0);
            var leaves = new AtomicInteger(0);
            var procedure = DrainProcedure.drainProcedure(tracker,
                                                          leaves::incrementAndGet,
                                                          exits::incrementAndGet,
                                                          timeSpan(5).seconds());

            procedure.initiate(TEST_REASON);
            procedure.initiate(DrainReason.OVERPROVISION_SCALE_DOWN);
            procedure.initiate(DrainReason.OVERPROVISION_PARTITION_HEAL);
            time.until(() -> exits.get() == 1, timeSpan(2).seconds());
            assertThat(exits.get()).isEqualTo(1);
            assertThat(leaves.get()).isEqualTo(1);
            assertThat(procedure.state()).isEqualTo(DrainProcedure.DrainState.EXITED);
        }

        @Test
        void initiate_emitsDrainInitiatedOnce_atTransition() {
            var tracker = InFlightRequestTracker.inFlightRequestTracker();
            var emitted = new java.util.concurrent.CopyOnWriteArrayList<DrainReason>();
            var procedure = DrainProcedure.drainProcedure(tracker,
                                                          () -> {},
                                                          emitted::add,
                                                          () -> {});

            procedure.initiate(TEST_REASON);
            // Re-triggers must NOT emit again (single-shot CAS gate).
            procedure.initiate(DrainReason.OVERPROVISION_SCALE_DOWN);
            assertThat(emitted).containsExactly(TEST_REASON);
        }

        @Test
        void initiate_throwingEmitter_doesNotBlockDrain() {
            var tracker = InFlightRequestTracker.inFlightRequestTracker();
            var exits = new AtomicInteger(0);
            var procedure = DrainProcedure.drainProcedure(tracker,
                                                          () -> {},
                                                          reason -> {
                                                              throw new RuntimeException("boom");
                                                          },
                                                          exits::incrementAndGet);

            procedure.initiate(TEST_REASON);
            time.until(() -> exits.get() == 1, timeSpan(2).seconds());
            assertThat(exits.get()).isEqualTo(1);
            assertThat(procedure.state()).isEqualTo(DrainProcedure.DrainState.EXITED);
        }
    }

    @Nested
    class StateTransitions {
        @Test
        void state_transitions_inactive_draining_exited() {
            var tracker = InFlightRequestTracker.inFlightRequestTracker();

            tracker.enter();
            var exits = new AtomicInteger(0);
            var procedure = DrainProcedure.drainProcedure(tracker,
                                                          () -> {},
                                                          exits::incrementAndGet,
                                                          timeSpan(5).seconds());

            assertThat(procedure.state()).isEqualTo(DrainProcedure.DrainState.INACTIVE);
            procedure.initiate(TEST_REASON);
            assertThat(procedure.state()).isEqualTo(DrainProcedure.DrainState.DRAINING);
            assertThat(exits.get()).isZero();
            tracker.exit();
            time.until(() -> procedure.state() == DrainProcedure.DrainState.EXITED && exits.get() == 1,
                       timeSpan(2).seconds());
            assertThat(procedure.state()).isEqualTo(DrainProcedure.DrainState.EXITED);
            assertThat(exits.get()).isEqualTo(1);
        }

        @Test
        void graceExpiry_forcesExit_evenWithInflightOutstanding() {
            var tracker = InFlightRequestTracker.inFlightRequestTracker();

            tracker.enter();
            var exits = new AtomicInteger(0);
            var procedure = DrainProcedure.drainProcedure(tracker,
                                                          () -> {},
                                                          exits::incrementAndGet,
                                                          timeSpan(150).millis());

            procedure.initiate(TEST_REASON);
            time.until(() -> exits.get() == 1 && procedure.state() == DrainProcedure.DrainState.EXITED,
                       timeSpan(2).seconds());
            assertThat(exits.get()).isEqualTo(1);
            assertThat(procedure.state()).isEqualTo(DrainProcedure.DrainState.EXITED);
        }
    }

    @Nested
    class BestEffortLeave {
        @Test
        void throwingLeaveEmitter_doesNotBlockExit() {
            var tracker = InFlightRequestTracker.inFlightRequestTracker();
            var exits = new AtomicInteger(0);
            Runnable throwingLeave = () -> {
                throw new RuntimeException("boom");
            };
            var procedure = DrainProcedure.drainProcedure(tracker,
                                                          throwingLeave,
                                                          exits::incrementAndGet,
                                                          timeSpan(5).seconds());

            procedure.initiate(TEST_REASON);
            time.until(() -> exits.get() == 1, timeSpan(2).seconds());
            assertThat(exits.get()).isEqualTo(1);
            assertThat(procedure.state()).isEqualTo(DrainProcedure.DrainState.EXITED);
        }
    }

    @Nested
    class DeparturePushGate {
        @Test
        void quiescedExit_waitsForDeparturePush_toSettle() {
            var tracker = InFlightRequestTracker.inFlightRequestTracker();
            var exits = new AtomicInteger(0);
            Promise<Unit> push = Promise.promise();
            var procedure = DrainProcedure.drainProcedure(tracker,
                                                          () -> {},
                                                          reason -> {},
                                                          () -> push,
                                                          exits::incrementAndGet);

            procedure.initiate(TEST_REASON);
            // Tracker has no in-flight work, but the push has not settled — exit is gated.
            assertThat(procedure.state()).isEqualTo(DrainProcedure.DrainState.DRAINING);
            assertThat(exits.get()).isZero();
            push.succeed(Unit.unit());
            time.until(() -> exits.get() == 1 && procedure.state() == DrainProcedure.DrainState.EXITED,
                       timeSpan(2).seconds());
            assertThat(exits.get()).isEqualTo(1);
            assertThat(procedure.state()).isEqualTo(DrainProcedure.DrainState.EXITED);
        }

        @Test
        void graceExpiry_forcesExit_evenWithDeparturePushOutstanding() {
            var tracker = InFlightRequestTracker.inFlightRequestTracker();
            var exits = new AtomicInteger(0);
            Promise<Unit> neverSettles = Promise.promise();
            var procedure = DrainProcedure.drainProcedure(tracker,
                                                          () -> {},
                                                          reason -> {},
                                                          () -> neverSettles,
                                                          exits::incrementAndGet,
                                                          timeSpan(150).millis());

            procedure.initiate(TEST_REASON);
            time.until(() -> exits.get() == 1 && procedure.state() == DrainProcedure.DrainState.EXITED,
                       timeSpan(2).seconds());
            assertThat(exits.get()).isEqualTo(1);
            assertThat(procedure.state()).isEqualTo(DrainProcedure.DrainState.EXITED);
        }

        @Test
        void throwingDeparturePush_doesNotBlockExit() {
            var tracker = InFlightRequestTracker.inFlightRequestTracker();
            var exits = new AtomicInteger(0);
            var procedure = DrainProcedure.drainProcedure(tracker,
                                                          () -> {},
                                                          reason -> {},
                                                          () -> {
                                                              throw new RuntimeException("boom");
                                                          },
                                                          exits::incrementAndGet);

            procedure.initiate(TEST_REASON);
            time.until(() -> exits.get() == 1, timeSpan(2).seconds());
            assertThat(exits.get()).isEqualTo(1);
            assertThat(procedure.state()).isEqualTo(DrainProcedure.DrainState.EXITED);
        }

        @Test
        void departurePush_startsOnlyAfterTrackerQuiesces() {
            var tracker = InFlightRequestTracker.inFlightRequestTracker();

            tracker.enter();  // one in-flight accepted request outstanding
            var exits = new AtomicInteger(0);
            var pushStarts = new AtomicInteger(0);
            Promise<Unit> push = Promise.promise();
            var procedure = DrainProcedure.drainProcedure(tracker,
                                                          () -> {},
                                                          reason -> {},
                                                          () -> countAndReturn(pushStarts, push),
                                                          exits::incrementAndGet);

            procedure.initiate(TEST_REASON);
            // In-flight work still outstanding — the push (chunk snapshot) must NOT have started yet.
            assertThat(pushStarts.get()).isZero();
            assertThat(procedure.state()).isEqualTo(DrainProcedure.DrainState.DRAINING);
            tracker.exit();  // tracker quiesces → push starts now, post-quiesce
            time.until(() -> pushStarts.get() == 1, timeSpan(2).seconds());
            assertThat(pushStarts.get()).isEqualTo(1);
            assertThat(exits.get()).isZero();  // exit still gated until the push settles
            push.succeed(Unit.unit());
            time.until(() -> exits.get() == 1 && procedure.state() == DrainProcedure.DrainState.EXITED,
                       timeSpan(2).seconds());
            assertThat(exits.get()).isEqualTo(1);
            assertThat(procedure.state()).isEqualTo(DrainProcedure.DrainState.EXITED);
        }

        private static Promise<Unit> countAndReturn(AtomicInteger counter, Promise<Unit> push) {
            counter.incrementAndGet();

            return push;
        }
    }

    /// M-A (membership.md section 7.2): a node pushes departure data only under a COMMANDED drain. A local halt (QUORUM_LOSS,
    /// CORE_ABSENCE, DIRECTIVE_RETIRED, and every other non-COMMANDED reason) stops serving and exits with its copies intact: the push
    /// is never invoked, and the drain still settles and exits through the quiesced fork, not the grace fork. The COMMANDED arm is the
    /// positive control: a gate that suppressed every push would turn it red.
    @Nested
    class LocalHaltsPushNoData {
        @Test
        void quorumLoss_doesNotStartTheDeparturePush_andStillExits() {
            assertNoPushAndExit(DrainReason.QUORUM_LOSS);
        }

        @Test
        void coreAbsence_doesNotStartTheDeparturePush_andStillExits() {
            assertNoPushAndExit(DrainReason.CORE_ABSENCE);
        }

        @Test
        void directiveRetired_doesNotStartTheDeparturePush_andStillExits() {
            assertNoPushAndExit(DrainReason.DIRECTIVE_RETIRED);
        }

        @Test
        void everyNonCommandedReason_doesNotStartTheDeparturePush() {
            for (var reason : DrainReason.values()) {
                if (reason != DrainReason.COMMANDED) {
                    assertNoPushAndExit(reason);
                }
            }
        }

        @Test
        void commanded_startsTheDeparturePush_once() {
            var pushStarts = new AtomicInteger(0);
            var exits = new AtomicInteger(0);
            var procedure = procedure(pushStarts, exits, new AtomicReference<>());

            procedure.initiate(DrainReason.COMMANDED);
            time.until(() -> exits.get() == 1, timeSpan(2).seconds());
            assertThat(exits.get()).isEqualTo(1);
            assertThat(pushStarts.get()).isEqualTo(1);
        }

        private void assertNoPushAndExit(DrainReason reason) {
            var pushStarts = new AtomicInteger(0);
            var exits = new AtomicInteger(0);
            var settled = new AtomicReference<DepartureOutcome>();
            var procedure = procedure(pushStarts, exits, settled);

            procedure.initiate(reason);
            time.until(() -> exits.get() == 1, timeSpan(2).seconds());
            assertThat(exits.get()).as("exit for %s", reason).isEqualTo(1);
            assertThat(pushStarts.get()).as("departure push starts for %s", reason).isZero();
            assertThat(settled.get()).as("settled outcome for %s", reason).isEqualTo(DepartureOutcome.COMPLETED);
            assertThat(procedure.departureOutcome()).as("recorded outcome for %s", reason)
                      .isEqualTo(Option.some(DepartureOutcome.COMPLETED));
        }

        private static DrainProcedure procedure(AtomicInteger pushStarts,
                                                AtomicInteger exits,
                                                AtomicReference<DepartureOutcome> settled) {
            return DrainProcedure.drainProcedure(InFlightRequestTracker.inFlightRequestTracker(),
                                                 () -> {},
                                                 reason -> {},
                                                 _ -> countedCompletedPush(pushStarts),
                                                 exits::incrementAndGet,
                                                 timeSpan(10).seconds(),
                                                 () -> HoldAnswer.NOT_HELD,
                                                 settled::set,
                                                 _ -> {});
        }

        private static Promise<DepartureOutcome> countedCompletedPush(AtomicInteger pushStarts) {
            pushStarts.incrementAndGet();

            return Promise.success(DepartureOutcome.COMPLETED);
        }
    }

    /// #2034 T18: the push gets an absolute window anchored at the drain start, reports its outcome before the exit runs, and sees
    /// the halt; the legacy `Supplier` push still drains and counts as completed.
    @Nested
    class DepartureWindowAndOutcome {
        private static final TimeSpan GRACE = timeSpan(5).seconds();

        @Test
        @Timeout(10)
        void window_deadlineIsDrainStartPlusGraceLessSlack() {
            var seen = new AtomicReference<DrainWindow>();
            var procedure = DrainProcedure.drainProcedure(InFlightRequestTracker.inFlightRequestTracker(),
                                                          () -> {},
                                                          reason -> {},
                                                          window -> settledWith(seen, window, DepartureOutcome.COMPLETED),
                                                          () -> {},
                                                          GRACE);
            var before = Time.nanos();

            procedure.initiate(TEST_REASON);
            var after = Time.nanos();

            time.until(() -> seen.get() != null, timeSpan(2).seconds());
            assertThat(seen.get().legsDeadlineNanos()).isBetween(before + GRACE.nanos() - DrainProcedure.HALT_SLACK.nanos(),
                                                                 after + GRACE.nanos() - DrainProcedure.HALT_SLACK.nanos());
        }

        /// The push reads the same clock as the drain that made its window. A window anchored on another clock would already have
        /// ended, or end an hour late, for a push that starts after the controlled clock has moved away from the JVM's.
        @Test
        @Timeout(10)
        void window_madeAfterTheClockAdvanced_hasTheGraceLessSlackLeftForThePush() {
            var seen = new AtomicReference<DrainWindow>();
            Promise<DepartureOutcome> push = Promise.promise();
            var procedure = DrainProcedure.drainProcedure(InFlightRequestTracker.inFlightRequestTracker(),
                                                          () -> {},
                                                          reason -> {},
                                                          window -> pendingWith(seen, window, push),
                                                          () -> {},
                                                          GRACE);

            time.advance(timeSpan(1).hours());
            procedure.initiate(TEST_REASON);
            time.until(() -> seen.get() != null, timeSpan(2).seconds());
            var left = seen.get().legsDeadlineNanos() - Time.nanos();

            assertThat(left).isBetween(timeSpan(2).seconds().nanos(),
                                       GRACE.nanos() - DrainProcedure.HALT_SLACK.nanos());
            push.succeed(DepartureOutcome.COMPLETED);
        }

        @Test
        @Timeout(10)
        void window_lateQuiesce_deadlineStaysAnchoredAtTheDrainStart() {
            var tracker = InFlightRequestTracker.inFlightRequestTracker();
            var seen = new AtomicReference<DrainWindow>();
            var procedure = DrainProcedure.drainProcedure(tracker,
                                                          () -> {},
                                                          reason -> {},
                                                          window -> settledWith(seen, window, DepartureOutcome.COMPLETED),
                                                          () -> {},
                                                          GRACE);

            tracker.enter();
            var before = Time.nanos();

            procedure.initiate(TEST_REASON);
            var after = Time.nanos();

            time.advance(timeSpan(200).millis());
            tracker.exit();
            time.until(() -> seen.get() != null, timeSpan(2).seconds());
            assertThat(seen.get().legsDeadlineNanos()).as("quiesce time is deducted from the window, never re-anchored")
                      .isBetween(before + GRACE.nanos() - DrainProcedure.HALT_SLACK.nanos(),
                                 after + GRACE.nanos() - DrainProcedure.HALT_SLACK.nanos());
        }

        @Test
        @Timeout(10)
        void dataAtRiskOutcome_isRecordedBeforeTheExitRuns() {
            var seenAtExit = new AtomicReference<Option<DepartureOutcome>>(Option.none());
            var holder = new AtomicReference<DrainProcedure>();
            var procedure = DrainProcedure.drainProcedure(InFlightRequestTracker.inFlightRequestTracker(),
                                                          () -> {},
                                                          reason -> {},
                                                          _ -> Promise.success(DepartureOutcome.COMPLETED_WITH_DATA_AT_RISK),
                                                          () -> seenAtExit.set(holder.get().departureOutcome()),
                                                          GRACE);

            holder.set(procedure);
            procedure.initiate(TEST_REASON);
            time.until(() -> procedure.state() == DrainProcedure.DrainState.EXITED, timeSpan(2).seconds());
            assertThat(seenAtExit.get()).isEqualTo(Option.some(DepartureOutcome.COMPLETED_WITH_DATA_AT_RISK));
        }

        @Test
        @Timeout(10)
        void window_isHaltedOnceTheDrainExited() {
            var seen = new AtomicReference<DrainWindow>();
            var exits = new AtomicInteger();
            var procedure = DrainProcedure.drainProcedure(InFlightRequestTracker.inFlightRequestTracker(),
                                                          () -> {},
                                                          reason -> {},
                                                          window -> settledWith(seen, window, DepartureOutcome.COMPLETED),
                                                          exits::incrementAndGet,
                                                          GRACE);

            procedure.initiate(TEST_REASON);
            time.until(() -> exits.get() == 1, timeSpan(2).seconds());
            assertThat(exits.get()).isEqualTo(1);
            assertThat(seen.get().halted().getAsBoolean()).isTrue();
        }

        @Test
        @Timeout(10)
        void window_isNotHaltedWhileDraining() {
            var seen = new AtomicReference<DrainWindow>();
            Promise<DepartureOutcome> push = Promise.promise();
            var procedure = DrainProcedure.drainProcedure(InFlightRequestTracker.inFlightRequestTracker(),
                                                          () -> {},
                                                          reason -> {},
                                                          window -> pendingWith(seen, window, push),
                                                          () -> {},
                                                          GRACE);

            procedure.initiate(TEST_REASON);
            time.until(() -> seen.get() != null, timeSpan(2).seconds());
            assertThat(seen.get().halted().getAsBoolean()).as("control: still draining").isFalse();
            push.succeed(DepartureOutcome.COMPLETED);
        }

        @Test
        @Timeout(10)
        void legacySupplierPush_stillDrainsAndExits_asCompleted() {
            var exits = new AtomicInteger();
            var procedure = DrainProcedure.drainProcedure(InFlightRequestTracker.inFlightRequestTracker(),
                                                          () -> {},
                                                          reason -> {},
                                                          () -> Promise.unitPromise(),
                                                          exits::incrementAndGet);

            procedure.initiate(TEST_REASON);
            time.until(() -> exits.get() == 1, timeSpan(2).seconds());
            assertThat(exits.get()).isEqualTo(1);
            assertThat(procedure.departureOutcome()).isEqualTo(Option.some(DepartureOutcome.COMPLETED));
        }

        private static Promise<DepartureOutcome> settledWith(AtomicReference<DrainWindow> seen,
                                                             DrainWindow window,
                                                             DepartureOutcome outcome) {
            seen.set(window);

            return Promise.success(outcome);
        }

        private static Promise<DepartureOutcome> pendingWith(AtomicReference<DrainWindow> seen,
                                                             DrainWindow window,
                                                             Promise<DepartureOutcome> push) {
            seen.set(window);

            return push;
        }
    }

    /// #4715: a commanded drain stays up until a ping has had its `SETTLED` report, so that whoever deletes the machine knows the
    /// drain ended. The wait is bounded.
    @Nested
    class SettledReport {
        private final AtomicInteger exits = new AtomicInteger();
        private final AtomicInteger settled = new AtomicInteger();

        private DrainProcedure procedure(TimeSpan wait) {
            var procedure = DrainProcedure.drainProcedure(InFlightRequestTracker.inFlightRequestTracker(),
                                                          () -> {},
                                                          reason -> {},
                                                          _ -> Promise.success(DepartureOutcome.COMPLETED),
                                                          exits::incrementAndGet,
                                                          () -> HoldAnswer.NOT_HELD,
                                                          _ -> settled.incrementAndGet(),
                                                          _ -> {});

            procedure.awaitSettledReport(wait);

            return procedure;
        }

        private static void awaitCount(AtomicInteger counter, String what) {
            PollUntil.pollUntil(counter::get, count -> count == 1, timeSpan(10).seconds().duration()).assertMet(what);
        }

        @Test
        void aCommandedDrain_haltsOnlyOnceItsReportWasAnswered() {
            var procedure = procedure(timeSpan(60).seconds());

            procedure.initiate(DrainReason.COMMANDED);
            awaitCount(settled, "the report is latched");
            var early = PollUntil.pollUntil(exits::get, count -> count > 0, timeSpan(300).millis().duration());

            assertThat(early.met()).as("no halt before the report was answered").isFalse();

            procedure.onSettledReportAnswered();

            assertThat(exits.get()).isEqualTo(1);
        }

        @Test
        void aReportThatNobodyTakes_holdsTheHaltForTheWaitOnly() {
            var procedure = procedure(timeSpan(200).millis());

            procedure.initiate(DrainReason.COMMANDED);
            awaitCount(settled, "the report is latched");

            assertThat(exits.get()).isZero();

            // Time is held, so the bound passes only when the test moves it.
            time.until(() -> exits.get() == 1, timeSpan(1).seconds());
        }

        @Test
        void aSelfDrain_doesNotWaitForTheReport() {
            var procedure = procedure(timeSpan(60).seconds());

            procedure.initiate(DrainReason.QUORUM_LOSS);

            awaitCount(exits, "the node halts");
        }
    }
}
