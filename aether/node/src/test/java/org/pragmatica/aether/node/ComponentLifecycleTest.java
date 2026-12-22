// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4273 (C-4273-STICKY): [ComponentLifecycle] over every reachable (state, event) pair of its state machine, for each of the three
/// starters and both stoppers. Events: START (a starter's claim), STOP (a stopper), FINISH (the claiming starter's finish step), and
/// THROW (the component's start throws instead of returning). FINISH from NEW, STARTED or STOPPED is unreachable: only the starter that
/// claimed NEW -> STARTING finishes, once. A STARTING state is reached by running the event inside the component's start.
///
/// What each row pins, through the component's own calls: how often its start, its stop (run by the stopper) and its teardown (run by
/// the starter's finish step) ran, and the outcome of the start the row names. The invariant: once a stop was called, after the start
/// settles the component's stop or teardown ran exactly once, never both, every stop issued settled, and a start never escapes its
/// promise by throwing.
class ComponentLifecycleTest {
    private static final Cause REFUSAL = Causes.cause("refused by a stop");
    private static final String TEARDOWN_THREW = "the component's teardown threw";
    private static final long SETTLE_MS = 5_000L;

    enum Starter {
        NOW,
        ON_CALL,
        ON_SETTLE
    }

    enum Stopper {
        NOW,
        ASYNC
    }

    enum Outcome {
        SUCCEEDED,
        REFUSED,
        FAILED,
        ESCAPED
    }

    @FunctionalInterface
    interface Scenario {
        Outcome run(Fixture fixture);
    }

    record Row(String pair, Scenario scenario, int starts, int stops, int teardowns, Outcome outcome) {
        static Row row(String pair, Scenario scenario, int starts, int stops, int teardowns, Outcome outcome) {
            return new Row(pair, scenario, starts, stops, teardowns, outcome);
        }

        @Override
        public String toString() {
            return pair;
        }
    }

    static Stream<Arguments> pairs() {
        var arguments = new ArrayList<Arguments>();

        for (var row : rows()) {
            for (var starter : Starter.values()) {
                for (var stopper : Stopper.values()) {
                    arguments.add(Arguments.arguments(row, starter, stopper));
                }
            }
        }
        return arguments.stream();
    }

    private static List<Row> rows() {
        return List.of(Row.row("NEW + START, STARTING + FINISH -> STARTED", Fixture::start, 1, 0, 0, Outcome.SUCCEEDED),
                       Row.row("NEW + STOP -> STOPPED (runs the stop), STOPPED + START refused",
                               ComponentLifecycleTest::stopThenStart, 0, 1, 0, Outcome.REFUSED),
                       Row.row("STARTING + STOP -> STOP_REQUESTED, STOP_REQUESTED + FINISH -> STOPPED (runs the teardown)",
                               ComponentLifecycleTest::stopDuringStart, 1, 0, 1, Outcome.REFUSED),
                       Row.row("STARTING + START refused", ComponentLifecycleTest::startDuringStart, 1, 0, 0, Outcome.REFUSED),
                       Row.row("STARTED + STOP -> STOPPED (runs the stop)", ComponentLifecycleTest::startThenStop, 1, 1, 0,
                               Outcome.SUCCEEDED),
                       Row.row("STARTED + START refused", ComponentLifecycleTest::startTwice, 1, 0, 0, Outcome.REFUSED),
                       Row.row("STOP_REQUESTED + STOP is a no-op", ComponentLifecycleTest::stopTwiceDuringStart, 1, 0, 1,
                               Outcome.REFUSED),
                       Row.row("STOP_REQUESTED + START refused", ComponentLifecycleTest::stopThenStartDuringStart, 1, 0, 1,
                               Outcome.REFUSED),
                       Row.row("STOPPED (by the stopper) + STOP is a no-op", ComponentLifecycleTest::stopTwice, 0, 1, 0,
                               Outcome.REFUSED),
                       Row.row("STOPPED (by the starter) + STOP is a no-op", ComponentLifecycleTest::stopAfterStopDuringStart, 1, 0, 1,
                               Outcome.REFUSED),
                       Row.row("STARTING + THROW -> STARTED, the start fails", ComponentLifecycleTest::throwingStart, 1, 0, 0,
                               Outcome.FAILED),
                       Row.row("STARTING + THROW, then STARTED + STOP -> STOPPED (runs the stop)",
                               ComponentLifecycleTest::throwingStartThenStop, 1, 1, 0, Outcome.FAILED),
                       Row.row("STARTING + STOP, STOP_REQUESTED + THROW -> STOPPED (runs the teardown)",
                               ComponentLifecycleTest::stopDuringThrowingStart, 1, 0, 1, Outcome.REFUSED),
                       Row.row("STARTING + STOP, STOP_REQUESTED + THROW, then STOPPED + STOP is a no-op",
                               ComponentLifecycleTest::stopAfterStopDuringThrowingStart, 1, 0, 1, Outcome.REFUSED));
    }

