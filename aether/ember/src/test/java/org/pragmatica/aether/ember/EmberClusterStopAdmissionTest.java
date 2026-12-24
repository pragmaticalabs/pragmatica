// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.StopReport;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.testlogging.LogCapture;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LogEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;
import static org.assertj.core.api.Assertions.assertThat;


/// #3923: once a cluster's `stop()` has succeeded, no node of that cluster is running and none can start running: a node that is being
/// constructed while the stop runs is waited for and stopped, one asked for later is refused until the next `start()`, and a node whose
/// stop failed is the stop's failure. The real start, add and stop paths run here; only the nodes are fakes.
class EmberClusterStopAdmissionTest {
    private static final TimeSpan HELD = TimeSpan.timeSpan(300).millis();
    private static final TimeSpan SETTLED = TimeSpan.timeSpan(20).seconds();
    private static final TimeSpan SHORT_BOUND = TimeSpan.timeSpan(200).millis();
    private static final int BASE_PORT = EmberTestPorts.POOL_FIRST;
    private static final int BASE_MGMT_PORT = EmberTestPorts.POOL_FIRST + 100;
    private static final String HELD_NODE = "admit-2";
    private static final Cause STOP_FAILED = Causes.cause("the node could not stop");

    /// The interleaving: the replacement is under construction, the stop runs to its end, the construction completes.
    @Test
    @Timeout(60)
    void stop_whileANodeIsBeingConstructed_waitsForIt_andStopsIt() {
        var harness = Harness.started();

        harness.cluster().killNode(HELD_NODE).await(SETTLED).unwrap();
        harness.holdConstruction();
        var added = Promise.<NodeId> promise();

        Thread.ofPlatform().start(() -> harness.cluster()
                                               .relaunchNode(HELD_NODE, true)
                                               .onResult(added::resolve));
        harness.constructing().await(SETTLED).unwrap();
        var outcome = harness.cluster().stop();

        outcome.await(HELD);
        var resolvedWhileConstructing = outcome.isResolved();

        harness.release().succeed(unit());
        added.await(SETTLED);
        assertThat(outcome.await(SETTLED)).isEqualTo(success(unit()));
        assertThat(resolvedWhileConstructing).as("the stop succeeded while a node was still being constructed")
                  .isFalse();
        assertThat(harness.stopsOf(HELD_NODE)).as("stops of the killed node and of the one constructed during the stop")
                  .isEqualTo(2);
        assertThat(harness.cluster().allNodes()).isEmpty();
    }

    @Test
    @Timeout(60)
    void stop_whileTheClusterIsStillConstructingItsNodes_stopsThemAll() {
        var harness = Harness.created();

        harness.holdConstruction();
        Thread.ofPlatform().start(() -> harness.cluster()
                                               .start());
        harness.constructing().await(SETTLED).unwrap();
        var outcome = harness.cluster().stop();

        outcome.await(HELD);
        var resolvedWhileConstructing = outcome.isResolved();

        harness.release().succeed(unit());
        assertThat(outcome.await(SETTLED)).isEqualTo(success(unit()));
        assertThat(resolvedWhileConstructing).as("the stop succeeded while the nodes were still being constructed")
                  .isFalse();
        assertThat(harness.stopCounts().values()).as("stops of every constructed node")
                  .hasSize(3)
                  .allSatisfy(stops -> assertThat(stops.get()).isPositive());
        assertThat(harness.cluster().allNodes()).isEmpty();
    }

    @Test
    @Timeout(60)
    void relaunchNode_afterTheStop_isRefusedWithoutConstructingANode() {
        var harness = Harness.started();

        assertThat(harness.cluster().stop().await(SETTLED)).isEqualTo(success(unit()));
        var constructed = harness.constructions().get();
        var added = harness.cluster().relaunchNode(HELD_NODE, true).await(SETTLED);

        assertThat(added.isFailure()).as("the relaunch on a stopped cluster").isTrue();
        assertThat(harness.constructions().get()).as("nodes constructed after the stop").isEqualTo(constructed);
        assertThat(harness.cluster().allNodes()).isEmpty();
    }

