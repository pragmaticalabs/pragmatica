// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.api.ObservabilityConfigRegistry;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.SecurityMode;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.cluster.node.MemberNode;
import org.pragmatica.cluster.node.SwitchableClusterNode;
import org.pragmatica.cluster.node.WorkerMemberNode;
import org.pragmatica.cluster.node.WorkerNodeError;
import org.pragmatica.cluster.node.WorkerWriteRefused;
import org.pragmatica.cluster.node.forward.ForwardApplyResponse;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.config.ConfigService;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.serialization.FrameworkCodecs;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.testing.PollUntil.pollUntil;

/// #4810, first step: a configured worker is assembled without a consensus engine. Every case reads the node that `AetherNode` really
/// assembled, so it pins which node object each writer was handed; how the two objects answer is pinned by `WorkerMemberNodeTest`.
///
/// Mutations: build the `RabiaNode` on a worker; hand one manager the forwarder; hand `LogLevelRegistry` the refusing node; add the
/// `ForwardApplyResponse` route in `DhtAssembly` on a worker too; drop the zero-core refusal of `WorkerClusterNode.assemble`.
class WorkerWithoutEngineBootTest {
    private static final NodeId ABSENT_CORE = new NodeId("core-seed");
    private static final Duration HTTP_BOUND = Duration.ofSeconds(60);

    @TempDir
    Path storageRoot;

    private AetherNode node;

    @AfterEach
    void tearDown() {
        if (node != null) {
            node.stop()
                .await(timeSpan(10).seconds())
                .onFailure(_ -> {});
        }

        ConfigService.clear();
        ResourceProvider.clear();
    }

    @Test
    void configuredWorker_isAssembledWithoutAnEngine_andHoldsNoVoters() throws ReflectiveOperationException {
        node = boot(MessageRouter.DelegateRouter.delegate(), AetherNodeConfig.MANAGEMENT_DISABLED);

        var cluster = clusterNode(node);

        assertThat(cluster).isInstanceOf(WorkerMemberNode.class)
                           .isNotInstanceOf(RabiaNode.class);
        assertThat(cluster.voterConfiguration()).as("no roster is seeded from the configuration: only a core's report installs one")
                                                .isEqualTo(Option.none());
    }

    @Test
    void clusterStateManagers_onAWorker_refuseEveryWriteAsNotApplied() throws ReflectiveOperationException {
        try (var capture = AssemblyObserver.capture()) {
            node = boot(MessageRouter.DelegateRouter.delegate(), ClusterTestPorts.freeTcpAndUdpPort());

            var alerts = node.alertManager();
            var config = node.dynamicConfigManager()
                             .unwrap();
            var observability = (ObservabilityConfigRegistry) field(capture.management(), "configRegistry");

            assertRefused("alert threshold set", alerts.setThreshold("cpu.usage", 0.5, 0.9));
            assertRefused("alert threshold remove", alerts.removeThreshold("cpu.usage"));
            assertRefused("config set", config.setConfig("k", "v"));
            assertRefused("node config set", config.setNodeConfig("k", "v", ABSENT_CORE));
            assertRefused("config remove", config.removeConfig("k"));
            assertRefused("node config remove", config.removeNodeConfig("k", ABSENT_CORE));
            assertRefused("observability set", observability.setConfig("org.example:slice", "call", true, true, false, false, 1));
            assertRefused("observability remove", observability.removeConfig("org.example:slice", "call"));
        }
    }

    /// `DeploymentManager` stops at its own leadership checks before it writes, so a call cannot show which node it holds.
    @Test
    void deploymentManager_onAWorker_holdsTheRefusingNode() throws ReflectiveOperationException {
        node = boot(MessageRouter.DelegateRouter.delegate(), AetherNodeConfig.MANAGEMENT_DISABLED);

        assertThat(field(node.deploymentManager(), "clusterNode")).isSameAs(clusterNode(node));
    }

    @Test
    void logLevelRegistry_onAWorker_writesThroughTheOneForwarder() throws ReflectiveOperationException {
        node = boot(MessageRouter.DelegateRouter.delegate(), AetherNodeConfig.MANAGEMENT_DISABLED);

        var switchable = (SwitchableClusterNode<?>) component(node, "switchableCluster");

        assertThat(field(node.logLevelRegistry(), "clusterNode")).isSameAs(switchable.current())
                                                                  .isNotSameAs(clusterNode(node));
    }

    /// Two handlers would complete one correlation map twice, or complete a map that nobody waits on.
    @Test
    void forwardedAnswers_onAWorker_haveExactlyOneHandler() throws ReflectiveOperationException {
        var router = MessageRouter.DelegateRouter.delegate();

        node = boot(router, AetherNodeConfig.MANAGEMENT_DISABLED);

        assertThat(handlers(router, ForwardApplyResponse.class)).hasSize(1);
    }

    @Test
    void workerWithoutACoreInItsRoster_isRefused() {
        var self = new NodeId("worker-no-core-" + UUID.randomUUID());

        AetherNode.aetherNode(config(self, List.of(info(self, "worker")), AetherNodeConfig.MANAGEMENT_DISABLED), () -> {})
                  .onSuccess(booted -> node = booted)
                  .onSuccess(_ -> fail("a worker that knows no core can reach no cluster and must not boot"))
                  .onFailure(cause -> assertThat(cause).isEqualTo(WorkerNodeError.NO_CORE_NODES));
    }

