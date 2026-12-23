// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.StopReport;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;
import static org.assertj.core.api.Assertions.assertThat;


/// #1112 wiring pin: each of the three teardown paths — [EmberCluster#abortStart],
/// [EmberCluster#handleStartResults], [EmberCluster#stop] — must reach the caller only AFTER the
/// registry clear has returned (#913 contract). `EmberClusterClearBeforeOutcomeTest` pins the shared
/// helper; a call site rewired back to the old `onSuccess` chain left every ember test green, so
/// this class drives the REAL paths over fake nodes whose `stop()` it resolves itself.
///
/// Deterministic, not a loop: the registry's `clear()` is HELD by a `computeIfPresent` in flight on
/// the same map (a bin lock the clear must take), and the pin is that the outcome is still
/// unresolved while the clear is held. The old chain dispatched the clear to another thread and
/// resolved the outcome at once, so under it the caller sees the failure while the clear is blocked
/// — red every time, not 0.2–0.7 % of the time.
class EmberClusterTeardownWiringTest {
    private static final Cause START_FAILED = Causes.cause("start failed");
    private static final TimeSpan HELD = TimeSpan.timeSpan(300).millis();
    private static final TimeSpan SETTLED = TimeSpan.timeSpan(10).seconds();
    private static final int BASE_PORT = EmberTestPorts.POOL_FIRST;
    private static final int BASE_MGMT_PORT = EmberTestPorts.POOL_FIRST + 100;

    @Test
    @Timeout(30)
    void abortStart_doesNotReachTheCaller_untilTheClearHasReturned() {
        var harness = Harness.seeded(3);
        var outcome = harness.cluster().abortStart(START_FAILED,
                                                   Map.of("wire-1", START_FAILED.message()));

        harness.assertOutcomeWaitsForTheClear(outcome, List.of(0, 1, 2));
        assertThat(outcome.await(SETTLED)).isEqualTo(START_FAILED.result());
        harness.assertRegistryEmpty();
    }

    @Test
    @Timeout(30)
    void handleStartResults_doesNotReachTheCaller_untilTheClearHasReturned() {
        var harness = Harness.seeded(3);
        var results = List.of(success(started("wire-1", 0)),
                              success(started("wire-2", 1)),
                              success(EmberCluster.NodeStartResult.nodeStartResult("wire-3",
                                                                                   BASE_PORT + 2,
                                                                                   BASE_MGMT_PORT + 2,
                                                                                   some(START_FAILED))));
        var outcome = harness.cluster().handleStartResults(results,
                                                           Map.of("wire-3", START_FAILED.message()));
        // The failed node is stopped too: a failed start does not stop the node, and the clear forgets it (#3923).
        harness.assertOutcomeWaitsForTheClear(outcome, List.of(0, 1, 2));
        assertThat(outcome.await(SETTLED)).isEqualTo(START_FAILED.result());
        harness.assertRegistryEmpty();
    }

    @Test
    @Timeout(30)
    void stop_doesNotReachTheCaller_untilTheClearHasReturned() {
        var harness = Harness.seeded(3);
        var outcome = harness.cluster().stop();

        harness.assertOutcomeWaitsForTheClear(outcome, List.of(0, 1, 2));
        assertThat(outcome.await(SETTLED)).isEqualTo(success(unit()));
        harness.assertRegistryEmpty();
    }

    /// The harness-only listener leak (listener-leak-investigation, harness arm): a node that `relaunchNode` puts into the registry
    /// while an abort or a stop is already in flight is not among the nodes that teardown snapshotted, so the clear used to drop
    /// it WITHOUT stopping it and its ports stayed bound until the JVM exited. Every teardown must stop what it clears.
    @Test
    @Timeout(30)
    void abortStart_stopsANodeAddedWhileItsStopsAreInFlight() {
        var harness = Harness.seeded(3);
        var lateStops = new AtomicInteger();
        var outcome = harness.cluster().abortStart(START_FAILED, Map.of());

        harness.adoptLate(lateStops);
        harness.stops().forEach(stop -> stop.succeed(unit()));
        assertThat(outcome.await(SETTLED)).isEqualTo(START_FAILED.result());
        assertThat(lateStops.get()).as("the node added after the abort's snapshot was stopped before it was cleared")
                  .isEqualTo(1);
        harness.assertRegistryEmpty();
    }

