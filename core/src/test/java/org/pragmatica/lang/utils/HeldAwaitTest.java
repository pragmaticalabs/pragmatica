package org.pragmatica.lang.utils;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;


/// The counting rules of one `await`, step by step. The count is read by the thread that drives each step, so none of
/// these depends on timing. A stub stands for the clock: the controllable one lives in the `testing` library.
@Timeout(30)
class HeldAwaitTest {
    private static final Time.Control SYSTEM_STUB = new Time.Control() {
        @Override
        public long nanos() {
            return System.nanoTime();
        }

        @Override
        public long millis() {
            return System.currentTimeMillis();
        }

        @Override
        public Instant instant() {
            return Instant.now();
        }

        @Override
        public ScheduledFuture<?> arm(Runnable body,
                                      long delayNanos,
                                      long periodNanos,
                                      Executor runner,
                                      Function<Runnable, ScheduledFuture<?>> system) {
            return system.apply(body);
        }

        @Override
        public boolean holdsOnThisThread() {
            return false;
        }

        @Override
        public void drive(BooleanSupplier resolved, long timeoutNanos) {}

        @Override
        public ScheduledFuture<?> limit(long timeoutNanos, Runnable expire) {
            return null;
        }
    };

    private final AtomicReference<HeldAwait> join = new AtomicReference<>();
    private final CopyOnWriteArrayList<Integer> countAtUnpark = new CopyOnWriteArrayList<>();

    @Test
    void wake_parkedTask_isCountedAgainBeforeItIsUnparked() throws InterruptedException {
        var base = TaskCount.running();
        var waiter = parkedWaiter(Long.MAX_VALUE);

        assertThat(TaskCount.running()).isEqualTo(base);
        join.get().wake();
        waiter.join();

        assertThat(countAtUnpark).containsExactly(base + 1);
        assertThat(TaskCount.running()).isEqualTo(base);
    }

    @Test
    void wake_beforeThePark_countsNothingAndTheTaskDoesNotPark() throws InterruptedException {
        var base = TaskCount.running();
        var woken = new AtomicBoolean();
        var thread = start(() -> {
            var await = heldAwait();

            await.wake();
            woken.set(TaskCount.running() == base + 1);
            await.await(() -> false, Long.MAX_VALUE);
        });

        thread.join();

        assertThat(woken).isTrue();
        assertThat(TaskCount.running()).isEqualTo(base);
    }

    @Test
    void await_alreadyResolved_staysCounted() throws InterruptedException {
        var base = TaskCount.running();
        var seen = new ArrayList<Integer>();
        var thread = start(() -> {
            var await = heldAwait();

            await.await(() -> true, Long.MAX_VALUE);
            await.wake();
            seen.add(TaskCount.running());
        });

        thread.join();

        assertThat(seen).containsExactly(base + 1);
        assertThat(TaskCount.running()).isEqualTo(base);
    }

    @Test
    void wake_afterATimeout_doesNotCountTwice() throws InterruptedException {
        var base = TaskCount.running();
        var release = new AtomicBoolean();
        var returned = new AtomicBoolean();
        var thread = start(() -> {
            var await = heldAwait();

            join.set(await);
            await.await(() -> false, 1_000_000);
            returned.set(true);
            spinUntil(release);
        });

        spinUntil(returned);
        assertThat(TaskCount.running()).isEqualTo(base + 1);
        join.get().wake();
        assertThat(TaskCount.running()).isEqualTo(base + 1);
        release.set(true);
        thread.join();

        assertThat(TaskCount.running()).isEqualTo(base);
    }

    @Test
    void wake_afterAnInterrupt_doesNotCountTwice() throws InterruptedException {
        var base = TaskCount.running();
        var release = new AtomicBoolean();
        var returned = new AtomicBoolean();
        var thread = parkedTask(() -> {
            join.get().await(() -> false, Long.MAX_VALUE);
            returned.set(true);
            spinUntil(release);
        });

        thread.interrupt();
        spinUntil(returned);
        assertThat(TaskCount.running()).isEqualTo(base + 1);
        join.get().wake();
        assertThat(TaskCount.running()).isEqualTo(base + 1);
        release.set(true);
        thread.join();

        assertThat(TaskCount.running()).isEqualTo(base);
    }

    @Test
    void await_foreignThread_neverTouchesTheCount() throws InterruptedException {
        var base = TaskCount.running();
        var thread = new Thread(() -> {
            join.set(heldAwait());
            join.get().await(() -> false, Long.MAX_VALUE);
        });

        thread.start();
        parked(thread);
        assertThat(TaskCount.running()).isEqualTo(base);
        join.get().wake();
        thread.join();

        assertThat(TaskCount.running()).isEqualTo(base);
    }

    @Test
    void wake_resolverStoppedBetweenItsTwoSteps_waiterCannotLeaveUncounted() throws InterruptedException {
        var base = TaskCount.running();
        var stopped = new AtomicBoolean();
        var release = new AtomicBoolean();
        var waiter = start(() -> {
            join.set(HeldAwait.heldAwait(SYSTEM_STUB, LockSupport::unpark, () -> {
                stopped.set(true);
                spinUntil(release);
            }));
            join.get().await(() -> false, Long.MAX_VALUE);
        });

        parked(waiter);
        var resolver = Thread.ofPlatform().start(() -> join.get().wake());

        spinUntil(stopped);
        // A wake-up of its own: whatever the waiter reads now decides whether it can end.
        LockSupport.unpark(waiter);
        waiter.join(Duration.ofMillis(200));
        assertThat(TaskCount.running()).isGreaterThanOrEqualTo(base + 1);
        release.set(true);
        resolver.join();
        waiter.join();

        assertThat(TaskCount.running()).isEqualTo(base);
    }

    private HeldAwait heldAwait() {
        return HeldAwait.heldAwait(SYSTEM_STUB, thread -> {
            countAtUnpark.add(TaskCount.running());
            LockSupport.unpark(thread);
        });
    }

    private Thread parkedWaiter(long timeoutNanos) {
        return parkedTask(() -> join.get().await(() -> false, timeoutNanos));
    }

    /// A counted task whose await is in `join` and which has parked when this returns.
    private Thread parkedTask(Runnable body) {
        var thread = start(() -> {
            join.set(heldAwait());
            body.run();
        });

        parked(thread);

        return thread;
    }

    private static Thread start(Runnable body) {
        return Thread.ofVirtual()
                     .start(TaskCount.submitted(body));
    }

    private static void parked(Thread thread) {
        while (thread.getState() != Thread.State.WAITING) {
            Thread.onSpinWait();
        }
    }

    private static void spinUntil(AtomicBoolean flag) {
        while (!flag.get()) {
            Thread.onSpinWait();
        }
    }
}
