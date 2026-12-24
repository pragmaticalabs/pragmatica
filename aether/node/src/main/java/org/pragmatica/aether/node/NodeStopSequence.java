// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.aether.node.StopReport.StepFailure;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// The whole of `AetherNode.stop()`, its prologue included, as one ordered list of steps (#1612, #3565, #3923).
///
/// One invariant: once the stop begins, every step runs exactly once, in order, whatever any earlier step returned.
/// A failure never skips a later step; it is logged where it happens and recorded, and the stop's result is a [StopReport]
/// carrying EVERY failure in step order. The stop SUCCEEDS with it once every step settled: a failed step means "stopped, with
/// failures", never "did not stop". So a failed leave of the quorum, a failed HTTP listener stop and a failed shared-resource
/// close are one case, not three. The result fails only when the sequence cannot complete; no step failure, returned or thrown, causes that.
///
/// Each step is a `Supplier`, so no step starts before the previous one has settled, with one exception (#4232): the two HTTP listeners
/// form one stage and stop beside each other ([Steps#stages]); the stage's failures are still reported per step, in step order. The
/// sequence can be tested without assembling a node.
///
/// A step that THROWS is a failure like a returned one: the runner is the enforcer of "a failing step never skips a later one", so it catches
/// the throw, logs it at ERROR under the step's name, records it in the report and runs the next step. This holds for every step, including the
/// ones typed as returning no failure (the storage drain). The FSM2 close dispatches the node deployment FSM's `Shutdown`, which from `Active` can reach
/// `suspendSlices` and the route publisher; it is a step of its own (bounded at its call site, #4232), whose throw is a failure like any step's.
sealed interface NodeStopSequence {
    Logger LOG = LoggerFactory.getLogger(NodeStopSequence.class);

    /// One step of the stop: the label its failure is logged under, and the action.
    record Step(String name, Supplier<Promise<Unit>> action) {
        static Step step(String name, Supplier<Promise<Unit>> action) {
            return new Step(name, action);
        }

        /// A step that returns no failure (the storage drain), as an action of the list. It may still throw; the runner catches that.
        static Step completing(String name, Supplier<Unit> action) {
            return step(name,
                        () -> Promise.success(action.get()));
        }
    }

    /// The steps, in order (the two listeners beside each other). `prologue` cancels the node's periodic work and starts the backup flush;
    /// it is a step so that a throw in it skips nothing (#3923). `leaveQuorum` is the node leaving the quorum (PASSIVE, the leader-deactivation wait, the
    /// router's quiesce); `deploymentWiring` the FSM2 close after it; `nodeComponents` the components' stops and the
    /// backup and sealer flushes (rc5's order, #2688); `streamStorage` closes the logs after those flushes and gives the stream volume up
    /// (#3923); then the deployment deactivation, the listeners, the slice
    /// invoker, `sharedResources` (#903, closed once the slice invoker has stopped), `storage` and the cluster node.
    /// `storage` returns no failure by design (see `AetherNode.shutdownStorage`); a throw from it is still caught by the runner like any step's.
    /// `deploymentWiring` is bounded at its call site (`AetherNode.stopDeploymentWiring`, #4232).
    record Steps(Supplier<Promise<Unit>> prologue,
                 Supplier<Promise<Unit>> leaveQuorum,
                 Supplier<Promise<Unit>> deploymentWiring,
                 Supplier<Promise<Unit>> nodeComponents,
                 Supplier<Promise<Unit>> streamStorage,
                 Supplier<Promise<Unit>> deactivateDeployment,
                 Supplier<Promise<Unit>> managementServer,
                 Supplier<Promise<Unit>> appHttpServer,
                 Supplier<Promise<Unit>> sliceInvoker,
                 Supplier<Promise<Unit>> sharedResources,
                 Supplier<Unit> storage,
                 Supplier<Promise<Unit>> clusterNode) {
        static Steps steps(Supplier<Promise<Unit>> prologue,
                           Supplier<Promise<Unit>> leaveQuorum,
                           Supplier<Promise<Unit>> deploymentWiring,
                           Supplier<Promise<Unit>> nodeComponents,
                           Supplier<Promise<Unit>> streamStorage,
                           Supplier<Promise<Unit>> deactivateDeployment,
                           Supplier<Promise<Unit>> managementServer,
                           Supplier<Promise<Unit>> appHttpServer,
                           Supplier<Promise<Unit>> sliceInvoker,
                           Supplier<Promise<Unit>> sharedResources,
                           Supplier<Unit> storage,
                           Supplier<Promise<Unit>> clusterNode) {
            return new Steps(prologue,
                             leaveQuorum,
                             deploymentWiring,
                             nodeComponents,
                             streamStorage,
                             deactivateDeployment,
                             managementServer,
                             appHttpServer,
                             sliceInvoker,
                             sharedResources,
                             storage,
                             clusterNode);
        }

        /// The one ordering of the stop, as stages: the steps of a stage start together and the next stage starts when every step of
        /// this one has settled. Every stage is one step but the HTTP listeners (#4232, C-4232-1.am2): the management server and the app
        /// HTTP server stop beside each other, because they share nothing (each closes only its own channels and ports; both BORROW the cluster server's Netty groups, which neither stop shuts).
        List<List<Step>> stages() {
            return List.of(List.of(Step.step("Stop prologue", prologue)),
                           List.of(Step.step("Leave quorum", leaveQuorum)),
                           List.of(Step.step("Deployment wiring", deploymentWiring)),
                           List.of(Step.step("Node components", nodeComponents)),
                           List.of(Step.step("Stream storage", streamStorage)),
                           List.of(Step.step("Deployment deactivation", deactivateDeployment)),
                           List.of(Step.step("Management server", managementServer),
                                   Step.step("App HTTP server", appHttpServer)),
                           List.of(Step.step("Slice invoker", sliceInvoker)),
                           List.of(Step.step("Shared resource scope", sharedResources)),
                           List.of(Step.completing("Storage", storage)),
                           List.of(Step.step("Cluster node", clusterNode)));
        }
    }

