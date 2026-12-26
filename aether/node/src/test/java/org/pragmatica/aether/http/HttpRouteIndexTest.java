// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.util.List;
import java.util.Set;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.http.HttpRouteIndex.RoutePick;
import org.pragmatica.aether.http.handler.security.SecurityPolicy;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue.RouteEntry;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #3941: every node picks the same route for a method and a path; what a node hosts decides only whether the pick is
/// [RoutePick.Local] or [RoutePick.Remote].
class HttpRouteIndexTest {
    private static final NodeId API_NODE = NodeId.nodeId("index-api").unwrap();
    private static final NodeId ADMIN_NODE = NodeId.nodeId("index-admin").unwrap();
    private static final Artifact API = Artifact.artifact("com.example:index-api:1.0.0").unwrap();
    private static final Artifact ADMIN = Artifact.artifact("com.example:index-admin:1.0.0").unwrap();
    private HttpRouteRegistry registry;

    @BeforeEach
    void setUp() {
        registry = HttpRouteRegistry.httpRouteRegistry();
    }

    @Test
    void everyNode_picksTheSameRoute_andOnlyItsHostServesItLocally() {
        publish(API_NODE, API, "/api/", 2);
        publish(ADMIN_NODE, ADMIN, "/api/admin/", 1);

        var onApiHost = hosting("/api/", Option.none()).pick("GET", "/api/admin/x/");
        var onAdminHost = hosting("/api/admin/", Option.none()).pick("GET", "/api/admin/x/");
        var onNeither = hostingNothing().pick("GET", "/api/admin/x/");

        assertThat(List.of(prefixOf(onApiHost), prefixOf(onAdminHost), prefixOf(onNeither))).containsOnly("/api/admin/");
        assertThat(onAdminHost).isInstanceOf(RoutePick.Local.class);
        assertThat(nodesOf(onApiHost)).containsExactly(ADMIN_NODE);
        assertThat(nodesOf(onNeither)).containsExactly(ADMIN_NODE);
    }

    @Test
    void aShorterRemoteRoute_leavesTheLongerLocalOnePicked() {
        publish(API_NODE, API, "/api/", 2);

        var pick = hosting("/api/admin/", Option.none()).pick("GET", "/api/admin/x/");

        assertThat(pick).isInstanceOf(RoutePick.Local.class);
        assertThat(prefixOf(pick)).isEqualTo("/api/admin/");
    }

    /// Two slices share `/orders/`: this node serves `GET /orders/`, the other one `GET /orders/{id}`.
    @Test
    void underASharedBase_theSiblingServedElsewhere_isRemote_andTheOwnOneIsLocal() {
        publish(API_NODE, API, "/orders/", 0);
        var ownShape = registry.findRoute("GET", "/orders/").unwrap().shapeKey();
        publish(ADMIN_NODE, ADMIN, "/orders/", 1);
        var index = hosting("/orders/", Option.some(Set.of(ownShape)));

        assertThat(nodesOf(index.pick("GET", "/orders/7/"))).containsExactly(ADMIN_NODE);
        assertThat(index.pick("GET", "/orders/")).isInstanceOf(RoutePick.Local.class);
    }

    @Test
    void aPathNoRouteAdmits_isUnrouted() {
        publish(API_NODE, API, "/api/", 1);

        assertThat(hosting("/api/", Option.none()).pick("GET", "/other/")).isEqualTo(RoutePick.Unrouted.UNROUTED);
        assertThat(hostingNothing().pick("POST", "/api/x/")).isEqualTo(RoutePick.Unrouted.UNROUTED);
    }

    private HttpRouteIndex hosting(String prefix, Option<Set<String>> shapeKeys) {
        return HttpRouteIndex.httpRouteIndex(registry, Option.some(new OneRoutePublisher(prefix, shapeKeys)));
    }

    private HttpRouteIndex hostingNothing() {
        return HttpRouteIndex.httpRouteIndex(registry, Option.some(new HostsNothingRoutePublisher()));
    }

    private void publish(NodeId node, Artifact artifact, String prefix, int arity) {
        var entry = RouteEntry.activeRoute("GET", prefix, "handle", "PUBLIC", "PUBLIC", arity, List.of());

        registry.onNodeRoutesPut(new ValuePut<>(new KVCommand.Put<>(NodeRoutesKey.nodeRoutesKey(node, artifact),
                                                                    NodeRoutesValue.nodeRoutesValue(List.of(entry))),
                                                Option.none()));
    }

    private static String prefixOf(RoutePick pick) {
        return switch (pick) {
            case RoutePick.Local local -> local.resolution().route().pathPrefix();
            case RoutePick.Remote remote -> remote.route().pathPrefix();
            case RoutePick.Unrouted _ -> "unrouted";
        };
    }

    private static Set<NodeId> nodesOf(RoutePick pick) {
        return switch (pick) {
            case RoutePick.Remote remote -> remote.route().nodes();
            case RoutePick.Local _, RoutePick.Unrouted _ -> Set.of();
        };
    }

    /// Hosts one `GET` route.
    private static final class OneRoutePublisher extends HostsNothingRoutePublisher {
        private final String prefix;
        private final Option<Set<String>> shapeKeys;

        private OneRoutePublisher(String prefix, Option<Set<String>> shapeKeys) {
            this.prefix = prefix;
            this.shapeKeys = shapeKeys;
        }

        @Override
        public Option<LocalRouteInfo> findLocalRoute(String method, String path) {
            return Option.some(new LocalRouteInfo("GET", prefix, API.asString(), "handle", SecurityPolicy.publicRoute()))
                         .filter(route -> route.httpMethod().equals(method) && path.startsWith(prefix));
        }

        @Override
        public Option<Set<String>> localShapeKeys(String method, String pathPrefix) {
            return shapeKeys;
        }
    }
}
