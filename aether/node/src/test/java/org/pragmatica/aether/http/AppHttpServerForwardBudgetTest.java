// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.TimeoutsConfig.ForwardingTimeouts;
import org.pragmatica.aether.http.HttpRoutePublisher.LocalRouteInfo;
import org.pragmatica.aether.http.adapter.RouteDecorator;
import org.pragmatica.aether.http.adapter.SliceRouter;
import org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardRequest;
import org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardResponse;
import org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardNotApplied;
import org.pragmatica.aether.http.forward.HttpForwardMessage.NotAppliedReason;
import org.pragmatica.aether.http.handler.HttpRequestContext;
import org.pragmatica.aether.http.handler.HttpResponseData;
import org.pragmatica.aether.http.handler.security.SecurityPolicy;
import org.pragmatica.aether.metrics.invocation.InvocationMetricsCollector;
import org.pragmatica.aether.metrics.invocation.InvocationMetricsCollector.Origin;
import org.pragmatica.aether.slice.ObservabilityCellRegistrar;
import org.pragmatica.aether.worker.metrics.ArrivalCounts;
import org.pragmatica.aether.slice.SliceInvokerFacade;
import org.pragmatica.aether.slice.blueprint.SecurityOverrides;
import org.pragmatica.aether.slice.kvstore.AetherKey.HttpNodeRouteKey;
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
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.lang.io.TimeSpan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.lang.Unit.unit;

/// Stage 2 of deadline propagation, receiver side: a forwarded request carries the sender's
/// remaining budget on the wire, and a receiver whose sender is already gone REFUSES without
/// dispatching — 02w measured the alternative, where every abandoned forward hop left a receiver
/// computing an answer nobody collects, and those zombie dispatches fed the retry storm.
class AppHttpServerForwardBudgetTest {
    private static final NodeId SELF_NODE = NodeId.nodeId("recv-node").unwrap();
    private static final NodeId SENDER_NODE = NodeId.nodeId("send-node").unwrap();
    private static final Artifact TEST_ARTIFACT = Artifact.artifact("com.example:svc:1.0.0").unwrap();
    private static final int TEST_PORT = 18093;

    private RecordingClusterNetwork network;
    private CountingRouter router;
    private AppHttpServer server;
    private Serializer serializer;

    @BeforeEach
    void setUp() {
        network = new RecordingClusterNetwork();
        router = new CountingRouter();
        serializer = new StubSerializer();
        server = server(new StubDeserializer(context("/local/thing")));
    }

    private AppHttpServer server(Deserializer deserializer) {
        return server(deserializer, Option.none());
    }

    private AppHttpServer server(Deserializer deserializer, Option<InvocationMetricsCollector> collector) {
        return AppHttpServer.appHttpServer(AppHttpConfig.insecureAppHttpConfig(TEST_PORT),
                                             ForwardingTimeouts.forwardingTimeouts(),
                                             SELF_NODE,
                                             HttpRouteRegistry.httpRouteRegistry(),
                                             Option.some(new StubRoutePublisher("GET", "/local/", SELF_NODE, router)),
                                             Option.some(network),
                                             Option.some(serializer),
                                             Option.some(deserializer),
                                             Option.none(),
                                             collector,
                                             Option.none(),
                                             Option.none(),
                                             Option.<org.pragmatica.aether.update.DeploymentManager>none());
    }

    /// #2244 F1: a refusal before dispatch is answered out of band as not-applied, so the sender may re-send it.
    @Test
    void onHttpForwardRequest_expiredWireBudget_refusesWithoutDispatch() {
        server.onHttpForwardRequest(forwardRequest("corr-expired", 10));

        var response = (HttpForwardNotApplied) network.sentMessages().getFirst();

        assertThat(response.reason()).isEqualTo(NotAppliedReason.BUDGET_EXHAUSTED);
        assertThat(response.correlationId()).isEqualTo("corr-expired");
        assertThat(router.handleCount()).as("the router must never run for an abandoned request").isZero();
    }

