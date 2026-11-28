// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.TimeoutsConfig.ForwardingTimeouts;
import org.pragmatica.aether.http.handler.RouteIdentity;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeclaredRouteKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeclaredRouteValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue.RouteEntry;
import org.pragmatica.aether.slice.kvstore.RouteState;
import org.pragmatica.aether.update.DeploymentManager;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/// The one-matcher-rule enforcer against the PRODUCTION request path (#3389, CTO ruling on v3880a F1): over a multi-template table, the
/// declared-route view answers 503 for a request exactly when the same request, once the routes are Published, is served by a route.
///
/// Both sides are `handleRequestInScope` (through `AppHttpServerAdapter.handleRequest`), never `HttpRouteRegistry.findMatchingRoute`: one real
/// server holds the table as Declared rows and an empty registry (the loading side); a second holds the same templates as published node
/// routes in its route snapshot (the serving side), where "served by a route" is the request being handed to the forwarder, which the test
/// server lacks, so the answer is 503 "HTTP forwarding not available". The registry's own matcher (`TreeMap.floorEntry`) is a third rule that
/// the dispatch does not use; a request it routes differently surfaces as "Route table propagating" on the serving side, which is not a
/// route serving it.
///
/// A request the dispatch hands to the forwarder is not always served: when no sibling's shape matches it, `RouteInfo.servingShape` falls back
/// to the whole base ("the host would answer 404", `HttpRouteRegistry` :181-185) and the host answers the 404 itself. That hand-off is the
/// outcome `HANDED_OFF_UNSERVED`, told from a served one by the published route's own `matchingShape`; the view answers 404 for it, as the host
/// will. `matchingShape` alone admits any path to an arity-0 route, so a route is asked only for a path under its own prefix.
class DeclaredRouteDispatchParityTest {
    private static final Artifact ARTIFACT = Artifact.artifact("org.test:orders:1.0.0").unwrap();
    private static final NodeId SELF = NodeId.nodeId("parity-self").unwrap();
    private static final NodeId HOST = NodeId.nodeId("parity-host").unwrap();
    private static final String LOADING = "declared and still loading";
    private static final String SERVED = "forwarding not available";
    private static final String PROPAGATING = "Route table propagating";

    private record Route(String method, String template) {}

    /// v3880a's probe table: `/orders/zzz/{x}` sorts after the shorter siblings, so `floorEntry` drops them for `/orders/zzz`, `/orders/mmm`,
    /// `/orders/zzzz` while the dispatch (longest prefix, then the serving shape) routes them.
    private static final List<Route> PROBE_TABLE = List.of(new Route("GET", "/orders/{id}"),
                                                           new Route("GET", "/orders/archive"),
                                                           new Route("GET", "/orders"),
                                                           new Route("GET", "/orders/zzz/{x}"));
    /// No zero-parameter GET base: every sibling must be told apart by its own shape, across methods.
    private static final List<Route> MIXED_TABLE = List.of(new Route("GET", "/orders/{id}"),
                                                           new Route("GET", "/orders/archive"),
                                                           new Route("GET", "/orders/zzz/{x}"),
                                                           new Route("GET", "/orders/{id}/lines"),
                                                           new Route("POST", "/orders/{id}"),
                                                           new Route("DELETE", "/orders"),
                                                           new Route("GET", "/users/{id}/edit"));
    private static final List<String> METHODS = List.of("GET", "POST", "DELETE", "PUT");
    private static final List<String> PATHS = List.of("/",
                                                      "/orders",
                                                      "/orders/",
                                                      "/orders/17",
                                                      "/orders/17/",
                                                      "/orders/zzz",
                                                      "/orders/mmm",
                                                      "/orders/zzzz",
                                                      "/orders/zzz/4",
                                                      "/orders/zzz/4/extra",
                                                      "/orders/17/lines",
                                                      "/orders/17/lines/3",
                                                      "/orders/17/notes",
                                                      "/orders/archive",
                                                      "/orders/archive/2024",
                                                      "/ordersx",
                                                      "/ordersx/17",
                                                      "/customers/17",
                                                      "/users/42/edit",
                                                      "/users/42");

    private AppHttpServer loading;
    private AppHttpServer serving;

    @BeforeEach
    void setUp() {
        loading = startedServer(HttpRouteRegistry.httpRouteRegistry());
    }

    @AfterEach
    void tearDown() {
        loading.stop().await();
        if (serving != null) {
            serving.stop().await();
        }
    }

    private static AppHttpServer startedServer(HttpRouteRegistry registry) {
        var server = AppHttpServer.appHttpServer(AppHttpConfig.insecureAppHttpConfig(0),
                                                 ForwardingTimeouts.forwardingTimeouts(),
                                                 SELF,
                                                 registry,
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.<DeploymentManager>none());

        TlsProbe.requireStarted(server.start().await(), "app listener");

        return server;
    }

    private enum Outcome {
        LOADING,
        SERVED,
        HANDED_OFF_UNSERVED,
        PROPAGATING,
        NOT_FOUND
    }

