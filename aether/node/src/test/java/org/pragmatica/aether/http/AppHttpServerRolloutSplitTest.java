// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.TimeoutsConfig.ForwardingTimeouts;
import org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardRequest;
import org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardResponse;
import org.pragmatica.aether.node.NodeCodecs;
import org.pragmatica.aether.slice.MethodHandle;
import org.pragmatica.aether.slice.SliceInvokerFacade;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.update.CanaryAnalysisConfig;
import org.pragmatica.aether.update.CanaryStage;
import org.pragmatica.aether.update.CleanupPolicy;
import org.pragmatica.aether.update.Deployment;
import org.pragmatica.aether.update.DeploymentManager;
import org.pragmatica.aether.update.DeploymentStrategy;
import org.pragmatica.aether.update.HealthThresholds;
import org.pragmatica.aether.update.StrategyConfig;
import org.pragmatica.aether.update.VersionRouting;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.type.TypeToken;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.Server;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.serialization.SliceCodec;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// A request arriving at a node that hosts one of the two versions of a rolling-out slice must be split between the
/// versions by the rollout percentage, exactly as the percentage says: all old at 0, both at 50, all new at 100.
///
/// Real: the app HTTP servers and their listeners, the route publishers, the route registries, the deployment manager
/// over a `KVStore`, the production codec. Faked (besides the percentage injected by one test): the cluster network (delivers each forward message to the addressed
/// server in-process) and consensus (commands are applied directly; route publications are fed to every registry).
class AppHttpServerRolloutSplitTest {
    private static final Artifact OLD_ARTIFACT = Artifact.artifact("com.example:split:1.0.0").unwrap();
    private static final Artifact NEW_ARTIFACT = Artifact.artifact("com.example:split:2.0.0").unwrap();
    private static final Version NEW_VERSION = Version.version("2.0.0").unwrap();
    private static final BlueprintId BLUEPRINT = BlueprintId.blueprintId("com.example:split-app:2.0.0").unwrap();
    private static final NodeId OLD_NODE = NodeId.nodeId("old-version-node").unwrap();
    private static final NodeId NEW_NODE = NodeId.nodeId("new-version-node").unwrap();
    private static final NodeId EMPTY_NODE = NodeId.nodeId("hosts-neither-node").unwrap();
    private static final String SERVED_BY_OLD = "\"1.0.0\"";
    private static final String SERVED_BY_NEW = "\"2.0.0\"";
    /// At 50 percent, a correct split sends all 40 requests to one version with probability 2 * 0.5^40 (about 2e-12).
    private static final int REQUESTS = 40;

