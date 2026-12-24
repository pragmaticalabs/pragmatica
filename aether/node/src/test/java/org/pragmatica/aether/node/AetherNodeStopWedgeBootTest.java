// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.config.ConfigService;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.net.tcp.TlsConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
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

    private void assertStopSettlesWithinTheBudget() {
        var startedAt = System.nanoTime();
        var result = node.stop().await(timeSpan(AetherNode.STOP_BUDGET.millis() + 10_000L).millis());
        var tookNanos = System.nanoTime() - startedAt;

        assertThat(result.isSuccess()).as("the stop completes, with the held stage reported: %s", result).isTrue();
        assertThat(tookNanos).as("the stop settled within the declared stop budget %s, took %d ms", AetherNode.STOP_BUDGET, tookNanos / 1_000_000L)
                             .isLessThanOrEqualTo(AetherNode.STOP_BUDGET.nanos());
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
