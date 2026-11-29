/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.statemachine;

import java.lang.reflect.UndeclaredThrowableException;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.utils.OwnerLifetime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.utils.OwnerLifetime.ownerLifetime;


/// GoF-style state machine with CAS-guarded transitions. Dispatch runs on the caller thread; no
/// executor, no queue. Concurrent dispatches race on `AtomicReference.compareAndSet` over the
/// state reference: the CAS decides WHICH transition wins, and only the winner runs the transition action and
/// entry/exit hooks. Nothing serialises the hooks of two successive winners: a winner's `onEntry` may still be
/// running when the next winner's `onExit` starts on another thread.
///
/// What bounds an effect to its state is the state's lifetime, not hook ordering. Every entered state owns one
/// [OwnerLifetime]; the winner of a CAS ends the predecessor's lifetime before it runs the predecessor's `onExit`.
/// A hook that arms a timer arms it through the lifetime it is handed ([`FsmState#onEntry(OwnerLifetime)`]); a
/// registration made after that state has been left is refused (nothing is enqueued, the handle comes back
/// cancelled), whatever thread order the hooks ran in. A resource armed by a state's `onEntry` therefore never
/// outlives that state's exit. A resource the hook keeps outside the lifetime (a raw handle in a field) has no such
/// bound.
///
/// A dispatch is a step: the pair (origin, event). The origin is the lifetime of the entry that produced the event, or
/// none for a free event. INVARIANT: a step starts only if its origin is current at its start (none, or the lifetime of the
/// current entry, not yet ended); a refused step is reported through [`FsmObserver#onStaleStep`] and dropped. The check
/// sits where every step starts, a top-level one or a queued one, so it holds for every producer.
///
/// A dispatch made while a step runs on this thread (from a handler, a hook, an observer callback or a transition
/// action) is queued in that step's frame with its own origin and started after the handler returns; it never runs
/// nested, so code after it does not see its outcome. A refused step runs no handler and so has no frame of its own:
/// [`FsmObserver#onStaleStep`] runs in the frame the refused step was drained from (a top-level one: in its own), so a
/// dispatch it makes is queued behind that frame's earlier siblings. Outside any step a dispatch runs at once and then
/// drains its frame. GUARANTEE: a top-level dispatch returns only after every step it queued is run, after the observer callback of
/// the transition that queued it, FIFO among that step's queue, each one a full step (its own queue is drained before the
/// next sibling). Within a drain, a step that throws stops neither its later siblings nor the rest of any enclosing queue:
/// the drain continues, and once the queue is empty the first [Throwable] is rethrown (a checked one, which only a sneaky
/// throw raises, wrapped in [UndeclaredThrowableException]), with every later distinct one added to it as suppressed. A
/// handler that throws delivers none of its own frame's steps. Handlers are total by contract, so a throw is a contract
/// breach whose only obligation is that every frame is restored: the thread's frame is the enclosing one again, and later
/// dispatches are unaffected. A [VirtualMachineError] is never deferred: it propagates at once, after the frames are
/// restored, no later step runs, and a failure recorded before it is not attached to it. MECHANISM: a step runs with a
/// fresh frame for the calling thread, restores the enclosing frame when its handler returns or throws, then drains its
/// own frame only if the handler returned; the drain catches each step's throwable, a [VirtualMachineError] excepted.
///
/// A second `transitionTo*` on one [TransitionRequest] is a contract breach, observable only as a CAS loss
/// ([`FsmObserver#onCasLost`]), indistinguishable from a cross-thread loss; no detector of the breach is claimed.
///
/// A [TransitionRequest] belongs to the dispatch frame that built it: every method of it checks, before any effect, that the
/// calling thread's current frame is that frame. A call from another thread, or after the dispatch returned, is refused
/// (see [#requireFrame]). A nested dispatch restores the enclosing frame, so a handler may use its request after a nested
/// dispatch returns.
///
/// State identity is by reference. Data-free states must be singletons; data-carrying states
/// are typically immutable records created fresh per transition. See [`FsmState`] for details.
///
/// @param <S> The sealed state hierarchy.
/// @param <E> The event type accepted by the FSM.
public final class Fsm<S extends FsmState<S, E>, E> {
    private static final Logger log = LoggerFactory.getLogger(Fsm.class);

