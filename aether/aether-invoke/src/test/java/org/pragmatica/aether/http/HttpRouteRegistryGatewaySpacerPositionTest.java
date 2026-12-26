// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.util.ArrayList;
import java.util.List;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.http.handler.security.SecurityPolicy;
import org.pragmatica.aether.slice.MethodHandle;
import org.pragmatica.aether.slice.SliceInvokerFacade;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.http.routing.UploadSpec;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.type.TypeToken;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #755 / #4771, the GATEWAY half. A node that does not host a route selects over the REPLICATED entry
/// (`AetherValue.RouteEntry`: `pathArity`, `spacers` and `spacerSlots`), and matches spacers by POSITION like the hosting
/// slice's router: `GET /users/edit/42` against `withPath(aLong(), spacer("edit"))` is no match anywhere. Siblings that
/// differ only in WHERE the fixed word stands are two shapes, each with its own policy and nodes.
///
/// The fixtures go through the REAL path -- a slice published by `HttpRoutePublisher`, the entry it replicates captured
/// off the cluster, that entry fed to the registry -- so they carry whatever the publisher replicates.
class HttpRouteRegistryGatewaySpacerPositionTest {
    private static final NodeId SELF = NodeId.nodeId("self-gateway").unwrap();
    private static final NodeId PEER = NodeId.nodeId("peer-host").unwrap();
    private static final Artifact ID_THEN_EDIT = Artifact.artifact("org.example:id-then-edit:1.0.0").unwrap();
    private static final Artifact EDIT_THEN_ID = Artifact.artifact("org.example:edit-then-id:1.0.0").unwrap();

    /// One published slice: the publisher that served it and the entry it replicated.
    private record Published(HttpRoutePublisher publisher, ValuePut<NodeRoutesKey, NodeRoutesValue> put) {}

    private static Published publish(NodeId node, Artifact artifact, Object slice) {
        var cluster = new RecordingCluster(node);
        var publisher = HttpRoutePublisher.httpRoutePublisher(node, cluster);

        publisher.publishRoutes(artifact,
                                HttpRouteRegistryGatewaySpacerPositionTest.class.getClassLoader(),
                                slice,
                                stubInvokerFacade())
                 .await(timeSpan(30).seconds())
                 .onFailure(cause -> Assertions.fail("route publication must succeed: " + cause.message()));
        assertThat(cluster.nodeRoutePuts()).as("the publisher must have replicated its routes").isNotEmpty();

        return new Published(publisher,
                             cluster.nodeRoutePuts().getLast());
    }

    private static HttpRouteRegistry.RouteInfo gatewayRoute(Published... publications) {
        var registry = HttpRouteRegistry.httpRouteRegistry();

        for (var publication : publications) {
            registry.onNodeRoutesPut(publication.put());
        }

        assertThat(registry.allRoutes()).hasSize(1);

        return registry.allRoutes()
                       .getFirst();
    }

    private static Published idThenEdit() {
        return publish(SELF, ID_THEN_EDIT, new SpacerPositionSliceRoutes.IdThenEditSlice());
    }

    /// `/users/{id}/edit` is public and `/users/edit/{id}` requires role `admin`, both in one slice.
    private static HttpRouteRegistry.RouteInfo mixedPolicyRoute(Artifact artifact) {
        return gatewayRoute(publish(PEER, artifact, new SpacerPositionPolicySliceRoutes.MixedSlice()));
    }

    private static String policyAt(HttpRouteRegistry.RouteInfo route, String path) {
        return route.matchingShape(path)
                    .map(HttpRouteRegistry.RouteInfo::security)
                    .or("no match");
    }

    /// Control: the declared position resolves through the replicated entry.
    @Test
    void gateway_spacerAtItsDeclaredSlot_resolves() {
        assertThat(gatewayRoute(idThenEdit()).matchingShape("/users/42/edit").isPresent()).isTrue();
    }

    @Test
    void gateway_spacerAtTheWrongSlot_isNoMatch() {
        assertThat(gatewayRoute(idThenEdit()).matchingShape("/users/edit/42").isEmpty()).isTrue();
    }

    @Test
    void gateway_siblingsDifferingOnlyBySlot_keepTheirOwnPolicy() {
        var route = mixedPolicyRoute(ID_THEN_EDIT);

        assertThat(policyAt(route, "/users/42/edit")).isEqualTo(SecurityPolicy.publicRoute().asString());
        assertThat(policyAt(route, "/users/edit/42")).isEqualTo(SecurityPolicy.roleRequired("admin").asString());
    }

    /// The forwarder re-reads its candidates by shape key: the key of one sibling must not select the other.
    @Test
    void gateway_siblingShapeKey_selectsThatSiblingOnly() {
        var route = mixedPolicyRoute(ID_THEN_EDIT);
        var shapeKey = route.matchingShape("/users/42/edit").unwrap().shapeKey();
        var reread = route.withShapeKey(shapeKey);

        assertThat(policyAt(reread, "/users/42/edit")).isEqualTo(SecurityPolicy.publicRoute().asString());
        assertThat(reread.matchingShape("/users/edit/42").isEmpty()).isTrue();
    }