    /// Runs every stage in order and resolves with the report of what failed: [StopReport#clean] when nothing did,
    /// otherwise every failure, in step order. It never fails for a step's failure, returned or thrown.
    static Promise<StopReport> run(Steps steps) {
        return runFrom(steps.stages(), List.of()).map(StopReport::of);
    }

    /// Runs `remaining` stage by stage, carrying the failures so far. The next stage starts when every step of this one has settled,
    /// whether it succeeded or failed: this is where a failure stops being able to skip anything.
    private static Promise<List<StepFailure>> runFrom(List<List<Step>> remaining, List<StepFailure> failures) {
        return remaining.isEmpty()
               ? Promise.success(failures)
               : settle(remaining.getFirst(),
                        remaining.subList(1, remaining.size()),
                        failures);
    }

    /// Starts every step of the stage, then waits for all of them. `allOf` resolves with every outcome and has no failure of its own, so
    /// a failed step cannot skip the stages behind it.
    private static Promise<List<StepFailure>> settle(List<Step> stage,
                                                     List<List<Step>> rest,
                                                     List<StepFailure> failures) {
        return Promise.allOf(stage.stream().map(NodeStopSequence::invoked).toList()).flatMap(results -> runFrom(rest,
                                                                                                                withOutcomesOf(stage,
                                                                                                                               results,
                                                                                                                               failures)));
    }

    /// The step's promise, or the failure of a step that threw instead of returning one: this is where a throw stops being able to skip anything.
    private static Promise<Unit> invoked(Step step) {
        return called(step.action());
    }

    /// The promise `action` returns, or the failure of an action that threw instead of returning one.
    static Promise<Unit> called(Supplier<Promise<Unit>> action) {
        return Result.lift(Threw::threw, action::get).fold(Cause::promise, promise -> promise);
    }

    /// Runs every call, in order, whatever an earlier one threw, and returns the first failure. The later ones are only logged, under `name`.
    static Result<Unit> inOrder(String name, List<Runnable> calls) {
        var results = calls.stream().map(NodeStopSequence::called).toList();

        results.stream()
               .filter(Result::isFailure)
               .skip(1)
               .forEach(result -> result.onFailure(cause -> logged(name, cause)));

        return Result.firstFailureOf(results).mapToUnit();
    }

    /// [#inOrder] over `closers`, then `release`, which runs whatever they did: also after a `VirtualMachineError`, which
    /// `Result.lift` rethrows. So whatever `release` gives up is not kept by a failed close (#3923).
    static Result<Unit> closeThenRelease(String name, List<Runnable> closers, Runnable release) {
        try {
            return inOrder(name, closers);
        } finally {
            release.run();
        }
    }

    private static Result<Unit> called(Runnable call) {
        return Result.lift(Threw::threw, call::run);
    }

    /// `failures` plus the failures of a settled stage's steps, logged, in step order.
    private static List<StepFailure> withOutcomesOf(List<Step> stage,
                                                    List<Result<Unit>> results,
                                                    List<StepFailure> failures) {
        return stage.isEmpty()
               ? failures
               : withOutcomesOf(stage.subList(1, stage.size()),
                                results.subList(1, results.size()),
                                withOutcomeOf(stage.getFirst().name(),
                                              results.getFirst(),
                                              failures));
    }

    /// `failures` plus the failure of a settled step, logged; `failures` itself when it succeeded.
    private static List<StepFailure> withOutcomeOf(String name, Result<Unit> result, List<StepFailure> failures) {
        return result.fold(cause -> appended(failures, logged(name, cause)), _ -> failures);
    }

