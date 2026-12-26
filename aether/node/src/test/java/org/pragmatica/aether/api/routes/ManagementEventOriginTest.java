// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import org.pragmatica.aether.node.assembly.ClusterEventsAssembly;
import org.pragmatica.aether.api.ObservabilityConfigRegistry;
import org.pragmatica.aether.invoke.InvocationTraceStore;
import org.pragmatica.aether.api.AlertManager;
import org.pragmatica.aether.api.ClusterEvent;
import org.pragmatica.aether.api.DynamicConfigManager;
import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.deployment.cluster.PublishedBlueprint;
import org.pragmatica.aether.invoke.InvocationContext;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ApiKeyValue;
import org.pragmatica.aether.slice.kvstore.SliceRowSource;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.http.routing.RequestContext;
import org.pragmatica.http.routing.Route;
import org.pragmatica.aether.http.handler.security.SecurityContext;
import org.pragmatica.aether.http.handler.security.SecurityContextHolder;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.type.TypeToken;
import org.pragmatica.messaging.Message;
import org.pragmatica.utility.warning.OperatorWarningSink;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;


/// #2356: every management event names the authenticated principal and the request's correlation id. The request is bound as
/// the management server binds it, and each operation's commit is held until the dispatch has returned, so the event is
/// emitted where neither binding exists any more.
class ManagementEventOriginTest {
    private static final SecurityContext ALICE = SecurityContext.securityContext("alice").unwrap();
    private static final String REQUEST = "req-2356";
    private static final String ACTOR = ALICE.principal().value();
    private static final JsonMapper MAPPER = JsonMapper.defaultJsonMapper();

    private final ManageableNode node = Mockito.mock(ManageableNode.class, Mockito.RETURNS_DEEP_STUBS);

    @Test
    void configSet_namesPrincipalAndRequest() {
        var config = Mockito.mock(DynamicConfigManager.class);
        var commit = Promise.<Unit> promise();

        Mockito.doReturn(commit).when(config).setConfig(anyString(), anyString());
        asAlice(() -> handle(ConfigRoutes.configRoutes(config, () -> node).routes().toList(),
                             ManagementRoute.CONFIG_SET,
                             "{\"key\":\"retention\",\"value\":\"7\"}"));
        commit.succeed(Unit.unit());
        assertOrigin(emitted());
    }

    @Test
    void configDelete_namesPrincipalAndRequest() {
        var config = Mockito.mock(DynamicConfigManager.class);
        var commit = Promise.<Unit> promise();

        Mockito.doReturn(commit).when(config).removeConfig(anyString());
        asAlice(() -> handle(ConfigRoutes.configRoutes(config, () -> node).routes().toList(),
                             ManagementRoute.CONFIG_DELETE,
                             "",
                             "retention"));
        commit.succeed(Unit.unit());
        assertOrigin(emitted());
    }

    @Test
    void nodeConfigDelete_namesPrincipalAndRequest() {
        var config = Mockito.mock(DynamicConfigManager.class);
        var commit = Promise.<Unit> promise();

        Mockito.doReturn(commit).when(config).removeNodeConfig(anyString(), any());
        asAlice(() -> handle(ConfigRoutes.configRoutes(config, () -> node).routes().toList(),
                             ManagementRoute.CONFIG_NODE_DELETE,
                             "",
                             "node-1",
                             "retention"));
        verify(config, timeout(2_000)).removeNodeConfig(anyString(), any());
        commit.succeed(Unit.unit());
        assertOrigin(emitted());
    }

    @Test
    void blueprintDelete_namesPrincipalAndRequest() {
        var commit = Promise.promise();
        var blueprints = node.blueprintService();

        Mockito.doReturn(commit).when(blueprints).delete(any());
        asAlice(() -> handle(SliceRoutes.sliceRoutes(() -> node).routes().toList(),
                             ManagementRoute.BLUEPRINT_DELETE,
                             "",
                             "org.example:orders-app:1.0.0"));
        verify(blueprints, timeout(2_000)).delete(any());
        commit.succeed(Unit.unit());
        assertOrigin(emitted());
    }

