// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.StopReport;
import org.pragmatica.aether.node.StopReport.StepFailure;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.testlogging.LogCapture;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;
import static org.assertj.core.api.Assertions.assertThat;

/// #3173/#3174 part B. A node whose stop does not resolve inside the per-node bound is still running with its QUIC port bound.
/// The cluster stop must not report success then (the next cluster's bind fails), and a self-exiting node must not be
/// reported as exited before its stop has resolved. The stops here are fakes the test resolves, or never resolves, itself.
class EmberClusterStopBoundTest {
    /// A plain wait that outlasts [#TEST_NODE_BOUND].
    private static final TimeSpan PAST_THE_BOUND = TimeSpan.timeSpan(3).seconds();
    /// The ceiling of an await that ends as soon as the stop settles: it costs nothing when the bound fires on time, and a bound that
    /// fires late on a loaded host is still read as the bound's own failure, not as this await's.
    private static final TimeSpan SETTLED_BY = TimeSpan.timeSpan(15).seconds();
    private static final TimeSpan BRIEFLY = TimeSpan.timeSpan(300).millis();
    private static final int PORT = EmberTestPorts.POOL_FIRST;
    /// The production per-node bound derives from the node's stop budget (#4232), far past what a test waits for; the expiry tests shorten it.
    private static final TimeSpan TEST_NODE_BOUND = TimeSpan.timeSpan(2).seconds();
    /// For the test whose stop must still be inside its bound after 1.5 s: room for a loaded host, and no wait, the stop is resolved.
    private static final TimeSpan ROOMY_NODE_BOUND = TimeSpan.timeSpan(10).seconds();

    /// #4232 enforcer 1 (Ember row): the per-node stop bound is DERIVED from the node's declared stop budget plus a margin, never an independent
    /// literal. A stop that stays inside its own bounds must never outlive Ember's; a bound below the budget (the base's 10 s literal sat below
    /// the 10 s backup flush bound plus the leave) makes every healthy-but-slow stop a failure.
    @Test
    void nodeTimeout_isDerivedFromTheNodeStopBudget_plusAMargin() {
        assertThat(EmberCluster.NODE_STOP_MARGIN.nanos()).as("the margin is positive").isPositive();
        assertThat(EmberCluster.NODE_TIMEOUT.nanos()).as("Ember's per-node bound %s covers the node's stop budget %s",
                                                         EmberCluster.NODE_TIMEOUT,
                                                         AetherNode.STOP_BUDGET)
                                                     .isGreaterThanOrEqualTo(AetherNode.STOP_BUDGET.nanos() + EmberCluster.NODE_STOP_MARGIN.nanos());
    }

    @Test
    @Timeout(40)
    void clusterStop_failsNamingTheNode_whenANodeStopNeverResolves() {
        var cluster = shortBoundCluster();

        adopt(cluster, "sb-1", PORT, () -> Promise.success(unit()));
        adopt(cluster, "sb-2", PORT + 1, Promise::<Unit> promise);

        var outcome = cluster.stop().await(SETTLED_BY);

        assertThat(outcome.isFailure()).as("a node whose stop expired its bound must fail the cluster stop, got %s", outcome).isTrue();
        outcome.onFailure(cause -> assertThat(cause.message()).contains("sb-2").doesNotContain("sb-1")
                                                                      .as("the failure names the bound that expired")
                                                                      .contains(TEST_NODE_BOUND.toString()));
        assertThat(cluster.allNodes()).as("the registry is still cleared").isEmpty();
    }