    private final FsmTags tags;
    private final AtomicReference<Entered<S>> currentState;
    private final FsmObserver<S, E> observer;

    private final ThreadLocal<Option<Queue<Step<E>>>> openFrame = ThreadLocal.withInitial(Option::none);

    private final AtomicLong frameBreaches = new AtomicLong(0);

    private Fsm(FsmTags tags, FsmObserver<S, E> observer) {
        this.tags = tags;
        this.currentState = new AtomicReference<>();
        this.observer = observer;
    }

    private Fsm(FsmTags tags, S initial, FsmObserver<S, E> observer) {
        this(tags, observer);
        this.currentState.set(Entered.entered(initial));
    }

    /// A state together with the lifetime that bounds what its entry armed. The pair is replaced as one value by every
    /// transition, so a reader never sees a state with the lifetime of another entry.
    ///
    /// @param state the state reference
    /// @param lifetime the lifetime of this entry into `state`; ended when a successor's CAS wins
    public record Entered<S>(S state, OwnerLifetime lifetime) {
        static <S> Entered<S> entered(S state) {
            return new Entered<>(state, ownerLifetime());
        }
    }

    /// One dispatched event with the origin that must still be current when it starts.
    ///
    /// @param origin none for a free event, else the lifetime of the entry that produced it
    /// @param event the event
    record Step<E>(Option<OwnerLifetime> origin, E event) {
        static <E> Step<E> step(Option<OwnerLifetime> origin, E event) {
            return new Step<>(origin, event);
        }
    }

    public static <S extends FsmState<S, E>, E> Fsm<S, E> fsm(String kind, String instance, S initial) {
        return fsm(kind, instance, initial, FsmObserver.noop());
    }

    public static <S extends FsmState<S, E>, E> Fsm<S, E> fsm(String kind,
                                                              String instance,
                                                              S initial,
                                                              FsmObserver<S, E> observer) {
        return new Fsm<>(new FsmTags(kind, instance), initial, observer);
    }

    /// Constructor-driven initial state factory. The factory receives the partially-constructed
    /// `Fsm` (with no initial state set yet) and returns the initial state. Intended for FSMs whose
    /// state instances need to reference the enclosing FSM — for example, when a shared `Context`
    /// object must hold the FSM reference before any state singleton is created.
    ///
    /// The factory MUST NOT call [`dispatch`] or read [`current`] — the FSM is in a transiently
    /// uninitialized state during factory execution. It MAY store the FSM reference into a Context
    /// that future state handlers will use.
    ///
    /// Initial state's [`FsmState#onEntry`] is NOT invoked automatically, matching the behavior of
    /// the plain [`fsm(String, String, FsmState)`] overload.
    public static <S extends FsmState<S, E>, E> Fsm<S, E> fsm(String kind,
                                                              String instance,
                                                              Function<Fsm<S, E>, S> initialStateFactory) {
        return fsm(kind, instance, initialStateFactory, FsmObserver.noop());
    }

    public static <S extends FsmState<S, E>, E> Fsm<S, E> fsm(String kind,
                                                              String instance,
                                                              Function<Fsm<S, E>, S> initialStateFactory,
                                                              FsmObserver<S, E> observer) {
        var fsm = new Fsm<S, E>(new FsmTags(kind, instance), observer);

        fsm.currentState.set(Entered.entered(initialStateFactory.apply(fsm)));

        return fsm;
    }

    /// Legacy single-name factory. Parses `name` via [`FsmTags#fromLegacyName`] and delegates to
    /// the two-arg form. Kept for back-compat with callers that have not yet been migrated.
    public static <S extends FsmState<S, E>, E> Fsm<S, E> fsm(String name, S initial) {
        var parsed = FsmTags.fromLegacyName(name);

        return fsm(parsed.kind(), parsed.instance(), initial, FsmObserver.noop());
    }

