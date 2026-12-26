// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.stream.IntStream;

import org.pragmatica.aether.api.routes.ManagementRouter;
import org.pragmatica.aether.api.routes.NodeLifecycleRoutes;
import org.pragmatica.aether.config.ApiKeyEntry;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.TimeoutsConfig.ForwardingTimeouts;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager;
import org.pragmatica.aether.http.AppHttpServer;
import org.pragmatica.aether.http.HttpRouteRegistry;
import org.pragmatica.aether.http.forward.HttpForwarder;
import org.pragmatica.aether.http.security.SecurityValidator;
import org.pragmatica.aether.invoke.InvocationTraceStore;
import org.pragmatica.aether.invoke.ScheduledTaskManager;
import org.pragmatica.aether.invoke.ScheduledTaskRegistry;
import org.pragmatica.aether.invoke.ScheduledTaskStateRegistry;
import org.pragmatica.aether.invoke.SliceInvoker;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.resource.artifact.MavenProtocolHandler;
import org.pragmatica.aether.resource.artifact.MavenProtocolHandler.MavenResponse;
import org.pragmatica.aether.resource.entity.EntityCheckpointDriver;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopologyEntry;
import org.pragmatica.aether.slice.stream.StreamNamespacesService;
import org.pragmatica.aether.stream.StreamPartitionManager;
import org.pragmatica.aether.stream.StreamReadRouter;
import org.pragmatica.aether.stream.consumer.ConsumerGroupCoordinator;
import org.pragmatica.aether.stream.consumer.ConsumerGroupRegistry;
import org.pragmatica.aether.stream.forward.StreamReadForwardMetrics;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.http.ContentType;
import org.pragmatica.http.Headers;
import org.pragmatica.http.HttpMethod;
import org.pragmatica.http.HttpRequest;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.QueryParams;
import org.pragmatica.http.routing.RouteSource;
import org.pragmatica.http.server.ResponseWriter;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.utility.warning.OperatorWarningSink;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;


/// #4679: a management handler runs only for a path [ManagementRoute#match] accepts, or one under `/repository` that the
/// Maven handler serves. A request whose path matches no route used to run the handler of a parent route. Every test drives
/// the real `ManagementServerImpl` with security on, through `handleRequest`, except where the route table itself is read.
class ManagementRouteExactDispatchTest {
    private static final NodeId SELF = new NodeId("node-self");
    private static final String REPOSITORY = "/repository";
    private static final String UNKNOWN_CHILD = "/zz-unknown";
    private static final String CONFIG_CHILD = ManagementRoute.CLUSTER_CONFIG_APPLY.prefix() + UNKNOWN_CHILD;
    private static final String ADMIN_KEY = "admin-key-4679";
    private static final String OPERATOR_KEY = "operator-key-4679";
    private static final String VIEWER_KEY = "viewer-key-4679";

    private static final Map<String, ApiKeyEntry> KEYS = Map.of(ADMIN_KEY,
                                                                ApiKeyEntry.apiKeyEntry("admin",
                                                                                        Set.of("service"),
                                                                                        "ADMIN"),
                                                                OPERATOR_KEY,
                                                                ApiKeyEntry.apiKeyEntry("operator",
                                                                                        Set.of("service"),
                                                                                        "OPERATOR"),
                                                                VIEWER_KEY,
                                                                ApiKeyEntry.apiKeyEntry("viewer",
                                                                                        Set.of("service"),
                                                                                        "VIEWER"));

    private static final String STORED_TOML = """
        config_version = "1.0.0"

        [cluster]
        name = "prod"
        version = "1.0.0"

        [runtime.node]
        type = "container"
        image = "ghcr.io/pragmaticalabs/aether-node:1.0.0"

        [source.hetzner]
        type = "cloud"
        provider = "hetzner"
        credentials = "hcloud-token"
        region = "eu-central"

        [source.hetzner.core]
        count = 3
        runtime = "node"

        [source.hetzner.worker]
        count = 2
        runtime = "node"
        """;

    private final TestKVStore store = new TestKVStore();
    private final ManageableNode node = mock(ManageableNode.class);
    private final MavenProtocolHandler maven = mock(MavenProtocolHandler.class);

    private final StreamPartitionManager partitionManager = StreamPartitionManager.streamPartitionManager(64 * 1024 * 1024);

    @AfterEach
    void closeStreams() {
        partitionManager.close();
    }