    /// #3565: a node whose stop SUCCEEDED with a report carrying failures (its HTTP listener close timed out, every later step ran)
    /// is stopped. The cluster stop counts it as stopped, and fails only for a node whose stop did not settle or failed.
    @Test
    @Timeout(40)
    void clusterStop_succeeds_whenANodeStopCompletedWithFailures_theNodeCountsAsStopped() {
        var cluster = shortBoundCluster();
        var listenerCloseTimedOut = StopReport.of(List.of(StepFailure.stepFailure("App HTTP server",
                                                                                                    Causes.cause("Promise timed out after 2000ms"))));

        adopt(cluster, "sb-1", PORT, () -> Promise.success(unit()));
        adoptReporting(cluster, "sb-2", PORT + 1, () -> Promise.success(listenerCloseTimedOut));

        var capture = StreamTripwireSupport.captureLogs();

        try {
            var outcome = cluster.stop().await(SETTLED_BY);

            assertThat(outcome.isSuccess()).as("a stop completed with failures is a stopped node, got %s", outcome).isTrue();
            assertThat(cluster.allNodes()).as("the registry is cleared").isEmpty();
            assertThat(StreamTripwireSupport.logLines(capture, Level.WARN)).as("the dropped step failure is logged (FER, #3565)")
                                                                           .anyMatch(line -> line.startsWith("WARN")
                                                                                             && line.contains("Node sb-2 stopped with 1 step failure(s)")
                                                                                             && line.contains("App HTTP server: Promise timed out after 2000ms"));
        } finally {
            capture.close();
        }
    }

    /// The other side of the line: a stop that FAILS (the sequence could not complete) is a node that did not stop.
    @Test
    @Timeout(40)
    void clusterStop_failsNamingTheNode_whenANodeStopFails() {
        var cluster = shortBoundCluster();

        adopt(cluster, "sb-1", PORT, () -> Promise.success(unit()));
        adoptReporting(cluster, "sb-2", PORT + 1, () -> Causes.cause("stop sequence could not complete").promise());

        var outcome = cluster.stop().await(SETTLED_BY);

        assertThat(outcome.isFailure()).as("a failed stop is a node that did not stop, got %s", outcome).isTrue();
        outcome.onFailure(cause -> assertThat(cause.message()).contains("sb-2").doesNotContain("sb-1"));
    }

    @Test
    @Timeout(40)
    void clusterStop_succeeds_whenEveryNodeStopResolves() {
        var cluster = shortBoundCluster();

        adopt(cluster, "sb-1", PORT, () -> Promise.success(unit()));
        adopt(cluster, "sb-2", PORT + 1, () -> Promise.success(unit()));

        assertThat(cluster.stop().await(SETTLED_BY).isSuccess()).isTrue();
    }

    @Test
    @Timeout(40)
    void selfExit_isReportedOnlyAfterTheStopResolved() {
        var cluster = shortBoundCluster();
        var stop = Promise.<Unit> promise();

        adopt(cluster, "sb-1", PORT, () -> stop);
        cluster.onNodeExit("sb-1", AetherNode.EXIT_IDENTITY_REFUSED);

        assertThat(cluster.exitCodeOf("sb-1")).as("the stop has not resolved: not exited yet").isEqualTo(Option.none());
        stop.succeed(unit());
        awaitExitCode(cluster, "sb-1");
        assertThat(cluster.exitCodeOf("sb-1")).isEqualTo(Option.some(AetherNode.EXIT_IDENTITY_REFUSED));
    }

    @Test
    @Timeout(40)
    void selfExit_isNotReported_whenTheStopNeverResolves() {
        var cluster = shortBoundCluster();

        adopt(cluster, "sb-1", PORT, Promise::<Unit> promise);
        cluster.onNodeExit("sb-1", AetherNode.EXIT_IDENTITY_REFUSED);
        Promise.<Unit> promise().await(PAST_THE_BOUND);

        assertThat(cluster.exitCodeOf("sb-1")).as("the stop bound expired; the node may still hold its ports").isEqualTo(Option.none());
    }