    /// Legacy single-name factory. See [`#fsm(String, FsmState)`].
    public static <S extends FsmState<S, E>, E> Fsm<S, E> fsm(String name, S initial, FsmObserver<S, E> observer) {
        var parsed = FsmTags.fromLegacyName(name);

        return fsm(parsed.kind(), parsed.instance(), initial, observer);
    }

    /// Legacy single-name factory. See [`#fsm(String, String, Function)`].
    public static <S extends FsmState<S, E>, E> Fsm<S, E> fsm(String name, Function<Fsm<S, E>, S> initialStateFactory) {
        var parsed = FsmTags.fromLegacyName(name);

        return fsm(parsed.kind(), parsed.instance(), initialStateFactory, FsmObserver.noop());
    }

    /// Legacy single-name factory. See [`#fsm(String, String, Function, FsmObserver)`].
    public static <S extends FsmState<S, E>, E> Fsm<S, E> fsm(String name,
                                                              Function<Fsm<S, E>, S> initialStateFactory,
                                                              FsmObserver<S, E> observer) {
        var parsed = FsmTags.fromLegacyName(name);

        return fsm(parsed.kind(), parsed.instance(), initialStateFactory, observer);
    }

    public FsmTags tags() {
        return tags;
    }

    public String name() {
        return tags.displayName();
    }

    public S current() {
        return currentState.get()
                           .state();
    }

    /// The current state with the lifetime of its entry, read as one value. Code that arms a timer outside a hook
    /// (a registry callback, say) arms it through this lifetime and checks eligibility against this state, never
    /// against a separate [#current()] read.
    public Entered<S> entered() {
        return currentState.get();
    }

    /// Dispatch a free event (no origin) to the current state. See [`#dispatch(Option, Object)`].
    @Contract
    public void dispatch(E event) {
        dispatch(Option.none(), event);
    }

    /// Dispatch `event` as a step bound to `origin`: the current state's [`FsmState#handle`] decides whether to request
    /// a transition; the CAS happens inside [`TransitionRequest#transitionTo`]. Called while a step runs on this thread,
    /// the step is queued in that step's frame and started after its handler returns. Called outside any step, it runs at
    /// once and the steps it queued are drained before this returns; a throwing one surfaces here only after the rest
    /// are run, a [VirtualMachineError] at once (see the class GUARANTEE). The start check ([#startStep]) refuses a step
    /// whose `origin` is not current, so a bound step never reaches an entry other than its own.
    @Contract
    public void dispatch(Option<OwnerLifetime> origin, E event) {
        var step = Step.step(origin, event);

        openFrame.get().onPresent(frame -> frame.add(step)).onEmpty(() -> runAndDrain(step));
    }

    private void runAndDrain(Step<E> step) {
        Queue<Step<E>> pending = new ArrayDeque<>();

        runAndDrain(step, pending, pending);
    }

    /// `drained` is the queue `step` was taken from: where a refusal's observer dispatches are queued, behind
    /// `drained`'s earlier siblings like any callback's dispatch. A top-level step has no such queue and reports into
    /// its own `pending`.
    private void runAndDrain(Step<E> step, Queue<Step<E>> pending, Queue<Step<E>> drained) {
        startStep(step, pending, drained);
        drain(pending);
    }

    /// The one start check: every step, a top-level one or a drained one, starts here. A step whose origin is not
    /// current at this read runs no handler and is reported through [`FsmObserver#onStaleStep`] (see [#reportStale]).
    private void startStep(Step<E> step, Queue<Step<E>> pending, Queue<Step<E>> drained) {
        var entered = currentState.get();

        if (isCurrent(entered, step.origin())) {
            handleInFrame(step, entered, pending);
        } else {
            reportStale(step, drained);
        }
    }

