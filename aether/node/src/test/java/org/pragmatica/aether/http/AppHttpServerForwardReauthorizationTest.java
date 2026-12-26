// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.netty.buffer.ByteBuf;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.JwtConfig;
import org.pragmatica.aether.config.SecurityMode;
import org.pragmatica.aether.config.TimeoutsConfig.ForwardingTimeouts;
import org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardNotApplied;
import org.pragmatica.aether.http.HttpRoutePublisher.LocalResolution;
import org.pragmatica.aether.http.HttpRoutePublisher.LocalRouteInfo;
import org.pragmatica.aether.http.adapter.RouteDecorator;
import org.pragmatica.aether.http.adapter.SliceRouter;
import org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardRequest;
import org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardResponse;
import org.pragmatica.aether.http.handler.HttpRequestContext;
import org.pragmatica.aether.http.handler.HttpResponseData;
import org.pragmatica.aether.http.handler.security.SecurityPolicy;
import org.pragmatica.aether.slice.ObservabilityCellRegistrar;
import org.pragmatica.aether.slice.SliceInvokerFacade;
import org.pragmatica.aether.slice.blueprint.SecurityOverrides;
import org.pragmatica.aether.slice.kvstore.AetherKey.HttpNodeRouteKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue.RouteEntry;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.http.ProblemDetailJson;
import org.pragmatica.http.routing.SliceVersionRegistry;
import org.pragmatica.http.routing.VersioningMetricsSink;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Deadline;
import org.pragmatica.net.tcp.Server;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.testlogging.LogCapture;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.lang.io.TimeSpan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.Unit.unit;

/// #1659 (v1670 addendum): the HOST re-authorizes a forwarded request against the route it will serve it by -- its own
/// longest local match. The ingress authorized against its own view, which during propagation can lack a narrower,
/// stricter child route the host already serves: the ingress sees only a PUBLIC `/api/` and forwards
/// `/api/admin/secret`, and the host serves it through its local `/api/admin/` (`role:admin`). The host must refuse.
/// "The ingress's view lacked the child" is modelled by the forward itself: whatever the ingress checked, this host
/// sees only the forwarded request and its own routes.
class AppHttpServerForwardReauthorizationTest {
    private static final NodeId SELF_NODE = NodeId.nodeId("reauth-host").unwrap();
    private static final NodeId SENDER_NODE = NodeId.nodeId("reauth-ingress").unwrap();
    private static final Artifact TEST_ARTIFACT = Artifact.artifact("com.example:svc:1.0.0").unwrap();
    private static final String VALID_API_KEY = "reauth-test-key-24680";
    private static final int TEST_PORT = 18094;

    private RecordingClusterNetwork network;
    private CapturingSerializer serializer;
    private CountingRouter router;

    @BeforeEach
    void setUp() {
        network = new RecordingClusterNetwork();
        serializer = new CapturingSerializer();
        router = new CountingRouter();
    }

    private AppHttpServer hostServing(String prefix, SecurityPolicy policy, HttpRequestContext forwarded) {
        return hostServing(new StubRoutePublisher("GET", prefix, SELF_NODE, router, policy, policy), forwarded);
    }

    private AppHttpServer hostServing(StubRoutePublisher publisher, HttpRequestContext forwarded) {
        return hostServing(AppHttpConfig.appHttpConfig(TEST_PORT, Set.of(VALID_API_KEY)), publisher, forwarded);
    }

    private AppHttpServer hostServing(AppHttpConfig config, StubRoutePublisher publisher, HttpRequestContext forwarded) {
        return hostServing(config, publisher, forwarded, HttpRouteRegistry.httpRouteRegistry());
    }

    private AppHttpServer hostServing(AppHttpConfig config,
                                      StubRoutePublisher publisher,
                                      HttpRequestContext forwarded,
                                      HttpRouteRegistry registry) {
        return AppHttpServer.appHttpServer(config,
                                           ForwardingTimeouts.forwardingTimeouts(),
                                           SELF_NODE,
                                           registry,
                                           Option.some(publisher),
                                           Option.some(network),
                                           Option.some(serializer),
                                           Option.some(new StubDeserializer(forwarded)),
                                           Option.none(),
                                           Option.none(),
                                           Option.none(),
                                           Option.none(),
                                           Option.<org.pragmatica.aether.update.DeploymentManager>none());
    }

