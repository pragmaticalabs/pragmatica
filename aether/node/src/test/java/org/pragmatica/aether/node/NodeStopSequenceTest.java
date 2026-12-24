// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.testlogging.LogCapture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #3565 (generalising #1612): once a node's stop begins, every step runs exactly once, in order, whatever any
/// earlier step returned, and the stop SUCCEEDS with a report carrying every failure, in step order. Before, a failed `leaveQuorum` (and, before
/// #1612, a failed HTTP listener stop) ended the `flatMap` chain, so the FSM2 close, the components' stops, the
/// listeners and the cluster node never ran.
class NodeStopSequenceTest {
    private static final String LOGGER_NAME = NodeStopSequence.class.getName();
    private static final Cause STOP_TIMED_OUT = Causes.cause("listener termination timed out");
    private static final Cause QUORUM_NOT_LEFT = Causes.cause("leader deactivation not delivered");
    private static final Cause LATER_FAILURE = Causes.cause("later step failed too");
    private static final RuntimeException BOOM = new IllegalStateException("suspendSlices failed");
    private static final String STEP_THREW = BOOM.toString();
    private static final List<String> EVERY_STEP = List.of("prologue",
                                                           "leaveQuorum",
                                                           "deploymentWiring",
                                                           "nodeComponents",
                                                           "streamStorage",
                                                           "deactivate",
                                                           "management",
                                                           "appHttp",
                                                           "sliceInvoker",
                                                           "sharedResources",
                                                           "storage",
                                                           "clusterNode");

    private final List<String> ran = new CopyOnWriteArrayList<>();
    private LogCapture capture;

    @BeforeEach
    void captureLog() {
        capture = LogCapture.capture(LOGGER_NAME, Level.TRACE, false);
    }

    @AfterEach
    void releaseLog() {
        capture.close();
    }

    @Test
    void run_everyStepSucceeds_runsEachOnceInOrder_andSucceeds() {
        var outcome = NodeStopSequence.run(steps(Map.of())).await();

        assertThat(outcome.isSuccess()).isTrue();
        assertThat(reportOf(outcome).isClean()).isTrue();
        assertThat(ran).containsExactlyElementsOf(EVERY_STEP);
        assertThat(capture.messages()).isEmpty();
    }

    /// The ticket: the head of the chain failing used to skip the FSM2 close, the components, the listeners and the cluster node.
    @Test
    void run_leaveQuorumFails_runsEveryLaterStepInOrder_andReportsTheFailure() {
        var outcome = NodeStopSequence.run(steps(Map.of("leaveQuorum", QUORUM_NOT_LEFT))).await();

        assertThat(ran).containsExactlyElementsOf(EVERY_STEP);
        assertThat(failuresOf(outcome)).containsExactly("Leave quorum: " + QUORUM_NOT_LEFT.message());
        assertThat(capture.messages()).containsExactly("Leave quorum did not stop cleanly; continuing node shutdown: " + QUORUM_NOT_LEFT.message());
    }

    /// Whichever step fails, no other step is skipped or repeated, and the failure is the stop's outcome.
    @Test
    void run_anyOneStepFails_everyStepStillRunsExactlyOnce_andTheStopCompletesWithThatFailure() {
        for (var failing : EVERY_STEP) {
            ran.clear();

            var outcome = NodeStopSequence.run(steps(Map.of(failing, STOP_TIMED_OUT)))
                                          .await();

            // storage cannot fail (Supplier<Unit>): its failure entry is never consulted
            var infallible = failing.equals("storage");

            assertThat(ran).as("steps run with %s failing", failing).containsExactlyElementsOf(EVERY_STEP);
            assertThat(outcome.isSuccess()).as("the stop completed with %s failing", failing).isTrue();
            assertThat(reportOf(outcome).isClean()).as("report with %s failing", failing).isEqualTo(infallible);
        }
    }

    @Test
    void run_aMiddleStepFails_theStepsAfterItRun_andTheReportCarriesTheFailure() {
        var outcome = NodeStopSequence.run(steps(Map.of("nodeComponents", STOP_TIMED_OUT))).await();

        assertThat(ran.subList(ran.indexOf("nodeComponents") + 1, ran.size())).containsExactly("streamStorage",
                                                                                                "deactivate",
                                                                                                "management",
                                                                                                "appHttp",
                                                                                                "sliceInvoker",
                                                                                                "sharedResources",
                                                                                                "storage",
                                                                                                "clusterNode");
        assertThat(failuresOf(outcome)).containsExactly("Node components: " + STOP_TIMED_OUT.message());
    }

