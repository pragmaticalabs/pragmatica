package org.pragmatica.testing;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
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
import org.pragmatica.lang.utils.Time;


/// The [Time.Control] of this module, found by `ServiceLoader` wherever the module is on the class path.
///
/// Until a test holds it (see [ControlledTime]) time is the system's and every timer goes to the system scheduler; only
/// the running tasks are counted. While held, time stands still, timers are kept here, and they run only when the
/// holding thread moves time. **Quiet** means no counted task is running: a task counts from its submission to its end,
/// except while it is parked in `await`, and counts again before whoever resolves the promise wakes it.
///
/// All state is one per JVM, guarded by `LOCK`. A thread that the library did not start (Netty, QUIC, a test's own
/// `new Thread`) is not seen.
public final class ControlledClock implements Time.Control {
    /// Timers that may run at one instant before the run is taken for an endless loop.
    private static final int SAME_INSTANT_LIMIT = 10_000;
    private static final Object LOCK = new Object();
    private static final ThreadLocal<Counted> CURRENT = new ThreadLocal<>();
    private static final Set<Counted> RUNNING = new LinkedHashSet<>();
    private static final TreeMap<Long, List<Timer>> TIMERS = new TreeMap<>();
    private static volatile long offsetNanos;
    private static volatile Thread holder;
    private static long heldNanos;
    private static long baseNanos;
    private static long baseMillis;
    private static long quietLimitNanos;
    private static long seed;
    private static Random random;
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
                   ? System.currentTimeMillis() + TimeUnit.NANOSECONDS.toMillis(offsetNanos)
                   : baseMillis + TimeUnit.NANOSECONDS.toMillis(heldNanos - baseNanos);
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
                return add(new Timer(body, heldNanos + Math.max(0L, delayNanos), periodNanos, runner, false));
            }
        }

        return system.apply(() -> task(body).run());
    }

    @Override
    public Time.Task task(Runnable body) {
        var task = new Counted(body);

        synchronized (LOCK) {
            RUNNING.add(task);
        }

        return task;
    }

    @Override
    public Time.Waiter waiter() {
        return new Parker(Thread.currentThread(), CURRENT.get());
    }

    static Unit hold(long chosenSeed, long limitNanos) {
        synchronized (LOCK) {
            if (holder != null) {
                throw new IllegalStateException("Time is already held by " + holder.getName()
                                               + ": one controlled test at a time per JVM");
            }

            baseNanos = now();
            baseMillis = System.currentTimeMillis() + TimeUnit.NANOSECONDS.toMillis(offsetNanos);
            heldNanos = baseNanos;
            quietLimitNanos = limitNanos;
            seed = chosenSeed;
            random = new Random(chosenSeed);
            sameInstant = 0;
            holder = Thread.currentThread();
        }

        return Unit.unit();
    }

    /// Drops the remaining timers. Time continues from where the test left it, never from an earlier point.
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

    static int pendingTimers() {
        synchronized (LOCK) {
            return TIMERS.values()
                         .stream()
                         .mapToInt(List::size)
                         .sum();
        }
    }

    static int runningTasks() {
        synchronized (LOCK) {
            return RUNNING.size();
        }
    }

    /// Runs every timer due in the span, one at a time, each followed by quiet and by `stop`. Returns true as soon as
    /// `stop` holds; otherwise moves time to the end of the span and returns false.
    static boolean drive(long spanNanos, BooleanSupplier stop) {
        requireHolder();
        var end = nanosAfter(spanNanos);

        awaitQuiet();
        while (!stop.getAsBoolean()) {
            if (!fireNext(end)) {
                moveTo(end);

                return false;
            }

            awaitQuiet();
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
            return spanNanos >= Long.MAX_VALUE - heldNanos
                   ? Long.MAX_VALUE
                   : heldNanos + spanNanos;
        }
    }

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

    @Contract
    private static void awaitQuiet() {
        var started = System.nanoTime();

        synchronized (LOCK) {
            while (!RUNNING.isEmpty()) {
                var left = quietLimitNanos - (System.nanoTime() - started);

                if (left <= 0) {
                    throw failure("Not quiet after " + TimeUnit.NANOSECONDS.toMillis(quietLimitNanos)
                                 + " ms of real time; still running:\n" + describeRunning());
                }

                pause(left);
            }
        }
    }

    /// Called with `LOCK` held. An interrupt of the holder ends the test.
    @Contract
    private static void pause(long nanos) {
        try {
            TimeUnit.NANOSECONDS.timedWait(LOCK, nanos);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();

            throw failure("Interrupted while waiting for quiet");
        }
    }

    private static String describeRunning() {
        return RUNNING.stream()
                      .map(Counted::describe)
                      .collect(Collectors.joining("\n"));
    }

    private static AssertionError failure(String message) {
        return new AssertionError(message + " [time seed " + seed + "]");
    }

    /// Runs the earliest timer due by `end`; of several due at one instant, a random one. False if there is none.
    private static boolean fireNext(long end) {
        Timer timer;
        Time.Task task;

        synchronized (LOCK) {
            var first = TIMERS.firstEntry();

            if (first == null || first.getKey() > end) {
                return false;
            }

            var due = first.getValue();

            timer = due.remove(random.nextInt(due.size()));
            if (due.isEmpty()) {
                TIMERS.remove(first.getKey());
            }

            sameInstant = first.getKey() > heldNanos
                          ? 1
                          : sameInstant + 1;
            if (sameInstant > SAME_INSTANT_LIMIT) {
                throw failure("More than " + SAME_INSTANT_LIMIT
                             + " timers ran at one instant: a timer re-arms itself "
                             + "with no delay");
            }

            heldNanos = Math.max(heldNanos, timer.due);
            if (timer.period > 0) {
                timer.due += timer.period;
                add(timer);
            }
            // As on the system scheduler, a periodic body still running (parked in await) is not started again.
            if (timer.inFlight) {
                return true;
            }

            timer.inFlight = true;
            task = new Counted(timer::fire);
            RUNNING.add((Counted) task);
        }

        timer.runner.execute(task);

        return true;
    }

    private static final class Counted implements Time.Task {
        private final Runnable body;
        private volatile Thread thread;

        private Counted(Runnable body) {
            this.body = body;
        }

        @Override
        @Contract
        public void run() {
            // Run inline by a counted task (a direct executor): the outer task already stands for this thread.
            if (CURRENT.get() != null) {
                abandon();
                body.run();

                return;
            }

            thread = Thread.currentThread();
            CURRENT.set(this);
            try {
                body.run();
            } finally {
                CURRENT.remove();
                abandon();
            }
        }

        @Override
        public Unit abandon() {
            synchronized (LOCK) {
                RUNNING.remove(this);
                LOCK.notifyAll();
            }

            return Unit.unit();
        }

        private String describe() {
            var running = thread;

            return running == null
                   ? "  not started: " + body.getClass()
                                             .getName()
                   : "  " + running
                    + " " + body.getClass()
                                .getName() + Stream.of(running.getStackTrace())
                                                   .limit(12)
                                                   .map(frame -> "\n      at " + frame)
                                                   .collect(Collectors.joining());
        }
    }

    private enum Wake {
        NONE,
        PARKED,
        WOKEN
    }

    private static final class Parker implements Time.Waiter {
        private final Thread thread;
        private final Counted task;
        private Wake state = Wake.NONE;
        private boolean expired;

        private Parker(Thread thread, Counted task) {
            this.thread = thread;
            this.task = task;
        }

        @Override
        @Contract
        public void await(BooleanSupplier resolved, long timeoutNanos) {
            if (thread == holder) {
                drive(resolved, timeoutNanos);
            } else {
                park(resolved, timeoutNanos);
            }
        }

        @Override
        @Contract
        public void wake() {
            synchronized (LOCK) {
                if (state == Wake.PARKED && task != null) {
                    RUNNING.add(task);
                }

                state = Wake.WOKEN;
            }

            LockSupport.unpark(thread);
        }

        /// `await` on the holding thread moves time, as `ControlledTime.until` does.
        @Contract
        private void drive(BooleanSupplier resolved, long timeoutNanos) {
            var end = nanosAfter(timeoutNanos);
            var started = System.nanoTime();
            // A task run inline on the holding thread must not wait for itself to become quiet.
            suspend();
            try {
                awaitQuiet();
                while (!resolved.getAsBoolean() && !thread.isInterrupted()) {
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
                        idle();
                    }

                    awaitQuiet();
                }
            } finally {
                resume();
            }
        }

        @Contract
        private void idle() {
            synchronized (LOCK) {
                pause(TimeUnit.MILLISECONDS.toNanos(1));
            }
        }

        @Contract
        private void park(BooleanSupplier resolved, long timeoutNanos) {
            var timed = timeoutNanos != Long.MAX_VALUE;
            var deadline = System.nanoTime() + timeoutNanos;
            var timer = timed
                        ? heldDeadline(timeoutNanos)
                        : null;

            while (!thread.isInterrupted()) {
                synchronized (LOCK) {
                    if (state == Wake.WOKEN || expired || resolved.getAsBoolean()) {
                        break;
                    }

                    suspend();
                    state = Wake.PARKED;
                    LOCK.notifyAll();
                }

                if (timed && timer == null) {
                    LockSupport.parkNanos(this, deadline - System.nanoTime());
                } else {
                    LockSupport.park(this);
                }

                resume();
                if (timed && timer == null && System.nanoTime() - deadline >= 0) {
                    break;
                }
            }

            if (timer != null) {
                timer.cancel(false);
            }
        }

        /// The timeout on held time, or null on system time, where the caller measures it.
        private Timer heldDeadline(long timeoutNanos) {
            synchronized (LOCK) {
                return holder == null
                       ? null
                       : add(new Timer(this::expire, heldNanos + Math.max(0L, timeoutNanos), 0L, Runnable::run, true));
            }
        }

        @Contract
        private void expire() {
            synchronized (LOCK) {
                expired = true;
            }

            wake();
        }

        @Contract
        private void suspend() {
            if (task != null) {
                synchronized (LOCK) {
                    RUNNING.remove(task);
                    LOCK.notifyAll();
                }
            }
        }

        /// Back from a park that may have ended without `wake`: count again.
        @Contract
        private void resume() {
            synchronized (LOCK) {
                if (task != null) {
                    RUNNING.add(task);
                }

                if (state == Wake.PARKED) {
                    state = Wake.NONE;
                }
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
