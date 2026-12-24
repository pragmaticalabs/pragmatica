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
///
/// A task counts only in the generation it was submitted in. [#newGeneration] starts over, so what an earlier holder of
/// time left behind is neither counted nor named for the next one.
public final class TaskCount {
    private TaskCount() {}

    private record Generation(AtomicInteger running, Set<Task> tasks) {
        static Generation generation() {
            return new Generation(new AtomicInteger(), ConcurrentHashMap.newKeySet());
        }
    }

    /// Raised after every increment of a count, never lowered. A reader that saw it unchanged saw no increment.
    private static final AtomicLong STARTS = new AtomicLong();
    private static volatile Generation current = Generation.generation();
    private static final ThreadLocal<Task> CURRENT = new ThreadLocal<>();

    /// Counts `body` from this call. The result must be either run once or abandoned.
    public static Task submitted(Runnable body) {
        var generation = current;

        generation.running.incrementAndGet();
        var task = new Task(body, STARTS.incrementAndGet(), generation);

        generation.tasks.add(task);

        return task;
    }

    /// From this call [#running] and [#tasks] cover only what is submitted after it.
    @Contract
    public static void newGeneration() {
        current = Generation.generation();
    }

    public static int running() {
        return current.running.get();
    }

    /// How many times the count was ever raised.
    public static long starts() {
        return STARTS.get();
    }

    /// The tasks not yet ended, parked ones among them, oldest first.
    public static List<Task> tasks() {
        return current.tasks.stream()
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
        private final Generation generation;
        private volatile Thread thread;

        private Task(Runnable body, long order, Generation generation) {
            this.body = body;
            this.order = order;
            this.generation = generation;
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
            // Once only: an executor that runs the task inline and then throws reaches this twice.
            if (generation.tasks.remove(this)) {
                generation.running.decrementAndGet();
            }

            return Unit.unit();
        }

        /// The task stops counting while it waits.
        Unit suspend() {
            generation.running.decrementAndGet();

            return Unit.unit();
        }

        Unit resume() {
            generation.running.incrementAndGet();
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
