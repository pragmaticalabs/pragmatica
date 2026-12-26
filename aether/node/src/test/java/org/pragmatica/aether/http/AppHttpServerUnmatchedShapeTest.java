// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.TimeoutsConfig.ForwardingTimeouts;
import org.pragmatica.aether.http.adapter.RouteDecorator;
import org.pragmatica.aether.http.adapter.SliceRouter;
import org.pragmatica.aether.http.handler.HttpRequestContext;
import org.pragmatica.aether.http.handler.HttpResponseData;
import org.pragmatica.aether.http.handler.security.SecurityPolicy;
import org.pragmatica.aether.slice.kvstore.AetherKey.HttpNodeRouteKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue.RouteEntry;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.http.routing.SliceVersionRegistry;
import org.pragmatica.http.routing.VersioningMetricsSink;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

/// #3941: a path the longest base admits by prefix, while no route under it has a matching shape. No forwarder is wired, so a
/// request the server hands to the forwarder is answered "HTTP forwarding not available".
class AppHttpServerUnmatchedShapeTest {
    private static final NodeId SELF_NODE = NodeId.nodeId("unmatched-self").unwrap();
    private static final NodeId OTHER_NODE = NodeId.nodeId("unmatched-other").unwrap();
    private static final Artifact LOCAL = Artifact.artifact("com.example:unmatched-local:1.0.0").unwrap();
    private static final Artifact REMOTE = Artifact.artifact("com.example:unmatched-remote:1.0.0").unwrap();
    private static final Artifact LATE = Artifact.artifact("com.example:unmatched-late:1.0.0").unwrap();
    private static final String SERVED_LOCALLY = "served-by-local";
    private static final String PROPAGATING = "Route table propagating";
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final HttpRouteRegistry registry = HttpRouteRegistry.httpRouteRegistry();
    private Option<AppHttpServer> running = Option.none();

    @AfterEach
    void tearDown() {
        running.onPresent(server -> server.stop().await());
    }

    /// Here `GET /{name}`, elsewhere `GET /orders/{id}`. No later refresh makes a route match, so a 503 "retry" would never end.
    @Test
    void aPathNoRouteMatches_isNotFound_notAskedToRetry() throws Exception {
        var port = started("/", 1, "/orders/", 1);
        var response = get(port, "/zzz/yyy");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(404);
        assertThat(get(port, "/zzz").body()).as("control: the own shape").contains(SERVED_LOCALLY);
    }

    /// The registry holds a route that matches and the route table has not caught up: that request is asked to retry.
    @Test
    void aMatchingRouteTheTableDoesNotHoldYet_isAskedToRetry() throws Exception {
        var port = started("/", 1, "/orders/", 1);

        registry.onNodeRoutesPut(route(OTHER_NODE, LATE, "/late/", 1));

        var response = get(port, "/late/7");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(503);
        assertThat(response.body()).contains(PROPAGATING);
        assertThat(get(port, "/late/7/8").statusCode()).as("no shape of the late route matches").isEqualTo(404);
    }

    private int started(String ownPrefix, int ownArity, String otherPrefix, int otherArity) {
        var server = AppHttpServer.appHttpServer(AppHttpConfig.insecureAppHttpConfig(0),
                                                 ForwardingTimeouts.forwardingTimeouts(),
                                                 SELF_NODE,
                                                 registry,
                                                 Option.some(new OneRoute(ownPrefix, ownArity)),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none());

        running = Option.some(server);
        TlsProbe.requireStarted(server.start().await(), "app listener");
        server.onQuorumStateChange(ClusterStateNotification.active());
        for (var put : List.of(route(SELF_NODE, LOCAL, ownPrefix, ownArity), route(OTHER_NODE, REMOTE, otherPrefix, otherArity))) {
            registry.onNodeRoutesPut(put);
            server.onNodeRoutesPut(put);
        }

        return TlsProbe.requireBoundPort(server.boundPort(), "app listener");
    }

    private static ValuePut<NodeRoutesKey, NodeRoutesValue> route(NodeId node, Artifact artifact, String prefix, int arity) {
        var entry = RouteEntry.activeRoute("GET", prefix, "handle", "PUBLIC", "PUBLIC", arity, List.of());

        return new ValuePut<>(new KVCommand.Put<>(NodeRoutesKey.nodeRoutesKey(node, artifact),
                                                  NodeRoutesValue.nodeRoutesValue(List.of(entry))),
                              Option.none());
    }

    private HttpResponse<String> get(int port, String path) throws Exception {
        var request = HttpRequest.newBuilder().uri(URI.create("http://localhost:" + port + path)).GET().build();

        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    /// One GET route, resolved as the real publisher does: longest own base, then the shape; none when the shape misses.
    private final class OneRoute extends HostsNothingRoutePublisher {
        private final String prefix;
        private final int arity;

        private OneRoute(String prefix, int arity) {
            this.prefix = prefix;
            this.arity = arity;
        }

        @Override
        public Set<HttpNodeRouteKey> allLocalRoutes() {
            return Set.of(HttpNodeRouteKey.httpNodeRouteKey("GET", prefix, SELF_NODE));
        }

        @Override
        public Option<LocalRouteInfo> findLocalRoute(String method, String path) {
            var full = path.endsWith("/") ? path : path + "/";

            return Option.some(new LocalRouteInfo("GET", prefix, LOCAL.asString(), "handle", SecurityPolicy.publicRoute()))
                         .filter(_ -> full.startsWith(prefix))
                         .filter(_ -> arity == 0 || full.substring(prefix.length()).chars().filter(c -> c == '/').count() == arity);
        }

        @Override
        public Option<Set<String>> localShapeKeys(String method, String pathPrefix) {
            return Option.some(prefix.equals(pathPrefix)
                               ? Set.of(HttpRouteRegistry.RouteInfo.shapeKeyOf(arity, List.of(), List.of()))
                               : Set.of());
        }

        @Override
        public Option<SliceRouter> findLocalRouter(String method, String pathPrefix) {
            return Option.<SliceRouter>some(new CountedRouter()).filter(_ -> prefix.equals(pathPrefix));
        }
    }

    private final class CountedRouter implements SliceRouter {
        @Override
        public Promise<HttpResponseData> handle(HttpRequestContext context) {
            return Promise.success(HttpResponseData.httpResponseData(200, SERVED_LOCALLY));
        }

        @Override
        public SliceRouter withObservability(String sliceName, VersioningMetricsSink sink) {
            return this;
        }

        @Override
        public SliceRouter withInvocationCells(RouteDecorator decorator) {
            return this;
        }

        @Override
        public SliceVersionRegistry versionRegistry() {
            return SliceVersionRegistry.UNVERSIONED;
        }
    }
}
