// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.terra.http;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.config.ApiKeyEntry;
import org.pragmatica.aether.http.adapter.ErrorMapper;
import org.pragmatica.aether.http.adapter.RequestSecurity;
import org.pragmatica.aether.http.adapter.SliceRouter;
import org.pragmatica.aether.http.adapter.SliceRouterFactory;
import org.pragmatica.aether.http.handler.HttpResponseData;
import org.pragmatica.aether.http.handler.RequestHeaders;
import org.pragmatica.aether.http.handler.security.SecurityContextHolder;
import org.pragmatica.aether.http.handler.security.SecurityPolicy;
import org.pragmatica.aether.http.security.HttpAuthenticator;
import org.pragmatica.aether.slice.ProvisioningContext;
import org.pragmatica.aether.slice.ResourceProviderFacade;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.ProblemDetailJson;
import org.pragmatica.http.routing.*;
import org.pragmatica.http.server.HttpServer;
import org.pragmatica.http.server.HttpServerConfig;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.terra.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.lang.utils.Causes.cause;

class TerraHttpServerTest {
    record Sample() {}
    record Other() {}
    record Factory<T>(Class<T> sliceType, T value) implements TerraFactory<T> {
        public String artifact() { return "test:" + sliceType.getSimpleName() + ":1"; }
        public List<Class<?>> dependencies() { return List.of(); }
        public Promise<T> create(TerraContext context) { return Promise.success(value); }
    }
    record Routes<T>(Class<T> sliceType, List<Route<?>> routes, SliceVersionRegistry registry) implements SliceRouterFactory<T> {
        public int routeSecurityContract() { return 1; }
        public SliceRouter create(T slice) { return create(slice, JsonMapper.defaultJsonMapper()); }
        public SliceRouter create(T slice, JsonMapper mapper) { return create(slice, mapper, RouteMountMode.pathMode()); }
        public SliceRouter create(T slice, JsonMapper mapper, RouteMountMode mode) {
            var source = new RouteSource() {
                public Stream<Route<?>> routes() { return routes.stream(); }
                public SliceVersionRegistry versionRegistry() { return registry; }
            };
            return SliceRouter.sliceRouter(source, ErrorMapper.defaultMapper(), mapper, mode);
        }
    }
    private static final Map<String, ApiKeyEntry> KEYS = Map.of(
        "reader-secret", ApiKeyEntry.apiKeyEntry("reader", Set.of("viewer"), "VIEWER"),
        "admin-secret", ApiKeyEntry.apiKeyEntry("operator", Set.of("admin"), "ADMIN"));

    @Test void serve_securityInheritanceAndRoles_enforcesActualHandlerAndScopedPrincipal() throws Exception {
        var routes = List.<Route<?>>of(
            Route.<String>get("/public").withoutParameters().to(_ -> Promise.success("open")).withSecurity(SecurityPolicy.publicRoute()).asText(),
            Route.<String>get("/private").withoutParameters().to(_ -> Promise.success(SecurityContextHolder.currentContext().unwrap().principal().value()))
                .withSecurity(SecurityPolicy.unspecified()).asText(),
            Route.<String>get("/admin").withoutParameters().to(_ -> Promise.success("admin")).withSecurity(SecurityPolicy.roleRequired("admin")).asText());
        var host = start(routes, HttpAuthenticator.apiKeyValidator(KEYS), new AtomicInteger());
        try (var client = HttpClient.newHttpClient()) {
            assertThat(get(client, host, "/public").statusCode()).isEqualTo(200);
            assertThat(get(client, host, "/private").statusCode()).isEqualTo(401);
            assertThat(get(client, host, "/private", "X-API-Key", "bad").statusCode()).isEqualTo(401);
            assertThat(get(client, host, "/private", "X-API-Key", "reader-secret").body()).contains("reader");
            assertThat(get(client, host, "/admin", "X-API-Key", "reader-secret").statusCode()).isEqualTo(403);
            assertThat(get(client, host, "/admin", "X-API-Key", "admin-secret").statusCode()).isEqualTo(200);
            assertThat(get(client, host, "/__terra/health/ready").statusCode()).isEqualTo(200);
            assertThat(get(client, host, "/missing").statusCode()).isEqualTo(404);
        } finally { close(host); }
    }

    /// #2926: 401 for every unauthenticated request, with the RFC 6750 challenge; 403 (no challenge) only for a role.
    @Test void serve_apiKeyRefusals_challengeOn401_andNoneOn403() throws Exception {
        var routes = List.<Route<?>>of(
            Route.<String>get("/private").withoutParameters().to(_ -> Promise.success("ok")).withSecurity(SecurityPolicy.unspecified()).asText(),
            Route.<String>get("/admin").withoutParameters().to(_ -> Promise.success("admin")).withSecurity(SecurityPolicy.roleRequired("admin")).asText());
        var host = start(routes, HttpAuthenticator.apiKeyValidator(KEYS), new AtomicInteger());
        try (var client = HttpClient.newHttpClient()) {
            var missing = get(client, host, "/private");
            assertThat(missing.statusCode()).isEqualTo(401);
            assertThat(missing.headers().firstValue("WWW-Authenticate")).contains("ApiKey realm=\"Terra\"");
            var invalid = get(client, host, "/private", "X-API-Key", "bad");
            assertThat(invalid.statusCode()).isEqualTo(401);
            assertThat(invalid.headers().firstValue("WWW-Authenticate")).contains("ApiKey realm=\"Terra\", error=\"invalid_token\"");
            assertThat(invalid.body()).doesNotContain("Invalid API key").contains("Invalid credentials");
            var empty = get(client, host, "/private", "X-API-Key", "");
            assertThat(empty.statusCode()).isEqualTo(401);
            assertThat(empty.headers().firstValue("WWW-Authenticate")).contains("ApiKey realm=\"Terra\", error=\"invalid_token\"");
            var forbidden = get(client, host, "/admin", "X-API-Key", "reader-secret");
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(forbidden.headers().firstValue("WWW-Authenticate")).isEmpty();
        } finally { close(host); }
    }

    /// #2946: `optional` authenticates if a credential is presented. None is served with an empty context, a refused
    /// one is the #2926 401 + `invalid_token` challenge, a valid one reaches the route as its validated context;
    /// `public` keeps ignoring the credential and a required route still refuses a missing one.
    @Test void serve_optionalAuthApiKey_anonymousServed_invalidIs401_validReachesTheRoute() throws Exception {
        var routes = List.<Route<?>>of(
            Route.<String>get("/opt").withoutParameters().to(_ -> Promise.success(contextOf())).withSecurity(SecurityPolicy.optional()).asText(),
            Route.<String>get("/open").withoutParameters().to(_ -> Promise.success(contextOf())).withSecurity(SecurityPolicy.publicRoute()).asText(),
            Route.<String>get("/admin").withoutParameters().to(_ -> Promise.success("admin")).withSecurity(SecurityPolicy.roleRequired("admin")).asText());
        var host = start(routes, HttpAuthenticator.apiKeyValidator(KEYS), new AtomicInteger());
        try (var client = HttpClient.newHttpClient()) {
            var anonymous = get(client, host, "/opt");
            assertThat(anonymous.statusCode()).isEqualTo(200);
            assertThat(anonymous.body()).startsWith("authenticated=false");
            var invalid = get(client, host, "/opt", "X-API-Key", "bad");
            assertThat(invalid.statusCode()).isEqualTo(401);
            assertThat(invalid.headers().firstValue("WWW-Authenticate")).contains("ApiKey realm=\"Terra\", error=\"invalid_token\"");
            assertThat(invalid.body()).doesNotContain("authenticated=");
            var valid = get(client, host, "/opt", "X-API-Key", "reader-secret");
            assertThat(valid.statusCode()).isEqualTo(200);
            assertThat(valid.body()).startsWith("authenticated=true").contains("reader");
            assertThat(get(client, host, "/open", "X-API-Key", "bad").body()).startsWith("authenticated=false");
            assertThat(get(client, host, "/admin").statusCode()).isEqualTo(401);
        } finally { close(host); }
    }