    @Test
    void blueprintPublish_namesPrincipalAndRequest() {
        var commit = Promise.promise();
        var blueprints = node.blueprintService();

        Mockito.doReturn(commit).when(blueprints).publish(anyString());
        asAlice(() -> handle(SliceRoutes.sliceRoutes(() -> node).routes().toList(),
                             ManagementRoute.BLUEPRINT_PUBLISH_BODY,
                             "id = \"org.example:orders-app:1.0.0\""));
        commit.succeed(published());
        assertOrigin(emitted());
    }

    @Test
    void blueprintDeploy_namesPrincipalAndRequest() {
        var commit = Promise.promise();
        var blueprints = node.blueprintService();

        Mockito.doReturn(DeploymentMap.deploymentMap()).when(node).deploymentMap();
        Mockito.doReturn(commit).when(blueprints).publishFromArtifact(anyString(), anyBoolean(), anyBoolean());
        asAlice(() -> handle(SliceRoutes.sliceRoutes(() -> node).routes().toList(),
                             ManagementRoute.BLUEPRINT_DEPLOY,
                             "{\"artifact\":\"org.example:orders-app:1.0.0\"}"));
        verify(blueprints, timeout(2_000)).publishFromArtifact(anyString(), anyBoolean(), anyBoolean());
        commit.succeed(published());
        assertOrigin(emitted());
    }

    @Test
    void sliceScale_emitsEventNamingPrincipalAndRequest() {
        var store = SliceRoutesScaleFloorTest.fencedStore();

        seedTarget(store);
        var commit = Promise.<List<Object>> promise();
        var submitted = new ArrayList<List<KVCommand<AetherKey>>>();

        Mockito.doReturn(SliceRoutesScaleFloorTest.listingBlueprintService()).when(node).blueprintService();
        Mockito.doReturn(store).when(node).kvStore();
        Mockito.doReturn(SliceRowSource.legacy()).when(node).sliceRows();
        Mockito.doAnswer(invocation -> recorded(submitted,
                                                invocation.getArgument(0),
                                                commit))
               .when(node)
               .apply(anyList());
        var router = ManagementRouter.managementRouter(SliceRoutes.sliceRoutes(() -> node)).unwrap();
        var recorder = new SliceRoutesScaleFloorTest.RecordingResponseWriter();
        var body = "{\"artifact\":\"" + SliceRoutesScaleFloorTest.SLICE.asString() + "\",\"instances\":4}";

        asAlice(() -> router.handle(SliceRoutesScaleFloorTest.postRequest(ManagementRoute.SLICE_SCALE.prefix(), body),
                                    recorder));
        Awaitility.await().until(() -> !submitted.isEmpty());
        commit.succeed(store.process(store.createBatch(submitted.getFirst())));
        assertOrigin(emitted());
    }

    /// A scale is refused while the slice has no target.
    private static void seedTarget(KVStore<AetherKey, AetherValue> store) {
        var slice = SliceRoutesScaleFloorTest.SLICE;

        store.process(store.createBatch(List.<KVCommand<AetherKey>> of(new KVCommand.Put<AetherKey, AetherValue>(SliceTargetKey.sliceTargetKey(slice.base()),
                                                                                                               SliceTargetValue.sliceTargetValue(slice.version(),
                                                                                                                                                 3,
                                                                                                                                                 SliceRoutesScaleFloorTest.BLUEPRINT_ID)))));
    }