    /// The refusal is reported in a fresh frame, appended to `drained` after the callback returns: the observer's
    /// dispatches queue behind `drained`'s earlier siblings, and no [TransitionRequest] of a sibling's handler (whose
    /// frame `drained` may be) is live while the callback runs. A callback that throws delivers none of them, as a
    /// handler does.
    private void reportStale(Step<E> step, Queue<Step<E>> drained) {
        Queue<Step<E>> reported = new ArrayDeque<>();

        inFrame(reported,
                () -> observer.onStaleStep(tags, step.event()));
        drained.addAll(reported);
    }

    /// An origin is current when it is none, or the lifetime of `entered` and not ended. The entry is the one read the
    /// step then runs against, so the check and the handler see the same entry.
    private static <T> boolean isCurrent(Entered<T> entered, Option<OwnerLifetime> origin) {
        return origin.fold(() -> true,
                           life -> entered.lifetime() == life && !life.isEnded());
    }

    /// The handler runs with `pending` as this thread's frame; the enclosing frame comes back on every exit. A handler
    /// that throws delivers none of its queued steps: the exception propagates out of the step before the drain, so a
    /// half-run transition starts no further steps (the caller decides what a failed dispatch means).
    private void handleInFrame(Step<E> step, Entered<S> entered, Queue<Step<E>> pending) {
        inFrame(pending,
                () -> entered.state()
                             .handle(step.event(),
                                     new TransitionRequest<>(this, entered, pending, step)));
    }

    /// Run `action` with `frame` as this thread's frame; the enclosing frame comes back on every exit.
    private void inFrame(Queue<Step<E>> frame, Runnable action) {
        var enclosing = openFrame.get();

        openFrame.set(Option.some(frame));
        try {
            action.run();
        } finally {
            openFrame.set(enclosing);
        }
    }

    /// Refuse a call of a [TransitionRequest] made outside the dispatch that built it. GUARANTEE: a request acts only while
    /// its own frame is the calling thread's current frame, so a request kept past its dispatch, or handed to another
    /// thread, changes nothing. MECHANISM: `frame` is the queue of the dispatch that built the request; the calling thread's
    /// current frame must be that same queue. Otherwise this logs one ERROR line naming the rule and the calling thread,
    /// counts it ([#frameBreachesForTest]) and throws [IllegalStateException]. A throw on a scheduler thread is swallowed by
    /// the scheduler, so the ERROR line is the operator's signal.
    @Contract
    void requireFrame(Queue<Step<E>> frame) {
        if (!isOpenFrame(frame)) {
            throw frameBreach();
        }
    }

    private boolean isOpenFrame(Queue<Step<E>> frame) {
        return openFrame.get()
                        .filter(current -> current == frame)
                        .isPresent();
    }

    private IllegalStateException frameBreach() {
        var message = "TransitionRequest used outside the dispatch that built it: FSM " + name()
                    + ", called from thread " + callingThread();

        frameBreaches.incrementAndGet();
        log.error(message);

        return new IllegalStateException(message);
    }

    /// The caller named usefully: `#id`, plus `'name'` when the name is non-empty (a virtual thread's is empty).
    private static String callingThread() {
        var thread = Thread.currentThread();
        var name = thread.getName();

        return name.isEmpty()
               ? "#" + thread.threadId()
               : "#" + thread.threadId() + " '" + name + "'";
    }

    /// Test seam: how many calls [#requireFrame] refused.
    long frameBreachesForTest() {
        return frameBreaches.get();
    }

    /// Run every queued step in FIFO order, each to completion, a throwing one included: the first throwable
    /// is rethrown once the queue is empty, later ones suppressed into it (the #3605 ruling: one failed step never
    /// drops the steps queued after it; the caller still sees that a step failed). A [VirtualMachineError] leaves at
    /// once and the rest of the queue is discarded (#3605 round-4 ruling).
    private void drain(Queue<Step<E>> pending) {
        Option<Throwable> failure = Option.none();

        for (var next = pending.poll(); next != null; next = pending.poll()) {
            failure = runRecordingFailure(next, pending, failure);
        }

        failure.onPresent(Fsm::rethrow);
    }