    /// A node already out of the registry is being stopped by another path (`killNode`); its exit is recorded at once.
    @Test
    @Timeout(40)
    void selfExit_ofANodeAlreadyOutOfTheRegistry_isReportedAtOnce() {
        var cluster = shortBoundCluster();

        cluster.onNodeExit("sb-1", AetherNode.EXIT_DRAINED);

        assertThat(cluster.exitCodeOf("sb-1")).isEqualTo(Option.some(AetherNode.EXIT_DRAINED));
    }

    /// F1: a node removed by a self-drain with its stop still in flight is not in the registry, but still holds its ports.
    @Test
    @Timeout(40)
    void clusterStop_failsNamingTheNode_whenARemovedNodesStopIsStillInFlight() {
        var cluster = shortBoundCluster();

        adopt(cluster, "sb-1", PORT, () -> Promise.success(unit()));
        adopt(cluster, "sb-2", PORT + 1, Promise::<Unit> promise);
        cluster.onNodeExit("sb-2", AetherNode.EXIT_DRAINED);

        var outcome = cluster.stop().await(SETTLED_BY);

        assertThat(outcome.isFailure()).as("a removed node still stopping must fail the cluster stop, got %s", outcome).isTrue();
        outcome.onFailure(cause -> assertThat(cause.message()).contains("sb-2").doesNotContain("sb-1"));
    }

    /// F2 (documented contract): a failed stop clears the registry, so a retry does not re-stop the leaked node, but it
    /// awaits that node's pending stop and fails naming it again instead of reporting success.
    @Test
    @Timeout(40)
    void retriedClusterStop_stillFailsNamingTheLeakedNode_whileItsStopIsPending() {
        var cluster = shortBoundCluster();

        adopt(cluster, "sb-1", PORT, Promise::<Unit> promise);

        assertThat(cluster.stop().await(SETTLED_BY).isFailure()).isTrue();
        var retry = cluster.stop().await(SETTLED_BY);

        assertThat(retry.isFailure()).as("the leaked node's stop is still pending, got %s", retry).isTrue();
        retry.onFailure(cause -> assertThat(cause.message()).contains("sb-1"));
    }

    /// F4: a second exit report for a node whose first self-drain stop is pending waits for that stop too.
    @Test
    @Timeout(40)
    void secondSelfExit_whileTheStopIsPending_isNotReportedUntilItResolves() {
        var cluster = shortBoundCluster();
        var stop = Promise.<Unit> promise();

        adopt(cluster, "sb-1", PORT, () -> stop);
        cluster.onNodeExit("sb-1", AetherNode.EXIT_DRAINED);
        cluster.onNodeExit("sb-1", AetherNode.EXIT_DRAINED);

        assertThat(cluster.exitCodeOf("sb-1")).as("the stop is in flight: not exited yet").isEqualTo(Option.none());
        stop.succeed(unit());
        awaitExitCode(cluster, "sb-1");
        assertThat(cluster.exitCodeOf("sb-1")).isEqualTo(Option.some(AetherNode.EXIT_DRAINED));
    }

    /// A stop that expires its bound and resolves later still reports the exit, once it has.
    @Test
    @Timeout(40)
    void selfExit_isReported_whenTheStopResolvesAfterItsBound() {
        var cluster = shortBoundCluster();
        var stop = Promise.<Unit> promise();

        adopt(cluster, "sb-1", PORT, () -> stop);
        cluster.onNodeExit("sb-1", AetherNode.EXIT_IDENTITY_REFUSED);
        Promise.<Unit> promise().await(PAST_THE_BOUND);
        assertThat(cluster.exitCodeOf("sb-1")).as("still stopping past the bound").isEqualTo(Option.none());

        stop.succeed(unit());
        awaitExitCode(cluster, "sb-1");

        assertThat(cluster.exitCodeOf("sb-1")).isEqualTo(Option.some(AetherNode.EXIT_IDENTITY_REFUSED));
    }

