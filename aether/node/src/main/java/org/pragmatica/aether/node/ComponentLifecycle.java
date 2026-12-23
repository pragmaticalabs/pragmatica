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


/// #4273 (C-4273-STICKY), #4312 (C-LC-R1): the lifecycle of one component the node's `start()` starts, so a `stop()` racing that start
/// leaves the component stopped. It generalizes #644's refused late [PeriodicTasks] arm to every startable component.
///
/// The one invariant: when `stop()` resolves, every component of [NodeComponents] is STOPPED with its teardown settled and that
/// teardown's failure in the [StopReport], or its stop step's failure names it as torn down late and the teardown's eventual outcome is
/// logged once it settles.
/// The enforcer is a type: every stopper returns `settlement`, the outcome of the component's one stop or teardown, whichever side runs
/// it, and the stop step waits for it no longer than its own bound ([NodeStopSequence#settledWithin]). So the stop waits for a teardown,
/// for a bounded time, and never for the start itself without a bound; no lock spans the start and the stop.
///
/// The exception (#4329): the SWIM failure detector has no lifecycle here and may still be STARTING while `stop()` runs. Its `Stopped`
/// state closes the late protocol's transport ([org.pragmatica.aether.node.health.fsm.SwimHealthState.Stopped]), but the stop neither
/// waits for that nor names the detector late, and nothing logs it.
///
/// States: NEW -> STARTING -> STARTED, a sticky STOP_REQUESTED, and a terminal STOPPED. The stopper moves NEW or STARTED to STOPPED and
/// runs the component's stop; it moves STARTING to STOP_REQUESTED and leaves the teardown to the starter. The starter claims
/// NEW -> STARTING (a refused claim starts nothing and fails with the refusal), runs the component's start, and its finish step moves
/// STARTING to STARTED, or STOP_REQUESTED to STOPPED and tears the component down ("the starter cleans up"). Each move is one atomic
/// update of the state, so exactly one side runs the component's stop, and `settlement` is resolved once.
///
/// A stop from NEW still runs the component's stop: every component is safe to stop before it starts (#4273's enumeration), and that
/// is the path a node stopped before its start took before this class.
///
/// A start that throws instead of returning is lifted at this boundary: its finish step still runs, so the state never stays
/// STARTING. It ends STARTED and the start fails with the thrown cause (a later stop runs the component's stop, which is safe on a
/// partly started component, as a failed listener bind already was), or STOPPED with the teardown run when a stop came meanwhile. A
/// stop or teardown that throws is lifted the same way, into a failed `settlement` carrying the throwable ([NodeStopSequence.Threw]).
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
    /// The outcome of the component's one stop or teardown. Never put a timeout on it: a timeout fails the promise it is called on.
    private final Promise<Unit> settlement = Promise.promise();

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

    /// The stopper, for a component whose stop is synchronous; see [#stopped].
    Promise<Unit> stoppedNow(Runnable stop) {
        return stopped(() -> Promise.success(ran(stop)));
    }

    /// The stopper: the outcome of the component's one stop, run here from NEW or STARTED, or run by the start's finish step when the
    /// component is starting. It is pending for as long as that start is, so the caller bounds its wait ([NodeStopSequence#settledWithin]).
    Promise<Unit> stopped(Supplier<Promise<Unit>> stop) {
        return switch (stopClaim()) {
            case NEW, STARTED -> settledBy(stop);
            case STARTING, STOP_REQUESTED, STOPPED -> settlement;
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
    /// FER: the start absorbs the teardown's outcome into that refusal. Guarantee earned: the start reports the stop that refused it, and settles
    /// only after the teardown settled; the outcome itself is not lost. Mechanism: `settlement` carries it to the stopper, whose step reports it.
    private Promise<Unit> finished(Supplier<Promise<Unit>> teardown) {
        return switch (state.getAndUpdate(ComponentLifecycle::afterStart)) {
            case STOP_REQUESTED -> settledBy(teardown).fold(_ -> refusal.<Unit> promise());
            case NEW, STARTING, STARTED, STOPPED -> Promise.unitPromise();
        };
    }

    /// Runs the component's one stop or teardown and resolves `settlement` with its outcome, a throw included.
    private Promise<Unit> settledBy(Supplier<Promise<Unit>> teardown) {
        return Result.lift(NodeStopSequence.Threw::threw, teardown::get)
                     .fold(cause -> cause.<Unit> promise(),
                           pending -> pending)
                     .withResult(settlement::resolve);
    }

    /// A start that throws, instead of returning its promise, fails that promise with the thrown cause.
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