    private static List<StepFailure> appended(List<StepFailure> failures, StepFailure failure) {
        return Stream.concat(failures.stream(),
                             Stream.of(failure))
                     .toList();
    }

    /// One failure of the step, one line of the log for each cause in it: a step of several components fails with all of theirs together.
    private static StepFailure logged(String name, Cause cause) {
        cause.stream().forEach(each -> logEach(name, each));

        return StepFailure.stepFailure(name, cause);
    }

    @Contract
    private static void logEach(String name, Cause cause) {
        thrownIn(cause).onPresent(thrown -> LOG.error("{} threw; continuing node shutdown: {}",
                                                      name,
                                                      cause.message(),
                                                      thrown))
                .onEmpty(() -> LOG.warn("{} did not stop cleanly; continuing node shutdown: {}",
                                        name,
                                        cause.message()));
    }

    /// Logs a failure no report carries: `what` happened and the cause, with the stack trace when it is a throw.
    @Contract
    static void logUnreported(String what, Cause cause) {
        thrownIn(cause).onPresent(thrown -> LOG.warn("{}: {}",
                                                     what,
                                                     cause.message(),
                                                     thrown))
                .onEmpty(() -> LOG.warn("{}: {}",
                                        what,
                                        cause.message()));
    }

    /// The throwable behind `cause`: its own when it is a [Threw], or that of the cause it wraps.
    private static Option<Throwable> thrownIn(Cause cause) {
        return cause instanceof Threw threw
               ? Option.some(threw.thrown())
               : cause.source()
                      .flatMap(NodeStopSequence::thrownIn);
    }

    /// C-LC-R1: `stop`, the stop of `component`, waited for no longer than `bound`. Inside the bound the outcome is the stop's own, a
    /// failure under the component's name ([StopFailed]). Past it the wait fails with [TornDownLate], which the step's failure carries into
    /// the report, and the stop's outcome is logged when it settles.
    ///
    /// The wait is a promise of its own, because a timeout fails the promise it is called on: `stop` keeps its outcome, and is asked for it
    /// once the wait ended, so an outcome that lands together with the bound is returned or logged, never lost.
    static Promise<Unit> settledWithin(String component, TimeSpan bound, Promise<Unit> stop) {
        return stop.fold(Result::async)
                   .timeout(bound)
                   .fold(_ -> outcomeOrLate(component, bound, stop));
    }

    private static Promise<Unit> outcomeOrLate(String component, TimeSpan bound, Promise<Unit> stop) {
        return stop.isResolved()
               ? stop.mapError(cause -> StopFailed.stopFailed(component, cause))
               : late(component, bound, stop);
    }

    private static Promise<Unit> late(String component, TimeSpan bound, Promise<Unit> stop) {
        stop.onFailure(cause -> logUnreported(component + " was torn down late, and its teardown failed", cause))
            .onSuccess(_ -> LOG.info("{} was torn down late, cleanly", component));

        return TornDownLate.tornDownLate(component, bound).promise();
    }

    /// Waits for every one of `stops`. One failure is returned as it is, so its report and log line are the ones of a step of its own;
    /// several are returned together, each naming itself.
    static Promise<Unit> allSettled(List<Promise<Unit>> stops) {
        return Promise.allOf(stops).flatMap(results -> joined(results).async());
    }

    private static Result<Unit> joined(List<Result<Unit>> results) {
        var failed = results.stream().filter(Result::isFailure).toList();

        return failed.size() == 1
               ? failed.getFirst()
               : Result.allOf(failed).mapToUnit();
    }

    /// A component whose stop had not settled when its step's bound ended: it is torn down after the stop resolved.
    record TornDownLate(String component, TimeSpan bound, String message) implements Cause {
        static final Fn2<TornDownLate, String, TimeSpan> FACTORY = Causes.forTwoValues("%s is torn down late: its stop had not settled within %s, its outcome is logged when it does",
                                                                                       TornDownLate::new);

        static TornDownLate tornDownLate(String component, TimeSpan bound) {
            return FACTORY.apply(component, bound);
        }
    }

    /// A component whose stop or teardown failed inside its step's bound, returned or thrown. The message carries the origin's text: it is read in
    /// the node's log and the stop report. The client text is the origin's ([Cause.Wrapped]), so a throwable's text stays hidden there.
    record StopFailed(String component, Cause origin, String message) implements Cause.Wrapped {
        static StopFailed stopFailed(String component, Cause origin) {
            return new StopFailed(component, origin, component + " did not stop cleanly: " + origin.message());
        }
    }

    /// The failure of a step that threw instead of returning a promise.
    record Threw(Throwable thrown, String message) implements Cause.HoldsThrowable {
        static Threw threw(Throwable thrown) {
            return new Threw(thrown, thrown.toString());
        }
    }

    record unused() implements NodeStopSequence {}
}