    @Test
    @Timeout(30)
    void stop_stopsANodeAddedWhileItsStopsAreInFlight() {
        var harness = Harness.seeded(3);
        var lateStops = new AtomicInteger();
        var outcome = harness.cluster().stop();

        harness.adoptLate(lateStops);
        harness.stops().forEach(stop -> stop.succeed(unit()));
        assertThat(outcome.await(SETTLED)).isEqualTo(success(unit()));
        assertThat(lateStops.get()).as("the node added after the stop's snapshot was stopped before it was cleared")
                  .isEqualTo(1);
        harness.assertRegistryEmpty();
    }

    @Test
    @Timeout(30)
    void stop_stopsANodeAddedWhileALateOneIsStopping() {
        var harness = Harness.seeded(3);
        var lastStops = new AtomicInteger();
        var lateStop = Promise.<Unit> promise();
        var lateStopping = Promise.<Unit> promise();
        var outcome = harness.cluster().stop();

        harness.adoptLate("wire-late", 9, () -> signalled(lateStopping, lateStop));
        harness.stops().forEach(stop -> stop.succeed(unit()));
        assertThat(lateStopping.await(SETTLED)).as("the first late node is stopping").isEqualTo(success(unit()));
        harness.adoptLate("wire-later", 10, () -> counted(lastStops, Promise.success(unit())));
        lateStop.succeed(unit());
        assertThat(outcome.await(SETTLED)).isEqualTo(success(unit()));
        assertThat(lastStops.get()).as("the node added while a late one was stopping was stopped before it was cleared")
                  .isEqualTo(1);
        harness.assertRegistryEmpty();
    }

    @Test
    @Timeout(30)
    void handleStartResults_stopsANodeAddedWhileItsStopsAreInFlight() {
        var harness = Harness.seeded(3);
        var lateStops = new AtomicInteger();
        var outcome = harness.cluster()
                             .handleStartResults(harness.oneFailedOfThree(),
                                                 Map.of("wire-3",
                                                        START_FAILED.message()));

        harness.adoptLate(lateStops);
        harness.stops().forEach(stop -> stop.succeed(unit()));
        assertThat(outcome.await(SETTLED)).isEqualTo(START_FAILED.result());
        assertThat(lateStops.get()).as("the node added after the failed start's snapshot was stopped before it was cleared")
                  .isEqualTo(1);
        harness.assertRegistryEmpty();
    }

    /// The `registeredNow()` snapshot is what keeps the late-arrival stop from stopping a node twice: a snapshot that misses a
    /// registered node makes the second pass stop it again. Each teardown stops every node it stops exactly once.
    @Test
    @Timeout(30)
    void abortStart_stopsEachRegisteredNodeExactlyOnce() {
        var harness = Harness.seeded(3);
        var outcome = harness.cluster().abortStart(START_FAILED, Map.of());

        harness.stops().forEach(stop -> stop.succeed(unit()));
        assertThat(outcome.await(SETTLED)).isEqualTo(START_FAILED.result());
        assertThat(harness.stopCalls()).containsExactly(1, 1, 1);
    }

    @Test
    @Timeout(30)
    void handleStartResults_stopsEachRegisteredNodeExactlyOnce_theFailedOneIncluded() {
        var harness = Harness.seeded(3);
        var outcome = harness.cluster()
                             .handleStartResults(harness.oneFailedOfThree(),
                                                 Map.of("wire-3",
                                                        START_FAILED.message()));

        harness.stops().forEach(stop -> stop.succeed(unit()));
        assertThat(outcome.await(SETTLED)).isEqualTo(START_FAILED.result());
        assertThat(harness.stopCalls()).containsExactly(1, 1, 1);
    }