    @ParameterizedTest(name = "{0} [{1} starter, {2} stopper]")
    @MethodSource("pairs")
    void transition_runsEachOfStartStopAndTeardownTheTimesItsRowStates(Row row, Starter starter, Stopper stopper) {
        var fixture = Fixture.fixture(starter, stopper);
        var outcome = row.scenario().run(fixture);

        assertThat(outcome).as("the start's outcome").isEqualTo(row.outcome());
        fixture.assertStopsSettled();
        assertThat(fixture.starts.get()).as("the component's start ran").isEqualTo(row.starts());
        assertThat(fixture.stops.get()).as("the component's stop ran (stopper)").isEqualTo(row.stops());
        assertThat(fixture.teardowns.get()).as("the component's teardown ran (the starter's finish step)").isEqualTo(row.teardowns());
    }

    /// C-LC-R1: the stopper of a component that is starting carries the settlement of the teardown the start owes it.
    @ParameterizedTest(name = "[{0} starter]")
    @EnumSource(Starter.class)
    void stopDuringStart_isUnresolvedWhileTheTeardownRuns_andSucceedsWithIt(Starter starter) {
        var lifecycle = ComponentLifecycle.componentLifecycle(REFUSAL);
        var stopping = new AtomicReference<Promise<Unit>>();
        var settledEarly = new AtomicBoolean(true);

        startedWith(starter,
                    lifecycle,
                    () -> stopping.set(lifecycle.stopped(Promise::unitPromise)),
                    () -> observed(settledEarly, stopping.get())).await(timeSpan(SETTLE_MS).millis());

        assertThat(settledEarly.get()).as("the stopper had resolved before the teardown ran").isFalse();
        assertThat(stopping.get().await(timeSpan(SETTLE_MS).millis()).isSuccess()).as("the stopper succeeds with the teardown").isTrue();
    }

    @ParameterizedTest(name = "[{0} starter]")
    @EnumSource(value = Starter.class, names = {"ON_CALL", "ON_SETTLE"})
    void stopDuringStart_staysUnresolvedUntilAnAsynchronousTeardownSettles(Starter starter) {
        var lifecycle = ComponentLifecycle.componentLifecycle(REFUSAL);
        var stopping = new AtomicReference<Promise<Unit>>();
        var teardown = Promise.<Unit> promise();

        startedWith(starter, lifecycle, () -> stopping.set(lifecycle.stopped(Promise::unitPromise)), () -> teardown);

        assertThat(stopping.get().isResolved()).as("the stopper resolved while the teardown was pending").isFalse();
        teardown.succeed(Unit.unit());
        assertThat(stopping.get().await(timeSpan(SETTLE_MS).millis()).isSuccess()).as("the stopper succeeds with the teardown").isTrue();
    }

