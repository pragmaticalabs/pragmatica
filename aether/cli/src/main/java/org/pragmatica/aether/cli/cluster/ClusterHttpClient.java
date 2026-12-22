// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.HttpResult;
import org.pragmatica.http.JdkHttpOperations;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;

import static org.pragmatica.lang.Option.option;


public sealed interface ClusterHttpClient {
    record unused() implements ClusterHttpClient {}

    AtomicReference<HttpOperations> HTTP_OPS_REF = new AtomicReference<>(JdkHttpOperations.jdkHttpOperations());

    long DRAIN_POLL_INTERVAL_MS = 2000;
    /// A leader-side write refused by the conditional-commit fence answers 409 with this hint in its detail (#2944): nothing was written
    /// and the same request succeeds once the leader's view settles. A 409 without the hint (a floor breach, an already-applied
    /// state) is a real conflict and is never retried.
    String TRANSIENT_CONFLICT_HINT = "retry the request";
    /// Requests a POST makes in all against a transient-conflict 409 before the answer is handed to the caller (#2944).
    int CONFLICT_RETRY_ATTEMPTS = 4;
    /// The pause before retry N is N times this many milliseconds.
    long CONFLICT_RETRY_PAUSE_MS = 250;

    @Contract
    @SuppressWarnings({"JBCT-EX-01", "JBCT-PAT-01", "JBCT-RET-08"})
    static void enableTlsSkipVerify() {
        try {
            var trustAll = new TrustManager[]{new TrustAllManager()};
            var sslContext = SSLContext.getInstance("TLS");

            sslContext.init(null, trustAll, new SecureRandom());
            var client = HttpClient.newBuilder().sslContext(sslContext).build();

            HTTP_OPS_REF.set(JdkHttpOperations.jdkHttpOperations(client));
        } catch (NoSuchAlgorithmException | KeyManagementException e) {
            System.err.println("Warning: failed to enable TLS skip-verify in ClusterHttpClient: " + e.getMessage());
        }
    }

    /// #209: install a trust store containing ONLY the CA derived from `clusterSecret`, so the HTTPS
    /// client trusts the cluster's own auto-generated certificates and rejects everything else (MITM
    /// defense). Replaces the blind [#enableTlsSkipVerify] for the auto-generated-TLS bootstrap path.
    /// On derivation failure the client is left unchanged (caller logs); it does NOT silently fall back
    /// to trust-all.
    @Contract
    static void enableClusterTrust(String clusterSecret) {
        ClusterTrust.sslContextFor(clusterSecret)
                    .onSuccess(ClusterHttpClient::installSslContext)
                    .onFailure(cause -> System.err.println("Warning: failed to derive cluster CA trust: " + cause.message()));
    }

    @Contract
    private static void installSslContext(SSLContext sslContext) {
        var client = HttpClient.newBuilder().sslContext(sslContext).build();

        HTTP_OPS_REF.set(JdkHttpOperations.jdkHttpOperations(client));
    }

    final class TrustAllManager implements X509TrustManager {
        @Contract
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {}

        @Contract
        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {}

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }

    Duration DEFAULT_REQUEST_TIMEOUT = TimeSpan.timeSpan(130).seconds().duration();
    AtomicReference<String> ENDPOINT_OVERRIDE = new AtomicReference<>();
    AtomicReference<String> API_KEY_OVERRIDE = new AtomicReference<>();
    /// The key the operator typed (`--api-key` / `AETHER_API_KEY`), kept apart from [#API_KEY_OVERRIDE], which
    /// `--cluster` and `destroy` overwrite: it is what stands in for a broken saved key file (#2745).
    AtomicReference<Option<String>> EXPLICIT_API_KEY = new AtomicReference<>(Option.empty());
    AtomicReference<Duration> REQUEST_TIMEOUT = new AtomicReference<>(DEFAULT_REQUEST_TIMEOUT);
    /// #584 — the credential follows the endpoint's SOURCE. `true` only while the endpoint in force
    /// was supplied by the registry's active context (set by `AetherCli.main` through
    /// [#setContextEndpoint]); every other override — `--connect`, `--cluster`, destroy's fallback
    /// candidates — clears it, so the context's `api_key_env` never travels to a host the context
    /// did not name. A typo'd or hostile `--connect` used to receive the active cluster's key.
    AtomicReference<Boolean> ENDPOINT_FROM_CONTEXT = new AtomicReference<>(false);

