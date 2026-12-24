package org.pragmatica.lang.utils;

import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.NullReturn;
import org.pragmatica.lang.Unit;


/// How many tasks started by this library are running. Kept only under a [Time.Control]: every caller reaches it behind
/// the constant test `Time.control() != null`, so on the system clock nothing is counted and nothing is paid.
///
/// One rule makes zero mean quiet: every increment happens while its cause is still counted, or on a thread that the
/// reader of the count is itself waiting for. A task counts from before it is handed to its executor until its body has
/// returned, except while it is parked in `await` (see [HeldAwait]).
public final class TaskCount {
    private TaskCount() {}

    private static final AtomicInteger RUNNING = new AtomicInteger();
    /// Raised after every increment of `RUNNING`, never lowered. A reader that saw it unchanged saw no increment.
    private static final AtomicLong STARTS = new AtomicLong();
    private static final Set<Task> TASKS = ConcurrentHashMap.newKeySet();
    private static final ThreadLocal<Task> CURRENT = new ThreadLocal<>();

    /// Counts `body` from this call. The result must be either run once or abandoned.
    public static Task submitted(Runnable body) {
        RUNNING.incrementAndGet();
        var task = new Task(body, STARTS.incrementAndGet());

        TASKS.add(task);

        return task;
    }

    public static int running() {
        return RUNNING.get();
    }

    /// How many times the count was ever raised.
    public static long starts() {
        return STARTS.get();
    }

    /// The tasks not yet ended, parked ones among them, oldest first.
    public static List<Task> tasks() {
        return TASKS.stream()
                    .sorted(Comparator.comparingLong(task -> task.order))
                    .toList();
    }

    /// The counted task the calling thread runs, or null on a thread the library did not start.
    @NullReturn
    public static Task current() {
        return CURRENT.get();
    }

    public static final class Task implements Runnable {
        private final Runnable body;
        private final long order;
        private volatile Thread thread;

        private Task(Runnable body, long order) {
            this.body = body;
            this.order = order;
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

        /// The task is over, or was never started because its executor refused it.
        public Unit abandon() {
            TASKS.remove(this);
            RUNNING.decrementAndGet();

            return Unit.unit();
        }

        /// The task stops counting while it waits.
        Unit suspend() {
            RUNNING.decrementAndGet();

            return Unit.unit();
        }

        Unit resume() {
            RUNNING.incrementAndGet();
            STARTS.incrementAndGet();

            return Unit.unit();
        }

        /// The thread running the task, or null before it starts.
        @NullReturn
        public Thread thread() {
            return thread;
        }

        public Runnable body() {
            return body;
        }
    }
}
