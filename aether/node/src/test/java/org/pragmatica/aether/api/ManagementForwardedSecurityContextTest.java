// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.netty.buffer.ByteBuf;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.TimeoutsConfig.ForwardingTimeouts;
import org.pragmatica.aether.http.AppHttpServer;
import org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardRequest;
import org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardResponse;
import org.pragmatica.aether.http.forward.HttpForwardMessage.Pipeline;
import org.pragmatica.aether.http.handler.HttpRequestContext;
import org.pragmatica.aether.invoke.InvocationTraceStore;
import org.pragmatica.aether.invoke.ScheduledTaskManager;
import org.pragmatica.aether.invoke.ScheduledTaskRegistry;
import org.pragmatica.aether.invoke.ScheduledTaskStateRegistry;
import org.pragmatica.aether.invoke.SliceInvoker;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.resource.entity.EntityCheckpointDriver;
import org.pragmatica.aether.slice.stream.StreamNamespacesService;
import org.pragmatica.aether.stream.StreamPartitionManager;
import org.pragmatica.aether.stream.StreamReadRouter;
import org.pragmatica.aether.stream.consumer.ConsumerGroupCoordinator;
import org.pragmatica.aether.stream.consumer.ConsumerGroupRegistry;
import org.pragmatica.aether.stream.forward.StreamReadForwardMetrics;
import org.pragmatica.aether.http.handler.security.AuthorizationRole;
import org.pragmatica.aether.http.handler.security.SecurityContext;
import org.pragmatica.aether.http.security.Authenticated;
import org.pragmatica.aether.http.security.SecurityError;
import org.pragmatica.aether.http.security.SecurityValidator;
import org.pragmatica.aether.http.handler.HttpResponseData;
import org.pragmatica.aether.resource.artifact.MavenProtocolHandler;
import org.pragmatica.aether.resource.artifact.MavenProtocolHandler.MavenResponse;
import org.pragmatica.aether.api.routes.NodeLifecycleRoutes;
import org.pragmatica.aether.deployment.cluster.SliceOwnershipQuery;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.net.tcp.Server;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.testlogging.LogCapture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.pragmatica.lang.Unit.unit;


/// #1983: the validated `SecurityContext` must be BOUND on the owner when a management request arrives forwarded, as it
/// is on the node that took the client call. The owner re-validates the forwarded headers, but the context it got back
/// was discarded and the route ran unbound, so every reader of the principal saw ANONYMOUS: an authenticated OPERATOR
/// Maven push that a non-owner forwarded to the DEPLOYMENT owner was refused 401 by `MavenProtocolRoutes.admitPush`
/// (security on, dev mode off). The response is read from the serializer, since the forwarded answer leaves the node as
/// encoded `HttpResponseData`.
class ManagementForwardedSecurityContextTest {
    private static final NodeId SELF = NodeId.nodeId("node-self").unwrap();
    private static final NodeId SENDER = NodeId.nodeId("node-sender").unwrap();
    private static final NodeId OTHER_SENDER = NodeId.nodeId("node-other").unwrap();
    private static final String KEY_REFUSALS_LOGGER = "org.pragmatica.aether.api.ForwardedKeyRefusals";
    private static final String AUDIT_LOGGER = "org.pragmatica.aether.audit";
    private static final String PUSH_PATH = "/repository/org/example/art/1.0.0/art-1.0.0.jar";
    private static final long HEALTHY_BUDGET_MILLIS = 30_000;

    private final RecordingClusterNetwork network = new RecordingClusterNetwork();
    private final CapturingSerializer serializer = new CapturingSerializer();
    private final MembershipFsm fsm = MembershipFsm.membershipFsm();

    @Test
    void forwardedOperatorPush_isAdmitted_becauseTheValidatedPrincipalIsBoundOnTheOwner() {
        server(authenticated(AuthorizationRole.OPERATOR)).onHttpForwardRequest(forwardRequest());

        assertThat(serializer.status()).as("an authenticated OPERATOR push forwarded to the owner is admitted, not refused 401")
                                       .isEqualTo(201);
    }