    @Test
    @Timeout(60)
    void start_whileAStopIsRunning_isRefused_andAfterItTheClusterStartsAndTakesNodesAgain() {
        var harness = Harness.started();
        var lastStop = Promise.<Unit> promise();

        harness.adopt("admit-slow", lastStop);
        var outcome = harness.cluster().stop();

        assertThat(harness.cluster().start().await(SETTLED).isFailure()).as("a start during the stop").isTrue();
        lastStop.succeed(unit());
        assertThat(outcome.await(SETTLED)).isEqualTo(success(unit()));
        assertThat(harness.cluster().start().await(SETTLED)).as("control: a start after the stop")
                  .isEqualTo(success(unit()));
        harness.cluster().killNode(HELD_NODE).await(SETTLED).unwrap();
        assertThat(harness.cluster().relaunchNode(HELD_NODE, true).await(SETTLED).isSuccess()).as("control: a relaunch on the restarted cluster")
                  .isTrue();
        assertThat(harness.cluster().stop().await(SETTLED)).isEqualTo(success(unit()));
    }

    @Test
    @Timeout(60)
    void stop_aConstructionOutlivesTheBound_failsNamingTheNode() {
        var harness = Harness.started();

        harness.cluster().killNode(HELD_NODE).await(SETTLED).unwrap();
        harness.holdConstruction();
        Thread.ofPlatform().start(() -> harness.cluster()
                                               .relaunchNode(HELD_NODE, true));
        harness.constructing().await(SETTLED).unwrap();
        harness.cluster().nodeTimeoutForTest(SHORT_BOUND);
        assertThat(messageOf(harness.cluster().stop().await(SETTLED))).contains(HELD_NODE);
        harness.release().succeed(unit());
    }

    @Test
    @Timeout(60)
    void stop_theStopOfALateNodeFails_failsNamingThatNode() {
        var harness = Harness.created();
        var firstStop = Promise.<Unit> promise();

        harness.adopt("admit-first", firstStop);
        var outcome = harness.cluster().stop();

        harness.adopt("admit-late", STOP_FAILED.promise());
        firstStop.succeed(unit());
        assertThat(messageOf(outcome.await(SETTLED))).contains("admit-late").doesNotContain("admit-first");
    }

    /// A node held back while the stop runs never started, but it holds its storage from its construction on.
    @Test
    @Timeout(60)
    void stop_aNodeIsHeldBackDuringTheStop_stopsItToo() {
        var harness = Harness.created();
        var firstStop = Promise.<Unit> promise();
        var heldStops = new AtomicInteger();

        harness.adopt("admit-first", firstStop);
        var outcome = harness.cluster().stop();

        harness.cluster()
               .adoptHeldBackNode("admit-held",
                                  fakeNode("admit-held",
                                           Promise.promise(),
                                           Promise.success(unit()),
                                           heldStops));
        firstStop.succeed(unit());
        assertThat(outcome.await(SETTLED)).isEqualTo(success(unit()));
        assertThat(heldStops.get()).as("stops of the node held back during the stop").isEqualTo(1);
    }

    /// Two constructions under one id would leave the registry holding one of the two nodes, and no stop would reach the other.
    @Test
    @Timeout(60)
    void relaunchNode_whileTheSameNodeIsBeingConstructed_isRefusedWithoutConstructingASecondOne() {
        var harness = Harness.started();

        harness.cluster().killNode(HELD_NODE).await(SETTLED).unwrap();
        harness.holdConstruction();
        var added = Promise.<NodeId> promise();

        Thread.ofPlatform().start(() -> harness.cluster()
                                               .relaunchNode(HELD_NODE, true)
                                               .onResult(added::resolve));
        harness.constructing().await(SETTLED).unwrap();
        var constructed = harness.constructions().get();
        var second = harness.cluster().relaunchNode(HELD_NODE, true).await(SETTLED);

        harness.release().succeed(unit());
        assertThat(second.isFailure()).as("the second relaunch of the same node").isTrue();
        assertThat(harness.constructions().get()).as("nodes constructed").isEqualTo(constructed);
        assertThat(added.await(SETTLED).isSuccess()).as("control: the first relaunch").isTrue();
        assertThat(harness.cluster().stop().await(SETTLED)).isEqualTo(success(unit()));
    }

