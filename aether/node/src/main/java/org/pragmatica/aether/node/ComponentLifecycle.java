// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;


/// #4273 (C-4273-STICKY): the lifecycle of one component the node's `start()` starts, so a `stop()` racing that start leaves the
/// component stopped once the start settles, and the stop never waits on the start. It generalizes #644's refused late
/// [PeriodicTasks] arm to every startable component.
///
/// States: NEW -> STARTING -> STARTED, a sticky STOP_REQUESTED, and a terminal STOPPED. The stopper moves NEW or STARTED to STOPPED and
/// runs the component's stop; it moves STARTING to STOP_REQUESTED and returns at once ("the stopper never waits"). The starter claims
/// NEW -> STARTING (a refused claim starts nothing and fails with the refusal), runs the component's start, and its finish step moves
/// STARTING to STARTED, or STOP_REQUESTED to STOPPED and tears the component down ("the starter cleans up"). Each move is one atomic
/// update of the state, so exactly one side runs the component's stop.
///
/// A stop from NEW still runs the component's stop: every component is safe to stop before it starts (#4273's enumeration), and that
/// is the path a node stopped before its start took before this class.
///
/// A start that throws instead of returning is lifted at this boundary: its finish step still runs, so the state never stays
/// STARTING. It ends STARTED and the start fails with the thrown cause (a later stop runs the component's stop, which is safe on a
/// partly started component, as a failed listener bind already was), or STOPPED with the teardown run when a stop came meanwhile. A
/// teardown that throws is lifted the same way, so the start still settles with the refusal. A component's stop that throws in the
/// stopper propagates to the stop sequence, which lifts every step; the state is already STOPPED, so nothing is left to tear down twice.
final class ComponentLifecycle {
    enum State {
        NEW,
        STARTING,
        STARTED,
        STOP_REQUESTED,
        STOPPED
    }

    /// The node's startable components, one lifecycle each (#4273's enumeration). [PeriodicTasks] (#644) and the SWIM detector (terminal
    /// once stopped) keep their own guards. `formationEffects` is every effect of cluster formation resolving (the event-loop
    /// metrics registration, the election kick, the discovery registration, the instance tag, the startup banner), so a stop racing
    /// formation refuses all of them or deregisters after them.
    record NodeComponents(ComponentLifecycle snapshotCollector,
                          ComponentLifecycle workerMetricsAggregator,
                          ComponentLifecycle sliceInvoker,
                          ComponentLifecycle certRenewalScheduler,
                          ComponentLifecycle managementServer,
                          ComponentLifecycle appHttpServer,
                          ComponentLifecycle clusterNode,
                          ComponentLifecycle deploymentWiring,
                          ComponentLifecycle formationEffects) {
        /// Every component not started yet; a start a preceding stop refused fails with `refusal`.
        static NodeComponents nodeComponents(Cause refusal) {
            return new NodeComponents(componentLifecycle(refusal),
                                      componentLifecycle(refusal),
                                      componentLifecycle(refusal),
                                      componentLifecycle(refusal),
                                      componentLifecycle(refusal),
                                      componentLifecycle(refusal),
                                      componentLifecycle(refusal),
                                      componentLifecycle(refusal),
                                      componentLifecycle(refusal));
        }
    }

    private final AtomicReference<State> state = new AtomicReference<>(State.NEW);
    private final Cause refusal;

    private ComponentLifecycle(Cause refusal) {
        this.refusal = refusal;
    }

    /// A component not started yet; `refusal` is the cause a start refused by a preceding stop fails with.
    static ComponentLifecycle componentLifecycle(Cause refusal) {
        return new ComponentLifecycle(refusal);
    }

    /// The starter, for a component whose start is synchronous: the component is starting while `start` runs.
    Promise<Unit> startedNow(Runnable start, Runnable teardown) {
        return startedOnCall(() -> Promise.success(ran(start)), () -> Promise.success(ran(teardown)));
    }

    /// The starter, for a component whose start has issued its side effects when the call returns: the component is starting only
    /// while `start` runs, and the promise it returns (a cluster formation that may never resolve once its peers stop) is passed on.
    Promise<Unit> startedOnCall(Supplier<Promise<Unit>> start, Supplier<Promise<Unit>> teardown) {
        return claimed()
               ? passedOn(called(start), teardown)
               : refusal.<Unit> promise();
    }

    /// The starter, for a component whose start completes when its promise settles (a listener bind): the component is starting until
    /// then, whatever the outcome.
    Promise<Unit> startedOnSettle(Supplier<Promise<Unit>> start, Supplier<Promise<Unit>> teardown) {
        return claimed()
               ? called(start).fold(outcome -> settled(outcome, teardown))
               : refusal.<Unit> promise();
    }

    /// The stopper, for a component whose stop is synchronous.
    Unit stoppedNow(Runnable stop) {
        return switch (stopClaim()) {
            case NEW, STARTED -> ran(stop);
            case STARTING, STOP_REQUESTED, STOPPED -> Unit.unit();
        };
    }

    /// The stopper, for a component whose stop is asynchronous. Returns at once when the component is starting.
    Promise<Unit> stopped(Supplier<Promise<Unit>> stop) {
        return switch (stopClaim()) {
            case NEW, STARTED -> stop.get();
            case STARTING, STOP_REQUESTED, STOPPED -> Promise.unitPromise();
        };
    }

    private boolean claimed() {
        return state.compareAndSet(State.NEW, State.STARTING);
    }

    private Promise<Unit> settled(Result<Unit> outcome, Supplier<Promise<Unit>> teardown) {
        return finished(teardown).flatMap(outcome::async);
    }

    private Promise<Unit> passedOn(Promise<Unit> pending, Supplier<Promise<Unit>> teardown) {
        return finished(teardown).flatMap(() -> pending);
    }

    /// The starter's finish step: a stop that came while the component was starting is carried out here, and the start then fails.
    /// FER: the teardown's own outcome is absorbed into that refusal. Guarantee earned: the start reports the stop that refused it and settles
    /// only after the teardown settled. Not earned: a failed teardown is reported nowhere but the component's own logging (the stop step that
    /// deferred it already succeeded). Mechanism: the refusal is chained on the teardown's settlement (`fold`), whatever its result.
    private Promise<Unit> finished(Supplier<Promise<Unit>> teardown) {
        return switch (state.getAndUpdate(ComponentLifecycle::afterStart)) {
            case STOP_REQUESTED -> called(teardown).fold(_ -> refusal.<Unit> promise());
            case NEW, STARTING, STARTED, STOPPED -> Promise.unitPromise();
        };
    }

    /// A start or teardown that throws, instead of returning its promise, fails that promise with the thrown cause.
    private static Promise<Unit> called(Supplier<Promise<Unit>> action) {
        return Result.lift(action::get).fold(cause -> cause.<Unit> promise(), pending -> pending);
    }

    private State stopClaim() {
        return state.getAndUpdate(ComponentLifecycle::afterStop);
    }

    private static State afterStart(State current) {
        return switch (current) {
            case STARTING -> State.STARTED;
            case STOP_REQUESTED -> State.STOPPED;
            case NEW, STARTED, STOPPED -> current;
        };
    }

    private static State afterStop(State current) {
        return switch (current) {
            case NEW, STARTED -> State.STOPPED;
            case STARTING -> State.STOP_REQUESTED;
            case STOP_REQUESTED, STOPPED -> current;
        };
    }

    private static Unit ran(Runnable action) {
        action.run();

        return Unit.unit();
    }
}
