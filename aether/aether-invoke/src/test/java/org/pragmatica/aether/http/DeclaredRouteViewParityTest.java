// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.util.ArrayList;
import java.util.List;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.http.handler.RouteIdentity;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeclaredRouteKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeclaredRouteValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue.RouteEntry;
import org.pragmatica.aether.slice.kvstore.RouteState;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// The one-matcher-rule enforcer for the declared-route view (#3389): the view answers 503 for a request exactly when, once the row is
/// Published, the runtime would route that request to that row's route. The runtime side is computed here from the real
/// [HttpRouteRegistry] (its prefix rule, `findRoute`, then `matchingShape`, which selects through `RouteShapeSelector`, the rule the node's
/// own lookup applies), fed the template as the publisher would replicate it -- never from a copy of the rule.
///
/// The table is templates x methods x request paths: exact, deeper, sibling, no segment boundary. A request path that names a spacer literal
/// at a slot other than the declared one is NOT in the table: the replicated entry carries no spacer positions (#755), so the registry matches
/// a spacer by set membership while the view, like the hosting router, matches it by position; the view's positional rule is pinned in
/// `DeclaredRouteViewTest#spacerRoute_isMatchedByPositionNotMembership`.
class DeclaredRouteViewParityTest {
    private static final Artifact ARTIFACT = Artifact.artifact("org.test:orders:1.0.0").unwrap();
    private static final NodeId NODE = NodeId.nodeId("parity-node").unwrap();
    private static final RouteState.Declared DECLARED = RouteState.Declared.declared();

    private static final List<String> TEMPLATES = List.of("/orders",
                                                          "/orders/{id}",
                                                          "/orders/{id}/lines",
                                                          "/orders/{id}/lines/{line}",
                                                          "/orders/archive",
                                                          "/users/{id}/edit",
                                                          "/health");
    private static final List<String> METHODS = List.of("GET", "POST");
    private static final List<String> PATHS = List.of("/",
                                                      "/orders",
                                                      "/orders/",
                                                      "/orders/17",
                                                      "/orders/17/",
                                                      "/orders/17/lines",
                                                      "/orders/17/lines/3",
                                                      "/orders/17/lines/3/extra",
                                                      "/orders/17/notes",
                                                      "/orders/archive",
                                                      "/orders/archive/2024",
                                                      "/ordersx",
                                                      "/ordersx/17",
                                                      "/customers/17",
                                                      "/users/42/edit",
                                                      "/users/42/edit/7",
                                                      "/users/42",
                                                      "/health",
                                                      "/health/live",
                                                      "/healthz");

    @Test
    void theViewAnswersExactlyWhereTheRuntimeRoutes() {
        var mismatches = new ArrayList<String>();
        var routed = 0;
        var unrouted = 0;

        for (var template : TEMPLATES) {
            var view = viewDeclaring("GET", template);
            var registry = registryPublishing("GET", template);

            for (var method : METHODS) {
                for (var path : PATHS) {
                    var runtimeRoutes = registry.findRoute(method, path)
                                                .flatMap(route -> route.matchingShape(path))
                                                .isPresent();
                    var viewReports = !view.statesOf(method, path).isEmpty();

                    if (runtimeRoutes != viewReports) {
                        mismatches.add(method + " " + path + " against GET " + template + ": runtime routes=" + runtimeRoutes + ", view reports=" + viewReports);
                    }

                    routed += runtimeRoutes ? 1 : 0;
                    unrouted += runtimeRoutes ? 0 : 1;
                }
            }
        }

        assertThat(mismatches).as("every request the view and the runtime answer differently").isEmpty();
        assertThat(routed).as("control: the table has requests the runtime routes").isGreaterThan(TEMPLATES.size());
        assertThat(unrouted).as("control: the table has requests the runtime does not route").isGreaterThan(TEMPLATES.size());
    }

    /// The failure input: `GET /orders` declared, request `/orders/17`. Both sides route it, by the registry's prefix rule.
    @Test
    void zeroParameterTemplate_routesADeeperPathOnBothSides() {
        var runtime = registryPublishing("GET", "/orders").findRoute("GET", "/orders/17")
                                                          .flatMap(route -> route.matchingShape("/orders/17"));

        assertThat(runtime.isPresent()).as("control: the runtime routes /orders/17 to GET /orders once it is Published").isTrue();
        assertThat(viewDeclaring("GET", "/orders").statesOf("GET", "/orders/17")).containsExactly(DECLARED);
    }

    private static DeclaredRouteView viewDeclaring(String method, String template) {
        var view = DeclaredRouteView.declaredRouteView();
        var key = new DeclaredRouteKey(ARTIFACT, method, template);

        view.onPut(new ValuePut<>(new KVCommand.Put<>(key, DeclaredRouteValue.declaredRouteValue("blueprint", "attempt", DECLARED)), Option.none()));

        return view;
    }

    private static HttpRouteRegistry registryPublishing(String method, String template) {
        var identity = RouteIdentity.ofTemplate(method, template);
        var entry = new RouteEntry(identity.method(),
                                   identity.prefix(),
                                   "handle",
                                   "ACTIVE",
                                   100,
                                   0L,
                                   "PUBLIC",
                                   "PUBLIC",
                                   identity.arity(),
                                   identity.spacers(),
                                   identity.spacerSlots());
        var registry = HttpRouteRegistry.httpRouteRegistry();

        registry.onNodeRoutesPut(new ValuePut<>(new KVCommand.Put<>(NodeRoutesKey.nodeRoutesKey(NODE, ARTIFACT),
                                                                    NodeRoutesValue.nodeRoutesValue(List.of(entry))),
                                                Option.none()));

        return registry;
    }
}