    @Test
    void unknownChildOfTheConfigRoute_isNotFound_andStoresNothing() {
        store.storage.put(ClusterConfigKey.CURRENT, committedConfig(7));
        var body = JsonMapper.defaultJsonMapper()
                             .writeAsString(Map.of("tomlContent",
                                                   STORED_TOML.replace("count = 2", "count = 4"),
                                                   "expectedVersion",
                                                   7))
                             .unwrap();
        var writer = send(server(), HttpMethod.POST, CONFIG_CHILD, Option.some(ADMIN_KEY), body);

        assertThat(((ClusterConfigValue) store.storage.get(ClusterConfigKey.CURRENT)).configVersion()).isEqualTo(7L);
        assertThat(writer.status()).isEqualTo(HttpStatus.NOT_FOUND);
        verify(node, never()).apply(any());
    }

    @Test
    void everyRouteWithoutPathParameters_refusesAnUnknownChild_andWritesNothing() {
        var server = server();
        var mismatches = new ArrayList<String>();
        var examined = 0;

        for (var route : ManagementRoute.values()) {
            var child = route.prefix() + UNKNOWN_CHILD;

            if (route.paramCount() != 0 || route.prefix().startsWith(REPOSITORY) || ManagementRoute.match(route.method(),
                                                                                                          child)
                                                                                                   .isSuccess()) {
                continue;
            }

            examined++;
            var expected = knownToAnyMethod(child)
                           ? HttpStatus.METHOD_NOT_ALLOWED
                           : HttpStatus.NOT_FOUND;
            var actual = statusOf(server, route.method(), child);

            if (!actual.equals(expected.toString())) {
                mismatches.add(route.method() + " " + child + " answered " + actual + " instead of " + expected);
            }
        }

        assertThat(mismatches).isEmpty();
        assertThat(examined).as("the table was examined").isGreaterThan(50);
        verify(node, never()).apply(any());
    }

    @Test
    void everyRegisteredRoute_isMatchedUnderItsOwnName() {
        var sources = new ArrayList<RouteSource>();

        server(captured -> {
            sources.addAll(Arrays.asList(captured));

            return ManagementRouter.managementRouter(captured);
        });
        var routes = sources.stream().flatMap(RouteSource::routes).toList();
        var mismatches = new ArrayList<String>();

        for (var route : routes) {
            var declared = Arrays.stream(ManagementRoute.values())
                                 .filter(candidate -> candidate.name()
                                                               .equals(route.name()))
                                 .findFirst();

            if (declared.isEmpty() || declared.get().method() != route.method()) {
                mismatches.add(route.method()
                              + " " + route.path()
                              + " name='" + route.name()
                              + "' has no ManagementRoute entry");
                continue;
            }

            var path = declared.get().assemble(placeholders(declared.get().paramCount())).unwrap();

            for (var requested : List.of(path, path + "/")) {
                var matched = ManagementRoute.match(route.method(), requested).map(found -> found.route()
                                                                                                 .name());

                if (!matched.map(route.name()::equals).or(false)) {
                    mismatches.add(route.name() + ": " + requested + " does not match back to it");
                }
            }
        }

        assertThat(mismatches).isEmpty();
        assertThat(routes).as("the real table, not an empty one").hasSizeGreaterThan(150);
    }

    @Test
    void everyRepositoryRouteWithoutRegisteredHandler_isServedByTheMavenHandler() {
        var router = new ArrayList<ManagementRouter>();
        var server = server(sources -> ManagementRouter.managementRouter(sources).onSuccess(router::add));
        var unregistered = Arrays.stream(ManagementRoute.values())
                                 .filter(route -> router.getFirst()
                                                        .registered(route.name())
                                                        .isEmpty())
                                 .toList();

        assertThat(unregistered).isNotEmpty().allSatisfy(route -> assertThat(route.prefix()).startsWith(REPOSITORY));
        for (var route : unregistered) {
            var path = route.assemble(placeholders(route.paramCount())).unwrap();
            var writer = send(server, route.method(), path, Option.some(ADMIN_KEY), "");

            Awaitility.await().until(() -> !writer.statuses.isEmpty());
            assertThat(writer.status()).as("%s %s",
                                           route.method(),
                                           path)
                      .isNotIn(HttpStatus.NOT_FOUND, HttpStatus.METHOD_NOT_ALLOWED);
        }
    }