    @Test
    void apiKeyCreate_emitsEventNamingPrincipalAndRequest() {
        var store = SliceRoutesScaleFloorTest.fencedStore();
        var commit = Promise.<List<Object>> promise();
        var submitted = new ArrayList<List<KVCommand<AetherKey>>>();

        Mockito.doReturn(store).when(node).kvStore();
        Mockito.doAnswer(invocation -> recorded(submitted,
                                                invocation.getArgument(0),
                                                commit))
               .when(node)
               .apply(anyList());
        asAlice(() -> handle(ApiKeyRoutes.apiKeyRoutes(() -> node, Map::of).routes().toList(),
                             ManagementRoute.CLUSTER_KEYS_CREATE,
                             "{\"keyId\":\"ci\",\"keyHash\":\"hash-of-ci\",\"gracePeriodMs\":0,"
                            + "\"authorizationRole\":\"VIEWER\",\"auditAction\":\"CREATED\",\"operatorHint\":\"test\"}"));
        Awaitility.await().until(() -> !submitted.isEmpty());
        commit.succeed(store.process(store.createBatch(submitted.getFirst())));
        var event = emitted();

        assertOrigin(event);
        assertThat(event.toString()).contains("key=ci").doesNotContain("hash-of-ci");
    }

    @Test
    void apiKeyRevoke_emitsEventNamingPrincipalAndRequest() {
        var store = SliceRoutesScaleFloorTest.fencedStore();
        var commit = Promise.<List<Object>> promise();
        var submitted = new ArrayList<List<KVCommand<AetherKey>>>();

        store.process(store.createBatch(List.of(new KVCommand.Put<AetherKey, AetherValue>(AetherKey.ApiKeyKey.apiKeyKey("ci"),
                                                                                         ApiKeyValue.apiKeyValue("ci",
                                                                                                                 "hash-of-ci",
                                                                                                                 0L,
                                                                                                                 "VIEWER")))));
        Mockito.doReturn(store).when(node).kvStore();
        Mockito.doAnswer(invocation -> recorded(submitted,
                                                invocation.getArgument(0),
                                                commit))
               .when(node)
               .apply(anyList());
        asAlice(() -> handle(ApiKeyRoutes.apiKeyRoutes(() -> node, Map::of).routes().toList(),
                             ManagementRoute.CLUSTER_KEYS_REVOKE,
                             "{\"immediate\":true,\"gracePeriodMs\":0,\"operatorHint\":\"test\"}",
                             "ci"));
        Awaitility.await().until(() -> !submitted.isEmpty());
        commit.succeed(store.process(store.createBatch(submitted.getFirst())));
        var event = emitted();

        assertOrigin(event);
        assertThat(event.toString()).contains("key=ci").doesNotContain("hash-of-ci");
    }

    @Test
    void operatorShutdown_namesPrincipalAndRequest() {
        var commit = Promise.<Unit> promise();
        var port = NodeLifecycleRoutes.DrainPort.registry(_ -> commit, Set::of);
        var floor = NodeLifecycleRoutes.SliceFloor.sliceFloor((_, _) -> List.of(), OperatorWarningSink.logOnly());

        Mockito.doReturn(NodeId.nodeId("observer").unwrap()).when(node).self();
        Mockito.doReturn(Option.none()).when(node).leader();
        var routes = NodeLifecycleRoutes.withDrainPort(() -> node, port, floor);

        asAlice(() -> routes.shutdownNodeForTest("node-1"));
        commit.succeed(Unit.unit());
        assertOrigin(emitted());
    }

    @Test
    void alertInject_namesPrincipalAndRequest() {
        @SuppressWarnings("unchecked")
        var alerts = AlertManager.alertManager(Mockito.mock(ClusterNode.class),
                                               (KVStore<AetherKey, AetherValue>) Mockito.mock(KVStore.class));
        var events = new ArrayList<ClusterEvent>();

        alerts.bindEventSink(events::add,
                             HlcClock.hlcClock(NodeId.nodeId("node-1").unwrap()));
        asAlice(() -> alerts.inject("drill", "INFO", "fire drill", Option.none(), Option.none())).await();
        Awaitility.await().until(() -> !events.isEmpty());
        assertThat(events.getFirst().details()).containsEntry("requestedBy", ACTOR).containsEntry("requestId", REQUEST);
    }

