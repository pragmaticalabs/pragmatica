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
import java.util.concurrent.atomic.AtomicInteger;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.Version;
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
import org.pragmatica.aether.update.DeploymentManager;
import org.pragmatica.aether.update.DeploymentManager.ActiveRouting;
import org.pragmatica.aether.update.VersionRouting;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.http.routing.SliceVersionRegistry;
import org.pragmatica.http.routing.VersioningMetricsSink;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;


/// #1674, #3941: the node that receives a request picks the route by the longest prefix served anywhere in the cluster, and
/// takes the policy from that same pick. This node hosts `/api/`; `/api/admin/` is served by another one. No forwarder is
/// wired, so a request the server hands to the forwarder is answered "HTTP forwarding not available".
class AppHttpServerClusterWideRouteTest {
    private static final NodeId SELF_NODE = NodeId.nodeId("cluster-wide-self").unwrap();
    private static final NodeId OTHER_NODE = NodeId.nodeId("cluster-wide-other").unwrap();
    private static final Artifact LOCAL = Artifact.artifact("com.example:wide-local:1.0.0").unwrap();
    private static final Artifact REMOTE = Artifact.artifact("com.example:wide-remote:1.0.0").unwrap();
    private static final String FORWARDED = "HTTP forwarding not available";
    private static final String SERVED_LOCALLY = "served-by-local";
    private final AtomicInteger localCalls = new AtomicInteger();
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private Option<AppHttpServer> running = Option.none();

    @BeforeEach
    void setUp() {
        localCalls.set(0);
    }

    @AfterEach
    void tearDown() {
        running.onPresent(server -> server.stop().await());
    }

    @Test
    void aLongerRemoteRoute_isForwarded_andTheLocalSliceIsNeverInvoked() throws Exception {
        var port = started(SecurityPolicy.publicRoute(), "/api/admin/", SecurityPolicy.publicRoute());
        var response = get(port, "/api/admin/x");

        assertThat(response.body()).contains(FORWARDED);
        assertThat(localCalls).hasValue(0);
    }

    @Test
    void theLocalRoutesStricterPolicy_doesNotGovernARequestForTheLongerRemoteRoute() throws Exception {
        var port = started(SecurityPolicy.apiKeyRequired(), "/api/admin/", SecurityPolicy.publicRoute());

        assertThat(get(port, "/api/admin/x").body()).contains(FORWARDED);
        assertThat(get(port, "/api/other").body()).as("the local route keeps its own policy")
                                                  .doesNotContain(FORWARDED)
                                                  .doesNotContain(SERVED_LOCALLY);
    }

    @Test
    void theLongerRemoteRoutesPolicy_governs_whenTheLocalRouteIsPublic() throws Exception {
        var port = started(SecurityPolicy.publicRoute(), "/api/admin/", SecurityPolicy.apiKeyRequired());

        assertThat(get(port, "/api/admin/x").body()).as("refused by the policy, neither forwarded nor served")
                                                    .doesNotContain(FORWARDED)
                                                    .doesNotContain(SERVED_LOCALLY);
        assertThat(localCalls).hasValue(0);
    }

    @Test
    void aShorterRemoteRoute_leavesTheRequestToTheLocalSlice() throws Exception {
        var port = started(SecurityPolicy.publicRoute(), "/", SecurityPolicy.publicRoute());

        assertThat(get(port, "/api/admin/x").body()).contains(SERVED_LOCALLY);
    }

    /// Without quorum nothing is forwarded, but the pick does not change: the request is refused, not handed to `/api/`.
    @Test
    void withoutQuorum_aRequestForTheLongerRemoteRoute_isRefused_notServedLocally() throws Exception {
        var port = started(SecurityPolicy.publicRoute(), "/api/admin/", SecurityPolicy.publicRoute());

        running.onPresent(server -> server.onQuorumStateChange(ClusterStateNotification.passive()));

        assertThat(get(port, "/api/admin/x").statusCode()).isEqualTo(503);
        assertThat(get(port, "/api/other").body()).contains(SERVED_LOCALLY);
        assertThat(localCalls).hasValue(1);
    }

    /// A deployment strategy chooses the version of a route, never the route. All traffic belongs to the new version, this node
    /// serves the old one, and the only other route that admits the path is the broader `/`: the request stays here.
    @Test
    void aStrategyForward_withNoTargetOfTheSameRoute_isServedLocally_notByAnotherRoute() throws Exception {
        var port = started(SecurityPolicy.publicRoute(),
                           remoteRoute("/", SecurityPolicy.publicRoute(), 2),
                           Option.some(allTrafficToTheNewVersion()));

        assertThat(get(port, "/api/other").body()).contains(SERVED_LOCALLY);
        assertThat(localCalls).hasValue(1);
    }