    /// #3791: killNode resolves successfully only when the node has stopped. A kill whose stop outlasts the bound is a node that may
    /// still be running, so the result FAILS naming the node and the bound. The bound inside `killNode` is what lets it return; it no
    /// longer swallows the expiry (the old test that pinned a success here is replaced by these). Forced and graceful kills get the same
    /// node timeout: a forced kill used to get one second, which a real node's stop does not meet.
    @Test
    @Timeout(40)
    void killNode_forced_failsNamingTheNodeAndTheBound_whenTheStopOutlastsItsBound() {
        var cluster = shortBoundCluster();

        adopt(cluster, "sb-1", PORT, Promise::<Unit> promise);

        var outcome = cluster.killNode("sb-1", false).await(SETTLED_BY);

        assertThat(outcome.isFailure()).as("a stop that outlasted its bound is a node that may still run, got %s", outcome).isTrue();
        outcome.onFailure(cause -> assertThat(cause.message()).contains("sb-1").contains(TEST_NODE_BOUND.toString()));
    }

    /// The graceful kill: same invariant, same bound.
    @Test
    @Timeout(40)
    void killNode_graceful_failsNamingTheNodeAndTheBound_whenTheStopOutlastsItsBound() {
        var cluster = shortBoundCluster();

        adopt(cluster, "sb-1", PORT, Promise::<Unit> promise);

        var outcome = cluster.killNode("sb-1").await(SETTLED_BY);

        assertThat(outcome.isFailure()).as("a stop that outlasted its bound is a node that may still run, got %s", outcome).isTrue();
        outcome.onFailure(cause -> assertThat(cause.message()).contains("sb-1").contains(TEST_NODE_BOUND.toString()));
    }

    /// #3791 (C-3791-1), the other half of the bound: a kill that gave up on a stop does not forget it. The stop stays in flight, so
    /// the cluster stop still awaits it. The stop is a gate the test holds, so the assertion is on the retention itself, not on timer
    /// or callback ordering: while the gate is held the cluster stop has NOT resolved, and it resolves once the gate is released. The
    /// kill's bound is `EmberCluster.NODE_TIMEOUT` (no injectable seam, no production knob added for a test), so the kill's own failure costs one
    /// real wait; the cluster stop's assertions after it need none. The killed node is the only one, so a cluster stop that forgot the
    /// in-flight stop has nothing to await and resolves synchronously: the not-resolved assertion is red then, never racy.
    @Test
    @Timeout(60)
    void killNode_whoseStopOutlastedItsBound_leavesTheStopInFlightForTheClusterStopToAwait() {
        var cluster = shortBoundCluster();
        var gate = Promise.<Unit> promise();

        adopt(cluster, "sb-2", PORT + 1, () -> gate);

        var kill = cluster.killNode("sb-2").await(SETTLED_BY);
        var clusterStop = cluster.stop();

        assertThat(kill.isFailure()).as("the kill gave up on a stop the gate holds, got %s", kill).isTrue();
        assertThat(clusterStop.isResolved()).as("the gate is held: the cluster stop must still await the stop the kill gave up on").isFalse();
        gate.succeed(unit());
        var outcome = clusterStop.await(TimeSpan.timeSpan(5).seconds());

        assertThat(outcome.isSuccess()).as("the gate is released: the awaited stop resolved inside the cluster stop's own bound, got %s", outcome).isTrue();
    }

    /// A stop that resolves after the old one-second forced bound but inside the node timeout is a stopped node: the kill succeeds.
    @Test
    @Timeout(40)
    void killNode_forced_succeeds_whenTheStopResolvesAfterOneSecondInsideTheNodeTimeout() {
        var cluster = boundedCluster(ROOMY_NODE_BOUND);
        var stop = Promise.<Unit> promise();

        adopt(cluster, "sb-1", PORT, () -> stop);
        var kill = cluster.killNode("sb-1", false);

        Promise.<Unit> promise().await(TimeSpan.timeSpan(1500).millis());
        assertThat(kill.isResolved()).as("the stop has not resolved, so neither has the kill").isFalse();
        stop.succeed(unit());

        assertThat(kill.await(TimeSpan.timeSpan(5).seconds()).isSuccess()).isTrue();
    }

