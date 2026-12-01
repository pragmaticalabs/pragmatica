/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.statemachine;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.utils.OwnerLifetime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;


/// #3846 edit round (#3855 LOW-1): a dispatch made from [`FsmObserver#onStaleStep`] is queued like every other observer
/// callback's dispatch (the [Fsm] class doc), never run nested in the drain ahead of queued siblings. A refused step runs
/// no handler, so the callback runs in a fresh frame that is appended to the queue the refused step was drained from.
/// The enforcer is [Fsm] itself, so every row drives the one public `dispatch`. Mutant: running the callback with no
/// frame open (the pre-fix `observer.onStaleStep` call at the start check) turns the sibling row red.
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class FsmStaleStepQueueTest {
    static final class Obs implements FsmObserver<FsmStepTest.Node, FsmStepTest.Ev> {
        volatile Consumer<FsmStepTest.Node> afterTransition = to -> {};

        volatile Runnable onStale = () -> {};

        @Override
        public void onTransition(FsmTags tags, FsmStepTest.Node from, FsmStepTest.Node to) {
            afterTransition.accept(to);
        }

        @Override
        public void onCasLost(FsmTags tags, FsmStepTest.Node expected, FsmStepTest.Node actual) {}

        @Override
        public void onEventIgnored(FsmTags tags, FsmStepTest.Node state, FsmStepTest.Ev event) {}

        @Override
        public void onStaleStep(FsmTags tags, FsmStepTest.Ev event) {
            onStale.run();
        }
    }

    /// Control: a dispatch from onTransition (inside the step) is queued behind the handler's own queued P.
    @Test
    void dispatchFromOnTransition_behindSiblingP_isQueued() {
        var log = new CopyOnWriteArrayList<String>();
        var obs = new Obs();
        var a = new FsmStepTest.Node("A", log);
        var b = new FsmStepTest.Node("B", log);
        var fsm = Fsm.fsm("stale-queue", a, obs);

        a.handler = (event, tx) -> {
            fsm.dispatch(FsmStepTest.Ev.P);
            tx.transitionTo(b);
        };
        obs.afterTransition = _ -> fsm.dispatch(FsmStepTest.Ev.Q);
        fsm.dispatch(FsmStepTest.Ev.GO);
        assertThat(log).containsExactly("A:GO", "B:P", "B:Q");
    }

    /// The breaking input of the edit round: X is refused (its origin ended), the callback dispatches Q, and the P that
    /// GO queued after X must still run first.
    @Test
    void dispatchFromOnStaleStep_behindSiblingP_isQueued() {
        var log = new CopyOnWriteArrayList<String>();
        var obs = new Obs();
        var a = new FsmStepTest.Node("A", log);
        var fsm = Fsm.fsm("stale-queue", a, obs);
        var ended = OwnerLifetime.ownerLifetime();

        ended.end();
        a.handler = (event, tx) -> {
            if (event == FsmStepTest.Ev.GO) {
                fsm.dispatch(Option.some(ended), FsmStepTest.Ev.X);
                fsm.dispatch(FsmStepTest.Ev.P);
            }
        };
        obs.onStale = () -> fsm.dispatch(FsmStepTest.Ev.Q);
        fsm.dispatch(FsmStepTest.Ev.GO);
        assertThat(log).containsExactly("A:GO", "A:P", "A:Q");
    }

    /// A top-level refused step has no queue it was drained from: the callback's dispatch is queued in its own frame
    /// and runs before the top-level dispatch returns.
    @Test
    void dispatchFromOnStaleStep_topLevelRefusal_runsBeforeDispatchReturns() {
        var log = new CopyOnWriteArrayList<String>();
        var obs = new Obs();
        var a = new FsmStepTest.Node("A", log);
        var fsm = Fsm.fsm("stale-queue", a, obs);
        var ended = OwnerLifetime.ownerLifetime();

        ended.end();
        obs.onStale = () -> fsm.dispatch(FsmStepTest.Ev.Q);
        fsm.dispatch(Option.some(ended), FsmStepTest.Ev.X);
        assertThat(log).containsExactly("A:Q");
    }

    /// The callback's frame is fresh, not the sibling handler's: a [TransitionRequest] GO's handler kept is refused
    /// inside the callback, as it is anywhere after its dispatch returned.
    @Test
    void siblingRequestKeptPastItsDispatch_usedFromOnStaleStep_isRefused() {
        var log = new CopyOnWriteArrayList<String>();
        var obs = new Obs();
        var a = new FsmStepTest.Node("A", log);
        var b = new FsmStepTest.Node("B", log);
        var fsm = Fsm.fsm("stale-queue", a, obs);
        var ended = OwnerLifetime.ownerLifetime();
        var kept = new AtomicReference<TransitionRequest<FsmStepTest.Node, FsmStepTest.Ev>>();

        ended.end();
        a.handler = (event, tx) -> {
            if (event == FsmStepTest.Ev.GO) {
                kept.set(tx);
                fsm.dispatch(Option.some(ended), FsmStepTest.Ev.X);
            }
        };
        obs.onStale = () -> kept.get()
                                .transitionTo(b);
        assertThatThrownBy(() -> fsm.dispatch(FsmStepTest.Ev.GO)).isInstanceOf(IllegalStateException.class);
        assertThat(fsm.frameBreachesForTest()).isEqualTo(1L);
        assertThat(fsm.current()).isSameAs(a);
    }
}
