// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.function.Function;

import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.deployment.wiring.NodeFsmInterpreter;
import org.pragmatica.aether.node.deployment.DeploymentWiring;
import org.pragmatica.aether.node.deployment.Fsm2System;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.config.ConfigService;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.testlogging.LogCapture;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;

/// #4232 (C-4232-STOP): a stop whose deployment wiring close, or whose cluster node stop, never returns settles inside the node's declared stop
/// budget ([AetherNode#STOP_BUDGET]), which Ember's and `Main`'s bounds derive from. The stage's wait is stood in by a hold the test releases itself
/// ([AetherNode#holdStop], no sleep injects the delay), so only the stage's own bound ends the stop's wait for it. The cluster node row is the
/// killer of the mutant that drops its `.timeout` (it passes while the bound is in place).
class AetherNodeStopWedgeBootTest {
    @TempDir
    Path tempDir;

    private AetherNode node;
    private final CountDownLatch held = new CountDownLatch(1);

    @AfterEach
    void tearDown() {
        held.countDown();
        Option.option(node).onPresent(AetherNodeStopWedgeBootTest::settled);
        ConfigService.clear();
        ResourceProvider.clear();
    }

    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_withADeploymentWiringCloseThatNeverReturns_settlesWithinTheDeclaredStopBudget() {
        bootAndStart();
        node.holdStop(AetherNode.StopStage.DEPLOYMENT_WIRING, held);

        assertStopSettlesWithinTheBudget();
    }

    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_withAClusterNodeStopThatNeverResolves_settlesWithinTheDeclaredStopBudget() {
        bootAndStart();
        node.holdStop(AetherNode.StopStage.CLUSTER_NODE, held);

        assertStopSettlesWithinTheBudget();
    }

    /// #4259: the FSM2 close ends with the stop. A node consumer really stuck inside an item (no stage is held) holds the close until its bound; the
    /// close's own thread has ended when `stop()` returns, and the report names the wiring.
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_withAStalledNodeFsmConsumer_leavesNoWiringCloseBehind_andNamesTheWiring() {
        bootAndStart();
        stallConsumer(system -> system.nodeInterpreter().drain());

        try (var logs = LogCapture.capture(DeploymentWiring.class, Level.ALL, false)) {
            var report = assertStopSettlesWithinTheBudget();

            assertThat(report.summary()).as("the report names the wiring's close").contains("deployment wiring");
            assertThat(logs.entries()).as("the wiring's close has ended when stop() returns")
                                      .anySatisfy(line -> assertThat(line.message()).contains("Deployment wiring stopped"));
        }
    }

    /// #4259: the cluster interpreter is closed twice on the stop path (the wiring's close, then the leader deactivation behind the config feed
    /// release). Neither waits the interpreter's own `FsmRuntime.STOP_WAIT_MS`, which no term of the budget covers.
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_withAStalledClusterFsmConsumer_neverWaitsTheInterpretersOwnBound() {
        bootAndStart();
        stallConsumer(system -> system.clusterInterpreter().drain());

        try (var logs = LogCapture.capture(NodeFsmInterpreter.class.getSuperclass(), Level.ALL, false)) {
            var report = assertStopSettlesWithinTheBudget();

            assertThat(report.summary()).as("the report names the wiring's close").contains("deployment wiring");
            assertThat(logs.entries()).anySatisfy(line -> assertThat(line.message()).contains("deployment-fsm-stop-timeout deploy-fsm-cluster"));
            assertThat(logs.entries()).noneSatisfy(line -> assertThat(line.message()).contains("within " + NodeFsmInterpreter.STOP_WAIT_MS + " ms"));
        }
    }