    /// A stop that FAILS (the sequence could not complete) is a node that did not stop (#3565), so the kill fails too.
    @Test
    @Timeout(40)
    void killNode_fails_whenTheStopFails() {
        var cluster = shortBoundCluster();

        adopt(cluster, "sb-1", PORT, () -> Causes.cause("stop sequence could not complete").promise());

        var outcome = cluster.killNode("sb-1", false).await(TimeSpan.timeSpan(5).seconds());

        assertThat(outcome.isFailure()).as("a stop that failed is a node that did not stop, got %s", outcome).isTrue();
    }

    /// S2: the node is already out of the registry because a self-drain started its stop, and that stop outlasts the bound. A second
    /// kill answers for THAT stop under the same bound; it never reports success while the stop is in flight.
    @Test
    @Timeout(40)
    void killNode_ofANodeAnotherPathIsStopping_failsNamingTheNodeAndTheBound_whenThatStopOutlastsItsBound() {
        var cluster = shortBoundCluster();

        adopt(cluster, "sb-1", PORT, Promise::<Unit> promise);
        cluster.onNodeExit("sb-1", AetherNode.EXIT_DRAINED);

        var outcome = cluster.killNode("sb-1", false).await(SETTLED_BY);

        assertThat(outcome.isFailure()).as("the stop another path started is still in flight, got %s", outcome).isTrue();
        outcome.onFailure(cause -> assertThat(cause.message()).contains("sb-1").contains(TEST_NODE_BOUND.toString()));
    }

    /// S2, the other half: the kill resolves when that other stop resolves inside the bound.
    @Test
    @Timeout(40)
    void killNode_ofANodeAnotherPathIsStopping_succeeds_whenThatStopResolvesInsideItsBound() {
        var cluster = shortBoundCluster();
        var stop = Promise.<Unit> promise();

        adopt(cluster, "sb-1", PORT, () -> stop);
        cluster.onNodeExit("sb-1", AetherNode.EXIT_DRAINED);
        var kill = cluster.killNode("sb-1", false);

        assertThat(kill.isResolved()).as("the other path's stop has not resolved yet").isFalse();
        stop.succeed(unit());

        assertThat(kill.await(TimeSpan.timeSpan(5).seconds()).isSuccess()).isTrue();
    }

    /// S2 inside the stop's synchronous prologue (#929): the node is out of the registry while `stop()` has not returned its promise
    /// yet. The in-flight stop is registered before the prologue runs, so the second kill still finds it.
    @Test
    @Timeout(40)
    void killNode_ofANodeWhoseStopPrologueIsStillRunning_failsNamingTheNode_ratherThanSucceeding() throws InterruptedException {
        var cluster = shortBoundCluster();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        adoptReporting(cluster, "sb-1", PORT, () -> prologueBlockedUntil(entered, release));
        Thread.ofVirtual().start(() -> cluster.onNodeExit("sb-1", AetherNode.EXIT_DRAINED));
        assertThat(entered.await(20, TimeUnit.SECONDS)).as("the prologue started").isTrue();

        var outcome = cluster.killNode("sb-1", false).await(SETTLED_BY);

        release.countDown();
        assertThat(outcome.isFailure()).as("the stop is still running its prologue, got %s", outcome).isTrue();
        outcome.onFailure(cause -> assertThat(cause.message()).contains("sb-1"));
    }

    /// S3: an id that is not in the registry has nothing to stop, so the kill succeeds (a repeated kill and a provisioner terminate are
    /// idempotent). Marked guess: settles if a caller needs the failure.
    @Test
    @Timeout(40)
    void killNode_ofAnIdNotInTheRegistry_succeeds_nothingToStop() {
        var cluster = shortBoundCluster();

        assertThat(cluster.killNode("sb-9", false).await(TimeSpan.timeSpan(5).seconds()).isSuccess()).isTrue();
    }

