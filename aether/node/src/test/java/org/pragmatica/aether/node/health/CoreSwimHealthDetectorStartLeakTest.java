// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.health;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.pragmatica.aether.node.ClusterTestPorts;
import org.pragmatica.aether.node.SharedPortFixture;
import org.pragmatica.aether.node.health.fsm.SwimHealthState;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.swim.GossipEncryptor;
import org.pragmatica.swim.SwimError;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #1308 — the ways a start() could leave the SWIM transport attached with nothing owning it. All
/// drive a REAL detector on a REAL shared UDP port (#3899); the gated `afterBind` seam holds the start between
/// the attach and the protocol, and "released" is measured by the port holding no receiver.
class CoreSwimHealthDetectorStartLeakTest {
    private static final NodeId SELF = new NodeId("node-1");
    private static final NodeId PEER = new NodeId("node-2");

    @Test
    void stop_whileStarting_detachesFromThePortOnceTheInFlightStartCompletes() throws Exception {
        var clusterPort = ClusterTestPorts.freeClusterPort();
        var detector = detectorFor(clusterPort);
        var reachedBind = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        try (var shared = SharedPortFixture.boundOn(clusterPort)) {
            detector.afterBindForTest(() -> holdUntilReleased(reachedBind, release));

            var start = CompletableFuture.supplyAsync(() -> detector.start(Option.some(shared.port()), GossipEncryptor.none())
                                                                    .await());

            assertThat(reachedBind.await(10, TimeUnit.SECONDS)).as("start() must reach the attached-transport gate").isTrue();
            assertThat(detector.lifecycleState()).isInstanceOf(SwimHealthState.Starting.class);

            detector.stop();

            assertThat(detector.lifecycleState()).isInstanceOf(SwimHealthState.Stopped.class);

            release.countDown();
            start.get(10, TimeUnit.SECONDS);

            assertThat(detector.lifecycleState())
                .as("a start that lost the race to stop() must not revive the detector")
                .isInstanceOf(SwimHealthState.Stopped.class);
            assertThat(shared.port().hasReceiver())
                .as("the shared port must hold no SWIM receiver when stop() arrived during Starting")
                .isFalse();
        }
    }

    /// #4329 on the shared port (#3899): a node stop stops the detector first and closes the QUIC server's socket later, without
    /// waiting for a start still in flight. The late start then owns a protocol on a closed socket; it must still leave no receiver.
    @Test
    void stop_whileStarting_andTheSharedSocketClosedMeanwhile_leavesNoReceiver() throws Exception {
        var clusterPort = ClusterTestPorts.freeClusterPort();
        var detector = detectorFor(clusterPort);
        var reachedBind = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        try (var shared = SharedPortFixture.boundOn(clusterPort)) {
            detector.afterBindForTest(() -> holdUntilReleased(reachedBind, release));

            var start = CompletableFuture.supplyAsync(() -> detector.start(Option.some(shared.port()), GossipEncryptor.none())
                                                                    .await());

            assertThat(reachedBind.await(10, TimeUnit.SECONDS)).as("start() must reach the attached-transport gate").isTrue();
            assertThat(shared.port().hasReceiver()).as("control: the start is attached while it is held").isTrue();

            detector.stop();
            shared.close();
            release.countDown();
            start.get(10, TimeUnit.SECONDS);

            assertThat(detector.lifecycleState()).isInstanceOf(SwimHealthState.Stopped.class);
            assertThat(shared.port().hasReceiver()).as("a closed shared port holds no SWIM receiver").isFalse();
            assertThat(shared.port().boundPort().isEmpty()).as("and publishes no channel").isTrue();
        }
    }

    /// The other side of the same window: the stop closed the socket BEFORE the start attached, so the start fails because of the
    /// stop. A failed start runs `failNode` (production: `Runtime.halt(2)`), which must not cut a graceful stop short.
    @Test
    void start_failingAfterStopWasRequested_isANoOpSuccess_soTheStoppingNodeIsNotFailed() throws Exception {
        var clusterPort = ClusterTestPorts.freeClusterPort();
        var detector = detectorFor(clusterPort);

        try (var shared = SharedPortFixture.boundOn(clusterPort)) {
            detector.afterBindForTest(() -> stopThenFail(detector));

            var started = detector.start(Option.some(shared.port()), GossipEncryptor.none())
                                  .await();

            assertThat(started.isSuccess()).as("a start that fails under a stop is a no-op success, got %s", started).isTrue();
            assertThat(detector.lifecycleState()).isInstanceOf(SwimHealthState.Stopped.class);
            assertThat(shared.port().hasReceiver()).as("and it leaves no receiver").isFalse();
        }
    }

    @Test
    void start_failingAfterASuccessfulAttach_detachesFromThePort() throws Exception {
        var clusterPort = ClusterTestPorts.freeClusterPort();
        var detector = detectorFor(clusterPort);

        try (var shared = SharedPortFixture.boundOn(clusterPort)) {
            detector.afterBindForTest(() -> Causes.cause("injected post-bind failure").result());

            var started = detector.start(Option.some(shared.port()), GossipEncryptor.none())
                                  .await();

            assertThat(started.isFailure()).as("start() result %s", started).isTrue();
            assertThat(detector.lifecycleState()).isInstanceOf(SwimHealthState.Stopped.class);
            assertThat(shared.port().hasReceiver())
                .as("the shared port must hold no SWIM receiver when start() fails after attaching")
                .isFalse();
        }
    }