    @Test
    void retentionWatchAlert_isRecordedUnderItsSystemOrigin() {
        @SuppressWarnings("unchecked")
        var alerts = AlertManager.alertManager(Mockito.mock(ClusterNode.class),
                                               (KVStore<AetherKey, AetherValue>) Mockito.mock(KVStore.class));
        var events = new ArrayList<ClusterEvent>();

        alerts.bindEventSink(events::add,
                             HlcClock.hlcClock(NodeId.nodeId("node-1").unwrap()));
        RetentionRoutes.RetentionInvariantWatch.injectingSink(alerts).raise("retention-orders-0", "floor violated");
        Awaitility.await().until(() -> !events.isEmpty());

        assertThat(events.getFirst().details()).containsEntry("requestedBy", "system:retention-watch");
        assertThat(events.getFirst().details().get("requestId")).isNotBlank();
    }

    @Test
    void traceInject_namesPrincipalAndRequest() {
        var traces = InvocationTraceStore.invocationTraceStore();
        var events = new ArrayList<ClusterEvent>();

        traces.bindTraceEventSink(ClusterEventsAssembly.injectedTraceSink(events::add,
                                                                          HlcClock.hlcClock(NodeId.nodeId("node-1").unwrap())));
        asAlice(() -> handle(ObservabilityRoutes.observabilityRoutes(Mockito.mock(ObservabilityConfigRegistry.class),
                                                                     traces).routes().toList(),
                             ManagementRoute.TRACES_INJECT,
                             "{\"operation\":\"drill\",\"requestId\":\"trace-1\"}")).await();

        assertThat(events).hasSize(1);
        assertThat(events.getFirst().details()).containsEntry("requestedBy", ACTOR)
                                               .containsEntry("managementRequestId", REQUEST);
    }

    private static PublishedBlueprint published() {
        var id = BlueprintId.blueprintId("org.example:orders-app:1.0.0").unwrap();

        return PublishedBlueprint.publishedBlueprint(ExpandedBlueprint.expandedBlueprint(id, List.of()),
                                                     List.of(),
                                                     List.of());
    }

    private static Promise<List<Object>> recorded(List<List<KVCommand<AetherKey>>> submitted,
                                                  List<KVCommand<AetherKey>> batch,
                                                  Promise<List<Object>> commit) {
        submitted.add(batch);

        return commit;
    }

    private static <T> T asAlice(Supplier<T> dispatch) {
        return ScopedValue.where(SecurityContextHolder.scopedValue(),
                                 ALICE)
                          .call(() -> InvocationContext.runWithRequestId(REQUEST, dispatch));
    }

    private Message emitted() {
        var captor = ArgumentCaptor.forClass(Message.class);

        verify(node, timeout(2_000)).route(captor.capture());

        return captor.getValue();
    }

    private static void assertOrigin(Message event) {
        assertThat(event.toString()).contains("requestedBy=" + ACTOR, "requestId=" + REQUEST);
    }

    private static Promise<?> handle(List<? extends Route<?>> routes,
                                     ManagementRoute management,
                                     String body,
                                     String... pathParams) {
        var found = routes.stream().filter(route -> route.name()
                                                         .equals(management.name())).findFirst();

        return Option.from(found)
                     .unwrap()
                     .handler()
                     .handle(request(body,
                                     List.of(pathParams)));
    }

    private static RequestContext request(String body, List<String> pathParams) {
        InvocationHandler handler = (proxy, method, args) -> switch (method.getName()) {
            case "body" -> body.getBytes(StandardCharsets.UTF_8);
            case "fromJson" -> MAPPER.readString(body, (TypeToken<?>) args[0]);
            case "pathParams" -> pathParams;
            default -> InvocationHandler.invokeDefault(proxy, method, args);
        };

        return (RequestContext) Proxy.newProxyInstance(RequestContext.class.getClassLoader(),
                                                       new Class[]{RequestContext.class},
                                                       handler);
    }
}