    @Test
    @Timeout(30)
    void stop_stopsEachRegisteredNodeExactlyOnce() {
        var harness = Harness.seeded(3);
        var outcome = harness.cluster().stop();

        harness.stops().forEach(stop -> stop.succeed(unit()));
        assertThat(outcome.await(SETTLED)).isEqualTo(success(unit()));
        assertThat(harness.stopCalls()).containsExactly(1, 1, 1);
    }

    /// #3923: a held-back node was constructed, so it holds its stream volume; the clear forgets it, so the teardown stops it first.
    @Test
    @Timeout(30)
    void abortStart_stopsAHeldBackNode() {
        assertHeldBackNodeStopped(harness -> harness.cluster()
                                                    .abortStart(START_FAILED,
                                                                Map.of()));
    }

    @Test
    @Timeout(30)
    void handleStartResults_stopsAHeldBackNode() {
        assertHeldBackNodeStopped(harness -> harness.cluster()
                                                    .handleStartResults(harness.oneFailedOfThree(),
                                                                        Map.of("wire-3",
                                                                               START_FAILED.message())));
    }

    @Test
    @Timeout(30)
    void stop_stopsAHeldBackNode() {
        assertHeldBackNodeStopped(harness -> harness.cluster()
                                                    .stop());
    }

    private static void assertHeldBackNodeStopped(Function<Harness, Promise<Unit>> teardown) {
        var harness = Harness.seeded(3);
        var heldStops = new AtomicInteger();

        harness.cluster().adoptHeldBackNode("wire-held", fakeNode(nodeId("wire-held").unwrap(), heldStops));
        var outcome = teardown.apply(harness);

        harness.stops().forEach(stop -> stop.succeed(unit()));
        outcome.await(SETTLED);
        assertThat(outcome.isResolved()).isTrue();
        assertThat(heldStops.get()).as("stops of the held-back node").isEqualTo(1);
        assertThat(harness.cluster().heldBackNode("wire-held").isPresent()).isFalse();
    }

    private static EmberCluster.NodeStartResult started(String id, int slot) {
        return EmberCluster.NodeStartResult.nodeStartResult(id, BASE_PORT + slot, BASE_MGMT_PORT + slot, none());
    }

    private static Promise<Unit> counted(AtomicInteger count, Promise<Unit> stop) {
        count.incrementAndGet();

        return stop;
    }

    private static Promise<Unit> signalled(Promise<Unit> stopping, Promise<Unit> stop) {
        stopping.succeed(unit());

        return stop;
    }

    private record Harness(EmberCluster cluster, List<Promise<Unit>> stops, List<AtomicInteger> stopCounts) {
        static Harness seeded(int size) {
            var cluster = emberCluster(size, BASE_PORT, BASE_MGMT_PORT, "wire");
            var stops = new ArrayList<Promise<Unit>>();
            var stopCounts = new ArrayList<AtomicInteger>();

            for (int i = 1; i <= size; i++) {
                var id = nodeId("wire-" + i).unwrap();
                var stop = Promise.<Unit> promise();
                var count = new AtomicInteger();

                cluster.adoptNode(NodeInfo.nodeInfo(id, nodeAddress("localhost", BASE_PORT + i - 1).unwrap()),
                                  fakeNode(id, () -> counted(count, stop)));
                stops.add(stop);
                stopCounts.add(count);
            }

            return new Harness(cluster, stops, stopCounts);
        }

        /// How many times each seeded node's `stop()` was invoked, in seeding order.
        List<Integer> stopCalls() {
            return stopCounts.stream()
                             .map(AtomicInteger::get)
                             .toList();
        }

