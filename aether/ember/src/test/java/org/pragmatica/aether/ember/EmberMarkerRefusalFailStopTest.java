// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.StopReport;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.storage.EncryptionError;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.testing.PollUntil.pollUntil;

/// #4216, C-D6-1.am4: the filter both Ember fail-stop observers share (the cluster start's abortStart signal and the
/// per-node exit of a held-back, added or relaunched node). `start()` no longer carries the marker refusal
/// (C-D6-1.am2), so a terminal refusal must reach the fail-stop through the check's own promise; a check still retrying
/// (the promise pending, the node only not ready) and a stop's abandon must not.
class EmberMarkerRefusalFailStopTest {
    private static final String HELD_ID = "mr-1";
    private static final TimeSpan SETTLED = TimeSpan.timeSpan(10).seconds();
    private static final int BASE_PORT = EmberTestPorts.POOL_FIRST;
    private static final int BASE_MGMT_PORT = EmberTestPorts.POOL_FIRST + 100;

    @Test
    void onMarkerRefusal_failStopsWithTheRefusal_whenTheMarkerCheckRefuses() throws InterruptedException {
        var failStoppedWith = new AtomicReference<Cause>();
        var failStopped = new CountDownLatch(1);
        var check = Promise.<Unit> promise();
        var refusal = new EncryptionError.EncryptedTierRequiresKeyring("artifacts", "k1");

        EmberCluster.onMarkerRefusal(check, cause -> record(cause, failStoppedWith, failStopped));
        assertNull(failStoppedWith.get(), "C-D6-1.am4: a check still retrying (only not ready) must not fail-stop");
        check.fail(refusal);

        assertTrue(failStopped.await(10, TimeUnit.SECONDS),
                   "C-D6-1.am4: a terminal marker refusal must fail-stop the node; a node left not-ready only fails this");
        assertEquals(refusal.message(), failStoppedWith.get().message(), "C-D6-1.am4: the fail-stop carries the refusal text");
    }

    @Test
    void onMarkerRefusal_doesNotFailStop_whenTheCheckWasAbandonedByAStop() throws InterruptedException {
        var failStoppedWith = new AtomicReference<Cause>();
        var failStopped = new CountDownLatch(1);
        var check = Promise.<Unit> promise();

        EmberCluster.onMarkerRefusal(check, cause -> record(cause, failStoppedWith, failStopped));
        // Event handlers of one promise run in registration order inside one task: the probe registered after
        // onMarkerRefusal runs once the refusal handler has decided, which is the positive control for the absence below.
        var handlersRan = new CountDownLatch(1);

        check.onFailure(cause -> handlersRan.countDown());
        check.fail(new EncryptionError.DhtMarkerCheckAbandoned("artifacts"));

        assertTrue(handlersRan.await(10, TimeUnit.SECONDS), "control: the failure reached the handlers registered on the check");
        assertEquals(1L, failStopped.getCount(), "a stop's abandon is the cluster's own stop, not a refusal");
        assertNull(failStoppedWith.get());
    }

    /// The per-node exit itself, through the real held-back registration ([EmberCluster#startHeldBackNodes] ->
    /// `registerStartedHeldBackNode` -> `failStopOnMarkerRefusal`): a refused node is unregistered and exits
    /// [EmberCluster#MAIN_EXIT_WITH_ERROR], as `Main#exitWithError` exits a process. A node left registered and `JOINING`
    /// (the exit dropped from `exitRefusedNode`) has no exit code and fails this.
    @Test
    @Timeout(30)
    void heldBackNode_exitsWithError_andIsUnregistered_whenItsMarkerCheckRefuses() throws InterruptedException {
        var cluster = emberCluster(3, BASE_PORT, BASE_MGMT_PORT, "mr");
        var check = Promise.<Unit> promise();

        cluster.adoptHeldBackNode(HELD_ID, fakeNode(nodeId(HELD_ID).unwrap(), check));
        assertTrue(cluster.startHeldBackNodes().await(SETTLED).isSuccess(), "the held-back fake starts");
        assertTrue(cluster.getNode(HELD_ID).isPresent(), "PRECONDITION: the started node is registered");

        check.fail(new EncryptionError.EncryptedTierRequiresKeyring("artifacts", "k1"));

        assertTrue(awaitExit(cluster), "C-D6-1.am4: a terminal marker refusal must exit the node; a node left JOINING fails this");
        assertEquals(Option.some(EmberCluster.MAIN_EXIT_WITH_ERROR), cluster.exitCodeOf(HELD_ID), "C-D6-1.am4: a non-zero exit");
        assertFalse(cluster.getNode(HELD_ID).isPresent(), "C-D6-1.am4: the refused node is unregistered");
    }

    private static boolean awaitExit(EmberCluster cluster) {
        return pollUntil(() -> cluster.exitCodeOf(HELD_ID).isPresent(),
                         Boolean::booleanValue,
                         Duration.ofSeconds(10),
                         Duration.ofMillis(50)).met();
    }

    /// Starts at once and answers `dhtMarkerCheck()` with the test's scripted check; anything else the path touches answers,
    /// the rest throws.
    private static AetherNode fakeNode(NodeId id, Promise<Unit> check) {
        return (AetherNode) Proxy.newProxyInstance(AetherNode.class.getClassLoader(),
                                                   new Class<?>[]{AetherNode.class},
                                                   (proxy, method, args) -> switch (method.getName()) {
            case "start" -> Promise.success(unit());
            case "dhtMarkerCheck" -> check;
            case "stop" -> Promise.success(StopReport.clean());
            case "self" -> id;
            case "isReady", "isLeader" -> false;
            case "leader" -> Option.empty();
            case "toString" -> "fake(" + id.id() + ")";
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> proxy == args[0];
            default -> throw new UnsupportedOperationException("fake AetherNode does not answer " + method.getName());
        });
    }

    private static void record(Cause cause, AtomicReference<Cause> failStoppedWith, CountDownLatch failStopped) {
        failStoppedWith.set(cause);
        failStopped.countDown();
    }
}