    /// What decides where a request goes, where that address came from, which key travels and which server
    /// certificate is trusted, taken and put back as ONE value. A new static of that kind belongs here: left out,
    /// a REPL line with its own key leaves it behind for the next line, which can send one cluster's key to
    /// another (#2745). [#REQUEST_TIMEOUT] decides none of these.
    record ConnectionState(HttpOperations transport,
                           String endpoint,
                           boolean endpointFromContext,
                           String apiKey,
                           Option<String> explicitApiKey) {
        static ConnectionState connectionState() {
            return new ConnectionState(HTTP_OPS_REF.get(),
                                       ENDPOINT_OVERRIDE.get(),
                                       ENDPOINT_FROM_CONTEXT.get(),
                                       API_KEY_OVERRIDE.get(),
                                       EXPLICIT_API_KEY.get());
        }

        @Contract
        void reinstate() {
            HTTP_OPS_REF.set(transport);
            ENDPOINT_OVERRIDE.set(endpoint);
            ENDPOINT_FROM_CONTEXT.set(endpointFromContext);
            API_KEY_OVERRIDE.set(apiKey);
            EXPLICIT_API_KEY.set(explicitApiKey);
        }
    }

    @Contract
    static void setEndpointOverride(String endpointUrl) {
        ENDPOINT_OVERRIDE.set(endpointUrl);
        ENDPOINT_FROM_CONTEXT.set(false);
    }

    /// The one setter that keeps the context's credential in play: the endpoint IS the context's.
    @Contract
    static void setContextEndpoint(String endpointUrl) {
        ENDPOINT_OVERRIDE.set(endpointUrl);
        ENDPOINT_FROM_CONTEXT.set(true);
    }

    @Contract
    static void setApiKeyOverride(String apiKey) {
        API_KEY_OVERRIDE.set(apiKey);
    }

    @Contract
    static void setExplicitApiKey(String apiKey) {
        EXPLICIT_API_KEY.set(option(apiKey).filter(key -> !key.isBlank()));
        setApiKeyOverride(apiKey);
    }

    static Option<String> explicitApiKey() {
        return EXPLICIT_API_KEY.get();
    }

    /// Runs `action` with `apiKey` standing as the operator's typed key (a REPL line's `--api-key`), then puts the
    /// whole [ConnectionState] back, whatever `action` changed in it and also when it throws.
    @Contract
    static void withExplicitApiKey(String apiKey, Runnable action) {
        var before = ConnectionState.connectionState();

        try {
            setExplicitApiKey(apiKey);
            action.run();
        } finally {
            before.reinstate();
        }
    }

    /// Fails exactly when a request sent now would fail for the saved key file. For an operation that goes on past a
    /// failed request (rollback terminates a node it could not drain), which therefore has to ask before it starts (#2745).
    static Result<Unit> requireUsableApiKey() {
        return resolveApiKey().mapToUnit();
    }

    @Contract
    static void setRequestTimeout(Duration timeout) {
        REQUEST_TIMEOUT.set(timeout);
    }

    @Contract
    static void applyTimeout(HttpRequest.Builder builder) {
        var timeout = REQUEST_TIMEOUT.get();

        if (timeout != null && !timeout.isZero() && !timeout.isNegative()) {
            builder.timeout(timeout);
        }
    }

    static Result<String> fetch(ManagementRoute route, List<String> params) {
        return route.assemble(params)
                    .flatMap(ClusterHttpClient::fetchPath);
    }

    static Result<String> fetch(ManagementRoute route) {
        return fetch(route, List.of());
    }

    static Result<String> fetch(ManagementRoute route, List<String> params, String queryString) {
        return route.assemble(params)
                    .map(path -> appendQuery(path, queryString))
                    .flatMap(ClusterHttpClient::fetchPath);
    }

    static Result<String> post(ManagementRoute route, List<String> params, String jsonBody) {
        return route.assemble(params)
                    .flatMap(path -> postPath(path, jsonBody));
    }

    static Result<String> post(ManagementRoute route, String jsonBody) {
        return post(route, List.of(), jsonBody);
    }

    static Result<String> post(ManagementRoute route, List<String> params, String queryString, String jsonBody) {
        return route.assemble(params)
                    .map(path -> appendQuery(path, queryString))
                    .flatMap(path -> postPath(path, jsonBody));
    }

    /// The `force` query of the operator drain/shutdown routes (#1720): `force=true` overrides the slice
    /// `minAvailable` floor, empty otherwise. `cluster destroy` passes it unconditionally, since destroying a cluster takes every
    /// slice below its floor by definition.
    static String forceQuery(boolean force) {
        return force
               ? "force=true"
               : "";
    }