    @Test void serve_optionalAuthJwt_garbageExpiredForgedAndWrongAlgAre401_validReachesTheRoute() throws Exception {
        var secret = "a-test-only-shared-secret-of-32-bytes!";
        var jwt = org.pragmatica.aether.config.JwtConfig.jwtConfig("", org.pragmatica.lang.Option.<String>empty(),
            org.pragmatica.lang.Option.<String>empty(), "role", 3600, 30, List.of("Token", "Bearer"),
            org.pragmatica.aether.config.JwtKeyMode.HS256,
            org.pragmatica.lang.Option.some(org.pragmatica.aether.config.JwtSecret.jwtSecret(secret).unwrap())).unwrap();
        var route = Route.<String>get("/opt").withoutParameters().to(_ -> Promise.success(contextOf())).withSecurity(SecurityPolicy.optional()).asText();
        var host = start(List.of(route), HttpAuthenticator.jwtValidator(jwt), new AtomicInteger());
        var now = System.currentTimeMillis() / 1000;
        var hs = "{\"alg\":\"HS256\"}";
        try (var client = HttpClient.newHttpClient()) {
            assertThat(get(client, host, "/opt").body()).startsWith("authenticated=false");
            for (var bad : List.of("Token not-a-jwt",
                                   "Token " + hsToken(hs, "{\"sub\":\"alice\",\"exp\":" + (now - 3600) + "}", secret),
                                   "Token " + hsToken(hs, "{\"sub\":\"alice\",\"exp\":" + (now + 3600) + "}", "another-shared-secret-of-32-bytes!!!"),
                                   "Token " + hsToken("{\"alg\":\"RS256\",\"kid\":\"k1\"}", "{\"sub\":\"alice\",\"exp\":" + (now + 3600) + "}", secret))) {
                var refused = get(client, host, "/opt", "Authorization", bad);
                assertThat(refused.statusCode()).as(bad).isEqualTo(401);
                assertThat(refused.headers().firstValue("WWW-Authenticate")).as(bad).contains("Token realm=\"Terra\", error=\"invalid_token\"");
            }
            var valid = get(client, host, "/opt", "Authorization", "Bearer " + hsToken(hs, "{\"sub\":\"alice\",\"exp\":" + (now + 3600) + "}", secret));
            assertThat(valid.statusCode()).isEqualTo(200);
            assertThat(valid.body()).startsWith("authenticated=true").contains("alice");
        } finally { close(host); }
    }

    private static String contextOf() {
        return SecurityContextHolder.currentContext().map(c -> "authenticated=" + c.isAuthenticated() + " principal=" + c.principal().value()).or("no-context");
    }

