package org.pragmatica.testing;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.concurrent.Delayed;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.TaskCount;
import org.pragmatica.lang.utils.Time;


/// The [Time.Control] of this module, found by `ServiceLoader` wherever the module is on the class path.
///
/// Until a test holds it (see [ControlledTime]) time is the system's and every timer goes to the system scheduler; only
/// the running tasks are counted ([TaskCount]). While held, time stands still, timers are kept here, and they run only
/// when the holding thread moves time. **Quiet** means the count is zero and no counted thread has its interrupt flag
/// set: `interrupt()` does not pass through the library, so an interrupted waiter is counted again only once it runs.
/// An interrupt from a thread that is not counted is a cause from outside: the test sends it on its own thread.
///
/// The clock and the timers are one per JVM, guarded by `LOCK`. A thread that the library did not start (Netty, QUIC, a
/// test's own `new Thread`) is not seen.
///
/// Limits: a task that its executor accepted and never runs (`shutdownNow`, a discarding rejection policy) stays counted
/// until time is held again. Releasing time ends early, as a timeout, the `await` of a test running in parallel. An
/// artifact that carries this module outside test scope can have its time held.
public final class ControlledClock implements Time.Control {
    /// Timers that may run at one instant before the run is taken for an endless loop.
    private static final int SAME_INSTANT_LIMIT = 10_000;
    private static final Object LOCK = new Object();
    private static final TreeMap<Long, List<Timer>> TIMERS = new TreeMap<>();
    private static volatile long offsetNanos;
    private static volatile Thread holder;
    private static long heldNanos;
    private static long baseNanos;
    private static long baseMillis;
    private static long wallStepMillis;
    private static long quietLimitNanos;
    private static long seed;
    private static SplittableRandom random;
    private static int sameInstant;

    @Override
    public long nanos() {
        synchronized (LOCK) {
            return now();
        }
    }

    @Override
    public long millis() {
        synchronized (LOCK) {
            return holder == null
                   ? System.currentTimeMillis()
                   : baseMillis + TimeUnit.NANOSECONDS.toMillis(heldNanos - baseNanos) + wallStepMillis;
        }
    }

    @Override
    public Instant instant() {
        return Instant.ofEpochMilli(millis());
    }

    @Override
    public ScheduledFuture<?> arm(Runnable body,
                                  long delayNanos,
                                  long periodNanos,
                                  Executor runner,
                                  Function<Runnable, ScheduledFuture<?>> system) {
        synchronized (LOCK) {
            if (holder != null) {
                return add(new Timer(body, after(heldNanos, delayNanos), periodNanos, runner, false));
            }
        }

        return system.apply(() -> TaskCount.submitted(body).run());
    }

    @Override
    public boolean holdsOnThisThread() {
        return Thread.currentThread() == holder;
    }

    /// `await` on the holding thread moves time, as `ControlledTime.until` does.
    @Override
    @Contract
    public void drive(BooleanSupplier resolved, long timeoutNanos) {
        var end = nanosAfter(timeoutNanos);
        var started = System.nanoTime();
        // A task run inline on the holding thread must not wait for itself to become quiet.
        // Assumes hold() came from outside a counted task: a task of an earlier generation is not in the count.
        var own = TaskCount.current() == null
                  ? 0
                  : 1;

        awaitQuiet(own);
        while (!resolved.getAsBoolean() && !Thread.currentThread().isInterrupted()) {
            var fired = fireNext(end);

            if (!fired && end != Long.MAX_VALUE) {
                moveTo(end);

                return;
            }

            if (end == Long.MAX_VALUE && System.nanoTime() - started > quietLimitNanos) {
                throw failure("await() on the holding thread did not return; " + pendingTimers()
                             + " timers armed, none of them resolves the promise");
            }

            if (!fired) {
                // Only a thread the library did not start can still resolve it.
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }

            awaitQuiet(own);
        }
    }

    @Override
    public ScheduledFuture<?> limit(long timeoutNanos, Runnable expire) {
        synchronized (LOCK) {
            return holder == null
                   ? null
                   : add(new Timer(expire, after(heldNanos, timeoutNanos), 0L, Runnable::run, true));
        }
    }