    @Test
    void onHttpForwardRequest_noLocalRoute_answersNotAppliedRouteNotFound() {
        var unrouted = server(new StubDeserializer(context("/elsewhere/thing")));

        unrouted.onHttpForwardRequest(forwardRequest("corr-unrouted", Deadline.NO_BUDGET));

        var response = (HttpForwardNotApplied) network.sentMessages().getFirst();

        assertThat(response.reason()).isEqualTo(NotAppliedReason.ROUTE_NOT_FOUND);
        assertThat(router.handleCount()).isZero();
    }

    @Test
    void onHttpForwardRequest_undecodableRequest_answersNotAppliedUndecodable() {
        var undecodable = server(new ThrowingDeserializer());

        undecodable.onHttpForwardRequest(forwardRequest("corr-garbled", Deadline.NO_BUDGET));

        var response = (HttpForwardNotApplied) network.sentMessages().getFirst();

        assertThat(response.reason()).isEqualTo(NotAppliedReason.UNDECODABLE_REQUEST);
        assertThat(router.handleCount()).isZero();
    }

    /// A failure AFTER dispatch (the slice ran) stays an ordinary failure answer: the sender must treat it as
    /// "may have been applied".
    @Test
    void onHttpForwardRequest_sliceFailure_answersOrdinaryFailure_notNotApplied() {
        router.response = org.pragmatica.lang.utils.Causes.cause("slice blew up").promise();

        server.onHttpForwardRequest(forwardRequest("corr-slice-failed", Deadline.NO_BUDGET));

        assertThat(network.sentMessages().getFirst()).isInstanceOf(HttpForwardResponse.class);
        assertThat(((HttpForwardResponse) network.sentMessages().getFirst()).success()).isFalse();
    }

    /// The response of a served request cannot be encoded: the requester still gets one answer, a failure.
    @Test
    void onHttpForwardRequest_responseEncodingFails_answersOneFailure() {
        serializer = new UnencodableResponseSerializer();

        server(new StubDeserializer(context("/local/thing"))).onHttpForwardRequest(forwardRequest("corr-unencodable",
                                                                                                 Deadline.NO_BUDGET));

        assertThat(network.sentMessages()).hasSize(1);
        var response = (HttpForwardResponse) network.sentMessages().getFirst();

        assertThat(response.success()).isFalse();
        assertThat(response.correlationId()).isEqualTo("corr-unencodable");
        assertThat(new String(response.payload())).startsWith("Response serialization failed");
    }

    /// #2249 F5: a response over the cluster frame limit is never sent; the ingress gets a small 502 ProblemDetail
    /// as an ordinary answer instead, and the lane is never handed an oversized frame.
    @Test
    void onHttpForwardRequest_responseOverTheFrameLimit_isNotSent_andAnswers502() {
        network.rejectPayloadsOver = 1024;
        router.response = Promise.success(HttpResponseData.httpResponseData(200, "x".repeat(4096)));

        server.onHttpForwardRequest(forwardRequest("corr-big", Deadline.NO_BUDGET));

        assertThat(network.sentMessages()).hasSize(1);
        var response = (HttpForwardResponse) network.sentMessages().getFirst();
        assertThat(response.success()).isTrue();
        assertThat(response.payload().length).as("never the oversized payload").isLessThanOrEqualTo(network.rejectPayloadsOver);
        var answered = StubSerializer.lastEncoded;
        assertThat(answered.statusCode()).isEqualTo(502);
        assertThat(new String(answered.body())).contains(ForwardReplySender.RESPONSE_TOO_LARGE_DETAIL);
        // #2791: the 502 is a problem document.
        assertThat(answered.headers().get("Content-Type")).startsWith("application/problem+json");
        var problem = ProblemDetailJson.CODEC.decode(answered.body()).unwrap();

        assertThat(problem.status()).isEqualTo(502);
        assertThat(problem.type()).as("no cause behind it: about:blank").isEqualTo("about:blank");
    }