    /// One drain step: run `step`; a throwable becomes the first failure, or is suppressed into the earlier one.
    /// A [VirtualMachineError] is rethrown unchanged at once: the step that raised it already restored its frame,
    /// and nothing is allocated on its path (the earlier failure, if any, is not attached).
    @SuppressWarnings("JBCT-EX-01")  // #3605 ruling: a throwing step never stops the drain; a VM error does, at once
    private Option<Throwable> runRecordingFailure(Step<E> step, Queue<Step<E>> drained, Option<Throwable> failure) {
        try {
            runAndDrain(step, new ArrayDeque<>(), drained);

            return failure;
        } catch (VirtualMachineError vmError) {
            throw vmError;
        } catch (Throwable thrown) {
            return Option.some(firstWithLaterSuppressed(failure, thrown));
        }
    }

    private static Throwable firstWithLaterSuppressed(Option<Throwable> first, Throwable later) {
        return first.onPresent(earlier -> suppressInto(earlier, later))
                    .or(later);
    }

    /// The same instance thrown twice (a shared exception) is kept once: [Throwable#addSuppressed] refuses
    /// self-suppression with an exception that would escape the drain and drop the steps after it.
    private static void suppressInto(Throwable earlier, Throwable later) {
        if (earlier != later) {
            earlier.addSuppressed(later);
        }
    }

    /// Rethrow `failure` unchanged when unchecked. A checked one (only a sneaky throw raises it: [`#dispatch`] declares
    /// none) is wrapped in [UndeclaredThrowableException], the JDK's carrier for an undeclared checked throwable.
    @SuppressWarnings("JBCT-EX-01")  // #3605 ruling: the first throwable surfaces after the drain
    private static void rethrow(Throwable failure) {
        switch (failure) {
            case RuntimeException unchecked -> throw unchecked;
            case Error error -> throw error;
            default -> throw new UndeclaredThrowableException(failure);
        }
    }

    /// Package-private helper invoked by [`TransitionRequest#ignore`].
    void recordIgnored(S state, E event) {
        observer.onEventIgnored(tags, state, event);
    }

    /// Package-private helper invoked by [`TransitionRequest#handle`].
    void recordHandled(S state, E event) {
        observer.onHandled(tags, state, event);
    }

    /// Package-private CAS operation invoked by [`TransitionRequest`].
    ///
    /// Returns `true` if the CAS succeeded (and all hooks fired); `false` if another thread
    /// advanced the state first.
    ///
    /// Action ordering on CAS success: `end(from's lifetime) -> onExit(from) -> transitionAction -> onEntry(target) ->
    /// observer.onTransition`. The lifetime ends first, before any hook: from that moment nothing can be armed
    /// against `from`, including by a hook of an earlier winner that has not yet run.
    boolean tryAdvance(Entered<S> expected, S target, Runnable transitionAction) {
        var next = Entered.entered(target);

        return replaceExpected(expected, next).fold(() -> casLost(expected.state(), target),
                                                    left -> advanced(left, next, transitionAction));
    }

    private boolean casLost(S expected, S target) {
        observer.onCasLost(tags, expected, current());
        target.onCasLost();

        return false;
    }

    private boolean advanced(Entered<S> left, Entered<S> next, Runnable transitionAction) {
        var expected = left.state();
        var target = next.state();

        left.lifetime().end();
        expected.onExit();
        transitionAction.run();
        target.onEntry(next.lifetime());
        observer.onTransition(tags, expected, target);

        return true;
    }

    /// The CAS of the state reference, by identity of the ENTRY the request holds, the one the start check uses: a state
    /// re-entered since the dispatcher read it (a data-free singleton) is a different entry and loses, as any other
    /// replacement does.
    private Option<Entered<S>> replaceExpected(Entered<S> expected, Entered<S> next) {
        return currentState.compareAndSet(expected, next)
               ? Option.some(expected)
               : Option.none();
    }
}