    /// Control: the same forwarded push, with the in-route gate genuinely live, is refused for a caller below OPERATOR.
    /// The management gate (OPERATOR on `/repository` mutations) refuses it first, so the control proves the forwarded
    /// path enforces authorization, and that the 201 above is not simply "nothing is checked".
    @Test
    void forwardedPush_byACallerBelowOperator_isStillRefused() {
        server(authenticated(AuthorizationRole.VIEWER)).onHttpForwardRequest(forwardRequest());

        assertThat(serializer.status()).isIn(401, 403);
    }

    /// The #1720 audit reader, forwarded: an operator shutdown of a worker that the DEPLOYMENT owner receives from a
    /// non-owner, FORCED past a slice floor, must name the principal that forced it. Unbound it said "by unknown": an audit
    /// trail that cannot say who overrode the floor in any multi-node cluster.
    @Test
    void forwardedForcedShutdown_breachWarningNamesThePrincipalWhoForcedIt() {
        assertThat(forcedShutdownMessage("ops-alice")).contains("ops-alice").doesNotContain("by unknown");
    }

    /// Control that pins the BINDING rather than the gate: two forwarded requests under different validated principals each
    /// name their OWN principal, so the context is bound per request and is neither absent nor carried over from another one.
    @Test
    void forwardedForcedShutdowns_eachNameTheirOwnPrincipal() {
        var first = forcedShutdownMessage("ops-alice");
        var second = forcedShutdownMessage("ops-bob");

        assertThat(first).contains("ops-alice").doesNotContain("ops-bob");
        assertThat(second).contains("ops-bob").doesNotContain("ops-alice");
    }

    /// The sending node accepted the key, this one does not: the refusal alone reaches the client as a plain 401, so this node's
    /// log says who sent it, which request it was, and what to check. At most one line per sending node per minute.
    @Test
    void forwardedRequest_withAKeyThisNodeDoesNotHold_isRefused_andNamesTheSenderAndTheRequestOncePerSender() {
        var owner = refusingServer(SecurityError.INVALID_API_KEY);

        try (var capture = LogCapture.capture(KEY_REFUSALS_LOGGER, Level.WARN, false)) {
            owner.onHttpForwardRequest(forwardRequest(SENDER, "req-first"));
            owner.onHttpForwardRequest(forwardRequest(SENDER, "req-second"));
            owner.onHttpForwardRequest(forwardRequest(OTHER_SENDER, "req-other"));

            assertThat(serializer.status()).isEqualTo(401);
            assertThat(capture.messages()).as("one line per sending node").hasSize(2);
            assertThat(capture.messages().getFirst()).contains("node-sender", "req-first", "configuration file");
            assertThat(capture.messages().getLast()).contains("node-other", "req-other");
        }
    }

    /// The server's departure path drops what was kept for the departed node: its next refused forward, well inside the
    /// same minute, is logged again instead of being counted against the line written before it left.
    @Test
    void onMemberDeparted_forgetsTheRefusalLimitOfTheDepartedSender() {
        var owner = refusingServer(SecurityError.INVALID_API_KEY);

        try (var capture = LogCapture.capture(KEY_REFUSALS_LOGGER, Level.WARN, false)) {
            owner.onHttpForwardRequest(forwardRequest(SENDER, "req-before"));
            owner.onMemberDeparted(SENDER);
            owner.onHttpForwardRequest(forwardRequest(SENDER, "req-after"));

            assertThat(capture.messages()).hasSize(2);
            assertThat(capture.messages().getLast()).contains("req-after");
        }
    }

    /// Control: a refusal that has nothing to do with a missing key entry says nothing about the configuration file.
    @Test
    void forwardedRequest_refusedForAnotherReason_doesNotPointToTheConfigurationFile() {
        try (var capture = LogCapture.capture(KEY_REFUSALS_LOGGER, Level.WARN, false)) {
            refusingServer(SecurityError.MISSING_API_KEY).onHttpForwardRequest(forwardRequest());

            assertThat(serializer.status()).isEqualTo(401);
            assertThat(capture.messages()).isEmpty();
        }
    }

    /// An audit line carries the id of its request, so lines of two nodes about one request can be matched.
    @Test
    void managementAuditLines_carryTheRequestId() {
        try (var capture = LogCapture.capture(AUDIT_LOGGER, Level.DEBUG, false)) {
            server(authenticated(AuthorizationRole.OPERATOR)).onHttpForwardRequest(forwardRequest());
            refusingServer(SecurityError.INVALID_API_KEY).onHttpForwardRequest(forwardRequest());

            assertThat(capture.messages()).anyMatch(line -> line.startsWith("MGMT_ACCESS requestId=req-1983 principal="))
                                          .anyMatch(line -> line.startsWith("AUTH_FAILURE requestId=req-1983 "));
        }
    }