    /// #4063: a refused first send lost the only reply, and the ingress answered 503 for a request this node had served.
    @Test
    void onHttpForwardRequest_firstReplySendRefused_theCallerStillReceivesTheAnswerOnce() {
        network.refusalsLeft = 1;

        server.onHttpForwardRequest(forwardRequest("corr-refused-once", 30_000));
        awaitDelivery();

        assertThat(network.delivered()).as("the refused answer is re-sent, and arrives once").hasSize(1);
        var response = (HttpForwardResponse) network.delivered().getFirst();
        assertThat(response.correlationId()).isEqualTo("corr-refused-once");
        assertThat(response.success()).isTrue();
        assertThat(router.handleCount()).as("the reply is re-sent, the slice is not re-run").isEqualTo(1);
    }

    /// #4063: the failure answer and the not-applied answer leave through the same path as the success answer.
    @Test
    void onHttpForwardRequest_firstSendOfAFailureAnswerRefused_isResentOnce() {
        network.refusalsLeft = 1;
        router.response = org.pragmatica.lang.utils.Causes.cause("slice blew up").promise();

        server.onHttpForwardRequest(forwardRequest("corr-failed-refused", 30_000));
        awaitDelivery();

        assertThat(network.delivered()).hasSize(1);
        assertThat(((HttpForwardResponse) network.delivered().getFirst()).success()).isFalse();
    }

    @Test
    void onHttpForwardRequest_firstSendOfANotAppliedAnswerRefused_isResentOnce() {
        network.refusalsLeft = 1;

        server(new StubDeserializer(context("/elsewhere/thing"))).onHttpForwardRequest(forwardRequest("corr-unrouted-refused", 30_000));
        awaitDelivery();

        assertThat(network.delivered()).hasSize(1);
        assertThat(((HttpForwardNotApplied) network.delivered().getFirst()).reason()).isEqualTo(NotAppliedReason.ROUTE_NOT_FOUND);
    }

    /// Control for the refused sends above: a reply written on its first send is never sent again.
    @Test
    void onHttpForwardRequest_firstReplySendWritten_isSentExactlyOnce() {
        server.onHttpForwardRequest(forwardRequest("corr-written", 30_000));
        awaitDelivery();

        assertThat(network.sentMessages()).hasSize(1);
        assertThat(network.delivered()).hasSize(1);
    }

    /// #4063: every send is refused, so a re-send stays armed; after the stop none runs. 1.5 s covers the holds that would
    /// otherwise follow (at most 300, 600 ms).
    @Test
    void stop_withARefusedReplyPending_sendsNothingFurther() {
        network.refusalsLeft = Integer.MAX_VALUE;
        server.onHttpForwardRequest(forwardRequest("corr-stopped", 30_000));
        await().atMost(Duration.ofSeconds(5)).until(() -> !network.sentMessages().isEmpty());

        server.stop().await();
        var sentAtStop = network.sentMessages().size();

        await().during(Duration.ofMillis(1_500))
               .atMost(Duration.ofSeconds(5))
               .until(() -> network.sentMessages().size() == sentAtStop);
    }

    /// Waits for the first delivery (5 s at most), then past the longest second hold (600 ms), so a duplicate would show.
    private void awaitDelivery() {
        await().atMost(Duration.ofSeconds(5)).until(() -> !network.delivered().isEmpty());
        await().during(Duration.ofMillis(800))
               .atMost(Duration.ofSeconds(5))
               .until(() -> network.delivered().size() == 1);
    }

    @Test
    void onHttpForwardRequest_noBudgetSentinel_dispatchesAsBefore() {
        server.onHttpForwardRequest(forwardRequest("corr-legacy", Deadline.NO_BUDGET));

        var response = (HttpForwardResponse) network.sentMessages().getFirst();

        assertThat(response.success()).isTrue();
        assertThat(router.handleCount()).isEqualTo(1);
    }