    private static Outcome outcomeOf(AppHttpServer server, String method, String path) {
        var answers = RecordedDispatch.dispatch(server, method, path);

        assertThat(answers).as("%s %s is answered exactly once", method, path).hasSize(1);
        var answer = answers.getFirst();

        if (answer.status() == HttpStatus.NOT_FOUND) {
            return Outcome.NOT_FOUND;
        }

        assertThat(answer.status()).as("%s %s: the only other answer is a 503", method, path).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

        return answer.mentions(LOADING)
               ? Outcome.LOADING
               : answer.mentions(SERVED)
                 ? handedOff(server, method, path)
                 : propagating(answer, method, path);
    }

    private static Outcome handedOff(AppHttpServer server, String method, String path) {
        var normalizedPath = slashed(path);
        var hostServes = server.currentRouteTable()
                               .remoteRoutes()
                               .stream()
                               .filter(route -> route.httpMethod().equalsIgnoreCase(method))
                               .filter(route -> normalizedPath.startsWith(slashed(route.pathPrefix())))
                               .anyMatch(route -> route.matchingShape(normalizedPath).isPresent());

        return hostServes
               ? Outcome.SERVED
               : Outcome.HANDED_OFF_UNSERVED;
    }

    private static String slashed(String path) {
        return path.endsWith("/")
               ? path
               : path + "/";
    }

    private static Outcome propagating(RecordedDispatch.Answer answer, String method, String path) {
        assertThat(answer.body()).as("%s %s: a 503 that is neither loading nor served is the registry-has-it branch", method, path).contains(PROPAGATING);

        return Outcome.PROPAGATING;
    }

    private void declare(List<Route> table) {
        for (var route : table) {
            var key = new DeclaredRouteKey(ARTIFACT, route.method(), route.template());

            loading.onDeclaredRoutePut(new ValuePut<>(new KVCommand.Put<>(key,
                                                                          DeclaredRouteValue.declaredRouteValue("blueprint",
                                                                                                                "attempt",
                                                                                                                RouteState.Declared.declared())),
                                                      Option.none()));
        }
    }

    /// The Published side: the templates as a node would replicate them, in the registry AND the server's route snapshot (the snapshot is
    /// rebuilt on the server's own node-routes notification, asynchronously, so the test waits for it).
    private void publish(List<Route> table) {
        var registry = HttpRouteRegistry.httpRouteRegistry();

        serving = startedServer(registry);
        var entries = table.stream().map(DeclaredRouteDispatchParityTest::entryOf).toList();
        var put = new ValuePut<>(new KVCommand.Put<>(NodeRoutesKey.nodeRoutesKey(HOST, ARTIFACT), NodeRoutesValue.nodeRoutesValue(entries)),
                                 Option.<NodeRoutesValue>none());

        registry.onNodeRoutesPut(put);
        serving.onNodeRoutesPut(put);
        await().atMost(Duration.ofSeconds(20))
               .until(() -> !serving.currentRouteTable().remoteRoutes().isEmpty());
    }

    private static RouteEntry entryOf(Route route) {
        var identity = RouteIdentity.ofTemplate(route.method(), route.template());

        return new RouteEntry(identity.method(),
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
    }

    private int[] assertParity(List<Route> table) {
        declare(table);
        publish(table);
        var mismatches = new ArrayList<String>();
        var counts = new int[Outcome.values().length];

        for (var method : METHODS) {
            for (var path : PATHS) {
                var whileLoading = outcomeOf(loading, method, path);
                var oncePublished = outcomeOf(serving, method, path);

                counts[oncePublished.ordinal()]++;
                if ((whileLoading == Outcome.LOADING) != (oncePublished == Outcome.SERVED)) {
                    mismatches.add(method + " " + path + ": declared answers " + whileLoading + ", published answers " + oncePublished);
                }
            }
        }

        assertThat(mismatches).as("every request the view and the dispatch answer differently").isEmpty();
        assertThat(counts[Outcome.SERVED.ordinal()]).as("control: the table has requests a route serves").isPositive();
        assertThat(counts[Outcome.NOT_FOUND.ordinal()]).as("control: the table has requests no route serves").isPositive();

        return counts;
    }

    /// Red when: the view's matcher and the dispatch matcher (`findMatchingRemoteRoute`, longest prefix then serving shape) give a request
    /// different answers, over the table where the registry's `floorEntry` matcher drops a shorter prefix (`/orders/zzz`, `/orders/mmm`,
    /// `/orders/zzzz`).
    @Test
    void probeTable_theViewAnswersWhereTheDispatchServes() {
        assertParity(PROBE_TABLE);
    }

    /// Red when: as above, over a table that mixes methods and has no zero-parameter GET base, so a sibling is told apart by its own shape.
    @Test
    void mixedTable_theViewAnswersWhereTheDispatchServes() {
        var counts = assertParity(MIXED_TABLE);

        assertThat(counts[Outcome.HANDED_OFF_UNSERVED.ordinal()]).as("control: the table has requests the dispatch hands on that no shape serves")
                                                                  .isPositive();
    }
}
