// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.lang.reflect.Proxy;

import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.StopReport;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.Unit.unit;
import static org.assertj.core.api.Assertions.assertThat;

/// #2044: the port slot of a node whose stop outlasts the kill's bound. The slot follows the stop, not the kill: while the stop is
/// pending the ports may still be bound, so the slot stays taken; once the stop completes, however late, the slot is free again.
/// The nodes are fakes behind the cluster's own start, add and kill paths, so the pool is the real one.
class EmberClusterKillSlotReleaseTest {
    private static final TimeSpan SETTLED = TimeSpan.timeSpan(20).seconds();
    private static final TimeSpan KILL_BOUND = TimeSpan.timeSpan(300).millis();
    private static final int CORES = 3;
    private static final int POOL_SIZE = 2 * CORES;
    private static final String SLOW = "slot-1";
    private static final String POOL_EXHAUSTED = "No available port slots";

    private final Promise<Unit> slowStop = Promise.promise();

    @Test
    @Timeout(120)
    void forcedKill_whoseStopOutlastsItsBound_returnsTheSlotWhenTheStopCompletes() {
        var cluster = emberCluster(CORES, EmberTestPorts.POOL_FIRST, EmberTestPorts.POOL_FIRST + 100, "slot");

        cluster.nodeFactoryForTest((config, _) -> success(fakeNode(config.self())));
        cluster.nodeTimeoutForTest(KILL_BOUND);
        assertThat(cluster.start().await(SETTLED)).isEqualTo(success(unit()));

        for (int added = CORES; added < POOL_SIZE; added++) {
            assertThat(addNode(cluster).isSuccess()).as("control: slot %s of %s is free", added + 1, POOL_SIZE).isTrue();
        }

        assertThat(messageOf(addNode(cluster))).as("control: the pool is full").contains(POOL_EXHAUSTED);

        var kill = cluster.killNode(SLOW, false).await(SETTLED);

        assertThat(kill.isFailure()).as("control: the stop outlasted the kill's bound, got %s", kill).isTrue();
        assertThat(messageOf(addNode(cluster))).as("the stop is pending, so the ports may still be bound").contains(POOL_EXHAUSTED);

        slowStop.succeed(unit());
        var replacement = addNodeOnceASlotIsFree(cluster);

        assertThat(replacement.isSuccess()).as("the late stop returned the slot, got %s", replacement).isTrue();
        assertThat(messageOf(addNode(cluster))).as("it returned one slot, once").contains(POOL_EXHAUSTED);
        cluster.stop().await(SETTLED);
    }

    /// The slot is returned by a handler of the stop, on another thread. An add on a full pool is refused without side effects, so it
    /// is repeated until the slot is there or the deadline passes.
    private static Result<NodeId> addNodeOnceASlotIsFree(EmberCluster cluster) {
        var deadline = System.nanoTime() + TimeSpan.timeSpan(5).seconds().nanos();
        var added = addNode(cluster);

        while (added.isFailure() && System.nanoTime() < deadline) {
            Promise.<Unit> promise().await(TimeSpan.timeSpan(10).millis());
            added = addNode(cluster);
        }

        return added;
    }

    private static Result<NodeId> addNode(EmberCluster cluster) {
        return cluster.addNode().await(SETTLED);
    }

    private static String messageOf(Result<NodeId> outcome) {
        return outcome.fold(Cause::message, NodeId::id);
    }

    /// Answers what the start, add, kill and stop paths touch; anything else throws, so an unexpected access fails loudly.
    private AetherNode fakeNode(NodeId id) {
        return (AetherNode) Proxy.newProxyInstance(AetherNode.class.getClassLoader(),
                                                   new Class<?>[]{AetherNode.class},
                                                   (proxy, method, args) -> switch (method.getName()) {
                                                       case "start" -> Promise.success(unit());
                                                       case "stop" -> stopOf(id).map(_ -> StopReport.clean());
                                                       case "dhtMarkerCheck" -> Promise.<Unit> promise();
                                                       case "self" -> id;
                                                       case "isReady", "isLeader" -> false;
                                                       case "leader" -> Option.empty();
                                                       case "toString" -> "fake(" + id.id() + ")";
                                                       case "hashCode" -> System.identityHashCode(proxy);
                                                       case "equals" -> proxy == args[0];
                                                       default -> throw new UnsupportedOperationException("fake AetherNode does not answer " + method.getName());
                                                   });
    }

    private Promise<Unit> stopOf(NodeId id) {
        return id.id().equals(SLOW)
               ? slowStop
               : Promise.success(unit());
    }
}