    private static String hsToken(String header, String claims, String secret) throws Exception {
        var encoder = java.util.Base64.getUrlEncoder().withoutPadding();
        var utf8 = java.nio.charset.StandardCharsets.UTF_8;
        var signed = encoder.encodeToString(header.getBytes(utf8)) + "." + encoder.encodeToString(claims.getBytes(utf8));
        var mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(secret.getBytes(utf8), "HmacSHA256"));
        return signed + "." + encoder.encodeToString(mac.doFinal(signed.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
    }

    @Test void serve_jwtRefusals_challengeNamesTheFirstConfiguredScheme() throws Exception {
        var jwt = org.pragmatica.aether.config.JwtConfig.jwtConfig("http://127.0.0.1:1/keys", org.pragmatica.lang.Option.<String>empty(),
            org.pragmatica.lang.Option.<String>empty(), "role", 3600, 30, List.of("Token", "Bearer")).unwrap();
        var route = Route.<String>get("/jwt").withoutParameters().to(_ -> Promise.success("ok")).withSecurity(SecurityPolicy.roleRequired("admin")).asText();
        var host = start(List.of(route), HttpAuthenticator.jwtValidator(jwt), new AtomicInteger());
        try (var client = HttpClient.newHttpClient()) {
            var missing = get(client, host, "/jwt");
            assertThat(missing.statusCode()).isEqualTo(401);
            assertThat(missing.headers().firstValue("WWW-Authenticate")).contains("Token realm=\"Terra\"");
            assertThat(missing.body()).contains("JWT token is missing").doesNotContain("Bearer");
            var malformed = get(client, host, "/jwt", "Authorization", "Token not-a-jwt");
            assertThat(malformed.statusCode()).isEqualTo(401);
            assertThat(malformed.headers().firstValue("WWW-Authenticate")).contains("Token realm=\"Terra\", error=\"invalid_token\"");
            var forged = get(client, host, "/jwt", "Authorization", "Bearer a.b.c");
            assertThat(forged.statusCode()).isEqualTo(401);
            assertThat(forged.headers().firstValue("WWW-Authenticate")).contains("Token realm=\"Terra\", error=\"invalid_token\"");
            assertThat(forged.body()).doesNotContain("Base64").doesNotContain("Signature");
        } finally { close(host); }
    }

    @Test void serve_headerVersions_authorizesSelectedVersionAndPreservesLifecycleHeaders() throws Exception {
        var routes = List.<Route<?>>of(
            Route.<String>get("/items").withoutParameters().to(_ -> Promise.success("v1")).versioned(1).withSecurity(SecurityPolicy.publicRoute()).asText(),
            Route.<String>get("/items").withoutParameters().to(_ -> Promise.success("v2")).versioned(2).withSecurity(SecurityPolicy.roleRequired("admin")).asText());
        var registry = new SliceVersionRegistry("/api", false, Option.some(2), List.of(
            new SliceVersionRegistry.VersionInfo(1, true, Option.some("2026-12-31")),
            new SliceVersionRegistry.VersionInfo(2, false, Option.empty())));
        var app = application(new AtomicInteger());
        var host = TerraHttpServer.start(app, config(RouteMountMode.headerMode("API-Version")), HttpAuthenticator.apiKeyValidator(KEYS),
            List.of(new Routes<>(Sample.class, routes, registry)), JsonMapper.defaultJsonMapper()).await(timeSpan(10).seconds()).unwrap();
        try (var client = HttpClient.newHttpClient()) {
            var v1 = get(client, host, "/api/items", "API-Version", "1");
            assertThat(v1.body()).isEqualTo("v1");
            assertThat(v1.headers().firstValue("Deprecation")).isPresent();
            assertThat(get(client, host, "/api/items", "API-Version", "2").statusCode()).isEqualTo(401);
            assertThat(get(client, host, "/api/items", "X-API-Key", "reader-secret").statusCode()).isEqualTo(403);
            assertThat(get(client, host, "/api/items", "X-API-Key", "admin-secret").body()).isEqualTo("v2");
            assertThat(get(client, host, "/api/items", "API-Version", "99").statusCode()).isEqualTo(404);
        } finally { close(host); }
    }

    @Test void serve_headerModePrefixFromAnotherVersion_doesNotHideMatchingVersion() throws Exception {
        var routes = List.<Route<?>>of(
            Route.<String>get("/items/").withPath(PathParameter.aLong()).to(id -> Promise.success("v1:" + id))
                .versioned(1).withSecurity(SecurityPolicy.publicRoute()).asText(),
            Route.<String>get("/items/42/").withPath(PathParameter.aLong()).to(id -> Promise.success("v2:" + id))
                .versioned(2).withSecurity(SecurityPolicy.publicRoute()).asText());
        var registry = new SliceVersionRegistry("/api", true, Option.empty(), List.of(
            new SliceVersionRegistry.VersionInfo(1, false, Option.empty()),
            new SliceVersionRegistry.VersionInfo(2, false, Option.empty())));
        var host = TerraHttpServer.start(application(new AtomicInteger()), config(RouteMountMode.headerMode("API-Version")),
            HttpAuthenticator.denyUnlessPublicValidator(), List.of(new Routes<>(Sample.class, routes, registry)),
            JsonMapper.defaultJsonMapper()).await(timeSpan(10).seconds()).unwrap();
        try (var client = HttpClient.newHttpClient()) {
            assertThat(get(client, host, "/api/items/42", "API-Version", "1").body()).isEqualTo("v1:42");
            assertThat(get(client, host, "/api/items/42").statusCode()).isEqualTo(400);
            assertThat(get(client, host, "/api/items/42/7", "API-Version", "2").body()).isEqualTo("v2:7");
        } finally { close(host); }
    }

    @Test void close_inFlightRequest_drainsBeforeReleasingResourcesAndRejectsNewWork() throws Exception {
        var result = Promise.<String>promise();
        var entered = new CountDownLatch(1);
        var released = new AtomicInteger();
        var route = Route.<String>get("/slow").withoutParameters().to(_ -> { entered.countDown(); return result; })
            .withSecurity(SecurityPolicy.publicRoute()).asText();
        var host = start(List.of(route), HttpAuthenticator.denyUnlessPublicValidator(), released);
        try (var client = HttpClient.newHttpClient()) {
            var response = client.sendAsync(request(host, "/slow"), HttpResponse.BodyHandlers.ofString());
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var closed = host.close();
            assertThat(closed.isResolved()).isFalse();
            assertThat(host.close().timeout(timeSpan(20).millis()).await(timeSpan(1).seconds()).isFailure()).isTrue();
            assertThat(released).hasValue(0);
            assertThat(host.status().ready()).isFalse();
            assertThat(get(client, host, "/__terra/health/ready").statusCode()).isEqualTo(503);
            assertThat(get(client, host, "/slow").statusCode()).isEqualTo(503);
            result.succeed("completed");
            assertThat(response.get(10, TimeUnit.SECONDS).body()).isEqualTo("completed");
            assertThat(closed.await(timeSpan(10).seconds()).isSuccess()).isTrue();
            assertThat(released).hasValue(1);
            close(host);
            assertThat(released).hasValue(1);
        } finally { result.succeed("cleanup"); close(host); }
    }

    @Test void start_duplicateRoutes_failsAndReleasesApplication() {
        var released = new AtomicInteger();
        var route = Route.<String>get("/same").withoutParameters().to(_ -> Promise.success("one")).withSecurity(SecurityPolicy.publicRoute()).asText();
        var result = TerraHttpServer.start(application(released), config(RouteMountMode.pathMode()), HttpAuthenticator.denyUnlessPublicValidator(),
            List.of(new Routes<>(Sample.class, List.of(route, route), SliceVersionRegistry.UNVERSIONED)), JsonMapper.defaultJsonMapper())
            .await(timeSpan(10).seconds());
        assertThat(result.isFailure()).isTrue();
        assertThat(released).hasValue(1);
    }

    @Test void start_unselectedFactory_doesNotExposeItsRoutes() throws Exception {
        var route = Route.<String>get("/other").withoutParameters().to(_ -> Promise.success("secret")).withSecurity(SecurityPolicy.publicRoute()).asText();
        var host = TerraHttpServer.start(application(new AtomicInteger()), config(RouteMountMode.pathMode()), HttpAuthenticator.denyUnlessPublicValidator(),
            List.of(new Routes<>(Other.class, List.of(route), SliceVersionRegistry.UNVERSIONED)), JsonMapper.defaultJsonMapper())
            .await(timeSpan(10).seconds()).unwrap();
        try (var client = HttpClient.newHttpClient()) {
            assertThat(get(client, host, "/other").statusCode()).isEqualTo(404);
        } finally { close(host); }
    }

    /// #2310: a chunked request's trailers reach the Terra route that serves it.
    @Test void serve_chunkedRequestWithTrailers_routeReadsThem() throws Exception {
        var route = Route.<String>post("/upload").toImmediate(context -> org.pragmatica.lang.Result.success(context.trailers().get("x-checksum").or("none")))
            .withSecurity(SecurityPolicy.publicRoute()).asText();
        var host = start(List.of(route), HttpAuthenticator.denyUnlessPublicValidator(), new AtomicInteger());
        try (var socket = new java.net.Socket("127.0.0.1", host.port())) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(("POST /upload HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
                + "5\r\nhello\r\n0\r\nx-checksum: abc123\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            var response = new String(socket.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.US_ASCII);
            assertThat(response).startsWith("HTTP/1.1 200").endsWith("abc123");
        } finally { close(host); }
    }

    @Test void serve_handlerDefect_doesNotHangDrain() throws Exception {
        var route = Route.<String>get("/defect").withoutParameters().to(_ -> { throw new IllegalStateException("private details"); })
            .withSecurity(SecurityPolicy.publicRoute()).asText();
        var host = start(List.of(route), HttpAuthenticator.denyUnlessPublicValidator(), new AtomicInteger());
        try (var client = HttpClient.newHttpClient()) {
            assertThat(get(client, host, "/defect").statusCode()).isEqualTo(500);
        } finally { close(host); }
    }

    /// #2880: a provider authenticator that throws is a 500 with a generic body, whatever the exception said.
    @Test void serve_throwingProviderAuthenticator_answers500WithAGenericBody() throws Exception {
        var routes = List.<Route<?>>of(Route.<String>get("/private").withoutParameters().to(_ -> Promise.success("never"))
            .withSecurity(SecurityPolicy.authenticated()).asText());
        var throwing = new GuardedAuthenticator("test-provider", (_, _) -> { throw new IllegalStateException("db-password=hunter2"); });
        var host = start(routes, throwing, new AtomicInteger());
        try (var client = HttpClient.newHttpClient()) {
            var response = get(client, host, "/private");

            assertThat(response.statusCode()).isEqualTo(500);
            assertThat(response.body()).doesNotContain("hunter2").doesNotContain("IllegalStateException").doesNotContain("test-provider");
        } finally { close(host); }
    }

    /// #2926 (CTO ruling): an unreachable JWKS is the server failing -- 503 and no challenge, not 500 and not 401.
    @Test void serve_jwtWithUnreachableJwks_is503_withoutAChallenge() throws Exception {
        var jwt = org.pragmatica.aether.config.JwtConfig.jwtConfig("http://127.0.0.1:1/keys").unwrap();
        var route = Route.<String>get("/jwt").withoutParameters().to(_ -> Promise.success("ok")).withSecurity(SecurityPolicy.roleRequired("admin")).asText();
        var host = start(List.of(route), HttpAuthenticator.jwtValidator(jwt), new AtomicInteger());
        var encoder = java.util.Base64.getUrlEncoder().withoutPadding();
        var utf8 = java.nio.charset.StandardCharsets.UTF_8;
        var token = encoder.encodeToString("{\"alg\":\"RS256\",\"kid\":\"k1\"}".getBytes(utf8)) + "."
            + encoder.encodeToString("{\"exp\":4102444800}".getBytes(utf8)) + "." + encoder.encodeToString(new byte[] {1, 2, 3});
        try (var client = HttpClient.newHttpClient()) {
            var response = get(client, host, "/jwt", "Authorization", "Bearer " + token);
            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(response.headers().firstValue("WWW-Authenticate")).isEmpty();
        } finally { close(host); }
    }

    @Test void serve_jwtWithLiveJwks_verifiesSignatureClaimsAndRole() throws Exception {
        var generator = java.security.KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var pair = generator.generateKeyPair();
        var publicKey = (java.security.interfaces.RSAPublicKey) pair.getPublic();
        var json = "{\"keys\":[{\"kty\":\"RSA\",\"kid\":\"test-key\",\"alg\":\"RS256\",\"n\":\"" + unsigned(publicKey.getModulus())
            + "\",\"e\":\"" + unsigned(publicKey.getPublicExponent()) + "\"}]}";
        var jwks = org.pragmatica.http.server.HttpServer.httpServer(HttpServerConfig.httpServerConfig("jwks", 0),
            (_, writer) -> writer.ok(json)).await(timeSpan(5).seconds()).unwrap();
        var jwt = org.pragmatica.aether.config.JwtConfig.jwtConfig("http://127.0.0.1:" + jwks.port() + "/keys",
            "terra-tests", "terra-app").unwrap();
        var route = Route.<String>get("/jwt").withoutParameters().to(_ -> Promise.success(SecurityContextHolder.currentContext().unwrap().principal().value()))
            .withSecurity(SecurityPolicy.roleRequired("admin")).asText();
        var host = start(List.of(route), HttpAuthenticator.jwtValidator(jwt), new AtomicInteger());
        try (var client = HttpClient.newHttpClient()) {
            var now = System.currentTimeMillis() / 1000;
            var valid = token(pair, "terra-tests", "admin", now + 300);
            assertThat(get(client, host, "/jwt", "Authorization", "Bearer " + valid).body()).contains("alice");
            assertThat(get(client, host, "/jwt", "Authorization", "Bearer " + token(pair, "wrong-issuer", "admin", now + 300)).statusCode()).isEqualTo(401);
            assertThat(get(client, host, "/jwt", "Authorization", "Bearer " + token(pair, "terra-tests", "admin", now - 120)).statusCode()).isEqualTo(401);
            assertThat(get(client, host, "/jwt", "Authorization", "Bearer " + token(pair, "terra-tests", "viewer", now + 300)).statusCode()).isEqualTo(403);
            var forged = valid.substring(0, valid.lastIndexOf('.') + 1) + "AAAA";
            assertThat(get(client, host, "/jwt", "Authorization", "Bearer " + forged).statusCode()).isEqualTo(401);
        } finally {
            close(host);
            jwks.stop().await(timeSpan(10).seconds()).unwrap();
        }
    }

    @Test void start_occupiedPort_releasesApplicationAndAuthenticator() {
        var occupied = org.pragmatica.http.server.HttpServer.httpServer(HttpServerConfig.httpServerConfig("occupied", 0), (_, _) -> {})
            .await(timeSpan(5).seconds()).unwrap();
        var released = new AtomicInteger();
        var authClosed = new AtomicInteger();
        var auth = new HttpAuthenticator() {
            public org.pragmatica.lang.Result<org.pragmatica.aether.http.handler.security.SecurityContext> validate(
                org.pragmatica.aether.http.handler.HttpRequestContext request, SecurityPolicy policy) {
                return cause("unused").result();
            }
            public Promise<Unit> close() { authClosed.incrementAndGet(); return Promise.unitPromise(); }
        };
        try {
            var config = TerraHttpConfig.terraHttpConfig(HttpServerConfig.httpServerConfig("conflict", occupied.port()),
                RouteMountMode.pathMode(), SecurityPolicy.apiKeyRequired()).unwrap();
            var result = TerraHttpServer.start(application(released), config, auth, List.of(), JsonMapper.defaultJsonMapper())
                .await(timeSpan(10).seconds());
            assertThat(result.isFailure()).isTrue();
            assertThat(released).hasValue(1);
            assertThat(authClosed).hasValue(1);
        } finally { occupied.stop().await(timeSpan(10).seconds()).unwrap(); }
    }

    private static String unsigned(java.math.BigInteger value) {
        var bytes = value.toByteArray();
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
            bytes[0] == 0 ? java.util.Arrays.copyOfRange(bytes, 1, bytes.length) : bytes);
    }

    private static String token(java.security.KeyPair pair, String issuer, String role, long expires) throws Exception {
        var encoder = java.util.Base64.getUrlEncoder().withoutPadding();
        var header = encoder.encodeToString("{\"alg\":\"RS256\",\"kid\":\"test-key\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var payload = encoder.encodeToString(("{\"sub\":\"alice\",\"iss\":\"" + issuer + "\",\"aud\":\"terra-app\",\"role\":\"" + role
            + "\",\"exp\":" + expires + "}").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var signed = header + "." + payload;
        var signature = java.security.Signature.getInstance("SHA256withRSA");
        signature.initSign(pair.getPrivate());
        signature.update(signed.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return signed + "." + encoder.encodeToString(signature.sign());
    }

    @Test void serve_tlsListener_acceptsHttpsRequests() throws Exception {
        var config = TerraHttpConfig.terraHttpConfig(HttpServerConfig.httpServerConfig("tls", 0)
            .withTls(org.pragmatica.net.tcp.TlsConfig.selfSignedServer()), RouteMountMode.pathMode(), SecurityPolicy.publicRoute()).unwrap();
        var host = TerraHttpServer.start(application(new AtomicInteger()), config, HttpAuthenticator.denyUnlessPublicValidator(),
            List.of(), JsonMapper.defaultJsonMapper()).await(timeSpan(10).seconds()).unwrap();
        var trust = new javax.net.ssl.X509TrustManager() {
            public java.security.cert.X509Certificate[] getAcceptedIssuers() { return new java.security.cert.X509Certificate[0]; }
            public void checkClientTrusted(java.security.cert.X509Certificate[] chain, String type) {}
            public void checkServerTrusted(java.security.cert.X509Certificate[] chain, String type) {}
        };
        var tls = javax.net.ssl.SSLContext.getInstance("TLS");
        tls.init(null, new javax.net.ssl.TrustManager[]{trust}, new java.security.SecureRandom());
        try (var client = HttpClient.newBuilder().sslContext(tls).build()) {
            var response = client.send(HttpRequest.newBuilder(URI.create("https://localhost:" + host.port() + "/__terra/health/ready"))
                .timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
        } finally { close(host); }
    }

    // #2805: Terra secures every route by rebuilding it; the rebuilt route keeps the declared success status and Location.
    @Test void serve_declaredSuccessStatus_survivesTheSecurityRebuild() throws Exception {
        var routes = List.<Route<?>>of(
            Route.<String>get("/created").withoutParameters().to(_ -> Promise.success("made")).withSecurity(SecurityPolicy.publicRoute()).asText()
                .withSuccess(SuccessSpec.successSpec(201, _ -> "/created/1")),
            Route.<Unit>get("/accepted").withoutParameters().to(_ -> Promise.unitPromise()).withSecurity(SecurityPolicy.publicRoute()).asText()
                .withSuccess(SuccessSpec.successSpec(202)),
            Route.<Unit>get("/done").withoutParameters().to(_ -> Promise.unitPromise()).withSecurity(SecurityPolicy.publicRoute()).asText());
        var host = start(routes, HttpAuthenticator.denyUnlessPublicValidator(), new AtomicInteger());
        try (var client = HttpClient.newHttpClient()) {
            var created = get(client, host, "/created");
            assertThat(created.statusCode()).isEqualTo(201);
            assertThat(created.body()).isEqualTo("made");
            assertThat(created.headers().firstValue("Location")).contains("/created/1");
            assertThat(get(client, host, "/accepted").statusCode()).isEqualTo(202);
            assertThat(get(client, host, "/done").statusCode()).isEqualTo(204);
        } finally { close(host); }
    }

    @Test void serve_nullHandlerPromise_failsAndDoesNotHangDrain() throws Exception {
        var route = Route.<String>get("/null").withoutParameters().to(_ -> null)
            .withSecurity(SecurityPolicy.publicRoute()).asText();
        var host = start(List.of(route), HttpAuthenticator.denyUnlessPublicValidator(), new AtomicInteger());
        try (var client = HttpClient.newHttpClient()) {
            assertThat(get(client, host, "/null").statusCode()).isEqualTo(500);
        } finally { close(host); }
    }

    // ---- #2157 part a (P9a): Terra ScopedValue binding vs async steps ---------------------------------------
    // TerraHttpRoutes.invoke binds SecurityContextHolder only while route.handler().handle(..) is on the stack.
    // Two async mechanisms: a plain Promise.map continuation never passes through ContextPropagation (permanent pin,
    // no twin: no propagation fix can reach it); an executor hop (Promise.async) captures the ContextPropagation
    // snapshot while still inside the binding, so a registered SPI that carries the SecurityContext would restore it
    // (ENABLED hazard tripwire, no twin: the ruled carrier is the explicit parameter). This module registers no ContextPropagation.

    /// A handler that returns a Promise resolved later by another thread reads an empty holder in its plain map
    /// continuation: the binding ended when `handle` returned (and is not inherited by the resolving thread anyway).
    @Test void holder_readInPlainContinuationResolvedAfterHandleReturned_isEmpty_permanentPin() throws Exception {
        var body = serve("/async", gate -> awaitedPrincipal(gate), true);

        assertThat(body).as("plain map continuation after handle returned: a non-empty holder means the Promise continuation model changed").isEqualTo("none");
    }

    /// The handler hops to the executor from inside the binding; the hop captures the ContextPropagation snapshot there.
    @Test void holder_readAfterExecutorHopFromHandler_isEmpty_today() throws Exception {
        assertThat(serve("/hop", gate -> hoppedPrincipal(), false)).as("#2157: a ContextPropagation now carries the SecurityContext across executor hops; the ruled carrier is the explicit parameter, so revisit the async-hazard notes").isEqualTo("none");
    }

    private static String serve(String path, Function<AtomicReference<Promise<Unit>>, Promise<String>> handler, boolean gated) throws Exception {
        var gate = new AtomicReference<Promise<Unit>>();
        var route = Route.<String>get(path).withoutParameters().to(_ -> handler.apply(gate))
            .withSecurity(SecurityPolicy.unspecified()).asText();
        var host = start(List.of(route), HttpAuthenticator.apiKeyValidator(KEYS), new AtomicInteger());
        try (var client = HttpClient.newHttpClient()) {
            var response = CompletableFuture.supplyAsync(() -> {
                try { return get(client, host, path, "X-API-Key", "reader-secret"); } catch (Exception e) { throw new IllegalStateException(e); }
            });
            if (gated) {
                // the handler has returned its pending Promise (and its scope has ended on the request thread) before the gate is opened here
                while (gate.get() == null) { Thread.onSpinWait(); }
                gate.get().succeed(Unit.unit());
            }
            return response.get(5, TimeUnit.SECONDS).body();
        } finally { close(host); }
    }

    private static Promise<String> awaitedPrincipal(AtomicReference<Promise<Unit>> gate) {
        var pending = Promise.<Unit>promise();
        var principal = pending.map(_ -> currentPrincipalOrNone());
        gate.set(pending);
        return principal;
    }

    private static Promise<String> hoppedPrincipal() {
        return Promise.<String>promise().async(promise -> promise.succeed(currentPrincipalOrNone()));
    }

    private static String currentPrincipalOrNone() {
        return SecurityContextHolder.currentContext().map(c -> c.principal().value()).or("none");
    }

    /// A body route: the question the analysis left open is whether decoding the body is an async step that lets a
    /// generated lambda run outside the binding. Today it does not: the lambda still reads the caller's principal.
    @Test void holder_readInBodyRouteLambda_seesCaller_today() throws Exception {
        var route = Route.<String>post("/body").withBody(String.class).to(body -> Promise.success(body + ":" + SecurityContextHolder.currentContext().map(c -> c.principal().value()).or("none")))
            .withSecurity(SecurityPolicy.unspecified()).asText();
        var host = start(List.of(route), HttpAuthenticator.apiKeyValidator(KEYS), new AtomicInteger());
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + host.port() + "/body"))
                .timeout(Duration.ofSeconds(5)).header("X-API-Key", "reader-secret").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("\"x\"")).build(), HttpResponse.BodyHandlers.ofString());

            assertThat(response.body()).as("body-decoded lambda: the holder is still bound today; if this fails the decode became async (the hazard is real for body routes)").contains(":reader");
        } finally { close(host); }
    }

    /// #2157 part b: a generated route takes the caller's context from the REQUEST (`RequestSecurity.securityOf`),
    /// so it sees the caller after the binding ended (a continuation resolved later) and after an executor hop, where
    /// the holder is empty (pins above). A public route with no credential gets the anonymous context.
    @Test void serve_requestSecurity_survivesAsyncSteps_whereTheHolderDoesNot() throws Exception {
        var gate = new AtomicReference<Promise<Unit>>();
        var later = Route.withRequestContext(Route.<Handler<String>>get("/s/later").withoutParameters()
            .to(_ -> Promise.success(request -> laterPrincipal(gate, request)))
            .withSecurity(SecurityPolicy.unspecified()).asText());
        var hop = Route.withRequestContext(Route.<Handler<String>>get("/s/hop").withoutParameters()
            .to(_ -> Promise.success(request -> Promise.<String>promise().async(promise -> promise.succeed(requestPrincipal(request)))))
            .withSecurity(SecurityPolicy.unspecified()).asText());
        var open = Route.withRequestContext(Route.<Handler<String>>get("/s/open").withoutParameters()
            .to(_ -> Promise.success(request -> Promise.success(requestPrincipal(request))))
            .withSecurity(SecurityPolicy.publicRoute()).asText());
        var host = start(List.of(later, hop, open), HttpAuthenticator.apiKeyValidator(KEYS), new AtomicInteger());
        try (var client = HttpClient.newHttpClient()) {
            var pending = CompletableFuture.supplyAsync(() -> {
                try { return get(client, host, "/s/later", "X-API-Key", "reader-secret"); } catch (Exception e) { throw new IllegalStateException(e); }
            });
            while (gate.get() == null) { Thread.onSpinWait(); }
            gate.get().succeed(Unit.unit());

            assertThat(pending.get(5, TimeUnit.SECONDS).body()).isEqualTo("later:api-key:reader|holder:none");
            assertThat(get(client, host, "/s/hop", "X-API-Key", "reader-secret").body()).isEqualTo("api-key:reader|holder:none");
            assertThat(get(client, host, "/s/open").body()).startsWith("anonymous|");
        } finally { close(host); }
    }

    private static Promise<String> laterPrincipal(AtomicReference<Promise<Unit>> gate, RequestContext request) {
        var pending = Promise.<Unit>promise();
        var principal = pending.map(_ -> "later:" + requestPrincipal(request));
        gate.set(pending);
        return principal;
    }

    private static String requestPrincipal(RequestContext request) {
        return RequestSecurity.securityOf(request).principal().value() + "|holder:" + currentPrincipalOrNone();
    }

    /// #2879: a Terra route declared the way a slice's generated route is (`Route.withRequestContext`) hands the
    /// slice the headers of the request on the wire: case-insensitive, every value of a repeated name, in order.
    @Test void serve_requestHeadersRoutes_receiveTheWireHeaders_forNoParamPathAndBodyShapes() throws Exception {
        var none = Route.withRequestContext(Route.<Handler<String>>get("/h/none").withoutParameters()
            .to(_ -> Promise.success(request -> Promise.success(describe(request, "none"))))
            .withSecurity(SecurityPolicy.publicRoute()).asText());
        var path = Route.withRequestContext(Route.<Handler<String>>get("/h/path/").withPath(PathParameter.aLong())
            .to(id -> Promise.success(request -> Promise.success(describe(request, "id=" + id))))
            .withSecurity(SecurityPolicy.publicRoute()).asText());
        var body = Route.withRequestContext(Route.<Handler<String>>post("/h/body").withBody(String.class)
            .to(text -> Promise.success(request -> Promise.success(describe(request, "text=" + text))))
            .withSecurity(SecurityPolicy.publicRoute()).asText());
        var host = start(List.of(none, path, body), HttpAuthenticator.denyUnlessPublicValidator(), new AtomicInteger());
        try (var client = HttpClient.newHttpClient()) {
            assertThat(get(client, host, "/h/none", "X-Probe", "a", "x-probe", "b").body()).isEqualTo("none|a|a,b");
            assertThat(get(client, host, "/h/path/7", "X-Probe", "a", "x-probe", "b").body()).isEqualTo("id=7|a|a,b");
            var posted = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + host.port() + "/h/body"))
                .timeout(Duration.ofSeconds(5)).header("X-Probe", "a").header("x-probe", "b").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("\"hi\"")).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(posted.body()).isEqualTo("text=hi|a|a,b");
            assertThat(get(client, host, "/h/none").body()).as("a request without the header: none, and an empty list").isEqualTo("none|none|");
        } finally { close(host); }
    }

    private static String describe(RequestContext request, String detail) {
        var headers = RequestHeaders.requestHeaders(request.headers());
        return detail + "|" + headers.first("X-PROBE").or("none") + "|" + String.join(",", headers.all("x-probe"));
    }

    /// #3651: a shared-listener mount owns its base path and the paths beneath it, never a sibling that merely shares the prefix.
    @Test void mount_sharedListener_ownsBasePathAndChildrenButNotPrefixSiblings() throws Exception {
        var sibling = Route.<String>get("/mx").withoutParameters().to(_ -> Promise.success("slice")).withSecurity(SecurityPolicy.publicRoute()).asText();
        var host = TerraHttpServer.start(application(new AtomicInteger()), config(RouteMountMode.pathMode()), HttpAuthenticator.denyUnlessPublicValidator(),
            List.of(new Routes<>(Sample.class, List.of(sibling), SliceVersionRegistry.UNVERSIONED)), JsonMapper.defaultJsonMapper(),
            List.of(mount("/m", Option.none(), SecurityPolicy.publicRoute()))).await(timeSpan(10).seconds()).unwrap();
        try (var client = HttpClient.newHttpClient()) {
            assertThat(get(client, host, "/m").body()).isEqualTo("mounted");
            assertThat(get(client, host, "/m/deeper/path").body()).isEqualTo("mounted");
            assertThat(get(client, host, "/mx").body()).isEqualTo("slice");
            assertThat(get(client, host, "/other").statusCode()).isEqualTo(404);
        } finally { close(host); }
    }

    @Test void mount_policyIsPickedPerRequest_andAuthenticatedByTheHostAuthenticator() throws Exception {
        var host = TerraHttpServer.start(application(new AtomicInteger()), config(RouteMountMode.pathMode()), HttpAuthenticator.apiKeyValidator(Set.of("mount-key")),
            List.of(), JsonMapper.defaultJsonMapper(),
            List.of(mount("/m", Option.none(), SecurityPolicy.authenticated()))).await(timeSpan(10).seconds()).unwrap();
        try (var client = HttpClient.newHttpClient()) {
            assertThat(get(client, host, "/m").statusCode()).isEqualTo(401);
            assertThat(get(client, host, "/m", "X-API-Key", "wrong").statusCode()).isEqualTo(401);
            assertThat(get(client, host, "/m", "X-API-Key", "mount-key").body()).isEqualTo("mounted");
        } finally { close(host); }
    }

    sealed interface MountError extends Cause {
        record Broken(String message) implements MountError {}
    }

    /// #2791: a refused or failed mount call answers `application/problem+json` (it answered plain text before), the
    /// `type` derived from the cause: a missing key is itself, a wrong key is the generic invalid credential (never which
    /// check failed), the 401 keeps its challenge.
    @Test void mount_refusal_isProblemJson_withDerivedType_andKeepsItsChallenge() throws Exception {
        var host = TerraHttpServer.start(application(new AtomicInteger()), config(RouteMountMode.pathMode()), HttpAuthenticator.apiKeyValidator(Set.of("mount-key")),
            List.of(), JsonMapper.defaultJsonMapper(),
            List.of(mount("/m", Option.none(), SecurityPolicy.authenticated()))).await(timeSpan(10).seconds()).unwrap();
        try (var client = HttpClient.newHttpClient()) {
            var missing = get(client, host, "/m");
            var wrong = get(client, host, "/m", "X-API-Key", "wrong");

            assertMountProblem(missing, 401, "/m", "urn:pragmatica:problem:security-error.missing-credentials");
            assertMountProblem(wrong, 401, "/m", "urn:pragmatica:problem:security-error.invalid-credentials");
            assertThat(missing.headers().firstValue("WWW-Authenticate")).isPresent();
            assertThat(wrong.headers().firstValue("WWW-Authenticate")).isPresent();
            assertThat(wrong.body()).doesNotContain("Invalid API key");
        } finally { close(host); }
    }

    /// #2791: a mount handler that fails is a 500 problem; the `type` is derived from its cause (an untyped one stays
    /// about:blank) and the client text is the fixed one.
    @Test void mount_handlerFailure_is500ProblemJson_typeFromTheCause() throws Exception {
        var typed = TerraHttpMount.terraHttpMount("/typed", Option.none(), _ -> SecurityPolicy.publicRoute(), (_, _) -> new MountError.Broken("secret-detail").<HttpResponseData>promise()).unwrap();
        var untyped = TerraHttpMount.terraHttpMount("/untyped", Option.none(), _ -> SecurityPolicy.publicRoute(), (_, _) -> cause("secret-detail").<HttpResponseData>promise()).unwrap();
        var host = TerraHttpServer.start(application(new AtomicInteger()), config(RouteMountMode.pathMode()), HttpAuthenticator.denyUnlessPublicValidator(),
            List.of(), JsonMapper.defaultJsonMapper(), List.of(typed, untyped)).await(timeSpan(10).seconds()).unwrap();
        try (var client = HttpClient.newHttpClient()) {
            var typedResponse = get(client, host, "/typed");
            var untypedResponse = get(client, host, "/untyped");

            assertMountProblem(typedResponse, 500, "/typed", "urn:pragmatica:problem:mount-error.broken");
            assertMountProblem(untypedResponse, 500, "/untyped", "about:blank");
            assertThat(typedResponse.body()).doesNotContain("secret-detail");
            assertThat(untypedResponse.body()).doesNotContain("secret-detail");
        } finally { close(host); }
    }

    private static void assertMountProblem(HttpResponse<String> response, int status, String path, String type) {
        var problem = ProblemDetailJson.CODEC.decode(response.body().getBytes(java.nio.charset.StandardCharsets.UTF_8)).unwrap();

        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type").orElse("<none>")).startsWith("application/problem+json");
        assertThat(problem.status()).isEqualTo(status);
        assertThat(problem.type()).isEqualTo(type);
        assertThat(problem.instance().or("")).isEqualTo(path);
    }

    @Test void mount_overlappingSharedBasePaths_failsInEitherOrderAndReleasesApplication() {
        for (var paths : List.of(List.of("/a", "/a/b"), List.of("/a/b", "/a"), List.of("/a", "/a"))) {
            var released = new AtomicInteger();
            var result = TerraHttpServer.start(application(released), config(RouteMountMode.pathMode()), HttpAuthenticator.denyUnlessPublicValidator(),
                List.of(), JsonMapper.defaultJsonMapper(),
                paths.stream().map(path -> mount(path, Option.none(), SecurityPolicy.publicRoute())).toList()).await(timeSpan(10).seconds());
            assertThat(result.isFailure()).as(paths.toString()).isTrue();
            assertThat(released).as(paths.toString()).hasValue(1);
        }
    }

    @Test void mount_siblingBasePathsSharingAPrefix_areNotOverlapping() throws Exception {
        var host = TerraHttpServer.start(application(new AtomicInteger()), config(RouteMountMode.pathMode()), HttpAuthenticator.denyUnlessPublicValidator(),
            List.of(), JsonMapper.defaultJsonMapper(),
            List.of(mount("/a", Option.none(), SecurityPolicy.publicRoute()), mount("/ab", Option.none(), SecurityPolicy.publicRoute()))).await(timeSpan(10).seconds()).unwrap();
        close(host);
    }

    @Test void mount_sliceRouteUnderOrAtSharedBasePath_failsAndReleasesApplication() {
        for (var path : List.of("/m/x", "/m")) {
            var released = new AtomicInteger();
            var route = Route.<String>get(path).withoutParameters().to(_ -> Promise.success("one")).withSecurity(SecurityPolicy.publicRoute()).asText();
            var result = TerraHttpServer.start(application(released), config(RouteMountMode.pathMode()), HttpAuthenticator.denyUnlessPublicValidator(),
                List.of(new Routes<>(Sample.class, List.of(route), SliceVersionRegistry.UNVERSIONED)), JsonMapper.defaultJsonMapper(),
                List.of(mount("/m", Option.none(), SecurityPolicy.publicRoute()))).await(timeSpan(10).seconds());
            assertThat(result.isFailure()).as(path).isTrue();
            String message = result.<String>fold(cause -> cause.message(), _ -> "started");
            assertThat(message).as(path).contains("overlaps reserved /m/ namespace: " + path);
            assertThat(released).as(path).hasValue(1);
        }
    }

    @Test void mount_sliceRouteAtAncestorOfSharedBasePath_failsAndReleasesApplication() {
        var released = new AtomicInteger();
        var route = Route.<String>get("/m").withoutParameters().to(_ -> Promise.success("one")).withSecurity(SecurityPolicy.publicRoute()).asText();
        var result = TerraHttpServer.start(application(released), config(RouteMountMode.pathMode()), HttpAuthenticator.denyUnlessPublicValidator(),
            List.of(new Routes<>(Sample.class, List.of(route), SliceVersionRegistry.UNVERSIONED)), JsonMapper.defaultJsonMapper(),
            List.of(mount("/m/n", Option.none(), SecurityPolicy.publicRoute()))).await(timeSpan(10).seconds());
        String message = result.<String>fold(cause -> cause.message(), _ -> "started");
        assertThat(message).contains("overlaps reserved /m/n/ namespace: /m");
        assertThat(released).hasValue(1);
    }

    @Test void mount_ownListener_servesOnItsOwnPortOnly_andStopsWithTheHost() throws Exception {
        var own = Option.some(HttpServerConfig.httpServerConfig("terra-mount", 0));
        var host = TerraHttpServer.start(application(new AtomicInteger()), config(RouteMountMode.pathMode()), HttpAuthenticator.denyUnlessPublicValidator(),
            List.of(), JsonMapper.defaultJsonMapper(), List.of(mount("/m", own, SecurityPolicy.publicRoute()))).await(timeSpan(10).seconds()).unwrap();
        var port = host.mountPort("/m").unwrap();
        try (var client = HttpClient.newHttpClient()) {
            assertThat(port).isNotEqualTo(host.port());
            assertThat(client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/m")).timeout(Duration.ofSeconds(5)).build(),
                                   HttpResponse.BodyHandlers.ofString()).body()).isEqualTo("mounted");
            assertThat(get(client, host, "/m").statusCode()).isEqualTo(404);
            assertThat(host.mountPort("/absent").isEmpty()).isTrue();
        } finally { close(host); }
        try (var client = HttpClient.newHttpClient()) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/m")).timeout(Duration.ofSeconds(5)).build(),
                                                                                 HttpResponse.BodyHandlers.ofString())).isInstanceOf(java.io.IOException.class);
        }
    }

    /// The base path keys a mount's transport: two mounts under one base path, in any mix of shared and own listeners,
    /// are refused before anything binds, so no server is left running with no way to stop it.
    @Test void mount_duplicateBasePath_refusedAcrossSharedAndOwnListeners_beforeBinding() {
        var own = Option.some(HttpServerConfig.httpServerConfig("terra-mount", 0));
        var cases = List.of(List.of(mount("/m", own, SecurityPolicy.publicRoute()), mount("/m", own, SecurityPolicy.publicRoute())),
                            List.of(mount("/m", own, SecurityPolicy.publicRoute()), mount("/m", Option.none(), SecurityPolicy.publicRoute())),
                            List.of(mount("/m", Option.none(), SecurityPolicy.publicRoute()), mount("/m", own, SecurityPolicy.publicRoute())));

        for (var mounts : cases) {
            var released = new AtomicInteger();
            var result = TerraHttpServer.start(application(released), config(RouteMountMode.pathMode()), HttpAuthenticator.denyUnlessPublicValidator(),
                List.of(), JsonMapper.defaultJsonMapper(), mounts).await(timeSpan(10).seconds());
            String message = result.<String>fold(cause -> cause.message(), _ -> "started");

            assertThat(message).contains("Duplicate mount base path: /m");
            assertThat(released).hasValue(1);
        }
    }

    @Test void mount_invalidBasePaths_refused() {
        for (var path : List.of("m", "/m/", "/m//n", "/m n", "/__terra", "/__terra/x", "")) {
            assertThat(TerraHttpMount.terraHttpMount(path, Option.none(), _ -> SecurityPolicy.publicRoute(), (_, _) -> Promise.success(HttpResponseData.httpResponseData(200))).isFailure())
                .as("[" + path + "]").isTrue();
        }
        assertThat(TerraHttpMount.terraHttpMount("/", Option.none(), _ -> SecurityPolicy.publicRoute(), (_, _) -> Promise.success(HttpResponseData.httpResponseData(200))).isFailure()).isTrue();
        assertThat(TerraHttpMount.terraHttpMount("/", Option.some(HttpServerConfig.httpServerConfig("terra-root", 0)), _ -> SecurityPolicy.publicRoute(),
                                                 (_, _) -> Promise.success(HttpResponseData.httpResponseData(200))).isSuccess()).isTrue();
        assertThat(TerraHttpMount.terraHttpMount("/m/n-1.x_y~z", Option.none(), _ -> SecurityPolicy.publicRoute(), (_, _) -> Promise.success(HttpResponseData.httpResponseData(200))).isSuccess()).isTrue();
    }

    /// #3651: the host reserves its `/__terra/` probe namespace; a slice route at or above it is refused before binding.
    @Test void start_sliceRouteInTheProbeNamespace_failsAndReleasesApplication() {
        for (var path : List.of("/__terra/x", "/__terra")) {
            var released = new AtomicInteger();
            var route = Route.<String>get(path).withoutParameters().to(_ -> Promise.success("one")).withSecurity(SecurityPolicy.publicRoute()).asText();
            var result = TerraHttpServer.start(application(released), config(RouteMountMode.pathMode()), HttpAuthenticator.denyUnlessPublicValidator(),
                List.of(new Routes<>(Sample.class, List.of(route), SliceVersionRegistry.UNVERSIONED)), JsonMapper.defaultJsonMapper()).await(timeSpan(10).seconds());
            String message = result.<String>fold(cause -> cause.message(), _ -> "started");
            assertThat(message).as(path).contains("overlaps reserved /__terra/ namespace: " + path);
            assertThat(released).as(path).hasValue(1);
        }
    }

    /// #3651 "no server left unstoppable": a start that fails after an own-listener mount bound stops that mount's listener.
    @Test void mount_failedStart_releasesTheOwnListenerItAlreadyBound() throws Exception {
        var occupied = HttpServer.httpServer(HttpServerConfig.httpServerConfig("occupied", 0), (_, _) -> {}).await(timeSpan(5).seconds()).unwrap();
        var mountPort = freePort();
        var own = Option.some(HttpServerConfig.httpServerConfig("terra-mount", mountPort));
        var conflict = TerraHttpConfig.terraHttpConfig(HttpServerConfig.httpServerConfig("conflict", occupied.port()), RouteMountMode.pathMode(), SecurityPolicy.apiKeyRequired()).unwrap();
        try {
            var result = TerraHttpServer.start(application(new AtomicInteger()), conflict, HttpAuthenticator.denyUnlessPublicValidator(),
                List.of(), JsonMapper.defaultJsonMapper(), List.of(mount("/m", own, SecurityPolicy.publicRoute()))).await(timeSpan(10).seconds());
            var rebound = HttpServer.httpServer(HttpServerConfig.httpServerConfig("rebind", mountPort), (_, _) -> {}).await(timeSpan(5).seconds());

            assertThat(result.isFailure()).isTrue();
            assertThat(rebound.isSuccess()).as("the mount listener is released by the failed start").isTrue();
            rebound.unwrap().stop().await(timeSpan(10).seconds()).unwrap();
        } finally { occupied.stop().await(timeSpan(10).seconds()).unwrap(); }
    }

    /// #3651: the handler a mount runs receives the context the host authenticated, not the anonymous one it read.
    @Test void mount_handler_receivesTheAuthenticatedContext() throws Exception {
        var seen = TerraHttpMount.terraHttpMount("/m", Option.none(), _ -> SecurityPolicy.authenticated(),
            (context, _) -> Promise.success(HttpResponseData.httpResponseData(200, context.security().isAuthenticated() ? "authenticated" : "anonymous"))).unwrap();
        var host = TerraHttpServer.start(application(new AtomicInteger()), config(RouteMountMode.pathMode()), HttpAuthenticator.apiKeyValidator(Set.of("mount-key")),
            List.of(), JsonMapper.defaultJsonMapper(), List.of(seen)).await(timeSpan(10).seconds()).unwrap();
        try (var client = HttpClient.newHttpClient()) {
            assertThat(get(client, host, "/m", "X-API-Key", "mount-key").body()).isEqualTo("authenticated");
        } finally { close(host); }
    }

    /// README: base path `/` mounts at the root, so the root mount owns every path of its own listener.
    @Test void mount_rootBasePath_ownsEveryPathOfItsOwnListener() throws Exception {
        var host = TerraHttpServer.start(application(new AtomicInteger()), config(RouteMountMode.pathMode()), HttpAuthenticator.denyUnlessPublicValidator(),
            List.of(), JsonMapper.defaultJsonMapper(),
            List.of(mount("/", Option.some(HttpServerConfig.httpServerConfig("terra-root", 0)), SecurityPolicy.publicRoute()))).await(timeSpan(10).seconds()).unwrap();
        try (var client = HttpClient.newHttpClient()) {
            var port = host.mountPort("/").unwrap();

            for (var path : List.of("/", "/health", "/deep/er/path")) {
                assertThat(getOn(client, port, path).body()).as(path).isEqualTo("mounted");
            }
        } finally { close(host); }
    }

    /// #3651: an own listener answers only its base path and the paths beneath it; anything else is 404, never the handler.
    @Test void mount_ownListener_answers404OutsideItsBasePath() throws Exception {
        var host = TerraHttpServer.start(application(new AtomicInteger()), config(RouteMountMode.pathMode()), HttpAuthenticator.denyUnlessPublicValidator(),
            List.of(), JsonMapper.defaultJsonMapper(),
            List.of(mount("/m", Option.some(HttpServerConfig.httpServerConfig("terra-mount", 0)), SecurityPolicy.publicRoute()))).await(timeSpan(10).seconds()).unwrap();
        try (var client = HttpClient.newHttpClient()) {
            var port = host.mountPort("/m").unwrap();

            assertThat(getOn(client, port, "/m/deeper").body()).isEqualTo("mounted");
            for (var path : List.of("/", "/mx", "/other/m")) {
                assertThat(getOn(client, port, path).statusCode()).as(path).isEqualTo(404);
            }
        } finally { close(host); }
    }

    private static int freePort() throws Exception {
        var probe = HttpServer.httpServer(HttpServerConfig.httpServerConfig("free-port", 0), (_, _) -> {}).await(timeSpan(5).seconds()).unwrap();
        var port = probe.port();
        probe.stop().await(timeSpan(10).seconds()).unwrap();
        return port;
    }

    private static HttpResponse<String> getOn(HttpClient client, int port, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static TerraHttpMount mount(String basePath, Option<HttpServerConfig> listener, SecurityPolicy policy) {
        return TerraHttpMount.terraHttpMount(basePath, listener, _ -> policy, (_, _) -> Promise.success(HttpResponseData.httpResponseData(200, "mounted"))).unwrap();
    }

    private static TerraHttpServer start(List<Route<?>> routes, HttpAuthenticator auth, AtomicInteger released) {
        return TerraHttpServer.start(application(released), config(RouteMountMode.pathMode()), auth,
            List.of(new Routes<>(Sample.class, routes, SliceVersionRegistry.UNVERSIONED)), JsonMapper.defaultJsonMapper())
            .await(timeSpan(10).seconds()).unwrap();
    }
    private static TerraHttpConfig config(RouteMountMode mode) {
        return TerraHttpConfig.terraHttpConfig(HttpServerConfig.httpServerConfig("terra-test", 0), mode, SecurityPolicy.apiKeyRequired()).unwrap();
    }
    private static TerraApplication application(AtomicInteger released) {
        var factory = new Factory<>(Sample.class, new Sample());
        var provider = new ResourceProviderFacade() {
            public <T> Promise<T> provide(Class<T> type, String section) { return cause("unexpected resource").promise(); }
            public <T> Promise<T> provide(Class<T> type, String section, ProvisioningContext context) { return provide(type, section); }
            public Promise<Unit> releaseAll(String scope) { released.incrementAndGet(); return Promise.unitPromise(); }
        };
        return TerraApplication.start(new TerraBlueprint(List.of(factory.artifact())), List.of(factory),
            _ -> ConfigurationProvider.builder().build(), provider).await(timeSpan(5).seconds()).unwrap();
    }
    private static HttpRequest request(TerraHttpServer host, String path, String... headers) {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + host.port() + path)).timeout(Duration.ofSeconds(5));
        if (headers.length > 0) { builder.headers(headers); }
        return builder.build();
    }
    private static HttpResponse<String> get(HttpClient client, TerraHttpServer host, String path, String... headers) throws Exception {
        return client.send(request(host, path, headers), HttpResponse.BodyHandlers.ofString());
    }
    private static void close(TerraHttpServer host) {
        assertThat(host.close().await(timeSpan(10).seconds()).isSuccess()).isTrue();
    }
}