    /// #1612: a listener that fails to stop is logged, does not skip what follows, and (since #3565) is in the stop's report, which still SUCCEEDS: the node is stopped.
    @Test
    void run_managementServerStopFails_runsEveryLaterStep_logsTheFailure_andReportsIt() {
        var outcome = NodeStopSequence.run(steps(Map.of("management", STOP_TIMED_OUT))).await();

        assertThat(ran).containsExactlyElementsOf(EVERY_STEP);
        assertThat(outcome.isSuccess()).isTrue();
        assertThat(failuresOf(outcome)).containsExactly("Management server: " + STOP_TIMED_OUT.message());
        assertThat(capture.entries()).anyMatch(entry -> entry.level() == Level.WARN
                                                       && entry.message()
                                                               .equals("Management server did not stop cleanly; continuing node shutdown: "
                                                                       + STOP_TIMED_OUT.message()));
    }

    @Test
    void run_appHttpServerStopFails_runsEveryLaterStep_andLogsTheFailure() {
        var outcome = NodeStopSequence.run(steps(Map.of("appHttp", STOP_TIMED_OUT))).await();

        assertThat(failuresOf(outcome)).containsExactly("App HTTP server: " + STOP_TIMED_OUT.message());
        assertThat(ran).containsExactlyElementsOf(EVERY_STEP);
        assertThat(capture.messages()).anyMatch(message -> message.startsWith("App HTTP server did not stop cleanly"));
    }

    /// #903: the shared resource scope closes after the slice invoker and before storage and the cluster node, and
    /// its failure does not skip them.
    @Test
    void run_sharedResourceCloseFails_runsEveryLaterStep_andLogsTheFailure() {
        var outcome = NodeStopSequence.run(steps(Map.of("sharedResources", STOP_TIMED_OUT))).await();

        assertThat(failuresOf(outcome)).containsExactly("Shared resource scope: " + STOP_TIMED_OUT.message());
        assertThat(ran).containsExactlyElementsOf(EVERY_STEP);
        assertThat(capture.messages()).anyMatch(message -> message.startsWith("Shared resource scope did not stop cleanly"));
    }

    @Test
    void run_clusterNodeStopFails_reportsTheFailure() {
        assertThat(failuresOf(NodeStopSequence.run(steps(Map.of("clusterNode", STOP_TIMED_OUT))).await())).containsExactly("Cluster node: " + STOP_TIMED_OUT.message());
    }

    /// The report carries EVERY failure, in step order (not only the first), and each is logged.
    @Test
    void run_severalStepsFail_theReportCarriesEveryFailureInStepOrder_andEveryFailureIsLogged() {
        var outcome = NodeStopSequence.run(steps(Map.of("leaveQuorum", QUORUM_NOT_LEFT, "clusterNode", LATER_FAILURE))).await();

        assertThat(ran).containsExactlyElementsOf(EVERY_STEP);
        assertThat(outcome.isSuccess()).isTrue();
        assertThat(failuresOf(outcome)).containsExactly("Leave quorum: " + QUORUM_NOT_LEFT.message(),
                                                        "Cluster node: " + LATER_FAILURE.message());
        assertThat(capture.messages()).containsExactly("Leave quorum did not stop cleanly; continuing node shutdown: " + QUORUM_NOT_LEFT.message(),
                                                       "Cluster node did not stop cleanly; continuing node shutdown: " + LATER_FAILURE.message());
    }

    /// Finding 6 of the #3776 review: the FSM2 close dispatches the node deployment FSM's `Shutdown`, which from `Active` can reach `suspendSlices` and the route
    /// publisher. A throw there used to end the run at step 2, so the components' stops, the schema orchestrator, the listeners and the cluster node never ran.
    @Test
    void run_theFsm2CloseThrows_everyLaterStepStillRuns_isLoggedAtErrorUnderItsName_andReported() {
        var outcome = NodeStopSequence.run(stepsWhereThrows("deploymentWiring")).await();

        assertThat(ran).containsExactlyElementsOf(EVERY_STEP);
        assertThat(outcome.isSuccess()).as("the stop completed: the node is stopped").isTrue();
        assertThat(failuresOf(outcome)).containsExactly("Deployment wiring: " + STEP_THREW);
        assertThat(capture.entries()).containsExactly(new LogCapture.Entry(Level.ERROR,
                                                                          "Deployment wiring threw; continuing node shutdown: " + STEP_THREW));
    }