    private static String appendQuery(String path, String queryString) {
        return option(queryString).filter(query -> !query.isEmpty())
                     .map(query -> path + "?" + query)
                     .or(path);
    }

    static Result<String> put(ManagementRoute route, List<String> params, String jsonBody) {
        return route.assemble(params)
                    .flatMap(path -> putPath(path, jsonBody));
    }

    @SuppressWarnings({"JBCT-UTIL-01", "JBCT-SEQ-01"})
    private static Result<String> fetchPath(String path) {
        return resolveEndpoint().flatMap(endpoint -> doGet(endpoint, path));
    }

    @SuppressWarnings({"JBCT-UTIL-01", "JBCT-SEQ-01"})
    private static Result<String> postPath(String path, String jsonBody) {
        var result = postOnce(path, jsonBody);
        var attempt = 1;

        while (isTransientConflict(result) && attempt < CONFLICT_RETRY_ATTEMPTS) {
            ClusterBootstrapOrchestrator.sleepQuietly(CONFLICT_RETRY_PAUSE_MS * attempt);
            result = postOnce(path, jsonBody);
            attempt++;
        }

        return result;
    }

    private static Result<String> postOnce(String path, String jsonBody) {
        return resolveEndpoint().flatMap(endpoint -> doPost(endpoint, path, jsonBody));
    }

    private static boolean isTransientConflict(Result<String> result) {
        return result.fold(cause -> cause instanceof HttpError.ApiError error
                                    && error.statusCode() == 409
                                    && error.body()
                                            .contains(TRANSIENT_CONFLICT_HINT),
                           _ -> false);
    }

    @SuppressWarnings({"JBCT-UTIL-01", "JBCT-SEQ-01"})
    private static Result<String> putPath(String path, String jsonBody) {
        return resolveEndpoint().flatMap(endpoint -> doPut(endpoint, path, jsonBody));
    }

    static Result<String> resolveEndpoint() {
        var override = ENDPOINT_OVERRIDE.get();

        if (override != null && !override.isBlank()) {
            return Result.success(override);
        }

        return ClusterRegistry.load().flatMap(ClusterHttpClient::extractEndpoint);
    }

    private static Result<String> extractEndpoint(ClusterRegistry registry) {
        return registry.current()
                       .map(ClusterRegistry.ClusterEntry::endpoint)
                       .toResult(HttpError.NO_ACTIVE_CLUSTER);
    }

    @SuppressWarnings({"JBCT-UTIL-01", "JBCT-SEQ-01"})
    private static Result<String> doGet(String endpoint, String path) {
        var uri = URI.create(endpoint + path);
        var builder = HttpRequest.newBuilder().uri(uri).GET();

        return sendAuthenticated(builder);
    }

    @SuppressWarnings({"JBCT-UTIL-01", "JBCT-SEQ-01"})
    private static Result<String> doPost(String endpoint, String path, String jsonBody) {
        var uri = URI.create(endpoint + path);
        var builder = HttpRequest.newBuilder()
                                 .uri(uri)
                                 .header("Content-Type", "application/json")
                                 .POST(HttpRequest.BodyPublishers.ofString(jsonBody));

        return sendAuthenticated(builder);
    }

    @SuppressWarnings({"JBCT-UTIL-01", "JBCT-SEQ-01"})
    private static Result<String> doPut(String endpoint, String path, String jsonBody) {
        var uri = URI.create(endpoint + path);
        var builder = HttpRequest.newBuilder()
                                 .uri(uri)
                                 .header("Content-Type", "application/json")
                                 .PUT(HttpRequest.BodyPublishers.ofString(jsonBody));

        return sendAuthenticated(builder);
    }

    private static Result<String> sendAuthenticated(HttpRequest.Builder builder) {
        return resolveApiKey().flatMap(apiKey -> send(builder, apiKey));
    }

    @SuppressWarnings({"JBCT-UTIL-01", "JBCT-SEQ-01"})
    private static Result<String> send(HttpRequest.Builder builder, Option<String> apiKey) {
        apiKey.onPresent(key -> builder.header("X-API-Key", key));
        applyTimeout(builder);

        return HTTP_OPS_REF.get()
                           .sendString(builder.build())
                           .await()
                           .flatMap(ClusterHttpClient::extractBody);
    }

    private static Result<String> extractBody(HttpResult<String> response) {
        return response.statusCode() >= 200 && response.statusCode() < 300
               ? Result.success(response.body())
               : new HttpError.ApiError(response.statusCode(), response.body()).result();
    }