    @Test
    void onHttpForwardRequest_healthyWireBudget_dispatchesUnderTheReboundDeadline() {
        server.onHttpForwardRequest(forwardRequest("corr-budgeted", 5_000));

        var response = (HttpForwardResponse) network.sentMessages().getFirst();

        assertThat(response.success()).isTrue();
        assertThat(router.handleCount()).isEqualTo(1);
        assertThat(router.sawBoundedDeadline())
            .as("the wire budget must be re-minted locally so downstream layers consume it")
            .isTrue();
    }

    @Test
    void forwardedExecutionRetainsDrainAccountingUntilUnderlyingResult() {
        var tracker = org.pragmatica.aether.deployment.drain.InFlightRequestTracker.inFlightRequestTracker();
        server.setInvocationAdmission(tracker);
        router.response = Promise.promise();
        server.onHttpForwardRequest(forwardRequest("held", Deadline.NO_BUDGET));
        assertThat(tracker.count()).isEqualTo(1);
        tracker.setAcceptingNewWork(false);
        server.onHttpForwardRequest(forwardRequest("refused", Deadline.NO_BUDGET));
        assertThat(router.handleCount()).isEqualTo(1);
        assertThat(tracker.count()).isEqualTo(1);
        assertThat(network.sentMessages()).hasSize(1);
        router.response.succeed(HttpResponseData.httpResponseData(200, "released"));
        org.awaitility.Awaitility.await().untilAsserted(() -> assertThat(tracker.count()).isZero());
    }

    @Test
    void applicationDrainingFailureEmitsOnlyOneResponse() {
        var tracker = org.pragmatica.aether.deployment.drain.InFlightRequestTracker.inFlightRequestTracker();
        server.setInvocationAdmission(tracker);
        router.response = org.pragmatica.aether.invoke.InvocationAdmission.Error.DRAINING.promise();
        server.onHttpForwardRequest(forwardRequest("application-draining", Deadline.NO_BUDGET));
        assertThat(router.handleCount()).isEqualTo(1);
        assertThat(network.sentMessages()).hasSize(1);
        assertThat(((HttpForwardResponse) network.sentMessages().getFirst()).success()).isFalse();
        org.awaitility.Awaitility.await().untilAsserted(() -> assertThat(tracker.count()).isZero());
        assertThat(network.sentMessages()).hasSize(1);
    }

    /// Rc6 f3a: a forwarded request is counted EXTERNAL once, at the node that serves it.
    @Test
    void forwardedArrival_served_isCountedExternalAtTheServingNode() {
        var collector = InvocationMetricsCollector.invocationMetricsCollector();

        server(new StubDeserializer(context("/local/thing")), Option.some(collector))
            .onHttpForwardRequest(forwardRequest("corr-counted", Deadline.NO_BUDGET));

        assertThat(collector.arrivalCounts(TEST_ARTIFACT, "create", Origin.EXTERNAL)).isEqualTo(new ArrivalCounts(1, 1, 0, 1, 0));
        assertThat(collector.arrivalCounts(TEST_ARTIFACT, "create", Origin.INTERNAL)).isEqualTo(ArrivalCounts.ZERO);
    }

    @Test
    void forwardedArrival_refusedByAdmission_isArrivalAndRejected() {
        var collector = InvocationMetricsCollector.invocationMetricsCollector();
        var tracker = org.pragmatica.aether.deployment.drain.InFlightRequestTracker.inFlightRequestTracker();
        var counted = server(new StubDeserializer(context("/local/thing")), Option.some(collector));

        counted.setInvocationAdmission(tracker);
        tracker.setAcceptingNewWork(false);
        counted.onHttpForwardRequest(forwardRequest("corr-drained", Deadline.NO_BUDGET));

        assertThat(collector.arrivalCounts(TEST_ARTIFACT, "create", Origin.EXTERNAL)).isEqualTo(new ArrivalCounts(1, 0, 1, 0, 0));
    }

    private static HttpForwardRequest forwardRequest(String correlationId, long remainingMillis) {
        return new HttpForwardRequest(SENDER_NODE,
                                      correlationId,
                                      "req-" + correlationId,
                                      new byte[] {1},
                                      org.pragmatica.aether.http.forward.HttpForwardMessage.Pipeline.APP,
                                      remainingMillis);
    }