    /// The invariant is the runner's, so it holds for every step, whatever its type: a throw from any one of them skips nothing and repeats nothing.
    @Test
    void run_anyOneStepThrows_everyStepStillRunsExactlyOnce_andTheReportCarriesThatStepOnly() {
        for (var thrower : EVERY_STEP) {
            ran.clear();

            var outcome = NodeStopSequence.run(stepsWhereThrows(thrower)).await();

            assertThat(ran).as("steps run with %s throwing", thrower).containsExactlyElementsOf(EVERY_STEP);
            assertThat(outcome.isSuccess()).as("the stop completed with %s throwing", thrower).isTrue();
            assertThat(failuresOf(outcome)).as("report with %s throwing", thrower).hasSize(1).allMatch(failure -> failure.endsWith(STEP_THREW));
        }
    }

    /// No step starts before the previous one has settled, a failed one included.
    @Test
    void run_aStepSettlesLater_theNextOneWaitsForIt_thenTheRestRun() {
        var quorum = Promise.<Unit> promise();
        var steps = NodeStopSequence.Steps.steps(record("prologue", Promise.unitPromise()),
                                                 record("leaveQuorum", quorum),
                                                 record("deploymentWiring", Promise.unitPromise()),
                                                 record("nodeComponents", Promise.unitPromise()),
                                                 record("streamStorage", Promise.unitPromise()),
                                                 record("deactivate", Promise.unitPromise()),
                                                 record("management", Promise.unitPromise()),
                                                 record("appHttp", Promise.unitPromise()),
                                                 record("sliceInvoker", Promise.unitPromise()),
                                                 record("sharedResources", Promise.unitPromise()),
                                                 storage("storage"),
                                                 record("clusterNode", Promise.unitPromise()));
        var stop = NodeStopSequence.run(steps);

        assertThat(ran).containsExactly("prologue", "leaveQuorum");

        quorum.fail(QUORUM_NOT_LEFT);

        assertThat(ran).containsExactlyElementsOf(EVERY_STEP);
        assertThat(failuresOf(stop.await())).containsExactly("Leave quorum: " + QUORUM_NOT_LEFT.message());
    }

    /// #4232 (C-4232-1.am2): the two HTTP listeners stop beside each other, so a slow management stop does not delay the app stop; the step after
    /// them waits for BOTH, and each failure is still reported under its own step, in step order, whichever settled first.
    @Test
    void run_theTwoListeners_startTogether_theNextStepWaitsForBoth_andBothFailuresAreReportedInStepOrder() {
        var management = Promise.<Unit> promise();
        var appHttp = Promise.<Unit> promise();
        var steps = NodeStopSequence.Steps.steps(record("prologue", Promise.unitPromise()),
                                                 record("leaveQuorum", Promise.unitPromise()),
                                                 record("deploymentWiring", Promise.unitPromise()),
                                                 record("nodeComponents", Promise.unitPromise()),
                                                 record("streamStorage", Promise.unitPromise()),
                                                 record("deactivate", Promise.unitPromise()),
                                                 record("management", management),
                                                 record("appHttp", appHttp),
                                                 record("sliceInvoker", Promise.unitPromise()),
                                                 record("sharedResources", Promise.unitPromise()),
                                                 storage("storage"),
                                                 record("clusterNode", Promise.unitPromise()));
        var stop = NodeStopSequence.run(steps);

        assertThat(ran).as("the app listener's stop started while the management one is still stopping")
                       .containsExactly("prologue", "leaveQuorum", "deploymentWiring", "nodeComponents", "streamStorage", "deactivate", "management", "appHttp");

        appHttp.fail(STOP_TIMED_OUT);

        assertThat(ran).as("the step after the listeners waits for the slower one").doesNotContain("sliceInvoker");

        management.fail(QUORUM_NOT_LEFT);

        assertThat(ran).containsExactlyElementsOf(EVERY_STEP);
        assertThat(failuresOf(stop.await())).containsExactly("Management server: " + QUORUM_NOT_LEFT.message(),
                                                             "App HTTP server: " + STOP_TIMED_OUT.message());
    }