    /// C-4259-DRAIN: the `SUSPEND` drain runs on the stop's caller, so the call itself lasts as long as the drain does. It gets what the backup branch
    /// leaves of its time (the flush and the reap, less the wiring's close and the components), never the interpreter's own 10 s.
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_withAStalledNodeFsmConsumer_drainsNoLongerThanTheBackupBranchLeavesIt() {
        bootAndStart();
        stallConsumer(system -> system.nodeInterpreter().drain());
        var left = AetherNode.BACKUP_STOP_FLUSH_BOUND.millis() + AetherNode.BACKUP_STOP_REAP_BOUND.millis()
                   - AetherNode.DEPLOYMENT_WIRING_STOP_BOUND.millis()
                   - Math.max(AetherNode.SEALER_STOP_FLUSH_BOUND.millis(), AetherNode.COMPONENT_TEARDOWN_STOP_BOUND.millis());
        var startedAt = System.nanoTime();
        var stopping = node.stop();
        var heldCaller = Duration.ofNanos(System.nanoTime() - startedAt);

        assertThat(heldCaller).as("the drain held the stop's caller").isLessThan(Duration.ofMillis(left + 2_000L));
        assertThat(stopping.await(timeSpan(AetherNode.STOP_BUDGET.millis() + 10_000L).millis()).isSuccess()).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).as("the whole stop").isLessThanOrEqualTo(Duration.ofNanos(AetherNode.STOP_BUDGET.nanos()));
    }

    /// Stalls the consumer that resolves `marker`: a transformation of the marker's promise runs on the thread that resolves it. A marker the consumer
    /// reached before the transformation was attached runs it here instead and is passed over, so another one is queued.
    private void stallConsumer(Function<Fsm2System, Promise<Unit>> marker) {
        var stalled = new CountDownLatch(1);
        var system = node.deploymentWiring().system().unwrap();

        await().alias("an FSM consumer is stalled inside an item").atMost(Duration.ofSeconds(20)).until(() -> {
            marker.apply(system).map(unit -> stallOnConsumer(stalled, unit));

            return stalled.await(50, MILLISECONDS);
        });
    }

    private Unit stallOnConsumer(CountDownLatch stalled, Unit unit) {
        if (Thread.currentThread().getName().startsWith("deploy-fsm-")) {
            stalled.countDown();
            Result.lift(Causes::fromThrowable, () -> held.await()).onFailure(cause -> fail(cause.message()));
        }

        return unit;
    }

    private StopReport assertStopSettlesWithinTheBudget() {
        var startedAt = System.nanoTime();
        var result = node.stop().await(timeSpan(AetherNode.STOP_BUDGET.millis() + 10_000L).millis());
        var tookNanos = System.nanoTime() - startedAt;

        assertThat(result.isSuccess()).as("the stop completes, with the held stage reported: %s", result).isTrue();
        assertThat(tookNanos).as("the stop settled within the declared stop budget %s, took %d ms", AetherNode.STOP_BUDGET, tookNanos / 1_000_000L)
                             .isLessThanOrEqualTo(AetherNode.STOP_BUDGET.nanos());

        return result.unwrap();
    }

    private static void settled(AetherNode node) {
        node.stop().await(timeSpan(AetherNode.STOP_BUDGET.millis() + 10_000L).millis());
    }

    private void bootAndStart() {
        node = AetherNode.aetherNode(config(), () -> {})
                         .onFailure(cause -> fail("boot must succeed: " + cause.message()))
                         .unwrap();
        node.start().await(timeSpan(30).seconds()).onFailure(cause -> fail("start must succeed: " + cause.message()));
    }

    private AetherNodeConfig config() {
        var self = NodeId.nodeId("stop-wedge-boot-test").unwrap();
        var selfInfo = NodeInfo.nodeInfo(self, nodeAddress("localhost", ClusterTestPorts.freeClusterPort()).unwrap());

        return AetherNodeConfig.builder()
                                .self(self)
                                .coreNodes(List.of(selfInfo))
                                .managementPort(AetherNodeConfig.MANAGEMENT_DISABLED)
                                .sliceConfig(SliceConfig.sliceConfig())
                                .artifactRepo(DHTConfig.FULL)
                                .coreMax(1)
                                .appHttp(AppHttpConfig.appHttpConfig())
                                .tls(Option.none())
                                .quicTls(TlsConfig.selfSignedMutual())
                                .certificateProvider(Option.none())
                                .configProvider(Option.some(ConfigurationProvider.builder().build()))
                                .environment(Option.none())
                                .managementHttpProtocol(HttpProtocol.H1)
                                .storageConfig(HermeticStorage.nodeStorageIn(tempDir, false))
                                .build();
    }
}
