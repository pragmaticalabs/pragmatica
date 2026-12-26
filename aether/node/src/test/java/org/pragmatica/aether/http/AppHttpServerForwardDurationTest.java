// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.TimeoutsConfig.ForwardingTimeouts;
import org.pragmatica.aether.config.UploadConfig;
import org.pragmatica.aether.http.ForwardByReferenceScenario.Link;
import org.pragmatica.aether.http.adapter.RouteDecorator;
import org.pragmatica.aether.http.adapter.SliceRouter;
import org.pragmatica.aether.http.handler.HttpRequestContext;
import org.pragmatica.aether.http.handler.HttpResponseData;
import org.pragmatica.aether.http.handler.security.SecurityPolicy;
import org.pragmatica.aether.node.NodeCodecs;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue.RouteEntry;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.http.routing.SliceVersionRegistry;
import org.pragmatica.http.routing.UploadSpec;
import org.pragmatica.http.routing.VersioningMetricsSink;
import org.pragmatica.http.server.HttpServerConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.storage.LocalDiskTier;
import org.pragmatica.storage.StorageInstance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.http.ForwardByReferenceScenario.NODE_A;
import static org.pragmatica.aether.http.ForwardByReferenceScenario.NODE_B;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4766: how long a request may take must not depend on which node the client reached. Two real nodes: B serves a
/// slice that answers after the milliseconds its path names, A forwards to it. A request sent to B is the local path,
/// the same request sent to A the forwarded one. `/remote/` stores its body (A forwards a handle), `/plain/` does not.
class AppHttpServerForwardDurationTest {
    private static final Artifact ARTIFACT = Artifact.artifact("com.example:svc:1.0.0").unwrap();
    private static final long MIB = 1024L * 1024;
    private static final TimeSpan WAIT = timeSpan(30).seconds();

    @TempDir
    Path dir;

    private final SlowSlice slice = new SlowSlice();
    private final Link toB = new Link(NODE_B);
    private final Link toA = new Link(NODE_A);
    private final HttpClient client = HttpClient.newHttpClient();
    private AppHttpServer a;
    private AppHttpServer b;

    @BeforeEach
    void setUp() {
        var storage = StorageInstance.storageInstance("content",
                                                      List.of(LocalDiskTier.localDiskTier(dir, 64 * MIB).unwrap()));
        var codec = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());
        var upload = UploadConfig.DEFAULT.withStreamingIngest(true);
        var registryA = HttpRouteRegistry.httpRouteRegistry();
        var served = Map.of("/remote/", UploadSpec.uploadSpec(true, MIB, 0), "/plain/", UploadSpec.NONE);