    private String forcedShutdownMessage(String principalName) {
        var worker = NodeId.nodeId("worker-1").unwrap();
        var warnings = new java.util.concurrent.CopyOnWriteArrayList<OperatorWarning>();
        var artifact = Artifact.artifact("org.example:slice-a:1.0.0").unwrap();
        var floor = NodeLifecycleRoutes.SliceFloor.sliceFloor((target, _) -> java.util.List.of(new SliceOwnershipQuery.DrainRefusal(target, artifact, 1L, 2)),
                                                              OperatorWarningSink.handingOffTo(warnings::add));

        fsm.onSwimHealthy(worker, 1L);
        fsm.onMemberDescriptor(org.pragmatica.consensus.net.NodeInfo.nodeInfo(worker,
                                                                              org.pragmatica.net.tcp.NodeAddress.nodeAddress("host-w", 6000).unwrap(),
                                                                              Map.of(org.pragmatica.consensus.net.NodeInfo.LABEL_ROLE, "worker")));
        var forced = HttpRequestContext.httpRequestContext("/api/v1/nodes/shutdown/worker-1",
                                                           "POST",
                                                           Map.of("force", java.util.List.of("true")),
                                                           Map.of(),
                                                           new byte[0],
                                                           "req-1983-audit");

        server(authenticatedAs(principalName, AuthorizationRole.ADMIN), floor, forced).onHttpForwardRequest(forwardRequest());

        assertThat(serializer.status()).as("the forced shutdown was admitted").isBetween(200, 299);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).until(() -> !warnings.isEmpty());
        assertThat(warnings).as("the forced breach raised its warning").hasSize(1);