    /// #3923: a throw in one call skips neither the calls after it nor the report of the first failure; the later failure is logged.
    @Test
    void inOrder_everyCallRuns_theFirstFailureIsReturned_andTheLaterOneIsLogged() {
        var later = new IllegalStateException("second call failed");
        var outcome = NodeStopSequence.inOrder("Some step", List.of(() -> thrown("first", BOOM), () -> ran.add("second"), () -> thrown("third", later)));

        assertThat(ran).containsExactly("first", "second", "third");
        assertThat(outcome.fold(Cause::message, _ -> "succeeded")).isEqualTo(BOOM.toString());
        assertThat(capture.messages()).as("the later failure").anyMatch(line -> line.contains("Some step") && line.contains(later.toString()));
    }

    @Test
    void closeThenRelease_aCloserThrows_theOthersCloseAndTheReleaseRunsLast() {
        var outcome = NodeStopSequence.closeThenRelease("Some step",
                                                        List.of(() -> thrown("first", BOOM), () -> ran.add("second")),
                                                        () -> ran.add("release"));

        assertThat(ran).containsExactly("first", "second", "release");
        assertThat(outcome.isFailure()).isTrue();
    }

    /// `Result.lift` rethrows a `VirtualMachineError`, so only a `finally` reaches the release here.
    @Test
    void closeThenRelease_aCloserRunsOutOfStack_theReleaseStillRuns() {
        assertThatThrownBy(() -> NodeStopSequence.closeThenRelease("Some step",
                                                                   List.of(() -> thrown("first", new StackOverflowError())),
                                                                   () -> ran.add("release"))).isInstanceOf(StackOverflowError.class);
        assertThat(ran).containsExactly("first", "release");
    }

    private <E extends Throwable> void thrown(String call, E failure) throws E {
        ran.add(call);

        throw failure;
    }

    /// Several components of one step fail, one returning and one throwing: the report names each, and the throw's stack trace is in the log.
    @Test
    void run_severalComponentsOfAStepFail_theReportNamesEach_andTheThrowKeepsItsStackTraceInTheLog() {
        var outcome = NodeStopSequence.run(stepsWithComponents(() -> NodeStopSequence.allSettled(List.of(componentStop("snapshot collector", STOP_TIMED_OUT),
                                                                                                         componentStop("slice invoker",
                                                                                                                       NodeStopSequence.Threw.threw(BOOM))))))
                                      .await();

        assertThat(failuresOf(outcome)).singleElement()
                                       .satisfies(failure -> assertThat(failure).startsWith("Node components: ")
                                                                                .contains("snapshot collector did not stop cleanly: " + STOP_TIMED_OUT.message())
                                                                                .contains("slice invoker did not stop cleanly: " + STEP_THREW));
        assertThat(capture.events()).filteredOn(event -> event.getThrown() == BOOM)
                                    .as("the throw is logged once with its stack trace, under its component")
                                    .singleElement()
                                    .satisfies(event -> assertThat(event.getMessage().getFormattedMessage()).contains("slice invoker"));
    }

    /// One component of a step throws: named in the report, its stack trace in the log, as with several.
    @Test
    void run_oneComponentOfAStepThrows_theReportNamesIt_andTheThrowKeepsItsStackTraceInTheLog() {
        var outcome = NodeStopSequence.run(stepsWithComponents(() -> componentStop("formation effects", NodeStopSequence.Threw.threw(BOOM))))
                                      .await();

        assertThat(failuresOf(outcome)).containsExactly("Node components: formation effects did not stop cleanly: " + STEP_THREW);
        assertThat(capture.events()).singleElement()
                                    .satisfies(event -> assertThat(event.getThrown()).isSameAs(BOOM));
    }

    /// A teardown that throws after its step's bound ended is no longer in the report, so the log is its only record: the stack trace is there.
    @Test
    void settledWithin_aLateTeardownThatThrew_keepsItsStackTraceInTheLog() {
        var teardown = Promise.<Unit> promise();
        var waited = NodeStopSequence.settledWithin("slice invoker", timeSpan(50).millis(), teardown).await();

        assertThat(waited.isFailure()).as("control: the wait was cut").isTrue();
        teardown.fail(NodeStopSequence.Threw.threw(BOOM));

        await().atMost(Duration.ofSeconds(10))
               .untilAsserted(() -> assertThat(capture.events()).anySatisfy(event -> assertThat(event.getThrown()).isSameAs(BOOM)));
    }