    @Test
    void unmatchedPath_isRefusedBeforeAnythingRuns_andIsNotFoundOnlyForACallerWhoMayAsk() {
        var server = server();

        assertThat(statusOf(server, HttpMethod.POST, CONFIG_CHILD, Option.none())).isEqualTo(HttpStatus.UNAUTHORIZED.toString());
        assertThat(statusOf(server, HttpMethod.POST, CONFIG_CHILD, Option.some(VIEWER_KEY))).isEqualTo(HttpStatus.FORBIDDEN.toString());
        assertThat(statusOf(server, HttpMethod.POST, CONFIG_CHILD, Option.some(OPERATOR_KEY))).isEqualTo(HttpStatus.FORBIDDEN.toString());
        assertThat(statusOf(server, HttpMethod.POST, CONFIG_CHILD, Option.some(ADMIN_KEY))).isEqualTo(HttpStatus.NOT_FOUND.toString());
        verify(node, never()).apply(any());
    }

    @Test
    void repositoryListingChild_reachesTheMavenHandler_withTheRoleOfTheOtherRepositoryReads() {
        var path = ManagementRoute.REPOSITORY_ARTIFACTS_LIST.prefix() + "/demo";
        var server = server();

        assertThat(ManagementRoute.match(HttpMethod.GET, path).isFailure()).isTrue();
        assertThat(ManagementServerImpl.resolvePermission("GET", path)).isEqualTo(ManagementRoutePermissions.permissionFor(ManagementRoute.ARTIFACT_GET));
        assertThat(statusOf(server, HttpMethod.GET, path, Option.none())).isEqualTo(HttpStatus.UNAUTHORIZED.toString());
        var writer = send(server, HttpMethod.GET, path, Option.some(VIEWER_KEY), "");

        Awaitility.await().until(() -> !writer.statuses.isEmpty());
        assertThat(writer.status()).isEqualTo(HttpStatus.OK);
        verify(maven).handleGet(path);
    }

    private static boolean knownToAnyMethod(String path) {
        return Arrays.stream(HttpMethod.values()).anyMatch(method -> ManagementRoute.match(method, path).isSuccess());
    }

    private static List<String> placeholders(int count) {
        return IntStream.range(0, count)
                        .mapToObj(i -> "v" + i)
                        .toList();
    }

    private String statusOf(ManagementServerImpl server, HttpMethod method, String path) {
        return statusOf(server, method, path, Option.some(ADMIN_KEY));
    }

    /// The status written by the time the call returns (a refusal is written synchronously), or why there is none.
    private String statusOf(ManagementServerImpl server, HttpMethod method, String path, Option<String> key) {
        try {
            var writer = send(server, method, path, key, "");

            return writer.statuses.isEmpty()
                   ? "nothing yet"
                   : writer.status()
                           .toString();
        } catch (RuntimeException failure) {
            return "a thrown " + failure.getClass()
                                        .getSimpleName();
        }
    }

    private static RecordingWriter send(ManagementServerImpl server,
                                        HttpMethod method,
                                        String path,
                                        Option<String> key,
                                        String body) {
        var writer = new RecordingWriter();

        server.handleRequest(new Request(method, path, key, body), writer);

        return writer;
    }

    private static ClusterConfigValue committedConfig(long configVersion) {
        return ClusterConfigValue.clusterConfigValue(STORED_TOML,
                                                     "prod",
                                                     "1.0.0",
                                                     List.of(new TopologyEntry("hetzner", "core", 3),
                                                             new TopologyEntry("hetzner", "worker", 2)),
                                                     3,
                                                     3,
                                                     "cloud",
                                                     configVersion);
    }

    private ManagementServerImpl server() {
        return server(ManagementRouter::managementRouter);
    }