        return warnings.getFirst().message();
    }

    private static SecurityContext authenticated(AuthorizationRole role) {
        return authenticatedAs("ops-alice", role);
    }

    private static SecurityContext authenticatedAs(String name, AuthorizationRole role) {
        return SecurityContext.securityContext(name, java.util.Set.of(), role).unwrap();
    }

    private static HttpForwardRequest forwardRequest() {
        return forwardRequest(SENDER, "req-1983");
    }

    private static HttpForwardRequest forwardRequest(NodeId sender, String requestId) {
        return new HttpForwardRequest(sender, "corr-1983", requestId, new byte[] {1}, Pipeline.MANAGEMENT, HEALTHY_BUDGET_MILLIS);
    }

    private ManagementServerImpl server(SecurityContext validated) {
        return pushServer(Result.success(Authenticated.authenticated(validated)));
    }

    private ManagementServerImpl refusingServer(Cause refusal) {
        return pushServer(refusal.result());
    }

    private ManagementServerImpl pushServer(Result<Authenticated> validation) {
        return server(validation,
                      NodeLifecycleRoutes.SliceFloor.sliceFloor((_, _) -> java.util.List.of(), OperatorWarningSink.logOnly()),
                      HttpRequestContext.httpRequestContext(PUSH_PATH, "PUT", Map.of(), Map.of(), new byte[] {1, 2, 3}, "req-1983"));
    }

    private ManagementServerImpl server(SecurityContext validated,
                                        NodeLifecycleRoutes.SliceFloor floor,
                                        HttpRequestContext forwarded) {
        return server(Result.success(Authenticated.authenticated(validated)), floor, forwarded);
    }

    private ManagementServerImpl server(Result<Authenticated> validation,
                                        NodeLifecycleRoutes.SliceFloor floor,
                                        HttpRequestContext forwarded) {
        var node = mock(ManageableNode.class);
        var appHttpServer = mock(AppHttpServer.class);
        var maven = mock(MavenProtocolHandler.class);
        var validator = mock(SecurityValidator.class);

        when(appHttpServer.httpRoutePublisher()).thenReturn(Option.none());
        when(node.self()).thenReturn(SELF);
        // a real node answers an Option, never null; the drain and shutdown route reads it (#3348): a leader other than the targeted worker
        when(node.leader()).thenReturn(Option.some(SENDER));
        when(node.appHttpServer()).thenReturn(appHttpServer);
        when(node.clusterTopologyManager()).thenReturn(Option.none());
        when(node.consumerGroupCoordinator()).thenReturn(ConsumerGroupCoordinator.noOp());
        when(node.consumerGroupRegistry()).thenReturn(ConsumerGroupRegistry.consumerGroupRegistry());
        when(node.streamNamespacesService()).thenReturn(mock(StreamNamespacesService.class));
        when(node.hasCompleteClusterView()).thenReturn(true);
        when(node.membershipFsm()).thenReturn(fsm);
        when(node.coreNodeIds()).thenReturn(Set.of(SELF));
        var kv = mock(org.pragmatica.cluster.state.kvstore.KVStore.class);

        when(kv.get(org.mockito.ArgumentMatchers.any())).thenReturn(Option.none());
        when(node.kvStore()).thenReturn(kv);
        when(node.mavenProtocolHandler()).thenReturn(maven);
        when(maven.handlePut(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(Promise.success(new MavenResponse(201, "text/plain", "created".getBytes())));
        when(validator.validate(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(validation);
        when(validator.context(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenCallRealMethod();

        return new ManagementServerImpl(0,
                                        () -> node,
                                        mock(EntityCheckpointDriver.class),
                                        mock(AlertManager.class),
                                        mock(ObservabilityConfigRegistry.class),
                                        mock(InvocationTraceStore.class),
                                        mock(LogLevelRegistry.class),
                                        Option.none(),
                                        mock(ScheduledTaskRegistry.class),
                                        mock(ScheduledTaskManager.class),
                                        mock(SliceInvoker.class),
                                        mock(ScheduledTaskStateRegistry.class),
                                        Option.none(),
                                        validator,
                                        true,
                                        Map::of,
                                        Option.none(),
                                        Option.none(),
                                        HttpProtocol.H1,
                                        ForwardingTimeouts.forwardingTimeouts(),
                                        Option.some(network),
                                        Option.some(serializer),
                                        Option.some(new StubDeserializer(forwarded)),
                                        NodeLifecycleRoutes.DrainPort.none(),
                                        floor);
    }

    private static final class RecordingClusterNetwork implements ClusterNetwork {
        @Override public <M extends ProtocolMessage> Unit broadcast(M message) {return unit();}
        @Override public void connect(NetworkServiceMessage.ConnectNode connectNode) {}
        @Override public void disconnect(NetworkServiceMessage.DisconnectNode disconnectNode) {}
        @Override public void listNodes(NetworkServiceMessage.ListConnectedNodes listConnectedNodes) {}
        @Override public void handleSend(NetworkServiceMessage.Send send) {}
        @Override public void handleBroadcast(NetworkServiceMessage.Broadcast broadcast) {}
        @Override public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message) {return Promise.success(new WriteOutcome.Sent(nodeId));}

        @Override
        public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message, TimeSpan offlineTtl) {
            return send(nodeId, message);
        }
        @Override public Promise<Unit> start() {return Promise.unitPromise();}
        @Override public Promise<Unit> stop() {return Promise.unitPromise();}
        @Override public int connectedNodeCount() {return 1;}
        @Override public Set<NodeId> connectedPeers() {return Set.of(SENDER);}
        @Override public Option<Server> server() {return Option.none();}
    }

    /// Keeps the `HttpResponseData` the owner encodes for the sender: the status is what the test reads.
    private static final class CapturingSerializer implements Serializer {
        private volatile HttpResponseData captured;

        int status() {
            assertThat(captured).as("the owner answered the forwarded request").isNotNull();

            return captured.statusCode();
        }

        @Override public <T> void write(ByteBuf byteBuf, T object) {}

        @Override
        public <T> byte[] encode(T value) {
            if (value instanceof HttpResponseData data) {
                captured = data;
            }

            return new byte[] {2};
        }
    }

    private static final class StubDeserializer implements Deserializer {
        private final HttpRequestContext context;

        StubDeserializer(HttpRequestContext context) {
            this.context = context;
        }

        @Override public <T> T read(ByteBuf byteBuf) {return null;}

        @Override
        @SuppressWarnings("unchecked")
        public <T> T decode(byte[] bytes) {return (T) context;}
    }
}