    @Contract
    static Unit hold(long chosenSeed, long limitNanos) {
        synchronized (LOCK) {
            if (holder != null) {
                throw new IllegalStateException("Time is already held by " + holder.getName()
                                               + ": one controlled test at a time per JVM");
            }

            wallStepMillis = 0;
            baseNanos = now();
            baseMillis = System.currentTimeMillis();
            heldNanos = baseNanos;
            quietLimitNanos = limitNanos;
            seed = chosenSeed;
            random = new SplittableRandom(chosenSeed);
            sameInstant = 0;
            holder = Thread.currentThread();
            TaskCount.newGeneration();
        }

        return Unit.unit();
    }

    /// Drops the remaining timers. `nanos` continues from where the test left it, never from an earlier point; the wall
    /// clock is the system's again.
    static Unit release() {
        var dropped = new ArrayList<Timer>();

        synchronized (LOCK) {
            offsetNanos = Math.max(offsetNanos, heldNanos - System.nanoTime());
            holder = null;
            TIMERS.values().forEach(dropped::addAll);
            TIMERS.clear();
        }

        dropped.forEach(Timer::drop);

        return Unit.unit();
    }

    /// Steps the wall clock alone; timers and `nanos` do not move. It lasts until time is released.
    static Unit stepWall(long millis) {
        synchronized (LOCK) {
            requireHolder();
            wallStepMillis += millis;
        }

        return Unit.unit();
    }

    static int pendingTimers() {
        synchronized (LOCK) {
            return TIMERS.values()
                         .stream()
                         .mapToInt(List::size)
                         .sum();
        }
    }

    /// Runs every timer due in the span, one at a time, each followed by quiet and by `stop`. Returns true as soon as
    /// `stop` holds; otherwise moves time to the end of the span and returns false.
    static boolean drive(long spanNanos, BooleanSupplier stop) {
        requireHolder();
        var end = nanosAfter(spanNanos);

        awaitQuiet(0);
        while (!stop.getAsBoolean()) {
            if (!fireNext(end)) {
                moveTo(end);

                return false;
            }

            awaitQuiet(0);
        }

        return true;
    }

    private static long now() {
        return holder == null
               ? System.nanoTime() + offsetNanos
               : heldNanos;
    }

    private static long nanosAfter(long spanNanos) {
        synchronized (LOCK) {
            return after(heldNanos, spanNanos);
        }
    }

    /// `from` plus the span, `Long.MAX_VALUE` when that does not fit. `System.nanoTime()` may be negative.
    private static long after(long from, long spanNanos) {
        var due = from + Math.max(0L, spanNanos);

        return due < from
               ? Long.MAX_VALUE
               : due;
    }

    @Contract
    private static void requireHolder() {
        if (Thread.currentThread() != holder) {
            throw new IllegalStateException("Only the thread that holds time may move it");
        }
    }

    @Contract
    private static void moveTo(long nanos) {
        synchronized (LOCK) {
            if (nanos != Long.MAX_VALUE) {
                heldNanos = Math.max(heldNanos, nanos);
            }
        }
    }

    private static Timer add(Timer timer) {
        TIMERS.computeIfAbsent(timer.due, _ -> new ArrayList<>()).add(timer);

        return timer;
    }

