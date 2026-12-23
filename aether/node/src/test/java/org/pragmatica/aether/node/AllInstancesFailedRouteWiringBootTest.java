// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.config.ConfigService;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.aether.invoke.SliceFailureEvent.AllInstancesFailed;
import org.pragmatica.aether.invoke.SliceFailureEvent.AllInstancesFailureEnded;
import org.pragmatica.aether.invoke.SliceFailureEvent.Ending;
import org.pragmatica.aether.slice.MethodName;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.fail;


/// #4061: pins the `AetherNode` routes of both ends of an all-instances-failed episode into `AlertManager`. The
/// detector and the manager are tested by hand-calling them, so a deleted route entry would leave those green.
class AllInstancesFailedRouteWiringBootTest {
    /// #1276: node storage lives here, never under the machine-global `/data/aether/...` default.
    @TempDir
    Path tempDir;

    private static final TimeSpan START_BOUND = timeSpan(30).seconds();
    private static final Duration STEP_BOUND = Duration.ofSeconds(20);
    private static final Artifact ARTIFACT = Artifact.artifact("org.example.i4061:failed:1.0.0").unwrap();
    private static final MethodName METHOD = MethodName.methodName("doSomething").unwrap();

    private AetherNode node;

    @AfterEach
    void tearDown() {
        if (node != null) {
            node.stop().await(timeSpan(10).seconds()).onFailure(cause -> {});
        }

        ConfigService.clear();
        ResourceProvider.clear();
    }

    @Test
    @Timeout(value = 120, unit = SECONDS)
    void bothEndsOfTheEpisode_reachTheAlertManager_throughTheNodesRouter() {
        node = AetherNode.aetherNode(minimalConfig(tempDir),
                                     () -> {})
                         .onFailure(cause -> fail("boot must succeed: " + cause.message()))
                         .unwrap();
        node.start().await(START_BOUND).onFailure(cause -> fail("start() must succeed: " + cause.message()));
        node.route(AllInstancesFailed.allInstancesFailed("all-instances-failed:" + ARTIFACT.asString(),
                                                         ARTIFACT,
                                                         METHOD,
                                                         Option.none(),
                                                         List.of()));
        await().atMost(STEP_BOUND)
             .untilAsserted(() -> assertThat(node.alertManager().getActiveSliceFailureAlerts()).hasSize(1));
        node.route(AllInstancesFailureEnded.allInstancesFailureEnded(ARTIFACT, METHOD, Ending.SERVING_AGAIN));
        await().atMost(STEP_BOUND)
             .untilAsserted(() -> assertThat(node.alertManager().getActiveSliceFailureAlerts()).isEmpty());
    }

    /// A booted node shows a removal's effect only after the detector saw real failing metrics, so the two routes into
    /// the detector are pinned in the assembly source.
    @Test
    void sliceTargetNotifications_areRoutedToTheDetector() {
        var code = AssemblySource.stripped();

        assertThat(code).containsOnlyOnce(".onPut(AetherKey.SliceTargetKey.class,allInstancesFailedDetector::onSliceTargetPut)");
        assertThat(code).containsOnlyOnce(".onRemove(AetherKey.SliceTargetKey.class,allInstancesFailedDetector::onSliceTargetRemove)");
    }

    /// The #858 single-node boot fixture: `self` in `coreNodes`, mutual self-signed QUIC TLS, management
    /// and app HTTP off.
    private static AetherNodeConfig minimalConfig(Path storageRoot) {
        var self = NodeId.nodeId("all-failed-route-boot-" + UUID.randomUUID()).unwrap();
        var selfInfo = NodeInfo.nodeInfo(self,
                                         nodeAddress("localhost", ClusterTestPorts.freeClusterPort()).unwrap());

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
                               .configProvider(Option.none())
                               .environment(Option.none())
                               .managementHttpProtocol(HttpProtocol.H1)
                               .storageConfig(HermeticStorage.nodeStorageIn(storageRoot, false))
                               .build();
    }
}