    /// The start failure is what the aborted start reports, so the node it could not stop is the next stop's to report.
    @Test
    @Timeout(60)
    void stop_afterAnAbortedStartLeftANodeStopping_failsNamingIt_untilThatStopEnds() {
        var harness = Harness.created();
        var stuckStop = Promise.<Unit> promise();

        harness.cluster().nodeTimeoutForTest(SHORT_BOUND);
        harness.adopt("admit-stuck", stuckStop);
        harness.cluster().abortStart(Causes.cause("start failed"), Map.of()).await(SETTLED);
        assertThat(messageOf(harness.cluster().stop().await(SETTLED))).contains("admit-stuck");
        stuckStop.succeed(unit());
        assertThat(harness.cluster().stop().await(SETTLED)).as("control: the node has stopped")
                  .isEqualTo(success(unit()));
    }

    @Test
    @Timeout(60)
    void stop_afterAFailedHeldBackNodeOutlivedItsStopBound_failsNamingIt() {
        var harness = Harness.created();

        harness.cluster().nodeTimeoutForTest(SHORT_BOUND);
        harness.cluster()
               .adoptHeldBackNode("admit-held",
                                  fakeNode("admit-held",
                                           Causes.cause("start failed").promise(),
                                           Promise.promise()));
        assertThat(harness.cluster().startHeldBackNodes().await(SETTLED).isFailure()).isTrue();
        assertThat(messageOf(harness.cluster().stop().await(SETTLED))).contains("admit-held");
    }

    /// The start is aborted, a node registers after the teardown has looked for late ones and before it empties the registry.
    @Test
    @Timeout(60)
    void stop_afterAnAbortedStartDuringWhichANodeRegistered_stopsThatNode() {
        aNodeRegisteredDuringTheClear_isStoppedByTheNextStop(cluster -> cluster.abortStart(Causes.cause("start failed"),
                                                                                           Map.of()));
    }

    /// The same for a cluster stop: a construction that outlived its bound can register its node this late.
    @Test
    @Timeout(60)
    void stop_afterAStopDuringWhichANodeRegistered_stopsThatNode() {
        aNodeRegisteredDuringTheClear_isStoppedByTheNextStop(EmberCluster::stop);
    }

    /// Deterministic: a compute in flight on a registered node holds the registry clear at that node, and the held-back node is gone once
    /// the clear has begun, so the late node registers after the last look for late ones. Its bin comes after the held one
    /// (`admit-3` is in bin 9 of 16, `admit-4` in bin 14), so a clear of the whole registry would still reach it.
    private static void aNodeRegisteredDuringTheClear_isStoppedByTheNextStop(Functions.Fn1<Promise<Unit>, EmberCluster> teardown) {
        var harness = Harness.created();
        var cluster = harness.cluster();
        var holding = Promise.<Unit> promise();
        var release = Promise.<Unit> promise();
        var outcome = Promise.<Unit> promise();
        var lateStops = new AtomicInteger();

        harness.adopt("admit-3", Promise.success(unit()));
        cluster.adoptHeldBackNode("admit-2",
                                  fakeNode("admit-2", Promise.success(unit()), Promise.success(unit())));
        Thread.ofPlatform().start(() -> cluster.nodeRegistry()
                                               .computeIfPresent("admit-3",
                                                                 (_, node) -> held(node, holding, release)));
        holding.await(SETTLED).unwrap();
        Thread.ofPlatform().start(() -> teardown.apply(cluster)
                                                .onResult(outcome::resolve));
        awaitTrue(() -> cluster.heldBackNode("admit-2")
                               .isEmpty());
        harness.adopt("admit-4", Promise.success(unit()), lateStops);
        release.succeed(unit());
        outcome.await(SETTLED);
        assertThat(lateStops.get()).as("control: the teardown did not see the late node").isZero();
        assertThat(cluster.status().nodes()).as("the running node is still the cluster's").hasSize(1);
        assertThat(cluster.stop().await(SETTLED)).isEqualTo(success(unit()));
        assertThat(lateStops.get()).as("stops of the node that registered during the clear").isEqualTo(1);
        assertThat(cluster.allNodes()).isEmpty();
    }

    /// The cluster stop runs at the moment `killNode` has taken the node out of the registry: the log line is written there.
    @Test
    @Timeout(60)
    void stop_whileAKillTakesTheNodeOut_failsNamingTheNodeThatDoesNotStop() {
        var harness = Harness.created();
        var stopping = new AtomicBoolean();
        var outcome = Promise.<Unit> promise();

        harness.cluster().nodeTimeoutForTest(SHORT_BOUND);
        harness.adopt("admit-stuck", Promise.promise());
        try (var _ = LogCapture.capture(EmberCluster.class.getName(),
                                        Level.INFO,
                                        true,
                                        event -> stopOnceDuringTheKill(event, stopping, harness.cluster(), outcome))) {
            harness.cluster().killNode("admit-stuck");
            assertThat(messageOf(outcome.await(SETTLED))).contains("admit-stuck");
        }
    }