    @ParameterizedTest(name = "[{0} starter]")
    @EnumSource(Starter.class)
    void stopDuringStart_failsWithTheCauseOfAThrowingTeardown(Starter starter) {
        var lifecycle = ComponentLifecycle.componentLifecycle(REFUSAL);
        var stopping = new AtomicReference<Promise<Unit>>();
        var started = startedWith(starter,
                                  lifecycle,
                                  () -> stopping.set(lifecycle.stopped(Promise::unitPromise)),
                                  ComponentLifecycleTest::throwingTeardown).await(timeSpan(SETTLE_MS).millis());

        assertThat(messageOf(stopping.get().await(timeSpan(SETTLE_MS).millis()))).as("the stopper carries the teardown's failure")
                                                                                .contains(TEARDOWN_THREW);
        assertThat(Fixture.outcome(started)).as("the start still settles with the refusal").isEqualTo(Outcome.REFUSED);
    }

    private static Promise<Unit> startedWith(Starter starter, ComponentLifecycle lifecycle, Runnable start, Supplier<Promise<Unit>> teardown) {
        return switch (starter) {
            case NOW -> lifecycle.startedNow(start, teardown::get);
            case ON_CALL -> lifecycle.startedOnCall(() -> ranAsync(start), teardown);
            case ON_SETTLE -> lifecycle.startedOnSettle(() -> ranAsync(start), teardown);
        };
    }

    private static Promise<Unit> ranAsync(Runnable action) {
        action.run();

        return Promise.unitPromise();
    }

    private static Promise<Unit> observed(AtomicBoolean settledEarly, Promise<Unit> stopping) {
        settledEarly.set(stopping.isResolved());

        return Promise.unitPromise();
    }

    private static Promise<Unit> throwingTeardown() {
        throw new IllegalStateException(TEARDOWN_THREW);
    }

    private static String messageOf(Result<Unit> settled) {
        return settled.fold(Cause::message, _ -> "succeeded");
    }

    /// The synchronous stopper carries the same settlement as the asynchronous one: the component's own stop throwing, and a teardown
    /// throwing in the finish step of the start it interrupted.
    @ParameterizedTest(name = "[{0} starter]")
    @EnumSource(Starter.class)
    void stoppedNow_carriesAThrowingStopOrTeardown_ofEitherSide(Starter starter) {
        var starting = ComponentLifecycle.componentLifecycle(REFUSAL);
        var stopping = new AtomicReference<Promise<Unit>>();

        startedWith(starter, starting, () -> stopping.set(starting.stoppedNow(() -> {})), ComponentLifecycleTest::throwingTeardown);

        assertThat(messageOf(stopping.get().await(timeSpan(SETTLE_MS).millis()))).as("deferred to the start").contains(TEARDOWN_THREW);

        var idle = ComponentLifecycle.componentLifecycle(REFUSAL).stoppedNow(ComponentLifecycleTest::throwingTeardown);

        assertThat(messageOf(idle.await(timeSpan(SETTLE_MS).millis()))).as("run by the stopper").contains(TEARDOWN_THREW);
    }

    private static Outcome stopThenStart(Fixture fixture) {
        fixture.stop();

        return fixture.start();
    }

    private static Outcome stopDuringStart(Fixture fixture) {
        fixture.during(fixture::stop);

        return fixture.start();
    }

    private static Outcome startDuringStart(Fixture fixture) {
        var nested = new ArrayList<Outcome>();

        fixture.during(() -> nested.add(fixture.start()));
        assertThat(fixture.start()).as("control: the first start succeeds").isEqualTo(Outcome.SUCCEEDED);

        return nested.getFirst();
    }

    private static Outcome startThenStop(Fixture fixture) {
        var outcome = fixture.start();

        fixture.stop();

        return outcome;
    }

    private static Outcome startTwice(Fixture fixture) {
        assertThat(fixture.start()).as("control: the first start succeeds").isEqualTo(Outcome.SUCCEEDED);

        return fixture.start();
    }

    private static Outcome stopTwiceDuringStart(Fixture fixture) {
        fixture.during(fixture::stopTwice);

        return fixture.start();
    }

    private static Outcome stopThenStartDuringStart(Fixture fixture) {
        var nested = new ArrayList<Outcome>();

        fixture.during(() -> nested.add(fixture.stopThenStart()));
        assertThat(fixture.start()).as("control: the start a stop interrupted is refused").isEqualTo(Outcome.REFUSED);

        return nested.getFirst();
    }