    /// The route table keeps no remote entry for a route this node serves too, so the strategy finds no target here either.
    /// Reaching the other version on another node is not built (#3941 report, ruling B).
    @Test
    void aStrategyForward_whoseRouteIsServedElsewhereToo_isServedLocally() throws Exception {
        var port = started(SecurityPolicy.publicRoute(),
                           remoteRoute("/api/", SecurityPolicy.publicRoute(), 1),
                           Option.some(allTrafficToTheNewVersion()));

        assertThat(get(port, "/api/other").body()).contains(SERVED_LOCALLY);
        assertThat(localCalls).hasValue(1);
    }

    private static DeploymentManager allTrafficToTheNewVersion() {
        var manager = mock(DeploymentManager.class);
        var routing = new ActiveRouting(VersionRouting.ALL_NEW, LOCAL.version(), Version.version("2.0.0").unwrap());

        when(manager.activeRouting(LOCAL.base())).thenReturn(Option.some(routing));

        return manager;
    }

    private int started(SecurityPolicy localPolicy, String remotePrefix, SecurityPolicy remotePolicy) {
        return started(localPolicy, remoteRoute(remotePrefix, remotePolicy, 1), Option.none());
    }

    private int started(SecurityPolicy localPolicy,
                        ValuePut<NodeRoutesKey, NodeRoutesValue> remoteRoute,
                        Option<DeploymentManager> strategy) {
        var registry = HttpRouteRegistry.httpRouteRegistry();
        var server = AppHttpServer.appHttpServer(AppHttpConfig.insecureAppHttpConfig(0),
                                                 ForwardingTimeouts.forwardingTimeouts(),
                                                 SELF_NODE,
                                                 registry,
                                                 Option.some(new ApiPublisher(localPolicy)),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 Option.none(),
                                                 strategy);

        running = Option.some(server);
        TlsProbe.requireStarted(server.start().await(), "app listener");
        server.onQuorumStateChange(ClusterStateNotification.active());
        // The node's order: the registry learns a publication first, then the server rebuilds its table from it.
        registry.onNodeRoutesPut(remoteRoute);
        server.onNodeRoutesPut(remoteRoute);

        return TlsProbe.requireBoundPort(server.boundPort(), "app listener");
    }

    private static ValuePut<NodeRoutesKey, NodeRoutesValue> remoteRoute(String prefix, SecurityPolicy policy, int arity) {
        var entry = RouteEntry.activeRoute("GET", prefix, "handle", policy.asString(), policy.asString(), arity, List.of());

        return new ValuePut<>(new KVCommand.Put<>(NodeRoutesKey.nodeRoutesKey(OTHER_NODE, REMOTE),
                                                  NodeRoutesValue.nodeRoutesValue(List.of(entry))),
                              Option.none());
    }

    private HttpResponse<String> get(int port, String path) throws Exception {
        var request = HttpRequest.newBuilder().uri(URI.create("http://localhost:" + port + path)).GET().build();

        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    /// Hosts one route, `GET /api/`.
    private final class ApiPublisher extends HostsNothingRoutePublisher {
        private static final String PREFIX = "/api/";
        private final SecurityPolicy policy;

        private ApiPublisher(SecurityPolicy policy) {
            this.policy = policy;
        }

        @Override
        public Set<HttpNodeRouteKey> allLocalRoutes() {
            return Set.of(HttpNodeRouteKey.httpNodeRouteKey("GET", PREFIX, SELF_NODE));
        }

        @Override
        public Option<LocalRouteInfo> findLocalRoute(String method, String path) {
            return Option.some(new LocalRouteInfo("GET", PREFIX, LOCAL.asString(), "handle", policy))
                         .filter(route -> path.startsWith(route.pathPrefix()));
        }

        @Override
        public Option<SliceRouter> findLocalRouter(String method, String prefix) {
            return Option.<SliceRouter>some(new CountedRouter()).filter(_ -> PREFIX.equals(prefix));
        }
    }

    private final class CountedRouter implements SliceRouter {
        @Override
        public Promise<HttpResponseData> handle(HttpRequestContext context) {
            localCalls.incrementAndGet();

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
