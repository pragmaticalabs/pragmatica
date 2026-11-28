/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.statemachine;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #3846 R3j, a head-behaviour pin (memo r6.4 keeps "the same as the head"; proposal §6): inside `tx.handle(action)` the
/// action requests a transition. The inner `transitionTo` wins its CAS, so the state is B; then exactly one handled
/// record is made, against state A (the state the request was built for) and the event; no CAS loss, no forward.
/// Mutants (each must go RED): (a) `recordHandled` dropped at the end of `TransitionRequest#handle`, or (b) the state
/// re-read there (`fsm.recordHandled(fsm.current(), event)`), which would record B.
class TransitionRequestHandleRowTest {
    enum Ev { GO }

    static final class Toy {
        final List<String> log = new CopyOnWriteArrayList<>();
        final FsmTestHarness<St, Ev> harness;
        final St a = new St(this, "A");
        final St b = new St(this, "B");

        Toy() {
            harness = FsmTestHarness.harness("handle-row", a);
        }
    }

    record St(Toy toy, String name) implements FsmState<St, Ev> {
        @Override
        public void handle(Ev event, TransitionRequest<St, Ev> tx) {
            toy.log.add(name + ":" + event);
            if (name.equals("A")) {
                tx.handle(() -> tx.transitionTo(toy.b));
            }
        }

        @Override
        public String toString() {
            return name;
        }
    }

    @Test
    void handleWhoseActionTransitions_recordsOneHandledAgainstTheOldState_noCasLossNoForward() {
        var toy = new Toy();

        toy.harness.dispatch(Ev.GO);

        assertThat(toy.harness.state()).as("the inner transitionTo won its CAS").isSameAs(toy.b);
        assertThat(toy.harness.handled()).as("exactly one handled record, against A and the event")
                                         .containsExactly(new FsmTestHarness.Handled<>(toy.a, Ev.GO));
        assertThat(toy.harness.casLosses()).as("no CAS loss").isEmpty();
        assertThat(toy.log).as("no forward: B never handled the event").containsExactly("A:GO");
        assertThat(toy.harness.transitions()).containsExactly(new FsmTestHarness.Transition<>(toy.a, toy.b));
    }
}