    @Test
    void stop_beforeStart_aLaterStartNeverAttachesToThePort() throws Exception {
        var clusterPort = ClusterTestPorts.freeClusterPort();
        var detector = detectorFor(clusterPort);

        try (var shared = SharedPortFixture.boundOn(clusterPort)) {
            detector.stop();
            detector.start(Option.some(shared.port()), GossipEncryptor.none())
                    .await();

            assertThat(detector.lifecycleState())
                .as("a stop that beat the first start is terminal")
                .isNotInstanceOf(SwimHealthState.Starting.class)
                .isNotInstanceOf(SwimHealthState.Running.class);
            assertThat(shared.port().hasReceiver())
                .as("the shared port must hold no SWIM receiver after stop() preceded start()")
                .isFalse();
        }
    }

    /// The refusal happens before any transport exists: a start that tried to attach would leave a receiver on the port
    /// (the `isClosed()`-false mutation shows exactly that). It succeeds as a no-op instead.
    @Test
    void start_afterStopBeforeStart_isRefusedWithoutAttaching() throws Exception {
        var clusterPort = ClusterTestPorts.freeClusterPort();
        var detector = detectorFor(clusterPort);

        detector.stop();

        try (var shared = SharedPortFixture.boundOn(clusterPort)) {
            var started = detector.start(Option.some(shared.port()), GossipEncryptor.none())
                                  .await();

            assertThat(started.isSuccess()).as("a refused start is a no-op success, got %s", started).isTrue();
            assertThat(shared.port().hasReceiver()).as("a refused start attaches nothing").isFalse();
        }

        assertThat(detector.isClosed()).isTrue();
        assertThat(detector.transportCreationsForTest()).as("a refused start must not even build a transport").isZero();
    }

    /// A start is judged by ITS OWN fate, not by the state a newer start put the detector in: start 1 is stopped in flight, start 2
    /// begins, and only then start 1 fails. The stale failure must neither fail the node nor end start 2.
    @Test
    void start_failingAfterAStopAndANewerStart_neitherFailsNorEndsTheNewerStart() throws Exception {
        staleStartSettlesUnderANewerOne(SwimError.General.TRANSPORT_NOT_STARTED.result());
    }

    /// The twin of the failure above: the stale start SUCCEEDS. Its protocol belongs to nobody and must not be adopted as start 2's.
    @Test
    void start_succeedingAfterAStopAndANewerStart_isNotAdoptedByTheNewerStart() throws Exception {
        staleStartSettlesUnderANewerOne(Result.unitResult());
    }

    private static void staleStartSettlesUnderANewerOne(Result<Unit> staleOutcome) throws Exception {
        var clusterPort = ClusterTestPorts.freeClusterPort();
        var detector = detectorFor(clusterPort);
        var staleAttached = new CountDownLatch(1);
        var releaseStale = new CountDownLatch(1);
        var newerAttached = new CountDownLatch(1);
        var releaseNewer = new CountDownLatch(1);

        try (var shared = SharedPortFixture.boundOn(clusterPort)) {
            detector.afterBindForTest(() -> holdUntilReleased(staleAttached, releaseStale).flatMap(_ -> staleOutcome));
            var stale = startAsync(detector, shared);

            assertThat(staleAttached.await(10, TimeUnit.SECONDS)).as("control: start 1 is in flight").isTrue();
            detector.stop();
            detector.afterBindForTest(() -> holdUntilReleased(newerAttached, releaseNewer));
            var newer = startAsync(detector, shared);

            assertThat(newerAttached.await(10, TimeUnit.SECONDS)).as("control: start 2 is in flight").isTrue();
            releaseStale.countDown();

            var staleResult = stale.get(10, TimeUnit.SECONDS);

            assertThat(staleResult.isSuccess()).as("start 1 was stopped, so it fails nobody, got %s", staleResult).isTrue();
            assertThat(detector.lifecycleState()).as("start 2 is still the one in flight").isInstanceOf(SwimHealthState.Starting.class);

            releaseNewer.countDown();

            var newerResult = newer.get(10, TimeUnit.SECONDS);

            assertThat(newerResult.isSuccess()).as("start 2 succeeds, got %s", newerResult).isTrue();
            assertThat(detector.isRunning()).as("and it owns the running detector").isTrue();
            assertThat(shared.port().hasReceiver()).as("with its receiver attached").isTrue();
        } finally {
            detector.stop();
        }
    }

    private static CompletableFuture<Result<Unit>> startAsync(CoreSwimHealthDetector detector, SharedPortFixture shared) {
        return CompletableFuture.supplyAsync(() -> detector.start(Option.some(shared.port()), GossipEncryptor.none())
                                                           .await());
    }

    private static Result<Unit> stopThenFail(CoreSwimHealthDetector detector) {
        detector.stop();

        return SwimError.General.TRANSPORT_NOT_STARTED.result();
    }

    private static Result<Unit> holdUntilReleased(CountDownLatch reached, CountDownLatch release) {
        reached.countDown();

        try {
            release.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        return Result.unitResult();
    }

    private static CoreSwimHealthDetector detectorFor(int clusterPort) {
        var self = NodeInfo.nodeInfo(SELF,
                                     NodeAddress.nodeAddress("127.0.0.1", clusterPort)
                                                .unwrap());
        var peer = NodeInfo.nodeInfo(PEER, NodeAddress.nodeAddress("127.0.0.2", 9001).unwrap());
        var topology = new TopologyConfig(SELF, 2, timeSpan(1).seconds(), timeSpan(10).seconds(), List.of(self, peer));

        return CoreSwimHealthDetector.coreSwimHealthDetector(MessageRouter.mutable(),
                                                             topology,
                                                             Mockito.mock(Serializer.class),
                                                             Mockito.mock(Deserializer.class));
    }
}