    private static Outcome stopTwice(Fixture fixture) {
        fixture.stop();
        fixture.stop();

        return fixture.start();
    }

    private static Outcome stopAfterStopDuringStart(Fixture fixture) {
        var outcome = stopDuringStart(fixture);

        fixture.stop();

        return outcome;
    }

    private static Outcome throwingStart(Fixture fixture) {
        fixture.throwing();

        return fixture.start();
    }

    private static Outcome throwingStartThenStop(Fixture fixture) {
        var outcome = throwingStart(fixture);

        fixture.stop();

        return outcome;
    }

    private static Outcome stopDuringThrowingStart(Fixture fixture) {
        fixture.throwing();

        return stopDuringStart(fixture);
    }

    private static Outcome stopAfterStopDuringThrowingStart(Fixture fixture) {
        var outcome = stopDuringThrowingStart(fixture);

        fixture.stop();

        return outcome;
    }

    /// One component under one lifecycle: counts its start, stop and teardown calls; `during` runs inside the start, while the component
    /// is STARTING; a throwing start throws after `during`, instead of returning.
    static final class Fixture {
        private final ComponentLifecycle lifecycle = ComponentLifecycle.componentLifecycle(REFUSAL);
        private final Starter starter;
        private final Stopper stopper;
        private final AtomicInteger starts = new AtomicInteger();
        private final AtomicInteger stops = new AtomicInteger();
        private final AtomicInteger teardowns = new AtomicInteger();
        private final List<Promise<Unit>> stopping = new ArrayList<>();
        private Runnable during = () -> {};
        private boolean throwing;

        private Fixture(Starter starter, Stopper stopper) {
            this.starter = starter;
            this.stopper = stopper;
        }

        static Fixture fixture(Starter starter, Stopper stopper) {
            return new Fixture(starter, stopper);
        }

        void during(Runnable action) {
            during = action;
        }

        void throwing() {
            throwing = true;
        }

        /// The start's outcome once it settled; ESCAPED when the starter threw instead of failing its promise.
        Outcome start() {
            try {
                return outcome(started().await(timeSpan(SETTLE_MS).millis()));
            } catch (RuntimeException escaped) {
                return Outcome.ESCAPED;
            }
        }

        /// Issues a stop without waiting for it: from inside the start it settles only after that start (C-LC-R1); the row's test waits for all of them.
        void stop() {
            stopping.add(switch (stopper) {
                case NOW -> lifecycle.stoppedNow(stops::incrementAndGet);
                case ASYNC -> lifecycle.stopped(this::stopAsync);
            });
        }

        void stopTwice() {
            stop();
            stop();
        }

        /// Every stop issued so far settled, successfully.
        void assertStopsSettled() {
            assertThat(stopping).allSatisfy(stop -> assertThat(stop.await(timeSpan(SETTLE_MS).millis()).isSuccess()).as("a stop settled")
                                                                                                                   .isTrue());
        }

        Outcome stopThenStart() {
            stop();

            return start();
        }

        private Promise<Unit> started() {
            return switch (starter) {
                case NOW -> lifecycle.startedNow(this::runStart, teardowns::incrementAndGet);
                case ON_CALL -> lifecycle.startedOnCall(this::startAsync, this::teardownAsync);
                case ON_SETTLE -> lifecycle.startedOnSettle(this::startAsync, this::teardownAsync);
            };
        }

        private void runStart() {
            starts.incrementAndGet();
            during.run();
            if (throwing) {
                throw new IllegalStateException("the component's start threw");
            }
        }

        private Promise<Unit> startAsync() {
            runStart();

            return Promise.unitPromise();
        }

        private Promise<Unit> teardownAsync() {
            teardowns.incrementAndGet();

            return Promise.unitPromise();
        }

        private Promise<Unit> stopAsync() {
            stops.incrementAndGet();

            return Promise.unitPromise();
        }

        private static Outcome outcome(Result<Unit> settled) {
            return settled.fold(cause -> cause == REFUSAL
                                         ? Outcome.REFUSED
                                         : Outcome.FAILED,
                                _ -> Outcome.SUCCEEDED);
        }
    }
}
