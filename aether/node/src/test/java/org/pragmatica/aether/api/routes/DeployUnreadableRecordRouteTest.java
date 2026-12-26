// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.update.DeploymentError;
import org.pragmatica.aether.update.DeploymentManager;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.http.QueryParams;
import org.pragmatica.http.routing.RequestContext;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #4401: what an operator does about a deployment record that cannot be read, through [DeployRoutes] over the real
/// [DeploymentManager]. The start of another rollout of the same slice is refused, the refusal names a rollback, and after that rollback
/// the start is accepted.
@SuppressWarnings({"unchecked", "rawtypes"})
class DeployUnreadableRecordRouteTest {
    private static final NodeId SELF = NodeId.nodeId("node-1").unwrap();
    private static final String FIRST = "org.test:first-app:2.0.0";
    private static final String OTHER = "org.test:first-app:3.0.0";
    private static final String WAY_OUT = "rollback ";
    private static final Version RUNNING = Version.version("1.0.0").unwrap();

    private final KVStore<AetherKey, AetherValue> store = new KVStore<>(MessageRouter.mutable(),
                                                                        serializer(),
                                                                        deserializer());

    @Test
    void startRoute_isAccepted_afterTheRollbackThatItsRefusalNames() {
        seedCluster();
        var first = (DeployRoutes.DeploymentResponse) call(ManagementRoute.DEPLOY_START,
                                                           manager(),
                                                           request(FIRST, "canary"),
                                                           List.of()).unwrap();

        makeStagesUnreadable(first.deploymentId());
        var next = manager();
        var refusal = call(ManagementRoute.DEPLOY_START, next, request(OTHER, "rolling"), List.of()).fold(DeployUnreadableRecordRouteTest::refusal,
                                                                                                          accepted -> "accepted: " + accepted);

        assertThat(refusal).startsWith("500 ").endsWith(WAY_OUT + first.deploymentId());
        var listed = (DeployRoutes.DeploymentListResponse) call(ManagementRoute.DEPLOY_LIST, next, null, List.of()).unwrap();

        assertThat(listed.deployments()).extracting(DeployRoutes.DeploymentResponse::state)
                  .containsExactly("UNREADABLE");
        var named = refusal.substring(refusal.lastIndexOf(WAY_OUT) + WAY_OUT.length());
        var rolledBack = call(ManagementRoute.DEPLOY_ROLLBACK, next, null, List.of(named));

        assertThat(rolledBack.isSuccess()).as("%s", rolledBack).isTrue();
        assertThat(runningVersion()).isEqualTo(RUNNING);
        var accepted = call(ManagementRoute.DEPLOY_START, next, request(OTHER, "rolling"), List.of());

        assertThat(accepted.isSuccess()).as("%s", accepted).isTrue();
    }

    private static String refusal(Cause cause) {
        return cause instanceof DeploymentError.DeploymentUnreadable unreadable
               ? unreadable.httpStatus()
                           .code() + " " + unreadable.message()
               : "other: " + cause;
    }

    private void seedCluster() {
        store.process(store.createBatch((List) List.of(new KVCommand.Put<>(LeaderKey.INSTANCE, new LeaderValue(SELF, 1)))));
        put(SliceTargetKey.sliceTargetKey(slice("1.0.0").base()),
            SliceTargetValue.sliceTargetValue(RUNNING,
                                              3,
                                              BlueprintId.blueprintId(FIRST).unwrap()));
        publish(FIRST, "2.0.0");
        publish(OTHER, "3.0.0");
    }

    /// The record the start committed, with its canary stages replaced by falling ones.
    private void makeStagesUnreadable(String deploymentId) {
        var key = DeploymentKey.deploymentKey(deploymentId);
        var stored = (DeploymentValue) store.get(key).unwrap();

        put(key,
            DeploymentValue.deploymentValue(stored.deploymentId(),
                                            stored.blueprintId(),
                                            stored.oldVersion(),
                                            stored.newVersion(),
                                            stored.strategy(),
                                            stored.state(),
                                            stored.routing(),
                                            List.of(40, 10),
                                            List.of(5, 5),
                                            stored.thresholds(),
                                            stored.cleanupPolicy(),
                                            stored.artifacts(),
                                            stored.newInstances(),
                                            stored.createdAt(),
                                            stored.updatedAt()));
    }

