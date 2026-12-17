/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */

package org.pragmatica.statemachine;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.ServiceLoader;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/// Test utility for FSMs built with [`Fsm`]. Wraps an `Fsm` with a recording observer and exposes
/// assertions over the observed transitions, CAS losses, and ignored events.
///
/// Published as a `test-jar` from `integrations/statemachine`: downstream modules add
/// `<classifier>tests</classifier>` on the dependency to consume it.
public final class FsmTestHarness<S extends FsmState<S, E>, E> {
    private static final List<Entry> ENTRIES = ServiceLoader.load(Entry.class)
                                                            .stream()
                                                            .map(ServiceLoader.Provider::get)
                                                            .toList();

    /// The harnesses created since [#beginScope()] on this thread or a thread it started. Inheritable so a harness built
    /// by a helper thread of the test lands in the test's scope; absent when no scope is open.
    private static final InheritableThreadLocal<Queue<FsmTestHarness<?, ?>>> SCOPE = new InheritableThreadLocal<>();

    private final Fsm<S, E> fsm;
    private final RecordingObserver<S, E> observer;

    private FsmTestHarness(Fsm<S, E> fsm, RecordingObserver<S, E> observer) {
        this.fsm = fsm;
        this.observer = observer;
        var scope = SCOPE.get();

        if (scope != null) {
            scope.add(this);
        }
    }

    /// Starts collecting every harness created on this thread (or a thread it starts) until [#endScope()]. A test runner
    /// opens one scope per test so the end of the test can end the FSMs that test created (#4046): a state that arms timers
    /// on its entry's lifetime never ends them on its own, so a timer re-arming itself outlives the test that built it and
    /// fires inside a later one.
    public static void beginScope() {
        SCOPE.set(new ConcurrentLinkedQueue<>());
    }

    /// Closes the scope opened by [#beginScope()] and returns its harnesses, oldest first; empty when no scope was open.
    public static List<FsmTestHarness<?, ?>> endScope() {
        var scope = SCOPE.get();

        SCOPE.remove();
        return scope == null
               ? List.of()
               : List.copyOf(scope);
    }

    public static <S extends FsmState<S, E>, E> FsmTestHarness<S, E> harness(String name, S initial) {
        var observer = new RecordingObserver<S, E>();
        var fsm = Fsm.fsm(name, initial, observer);
        return new FsmTestHarness<>(fsm, observer);
    }

    public static <S extends FsmState<S, E>, E> FsmTestHarness<S, E> harness(String name,
                                                                             Function<Fsm<S, E>, S> initialStateFactory) {
        var observer = new RecordingObserver<S, E>();
        var fsm = Fsm.fsm(name, initialStateFactory, observer);
        return new FsmTestHarness<>(fsm, observer);
    }

    public Fsm<S, E> fsm() {
        return fsm;
    }

    public S state() {
        return fsm.current();
    }

    /// Delivers `event` the way production enters this FSM. A module whose FSM production runs on a serial drainer
    /// registers an [Entry] (a `META-INF/services` provider) that runs the dispatch there and waits for the step and the
    /// follow-ups it queued; a hook follow-up (`onEntered` dispatching) is then queued as it is in production, not
    /// refused as a dispatch from a foreign thread (#3846). Without a provider that owns the state, the event is
    /// dispatched on the calling thread.
    public void dispatch(E event) {
        if (ENTRIES.stream()
                   .noneMatch(entry -> entry.dispatch(fsm.current(), event))) {
            fsm.dispatch(event);
        }
    }

    /// A module's production entry into its FSM, for [FsmTestHarness#dispatch].
    public interface Entry {
        /// Dispatches `event` to the FSM whose current state is `state` as production does and returns after the step and
        /// its queued follow-ups ran; false, with nothing dispatched, when this entry does not own that state.
        boolean dispatch(Object state, Object event);
    }

    /// Leaves `saved` and enters it again as one transition: the shape a handler takes when it requests a transition to
    /// a state record it kept (no production handler does today, #3846). The new entry has its own lifetime and the old
    /// entry's lifetime has ended, though the record reference is the same.
    public boolean reenter(S saved) {
        var entry = fsm.entered();

        return entry.state() == saved && fsm.tryAdvance(entry, saved, () -> {});
    }

    /// Dispatch multiple events concurrently to exercise CAS contention. Returns after all
    /// dispatching threads have completed.
    public void dispatchConcurrently(List<E> events) throws InterruptedException {
        var ready = new CountDownLatch(events.size());
        var start = new CountDownLatch(1);
        var done = new CountDownLatch(events.size());
        var threads = new ArrayList<Thread>(events.size());
        for (var event : events) {
            var thread = new Thread(() -> {
                ready.countDown();
                try {
                    start.await();
                    fsm.dispatch(event);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
            threads.add(thread);
            thread.start();
        }
        ready.await();
        start.countDown();
        if (!done.await(10, TimeUnit.SECONDS)) {
            throw new AssertionError("dispatchConcurrently timed out");
        }
    }

    public List<Transition<S>> transitions() {
        return observer.transitions();
    }

    public List<CasLoss<S>> casLosses() {
        return observer.casLosses();
    }

    public List<Ignored<S, E>> ignored() {
        return observer.ignored();
    }

    public List<Handled<S, E>> handled() {
        return observer.handled();
    }

    /// The events whose step was refused at its start because its origin was no longer current.
    public List<E> staleSteps() {
        return observer.staleSteps();
    }

    public record Transition<S>(S from, S to) {}

    public record CasLoss<S>(S expected, S actual) {}

    public record Ignored<S, E>(S state, E event) {}

    public record Handled<S, E>(S state, E event) {}

    private static final class RecordingObserver<S, E> implements FsmObserver<S, E> {
        private final List<Transition<S>> transitions = new CopyOnWriteArrayList<>();
        private final List<CasLoss<S>> casLosses = new CopyOnWriteArrayList<>();
        private final List<Ignored<S, E>> ignored = new CopyOnWriteArrayList<>();
        private final List<Handled<S, E>> handled = new CopyOnWriteArrayList<>();
        private final List<E> staleSteps = new CopyOnWriteArrayList<>();

        @Override
        public void onTransition(FsmTags tags, S from, S to) {
            transitions.add(new Transition<>(from, to));
        }

        @Override
        public void onCasLost(FsmTags tags, S expected, S actual) {
            casLosses.add(new CasLoss<>(expected, actual));
        }

        @Override
        public void onEventIgnored(FsmTags tags, S state, E event) {
            ignored.add(new Ignored<>(state, event));
        }

        @Override
        public void onHandled(FsmTags tags, S state, E event) {
            handled.add(new Handled<>(state, event));
        }

        @Override
        public void onStaleStep(FsmTags tags, E event) {
            staleSteps.add(event);
        }

        List<Transition<S>> transitions() {
            return List.copyOf(transitions);
        }

        List<CasLoss<S>> casLosses() {
            return List.copyOf(casLosses);
        }

        List<Ignored<S, E>> ignored() {
            return List.copyOf(ignored);
        }

        List<Handled<S, E>> handled() {
            return List.copyOf(handled);
        }

        List<E> staleSteps() {
            return List.copyOf(staleSteps);
        }
    }
}