    /// #1674, #3941: the host picks the route by the same cluster-wide index as the ingress. A request whose route is
    /// `/api/admin/`, served elsewhere, is given back as not applied, never served by this host's broader `/api/`.
    @Test
    void forwardedRequest_whoseRouteIsServedElsewhere_isGivenBack_andNeverDispatched() {
        var registry = HttpRouteRegistry.httpRouteRegistry();
        var elsewhere = NodeRoutesValue.nodeRoutesValue(List.of(RouteEntry.activeRoute("GET", "/api/admin/", "create")));

        registry.onNodeRoutesPut(new ValuePut<>(new KVCommand.Put<>(NodeRoutesKey.nodeRoutesKey(NodeId.nodeId("elsewhere").unwrap(),
                                                                                                TEST_ARTIFACT),
                                                                    elsewhere),
                                                Option.none()));

        var forwarded = withApiKey("/api/admin/x");
        var host = hostServing(AppHttpConfig.appHttpConfig(TEST_PORT, Set.of(VALID_API_KEY)),
                               new StubRoutePublisher("GET",
                                                      "/api/",
                                                      SELF_NODE,
                                                      router,
                                                      SecurityPolicy.publicRoute(),
                                                      SecurityPolicy.publicRoute()),
                               forwarded,
                               registry);

        host.onHttpForwardRequest(forwardRequest("corr-elsewhere"));

        assertThat(router.handleCount()).as("the broader local slice must not answer").isZero();
        assertThat(network.sentMessages()).singleElement().isInstanceOf(HttpForwardNotApplied.class);
    }

    @Test
    void forwardedRequest_hostServesAStricterChildRoute_refusesWith403_andNeverDispatches() {
        var host = hostServing("/api/admin/", SecurityPolicy.roleRequired("admin"), withApiKey("/api/admin/secret"));

        host.onHttpForwardRequest(forwardRequest("corr-child"));

        var relayed = relayedResponse();

        assertThat(relayed.statusCode()).as("the host's own route policy refuses: %s", body(relayed)).isEqualTo(403);
        assertThat(body(relayed)).contains("role 'admin' required");
        assertThat(router.handleCount()).as("a refused request must never reach the slice").isZero();
    }

    /// Also the HOST half of v1670's P5 (the rollout forward): the host refuses whatever its own route refuses, however
    /// the forward arose. The ingress half -- an ingress under a rollout forwarding a request it admitted under a
    /// PUBLIC local parent -- is not modelled here; no test combines the two halves.
    @Test
    void forwardedRequest_withoutACredential_isRefusedWith401_andTheChallengeHeader() {
        var host = hostServing("/api/admin/", SecurityPolicy.roleRequired("admin"), withoutCredential("/api/admin/secret"));

        host.onHttpForwardRequest(forwardRequest("corr-anon"));

        var relayed = relayedResponse();

        assertThat(relayed.statusCode()).isEqualTo(401);
        assertThat(relayed.headers()).containsEntry("WWW-Authenticate", "ApiKey realm=\"Aether\"");
        assertThat(router.handleCount()).isZero();
    }

    /// #2926: a refused (unknown) key relays 401 with the `invalid_token` error code, not 403 without a challenge.
    @Test
    void forwardedRequest_withAnInvalidKey_isRefusedWith401_andTheInvalidTokenChallenge() {
        var host = hostServing("/api/admin/", SecurityPolicy.roleRequired("admin"), withInvalidKey("/api/admin/secret"));

        host.onHttpForwardRequest(forwardRequest("corr-bad-key"));

        var relayed = relayedResponse();

        assertThat(relayed.statusCode()).isEqualTo(401);
        assertThat(relayed.headers()).containsEntry("WWW-Authenticate", "ApiKey realm=\"Aether\", error=\"invalid_token\"");
        assertThat(body(relayed)).doesNotContain("not-a-valid-key");
        assertThat(router.handleCount()).isZero();
    }