    private Version runningVersion() {
        return ((SliceTargetValue) store.get(SliceTargetKey.sliceTargetKey(slice("1.0.0").base()))
                                        .unwrap()).currentVersion();
    }

    private static Artifact slice(String version) {
        return Artifact.artifact("org.test:shared-slice:" + version).unwrap();
    }

    private void publish(String blueprint, String version) {
        var id = BlueprintId.blueprintId(blueprint).unwrap();
        var resolved = ResolvedSlice.resolvedSlice(slice(version), 3, false).unwrap();

        put(AppBlueprintKey.appBlueprintKey(id),
            AppBlueprintValue.appBlueprintValue(ExpandedBlueprint.expandedBlueprint(id, List.of(resolved)), 1L));
    }

    private void put(AetherKey key, AetherValue value) {
        store.process(store.createBatch(List.<KVCommand<AetherKey>> of(new KVCommand.Put<AetherKey, AetherValue>(key,
                                                                                                                 value))));
    }

    private static DeployRoutes.DeployRequest request(String blueprint, String strategy) {
        var stages = List.of(new DeployRoutes.CanaryStageBody(Option.some(5), Option.none()), new DeployRoutes.CanaryStageBody(Option.some(50), Option.none()));

        return new DeployRoutes.DeployRequest(blueprint,
                                              strategy,
                                              Option.none(),
                                              Option.none(),
                                              Option.none(),
                                              Option.some(new DeployRoutes.CanaryBody(stages)),
                                              Option.none(),
                                              Option.none());
    }

    /// A leader that has just restored its deployments from the store.
    private DeploymentManager manager() {
        var node = proxy(ClusterNode.class, this::clusterCall);
        var manager = DeploymentManager.deploymentManager((ClusterNode<KVCommand<AetherKey>>) node,
                                                          store);

        manager.activate().await();

        return manager;
    }

    private Object clusterCall(Object proxy, Method method, Object[] args) {
        return switch (method.getName()) {
            case "self" -> SELF;
            case "apply" -> Promise.success(store.<Object> process(store.createBatch((List<KVCommand<AetherKey>>) args[0])));
            default -> throw new UnsupportedOperationException(method.getName());
        };
    }

    private static Result<Object> call(ManagementRoute route,
                                       DeploymentManager manager,
                                       DeployRoutes.DeployRequest body,
                                       List<String> path) {
        var node = proxy(ManageableNode.class, (_, method, _) -> nodeCall(method, manager));
        var context = proxy(RequestContext.class, (proxy, method, args) -> requestCall(proxy, method, args, body, path));
        var handler = DeployRoutes.deployRoutes(() -> node)
                                  .routes()
                                  .filter(candidate -> candidate.name()
                                                                .equals(route.name()))
                                  .findFirst()
                                  .orElseThrow()
                                  .handler();

        return (Result<Object>)(Result) handler.handle(context)
                                               .await();
    }

    private static Object nodeCall(Method method, DeploymentManager manager) {
        if ("deploymentManager".equals(method.getName())) {
            return manager;
        }

        throw new UnsupportedOperationException(method.getName());
    }

    private static Object requestCall(Object proxy,
                                      Method method,
                                      Object[] args,
                                      DeployRoutes.DeployRequest body,
                                      List<String> path) throws Throwable {
        return switch (method.getName()) {
            case "pathParams" -> path;
            case "queryParams" -> QueryParams.empty();
            case "fromJson" -> Result.success(body);
            case "path" -> "/api/v1/deploy";
            default -> defaultCall(proxy, method, args);
        };
    }

    private static Object defaultCall(Object proxy, Method method, Object[] args) throws Throwable {
        if (method.isDefault()) {
            return InvocationHandler.invokeDefault(proxy, method, args);
        }

        throw new UnsupportedOperationException(method.getName());
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class[]{type}, handler));
    }

    private static Serializer serializer() {
        return new Serializer() {
            @Override
            public <T> void write(ByteBuf byteBuf, T object) {}
        };
    }

    private static Deserializer deserializer() {
        return new Deserializer() {
            @Override
            public <T> T read(ByteBuf byteBuf) {
                return null;
            }
        };
    }
}