    private final Map<NodeId, AppHttpServer> servers = new ConcurrentHashMap<>();
    private final Map<NodeId, HttpRouteRegistry> registries = new ConcurrentHashMap<>();
    private final SliceCodec codec = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());

    private final AtomicReference<Option<DeploymentManager.ActiveRouting>> injected = new AtomicReference<>(Option.none());

    private DeploymentManager deployments;
    private HttpClient httpClient;

    @BeforeEach
    void setUp() {
        httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        deployments = activeDeploymentManager();
        List.of(OLD_NODE, NEW_NODE, EMPTY_NODE).forEach(node -> registries.put(node,
                                                                               HttpRouteRegistry.httpRouteRegistry()));
        var oldPublisher = publisherHosting(OLD_NODE, Option.some(OLD_ARTIFACT));
        var newPublisher = publisherHosting(NEW_NODE, Option.some(NEW_ARTIFACT));
        var emptyPublisher = publisherHosting(EMPTY_NODE, Option.none());

        startServer(OLD_NODE, oldPublisher);
        startServer(NEW_NODE, newPublisher);
        startServer(EMPTY_NODE, emptyPublisher);
    }

    @AfterEach
    void tearDown() {
        servers.values().forEach(server -> server.stop()
                                                 .await());
    }

    @Test
    void control_noRollout_theHostingNodeServesItsOwnVersion() {
        assertThat(bodiesFrom(OLD_NODE)).containsOnly(SERVED_BY_OLD);
        assertThat(bodiesFrom(NEW_NODE)).containsOnly(SERVED_BY_NEW);
    }

    @Test
    void control_aNodeHostingNeitherVersion_forwardsAndGetsAnAnswerFromBoth() {
        assertThat(bodiesFrom(EMPTY_NODE)).containsOnly(SERVED_BY_OLD, SERVED_BY_NEW);
    }

    @Test
    void control_atZeroPercentNew_theOldVersionNodeServesTheOldVersion() {
        startRollout();
        assertRouting(VersionRouting.ALL_OLD);
        assertThat(bodiesFrom(OLD_NODE)).containsOnly(SERVED_BY_OLD);
    }

    /// The percentage is injected into the servers: see [#finalCanaryPromote_putsAllTrafficOnTheNewVersion].
    @Test
    void atHundredPercentNew_aRequestToTheOldVersionNode_isServedByTheNewVersion() {
        injected.set(Option.some(new DeploymentManager.ActiveRouting(VersionRouting.ALL_NEW,
                                                                     OLD_ARTIFACT.version(),
                                                                     NEW_VERSION)));
        assertThat(bodiesFrom(OLD_NODE)).as("versions that served %s requests sent to the old-version node at 100%% new",
                                            REQUESTS)
                  .containsOnly(SERVED_BY_NEW);
    }

    @Test
    void atFiftyPercentNew_requestsToTheOldVersionNode_areSplitBetweenBothVersions() {
        var rollout = startRollout();

        promote(rollout);
        assertRouting(VersionRouting.versionRouting(50, 50).unwrap());
        assertThat(bodiesFrom(OLD_NODE)).as("versions that served %s requests sent to the old-version node at 50%% new",
                                            REQUESTS)
                  .contains(SERVED_BY_OLD, SERVED_BY_NEW);
    }

    /// The same question from the other side: the node hosting only the new version, while nothing is to go there yet.
    @Test
    void atZeroPercentNew_aRequestToTheNewVersionNode_isServedByTheOldVersion() {
        startRollout();
        assertRouting(VersionRouting.ALL_OLD);
        assertThat(bodiesFrom(NEW_NODE)).as("versions that served %s requests sent to the new-version node at 0%% new",
                                            REQUESTS)
                  .containsOnly(SERVED_BY_OLD);
    }

    @Test
    void finalCanaryPromote_putsAllTrafficOnTheNewVersion() {
        var rollout = startRollout();

        promote(rollout);
        assertRouting(VersionRouting.versionRouting(50, 50).unwrap());
        promote(rollout);
        assertThat(routingInForce()).as("rollout percentage in force after the final canary promote")
                  .isEqualTo(Option.some(VersionRouting.ALL_NEW));
    }

    @Test
    void blueGreenPromote_putsAllTrafficOnTheNewVersion() {
        var rollout = start(DeploymentStrategy.BLUE_GREEN,
                            new StrategyConfig.BlueGreenConfig(timeSpan(30).seconds()));

        assertRouting(VersionRouting.ALL_OLD);
        promote(rollout);
        assertThat(routingInForce()).as("rollout percentage in force after the blue-green promote")
                  .isEqualTo(Option.some(VersionRouting.ALL_NEW));
    }

    private Deployment startRollout() {
        var stages = Result.allOf(CanaryStage.canaryStage(1, 0),
                                  CanaryStage.canaryStage(50, 0),
                                  CanaryStage.canaryStage(100, 0))
                           .unwrap();

        return start(DeploymentStrategy.CANARY, new StrategyConfig.CanaryConfig(stages, CanaryAnalysisConfig.DEFAULT));
    }

    private Deployment start(DeploymentStrategy strategy, StrategyConfig config) {
        return deployments.start(BLUEPRINT.asString(),
                                 NEW_VERSION,
                                 strategy,
                                 config,
                                 HealthThresholds.DEFAULT,
                                 CleanupPolicy.GRACE_PERIOD,
                                 1)
                          .fold(cause -> Assertions.<Deployment> fail(cause.message()),
                                deployment -> deployment);
    }

    private void promote(Deployment rollout) {
        deployments.promote(rollout.deploymentId()).onFailure(cause -> Assertions.fail(cause.message()));
    }

    /// Setup check: the percentage in force is the one the test names.
    private void assertRouting(VersionRouting expected) {
        assertThat(routingInForce()).as("setup: rollout percentage in force").isEqualTo(Option.some(expected));
    }

    private Option<VersionRouting> routingInForce() {
        return deployments.activeRouting(OLD_ARTIFACT.base())
                          .map(DeploymentManager.ActiveRouting::routing);
    }

    /// What the servers consult: the real manager, unless a test injects a percentage.
    private DeploymentManager serversView() {
        return (DeploymentManager) Proxy.newProxyInstance(DeploymentManager.class.getClassLoader(),
                                                          new Class[]{DeploymentManager.class},
                                                          (_, method, args) -> activeRoutingOnly(method.getName(), args));
    }

    private Object activeRoutingOnly(String methodName, Object[] args) {
        if (!"activeRouting".equals(methodName)) {
            throw new UnsupportedOperationException("Not touched by the app HTTP server: " + methodName);
        }

        return injected.get()
                       .orElse(() -> deployments.activeRouting((ArtifactBase) args[0]));
    }

    private List<String> bodiesFrom(NodeId ingress) {
        var port = TlsProbe.requireBoundPort(servers.get(ingress).boundPort(),
                                             "app listener");

        return IntStream.range(0, REQUESTS)
                        .mapToObj(_ -> get(port))
                        .collect(Collectors.toCollection(ArrayList::new));
    }

    private String get(int port) {
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://localhost:" + port + VersionedRouteFactory.PATH_PREFIX))
                                 .timeout(Duration.ofSeconds(10))
                                 .GET()
                                 .build();

        return send(request);
    }

    private String send(HttpRequest request) {
        try {
            var response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            assertThat(response.statusCode()).as("setup: status for body %s", response.body()).isEqualTo(200);

            return response.body();
        } catch (Exception e) {
            return Assertions.fail("request failed", e);
        }
    }

    private HttpRoutePublisher publisherHosting(NodeId node, Option<Artifact> hosted) {
        var publisher = HttpRoutePublisher.httpRoutePublisher(node, new FeedingCluster(node));

        hosted.onPresent(artifact -> publish(publisher, artifact));

        return publisher;
    }

    private void publish(HttpRoutePublisher publisher, Artifact artifact) {
        publisher.publishRoutes(artifact,
                                getClass().getClassLoader(),
                                new VersionedRouteFactory.Slice(artifact.version().withQualifier()),
                                stubInvokerFacade())
                 .await(timeSpan(30).seconds())
                 .onFailure(cause -> Assertions.fail("route publication must succeed: " + cause.message()));
    }

    private void startServer(NodeId node, HttpRoutePublisher publisher) {
        var server = AppHttpServer.appHttpServer(AppHttpConfig.insecureAppHttpConfig(0),
                                                 ForwardingTimeouts.forwardingTimeouts(),
                                                 node,
                                                 registries.get(node),
                                                 Option.some(publisher),
                                                 Option.some(new LoopbackNetwork()),
                                                 Option.some(codec),
                                                 Option.some(codec),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.some(serversView()));

        servers.put(node, server);
        TlsProbe.requireStarted(server.start().await(),
                                "app listener");
        server.onQuorumStateChange(ClusterStateNotification.active());
    }

    /// The committed state a rollout starts from: a leader, the blueprint naming the new version, the old one running.
    private static DeploymentManager activeDeploymentManager() {
        var store = new KVStore<AetherKey, AetherValue>(MessageRouter.mutable(), noopSerializer(), noopDeserializer());
        var slice = ResolvedSlice.resolvedSlice(NEW_ARTIFACT, 1, false).unwrap();
        var blueprint = ExpandedBlueprint.expandedBlueprint(BLUEPRINT, List.of(slice));

        commit(store, List.of(new KVCommand.Put<>(LeaderKey.INSTANCE, new LeaderValue(OLD_NODE, 1))));
        commit(store,
               List.of(new KVCommand.Put<AetherKey, AetherValue>(AppBlueprintKey.appBlueprintKey(BLUEPRINT),
                                                                 AppBlueprintValue.appBlueprintValue(blueprint)),
                       new KVCommand.Put<AetherKey, AetherValue>(SliceTargetKey.sliceTargetKey(OLD_ARTIFACT.base()),
                                                                 SliceTargetValue.sliceTargetValue(OLD_ARTIFACT.version(),
                                                                                                   1))));
        var manager = DeploymentManager.deploymentManager(committingNode(store), store);

        manager.activate().await().onFailure(cause -> Assertions.fail(cause.message()));

        return manager;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void commit(KVStore<AetherKey, AetherValue> store, List<?> commands) {
        store.process(store.createBatch((List) commands));
    }

    /// Only `apply` is reached by the manager; it commits into the shared store and acknowledges.
    @SuppressWarnings("unchecked")
    private static RabiaNode<KVCommand<AetherKey>> committingNode(KVStore<AetherKey, AetherValue> store) {
        return (RabiaNode<KVCommand<AetherKey>>) Proxy.newProxyInstance(RabiaNode.class.getClassLoader(),
                                                                        new Class[]{RabiaNode.class},
                                                                        (_, method, args) -> applyCommitting(store,
                                                                                                             method.getName(),
                                                                                                             args));
    }

    @SuppressWarnings("unchecked")
    private static Object applyCommitting(KVStore<AetherKey, AetherValue> store, String methodName, Object[] args) {
        if (!"apply".equals(methodName)) {
            throw new UnsupportedOperationException("Not touched by the deployment manager: " + methodName);
        }

        var commands = (List<KVCommand<AetherKey>>) args[0];

        return Promise.success(store.<Object> process(store.createBatch(commands)));
    }

    private static Serializer noopSerializer() {
        return new Serializer() {
            @Override
            public <T> void write(ByteBuf byteBuf, T object) {}
        };
    }

    private static Deserializer noopDeserializer() {
        return new Deserializer() {
            @Override
            public <T> T read(ByteBuf byteBuf) {
                return null;
            }
        };
    }

    private static SliceInvokerFacade stubInvokerFacade() {
        return new SliceInvokerFacade() {
            @Override
            public <R, T> Result<MethodHandle<R, T>> methodHandle(String sliceArtifact,
                                                                  String methodName,
                                                                  TypeToken<T> requestType,
                                                                  TypeToken<R> responseType) {
                return Causes.cause("stub invoker facade").result();
            }
        };
    }

    /// Accepts a node's route publication and delivers it to every node's route registry, as a commit would.
    private final class FeedingCluster implements ClusterNode<KVCommand<AetherKey>> {
        private final NodeId node;

        private FeedingCluster(NodeId node) {
            this.node = node;
        }

        @Override
        public NodeId self() {
            return node;
        }

        @Override
        public TopologyManager topologyManager() {
            return Assertions.fail("topologyManager() is not exercised by route publication");
        }

        @Override
        public Promise<Unit> start() {
            return Promise.unitPromise();
        }

        @Override
        public Promise<Unit> stop() {
            return Promise.unitPromise();
        }

        @SuppressWarnings("unchecked")
        @Override
        public <R> Promise<List<R>> apply(List<KVCommand<AetherKey>> commands) {
            commands.forEach(this::feedRoutes);

            return (Promise<List<R>>)(Promise<?>) Promise.success(List.of());
        }

        @SuppressWarnings("unchecked")
        private void feedRoutes(KVCommand<AetherKey> command) {
            if (command instanceof KVCommand.Put<?, ?> put && put.key() instanceof NodeRoutesKey) {
                var routes = (KVCommand.Put<NodeRoutesKey, NodeRoutesValue>) put;

                registries.values().forEach(registry -> registry.onNodeRoutesPut(new ValuePut<>(routes, Option.none())));
            }
        }
    }

    /// Delivers each forward message to the addressed server.
    private final class LoopbackNetwork implements ClusterNetwork {
        @Override
        public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message) {
            if (message instanceof HttpForwardRequest request) {
                servers.get(nodeId).onHttpForwardRequest(request);
            }

            if (message instanceof HttpForwardResponse response) {
                servers.get(nodeId).onHttpForwardResponse(response);
            }

            return Promise.success(new WriteOutcome.Sent(nodeId));
        }

        @Override
        public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message, TimeSpan offlineTtl) {
            return send(nodeId, message);
        }

        @Override
        public <M extends ProtocolMessage> Unit broadcast(M message) {
            return unit();
        }

        @Override
        public void connect(NetworkServiceMessage.ConnectNode connectNode) {}

        @Override
        public void disconnect(NetworkServiceMessage.DisconnectNode disconnectNode) {}

        @Override
        public void listNodes(NetworkServiceMessage.ListConnectedNodes listConnectedNodes) {}

        @Override
        public void handleSend(NetworkServiceMessage.Send send) {}

        @Override
        public void handleBroadcast(NetworkServiceMessage.Broadcast broadcast) {}

        @Override
        public Promise<Unit> start() {
            return Promise.unitPromise();
        }

        @Override
        public Promise<Unit> stop() {
            return Promise.unitPromise();
        }

        @Override
        public int connectedNodeCount() {
            return 2;
        }

        @Override
        public Set<NodeId> connectedPeers() {
            return Set.of(OLD_NODE, NEW_NODE, EMPTY_NODE);
        }

        @Override
        public Option<Server> server() {
            return Option.none();
        }
    }
}
