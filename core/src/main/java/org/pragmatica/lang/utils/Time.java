package org.pragmatica.lang.utils;

import java.time.Instant;
import java.util.ServiceLoader;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.NullReturn;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;


/// The one place the library reads the clock, arms timers and starts threads of its own.
///
/// [SharedScheduler], `Promise.timeout`, `Promise.async(delay)`, `Promise.await` and [TimeSource#system()] go through it.
/// On the system clock, which is every program without a [Control] on the class path, each method is the plain JDK call.
/// A test library (`org.pragmatica-lite:testing`) supplies a [Control] that can hold time and move it by hand.
///
/// The choice is made once, when this class loads, from the class loader that loaded it. There is no setter, so no code
/// of a running program can stop its time.
public final class Time {
    private Time() {}

    private static final Control CONTROL = load();

    /// Implemented by a test library and found by `ServiceLoader`. Not for application code.
    public interface Control {
        long nanos();
        long millis();
        Instant instant();

        /// Arms a timer; `periodNanos` 0 means once. Either `system` arms it on the system scheduler, or the clock keeps
        /// it and runs `body` on `runner` when the test moves time there.
        ScheduledFuture<?> arm(Runnable body,
                               long delayNanos,
                               long periodNanos,
                               Executor runner,
                               Function<Runnable, ScheduledFuture<?>> system);

        /// True on the thread that holds time: its `await` moves time instead of parking.
        boolean holdsOnThisThread();

        /// `await` on the holding thread, with `timeoutNanos` of held time (`Long.MAX_VALUE`: no limit of its own).
        @Contract
        void drive(BooleanSupplier resolved, long timeoutNanos);

        /// Arms `expire` after `timeoutNanos` of held time; null when time is not held.
        @NullReturn
        ScheduledFuture<?> limit(long timeoutNanos, Runnable expire);
    }

    /// The controlling clock, or null on the system clock.
    @NullReturn
    public static Control control() {
        return CONTROL;
    }

    /// Monotonic, like `System.nanoTime()`.
    public static long nanos() {
        return CONTROL == null
               ? System.nanoTime()
               : CONTROL.nanos();
    }

    /// Wall clock, like `System.currentTimeMillis()`.
    public static long millis() {
        return CONTROL == null
               ? System.currentTimeMillis()
               : CONTROL.millis();
    }

    public static Instant instant() {
        return CONTROL == null
               ? Instant.now()
               : CONTROL.instant();
    }

    public static ScheduledFuture<?> schedule(Runnable task, TimeSpan delay) {
        return SharedScheduler.schedule(task, delay);
    }

    public static ScheduledFuture<?> scheduleAtFixedRate(Runnable task, TimeSpan interval) {
        return SharedScheduler.scheduleAtFixedRate(task, interval);
    }

    public static ScheduledFuture<?> scheduleAtFixedRate(Runnable task, TimeSpan initialDelay, TimeSpan interval) {
        return SharedScheduler.scheduleAtFixedRate(task, initialDelay, interval);
    }

    /// Starts a named virtual thread. Use it for a thread of one's own: a controlling clock sees it, and does not move
    /// time while it runs.
    public static Thread start(String name, Runnable task) {
        var builder = Thread.ofVirtual().name(name);

        return CONTROL == null
               ? builder.start(task)
               : builder.start(TaskCount.submitted(task));
    }

    @NullReturn
    private static Control load() {
        return ServiceLoader.load(Control.class,
                                  Time.class.getClassLoader())
                            .stream()
                            .findFirst()
                            .map(ServiceLoader.Provider::get)
                            .orElse(null);
    }
}
