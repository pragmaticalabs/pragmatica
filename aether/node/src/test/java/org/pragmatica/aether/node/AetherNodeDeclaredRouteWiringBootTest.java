// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.http.DeclaredRouteView;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeclaredRouteKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeclaredRouteValue;
import org.pragmatica.aether.slice.kvstore.RouteState;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.config.ConfigService;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.TlsConfig;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;

/// #3389: pins the `AetherNode` WIRING of the declared-route table into the app-http server -- `DeclaredRouteKey` put and remove
/// notifications -> `appHttpServer::onDeclaredRoutePut` / `onDeclaredRouteRemove` in `collectRouteEntries`. `DeclaredRouteLookupTest` hand-calls
/// the listener methods, so a deleted wiring line (or one registered for another key class) left it green while every node answered 404 for a
/// route that is still loading.
///
/// A real self-forming single-node cluster (the #858 boot shape). A committed notification is routed on the node's bus; the server's private
/// declared-route view (read by reflection, as `AetherNodeUploadStorageWiringBootTest` reads `uploadIngest`) shows whether it arrived. One test
/// per wiring line: the remove test puts the row first, so it also fails when only the put line is gone, but the put test names which.
class AetherNodeDeclaredRouteWiringBootTest {
    /// #1276: node storage lives here, never under the machine-global `/data/aether/...` default.
    @TempDir
    Path tempDir;

    private static final TimeSpan START_BOUND = timeSpan(30).seconds();
    private static final Duration STEP_BOUND = Duration.ofSeconds(20);
    private static final Artifact ARTIFACT = Artifact.artifact("org.example.d3389:orders:1.0.0").unwrap();
    private static final DeclaredRouteKey KEY = DeclaredRouteKey.declaredRouteKey(ARTIFACT, "GET", "/orders/{id}").unwrap();
    private static final DeclaredRouteValue ROW = DeclaredRouteValue.declaredRouteValue("org.example.d3389:app:1.0.0",
                                                                                         "attempt-1",
                                                                                         RouteState.Declared.declared());

    private AetherNode node;

    @AfterEach
    void tearDown() {
        if (node != null) {
            node.stop()
                .await(timeSpan(10).seconds())
                .onFailure(cause -> {});
        }

        ConfigService.clear();
        ResourceProvider.clear();
    }

    @Test
    @Timeout(value = 120, unit = SECONDS)
    void committedDeclaredRoutePut_reachesTheServersView_throughTheNodesRouter() throws Exception {
        var view = bootedNodesView();

        assertThat(view.statesOf("GET", "/orders/17")).as("control: nothing is declared before the put is routed").isEmpty();

        node.route(new ValuePut<>(new KVCommand.Put<>(KEY, ROW), Option.none()));

        await().atMost(STEP_BOUND)
               .untilAsserted(() -> assertThat(view.statesOf("GET", "/orders/17")).as("a DeclaredRouteKey put routed on the node's bus must reach the server")
                                                                                   .containsExactly(ROW.state()));
    }

    @Test
    @Timeout(value = 120, unit = SECONDS)
    void committedDeclaredRouteRemove_reachesTheServersView_throughTheNodesRouter() throws Exception {
        var view = bootedNodesView();

        node.route(new ValuePut<>(new KVCommand.Put<>(KEY, ROW), Option.none()));
        await().atMost(STEP_BOUND).until(() -> !view.statesOf("GET", "/orders/17").isEmpty());

        node.route(new ValueRemove<>(new KVCommand.Remove<>(KEY), Option.some(ROW)));

        await().atMost(STEP_BOUND)
               .untilAsserted(() -> assertThat(view.statesOf("GET", "/orders/17")).as("a DeclaredRouteKey removal routed on the node's bus must reach the server")
                                                                                   .isEmpty());
    }

    /// The worker half of the wiring ruling (#3389, ruling (5)): `collectRouteEntries` is one builder for every role, and a worker's replica carries the
    /// key, so a worker's committed declared-route rows reach its server too. The node is booted as a worker (`role=worker` on its own roster entry, the
    /// same test `AetherNode.configuredWorker` applies), and the control asserts it is one. A lone worker never completes `start()`: its SWIM announce is
    /// held until a core commits its activation directive ("worker-assignment-overdue" in the boot log), and the core its roster names does not run. The wiring under
    /// test is assembled by the factory and `start()` is issued, so the test does not await a start that no single node can finish.
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void worker_committedDeclaredRoutePutAndRemove_reachTheServersView_throughTheNodesRouter() throws Exception {
        var view = bootedNodesView(Map.of(NodeInfo.LABEL_ROLE, "worker"));

        assertThat(view.statesOf("GET", "/orders/17")).as("control: nothing is declared before the put is routed").isEmpty();

        node.route(new ValuePut<>(new KVCommand.Put<>(KEY, ROW), Option.none()));

        await().atMost(STEP_BOUND)
               .untilAsserted(() -> assertThat(view.statesOf("GET", "/orders/17")).as("a DeclaredRouteKey put routed on a worker's bus must reach its server")
                                                                                   .containsExactly(ROW.state()));

        node.route(new ValueRemove<>(new KVCommand.Remove<>(KEY), Option.some(ROW)));

        await().atMost(STEP_BOUND)
               .untilAsserted(() -> assertThat(view.statesOf("GET", "/orders/17")).as("a DeclaredRouteKey removal routed on a worker's bus must reach its server")
                                                                                   .isEmpty());
    }

    private DeclaredRouteView bootedNodesView() throws Exception {
        return bootedNodesView(Map.of());
    }

    private DeclaredRouteView bootedNodesView(Map<String, String> labels) throws Exception {
        var config = minimalConfig(tempDir, labels);

        assertThat(AetherNode.configuredWorker(config)).as("control: the booted node is a worker exactly when its roster entry says so")
                                                       .isEqualTo(labels.containsKey(NodeInfo.LABEL_ROLE));
        node = AetherNode.aetherNode(config, () -> {})
                         .onFailure(cause -> fail("boot must succeed: " + cause.message()))
                         .unwrap();
        var started = node.start();

        if (!AetherNode.configuredWorker(config)) {
            started.await(START_BOUND)
                   .onFailure(cause -> fail("start() must succeed: " + cause.message()));
        }

        var server = node.appHttpServer();
        var field = server.getClass().getDeclaredField("declaredRoutes");

        field.setAccessible(true);

        return (DeclaredRouteView) field.get(server);
    }

    /// The #858 single-node boot fixture: `self` in `coreNodes`, mutual self-signed QUIC TLS, management
    /// and app HTTP off.
    private static AetherNodeConfig minimalConfig(Path storageRoot, Map<String, String> labels) {
        var self = NodeId.nodeId("declared-route-wiring-boot-" + UUID.randomUUID()).unwrap();
        var selfInfo = NodeInfo.nodeInfo(self, nodeAddress("localhost", ClusterTestPorts.freeClusterPort()).unwrap(), labels);

        return AetherNodeConfig.builder()
                                .self(self)
                                .coreNodes(roster(selfInfo))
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

    /// A worker whose roster names no core is refused at boot (#4810), so the worker's roster carries one that nobody runs.
    private static List<NodeInfo> roster(NodeInfo selfInfo) {
        return selfInfo.labels().containsKey(NodeInfo.LABEL_ROLE)
               ? List.of(selfInfo,
                         NodeInfo.nodeInfo(NodeId.nodeId("absent-core").unwrap(),
                                           nodeAddress("localhost", ClusterTestPorts.freeClusterPort()).unwrap(),
                                           Map.of(NodeInfo.LABEL_ROLE, "core")))
               : List.of(selfInfo);
    }
}