    /// The node arrives while the stop runs and is killed before the stop looks for late ones, so it is in the registry at neither look.
    @Test
    @Timeout(60)
    void stop_aLateNodeIsKilledBeforeTheStopSeesIt_failsNamingTheNodeThatDoesNotStop() {
        var harness = Harness.created();
        var firstStop = Promise.<Unit> promise();

        harness.cluster().nodeTimeoutForTest(HELD);
        harness.adopt("admit-1", firstStop);
        var outcome = harness.cluster().stop();

        harness.adopt("admit-stuck", Promise.promise());
        harness.cluster().killNode("admit-stuck");
        firstStop.succeed(unit());
        assertThat(messageOf(outcome.await(SETTLED))).contains("admit-stuck");
    }

    @Test
    @Timeout(60)
    void stop_afterAKillWhoseNodeStopFailed_failsNamingTheNode_everyTime() {
        var harness = Harness.created();
        var stops = new AtomicInteger();

        harness.adopt("admit-broken", STOP_FAILED.promise(), stops);
        assertThat(harness.cluster().killNode("admit-broken").await(SETTLED).isFailure()).isTrue();
        assertThat(messageOf(harness.cluster().stop().await(SETTLED))).contains("admit-broken");
        assertThat(messageOf(harness.cluster().stop().await(SETTLED))).contains("admit-broken");
        assertThat(stops.get()).as("the node's stop is run once, whoever asks for it").isEqualTo(1);
    }

    @Test
    @Timeout(60)
    void stop_afterAnAbortedStartWhoseNodeStopFailed_failsNamingTheNode() {
        var harness = Harness.created();

        harness.adopt("admit-broken", STOP_FAILED.promise());
        harness.cluster().abortStart(Causes.cause("start failed"), Map.of()).await(SETTLED);
        assertThat(messageOf(harness.cluster().stop().await(SETTLED))).contains("admit-broken");
    }

    @Test
    @Timeout(60)
    void killNode_ofARunningNode_leavesTheHeldBackNodeHeld() {
        var harness = Harness.created();

        harness.adopt("admit-1", Promise.success(unit()));
        harness.cluster()
               .adoptHeldBackNode("admit-held",
                                  fakeNode("admit-held",
                                           Promise.success(unit()),
                                           Promise.success(unit())));
        assertThat(harness.cluster().killNode("admit-1").await(SETTLED)).isEqualTo(success(unit()));
        assertThat(harness.cluster().heldBackNode("admit-held").isPresent()).isTrue();
    }

    /// The first held-back node is stopped while its start runs, which never ends: its id is free for the next cluster start.
    @Test
    @Timeout(60)
    void startHeldBackNodes_afterAStopTookAStartingNodeOfTheSameId_startsTheNewOne() {
        var harness = Harness.created();
        var cluster = harness.cluster();

        cluster.adoptHeldBackNode("admit-held",
                                  fakeNode("admit-held", Promise.promise(), Promise.success(unit())));
        cluster.startHeldBackNodes();
        assertThat(cluster.stop().await(SETTLED)).isEqualTo(success(unit()));
        cluster.adoptHeldBackNode("admit-held",
                                  fakeNode("admit-held", Promise.success(unit()), Promise.success(unit())));
        assertThat(cluster.startHeldBackNodes().await(SETTLED)).isEqualTo(success(unit()));
        assertThat(cluster.getNode("admit-held").isPresent()).isTrue();
    }

    /// A second start registers new nodes under the ids of the first: the first ones leave the registry, so they are stopped.
    @Test
    @Timeout(60)
    void start_overARunningCluster_stopsTheNodesItReplaces() {
        var harness = Harness.started();

        assertThat(harness.cluster().start().await(SETTLED)).isEqualTo(success(unit()));
        assertThat(harness.cluster().stop().await(SETTLED)).isEqualTo(success(unit()));
        assertThat(harness.stopsOf(HELD_NODE)).as("stops of the replaced node and of its replacement").isEqualTo(2);
    }