    /// A node drops from its remote view only the sibling it serves itself, not the one at the other position.
    @Test
    void gateway_remoteView_keepsTheSiblingServedOnlyElsewhere() {
        var local = idThenEdit();
        var remote = publish(PEER, EDIT_THEN_ID, new SpacerPositionSliceRoutes.EditThenIdSlice());
        var route = gatewayRoute(local, remote);
        var remoteView = local.publisher()
                              .localShapeKeys("GET",
                                              route.pathPrefix())
                              .flatMap(route::withoutShapeKeys)
                              .unwrap();

        assertThat(remoteView.nodes()).containsExactly(PEER);
        assertThat(remoteView.matchingShape("/users/edit/42").isPresent()).isTrue();
    }

    /// `/users/edit/edit` names the word at both positions, so both siblings admit it. Which one the gateway takes must not
    /// depend on the map's iteration order (seeded per JVM), or two ingresses would authorize it differently.
    @Test
    void gateway_pathBothSiblingsAdmit_isSelectedInAFixedOrder() {
        for (var index = 0; index < 16; index++) {
            var artifact = Artifact.artifact("org.example:mixed-" + index + ":1.0.0").unwrap();

            assertThat(policyAt(mixedPolicyRoute(artifact),
                                "/users/edit/edit")).as(artifact.asString())
                      .isEqualTo(SecurityPolicy.roleRequired("admin").asString());
        }
    }

    /// `/users/edit/edit` is served by whichever of the two siblings the host takes, and the host checks no limit on a
    /// forwarded request: the gateway must bound it by the smallest.
    @Test
    void gateway_pathBothSiblingsAdmit_isBoundedByTheStrictestLimit() {
        assertThat(bodyLimitAt(limitRoute(new SpacerPositionLimitSliceRoutes.StrictFirstSlice()),
                               "/users/edit/edit")).isEqualTo(SpacerPositionLimitSliceRoutes.SMALL);
    }

    @Test
    void gateway_siblingsDeclaredInReverseOrder_areBoundedByTheStrictestLimit() {
        assertThat(bodyLimitAt(limitRoute(new SpacerPositionLimitSliceRoutes.StrictLastSlice()),
                               "/users/edit/edit")).isEqualTo(SpacerPositionLimitSliceRoutes.SMALL);
    }

    @Test
    void gateway_limitsSwappedBetweenSiblings_areBoundedByTheStrictestLimit() {
        assertThat(bodyLimitAt(limitRoute(new SpacerPositionLimitSliceRoutes.SwappedSlice()),
                               "/users/edit/edit")).isEqualTo(SpacerPositionLimitSliceRoutes.SMALL);
    }

    @Test
    void gateway_pathOneSiblingAdmits_keepsThatSiblingsLimit() {
        assertThat(bodyLimitAt(limitRoute(new SpacerPositionLimitSliceRoutes.StrictFirstSlice()),
                               "/users/edit/42")).isEqualTo(SpacerPositionLimitSliceRoutes.LARGE);
    }

    /// The collection route admits `/users/42` by prefix, but a host that has the item route never serves that path
    /// with it, so its limit must not bound the item route.
    @Test
    void gateway_collectionLimit_doesNotBoundTheItemRoute() {
        assertThat(bodyLimitAt(limitRoute(new SpacerPositionLimitSliceRoutes.CollectionAndItemSlice()),
                               "/users/42")).isEqualTo(SpacerPositionLimitSliceRoutes.LARGE);
    }

    private static HttpRouteRegistry.RouteInfo limitRoute(Object slice) {
        return gatewayRoute(publish(PEER, ID_THEN_EDIT, slice));
    }

    private static long bodyLimitAt(HttpRouteRegistry.RouteInfo route, String path) {
        return route.matchingShape(path)
                    .map(HttpRouteRegistry.RouteInfo::uploadSpec)
                    .map(UploadSpec::maxBodyBytes)
                    .or(-1L);
    }

    private static SliceInvokerFacade stubInvokerFacade() {
        return new SliceInvokerFacade() {
            @Override
            public <R, T> Result<MethodHandle<R, T>> methodHandle(String a, String m, TypeToken<T> q, TypeToken<R> r) {
                return Causes.cause("stub").result();
            }
        };
    }

    private static final class RecordingCluster implements ClusterNode<KVCommand<AetherKey>> {
        private final NodeId self;
        private final List<ValuePut<NodeRoutesKey, NodeRoutesValue>> puts = new ArrayList<>();

        RecordingCluster(NodeId self) {
            this.self = self;
        }

        List<ValuePut<NodeRoutesKey, NodeRoutesValue>> nodeRoutePuts() {
            return puts;
        }

        @Override
        public NodeId self() {
            return self;
        }

        @Override
        public TopologyManager topologyManager() {
            return Assertions.fail("unused");
        }

        @Override
        public Promise<Unit> start() {
            return Promise.unitPromise();
        }

        @Override
        public Promise<Unit> stop() {
            return Promise.unitPromise();
        }

        @Override
        public <R> Promise<List<R>> apply(CorrelationId submissionId, List<KVCommand<AetherKey>> commands) {
            return apply(commands);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <R> Promise<List<R>> apply(List<KVCommand<AetherKey>> commands) {
            for (var command : commands) {
                if (command instanceof KVCommand.Put<AetherKey, ?> put && put.key() instanceof NodeRoutesKey key && put.value() instanceof NodeRoutesValue value) {
                    puts.add(new ValuePut<>(new KVCommand.Put<>(key, value), Option.none()));
                }
            }

            return (Promise<List<R>>)(Promise<?>) Promise.success(List.of());
        }
    }
}