    private static Promise<Unit> componentStop(String component, Cause failure) {
        return NodeStopSequence.settledWithin(component, timeSpan(5).seconds(), failure.promise());
    }

    private NodeStopSequence.Steps stepsWithComponents(Supplier<Promise<Unit>> nodeComponents) {
        return NodeStopSequence.Steps.steps(record("prologue", Promise.unitPromise()),
                                            record("leaveQuorum", Promise.unitPromise()),
                                            record("deploymentWiring", Promise.unitPromise()),
                                            nodeComponents,
                                            record("streamStorage", Promise.unitPromise()),
                                            record("deactivate", Promise.unitPromise()),
                                            record("management", Promise.unitPromise()),
                                            record("appHttp", Promise.unitPromise()),
                                            record("sliceInvoker", Promise.unitPromise()),
                                            record("sharedResources", Promise.unitPromise()),
                                            storage("storage"),
                                            record("clusterNode", Promise.unitPromise()));
    }

    /// The report of a stop that must have succeeded (a failed stop fails the calling assertion).
    private static StopReport reportOf(Result<StopReport> outcome) {
        return outcome.fold(cause -> fail("the stop must succeed with a report, failed: " + cause.message()),
                            report -> report);
    }

    /// The report's failures as `step: message`, in step order.
    private static List<String> failuresOf(Result<StopReport> outcome) {
        return reportOf(outcome).failures()
                                .stream()
                                .map(StopReport.StepFailure::describe)
                                .toList();
    }

    private NodeStopSequence.Steps steps(Map<String, Cause> failing) {
        return NodeStopSequence.Steps.steps(record("prologue", outcome(failing, "prologue")),
                                            record("leaveQuorum", outcome(failing, "leaveQuorum")),
                                            record("deploymentWiring", outcome(failing, "deploymentWiring")),
                                            record("nodeComponents", outcome(failing, "nodeComponents")),
                                            record("streamStorage", outcome(failing, "streamStorage")),
                                            record("deactivate", outcome(failing, "deactivate")),
                                            record("management", outcome(failing, "management")),
                                            record("appHttp", outcome(failing, "appHttp")),
                                            record("sliceInvoker", outcome(failing, "sliceInvoker")),
                                            record("sharedResources", outcome(failing, "sharedResources")),
                                            storage("storage"),
                                            record("clusterNode", outcome(failing, "clusterNode")));
    }

    /// The steps of the list, each recording that it ran, with the one named `thrower` throwing instead of returning.
    private NodeStopSequence.Steps stepsWhereThrows(String thrower) {
        return NodeStopSequence.Steps.steps(() -> promiseStep("prologue", thrower),
                                            () -> promiseStep("leaveQuorum", thrower),
                                            () -> promiseStep("deploymentWiring", thrower),
                                            () -> promiseStep("nodeComponents", thrower),
                                            () -> promiseStep("streamStorage", thrower),
                                            () -> promiseStep("deactivate", thrower),
                                            () -> promiseStep("management", thrower),
                                            () -> promiseStep("appHttp", thrower),
                                            () -> promiseStep("sliceInvoker", thrower),
                                            () -> promiseStep("sharedResources", thrower),
                                            () -> unitStep("storage", thrower),
                                            () -> promiseStep("clusterNode", thrower));
    }

    private Promise<Unit> promiseStep(String step, String thrower) {
        unitStep(step, thrower);

        return Promise.unitPromise();
    }

    private Unit unitStep(String step, String thrower) {
        ran.add(step);

        if (step.equals(thrower)) {
            throw BOOM;
        }

        return Unit.unit();
    }

    private static Promise<Unit> outcome(Map<String, Cause> failing, String step) {
        return failing.containsKey(step)
               ? failing.get(step).promise()
               : Promise.unitPromise();
    }

    private Supplier<Promise<Unit>> record(String step, Promise<Unit> outcome) {
        return () -> {
            ran.add(step);
            return outcome;
        };
    }

    private Supplier<Unit> storage(String step) {
        return () -> {
            ran.add(step);
            return Unit.unit();
        };
    }
}