    /// #2156: under JWT mode the relayed challenge names the FIRST configured `auth_schemes` entry.
    @Test
    void forwardedRequest_withoutACredential_underJwt_challengesWithTheFirstConfiguredScheme() {
        var jwt = JwtConfig.jwtConfig("http://127.0.0.1:1/.well-known/jwks.json",
                                      Option.empty(),
                                      Option.empty(),
                                      "role",
                                      3600,
                                      30,
                                      List.of("Token", "Bearer"))
                           .unwrap();
        var config = AppHttpConfig.appHttpConfig(true,
                                                 TEST_PORT,
                                                 Map.of(),
                                                 AppHttpConfig.DEFAULT_MAX_REQUEST_SIZE,
                                                 SecurityMode.JWT,
                                                 Option.some(jwt),
                                                 HttpProtocol.H1)
                                  .unwrap();
        var policy = SecurityPolicy.roleRequired("admin");
        var host = hostServing(config,
                               new StubRoutePublisher("GET", "/api/admin/", SELF_NODE, router, policy, policy),
                               withoutCredential("/api/admin/secret"));

        host.onHttpForwardRequest(forwardRequest("corr-jwt-anon"));

        var relayed = relayedResponse();

        assertThat(relayed.statusCode()).isEqualTo(401);
        assertThat(relayed.headers()).containsEntry("WWW-Authenticate", "Token realm=\"Aether\"");
        assertThat(router.handleCount()).isZero();
    }

    /// #2926: a malformed token under JWT mode relays 401 with the first scheme and `error="invalid_token"`.
    @Test
    void forwardedRequest_withAMalformedJwt_underJwt_isRefusedWith401_andTheInvalidTokenChallenge() {
        var jwt = JwtConfig.jwtConfig("http://127.0.0.1:1/.well-known/jwks.json", Option.empty(), Option.empty(), "role", 3600, 30,
                                      List.of("Token", "Bearer"))
                           .unwrap();
        var config = AppHttpConfig.appHttpConfig(true, TEST_PORT, Map.of(), AppHttpConfig.DEFAULT_MAX_REQUEST_SIZE, SecurityMode.JWT,
                                                 Option.some(jwt), HttpProtocol.H1)
                                  .unwrap();
        var policy = SecurityPolicy.roleRequired("admin");
        var forwarded = HttpRequestContext.httpRequestContext("/api/admin/secret", "GET", Map.of(),
                                                              Map.of("Authorization", List.of("Token not-a-jwt")), "req-fwd");
        var host = hostServing(config, new StubRoutePublisher("GET", "/api/admin/", SELF_NODE, router, policy, policy), forwarded);

        host.onHttpForwardRequest(forwardRequest("corr-jwt-bad"));

        var relayed = relayedResponse();

        assertThat(relayed.statusCode()).isEqualTo(401);
        assertThat(relayed.headers()).containsEntry("WWW-Authenticate", "Token realm=\"Aether\", error=\"invalid_token\"");
        assertThat(router.handleCount()).isZero();
    }

    /// #2926: a refusal on the FORWARD path is the same response as the direct refusal of the same request -- status,
    /// presence and exact text of `WWW-Authenticate` (including `error=`). One real listener answers the request
    /// directly; the same host object relays the same request as a forward. Every row's expected status and challenge
    /// is also pinned literally, so two identically wrong paths cannot pass.
    @Test
    void forwardedRefusal_isTheDirectRefusal_status_andChallenge() throws Exception {
        var invalidKey = Map.of("X-API-Key", "not-a-valid-key");
        var validKey = Map.of("X-API-Key", VALID_API_KEY);
        var malformedJwt = Map.of("Authorization", "Bearer not-a-jwt");
        var unverifiableJwt = Map.of("Authorization", "Bearer " + jwtWithKid("k1"));

        assertParity("401 invalid_token", apiKeyConfig(), invalidKey, 401, "ApiKey realm=\"Aether\", error=\"invalid_token\"", "security-error.invalid-credentials");
        assertParity("401 missing", apiKeyConfig(), Map.of(), 401, "ApiKey realm=\"Aether\"", "security-error.missing-credentials");
        assertParity("403 role", apiKeyConfig(), validKey, 403, null, "security-error.insufficient-role");
        assertParity("401 jwt invalid_token", jwtConfig(), malformedJwt, 401, "Bearer realm=\"Aether\", error=\"invalid_token\"", "security-error.invalid-credentials");
        assertParity("503 jwks", jwtConfig(), unverifiableJwt, 503, null, "security-error.jwks-fetch-failed");
    }