    /// On another thread, as a concurrent caller would, and joined: the stop has taken its view of the cluster when the kill goes on.
    private static void stopOnceDuringTheKill(LogEvent event,
                                              AtomicBoolean stopping,
                                              EmberCluster cluster,
                                              Promise<Unit> outcome) {
        if (event.getMessage().getFormattedMessage().equals("Stopping node admit-stuck") && stopping.compareAndSet(false,
                                                                                                                   true)) {
            joined(Thread.ofPlatform().start(() -> cluster.stop()
                                                          .onResult(outcome::resolve)));
        }
    }

    private static void joined(Thread thread) {
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static AetherNode held(AetherNode node, Promise<Unit> holding, Promise<Unit> release) {
        holding.succeed(unit());
        release.await();

        return node;
    }

    private static void awaitTrue(BooleanSupplier condition) {
        var deadline = System.nanoTime() + SETTLED.nanos();

        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }

        assertThat(condition.getAsBoolean()).as("the clear has begun").isTrue();
    }

    private static String messageOf(Result<Unit> outcome) {
        return outcome.fold(Cause::message, _ -> "succeeded");
    }

    /// A cluster whose nodes are fakes that start and stop at once. After [#holdConstruction] the next construction signals
    /// `constructing` and waits for `release`.
    private record Harness(EmberCluster cluster,
                           Map<String, AtomicInteger> stopCounts,
                           AtomicInteger constructions,
                           AtomicInteger holds,
                           Promise<Unit> constructing,
                           Promise<Unit> release) {
        static Harness created() {
            var harness = new Harness(emberCluster(3, BASE_PORT, BASE_MGMT_PORT, "admit"),
                                      new ConcurrentHashMap<>(),
                                      new AtomicInteger(),
                                      new AtomicInteger(),
                                      Promise.promise(),
                                      Promise.promise());

            harness.cluster().nodeFactoryForTest((config, _) -> harness.construct(config.self().id()));

            return harness;
        }

        static Harness started() {
            var harness = created();

            assertThat(harness.cluster().start().await(SETTLED)).isEqualTo(success(unit()));

            return harness;
        }

        void holdConstruction() {
            holds.set(1);
        }

        int stopsOf(String id) {
            return stopCounts.get(id)
                             .get();
        }

        void adopt(String id, Promise<Unit> stop) {
            adopt(id, stop, new AtomicInteger());
        }

        void adopt(String id, Promise<Unit> stop, AtomicInteger stops) {
            cluster.adoptNode(NodeInfo.nodeInfo(nodeId(id).unwrap(), nodeAddress("localhost", BASE_PORT + 9).unwrap()),
                              fakeNode(id, Promise.success(unit()), stop, stops));
        }

        private Result<AetherNode> construct(String id) {
            constructions.incrementAndGet();
            if (holds.getAndSet(0) == 1) {
                constructing.succeed(unit());
                release.await();
            }

            var stops = stopCounts.computeIfAbsent(id, _ -> new AtomicInteger());

            return success(fakeNode(id, Promise.success(unit()), Promise.success(unit()), stops));
        }
    }

    private static AetherNode fakeNode(String id, Promise<Unit> start, Promise<Unit> stop) {
        return fakeNode(id, start, stop, new AtomicInteger());
    }

    /// Answers what the start, add and stop paths touch on a node; anything else throws, so an unexpected access fails loudly.
    private static AetherNode fakeNode(String id, Promise<Unit> start, Promise<Unit> stop, AtomicInteger stops) {
        return (AetherNode) Proxy.newProxyInstance(AetherNode.class.getClassLoader(),
                                                   new Class<?>[]{AetherNode.class},
                                                   (proxy, method, args) -> switch (method.getName()) {
                                                       case "start" -> start;
                                                       case "stop" -> {
                                                           stops.incrementAndGet();
                                                           yield stop.map(_ -> StopReport.clean());
                                                       }
                                                       case "dhtMarkerCheck" -> Promise.<Unit> promise();
                                                       case "self" -> nodeId(id).unwrap();
                                                       case "isReady", "isLeader" -> false;
                                                       case "leader" -> Option.empty();
                                                       case "toString" -> "fake(" + id + ")";
                                                       case "hashCode" -> System.identityHashCode(proxy);
                                                       case "equals" -> proxy == args[0];
                                                       default -> throw new UnsupportedOperationException("fake AetherNode does not answer " + method.getName());
                                                   });
    }
}