    /// Positive control for the three tests above: a stop that resolves inside its bound still makes the kill succeed.
    @Test
    @Timeout(40)
    void killNode_succeeds_whenTheStopResolvesInsideItsBound() {
        var cluster = shortBoundCluster();

        adopt(cluster, "sb-1", PORT, () -> Promise.success(unit()));

        assertThat(cluster.killNode("sb-1", false).await(TimeSpan.timeSpan(5).seconds()).isSuccess()).isTrue();
    }

    @Test
    @Timeout(40)
    void selfExit_whoseStopExpires_logsAWarningNamingTheNode() {
        var cluster = shortBoundCluster();
        var capture = StreamTripwireSupport.captureLogs();

        try {
            adopt(cluster, "sb-1", PORT, Promise::<Unit> promise);
            cluster.onNodeExit("sb-1", AetherNode.EXIT_DRAINED);
            var warning = "Self-drain stop of sb-1 did not resolve";
            awaitWarning(capture, warning);

            assertThat(StreamTripwireSupport.logLines(capture, Level.WARN)).anyMatch(line -> line.contains(warning));
        } finally {
            capture.close();
        }
    }

    private static void awaitWarning(LogCapture capture, String fragment) {
        var deadline = System.nanoTime() + SETTLED_BY.nanos();

        while (!warned(capture, fragment) && System.nanoTime() < deadline) {
            Promise.<Unit> promise().await(BRIEFLY);
        }
    }

    private static boolean warned(LogCapture capture, String fragment) {
        return StreamTripwireSupport.logLines(capture, Level.WARN).stream().anyMatch(line -> line.contains(fragment));
    }

    private static void awaitExitCode(EmberCluster cluster, String id) {
        var deadline = System.nanoTime() + 5_000_000_000L;

        while (cluster.exitCodeOf(id).isEmpty() && System.nanoTime() < deadline) {
            Promise.<Unit> promise().await(BRIEFLY);
        }
    }

    private static Promise<StopReport> prologueBlockedUntil(CountDownLatch entered, CountDownLatch release) {
        entered.countDown();
        awaitRelease(release);

        return Promise.success(StopReport.clean());
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            release.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static EmberCluster shortBoundCluster() {
        return boundedCluster(TEST_NODE_BOUND);
    }

    private static EmberCluster boundedCluster(TimeSpan nodeBound) {
        var cluster = emberCluster(3, PORT, PORT + 100, "sb");

        cluster.nodeTimeoutForTest(nodeBound);

        return cluster;
    }

    private static void adopt(EmberCluster cluster, String id, int port, Supplier<Promise<Unit>> stop) {
        adoptReporting(cluster, id, port, () -> stop.get().map(_ -> StopReport.clean()));
    }

    private static void adoptReporting(EmberCluster cluster, String id, int port, Supplier<Promise<StopReport>> stop) {
        var nodeId = nodeId(id).unwrap();

        cluster.adoptNode(NodeInfo.nodeInfo(nodeId, nodeAddress("localhost", port).unwrap()), fakeNode(nodeId, stop));
    }

    private static AetherNode fakeNode(NodeId id, Supplier<Promise<StopReport>> stop) {
        return (AetherNode) Proxy.newProxyInstance(AetherNode.class.getClassLoader(),
                                                   new Class<?>[]{AetherNode.class},
                                                   (proxy, method, args) -> switch (method.getName()) {
            case "stop" -> stop.get();
            case "self" -> id;
            case "isReady", "isLeader" -> false;
            case "leader" -> Option.empty();
            case "toString" -> "fake(" + id.id() + ")";
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> proxy == args[0];
            default -> throw new UnsupportedOperationException("fake AetherNode does not answer " + method.getName());
        });
    }
}