    private ManagementServerImpl server(Fn1<Result<ManagementRouter>, RouteSource[]> routerAssembly) {
        var appHttpServer = mock(AppHttpServer.class);
        var topology = mock(ClusterTopologyManager.class);

        when(topology.isAutoHealEnabled()).thenReturn(true);
        when(node.streamReadRouter()).thenReturn(StreamReadRouter.streamReadRouter(partitionManager,
                                                                                   Option.none(),
                                                                                   Option.none(),
                                                                                   SELF,
                                                                                   (_, _) -> Option.none(),
                                                                                   StreamReadForwardMetrics.NOOP));
        when(appHttpServer.httpRoutePublisher()).thenReturn(Option.none());
        when(node.self()).thenReturn(SELF);
        when(node.isLeader()).thenReturn(true);
        when(node.leader()).thenReturn(Option.some(SELF));
        when(node.appHttpServer()).thenReturn(appHttpServer);
        when(node.httpRouteRegistry()).thenReturn(HttpRouteRegistry.httpRouteRegistry());
        when(node.taskGroupOwnerResolver()).thenReturn(HttpForwarder.UNASSIGNED_RESOLVER);
        when(node.clusterTopologyManager()).thenReturn(Option.some(topology));
        when(node.consumerGroupCoordinator()).thenReturn(ConsumerGroupCoordinator.noOp());
        when(node.consumerGroupRegistry()).thenReturn(ConsumerGroupRegistry.consumerGroupRegistry());
        when(node.streamNamespacesService()).thenReturn(StreamNamespacesService.inMemory());
        when(node.kvStore()).thenReturn(store);
        when(node.apply(any())).thenAnswer(call -> applied(call.getArgument(0)));
        when(node.mavenProtocolHandler()).thenReturn(maven);
        var ok = Promise.success(new MavenResponse(200, "text/plain", "ok".getBytes(StandardCharsets.UTF_8)));

        when(maven.handleGet(anyString())).thenReturn(ok);
        when(maven.handlePut(anyString(), any())).thenReturn(ok);
        when(maven.handleDelete(anyString())).thenReturn(ok);
        var server = new ManagementServerImpl(0,
                                              () -> node,
                                              mock(EntityCheckpointDriver.class),
                                              mock(AlertManager.class),
                                              mock(ObservabilityConfigRegistry.class),
                                              mock(InvocationTraceStore.class),
                                              mock(LogLevelRegistry.class),
                                              Option.some(mock(DynamicConfigManager.class)),
                                              mock(ScheduledTaskRegistry.class),
                                              mock(ScheduledTaskManager.class),
                                              mock(SliceInvoker.class),
                                              mock(ScheduledTaskStateRegistry.class),
                                              Option.none(),
                                              SecurityValidator.apiKeyValidator(KEYS),
                                              true,
                                              () -> KEYS,
                                              Option.none(),
                                              Option.none(),
                                              HttpProtocol.H1,
                                              ForwardingTimeouts.forwardingTimeouts(),
                                              Option.none(),
                                              Option.none(),
                                              Option.none(),
                                              NodeLifecycleRoutes.DrainPort.none(),
                                              NodeLifecycleRoutes.SliceFloor.sliceFloor((_, _) -> List.of(),
                                                                                        OperatorWarningSink.logOnly()),
                                              routerAssembly);

        return server;
    }

    @SuppressWarnings("unchecked")
    private Promise<List<KVCommand.TransactionResult>> applied(List<?> commands) {
        var transaction = (KVCommand.LeaderTransaction<?, ?>) commands.getFirst();
        var mutation = transaction.mutations().getFirst();

        store.storage.put((AetherKey) mutation.key(),
                          (AetherValue) mutation.replacement().unwrap());

        return Promise.success(List.of(new KVCommand.TransactionResult(transaction.transactionId(), true)));
    }

    private static final class TestKVStore extends KVStore<AetherKey, AetherValue> {
        private final Map<AetherKey, AetherValue> storage = new HashMap<>();

        private TestKVStore() {
            super(null, null, null);
        }

        @Override
        public <VV> Option<VV> getTyped(StructuredKey key, Class<VV> type) {
            if (key == LeaderKey.INSTANCE) {
                return Option.some(type.cast(new LeaderValue(SELF, 1)));
            }

            return Option.option(storage.get(key))
                         .filter(type::isInstance)
                         .map(type::cast);
        }

        @Override
        public Map<AetherKey, AetherValue> snapshot() {
            return new HashMap<>(storage);
        }

        @Override
        public Option<AetherValue> get(AetherKey key) {
            return Option.option(storage.get(key));
        }

        @Override
        @SuppressWarnings("unchecked")
        public <KK, VV> void forEach(Class<KK> keyClass, Class<VV> valueClass, BiConsumer<KK, VV> consumer) {
            storage.forEach((key, value) -> {
                if (keyClass.isInstance(key) && valueClass.isInstance(value)) {
                    consumer.accept((KK) key, (VV) value);
                }
            });
        }
    }

    private record Request(HttpMethod method, String path, Option<String> key, String text) implements HttpRequest {
        @Override
        public String requestId() {
            return "req-4679";
        }

        @Override
        public Headers headers() {
            return Headers.headers(key.map(value -> Map.of("X-API-Key", List.of(value))).or(Map.of()));
        }

        @Override
        public QueryParams queryParams() {
            return QueryParams.empty();
        }

        @Override
        public byte[] body() {
            return text.getBytes(StandardCharsets.UTF_8);
        }
    }

    private static final class RecordingWriter implements ResponseWriter {
        private final List<HttpStatus> statuses = new CopyOnWriteArrayList<>();

        HttpStatus status() {
            return statuses.getFirst();
        }

        @Override
        public void write(HttpStatus status, byte[] body, ContentType contentType) {
            statuses.add(status);
        }

        @Override
        public ResponseWriter header(String name, String value) {
            return this;
        }
    }
}