        a = ForwardByReferenceScenario.server(NODE_A,
                                              registryA,
                                              toB,
                                              codec,
                                              upload,
                                              new IngestGateRoutes(slice, SecurityPolicy.publicRoute()));
        b = ForwardByReferenceScenario.server(NODE_B,
                                              HttpRouteRegistry.httpRouteRegistry(),
                                              toA,
                                              codec,
                                              upload,
                                              new IngestGateRoutes(slice, SecurityPolicy.publicRoute(), served));
        toB.peer.set(b);
        toA.peer.set(a);
        a.setUploadStorage(storage);
        b.setUploadStorage(storage);
        TlsProbe.requireStarted(a.start().await(), "node A");
        TlsProbe.requireStarted(b.start().await(), "node B");
        a.onQuorumStateChange(ClusterStateNotification.active());
        b.onQuorumStateChange(ClusterStateNotification.active());
        registryA.onNodeRoutesPut(new ValuePut<>(new KVCommand.Put<>(NodeRoutesKey.nodeRoutesKey(NODE_B, ARTIFACT),
                                                                     NodeRoutesValue.nodeRoutesValue(List.of(route("/remote/", true),
                                                                                                             route("/plain/", false)))),
                                                 Option.none()));
        a.rebuildRouter();
        assertThat(statusOf(post(a, "/remote/0"))).isEqualTo(200);
        assertThat(statusOf(post(a, "/plain/0"))).isEqualTo(200);
        slice.calls.set(0);
        slice.storedCalls.set(0);
        slice.storedCall = Promise.promise();
    }

    @AfterEach
    void tearDown() {
        client.close();
        a.stop().await(WAIT);
        b.stop().await(WAIT);
    }

    /// The receiver needs longer than the 5 s a forward hop used to wait.
    @Test
    void storedUpload_answeredAfterSixSeconds_succeedsLocallyAndForwarded() {
        var local = post(b, "/remote/6000");
        var forwarded = post(a, "/remote/6000");

        assertThat(statusOf(local)).isEqualTo(200);
        assertThat(statusOf(forwarded)).isEqualTo(200);
        assertThat(slice.calls).hasValue(2);
        assertThat(slice.storedCalls).hasValue(2);
    }

    /// Longer than the former request budget (10 s) too.
    @Test
    void plainRequest_answeredAfterTwelveSeconds_succeedsLocallyAndForwarded() {
        var local = post(b, "/plain/12000");
        var forwarded = post(a, "/plain/12000");

        assertThat(statusOf(local)).isEqualTo(200);
        assertThat(statusOf(forwarded)).isEqualTo(200);
        assertThat(slice.calls).as("one call each, none repeated").hasValue(2);
    }

    /// The longer wait must not keep the client on a receiver that has left.
    @Test
    void storedUpload_whoseReceiverLeaves_isAnswered503AtOnce() {
        var pending = post(a, "/remote/8000");

        slice.storedCall.await(WAIT).unwrap();
        var leftAt = System.nanoTime();

        a.httpForwarder().unwrap().onNodeDeparture(NODE_B);
        assertThat(statusOf(pending)).isEqualTo(503);
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - leftAt)).as("well before any forward timeout")
                                                                             .isLessThan(2_000);
        assertThat(slice.calls).hasValue(1);
    }

    @Test
    void forwardingDefaults_areTheHttpServersResponseTimeout() {
        assertThat(ForwardingTimeouts.forwardingTimeouts().appTimeout()).isEqualTo(HttpServerConfig.DEFAULT_RESPONSE_TIMEOUT);
        assertThat(ForwardingTimeouts.forwardingTimeouts().requestBudget()).isEqualTo(HttpServerConfig.DEFAULT_RESPONSE_TIMEOUT);
    }

    private static RouteEntry route(String prefix, boolean stored) {
        return RouteEntry.activeRoute("POST",
                                      prefix,
                                      "upload",
                                      "UNSPECIFIED",
                                      "UNSPECIFIED",
                                      0,
                                      List.of(),
                                      List.of(),
                                      stored,
                                      stored ? MIB : 0,
                                      0);
    }

    private CompletableFuture<HttpResponse<String>> post(AppHttpServer server, String path) {
        var uri = URI.create("http://127.0.0.1:" + TlsProbe.requireBoundPort(server.boundPort(), "node") + path);
        var request = HttpRequest.newBuilder(uri)
                                 .version(HttpClient.Version.HTTP_1_1)
                                 .header("Content-Type", "application/octet-stream")
                                 .POST(HttpRequest.BodyPublishers.ofString("sixteen bytes ..."))
                                 .build();

        return client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
    }

    private static int statusOf(CompletableFuture<HttpResponse<String>> pending) {
        return pending.join().statusCode();
    }

    /// Answers 200 after the milliseconds named by the last path segment.
    private static final class SlowSlice implements SliceRouter {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger storedCalls = new AtomicInteger();
        /// Resolved by the first stored upload that arrives.
        volatile Promise<Unit> storedCall = Promise.promise();

        @Override
        public Promise<HttpResponseData> handle(HttpRequestContext request) {
            calls.incrementAndGet();
            request.upload().onPresent(_ -> storedCalls.incrementAndGet())
                            .onPresent(_ -> storedCall.succeed(Unit.unit()));
            var delay = Long.parseLong(request.path().substring(request.path().lastIndexOf('/') + 1));

            return Promise.promise(timeSpan(delay).millis(),
                                   promise -> promise.succeed(HttpResponseData.httpResponseData(200, "answered")));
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
}