    private static final String URN_PREFIX = "urn:pragmatica:problem:";

    private void assertParity(String label,
                              AppHttpConfig config,
                              Map<String, String> credential,
                              int status,
                              String challenge,
                              String type)
        throws Exception {
        network = new RecordingClusterNetwork();
        serializer = new CapturingSerializer();
        router = new CountingRouter();

        var forwarded = HttpRequestContext.httpRequestContext("/api/admin/secret",
                                                              "GET",
                                                              Map.of(),
                                                              credential.entrySet()
                                                                        .stream()
                                                                        .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey,
                                                                                                                   entry -> List.of(entry.getValue()))),
                                                              "req-fwd");
        var policy = SecurityPolicy.roleRequired("admin");
        var host = hostServing(config, new StubRoutePublisher("GET", "/api/admin/", SELF_NODE, router, policy, policy), forwarded);

        TlsProbe.requireStarted(host.start().await(), "app listener");

        try {
            var direct = directRefusal(TlsProbe.requireBoundPort(host.boundPort(), "app listener"), credential);

            host.onHttpForwardRequest(forwardRequest("corr-parity"));

            var relayed = relayedResponse();

            assertThat(direct.statusCode()).as(label + " direct status").isEqualTo(status);
            assertThat(relayed.statusCode()).as(label + " forwarded status").isEqualTo(status);
            assertThat(direct.headers().firstValue("WWW-Authenticate").orElse(null)).as(label + " direct challenge").isEqualTo(challenge);
            assertThat(relayed.headers().get("WWW-Authenticate")).as(label + " forwarded challenge").isEqualTo(challenge);
            // #2791: both refusals are problem documents, the forwarded one built by the host that refused it.
            assertThat(direct.headers().firstValue("Content-Type").orElse("")).as(label + " direct content type").startsWith("application/problem+json");
            assertThat(relayed.headers().get("Content-Type")).as(label + " forwarded content type").startsWith("application/problem+json");
            var relayedProblem = ProblemDetailJson.CODEC.decode(relayed.body()).unwrap();

            assertThat(relayedProblem.status()).as(label + " forwarded body").isEqualTo(status);
            // #2791: the type is derived from the refusing cause, identically on both paths.
            assertThat(relayedProblem.type()).as(label + " forwarded type").isEqualTo(URN_PREFIX + type);
            assertThat(ProblemDetailJson.CODEC.decode(direct.body().getBytes(java.nio.charset.StandardCharsets.UTF_8)).unwrap().type())
                .as(label + " direct type").isEqualTo(URN_PREFIX + type);
            assertThat(router.handleCount()).as(label + " never dispatched").isZero();
        } finally {
            host.stop().await();
        }
    }

    private static java.net.http.HttpResponse<String> directRefusal(int port, Map<String, String> credential) throws Exception {
        var builder = java.net.http.HttpRequest.newBuilder()
                                               .uri(java.net.URI.create("http://localhost:" + port + "/api/admin/secret"))
                                               .GET();

        credential.forEach(builder::header);

        try (var client = java.net.http.HttpClient.newHttpClient()) {
            return client.send(builder.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
        }
    }

    private static AppHttpConfig apiKeyConfig() {
        return AppHttpConfig.appHttpConfig(0, Set.of(VALID_API_KEY));
    }

    /// The JWKS endpoint is unreachable: a structurally valid token with a `kid` the node cannot resolve is a key-fetch
    /// failure, not a bad credential.
    private static AppHttpConfig jwtConfig() {
        var jwt = JwtConfig.jwtConfig("http://127.0.0.1:1/.well-known/jwks.json").unwrap();

        return AppHttpConfig.appHttpConfig(true, 0, Map.of(), AppHttpConfig.DEFAULT_MAX_REQUEST_SIZE, SecurityMode.JWT,
                                           Option.some(jwt), HttpProtocol.H1)
                            .unwrap();
    }

    private static String jwtWithKid(String kid) {
        var encoder = java.util.Base64.getUrlEncoder().withoutPadding();
        var header = "{\"alg\":\"RS256\",\"typ\":\"JWT\",\"kid\":\"" + kid + "\"}";

        return encoder.encodeToString(header.getBytes(java.nio.charset.StandardCharsets.UTF_8)) + "."
               + encoder.encodeToString("{\"exp\":4102444800}".getBytes(java.nio.charset.StandardCharsets.UTF_8)) + "."
               + encoder.encodeToString(new byte[] {1, 2, 3});
    }

    /// v1670 R2-N4: the route a forwarded request is re-authorized against and the router that serves it come from
    /// ONE resolution. The stub's separate `findLocalRoute` answers a stale PUBLIC parent -- what a second lookup could
    /// read after an undeploy between the two -- while its single `resolveLocal` names the admin child and its router.
    /// Re-authorizing from a second lookup would admit the request; the single resolution refuses it.
    @Test
    void forwardedRequest_isReauthorizedByTheSameResolutionThatNamesItsRouter() {
        var host = hostServing(new StubRoutePublisher("GET",
                                                      "/api/admin/",
                                                      SELF_NODE,
                                                      router,
                                                      SecurityPolicy.roleRequired("admin"),
                                                      SecurityPolicy.publicRoute()),
                               withoutCredential("/api/admin/secret"));

        host.onHttpForwardRequest(forwardRequest("corr-one-resolution"));

        assertThat(relayedResponse().statusCode()).isEqualTo(401);
        assertThat(router.handleCount()).isZero();
    }

    // ---- v1670 "cred path": the PRODUCTION node codec carries the credential, and the host validates it with the
    // same validator the ingress uses. Real keys with roles, so an admin key and a service key are told apart.
    private static final String ADMIN_KEY = "cred-path-admin-key-13579";
    private static final String SERVICE_KEY = "cred-path-service-key-24680";

    private AppHttpServer roleKeyedHost(org.pragmatica.serialization.Deserializer deserializer) {
        var keys = Map.of(ADMIN_KEY,
                          org.pragmatica.aether.config.ApiKeyEntry.apiKeyEntry("admin-caller", Set.of("admin")),
                          SERVICE_KEY,
                          org.pragmatica.aether.config.ApiKeyEntry.apiKeyEntry("service-caller", Set.of("service")));
        var config = AppHttpConfig.appHttpConfig(true,
                                                 TEST_PORT,
                                                 keys,
                                                 AppHttpConfig.DEFAULT_MAX_REQUEST_SIZE,
                                                 org.pragmatica.aether.config.SecurityMode.API_KEY,
                                                 Option.empty(),
                                                 org.pragmatica.aether.config.HttpProtocol.H1)
                                  .unwrap();
        var adminRoute = SecurityPolicy.roleRequired("admin");

        return AppHttpServer.appHttpServer(config,
                                           ForwardingTimeouts.forwardingTimeouts(),
                                           SELF_NODE,
                                           HttpRouteRegistry.httpRouteRegistry(),
                                           Option.some(new StubRoutePublisher("GET", "/api/admin/", SELF_NODE, router, adminRoute, adminRoute)),
                                           Option.some(network),
                                           Option.some(serializer),
                                           Option.some(deserializer),
                                           Option.none(),
                                           Option.none(),
                                           Option.none(),
                                           Option.none(),
                                           Option.<org.pragmatica.aether.update.DeploymentManager>none());
    }

    private static org.pragmatica.serialization.SliceCodec productionCodec() {
        return org.pragmatica.aether.node.NodeCodecs.nodeCodecs(org.pragmatica.serialization.FrameworkCodecs.frameworkCodecs());
    }

    private static HttpForwardRequest encodedForward(byte[] bytes) {
        return new HttpForwardRequest(SENDER_NODE,
                                      "corr-cred",
                                      "req-cred",
                                      bytes,
                                      org.pragmatica.aether.http.forward.HttpForwardMessage.Pipeline.APP,
                                      Deadline.NO_BUDGET);
    }

    private static HttpRequestContext keyed(String key) {
        return HttpRequestContext.httpRequestContext("/api/admin/secret", "GET", Map.of(), Map.of("X-API-Key", List.of(key)), "req-cred");
    }

    @Test
    void productionCodec_carriesTheApiKeyHeader() {
        var codec = productionCodec();
        HttpRequestContext decoded = codec.decode(codec.encode(keyed(ADMIN_KEY)));

        assertThat(decoded.headers()).containsEntry("X-API-Key", List.of(ADMIN_KEY));
    }

    /// An admin key, forwarded through the production codec to a ROLE:admin host: served, and -- v1670 R2-N6 -- the
    /// slice runs under the host's validated SecurityContext, as a local request does.
    @Test
    void adminKeyForward_throughTheProductionCodec_isServed_underTheCallersPrincipal() {
        var codec = productionCodec();

        roleKeyedHost(codec).onHttpForwardRequest(encodedForward(codec.encode(keyed(ADMIN_KEY))));

        var relayed = relayedResponse();

        assertThat(relayed.statusCode()).as("authorized admin forward: %s", body(relayed)).isEqualTo(200);
        assertThat(router.handleCount()).isEqualTo(1);
        assertThat(router.principalSeen()).as("the slice sees the forwarded caller's principal").isEqualTo("api-key:admin-caller");
        assertThat(router.requestPrincipalSeen()).as("#2157: the router is handed the context THIS host validated, on the request")
                                                .isEqualTo("api-key:admin-caller");
    }

    @Test
    void serviceKeyForward_throughTheProductionCodec_isRefused403() {
        var codec = productionCodec();

        roleKeyedHost(codec).onHttpForwardRequest(encodedForward(codec.encode(keyed(SERVICE_KEY))));

        assertThat(relayedResponse().statusCode()).isEqualTo(403);
        assertThat(router.handleCount()).isZero();
    }

    /// v1670 R2-N5: under `security_mode = "none"` the validator permits every caller (with admin), so the host's own
    /// NONE-mode guard is the ONLY refusal of a forwarded request for an auth-requiring route.
    @Test
    void noneModeHost_refusesAForwardForAnAuthRequiringRoute_withoutCallingTheSlice() {
        var adminRoute = SecurityPolicy.roleRequired("admin");
        var host = AppHttpServer.appHttpServer(AppHttpConfig.insecureAppHttpConfig(TEST_PORT),
                                               ForwardingTimeouts.forwardingTimeouts(),
                                               SELF_NODE,
                                               HttpRouteRegistry.httpRouteRegistry(),
                                               Option.some(new StubRoutePublisher("GET", "/api/admin/", SELF_NODE, router, adminRoute, adminRoute)),
                                               Option.some(network),
                                               Option.some(serializer),
                                               Option.some(new StubDeserializer(withoutCredential("/api/admin/secret"))),
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               Option.<org.pragmatica.aether.update.DeploymentManager>none());

        host.onHttpForwardRequest(forwardRequest("corr-none-mode"));

        assertThat(relayedResponse().statusCode()).isEqualTo(401);
        assertThat(router.handleCount()).isZero();
    }

    /// The refusal of a forwarded request builds its own problem answer and WARN line: neither prints the key a path names.
    @Test
    void forwardedRequest_refusedOnAPathNamingAnApiKey_printsTheKeyNeitherInTheAnswerNorInTheLog() {
        var path = "/api/admin/app-http.api-keys.planted-secret";
        var host = hostServing("/api/admin/", SecurityPolicy.roleRequired("admin"), withApiKey(path));

        try (var log = LogCapture.capture(AppHttpServerAdapter.class, Level.WARN, false)) {
            host.onHttpForwardRequest(forwardRequest("corr-key-path"));

            assertThat(body(relayedResponse())).contains("app-http.api-keys.<redacted>").doesNotContain("planted-secret");
            assertThat(log.messages()).anySatisfy(message -> assertThat(message).contains("refused by this host's own authorization",
                                                                                          "app-http.api-keys.<redacted>"))
                                      .noneSatisfy(message -> assertThat(message).contains("planted-secret"));
        }
    }

    /// CONTROL: a forwarded request the host's own policy admits is served exactly as before.
    @Test
    void forwardedRequest_admittedByTheHostsPolicy_isServed() {
        var host = hostServing("/api/", SecurityPolicy.unspecified(), withApiKey("/api/orders"));

        host.onHttpForwardRequest(forwardRequest("corr-ok"));

        var relayed = relayedResponse();

        assertThat(relayed.statusCode()).isEqualTo(200);
        assertThat(router.handleCount()).isEqualTo(1);
    }

    private HttpResponseData relayedResponse() {
        var response = (HttpForwardResponse) network.sentMessages().getFirst();

        assertThat(response.success()).as("a refusal travels as a relayed HTTP response, not a transport error").isTrue();

        return serializer.encoded()
                         .stream()
                         .filter(HttpResponseData.class::isInstance)
                         .map(HttpResponseData.class::cast)
                         .findFirst()
                         .orElseThrow();
    }

    private static String body(HttpResponseData data) {
        return new String(data.body(), java.nio.charset.StandardCharsets.UTF_8);
    }

    private static HttpForwardRequest forwardRequest(String correlationId) {
        return new HttpForwardRequest(SENDER_NODE,
                                      correlationId,
                                      "req-" + correlationId,
                                      new byte[] {1},
                                      org.pragmatica.aether.http.forward.HttpForwardMessage.Pipeline.APP,
                                      Deadline.NO_BUDGET);
    }

    private static HttpRequestContext withApiKey(String path) {
        return HttpRequestContext.httpRequestContext(path, "GET", Map.of(), Map.of("X-API-Key", List.of(VALID_API_KEY)), "req-fwd");
    }

    private static HttpRequestContext withInvalidKey(String path) {
        return HttpRequestContext.httpRequestContext(path, "GET", Map.of(), Map.of("X-API-Key", List.of("not-a-valid-key")), "req-fwd");
    }

    private static HttpRequestContext withoutCredential(String path) {
        return HttpRequestContext.httpRequestContext(path, "GET", Map.of(), Map.of(), "req-fwd");
    }

    private static final class CountingRouter implements SliceRouter {
        private final AtomicInteger handleCount = new AtomicInteger();

        int handleCount() {
            return handleCount.get();
        }

        private final java.util.concurrent.atomic.AtomicReference<String> principalSeen = new java.util.concurrent.atomic.AtomicReference<>("");

        String principalSeen() {
            return principalSeen.get();
        }

        private final java.util.concurrent.atomic.AtomicReference<String> requestPrincipalSeen = new java.util.concurrent.atomic.AtomicReference<>("");

        String requestPrincipalSeen() {
            return requestPrincipalSeen.get();
        }

        @Override
        public Promise<HttpResponseData> handle(HttpRequestContext request) {
            handleCount.incrementAndGet();
            requestPrincipalSeen.set(request.security().principal().value());
            principalSeen.set(org.pragmatica.aether.http.handler.security.SecurityContextHolder.currentContext()
                                                                                              .map(context -> context.principal()
                                                                                                                     .value())
                                                                                              .or(""));

            return Promise.success(HttpResponseData.httpResponseData(200, "served"));
        }

        @Override
        public SliceVersionRegistry versionRegistry() {
            return SliceVersionRegistry.UNVERSIONED;
        }

        @Override
        public SliceRouter withObservability(String sliceName, VersioningMetricsSink sink) {
            return this;
        }

        @Override
        public SliceRouter withInvocationCells(RouteDecorator decorator) {
            return this;
        }
    }

    /// Minimal publisher hosting one live local route, mirroring AppHttpServerLocalDispatchTest's stub.
    /// `security` is what the single [#resolveLocal] resolution answers; `separateLookupSecurity` is what the
    /// separate `findLocalRoute` answers -- equal unless a test models a stale second lookup (R2-N4).
    private record StubRoutePublisher(String httpMethod,
                                      String pathPrefix,
                                      NodeId nodeId,
                                      SliceRouter router,
                                      SecurityPolicy security,
                                      SecurityPolicy separateLookupSecurity)
        implements HttpRoutePublisher {
        @Override
        public Option<LocalResolution> resolveLocal(String method, String path) {
            return matches(method, path)
                   ? Option.some(new LocalResolution(new LocalRouteInfo(httpMethod,
                                                                        pathPrefix,
                                                                        TEST_ARTIFACT.asString(),
                                                                        "create",
                                                                        security),
                                                     Option.some(router)))
                   : Option.none();
        }

        private boolean matches(String method, String path) {
            return httpMethod.equalsIgnoreCase(method) && path.startsWith(pathPrefix);
        }

        @Override
        public Set<HttpNodeRouteKey> allLocalRoutes() {
            return Set.of(HttpNodeRouteKey.httpNodeRouteKey(httpMethod, pathPrefix, nodeId));
        }

        @Override
        public Option<SliceRouter> findLocalRouter(String method, String prefix) {
            return matches(method, prefix)
                   ? Option.some(router)
                   : Option.none();
        }

        @Override
        public Option<LocalRouteInfo> findLocalRoute(String method, String path) {
            return matches(method, path)
                   ? Option.some(new LocalRouteInfo(httpMethod,
                                                    pathPrefix,
                                                    TEST_ARTIFACT.asString(),
                                                    "create",
                                                    separateLookupSecurity))
                   : Option.none();
        }

        @Override
        public Promise<Unit> publishRoutes(Artifact artifact,
                                           ClassLoader classLoader,
                                           Object sliceInstance,
                                           SliceInvokerFacade invokerFacade) {
            return Promise.success(unit());
        }

        @Override
        public boolean hasRoutes(ClassLoader classLoader, Object sliceInstance) {
            return true;
        }

        @Override
        public Promise<Unit> unpublishRoutes(Artifact artifact) {
            return Promise.success(unit());
        }

        @Override
        public Option<SliceRouter> getSliceRouter(Artifact artifact) {
            return Option.some(router);
        }

        @Override
        public Unit updateSecurityOverrides(SecurityOverrides overrides) {
            return unit();
        }

        @Override
        public Unit setVersioningMetricsSink(VersioningMetricsSink sink) {
            return unit();
        }

        @Override
        public Map<Artifact, SliceVersionRegistry> versionRegistries() {
            return Map.of();
        }

        @Override
        public Unit setObservabilityCellRegistrar(ObservabilityCellRegistrar registrar) {
            return unit();
        }
    }

    private static final class RecordingClusterNetwork implements ClusterNetwork {
        private final List<ProtocolMessage> sentMessages = new ArrayList<>();

        synchronized List<ProtocolMessage> sentMessages() {
            return List.copyOf(sentMessages);
        }

        @Override public <M extends ProtocolMessage> Unit broadcast(M message) {return unit();}

        @Override public void connect(NetworkServiceMessage.ConnectNode connectNode) {}
        @Override public void disconnect(NetworkServiceMessage.DisconnectNode disconnectNode) {}
        @Override public void listNodes(NetworkServiceMessage.ListConnectedNodes listConnectedNodes) {}
        @Override public void handleSend(NetworkServiceMessage.Send send) {}
        @Override public void handleBroadcast(NetworkServiceMessage.Broadcast broadcast) {}

        @Override public synchronized <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message) {
            sentMessages.add(message);
            return Promise.success(new WriteOutcome.Sent(nodeId));
        }

        @Override
        public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message, TimeSpan offlineTtl) {
            return send(nodeId, message);
        }

        @Override public Promise<Unit> start() {return Promise.unitPromise();}
        @Override public Promise<Unit> stop() {return Promise.unitPromise();}
        @Override public int connectedNodeCount() {return 1;}
        @Override public Set<NodeId> connectedPeers() {return Set.of(SENDER_NODE);}
        @Override public Option<Server> server() {return Option.none();}
    }

    /// Keeps what the host encoded, so a test reads the status the ingress would relay to the client.
    private static final class CapturingSerializer implements Serializer {
        private final List<Object> encoded = new ArrayList<>();

        synchronized List<Object> encoded() {
            return List.copyOf(encoded);
        }

        @Override public <T> void write(ByteBuf byteBuf, T object) {}

        @Override
        public synchronized <T> byte[] encode(T value) {
            encoded.add(value);
            return new byte[] {2};
        }
    }

    /// decode() returns the prepared request context regardless of the wire bytes — the codec is
    /// not what these tests pin.
    private static final class StubDeserializer implements Deserializer {
        private final HttpRequestContext context;

        StubDeserializer(HttpRequestContext context) {
            this.context = context;
        }

        @Override public <T> T read(ByteBuf byteBuf) {return null;}

        @Override
        @SuppressWarnings("unchecked")
        public <T> T decode(byte[] bytes) {
            return (T) context;
        }
    }
}