    /// `start()` is not awaited: a worker with no reachable core never completes it, and the management server listens before the cluster
    /// is joined. The body is asserted because other parts of the node answer 503 too.
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void configRoute_onAWorkerThatKnowsNoLeader_answers503NotApplied() {
        var port = ClusterTestPorts.freeTcpAndUdpPort();

        node = boot(MessageRouter.DelegateRouter.delegate(), port);
        node.start();

        var answer = pollUntil(() -> postConfig(port), Option::isPresent, HTTP_BOUND, Duration.ofMillis(200)).assertMet("the management server answers")
                                                                                                           .finalValue()
                                                                                                           .unwrap();

        assertThat(answer.statusCode()).as(answer.body())
                                       .isEqualTo(503);
        assertThat(answer.body()).contains("Not applied")
                                 .contains("none is known now");
    }

    /// The core in the roster never answers, so the forwarded level ends as an unknown outcome when the forwarder's own 30 s wait ends. That is
    /// not 503: a 503 invites a repeat of a write that may have been applied (ruling C-RHA2-L2 F).
    @Test
    @Timeout(value = 180, unit = SECONDS)
    void logLevelRoute_onAWorkerWithASilentCore_answers500UnknownOutcome() {
        var port = ClusterTestPorts.freeTcpAndUdpPort();

        node = boot(MessageRouter.DelegateRouter.delegate(), port);
        node.start();

        var answer = pollUntil(() -> postLogLevel(port), Option::isPresent, HTTP_BOUND.multipliedBy(2), Duration.ofMillis(200)).assertMet("the management server answers")
                                                                                                                             .finalValue()
                                                                                                                             .unwrap();

        assertThat(answer.statusCode()).as(answer.body())
                                       .isEqualTo(500);
        assertThat(answer.body()).contains(ABSENT_CORE.id())
                                 .contains("they may have been applied");
    }

    private static Option<HttpResponse<String>> postConfig(int port) {
        return post(port, "/api/v1/config", "{\"key\":\"k\",\"value\":\"v\"}");
    }

    private static Option<HttpResponse<String>> postLogLevel(int port) {
        return post(port, "/api/v1/logging/levels", "{\"logger\":\"org.example.silent\",\"level\":\"DEBUG\"}");
    }

    /// Empty while the server does not listen yet. The request waits longer than the forwarder does.
    private static Option<HttpResponse<String>> post(int port, String path, String body) {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                                 .header("Content-Type", "application/json")
                                 .timeout(HTTP_BOUND)
                                 .POST(HttpRequest.BodyPublishers.ofString(body))
                                 .build();

        try (var client = HttpClient.newHttpClient()) {
            return Option.some(client.send(request, HttpResponse.BodyHandlers.ofString()));
        } catch (IOException notListeningYet) {
            return Option.none();
        } catch (InterruptedException e) {
            Thread.currentThread()
                  .interrupt();

            throw new AssertionError(e);
        }
    }

    private static void assertRefused(String what, Promise<Unit> write) {
        var refusals = new ArrayList<Cause>();

        write.await(timeSpan(10).seconds())
             .onFailure(refusals::add);
        assertThat(refusals).as(what)
                            .singleElement()
                            .isInstanceOf(WorkerWriteRefused.class);
        assertThat(refusals.getFirst()
                           .message()).as(what)
                                      .startsWith("Not applied");
    }

    private AetherNode boot(MessageRouter.DelegateRouter router, int managementPort) {
        var self = new NodeId("worker-no-engine-" + UUID.randomUUID());

        return AetherNode.aetherNode(config(self, List.of(info(self, "worker"), info(ABSENT_CORE, "core")), managementPort),
                                     router,
                                     NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs()),
                                     () -> {},
                                     () -> {},
                                     () -> {},
                                     _ -> Option.none(),
                                     () -> Result.success(Unit.unit()))
                         .unwrap();
    }

    private static NodeInfo info(NodeId id, String role) {
        return NodeInfo.nodeInfo(id,
                                 NodeAddress.nodeAddress("localhost", ClusterTestPorts.freeClusterPort())
                                            .unwrap(),
                                 Map.of(NodeInfo.LABEL_ROLE, role));
    }

    private AetherNodeConfig config(NodeId self, List<NodeInfo> roster, int managementPort) {
        return AetherNodeConfig.builder()
                               .self(self)
                               .coreNodes(roster)
                               .managementPort(managementPort)
                               .sliceConfig(SliceConfig.sliceConfig())
                               .artifactRepo(DHTConfig.FULL)
                               .coreMax(1)
                               .appHttp(AppHttpConfig.appHttpConfig()
                                                     .withManagementSecurityMode(Option.some(SecurityMode.NONE)))
                               .tls(Option.none())
                               .quicTls(TlsConfig.selfSignedMutual())
                               .certificateProvider(Option.none())
                               .configProvider(Option.some(ConfigurationProvider.builder()
                                                                                .build()))
                               .environment(Option.none())
                               .managementHttpProtocol(HttpProtocol.H1)
                               .storageConfig(HermeticStorage.nodeStorageIn(storageRoot, false))
                               .build();
    }

    @SuppressWarnings("unchecked")
    private static MemberNode<KVCommand<AetherKey>> clusterNode(AetherNode node) throws ReflectiveOperationException {
        return (MemberNode<KVCommand<AetherKey>>) component(node, "clusterNode");
    }

    @SuppressWarnings("unchecked")
    private static List<?> handlers(MessageRouter.DelegateRouter router, Class<?> type) throws ReflectiveOperationException {
        return ((Map<Class<?>, List<?>>) component(field(router, "delegate"), "routingTable")).getOrDefault(type, List.of());
    }

    private static Object component(Object instance, String name) throws ReflectiveOperationException {
        var method = instance.getClass()
                             .getDeclaredMethod(name);

        method.setAccessible(true);

        return method.invoke(instance);
    }

    private static Object field(Object instance, String name) throws ReflectiveOperationException {
        var field = instance.getClass()
                            .getDeclaredField(name);

        field.setAccessible(true);

        return field.get(instance);
    }
}