    private static HttpRequestContext context(String path) {
        return HttpRequestContext.httpRequestContext(path, "GET", Map.of(), Map.of(), "req-fwd");
    }

    private static final class CountingRouter implements SliceRouter {
        private Promise<HttpResponseData> response = Promise.success(HttpResponseData.httpResponseData(200, "served"));
        private final AtomicInteger handleCount = new AtomicInteger();
        private final AtomicReference<Boolean> boundedAtHandle = new AtomicReference<>(false);

        int handleCount() {
            return handleCount.get();
        }

        boolean sawBoundedDeadline() {
            return boundedAtHandle.get();
        }

        @Override
        public Promise<HttpResponseData> handle(HttpRequestContext request) {
            handleCount.incrementAndGet();
            boundedAtHandle.set(Deadline.current().isBounded());

            return response;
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
    private record StubRoutePublisher(String httpMethod, String pathPrefix, NodeId nodeId, SliceRouter router)
        implements HttpRoutePublisher {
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
                                                    SecurityPolicy.publicRoute()))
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
        private final List<ProtocolMessage> delivered = new ArrayList<>();
        private volatile int rejectPayloadsOver = Integer.MAX_VALUE;
        private volatile int refusalsLeft;

        /// The transport's frame check, scaled down: a forward response whose payload exceeds the bound is refused.
        @Override
        public org.pragmatica.lang.Result<Unit> validateOutboundMessage(ProtocolMessage message) {
            return message instanceof HttpForwardResponse response && response.payload().length > rejectPayloadsOver
                   ? org.pragmatica.consensus.net.OutboundMessageLimit.TooLarge.FACTORY.apply(response.payload().length).result()
                   : org.pragmatica.lang.Result.unitResult();
        }

        synchronized List<ProtocolMessage> sentMessages() {
            return List.copyOf(sentMessages);
        }

        /// What the peer received: every send but the refused ones.
        synchronized List<ProtocolMessage> delivered() {
            return List.copyOf(delivered);
        }

        @Override public <M extends ProtocolMessage> Unit broadcast(M message) {return unit();}

        @Override public void connect(NetworkServiceMessage.ConnectNode connectNode) {}
        @Override public void disconnect(NetworkServiceMessage.DisconnectNode disconnectNode) {}
        @Override public void listNodes(NetworkServiceMessage.ListConnectedNodes listConnectedNodes) {}
        @Override public void handleSend(NetworkServiceMessage.Send send) {}
        @Override public void handleBroadcast(NetworkServiceMessage.Broadcast broadcast) {}

        @Override public synchronized <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message) {
            sentMessages.add(message);

            if (refusalsLeft > 0) {
                refusalsLeft--;
                return Promise.success(new WriteOutcome.BackpressureRefused(nodeId));
            }
            delivered.add(message);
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

    /// Encodes a response to as many bytes as its body, so the frame check sees the body's size, and remembers it.
    private static final class StubSerializer implements Serializer {
        private static volatile HttpResponseData lastEncoded;

        @Override public <T> void write(ByteBuf byteBuf, T object) {}

        @Override public <T> byte[] encode(T value) {
            if (value instanceof HttpResponseData data) {
                lastEncoded = data;
                return new byte[Math.max(1, Math.min(data.body().length, 64 * 1024))];
            }
            return new byte[] {2};
        }
    }

    private static final class UnencodableResponseSerializer implements Serializer {
        @Override public <T> void write(ByteBuf byteBuf, T object) {}

        @Override public <T> byte[] encode(T value) {
            if (value instanceof HttpResponseData) {
                throw new IllegalStateException("unencodable response");
            }
            return new byte[] {2};
        }
    }

    private static final class ThrowingDeserializer implements Deserializer {
        @Override public <T> T read(ByteBuf byteBuf) {return null;}

        @Override public <T> T decode(byte[] bytes) {throw new IllegalStateException("garbled frame");}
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
