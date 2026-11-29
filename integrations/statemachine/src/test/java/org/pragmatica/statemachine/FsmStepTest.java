/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.statemachine;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.utils.OwnerLifetime;

import static org.assertj.core.api.Assertions.assertThat;

/// #3846 INV-T on toy FSMs (memo r6.4 §A.1, rows R3, R3b, F2, F2', R4, R4b, T1b and the start check itself): a step
/// starts only if its origin is current (the one check in [Fsm]); a dispatch made while a step runs is queued in that
/// step's frame, never run nested; the entry CAS compares the entry the request holds. Every row names the mutant that
/// turns it red: M1 runs a free in-step dispatch at once, M2 drops the start check, M3 drops the `isEnded` half of it,
/// M4 compares the state, not the entry, in `replaceExpected`, M5 forwards a CAS loss with no origin. All run on the
/// test thread except the competing thread a row names.
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class FsmStepTest {
    enum Ev { GO, X, P, Q, CR, QD, E, MOVE, MOVE_X, BACK, TICK }

    /// One toy node. `handler` decides what the node does with an event (default: ignore); `entry` runs in `onEntry`
    /// with the lifetime of the entry; `casLost` runs when a CAS into this node is lost. Every handled event is logged
    /// as `NAME:EVENT`.
    static final class Node implements FsmState<Node, Ev> {
        final String name;
        final List<String> log;
        BiConsumer<Ev, TransitionRequest<Node, Ev>> handler = (event, tx) -> tx.ignore();
        Consumer<OwnerLifetime> entry = life -> {};
        Runnable casLost = () -> {};

        Node(String name, List<String> log) {
            this.name = name;
            this.log = log;
        }

        @Override
        public void handle(Ev event, TransitionRequest<Node, Ev> tx) {
            log.add(name + ":" + event);
            handler.accept(event, tx);
        }

        @Override
        public void onEntry(OwnerLifetime life) {
            entry.accept(life);
        }

        @Override
        public void onCasLost() {
            casLost.run();
        }

        @Override
        public String toString() {
            return name;
        }
    }

    /// Records what the Fsm reports; `afterTransition` runs inside `onTransition`, the way an observer that submits an
    /// event does.
    static final class Probe implements FsmObserver<Node, Ev> {
        final List<String> transitions = new CopyOnWriteArrayList<>();
        final List<String> casLosses = new CopyOnWriteArrayList<>();
        final List<Ev> stale = new CopyOnWriteArrayList<>();
        volatile Consumer<Node> afterTransition = to -> {};

        @Override
        public void onTransition(FsmTags tags, Node from, Node to) {
            transitions.add(from + "->" + to);
            afterTransition.accept(to);
        }

        @Override
        public void onCasLost(FsmTags tags, Node expected, Node actual) {
            casLosses.add(expected + "/" + actual);
        }

        @Override
        public void onEventIgnored(FsmTags tags, Node state, Ev event) {}

        @Override
        public void onStaleStep(FsmTags tags, Ev event) {
            stale.add(event);
        }
    }

    /// The log, the probe and the FSM of one row; nodes are made first, then `start` builds the FSM.
    static final class Toy {
        final List<String> log = new CopyOnWriteArrayList<>();
        final Probe probe = new Probe();
        Fsm<Node, Ev> fsm;

        Node node(String name) {
            return new Node(name, log);
        }

        Toy start(Node initial) {
            fsm = Fsm.fsm("step-toy", initial, probe);
            return this;
        }
    }

    private static void onOtherThread(Runnable action) {
        var thread = new Thread(action);

        thread.start();
        try {
            thread.join(10_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertThat(thread.isAlive()).as("the competing thread finished").isFalse();
    }

    // --- the start check ---

    /// Control, ENABLED: a bound step whose origin is the current entry runs (a check that refuses everything fails here).
    @Test
    void startCheck_boundStepWithTheCurrentEntry_runs() {
        var toy = new Toy();
        var a = toy.node("A");

        toy.start(a).fsm.dispatch(Option.some(toy.fsm.entered().lifetime()), Ev.GO);

        assertThat(toy.log).containsExactly("A:GO");
        assertThat(toy.probe.stale).isEmpty();
    }

    /// A bound step whose origin was left is refused at its start: no handler runs, one `onStaleStep`. Mutant M2.
    @Test
    void startCheck_boundStepWithALeftEntry_isRefusedAndCounted() {
        var toy = new Toy();
        var a = toy.node("A");
        var b = toy.node("B");

        a.handler = (event, tx) -> tx.transitionTo(b);
        toy.start(a);
        var lifeOfA = toy.fsm.entered().lifetime();
        toy.fsm.dispatch(Ev.GO);
        toy.fsm.dispatch(Option.some(lifeOfA), Ev.E);

        assertThat(toy.log).as("B never saw E").containsExactly("A:GO");
        assertThat(toy.probe.stale).containsExactly(Ev.E);
        assertThat(toy.fsm.current()).isSameAs(b);
    }

    /// The origin's lifetime is the current entry's but already ended: refused too. Mutant M3.
    @Test
    void startCheck_boundStepWhoseCurrentEntryLifetimeEnded_isRefused() {
        var toy = new Toy();
        var a = toy.node("A");

        toy.start(a);
        var life = toy.fsm.entered().lifetime();

        life.end();
        toy.fsm.dispatch(Option.some(life), Ev.GO);

        assertThat(toy.log).isEmpty();
        assertThat(toy.probe.stale).containsExactly(Ev.GO);
    }

    /// A refused step in a queue drops only itself: the sibling after it still runs. Mutant M2 runs the refused one.
    @Test
    void startCheck_staleStepInAQueue_dropsOnlyItself_theSiblingRuns() {
        var toy = new Toy();
        var a = toy.node("A");
        var ended = OwnerLifetime.ownerLifetime();

        ended.end();
        a.handler = (event, tx) -> queueStaleThenFree(toy, ended, event);
        toy.start(a).fsm.dispatch(Ev.GO);

        assertThat(toy.log).containsExactly("A:GO", "A:P");
        assertThat(toy.probe.stale).containsExactly(Ev.X);
    }

    private static void queueStaleThenFree(Toy toy, OwnerLifetime ended, Ev event) {
        if (event == Ev.GO) {
            toy.fsm.dispatch(Option.some(ended), Ev.X);
            toy.fsm.dispatch(Ev.P);
        }
    }

    // --- Q1: a dispatch in a step is queued ---

    /// R3: free `GO` in A; the handler dispatches `X` (A to B on `X`), then transitions to C. The dispatch is queued, so
    /// `X` meets C, not A. Mutant M1 runs `X` at once in A, moves to B, and the handler's own transition loses.
    @Test
    void r3_dispatchBeforeATransition_isQueued_andMeetsTheNewState() {
        var toy = new Toy();
        var a = toy.node("A");
        var b = toy.node("B");
        var c = toy.node("C");

        a.handler = (event, tx) -> dispatchXThenGoToC(toy, c, b, event, tx);
        toy.start(a).fsm.dispatch(Ev.GO);

        assertThat(toy.log).containsExactly("A:GO", "C:X");
        assertThat(toy.fsm.current()).isSameAs(c);
        assertThat(toy.probe.transitions).containsExactly("A->C");
    }

    private static void dispatchXThenGoToC(Toy toy, Node c, Node b, Ev event, TransitionRequest<Node, Ev> tx) {
        if (event == Ev.GO) {
            toy.fsm.dispatch(Ev.X);
            tx.transitionTo(c);
        } else if (event == Ev.X) {
            tx.transitionTo(b);
        }
    }

    /// R3b: free `E` in S; the handler dispatches `P` (S to X on `P`; X's entry dispatches `Q`, X to S2 on `Q`), then
    /// transitions to T. Queued, `P` meets T and nothing else happens. Mutant M1 nests S to X to S2 first.
    @Test
    void r3b_twoHopDispatchBeforeATransition_isQueued_oneHandling() {
        var toy = new Toy();
        var s = toy.node("S");
        var x = toy.node("X");
        var s2 = toy.node("S2");
        var t = toy.node("T");

        s.handler = (event, tx) -> twoHopThenGoToT(toy, x, t, event, tx);
        x.entry = life -> toy.fsm.dispatch(Ev.Q);
        x.handler = (event, tx) -> goOn(event, Ev.Q, s2, tx);
        toy.start(s).fsm.dispatch(Ev.E);

        assertThat(toy.log).containsExactly("S:E", "T:P");
        assertThat(toy.fsm.current()).isSameAs(t);
        assertThat(toy.probe.transitions).containsExactly("S->T");
    }

    private static void twoHopThenGoToT(Toy toy, Node x, Node t, Ev event, TransitionRequest<Node, Ev> tx) {
        if (event == Ev.E) {
            toy.fsm.dispatch(Ev.P);
            tx.transitionTo(t);
        } else if (event == Ev.P) {
            tx.transitionTo(x);
        }
    }

    private static void goOn(Ev event, Ev expected, Node target, TransitionRequest<Node, Ev> tx) {
        if (event == expected) {
            tx.transitionTo(target);
        }
    }

    /// F2: QW's entry hook queues `CR` bound to QW, then `onTransition` submits `QD`. Queued in that order, `CR`
    /// reaches its own entry QW first, then `QD` ends QW. Mutant: a LIFO drain runs `QD` first: QW to Dormant, and `CR`
    /// is refused. (Running a dispatch inline does not catch this row: the hook's `CR` then runs in QW at once too.)
    @Test
    void f2_hookStepThenObserverStep_boundStepReachesItsOwnEntry() {
        var toy = new Toy();
        var idle = toy.node("IDLE");
        var qw = toy.node("QW");
        var dormant = toy.node("DORMANT");

        idle.handler = (event, tx) -> goOn(event, Ev.GO, qw, tx);
        qw.entry = life -> toy.fsm.dispatch(Option.some(life), Ev.CR);
        qw.handler = (event, tx) -> goOn(event, Ev.QD, dormant, tx);
        toy.probe.afterTransition = to -> submitQdInto(toy, to, qw);
        toy.start(idle).fsm.dispatch(Ev.GO);

        assertThat(toy.log).containsExactly("IDLE:GO", "QW:CR", "QW:QD");
        assertThat(toy.probe.stale).isEmpty();
        assertThat(toy.fsm.current()).isSameAs(dormant);
    }

    private static void submitQdInto(Toy toy, Node to, Node qw) {
        if (to == qw) {
            toy.fsm.dispatch(Ev.QD);
        }
    }

    /// F2': the handler submits `QD` BEFORE its own transition into QW, whose hook queues `CR` bound to QW. The queue is
    /// [QD, CR]: `QD` ends QW, so `CR` is refused at its start. Mutant M2 delivers `CR` to Dormant.
    @Test
    void f2Prime_submitBeforeTheTransition_endsTheEntryBeforeItsBoundStepStarts() {
        var toy = new Toy();
        var idle = toy.node("IDLE");
        var qw = toy.node("QW");
        var dormant = toy.node("DORMANT");

        idle.handler = (event, tx) -> submitQdThenGoTo(toy, qw, event, tx);
        qw.entry = life -> toy.fsm.dispatch(Option.some(life), Ev.CR);
        qw.handler = (event, tx) -> goOn(event, Ev.QD, dormant, tx);
        toy.start(idle).fsm.dispatch(Ev.GO);

        assertThat(toy.log).containsExactly("IDLE:GO", "QW:QD");
        assertThat(toy.probe.stale).as("CR was refused at its start").containsExactly(Ev.CR);
        assertThat(toy.fsm.current()).isSameAs(dormant);
    }

    private static void submitQdThenGoTo(Toy toy, Node qw, Ev event, TransitionRequest<Node, Ev> tx) {
        if (event == Ev.GO) {
            toy.fsm.dispatch(Ev.QD);
            tx.transitionTo(qw);
        }
    }

    /// R4: thread 2 wins the CAS; thread 1's `target.onCasLost` dispatches `E`. The `E` is queued after thread 1's step,
    /// so it is delivered after the handler returned (`after-transition`), not nested inside `transitionTo`. The
    /// forwarded free `GO` follows it. Mutant M1 runs `E` inside `onCasLost`.
    @Test
    void r4_dispatchFromOnCasLost_isQueuedAfterTheStep() {
        var toy = new Toy();
        var a = toy.node("A");
        var b = toy.node("B");
        var t = toy.node("T");

        var competed = new AtomicBoolean(false);

        a.handler = (event, tx) -> competeThenGoToT(toy, b, t, competed, event, tx);
        t.casLost = () -> toy.fsm.dispatch(Ev.E);
        toy.start(a).fsm.dispatch(Ev.GO);

        assertThat(toy.log).containsExactly("A:GO", "A:MOVE", "after-transition", "B:E", "B:GO");
        assertThat(toy.probe.casLosses).hasSize(1);
        assertThat(toy.fsm.current()).isSameAs(b);
    }

    private static void competeThenGoToT(Toy toy, Node b, Node t, AtomicBoolean moved, Ev event, TransitionRequest<Node, Ev> tx) {
        if (event == Ev.GO && moved.compareAndSet(false, true)) {
            onOtherThread(() -> toy.fsm.dispatch(Ev.MOVE));
            tx.transitionTo(t);
            toy.log.add("after-transition");
        } else if (event == Ev.MOVE) {
            tx.transitionTo(b);
        }
    }

    /// R4b: a transition action of entry N dispatches bound to N. N ended before the action ran, so the step is refused
    /// at its start and B never sees it. Mutant M2 delivers it to B.
    @Test
    void r4b_transitionActionDispatchBoundToTheLeftEntry_isRefusedAtStart() {
        var toy = new Toy();
        var a = toy.node("A");
        var b = toy.node("B");

        a.handler = (event, tx) -> goToBWithActionBoundToTheLeftEntry(toy, b, event, tx);
        toy.start(a).fsm.dispatch(Ev.GO);

        assertThat(toy.log).containsExactly("A:GO");
        assertThat(toy.probe.stale).containsExactly(Ev.E);
        assertThat(toy.fsm.current()).isSameAs(b);
    }

    private static void goToBWithActionBoundToTheLeftEntry(Toy toy, Node b, Ev event, TransitionRequest<Node, Ev> tx) {
        var life = tx.lifetime();

        tx.transitionTo(b, () -> toy.fsm.dispatch(Option.some(life), Ev.E));
    }

    /// A.1 row for the CAS-loss forward (`TransitionRequest#transitionTo`): thread 2 moves A to B, thread 1's bound step
    /// loses its CAS to a DIFFERENT state, and the forward carries the step's origin: it is refused at start because the
    /// entry it was bound to ended, so B never handles it. (R4 above is the free half: the forward reaches B.) Mutant: the
    /// forward drops the origin (`fsm.dispatch(step.event())`), and B handles `GO`.
    @Test
    void casLossForward_boundStepLosingToAnotherState_carriesItsOriginAndIsRefused() {
        var toy = new Toy();
        var a = toy.node("A");
        var b = toy.node("B");
        var t = toy.node("T");
        var competed = new AtomicBoolean(false);

        a.handler = (event, tx) -> competeThenGoToT(toy, b, t, competed, event, tx);
        toy.start(a);
        toy.fsm.dispatch(Option.some(toy.fsm.entered().lifetime()), Ev.GO);

        assertThat(toy.probe.casLosses).as("thread 1's CAS was lost to B").hasSize(1);
        assertThat(toy.probe.stale).as("the forward bound to A's ended entry was refused").containsExactly(Ev.GO);
        assertThat(toy.log).as("B never handled the forward").containsExactly("A:GO", "A:MOVE", "after-transition");
        assertThat(toy.probe.transitions).containsExactly("A->B");
        assertThat(toy.fsm.current()).isSameAs(b);
    }

    // --- Q3: the entry CAS ---

    /// T1b: thread 2 does S to X to S while thread 1's bound step is in S. The state is the same singleton, the entry is
    /// not: thread 1's CAS loses, and its forward, bound to the entry that ended, is refused at start. Mutant M4 (CAS by
    /// state) lets thread 1 win on entry N+2; mutant M5 (forward with no origin) delivers the forward to S.
    @Test
    void t1b_singletonReenteredByAnotherThread_theEntryCasLoses_andTheBoundForwardIsRefused() {
        var toy = new Toy();
        var s = toy.node("S");
        var x = toy.node("X");
        var t = toy.node("T");
        var once = new AtomicBoolean(false);

        s.handler = (event, tx) -> reenterOnAnotherThreadThenGoToT(toy, x, t, once, event, tx);
        x.handler = (event, tx) -> goOn(event, Ev.BACK, s, tx);
        toy.start(s);
        toy.fsm.dispatch(Option.some(toy.fsm.entered().lifetime()), Ev.GO);

        assertThat(toy.probe.transitions).containsExactly("S->X", "X->S");
        assertThat(toy.probe.casLosses).as("thread 1's CAS was lost").hasSize(1);
        assertThat(toy.probe.stale).as("the forward bound to the ended entry was refused").containsExactly(Ev.GO);
        assertThat(toy.log).containsExactly("S:GO", "S:MOVE_X", "X:BACK");
        assertThat(toy.fsm.current()).isSameAs(s);
    }

    private static void reenterOnAnotherThreadThenGoToT(Toy toy, Node x, Node t, AtomicBoolean once, Ev event,
                                                       TransitionRequest<Node, Ev> tx) {
        if (event == Ev.GO && once.compareAndSet(false, true)) {
            onOtherThread(() -> leaveAndComeBack(toy));
            tx.transitionTo(t);
        } else if (event == Ev.MOVE_X) {
            tx.transitionTo(x);
        }
    }

    private static void leaveAndComeBack(Toy toy) {
        toy.fsm.dispatch(Ev.MOVE_X);
        toy.fsm.dispatch(Ev.BACK);
    }
}
