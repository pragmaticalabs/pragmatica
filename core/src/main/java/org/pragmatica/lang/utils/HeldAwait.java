package org.pragmatica.lang.utils;

import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.pragmatica.lang.Contract;


/// One `Promise.await` under a [Time.Control]. It keeps the [TaskCount] right across the park.
///
/// The state is `NEW`, `PARKED` or `WOKEN` and changes by CAS only. `NEW` to `PARKED` takes the task out of the count.
/// `PARKED` to `WOKEN` puts it back, and only the winner of that change does: the resolver before it unparks, or the
/// thread itself after a timeout or an interrupt. `NEW` to `WOKEN` counts nothing. A thread that was never counted (a
/// foreign one, or the thread that holds time) counts nothing at all.
///
/// **One window is not covered.** `Thread.interrupt()` does not pass through this class, so an interrupted waiter counts
/// itself. The window opens when `interrupt()` returns to its caller and closes when the interrupted thread has run again
/// and counted itself in [#await]. If nothing else is counted in between, the count reads zero although that task is
/// about to run, and a held clock that reads it then moves time too early. A resolve, a fired time limit and a cancelled
/// promise have no such window. A test that interrupts a waiter must join it before it relies on quiet.
public final class HeldAwait {
    private enum State {
        NEW,
        PARKED,
        WOKEN
    }

    private final Time.Control control;
    private final Thread thread;
    private final TaskCount.Task task;
    private final Consumer<Thread> unpark;
    private final AtomicReference<State> state = new AtomicReference<>(State.NEW);

    private HeldAwait(Time.Control control, Thread thread, TaskCount.Task task, Consumer<Thread> unpark) {
        this.control = control;
        this.thread = thread;
        this.task = task;
        this.unpark = unpark;
    }

    /// The await of the calling thread.
    public static HeldAwait heldAwait(Time.Control control) {
        return heldAwait(control, LockSupport::unpark);
    }

    static HeldAwait heldAwait(Time.Control control, Consumer<Thread> unpark) {
        return new HeldAwait(control, Thread.currentThread(), TaskCount.current(), unpark);
    }

    /// Returns when `wake` was called or `resolved` already holds, when `timeoutNanos` has passed on the controlled clock
    /// (`Long.MAX_VALUE`: never), or when the thread is interrupted (the flag stays set).
    @Contract
    public void await(BooleanSupplier resolved, long timeoutNanos) {
        if (control.holdsOnThisThread()) {
            control.drive(resolved, timeoutNanos);

            return;
        }

        var timed = timeoutNanos != Long.MAX_VALUE;
        var deadline = System.nanoTime() + timeoutNanos;
        // Null while time is not held: then the limit is measured on the system clock here.
        var limit = timed
                    ? control.limit(timeoutNanos, this::wake)
                    : null;

        if (!resolved.getAsBoolean() && state.compareAndSet(State.NEW, State.PARKED)) {
            park(timed && limit == null, deadline);
        }

        if (limit != null) {
            limit.cancel(false);
        }
    }

    /// The promise was resolved, or the limit on held time was reached: count the waiter again, then wake it.
    @Contract
    public void wake() {
        if (!state.compareAndSet(State.NEW, State.WOKEN)) {
            recount();
        }

        unpark.accept(thread);
    }

    @Contract
    private void park(boolean measured, long deadline) {
        if (task != null) {
            task.suspend();
        }

        while (state.get() == State.PARKED && !thread.isInterrupted()) {
            if (!measured) {
                LockSupport.park(this);
            } else if (System.nanoTime() - deadline < 0) {
                LockSupport.parkNanos(this, deadline - System.nanoTime());
            } else {
                break;
            }
        }

        recount();
    }

    @Contract
    private void recount() {
        if (state.compareAndSet(State.PARKED, State.WOKEN) && task != null) {
            task.resume();
        }
    }
}
