package org.pragmatica.testing;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.CoreError;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.lang.utils.TaskCount;
import org.pragmatica.lang.utils.Time;
import org.pragmatica.lang.utils.TimeSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


@Timeout(60)
class ControlledTimeTest {
    @Nested
    class HeldTime {
        @RegisterExtension final ControlledTime time = ControlledTime.controlledTime();

        @Test
        void advance_thirtySecondTimeout_failsThePromiseInMilliseconds() {
            var promise = Promise.<Unit>promise()
                                 .timeout(timeSpan(30).seconds());
            var started = System.nanoTime();

            time.advance(timeSpan(29).seconds());
            assertThat(promise.isResolved()).isFalse();
            time.advance(timeSpan(1).seconds());

            assertThat(promise.isResolved()).isTrue();
            assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started)).isLessThan(5);
        }

        @Test
        void await_onTestThread_movesTimeToTheTimeout() {
            var before = Time.nanos();
            var result = Promise.<Unit>promise()
                                .timeout(timeSpan(30).seconds())
                                .await();

            assertThat(result.isFailure()).isTrue();
            assertThat(Time.nanos() - before).isEqualTo(timeSpan(30).seconds().nanos());
        }

        @Test
        void await_limitZeroAndInterrupted_isTimeoutAsOnTheSystemClock() {
            var promise = Promise.<Unit>promise();

            Thread.currentThread().interrupt();
            var result = promise.await(timeSpan(0).nanos());
            var flag = Thread.interrupted();

            assertThat(flag).isTrue();
            result.onSuccess(_ -> fail("resolved"))
                  .onFailure(cause -> assertThat(cause).isInstanceOf(CoreError.Timeout.class));
        }

        @Test
        void awaitWithTimeout_unresolvedPromise_returnsTimeoutAtThatTime() {
            var before = Time.nanos();
            var result = Promise.<Unit>promise()
                                .await(timeSpan(30).seconds());

            assertThat(result.isFailure()).isTrue();
            assertThat(Time.nanos() - before).isEqualTo(timeSpan(30).seconds().nanos());
        }

        @Test
        void await_nothingCanResolve_failsInsteadOfHanging() {
            var quick = ControlledTime.controlledTime(timeSpan(200).millis());

            time.release();
            quick.hold(1);

            try {
                assertThatThrownBy(() -> Promise.<Unit>promise()
                                                .await()).isInstanceOf(AssertionError.class)
                                                         .hasMessageContaining("did not return");
            } finally {
                quick.release();
                time.hold(1);
            }
        }

        @Test
        void never_thirtySecondsWithoutTheEvent_passes() {
            var fired = new AtomicBoolean();

            SharedScheduler.schedule(() -> fired.set(true), timeSpan(31).seconds());

            time.never(fired::get, timeSpan(30).seconds());
            assertThatThrownBy(() -> time.never(fired::get, timeSpan(2).seconds())).isInstanceOf(AssertionError.class);
        }

        @Test
        void until_timerThatArmsATimer_reachesTheSecond() {
            var fired = new AtomicBoolean();
            var before = Time.nanos();

            SharedScheduler.schedule(() -> SharedScheduler.schedule(() -> fired.set(true), timeSpan(5).seconds()),
                                     timeSpan(5).seconds());

            time.until(fired::get, timeSpan(1).minutes());

            assertThat(Time.nanos() - before).isEqualTo(timeSpan(10).seconds().nanos());
        }

        @Test
        void until_conditionNeverHolds_failsAtTheLimit() {
            SharedScheduler.scheduleAtFixedRate(() -> {}, timeSpan(1).seconds());

            assertThatThrownBy(() -> time.until(() -> false, timeSpan(1).minutes())).isInstanceOf(AssertionError.class)
                                                                                     .hasMessageContaining("time seed");
        }

        @Test
        void advance_periodicTimer_runsOncePerPeriodUntilCancelled() {
            var runs = new AtomicInteger();
            var handle = Time.scheduleAtFixedRate(runs::incrementAndGet, timeSpan(1).seconds());

            time.advance(timeSpan(10).seconds());
            handle.cancel(false);
            time.advance(timeSpan(10).seconds());

            assertThat(runs.get()).isEqualTo(10);
        }

        @Test
        void timeSource_followsHeldTime() {
            var source = TimeSource.system();
            var before = source.nanoTime();
            var millis = Time.millis();

            time.advance(timeSpan(30).seconds());

            assertThat(source.nanoTime() - before).isEqualTo(timeSpan(30).seconds().nanos());
            assertThat(Time.millis() - millis).isEqualTo(30_000);
        }

        @Test
        void advance_taskBlockedOnALatch_holdsTimeStill() throws InterruptedException {
            var latch = new CountDownLatch(1);
            var seenAtRelease = new AtomicBoolean();
            var fired = new AtomicBoolean();

            SharedScheduler.schedule(() -> fired.set(true), timeSpan(1).seconds());
            Time.start("blocked", () -> await(latch));

            var releaser = new Thread(() -> {
                sleep(300);
                seenAtRelease.set(fired.get());
                latch.countDown();
            });
            releaser.start();
            time.advance(timeSpan(2).seconds());
            releaser.join();

            assertThat(seenAtRelease).isFalse();
            assertThat(fired).isTrue();
        }

        @Test
        void advance_parkedAwaitDoesNotCount_timeMovesPastIt() {
            var resolved = Promise.<Unit>promise();
            var done = new AtomicBoolean();

            Time.start("waiter", () -> {
                resolved.await();
                done.set(true);
            });
            SharedScheduler.schedule(() -> resolved.succeed(Unit.unit()), timeSpan(30).seconds());

            time.advance(timeSpan(30).seconds());

            assertThat(done).isTrue();
        }

        /// The waiter must be counted again before it is woken; a gap would let `advance` return with `done` unset.
        @Test
        void advance_wakeOfAParkedAwait_leavesNoGapInTheCount() {
            for (var round = 0; round < 10_000; round++) {
                var resolved = Promise.<Unit>promise();
                var done = new AtomicBoolean();

                Time.start("waiter", () -> {
                    resolved.await();
                    Thread.yield();
                    done.set(true);
                });
                SharedScheduler.schedule(() -> resolved.succeed(Unit.unit()), timeSpan(1).millis());

                time.advance(timeSpan(1).millis());

                assertThat(done.get()).describedAs("round %d", round)
                                      .isTrue();
            }
        }

        @Test
        void advance_taskAwaitsWithTimeout_timesOutOnHeldTime() {
            var timedOut = new AtomicBoolean();

            Time.start("waiter", () -> timedOut.set(Promise.<Unit>promise()
                                                           .await(timeSpan(30).seconds())
                                                           .isFailure()));
            time.advance(timeSpan(29).seconds());
            assertThat(timedOut).isFalse();
            time.advance(timeSpan(1).seconds());

            assertThat(timedOut).isTrue();
            assertThat(TaskCount.running()).isZero();
        }

        @Test
        void advance_taskThatThrows_leavesTheCountAtZero() {
            Time.start("throws", () -> {
                throw new IllegalStateException("expected by the test");
            });
            SharedScheduler.schedule(() -> {
                throw new IllegalStateException("expected by the test");
            }, timeSpan(1).seconds());
            Promise.<Unit>promise()
                   .async(_ -> {
                       throw new IllegalStateException("expected by the test");
                   });

            time.advance(timeSpan(1).seconds());

            assertThat(TaskCount.running()).isZero();
        }

        @Test
        void continueOn_executorRefusesTheTask_isNotLeftCounted() {
            Executor refusing = _ -> {
                throw new RejectedExecutionException("expected by the test");
            };

            Promise.<Unit>promise()
                   .succeed(Unit.unit())
                   .continueOn(refusing);
            time.advance(timeSpan(1).millis());

            assertThat(TaskCount.running()).isZero();
        }

        @Test
        void continueOn_executorFailsAfterRunningTheTask_isCountedOnce() {
            Executor failing = task -> {
                task.run();
                throw new IllegalStateException("expected by the test");
            };

            Promise.<Unit>promise()
                   .succeed(Unit.unit())
                   .continueOn(failing);
            time.advance(timeSpan(1).millis());

            assertThat(TaskCount.running()).isZero();
        }

        @Test
        void timeout_tooLargeToAdd_doesNotFireAtOnce() {
            var promise = Promise.<Unit>promise()
                                 .timeout(timeSpan(Long.MAX_VALUE).nanos());

            time.advance(timeSpan(1).seconds());

            assertThat(promise.isResolved()).isFalse();
        }

        @Test
        void await_foreignThread_isNotCounted() throws InterruptedException {
            var promise = Promise.<Unit>promise();
            var foreign = new Thread(promise::await);

            foreign.start();
            parked(foreign);

            assertThat(TaskCount.running()).isZero();
            promise.succeed(Unit.unit());
            foreign.join();
            time.advance(timeSpan(1).millis());
            assertThat(TaskCount.running()).isZero();
        }

        @Test
        void await_resolveRacingTimeout_keepsTheCountExact() {
            var finished = new AtomicInteger();

            for (var round = 0; round < 2_000; round++) {
                var promise = Promise.<Unit>promise();

                Time.start("waiter", () -> {
                    promise.await(timeSpan(1).millis());
                    finished.incrementAndGet();
                });
                SharedScheduler.schedule(() -> promise.succeed(Unit.unit()), timeSpan(1).millis());

                time.advance(timeSpan(1).millis());

                assertThat(TaskCount.running()).describedAs("round %d", round)
                                               .isZero();
                assertThat(finished.get()).describedAs("round %d", round)
                                          .isEqualTo(round + 1);
            }
        }

        /// An interrupt does not go through the library, so the waiter is joined before the count is read.
        @Test
        void await_interruptRacingResolve_neitherDoublesNorLosesTheCount() throws InterruptedException {
            for (var round = 0; round < 2_000; round++) {
                var promise = Promise.<Unit>promise();
                var waiter = Time.start("waiter", () -> promise.await());

                SharedScheduler.schedule(() -> promise.succeed(Unit.unit()), timeSpan(1).millis());
                SharedScheduler.schedule(waiter::interrupt, timeSpan(1).millis());

                time.advance(timeSpan(1).millis());
                waiter.join();

                assertThat(TaskCount.running()).describedAs("round %d", round)
                                               .isZero();
            }
        }

        @Test
        void advance_interruptedWaiterSlowToResume_isWaitedFor() throws InterruptedException {
            var waiter = SlowToResume.slowToResume();
            var seen = new AtomicBoolean();

            SharedScheduler.schedule(() -> seen.set(waiter.resumed.get()), timeSpan(30).seconds());
            waiter.finish.countDown();
            waiter.start();
            parked(waiter);
            waiter.interrupt();
            new Thread(() -> openLater(waiter.gate::countDown)).start();

            time.advance(timeSpan(30).seconds());

            assertThat(seen).isTrue();
            waiter.join();
        }

        /// The waiter wakes while the clock is looking at its flag and clears it, so only the last look can see it.
        @Test
        void advance_waiterClearsItsFlagWhileTheClockLooks_isStillCounted() throws InterruptedException {
            var waiter = SlowToResume.slowToResume();
            var seen = new AtomicBoolean();

            waiter.onLook.set(() -> wakeUntilItClears(waiter));
            SharedScheduler.schedule(() -> seen.set(waiter.resumed.get()), timeSpan(30).seconds());
            waiter.start();
            parked(waiter);
            waiter.interrupt();
            new Thread(() -> openLater(waiter.finish::countDown)).start();

            time.advance(timeSpan(30).seconds());

            assertThat(seen).isTrue();
            waiter.join();
        }

        /// The second waiter is looked at, then the first one wakes, interrupts it and ends before it is looked at.
        @Test
        void advance_wokenWaiterInterruptsAnotherBetweenTheLooks_isNotQuiet() throws InterruptedException {
            var second = SlowToResume.slowToResume();
            var first = SlowToResume.slowToResume();
            var seen = new AtomicBoolean();

            first.then.set(second::interrupt);
            first.finish.countDown();
            second.finish.countDown();
            SharedScheduler.schedule(() -> seen.set(second.resumed.get()), timeSpan(30).seconds());
            second.start();
            first.start();
            parked(second);
            parked(first);
            first.interrupt();
            second.afterLook.set(() -> wakeUntilItEnds(first));
            new Thread(() -> openLater(second.gate::countDown)).start();

            time.advance(timeSpan(30).seconds());

            assertThat(seen).isTrue();
            second.join();
            first.join();
        }

        @Test
        void advance_waiterHeldAfterClearingItsFlag_isStillCounted() throws InterruptedException {
            var waiter = SlowToResume.slowToResume();
            var seen = new AtomicBoolean();

            SharedScheduler.schedule(() -> seen.set(waiter.resumed.get()), timeSpan(30).seconds());
            waiter.start();
            parked(waiter);
            waiter.interrupt();
            wakeUntilItClears(waiter);
            new Thread(() -> openLater(waiter.finish::countDown)).start();

            time.advance(timeSpan(30).seconds());

            assertThat(seen).isTrue();
            waiter.join();
        }

        @Test
        void stepWall_movesTheWallClockAlone_advanceMovesBoth() {
            var millis = Time.millis();
            var nanos = Time.nanos();
            var fired = new AtomicBoolean();

            SharedScheduler.schedule(() -> fired.set(true), timeSpan(30).seconds());
            time.stepWall(Duration.ofMinutes(5));

            assertThat(Time.millis() - millis).isEqualTo(300_000);
            assertThat(Time.instant()
                           .toEpochMilli()).isEqualTo(Time.millis());
            assertThat(Time.nanos()).isEqualTo(nanos);
            assertThat(fired).isFalse();

            time.stepWall(Duration.ofMinutes(-10));
            time.advance(timeSpan(30).seconds());

            assertThat(Time.millis() - millis).isEqualTo(-270_000);
            assertThat(Time.nanos() - nanos).isEqualTo(timeSpan(30).seconds()
                                                                   .nanos());
            assertThat(fired).isTrue();
        }

        @Test
        void getDelay_isMeasuredOnHeldTime() {
            var handle = SharedScheduler.schedule(() -> {}, timeSpan(30).seconds());

            time.advance(timeSpan(10).seconds());

            assertThat(handle.getDelay(TimeUnit.SECONDS)).isEqualTo(20);
        }

        @Test
        void advance_periodicBodyStillRunning_skipsTheRun() {
            var starts = new AtomicInteger();
            var release = Promise.<Unit>promise();
            var handle = SharedScheduler.scheduleAtFixedRate(() -> {
                starts.incrementAndGet();
                release.await();
            }, timeSpan(1).seconds());

            time.advance(timeSpan(5).seconds());

            assertThat(starts.get()).isEqualTo(1);
            handle.cancel(false);
            release.succeed(Unit.unit());
            time.advance(timeSpan(1).seconds());
        }

        @Test
        void advance_firedTimeout_runsOnTheTimeoutScheduler() {
            var thread = new AtomicReference<String>();

            Promise.<Unit>promise()
                   .async(timeSpan(1).seconds(),
                          _ -> thread.set(Thread.currentThread()
                                                .getName()));
            time.advance(timeSpan(1).seconds());

            assertThat(thread.get()).startsWith("promise-timeout-scheduler-");
        }

        @Test
        void advance_continuationChain_isCompleteWhenItReturns() {
            var promise = Promise.<Unit>promise();
            var seen = new AtomicInteger();

            for (var i = 0; i < 100; i++) {
                promise.onResult(_ -> {
                    Thread.yield();
                    seen.incrementAndGet();
                });
            }
            SharedScheduler.schedule(() -> promise.succeed(Unit.unit()), timeSpan(1).seconds());
            time.advance(timeSpan(1).seconds());

            assertThat(seen.get()).isEqualTo(100);
        }
    }

    @Nested
    class Failures {
        @Test
        void advance_taskThatNeverReturns_isNamed() {
            var time = ControlledTime.controlledTime(timeSpan(200).millis());
            var latch = new CountDownLatch(1);

            time.hold(7);

            try {
                Time.start("stuck-one", () -> await(latch));
                assertThatThrownBy(() -> time.advance(timeSpan(1).seconds())).isInstanceOf(AssertionError.class)
                                                                             .hasMessageContaining("stuck-one")
                                                                             .hasMessageContaining("time seed 7");
            } finally {
                latch.countDown();
                time.release();
            }
        }

        @Test
        void advance_interruptedWaiterThatNeverResumes_isNamed() throws InterruptedException {
            var time = ControlledTime.controlledTime(timeSpan(200).millis());
            time.hold(7);
            // After hold: a task counts for the holder it was submitted under.
            var waiter = SlowToResume.slowToResume();

            try {
                waiter.finish.countDown();
                waiter.start();
                parked(waiter);
                waiter.interrupt();
                assertThatThrownBy(() -> time.advance(timeSpan(1).seconds())).isInstanceOf(AssertionError.class)
                                                                             .hasMessageContaining("slow-to-resume")
                                                                             .hasMessageContaining("time seed 7");
            } finally {
                waiter.gate.countDown();
                waiter.join();
                time.release();
            }
        }

        @Test
        void hold_secondControlledTest_isRefused() {
            var first = ControlledTime.controlledTime();

            first.hold(1);

            try {
                assertThatThrownBy(() -> ControlledTime.controlledTime()
                                                       .hold(2)).isInstanceOf(IllegalStateException.class);
            } finally {
                first.release();
            }
        }
    }

    @Nested
    class AcrossTests {
        @Test
        void twoTimersAtOneInstant_runInBothOrders() {
            var orders = new HashSet<List<String>>();

            for (var seed = 0; seed < 40 && orders.size() < 2; seed++) {
                orders.add(orderWithSeed(seed));
            }

            assertThat(orders).containsExactlyInAnyOrder(List.of("a", "b"), List.of("b", "a"));
            assertThat(orderWithSeed(3)).isEqualTo(orderWithSeed(3));
        }

        @Test
        void release_dropsTimersAndTimeNeverGoesBack() {
            var time = ControlledTime.controlledTime();
            var fired = new AtomicBoolean();

            time.hold(1);
            SharedScheduler.schedule(() -> fired.set(true), timeSpan(1).hours());
            time.advance(timeSpan(30).minutes());
            var held = Time.nanos();
            time.release();

            assertThat(ControlledClock.pendingTimers()).isZero();
            assertThat(Time.nanos()).isGreaterThanOrEqualTo(held);
            assertThat(fired).isFalse();
        }

        @Test
        void release_wallClockGoesBackToTheSystems_nanosStaysAhead() {
            var time = ControlledTime.controlledTime();

            time.hold(1);
            var nanos = Time.nanos();
            time.advance(timeSpan(1).hours());
            time.release();

            assertThat(Math.abs(Time.millis() - System.currentTimeMillis())).isLessThan(60_000);
            assertThat(Time.nanos() - nanos).isGreaterThanOrEqualTo(timeSpan(1).hours().nanos());
        }

        @Test
        void hold_taskStuckSinceAnEarlierTest_doesNotFailTheNext() {
            var time = ControlledTime.controlledTime(timeSpan(200).millis());
            var latch = new CountDownLatch(1);

            time.hold(1);
            Time.start("earlier-test", () -> await(latch));
            time.release();
            time.hold(2);

            try {
                time.advance(timeSpan(1).seconds());
                assertThat(TaskCount.running()).isZero();
            } finally {
                time.release();
                latch.countDown();
            }
        }

        @Test
        void advance_notQuiet_namesOnlyTheTasksOfThisTest() {
            var time = ControlledTime.controlledTime(timeSpan(200).millis());
            var latch = new CountDownLatch(1);

            time.hold(1);
            Time.start("earlier-test", () -> await(latch));
            time.release();
            time.hold(2);

            try {
                Time.start("this-test", () -> await(latch));
                assertThatThrownBy(() -> time.advance(timeSpan(1).seconds())).hasMessageContaining("this-test")
                                                                             .hasMessageNotContaining("earlier-test");
            } finally {
                time.release();
                latch.countDown();
            }
        }

        @Test
        void hold_waiterOfAnEarlierTestResumed_isNotCountedInTheNext() {
            var time = ControlledTime.controlledTime(timeSpan(200).millis());
            var promise = Promise.<Unit>promise();
            var latch = new CountDownLatch(1);

            time.hold(1);
            Time.start("earlier-test", () -> {
                promise.await();
                await(latch);
            });
            time.advance(timeSpan(1).millis());
            time.release();
            time.hold(2);

            try {
                promise.succeed(Unit.unit());
                time.advance(timeSpan(1).seconds());
                assertThat(TaskCount.running()).isZero();
            } finally {
                time.release();
                latch.countDown();
            }
        }

        @Test
        void await_notHeld_timeAlreadyOverAndInterrupted_isTimeout() {
            var promise = Promise.<Unit>promise();

            Thread.currentThread().interrupt();
            var result = promise.await(timeSpan(1).nanos());
            var flag = Thread.interrupted();

            assertThat(flag).isTrue();
            result.onSuccess(_ -> fail("resolved"))
                  .onFailure(cause -> assertThat(cause).isInstanceOf(CoreError.Timeout.class));
        }

        @Test
        void release_refusedSecondHolder_leavesTheFirstOneHolding() {
            var first = ControlledTime.controlledTime();
            var second = ControlledTime.controlledTime();

            first.hold(1);

            try {
                assertThatThrownBy(() -> second.hold(2)).isInstanceOf(IllegalStateException.class);
                second.release();
                first.advance(timeSpan(1).seconds());
            } finally {
                first.release();
            }
        }

        @Test
        void advance_timerRearmingWithNoDelay_failsAndLeavesNothingCounted() {
            var time = ControlledTime.controlledTime();

            time.hold(1);

            try {
                rearmAtOnce();
                assertThatThrownBy(() -> time.advance(timeSpan(1).seconds())).hasMessageContaining("at one instant");
                assertThat(TaskCount.running()).isZero();
            } finally {
                time.release();
            }
        }

        private static void rearmAtOnce() {
            SharedScheduler.schedule(AcrossTests::rearmAtOnce, timeSpan(0).nanos());
        }

        private List<String> orderWithSeed(long seed) {
            var time = ControlledTime.controlledTime();
            var order = new ArrayList<String>();

            time.hold(seed);

            try {
                SharedScheduler.schedule(() -> order.add("a"), timeSpan(1).seconds());
                SharedScheduler.schedule(() -> order.add("b"), timeSpan(1).seconds());
                time.advance(timeSpan(1).seconds());
            } finally {
                time.release();
            }

            return List.copyOf(order);
        }
    }

    /// A counted task in `await` on a thread that, once interrupted, does not run on before `gate` opens: it stands for a
    /// thread the system has not scheduled yet. `onLook` runs when another thread is about to read the flag, `afterLook`
    /// once, after the first such read. `then` runs when the `await` has returned.
    private static final class SlowToResume extends Thread {
        private final CountDownLatch gate = new CountDownLatch(1);
        private final CountDownLatch finish = new CountDownLatch(1);
        private final AtomicBoolean cleared = new AtomicBoolean();
        private final AtomicBoolean resumed = new AtomicBoolean();
        private final AtomicReference<Runnable> onLook = new AtomicReference<>(() -> {});
        private final AtomicReference<Runnable> afterLook = new AtomicReference<>(() -> {});
        private final AtomicReference<Runnable> then = new AtomicReference<>(() -> {});

        private SlowToResume(Runnable task) {
            super(task, "slow-to-resume");
        }

        static SlowToResume slowToResume() {
            var self = new AtomicReference<SlowToResume>();
            var waiter = new SlowToResume(TaskCount.submitted(() -> self.get()
                                                                        .waitOut()));

            self.set(waiter);

            return waiter;
        }

        private void waitOut() {
            Promise.<Unit>promise()
                   .await();
            then.get()
                .run();
            Thread.interrupted();
            cleared.set(true);
            await(finish);
            resumed.set(true);
        }

        @Override
        public boolean isInterrupted() {
            if (Thread.currentThread() != this) {
                onLook.get()
                      .run();
                var seen = super.isInterrupted();

                afterLook.getAndSet(() -> {})
                         .run();

                return seen;
            }

            var set = super.isInterrupted();

            if (set) {
                // Spins: the flag is set, so an interruptible wait would not wait.
                while (gate.getCount() > 0) {
                    Thread.onSpinWait();
                }
            }

            return set;
        }
    }

    private static void wakeUntilItEnds(SlowToResume waiter) {
        waiter.gate.countDown();
        while (waiter.isAlive()) {
            Thread.onSpinWait();
        }
    }

    private static void wakeUntilItClears(SlowToResume waiter) {
        waiter.gate.countDown();
        while (!waiter.cleared.get()) {
            Thread.onSpinWait();
        }
    }

    private static void openLater(Runnable open) {
        sleep(100);
        open.run();
    }

    private static void parked(Thread thread) {
        while (thread.getState() != Thread.State.WAITING) {
            Thread.onSpinWait();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread()
                  .interrupt();
        }
    }

    private static void sleep(long millis) {
        Pause.pause(Duration.ofMillis(millis));
    }
}