    /// Fails, so that nothing is sent, when the context's saved key file is broken ([ClusterTargetMixin#apiKeyOf]).
    private static Result<Option<String>> resolveApiKey() {
        var override = API_KEY_OVERRIDE.get();

        if (override != null && !override.isBlank()) {
            return Result.success(option(override));
        }

        return contextSuppliedTheEndpoint()
               ? ClusterRegistry.load()
                                .option()
                                .flatMap(ClusterRegistry::current)
                                .map(ClusterTargetMixin::apiKeyOf)
                                .or(Result.success(Option.empty()))
               : Result.success(Option.empty());
    }

    /// The context's key is legitimate only for the context's endpoint: either `main` installed
    /// the context endpoint explicitly, or no override is set at all and [#resolveEndpoint] itself
    /// falls through to `registry.current()`.
    private static boolean contextSuppliedTheEndpoint() {
        var override = ENDPOINT_OVERRIDE.get();

        return ENDPOINT_FROM_CONTEXT.get() || override == null || override.isBlank();
    }

    @SuppressWarnings({"JBCT-UTIL-01", "JBCT-SEQ-01"})
    static Result<String> getDirect(String url) {
        return getDirect(url, Option.empty());
    }

    @SuppressWarnings({"JBCT-UTIL-01", "JBCT-SEQ-01"})
    static Result<String> getDirect(String url, Option<String> apiKey) {
        var builder = HttpRequest.newBuilder().uri(URI.create(url)).GET();

        apiKey.onPresent(key -> builder.header("X-API-Key", key));
        applyTimeout(builder);

        return HTTP_OPS_REF.get()
                           .sendString(builder.build())
                           .await()
                           .flatMap(ClusterHttpClient::extractBody);
    }

    @SuppressWarnings({"JBCT-UTIL-01", "JBCT-SEQ-01"})
    static Result<String> postDirect(String url, String jsonBody) {
        return postDirect(url, jsonBody, Option.empty());
    }

    @SuppressWarnings({"JBCT-UTIL-01", "JBCT-SEQ-01"})
    static Result<String> postDirect(String url, String jsonBody, Option<String> apiKey) {
        var builder = HttpRequest.newBuilder()
                                 .uri(URI.create(url))
                                 .header("Content-Type", "application/json")
                                 .POST(HttpRequest.BodyPublishers.ofString(jsonBody));

        apiKey.onPresent(key -> builder.header("X-API-Key", key));
        applyTimeout(builder);

        return HTTP_OPS_REF.get()
                           .sendString(builder.build())
                           .await()
                           .flatMap(ClusterHttpClient::extractBody);
    }

    /// #209: infer the management scheme from the single source of truth — the active cluster
    /// registry entry's endpoint (written with the correct scheme at bootstrap, see
    /// `BootstrapPhasePost`). Falls back to `http` only when no registry endpoint is resolvable. This
    /// lets the operational helpers below target a TLS-on cluster without each caller threading a
    /// scheme parameter.
    static String registryScheme() {
        return resolveEndpoint().map(ClusterHttpClient::schemeOf)
                              .or("http");
    }

    /// Pure scheme extraction from an endpoint URL — package-visible for unit testing. Anything not
    /// explicitly `https://` is treated as `http`.
    static String schemeOf(String endpoint) {
        return endpoint.startsWith("https://")
               ? "https"
               : "http";
    }

    static Result<Unit> drainNode(String address, int managementPort, String nodeId) {
        return drainNode(registryScheme(), address, managementPort, nodeId);
    }

    /// #209: scheme-aware variant — operational commands against a TLS-on cluster must use `https`.
    static Result<Unit> drainNode(String scheme, String address, int managementPort, String nodeId) {
        var url = scheme + "://" + address + ":" + managementPort + "/api/v1/nodes/drain/" + nodeId;

        return postDirect(url, "{}").mapToUnit();
    }

    static Result<Unit> waitForNodeReady(String address, int managementPort, long timeoutMs) {
        return waitForNodeReady(registryScheme(), address, managementPort, timeoutMs);
    }

    static Result<Unit> waitForNodeReady(String scheme, String address, int managementPort, long timeoutMs) {
        var url = scheme + "://" + address + ":" + managementPort + "/health/ready";
        var deadline = System.currentTimeMillis() + timeoutMs;

        while (System.currentTimeMillis() < deadline) {
            if (getDirect(url).isSuccess()) {
                return Result.unitResult();
            }

            ClusterBootstrapOrchestrator.sleepQuietly(2000);
        }

        return new HttpError.NodeNotReady(address, timeoutMs).result();
    }

    static Result<String> checkClusterHealth(String address, int managementPort) {
        return checkClusterHealth(registryScheme(), address, managementPort);
    }