    /// Waits until no counted task runs but the `own` ones of the calling thread. The count is polled: a test waits
    /// microseconds, and nothing has to signal it.
    @Contract
    private static void awaitQuiet(int own) {
        var started = System.nanoTime();

        for (var spins = 0; !quiet(own); spins++) {
            if (System.nanoTime() - started > quietLimitNanos) {
                throw failure("Not quiet after " + TimeUnit.NANOSECONDS.toMillis(quietLimitNanos)
                             + " ms of real time; still running or interrupted:\n" + describeRunning());
            }

            if (Thread.currentThread().isInterrupted()) {
                throw failure("Interrupted while waiting for quiet");
            }

            if (spins < 100) {
                Thread.yield ();
            } else {
                LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(50));
            }
        }
    }

    /// The looks are in this order. A count at zero means that whoever interrupted a waiter has ended or parked, so the
    /// flag is visible to the next look. A woken waiter can interrupt another one between the looks and be gone again;
    /// it was counted to do so, which `starts` shows.
    private static boolean quiet(int own) {
        var starts = TaskCount.starts();

        return TaskCount.running() <= own
               && noneInterrupted()
               && TaskCount.running() <= own
               && TaskCount.starts() == starts;
    }

    private static boolean noneInterrupted() {
        return TaskCount.tasks()
                        .stream()
                        .map(TaskCount.Task::thread)
                        .filter(Objects::nonNull)
                        .filter(thread -> thread != Thread.currentThread())
                        .noneMatch(Thread::isInterrupted);
    }

    private static String describeRunning() {
        return TaskCount.tasks()
                        .stream()
                        .map(ControlledClock::describe)
                        .collect(Collectors.joining("\n"));
    }

    private static String describe(TaskCount.Task task) {
        var name = task.body().getClass().getName();
        var running = task.thread();

        return running == null
               ? "  not started: " + name
               : "  " + running
                + " " + name + Stream.of(running.getStackTrace())
                                     .limit(12)
                                     .map(frame -> "\n      at " + frame)
                                     .collect(Collectors.joining());
    }

    private static AssertionError failure(String message) {
        return new AssertionError(message + " [time seed " + seed + "]");
    }

    /// Runs the earliest timer due by `end`; of several due at one instant, a random one. False if there is none.
    @Contract
    private static boolean fireNext(long end) {
        Timer timer;
        TaskCount.Task task;

        synchronized (LOCK) {
            var first = TIMERS.firstEntry();

            if (first == null || first.getKey() > end) {
                return false;
            }
            // Checked before the task is counted: a failure after that would leave it counted.
            sameInstant = first.getKey() > heldNanos
                          ? 1
                          : sameInstant + 1;
            if (sameInstant > SAME_INSTANT_LIMIT) {
                throw failure("More than " + SAME_INSTANT_LIMIT
                             + " timers ran at one instant: a timer re-arms itself "
                             + "with no delay");
            }

            var due = first.getValue();
            var chosen = random.nextInt(due.size());

            timer = due.get(chosen);
            // Counted before it leaves the queue. As on the system scheduler, a periodic body still running (parked in
            // await) is not started again.
            task = timer.inFlight
                   ? null
                   : TaskCount.submitted(timer::fire);
            due.remove(chosen);
            if (due.isEmpty()) {
                TIMERS.remove(first.getKey());
            }

            heldNanos = Math.max(heldNanos, timer.due);
            if (timer.period > 0) {
                timer.due += timer.period;
                add(timer);
            }

            if (task == null) {
                return true;
            }

            timer.inFlight = true;
        }

        start(timer.runner, task);

        return true;
    }

    @Contract
    private static void start(Executor runner, TaskCount.Task task) {
        var accepted = false;

        try {
            runner.execute(task);
            accepted = true;
        } finally {
            if (!accepted) {
                task.abandon();
            }
        }
    }

    private static final class Timer implements ScheduledFuture<Void> {
        private final Runnable body;
        private final long period;
        private final Executor runner;
        /// An `await` deadline: a waiter left behind by the test is let go when its timer is dropped.
        private final boolean releaseOnDrop;
        private long due;
        private volatile boolean inFlight;
        private volatile boolean cancelled;
        private volatile boolean done;
        private volatile Thread thread;

        private Timer(Runnable body, long due, long period, Executor runner, boolean releaseOnDrop) {
            this.body = body;
            this.due = due;
            this.period = period;
            this.runner = runner;
            this.releaseOnDrop = releaseOnDrop;
        }

        @Contract
        private void fire() {
            thread = Thread.currentThread();
            try {
                if (!cancelled) {
                    body.run();
                }
            } finally {
                thread = null;
                inFlight = false;
                done = period == 0L;
            }
        }

        @Contract
        private void drop() {
            if (releaseOnDrop) {
                body.run();
            }

            cancelled = true;
        }

        @Override
        public long getDelay(TimeUnit unit) {
            synchronized (LOCK) {
                return unit.convert(due - now(), TimeUnit.NANOSECONDS);
            }
        }

        @Override
        public int compareTo(Delayed other) {
            return Long.compare(getDelay(TimeUnit.NANOSECONDS), other.getDelay(TimeUnit.NANOSECONDS));
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            synchronized (LOCK) {
                if (cancelled || done) {
                    return false;
                }

                cancelled = true;
                var bucket = TIMERS.get(due);

                if (bucket != null && bucket.remove(this) && bucket.isEmpty()) {
                    TIMERS.remove(due);
                }
            }

            var running = thread;

            if (mayInterruptIfRunning && running != null) {
                running.interrupt();
            }

            return true;
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public boolean isDone() {
            return cancelled || done;
        }

        @Contract
        @Override
        public Void get() {
            throw new UnsupportedOperationException("A scheduled handle has no result value");
        }

        @Contract
        @Override
        public Void get(long timeout, TimeUnit unit) {
            throw new UnsupportedOperationException("A scheduled handle has no result value");
        }
    }
}