        /// A start result where the first two nodes started and the third failed.
        List<Result<EmberCluster.NodeStartResult>> oneFailedOfThree() {
            return List.of(success(started("wire-1", 0)),
                           success(started("wire-2", 1)),
                           success(EmberCluster.NodeStartResult.nodeStartResult("wire-3",
                                                                                BASE_PORT + 2,
                                                                                BASE_MGMT_PORT + 2,
                                                                                some(START_FAILED))));
        }

        /// Holds the registry clear, resolves the given stops from another thread (as a node's stop
        /// callback does), and demands that `outcome` is still unresolved while the clear is held.
        void assertOutcomeWaitsForTheClear(Promise<Unit> outcome, List<Integer> stopsToResolve) {
            var entered = Promise.<Unit> promise();
            var release = Promise.<Unit> promise();
            var released = Promise.<Unit> promise();

            Thread.ofPlatform().start(() -> cluster.nodeRegistry()
                                                   .computeIfPresent("wire-1",
                                                                     (_, node) -> hold(node, entered, release, released)));
            entered.await();
            assertThat(cluster.allNodes()).as("seeded registry before the teardown").hasSize(stops.size());
            Thread.startVirtualThread(() -> stopsToResolve.forEach(i -> stops.get(i)
                                                                             .succeed(unit())));
            var whileHeld = outcome.await(HELD);
            var resolvedWhileHeld = outcome.isResolved();

            release.succeed(unit());
            released.await();
            assertThat(resolvedWhileHeld).as("the outcome must not reach the caller while the registry clear is still running; saw %s",
                                             whileHeld)
                      .isFalse();
        }

        /// A node the registry gains AFTER teardown took its snapshot, as `relaunchNode` does; its stop resolves at once.
        void adoptLate(AtomicInteger stopCalls) {
            adoptLate("wire-late", 9, () -> counted(stopCalls, Promise.success(unit())));
        }

        void adoptLate(String name, int slot, Supplier<Promise<Unit>> stop) {
            var id = nodeId(name).unwrap();

            cluster.adoptNode(NodeInfo.nodeInfo(id, nodeAddress("localhost", BASE_PORT + slot).unwrap()),
                              fakeNode(id, stop));
        }

        void assertRegistryEmpty() {
            assertThat(cluster.allNodes()).isEmpty();
            assertThat(cluster.status().nodes()).isEmpty();
        }

        /// Runs INSIDE the registry's bin lock: the entry is left as it was, the lock is what matters.
        private static AetherNode hold(AetherNode node,
                                       Promise<Unit> entered,
                                       Promise<Unit> release,
                                       Promise<Unit> released) {
            entered.succeed(unit());
            release.await();
            released.succeed(unit());

            return node;
        }
    }

    /// Everything the three real paths touch on a node — `stop()`, and what `status()` reads for the
    /// #727 snapshot — answers; anything else throws, so an unexpected access fails loudly.
    private static AetherNode fakeNode(NodeId id, AtomicInteger stopCalls) {
        return fakeNode(id,
                        () -> {
                            stopCalls.incrementAndGet();

                            return Promise.success(unit());
                        });
    }

    private static AetherNode fakeNode(NodeId id, Supplier<Promise<Unit>> stop) {
        return (AetherNode) Proxy.newProxyInstance(AetherNode.class.getClassLoader(),
                                                   new Class<?>[]{AetherNode.class},
                                                   (proxy, method, args) -> switch (method.getName()) {
                                                       case "stop" -> stop.get().map(_ -> StopReport.clean());
                                                       case "self" -> id;
                                                       case "isReady" -> false;
                                                       case "leader" -> Option.empty();
                                                       // #1070 review B1 made EmberCluster.currentLeader filter nodes by isLeader; this fake
                                                       // predates that change. No node claims leadership here, matching `leader` above.
                                                       case "isLeader" -> false;
                                                       case "toString" -> "fake(" + id.id() + ")";
                                                       case "hashCode" -> System.identityHashCode(proxy);
                                                       case "equals" -> proxy == args[0];
                                                       default -> throw new UnsupportedOperationException("fake AetherNode does not answer " + method.getName());
                                                   });
    }
}