    static Result<String> checkClusterHealth(String scheme, String address, int managementPort) {
        var url = scheme + "://" + address + ":" + managementPort + "/api/v1/health";

        return getDirect(url);
    }

    /// Drain `nodeId` and wait for the drain to complete. The two are one operation so that completion
    /// is only ever judged for a drain the server ACCEPTED — see [DrainCompletion] for why that matters.
    static Result<Unit> drainNodeAndAwait(String address, int managementPort, String nodeId, long timeoutMs) {
        return drainNodeAndAwait(registryScheme(), address, managementPort, nodeId, timeoutMs);
    }

    static Result<Unit> drainNodeAndAwait(String scheme,
                                          String address,
                                          int managementPort,
                                          String nodeId,
                                          long timeoutMs) {
        return drainNodeWhenFloorAllows(scheme, address, managementPort, nodeId, timeoutMs, DRAIN_POLL_INTERVAL_MS).flatMap(_ -> awaitDrainComplete(scheme,
                                                                                                                                                    address,
                                                                                                                                                    managementPort,
                                                                                                                                                    nodeId,
                                                                                                                                                    timeoutMs,
                                                                                                                                                    DRAIN_POLL_INTERVAL_MS));
    }

    /// #1720: a drain refused by a slice's `minAvailable` floor (409) is TRANSIENT inside a rolling operation — the
    /// instance the previous drain displaced is not ACTIVE on its new node yet, and `waitForNodeReady` does not wait
    /// for slices — so the drain is re-requested until admitted or the bound passes, instead of ending the wave on
    /// the first refusal. Any other answer, success or failure, returns at once. The last refusal is what a caller
    /// sees on expiry, so it still names the slice.
    static Result<Unit> drainNodeWhenFloorAllows(String scheme,
                                                 String address,
                                                 int managementPort,
                                                 String nodeId,
                                                 long timeoutMs,
                                                 long pollIntervalMs) {
        var deadline = System.currentTimeMillis() + timeoutMs;
        var result = drainNode(scheme, address, managementPort, nodeId);

        while (isSliceFloorRefusal(result) && System.currentTimeMillis() < deadline) {
            System.out.printf("  drain of %s waits for the slice floor to recover...%n", nodeId);
            ClusterBootstrapOrchestrator.sleepQuietly(pollIntervalMs);
            result = drainNode(scheme, address, managementPort, nodeId);
        }

        return result;
    }

    private static boolean isSliceFloorRefusal(Result<Unit> result) {
        return result.fold(cause -> cause instanceof HttpError.ApiError error
                                    && error.statusCode() == 409
                                    && error.body()
                                            .contains("minAvailable"),
                           _ -> false);
    }

    /// Polls the DRAINING node itself. After an accepted drain the node halts (`DrainProcedure`), so
    /// the terminal signal is its port refusing the connection; any answer it serves, 404 included, means
    /// it is still alive — see [DrainCompletion]. Callers must have had the drain accepted first — use
    /// [#drainNodeAndAwait].
    static Result<Unit> awaitDrainComplete(String scheme,
                                           String address,
                                           int managementPort,
                                           String nodeId,
                                           long timeoutMs,
                                           long pollIntervalMs) {
        var url = scheme + "://" + address + ":" + managementPort + "/api/v1/nodes/lifecycle/" + nodeId;
        var deadline = System.currentTimeMillis() + timeoutMs;

        while (System.currentTimeMillis() < deadline) {
            if (DrainCompletion.isComplete(getDirect(url))) {
                return Result.unitResult();
            }

            ClusterBootstrapOrchestrator.sleepQuietly(pollIntervalMs);
        }

        return new HttpError.DrainTimeout(nodeId, timeoutMs).result();
    }

    sealed interface HttpError extends Cause {
        HttpError NO_ACTIVE_CLUSTER = new SimpleError("No active cluster context. Use 'aether cluster use <name>' to select one.");

        record SimpleError(String message) implements HttpError {}

        record ApiError(int statusCode, String body) implements HttpError {
            @Override
            public String message() {
                return "HTTP " + statusCode + ": " + body;
            }
        }

        record NodeNotReady(String address, long timeoutMs) implements HttpError {
            @Override
            public String message() {
                return "Node " + address + " did not become ready within " + timeoutMs + "ms";
            }
        }

        record DrainTimeout(String nodeId, long timeoutMs) implements HttpError {
            @Override
            public String message() {
                return "Node " + nodeId + " did not complete drain within " + timeoutMs + "ms";
            }
        }
    }
}
