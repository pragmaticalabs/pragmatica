// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

import org.pragmatica.aether.invoke.InvocationAdmission;
import org.pragmatica.aether.slice.RateGuardError;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.AuthSchemes;
import org.pragmatica.aether.config.JwtConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.SecurityMode;
import org.pragmatica.aether.config.UploadConfig;
import org.pragmatica.aether.config.TimeoutsConfig.ForwardingTimeouts;
import org.pragmatica.aether.http.fsm.AppHttpContext;
import org.pragmatica.aether.http.fsm.AppHttpEvents;
import org.pragmatica.aether.http.fsm.AppHttpState;
import org.pragmatica.aether.update.DeploymentManager;
import org.pragmatica.aether.update.DeploymentManager.ActiveRouting;
import org.pragmatica.aether.update.VersionRouting;
import org.pragmatica.aether.http.HttpRoutePublisher.LocalResolution;
import org.pragmatica.aether.http.HttpRoutePublisher.LocalRouteInfo;
import org.pragmatica.aether.http.adapter.SliceRouter;
import org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardRequest;
import org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardResponse;
import org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardNotApplied;
import org.pragmatica.aether.http.forward.HttpForwardMessage.NotAppliedReason;
import org.pragmatica.aether.http.forward.AccessibilityFilter;
import org.pragmatica.aether.http.forward.ForwardError;
import org.pragmatica.aether.http.forward.HttpForwarder;
import org.pragmatica.aether.http.handler.HttpRequestContext;
import org.pragmatica.aether.http.handler.HttpResponseData;
import org.pragmatica.aether.http.handler.security.SecurityPolicy;
import org.pragmatica.aether.http.handler.security.SecurityContext;
import org.pragmatica.aether.http.handler.security.SecurityContextHolder;
import org.pragmatica.aether.http.security.AuditLog;
import org.pragmatica.aether.http.upload.IngestedRequest;
import org.pragmatica.aether.http.upload.UploadIngest;
import org.pragmatica.aether.http.upload.UploadIngestError;
import org.pragmatica.aether.http.security.SecurityError;
import org.pragmatica.aether.http.security.SecurityValidator;
import org.pragmatica.aether.invoke.InvocationContext;
import org.pragmatica.aether.metrics.invocation.InvocationMetricsCollector;
import org.pragmatica.aether.metrics.invocation.InvocationMetricsCollector.Origin;
import org.pragmatica.aether.metrics.invocation.InvocationMetricsCollector.Settlement;
import org.pragmatica.aether.metrics.observability.HttpRequestObserver;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.delegation.TaskGroup;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeclaredRouteKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.HttpNodeRouteKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeclaredRouteValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue;
import org.pragmatica.aether.slice.kvstore.RouteState;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.consensus.topology.TransportObservation;
import org.pragmatica.http.CommonContentType;
import org.pragmatica.http.HttpError;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.ProblemDetail;
import org.pragmatica.http.ProblemDetailJson;
import org.pragmatica.http.routing.MultipartError;
import org.pragmatica.http.routing.MultipartParser;
import org.pragmatica.http.routing.UploadSpec;
import org.pragmatica.http.server.BodyBounds;
import org.pragmatica.http.server.Disposition;
import org.pragmatica.http.server.HttpServer;
import org.pragmatica.http.server.HttpServerError;
import org.pragmatica.http.server.BodyRateLimit;
import org.pragmatica.http.server.HttpServerConfig;
import org.pragmatica.http.HttpRequest;
import org.pragmatica.http.server.ResponseWriter;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.parse.Number;
import org.pragmatica.storage.StorageInstance;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.Deadline;
import org.pragmatica.messaging.MessageReceiver;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.utility.warning.OperatorWarnings;
import org.pragmatica.net.tcp.ClientAuthPolicy;
import org.pragmatica.net.tcp.QuicSslContextFactory;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.net.tcp.security.CertificateBundle;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.statemachine.Fsm;

import io.netty.channel.EventLoopGroup;
import io.netty.handler.codec.http3.Http3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.aether.http.AppHttpServerAdapter.SecurityStatusMessage.securityStatusMessage;
import static org.pragmatica.lang.Unit.unit;


public interface AppHttpServer {
    Unit setInvocationAdmission(org.pragmatica.aether.invoke.InvocationAdmission admission);
    Promise<Unit> start();
    Promise<Unit> stop();
    Promise<Unit> rotateCertificate(CertificateBundle newBundle);

    /// Binds the operator-event sink for certificate-rotation refusals and the upload node-cap saturation (and their recoveries).
    @Contract
    void setOperatorWarningSink(OperatorWarningSink sink);

    /// Binds the node's `content` storage instance, where `[app-http.upload] streaming_ingest` writes upload bodies (U2).
    /// Until it is bound, or with the flag off, upload routes aggregate their bodies as before.
    @Contract
    void setUploadStorage(StorageInstance contentStorage);

    Option<Integer> boundPort();

    @Contract
    void onNodeRoutesPut(ValuePut<NodeRoutesKey, NodeRoutesValue> valuePut);

    @Contract
    void onNodeRoutesRemove(ValueRemove<NodeRoutesKey, NodeRoutesValue> valueRemove);

    /// A committed declared-route row (#3389): the node's read-only view of the table answers a request no route resolves for.
    /// The default is for servers that keep none (test doubles).
    @Contract
    default void onDeclaredRoutePut(ValuePut<DeclaredRouteKey, DeclaredRouteValue> valuePut) {}

    /// A committed removal of a declared-route row (#3389).
    @Contract
    default void onDeclaredRouteRemove(ValueRemove<DeclaredRouteKey, DeclaredRouteValue> valueRemove) {}

    @MessageReceiver
    @Contract
    void onHttpForwardRequest(HttpForwardRequest request);

    @MessageReceiver
    @Contract
    void onHttpForwardResponse(HttpForwardResponse response);

    /// A target's answer that a request this node forwarded was refused before dispatch (#2244 F1). The default
    /// drops it, for implementations that never forward.
    @MessageReceiver
    @Contract
    default void onHttpForwardNotApplied(HttpForwardNotApplied notApplied) {}

    @Contract
    void rebuildRouter();

    boolean isRouteReady();

    /// The route table this node currently serves from (local routes plus remote routes seen in the KV); empty outside
    /// `RouteReady`/`CertRotating`. The default is for servers that keep none (test doubles).
    default RouteTable currentRouteTable() {
        return RouteTable.empty();
    }

    @Contract
    void onQuorumStateChange(ClusterStateNotification notification);

    @MessageReceiver
    @Contract
    void onNodeRemoved(MembershipDecision.NodeRemoved nodeRemoved);

    org.pragmatica.lang.Unit onNodeDeparture(NodeId node);

    @MessageReceiver
    @Contract
    void onNodeDecommissioned(MembershipDecision.NodeDecommissioned nodeDecommissioned);

    // Self-shutdown cleanup hook: kept on TransportObservation stream because self-shutdown is not a cluster decision.
    @MessageReceiver
    @Contract
    void onSelfShutdown(TransportObservation.SelfShutdown selfShutdown);

    Option<HttpForwarder> httpForwarder();
    Option<HttpRoutePublisher> httpRoutePublisher();

    static AppHttpServer appHttpServer(AppHttpConfig config,
                                       ForwardingTimeouts forwardingTimeouts,
                                       NodeId selfNodeId,
                                       HttpRouteRegistry routeRegistry,
                                       Option<HttpRoutePublisher> httpRoutePublisher,
                                       Option<ClusterNetwork> clusterNetwork,
                                       Option<Serializer> serializer,
                                       Option<Deserializer> deserializer,
                                       Option<TlsConfig> tls,
                                       Option<InvocationMetricsCollector> metricsCollector,
                                       Option<EventLoopGroup> bossGroup,
                                       Option<EventLoopGroup> workerGroup,
                                       Option<DeploymentManager> strategyCoordinator) {
        return appHttpServer(config,
                             forwardingTimeouts,
                             selfNodeId,
                             routeRegistry,
                             httpRoutePublisher,
                             clusterNetwork,
                             serializer,
                             deserializer,
                             tls,
                             metricsCollector,
                             bossGroup,
                             workerGroup,
                             strategyCoordinator,
                             Option.empty(),
                             Option.empty());
    }

    static AppHttpServer appHttpServer(AppHttpConfig config,
                                       ForwardingTimeouts forwardingTimeouts,
                                       NodeId selfNodeId,
                                       HttpRouteRegistry routeRegistry,
                                       Option<HttpRoutePublisher> httpRoutePublisher,
                                       Option<ClusterNetwork> clusterNetwork,
                                       Option<Serializer> serializer,
                                       Option<Deserializer> deserializer,
                                       Option<TlsConfig> tls,
                                       Option<InvocationMetricsCollector> metricsCollector,
                                       Option<EventLoopGroup> bossGroup,
                                       Option<EventLoopGroup> workerGroup,
                                       Option<DeploymentManager> strategyCoordinator,
                                       Option<HttpRequestObserver> requestObserver) {
        return appHttpServer(config,
                             forwardingTimeouts,
                             selfNodeId,
                             routeRegistry,
                             httpRoutePublisher,
                             clusterNetwork,
                             serializer,
                             deserializer,
                             tls,
                             metricsCollector,
                             bossGroup,
                             workerGroup,
                             strategyCoordinator,
                             requestObserver,
                             Option.empty());
    }

    static AppHttpServer appHttpServer(AppHttpConfig config,
                                       ForwardingTimeouts forwardingTimeouts,
                                       NodeId selfNodeId,
                                       HttpRouteRegistry routeRegistry,
                                       Option<HttpRoutePublisher> httpRoutePublisher,
                                       Option<ClusterNetwork> clusterNetwork,
                                       Option<Serializer> serializer,
                                       Option<Deserializer> deserializer,
                                       Option<TlsConfig> tls,
                                       Option<InvocationMetricsCollector> metricsCollector,
                                       Option<EventLoopGroup> bossGroup,
                                       Option<EventLoopGroup> workerGroup,
                                       Option<DeploymentManager> strategyCoordinator,
                                       Option<HttpRequestObserver> requestObserver,
                                       Option<Fn1<Result<NodeId>, TaskGroup>> taskGroupOwnerResolver) {
        return appHttpServer(config,
                             forwardingTimeouts,
                             selfNodeId,
                             routeRegistry,
                             httpRoutePublisher,
                             clusterNetwork,
                             serializer,
                             deserializer,
                             tls,
                             metricsCollector,
                             bossGroup,
                             workerGroup,
                             strategyCoordinator,
                             requestObserver,
                             taskGroupOwnerResolver,
                             AccessibilityFilter.IDENTITY);
    }

    static AppHttpServer appHttpServer(AppHttpConfig config,
                                       ForwardingTimeouts forwardingTimeouts,
                                       NodeId selfNodeId,
                                       HttpRouteRegistry routeRegistry,
                                       Option<HttpRoutePublisher> httpRoutePublisher,
                                       Option<ClusterNetwork> clusterNetwork,
                                       Option<Serializer> serializer,
                                       Option<Deserializer> deserializer,
                                       Option<TlsConfig> tls,
                                       Option<InvocationMetricsCollector> metricsCollector,
                                       Option<EventLoopGroup> bossGroup,
                                       Option<EventLoopGroup> workerGroup,
                                       Option<DeploymentManager> strategyCoordinator,
                                       Option<HttpRequestObserver> requestObserver,
                                       Option<Fn1<Result<NodeId>, TaskGroup>> taskGroupOwnerResolver,
                                       AccessibilityFilter accessibilityFilter) {
        return new AppHttpServerAdapter(config,
                                        forwardingTimeouts,
                                        selfNodeId,
                                        routeRegistry,
                                        httpRoutePublisher,
                                        clusterNetwork,
                                        serializer,
                                        deserializer,
                                        tls,
                                        metricsCollector,
                                        bossGroup,
                                        workerGroup,
                                        strategyCoordinator,
                                        requestObserver,
                                        taskGroupOwnerResolver,
                                        accessibilityFilter);
    }
}

class AppHttpServerAdapter implements AppHttpServer {
    private static final Logger log = LoggerFactory.getLogger(AppHttpServerAdapter.class);

    private final TlsRotation tlsRotation = TlsRotation.tlsRotation("app-http");
    private final AppHttpConfig config;
    private final NodeId selfNodeId;
    private final HttpRouteRegistry routeRegistry;
    private final Option<HttpRoutePublisher> httpRoutePublisher;
    private final Option<ClusterNetwork> clusterNetwork;
    private final Option<Serializer> serializer;
    private final Option<Deserializer> deserializer;
    private final SecurityValidator securityValidator;
    private final Option<TlsConfig> tls;
    private final Option<InvocationMetricsCollector> metricsCollector;
    private final Option<EventLoopGroup> bossGroup;
    private final Option<EventLoopGroup> workerGroup;
    private final Option<DeploymentManager> strategyCoordinator;
    private final Option<HttpRequestObserver> requestObserver;
    private final Option<HttpForwarder> httpForwarder;
    private final AppHttpContext context;
    private final TimeSpan requestBudget;
    private final UploadAdmission uploadAdmission;

    private final AtomicReference<Option<UploadIngest>> uploadIngest = new AtomicReference<>(Option.none());

    private volatile PartLimitExecutor partLimitExecutor = PartLimitExecutor.partLimitExecutor();

    private final AtomicReference<OperatorWarningSink> warningSink = new AtomicReference<>(OperatorWarningSink.logOnly());

    private volatile org.pragmatica.aether.invoke.InvocationAdmission invocationAdmission = org.pragmatica.aether.invoke.InvocationAdmission.open();

    private volatile boolean quorumEstablished;

    @Override
    public Unit setInvocationAdmission(org.pragmatica.aether.invoke.InvocationAdmission admission) {
        this.invocationAdmission = admission;

        return Unit.unit();
    }

    private final AtomicLong routeNotReadyRejections = new AtomicLong();
    /// #3389: this node's read-only view of the declared-route table, the one source `answerNoRouteFound` reads. A worker's replica
    /// carries the rows too (ReplicaFilter does not exclude the key), so a worker answers as a core does.
    private final DeclaredRouteView declaredRoutes = DeclaredRouteView.declaredRouteView();

    /// #1456 test seam: runs between the bind completing and the just-bound server being published to
    /// the FSM, so a test can hold a start inside that window and call `stop()` there. The window is
    /// sub-millisecond in production, which is why the race is only reachable deterministically from
    /// here. No-op unless a test installs a hook.
    private volatile Runnable beforePublish = () -> {};

    /// #3952 test seam: runs after a rotation bound its new listeners and before it reports them to the FSM, so a test
    /// can land `stop()` (or a quorum drop) in that window by program order instead of by a timing guess. No-op unless
    /// a test installs a hook.
    private volatile Runnable beforeRotationReport = () -> {};

    /// #3952 test seam: runs after the rotation report was dispatched and before its verdict is read, so a test can
    /// land a stop and a restart in the window between the two. No-op unless a test installs a hook.
    private volatile Consumer<AppHttpContext> afterRotationReport = _ -> {};

    AppHttpServerAdapter(AppHttpConfig config,
                         ForwardingTimeouts forwardingTimeouts,
                         NodeId selfNodeId,
                         HttpRouteRegistry routeRegistry,
                         Option<HttpRoutePublisher> httpRoutePublisher,
                         Option<ClusterNetwork> clusterNetwork,
                         Option<Serializer> serializer,
                         Option<Deserializer> deserializer,
                         Option<TlsConfig> tls,
                         Option<InvocationMetricsCollector> metricsCollector,
                         Option<EventLoopGroup> bossGroup,
                         Option<EventLoopGroup> workerGroup,
                         Option<DeploymentManager> strategyCoordinator,
                         Option<HttpRequestObserver> requestObserver,
                         Option<Fn1<Result<NodeId>, TaskGroup>> taskGroupOwnerResolver,
                         AccessibilityFilter accessibilityFilter) {
        this.config = config;
        this.selfNodeId = selfNodeId;
        this.routeRegistry = routeRegistry;
        this.httpRoutePublisher = httpRoutePublisher;
        this.clusterNetwork = clusterNetwork;
        this.serializer = serializer;
        this.deserializer = deserializer;
        this.securityValidator = buildSecurityValidator(config);
        this.tls = tls;
        this.metricsCollector = metricsCollector;
        this.bossGroup = bossGroup;
        this.workerGroup = workerGroup;
        this.strategyCoordinator = strategyCoordinator;
        this.requestObserver = requestObserver;
        this.httpForwarder = buildHttpForwarder(selfNodeId,
                                                routeRegistry,
                                                clusterNetwork,
                                                serializer,
                                                deserializer,
                                                forwardingTimeouts,
                                                taskGroupOwnerResolver,
                                                accessibilityFilter);
        this.context = buildContext(selfNodeId, this::computeRouteTable, () -> quorumEstablished);
        this.requestBudget = forwardingTimeouts.requestBudget();
        this.uploadAdmission = UploadAdmission.uploadAdmission(config.upload(),
                                                               this::uploadNodeCapSaturated,
                                                               this::uploadNodeCapRestored,
                                                               this::uploadByteBudgetExhausted,
                                                               this::uploadByteBudgetRestored);
    }

    private record FsmAndContext(Fsm<AppHttpState, ClusterFsmEvent> fsm, AppHttpContext context) {}

    private static AppHttpContext buildContext(NodeId selfNodeId,
                                               java.util.function.Supplier<RouteTable> routeTableSupplier,
                                               java.util.function.BooleanSupplier quorumEstablishedSupplier) {
        return buildFsmAndContext(selfNodeId, routeTableSupplier, quorumEstablishedSupplier).context();
    }

    private static FsmAndContext buildFsmAndContext(NodeId selfNodeId,
                                                    java.util.function.Supplier<RouteTable> routeTableSupplier,
                                                    java.util.function.BooleanSupplier quorumEstablishedSupplier) {
        var ctxHolder = new AtomicReference<AppHttpContext>();
        Function<Fsm<AppHttpState, ClusterFsmEvent>, AppHttpState> initialStateFactory = fsm -> buildContextAndStopped(fsm,
                                                                                                                       ctxHolder,
                                                                                                                       routeTableSupplier,
                                                                                                                       quorumEstablishedSupplier);
        var fsm = Fsm.fsm("app-http", selfNodeId.id(), initialStateFactory);

        return new FsmAndContext(fsm, ctxHolder.get());
    }

    private static AppHttpState buildContextAndStopped(Fsm<AppHttpState, ClusterFsmEvent> fsm,
                                                       AtomicReference<AppHttpContext> ctxHolder,
                                                       java.util.function.Supplier<RouteTable> routeTableSupplier,
                                                       java.util.function.BooleanSupplier quorumEstablishedSupplier) {
        var ctx = new AppHttpContext(fsm, routeTableSupplier, quorumEstablishedSupplier);

        ctxHolder.set(ctx);

        return ctx.stopped();
    }

    /// The `NONE` arm may install `permitAllValidator` only because `handleRequestInScope` refuses
    /// every auth-requiring policy with `NO_VALIDATOR_CONFIGURED` before the validator is consulted;
    /// the `JWT` arm has no such pre-check, so its no-config fallback must itself deny (#888).
    private static SecurityValidator buildSecurityValidator(AppHttpConfig config) {
        return switch (config.securityMode()) {
            case API_KEY -> SecurityValidator.apiKeyValidator(config.apiKeys());
            case JWT -> config.jwtConfig().map(SecurityValidator::jwtValidator).or(() -> jwtModeWithoutConfigValidator(config.enabled()));
            case NONE -> SecurityValidator.permitAllValidator();
        };
    }

    /// #888: `security_mode = "jwt"` with no `[app-http] jwks_url` used to fall back to
    /// `permitAllValidator`, which has no policy switch and hands EVERY caller a context holding
    /// `Role.ADMIN` + `Role.SERVICE` — so `role:admin` routes were served to anonymous requests, a
    /// state strictly MORE permissive than `security_mode = "none"`. A JWT node that cannot verify a
    /// token must refuse everything a token would have gated: `denyUnlessPublicValidator` serves
    /// `public` routes with an empty context and answers `401 NO_VALIDATOR_CONFIGURED` to the rest.
    ///
    /// Logged at ERROR, not WARN (#902 review ruling): the operator declared `jwt` and nothing can
    /// verify a token, so every non-public route on this node will answer `401` -- a declared-intent
    /// contradiction, not a degraded default. Only logged for a server that will actually serve:
    /// the validator is built at construction, before `start()` consults `enabled()`, and a disabled
    /// server refuses nothing. Pinned by `AppHttpServerJwtMissingConfigLogTest`.
    private static SecurityValidator jwtModeWithoutConfigValidator(boolean serverEnabled) {
        if (serverEnabled) {
            log.error(JWT_MISSING_CONFIG_MESSAGE);
        }

        return SecurityValidator.denyUnlessPublicValidator();
    }

    private static final String JWT_MISSING_CONFIG_MESSAGE = "[app-http] security_mode = \"jwt\" but [app-http] jwks_url is missing:"
                                                           + " no JWT configuration is present, so every non-public app route on this"
                                                           + " node will be REFUSED with 401. Set jwks_url (and issuer/audience) or"
                                                           + " change security_mode, then restart the node (#888).";

    private static Option<HttpForwarder> buildHttpForwarder(NodeId selfNodeId,
                                                            HttpRouteRegistry routeRegistry,
                                                            Option<ClusterNetwork> clusterNetwork,
                                                            Option<Serializer> serializer,
                                                            Option<Deserializer> deserializer,
                                                            ForwardingTimeouts forwardingTimeouts,
                                                            Option<Fn1<Result<NodeId>, TaskGroup>> taskGroupOwnerResolver,
                                                            AccessibilityFilter accessibilityFilter) {
        var resolver = taskGroupOwnerResolver.or(HttpForwarder.UNASSIGNED_RESOLVER);

        return clusterNetwork.flatMap(net -> serializer.flatMap(ser -> deserializer.map(des -> HttpForwarder.httpForwarder(selfNodeId,
                                                                                                                           routeRegistry,
                                                                                                                           net,
                                                                                                                           ser,
                                                                                                                           des,
                                                                                                                           forwardingTimeouts.appTimeout(),
                                                                                                                           forwardingTimeouts.retryDelay()
                                                                                                                                             .millis(),
                                                                                                                           forwardingTimeouts.maxRetries(),
                                                                                                                           java.util.Set::of,
                                                                                                                           resolver,
                                                                                                                           HttpForwarder.NO_LEADER_RESOLVER,
                                                                                                                           accessibilityFilter))));
    }

    @Override
    public Option<HttpForwarder> httpForwarder() {
        return httpForwarder;
    }

    @Override
    public Option<HttpRoutePublisher> httpRoutePublisher() {
        return httpRoutePublisher;
    }

    @Override
    public Promise<Unit> start() {
        if (!config.enabled()) {
            log.info("App HTTP server is disabled");

            return Promise.success(unit());
        }

        verifyRouteTableSupplierWired(routeRegistry, context);
        log.info("Starting App HTTP server on port {} (protocol: {})", config.port(), config.httpProtocol());
        context.dispatch(new AppHttpEvents.StartRequested());
        var protocol = config.httpProtocol();
        var startPromise = protocol.includesH1()
                           ? startH1Server().flatMap(_ -> protocol.includesH3()
                                                          ? startH3Server()
                                                          : Promise.success(unit()))
                           : startH3Server();
        // #3991: a MAP stage, not an `onSuccess` observer: an observer runs concurrently with whoever awaits this promise, so a caller
        // registering a route the moment start() resolved raced the start's own first route-table publish and could see it install a
        // snapshot already holding that route. As a stage, "start() resolved" implies "the first route-table publish has happened"
        // (the same pattern as AetherNode's #644 stage).
        return startPromise.map(_ -> onStartCompleted());
    }

    @Contract
    @SuppressWarnings("JBCT-EX-01")
    static void verifyRouteTableSupplierWired(HttpRouteRegistry routeRegistry, AppHttpContext context) {
        java.util.Objects.requireNonNull(routeRegistry, "routeRegistry must be wired before AppHttpServer.start()");
        java.util.Objects.requireNonNull(context, "AppHttpContext must be wired before AppHttpServer.start()");
        java.util.Objects.requireNonNull(context.routeTableSupplier(),
                                         "context.routeTableSupplier must be wired before AppHttpServer.start()");
        if (context.routeTableSupplier() == AppHttpContext.EMPTY_ROUTE_TABLE_SENTINEL) {
            throw new IllegalStateException("AppHttpServer.start(): routeTableSupplier is the default "
                                           + "RouteTable::empty sentinel — RouteRegistry wiring missed");
        }
    }

    private Unit onStartCompleted() {
        publishRouteTable();

        return unit();
    }

    private Promise<Unit> startH1Server() {
        var serverConfig = buildServerConfig();
        java.util.function.BiConsumer<org.pragmatica.http.HttpRequest, org.pragmatica.http.server.ResponseWriter> handler = config.httpProtocol() == HttpProtocol.BOTH
                                                                                                                            ? this::handleRequestWithAltSvc
                                                                                                                            : this::handleRequest;
        var serverPromise = bossGroup.flatMap(bg -> workerGroup.map(wg -> HttpServer.httpServer(serverConfig,
                                                                                                handler,
                                                                                                bg,
                                                                                                wg)))
                                     .or(HttpServer.httpServer(serverConfig, handler));

        return serverPromise.map(this::holdAtPublishGate)
                            .map(this::registerStartedH1Server)
                            .onFailure(cause -> log.error("Failed to start App HTTP server on port {}: {}",
                                                          config.port(),
                                                          cause.message()));
    }

    /// Test seam: replaces the part-limit executor, so a test can make it small enough to fill.
    @Contract
    void usePartLimitExecutorForTest(PartLimitExecutor executor) {
        partLimitExecutor = executor;
    }

    /// Test seam: the node's upload admission, to read its counts.
    UploadAdmission uploadAdmissionForTest() {
        return uploadAdmission;
    }

    /// #1456 test seam — see [#beforePublish].
    @Contract
    void beforePublishForTest(Runnable hook) {
        beforePublish = hook;
    }

    /// #3952 test seam — see [#beforeRotationReport].
    @Contract
    void beforeRotationReportForTest(Runnable hook) {
        beforeRotationReport = hook;
    }

    /// #3952 test seam — see [#afterRotationReport].
    @Contract
    void afterRotationReportForTest(Consumer<AppHttpContext> hook) {
        afterRotationReport = hook;
    }

    private HttpServer holdAtPublishGate(HttpServer server) {
        beforePublish.run();

        return server;
    }

    private Promise<Unit> startH3Server() {
        // #2310: the h3 ALPN token, without which no HTTP/3 client completes the QUIC handshake
        var quicTls = tls.map(cfg -> QuicSslContextFactory.createServer(cfg,
                                                                        ClientAuthPolicy.NOT_REQUESTED,
                                                                        Http3.supportedApplicationProtocols()))
                         .or(QuicSslContextFactory.createSelfSignedServer(Http3.supportedApplicationProtocols()));
        // A QUIC context that cannot be built refuses the start (fail closed). A BIND failure of the HTTP/3 listener is
        // non-fatal only when HTTP/1.1 also serves (BOTH); with HTTP/3 as the only app protocol it would leave the node
        // running with no app listener at all, so it is propagated.
        return quicTls.fold(cause -> quicTlsRefused(cause),
                            context -> tolerateBindFailureWhenH1Serves(startH3WithSslContext(context)));
    }

    private Promise<Unit> tolerateBindFailureWhenH1Serves(Promise<Unit> h3Start) {
        return config.httpProtocol()
                     .includesH1()
               ? h3Start.recover(AppHttpServerAdapter::logH3DisabledAndReturnUnit)
               : h3Start;
    }

    private Promise<Unit> quicTlsRefused(Cause cause) {
        var failure = new HttpServerError.TlsFailed("app-http-h3", config.port(), cause);

        log.error("HTTP server 'app-http-h3' will not start: {}", failure.message());

        return failure.promise();
    }

    private static Unit logH3DisabledAndReturnUnit(Cause cause) {
        log.warn("H3 disabled after start failure, continuing H1-only: {}", cause.message());

        return unit();
    }

    private Promise<Unit> startH3WithSslContext(io.netty.handler.codec.quic.QuicSslContext quicSslContext) {
        var serverConfig = serverConfig("app-http-h3", config).withClassifier(this::classify);
        var serverPromise = workerGroup.map(wg -> HttpServer.http3Server(serverConfig,
                                                                         quicSslContext,
                                                                         this::handleRequest,
                                                                         wg))
                                       .or(HttpServer.http3Server(serverConfig, quicSslContext, this::handleRequest));

        return serverPromise.map(this::registerStartedH3Server)
                            .onFailure(cause -> log.error("Failed to start App HTTP/3 server on port {}: {}",
                                                          config.port(),
                                                          cause.message()));
    }

    private void handleRequestWithAltSvc(org.pragmatica.http.HttpRequest request,
                                         org.pragmatica.http.server.ResponseWriter response) {
        response.header("Alt-Svc", "h3=\":" + config.port() + "\"; ma=3600");
        handleRequest(request, response);
    }

    /// The operator-supplied identity for this listener, if `[app-http.tls]` is configured.
    ///
    /// Takes precedence over the cluster identity. Server-auth only by construction —
    /// [TlsConfig#server(java.nio.file.Path, java.nio.file.Path)] carries no client-auth trust — so a
    /// public client is never asked for a certificate it cannot have (#967).
    private Option<TlsConfig> appTls() {
        return config.tls()
                     .map(appTls -> TlsConfig.server(java.nio.file.Path.of(appTls.certPath()),
                                                     java.nio.file.Path.of(appTls.keyPath())));
    }

    private HttpServerConfig buildServerConfig() {
        var serverConfig = serverConfig("app-http", config).withClassifier(this::classify);
        // #967: never demand a client certificate from callers of a USER-facing listener. The node's
        // cluster TlsConfig is Mutual, so building this listener from it made every slice request
        // require a cluster-CA client cert — a certificate that, under `auto_generate`, is derived
        // from the cluster secret and never written to disk. See AppHttpConfig.tls() for the
        // operator-supplied identity that a public listener actually needs.
        return appTls().orElse(() -> tls.map(TlsConfig::serverAuthOnly))
                     .map(serverConfig::withTls)
                     .or(serverConfig);
    }

    private Unit registerStartedH1Server(HttpServer server) {
        log.info("App HTTP server started on port {} (HTTP/1.1)", server.port());
        context.dispatch(new AppHttpEvents.H1Ready(server));

        return unit();
    }

    private Unit registerStartedH3Server(HttpServer server) {
        log.info("App HTTP server started on port {} (HTTP/3 QUIC)", server.port());
        context.dispatch(new AppHttpEvents.H3Ready(server));

        return unit();
    }

    @Override
    public Promise<Unit> stop() {
        var servers = context.currentServers();

        context.dispatch(new AppHttpEvents.StopRequested());

        return context.stopServersAsync(servers.server(),
                                        servers.h3())
                      .onSuccessRun(() -> log.info("App HTTP server stopped"));
    }

    @Override
    public Promise<Unit> rotateCertificate(CertificateBundle newBundle) {
        if (!config.enabled()) {
            return Promise.success(unit());
        }

        log.info("Rotating app HTTP server TLS certificate");
        // The new TLS material is built before the running listeners are touched: a bundle that does not build is
        // refused and the current certificate keeps serving, instead of stopping the listeners and restarting them
        // without TLS.
        return tlsRotation.validate(newBundle,
                                    config.httpProtocol().includesH1(),
                                    config.httpProtocol().includesH3())
                          .fold(tlsRotation::<Unit> refuse,
                                _ -> rotateValidated(newBundle));
    }

    @Contract
    @Override
    public void setOperatorWarningSink(OperatorWarningSink sink) {
        warningSink.set(sink);
        tlsRotation.useSink(sink);
    }

    @Contract
    @Override
    public void setUploadStorage(StorageInstance contentStorage) {
        uploadIngest.set(Option.some(UploadIngest.uploadIngest(contentStorage,
                                                               config.upload().unclaimedTtl(),
                                                               config.upload().maxInFlightBytes())));
    }

    /// The node's upload cap was reached: one operator event for the episode, not one per refused request (the
    /// per-principal cap and the size and time refusals are client errors and raise nothing).
    private void uploadNodeCapSaturated() {
        OperatorWarnings.raise(log,
                               warningSink.get(),
                               OperatorWarningCode.UPLOAD_NODE_CAP_SATURATED,
                               selfNodeId.id(),
                               "Upload cap reached: this node holds {} concurrent uploads, the most [app-http.upload] max_concurrent allows; refusing new uploads with 429 until one finishes",
                               config.upload().maxConcurrent());
    }

    private void uploadNodeCapRestored() {
        OperatorWarnings.raise(log,
                               warningSink.get(),
                               OperatorWarningCode.UPLOAD_NODE_CAP_RESTORED,
                               selfNodeId.id(),
                               "Upload cap no longer reached: this node accepts new uploads again");
    }

    /// The node's in-flight byte budget was reached: one operator event for the episode, not one per refused request.
    private void uploadByteBudgetExhausted() {
        OperatorWarnings.raise(log,
                               warningSink.get(),
                               OperatorWarningCode.UPLOAD_BYTE_BUDGET_EXHAUSTED,
                               selfNodeId.id(),
                               "Upload byte budget reached: the uploads in flight on this node declare {} bytes, the most [app-http.upload] max_in_flight_size allows; refusing new uploads with 503 until some finish",
                               config.upload().maxInFlightBytes());
    }

    private void uploadByteBudgetRestored() {
        OperatorWarnings.raise(log,
                               warningSink.get(),
                               OperatorWarningCode.UPLOAD_BYTE_BUDGET_RESTORED,
                               selfNodeId.id(),
                               "Upload byte budget no longer reached: this node accepts new uploads again");
    }

    private Promise<Unit> rotateValidated(CertificateBundle newBundle) {
        var previous = context.currentServers();
        var currentRoutes = context.currentRoutes();

        context.dispatch(new AppHttpEvents.CertRotationRequested(newBundle));
        // #1612: a failed stop is logged and the restart goes ahead (ListenerStops.stoppedForRestart).
        return ListenerStops.stoppedForRestart(context.stopServersAsync(previous.server(),
                                                                        previous.h3()),
                                               log,
                                               "App HTTP listeners")
                            .flatMap(_ -> restartWithNewBundle(newBundle))
                            .flatMap(pair -> recordRotationApplied(pair, currentRoutes))
                            .mapToUnit()
                            .onSuccessRun(tlsRotation::applied);
    }

    /// A MAP stage, not an `onSuccess` observer: an observer runs concurrently with whoever awaits the rotation promise, so a
    /// caller reading `boundPort()` right after the rotation resolved could still see the old listener's port (#2152). As a stage,
    /// "the rotation resolved" implies "the new listeners are recorded".
    private Promise<AppHttpContext.ServerPair> recordRotationApplied(AppHttpContext.ServerPair pair,
                                                                     RouteTable currentRoutes) {
        beforeRotationReport.run();
        var report = new AppHttpEvents.CertRotationApplied(pair.server(), pair.h3(), currentRoutes);

        context.dispatch(report);
        afterRotationReport.accept(context);
        // A report that Stopped or Starting discarded closed the new pair: the certificate is not applied, so the
        // rotation must not resolve as applied (cert automation would otherwise record a rotation that never took effect).
        // The verdict is the report's own mark, written by the handler during the dispatch (#3952): reading the machine's
        // state here would see a later stop or restart instead of the state that handled this report.
        return report.wasDiscarded()
               ? AppHttpRotationError.General.ROTATION_DISCARDED.promise()
               : Promise.success(pair);
    }

    private Promise<AppHttpContext.ServerPair> restartWithNewBundle(CertificateBundle newBundle) {
        var protocol = config.httpProtocol();

        if (protocol.includesH1() && protocol.includesH3()) {
            return restartDualWithBundle(newBundle);
        }

        if (protocol.includesH1()) {
            return restartH1OnlyWithBundle(newBundle);
        }

        return restartH3OnlyWithBundle(newBundle);
    }

    private Promise<AppHttpContext.ServerPair> restartDualWithBundle(CertificateBundle newBundle) {
        var newTlsConfig = buildTlsFromBundle(newBundle);

        return restartH1WithTls(newTlsConfig).flatMap(serverOpt -> restartH3WithBundle(newBundle).map(h3Opt -> new AppHttpContext.ServerPair(serverOpt,
                                                                                                                                             h3Opt)));
    }

    private Promise<AppHttpContext.ServerPair> restartH1OnlyWithBundle(CertificateBundle newBundle) {
        var newTlsConfig = buildTlsFromBundle(newBundle);

        return restartH1WithTls(newTlsConfig).map(serverOpt -> new AppHttpContext.ServerPair(serverOpt,
                                                                                             Option.<HttpServer> none()));
    }

    private Promise<AppHttpContext.ServerPair> restartH3OnlyWithBundle(CertificateBundle newBundle) {
        return restartH3WithBundle(newBundle).map(h3Opt -> new AppHttpContext.ServerPair(Option.<HttpServer> none(),
                                                                                         h3Opt));
    }

    private Promise<Option<HttpServer>> restartH1WithTls(Option<TlsConfig> newTls) {
        var serverConfig = serverConfig("app-http", config).withClassifier(this::classify);
        var finalConfig = newTls.map(serverConfig::withTls).or(serverConfig);
        java.util.function.BiConsumer<HttpRequest, ResponseWriter> handler = config.httpProtocol() == HttpProtocol.BOTH
                                                                             ? this::handleRequestWithAltSvc
                                                                             : this::handleRequest;
        var serverPromise = bossGroup.flatMap(bg -> workerGroup.map(wg -> HttpServer.httpServer(finalConfig,
                                                                                                handler,
                                                                                                bg,
                                                                                                wg)))
                                     .or(HttpServer.httpServer(finalConfig, handler));

        return serverPromise.map(Option::some)
                            .onSuccessRun(() -> log.info("App HTTP/1.1 server restarted with new certificate"))
                            .onFailure(cause -> log.error("Failed to restart app HTTP/1.1 server: {}",
                                                          cause.message()));
    }

    private Promise<Option<HttpServer>> restartH3WithBundle(CertificateBundle newBundle) {
        var quicTls = QuicSslContextFactory.createServerFromBundle(newBundle,
                                                                   ClientAuthPolicy.NOT_REQUESTED,
                                                                   Http3.supportedApplicationProtocols());

        return quicTls.onFailure(cause -> log.error("Failed to create QUIC SSL context for app server rotation: {}",
                                                    cause.message()))
                      .map(this::startH3WithSslContextReturningServer)
                      .or(() -> Promise.success(Option.<HttpServer> none()))
                      .recover(AppHttpServerAdapter::logH3RotationDisabledAndReturnNone);
    }

    private static Option<HttpServer> logH3RotationDisabledAndReturnNone(Cause cause) {
        log.warn("H3 rotation disabled after bind failure, keeping previous state: {}", cause.message());

        return Option.none();
    }

    private Promise<Option<HttpServer>> startH3WithSslContextReturningServer(io.netty.handler.codec.quic.QuicSslContext quicSslContext) {
        var serverConfig = serverConfig("app-http-h3", config).withClassifier(this::classify);
        var serverPromise = workerGroup.map(wg -> HttpServer.http3Server(serverConfig,
                                                                         quicSslContext,
                                                                         this::handleRequest,
                                                                         wg))
                                       .or(HttpServer.http3Server(serverConfig, quicSslContext, this::handleRequest));

        return serverPromise.map(Option::some);
    }

    private static Option<TlsConfig> buildTlsFromBundle(CertificateBundle newBundle) {
        var identity = new TlsConfig.Identity.FromProvider(newBundle.certificatePem(), newBundle.privateKeyPem());
        // #967: server-auth only, matching buildServerConfig(). Carrying the CA as clientAuth here
        // would re-arm ClientAuth.REQUIRE at the first certificate rotation.
        return Option.some(new TlsConfig.Server(identity, Option.<TlsConfig.Trust> none()));
    }

    @Override
    public Option<Integer> boundPort() {
        return context.boundPort();
    }

    @Override
    @Contract
    public void rebuildRouter() {
        publishRouteTable();
    }

    @Contract
    private void publishRouteTable() {
        context.publishRouteTable();
    }

    private RouteTable computeRouteTable() {
        var localRoutes = httpRoutePublisher.map(HttpRoutePublisher::allLocalRoutes).or(Set.of());
        var localIdentities = localRoutes.stream()
                                         .map(HttpNodeRouteKey::routeIdentity)
                                         .collect(java.util.stream.Collectors.toSet());
        var remoteRoutes = routeRegistry.allRoutes()
                                        .stream()
                                        .flatMap(route -> remoteView(route, localIdentities).stream())
                                        .toList();

        return RouteTable.routeTable(localRoutes, remoteRoutes);
    }

    /// #1678 (C1): a base this node also serves keeps, in the REMOTE view, the sibling shapes it does NOT serve, so a
    /// request for a sibling that lives only elsewhere is forwarded instead of answered 404 by a local sibling. When
    /// the publisher cannot name its shapes, the whole base is local, as before.
    private Option<HttpRouteRegistry.RouteInfo> remoteView(HttpRouteRegistry.RouteInfo route,
                                                           Set<String> localIdentities) {
        if (!localIdentities.contains(route.routeIdentity())) {
            return Option.some(route);
        }

        return httpRoutePublisher.flatMap(pub -> pub.localShapeKeys(route.httpMethod(),
                                                                    route.pathPrefix()))
                                 .flatMap(route::withoutShapeKeys);
    }

    @Override
    public boolean isRouteReady() {
        return context.isRouteReady() || httpRoutePublisher.isEmpty();
    }

    @Override
    public RouteTable currentRouteTable() {
        return context.currentRoutes();
    }

    @Override
    @Contract
    public void onQuorumStateChange(ClusterStateNotification notification) {
        if (notification.demoted()) {
            keepRoutingAsObserver();

            return;
        }

        var established = notification.state() == ClusterStateNotification.State.ACTIVE;

        quorumEstablished = established;
        if (established) {
            log.info("Quorum established — marking route sync complete");
            context.dispatch(new ClusterFsmEvent.QuorumEstablished());
            publishRouteTable();
        } else {
            log.warn("Quorum disappeared — quiescing app HTTP routing (split-brain protection)");
            context.dispatch(new ClusterFsmEvent.QuorumDisappeared());
        }
    }

    // #1790: leaving the electorate of a live quorum is not quorum loss. The node keeps applying
    // committed decisions as an observer, so its route registry stays current and quiescing would only
    // refuse requests it can forward. Routing and `quorumEstablished` are deliberately left untouched:
    // the drain's admission gate (InvocationAdmission DRAINING) is the one designed refusal. A genuine
    // quorum loss while observing arrives as a plain PASSIVE and quiesces through the branch above.
    @Contract
    private void keepRoutingAsObserver() {
        log.info("Demoted to observer of a live quorum — keeping app HTTP routing; drain admission gate governs refusal");
    }

    @Override
    @Contract
    public void onNodeRoutesPut(ValuePut<NodeRoutesKey, NodeRoutesValue> valuePut) {
        log.debug("NodeRoutesKey added, rebuilding router");
        publishRouteTable();
    }

    @Override
    @Contract
    public void onNodeRoutesRemove(ValueRemove<NodeRoutesKey, NodeRoutesValue> valueRemove) {
        log.debug("NodeRoutesKey removed, rebuilding router");
        publishRouteTable();
    }

    @Override
    @Contract
    public void onDeclaredRoutePut(ValuePut<DeclaredRouteKey, DeclaredRouteValue> valuePut) {
        declaredRoutes.onPut(valuePut);
    }

    @Override
    @Contract
    public void onDeclaredRouteRemove(ValueRemove<DeclaredRouteKey, DeclaredRouteValue> valueRemove) {
        declaredRoutes.onRemove(valueRemove);
    }

    // ---- The ingest gate: what the listener does with a request on its head, before any body byte is read ----
    /// Decides from the request HEAD alone, on HTTP/1.1 and HTTP/3 alike, in the order the handler decides it: the health
    /// check, route resolution, the effective policy, authentication and the role check. A request that fails any of them
    /// is answered at once, with the response the handler would have written, and its body is never read. A request that
    /// passes is bounded by its route's `max_size` (capped by `[app-http.upload] max_size_ceiling`) and, on an upload
    /// route, by a concurrency permit and the upload idle, minimum-rate and duration bounds.
    ///
    /// The handler validates again on dispatch (header-only, so repeating it is harmless): the classification's
    /// `SecurityContext` is not carried into dispatch.
    Disposition classify(HttpRequest head) {
        var method = head.method().name();
        var path = head.path();
        var normalizedPath = normalizePath(path);

        if (isHealthEndpoint(normalizedPath)) {
            return Disposition.aggregate(config.maxRequestSize());
        }

        var routeTable = context.currentRoutes();
        var local = httpRoutePublisher.flatMap(pub -> pub.resolveLocal(method, normalizedPath));
        var effectivePolicy = resolveEffectivePolicy(method, normalizedPath, routeTable, local);
        var requestId = head.requestId();

        if (requiresAuthentication(effectivePolicy) && config.securityMode() == SecurityMode.NONE) {
            return refuseWith(SecurityError.NO_VALIDATOR_CONFIGURED, path, requestId, method);
        }

        return securityValidator.context(toHttpRequestContext(head, requestId),
                                         effectivePolicy)
                                .flatMap(ctx -> enforceRoleIfRequired(ctx, effectivePolicy))
                                .fold(cause -> refuseWith(cause, path, requestId, method),
                                      ctx -> admit(ctx,
                                                   head,
                                                   uploadSpecOf(local, routeTable, method, normalizedPath),
                                                   servingArtifact(local, routeTable, method, normalizedPath),
                                                   path,
                                                   requestId));
    }

    private Disposition refuseWith(Cause cause, String path, String requestId, String method) {
        return Disposition.reject(response -> InvocationContext.runWithRequestId(requestId,
                                                                                 () -> handleSecurityFailure(response,
                                                                                                             cause,
                                                                                                             path,
                                                                                                             requestId,
                                                                                                             method)));
    }

    /// The ingest limits of the route that will serve the request: the local route's, else the strictest any serving node
    /// published for the remote one. A request no route matches has none (it will be answered 404 by the handler).
    private UploadSpec uploadSpecOf(Option<LocalResolution> local,
                                    RouteTable routeTable,
                                    String method,
                                    String normalizedPath) {
        return local.map(resolution -> resolution.route()
                                                 .uploadSpec())
                    .or(() -> findMatchingRemoteRoute(routeTable.remoteRoutes(),
                                                      method,
                                                      normalizedPath).map(HttpRouteRegistry.RouteInfo::uploadSpec)
                                                     .or(UploadSpec.NONE));
    }

    /// The artifact (`groupId:artifactId:version`) of the slice that will serve the request: the local route's, else the
    /// first, in coordinate order, of those that published the matching remote route. Its namespace is where a streamed
    /// upload is stored; every version of one slice shares it.
    private Option<String> servingArtifact(Option<LocalResolution> local,
                                           RouteTable routeTable,
                                           String method,
                                           String normalizedPath) {
        return local.map(resolution -> resolution.route()
                                                 .artifactCoord())
                    .orElse(() -> findMatchingRemoteRoute(routeTable.remoteRoutes(),
                                                          method,
                                                          normalizedPath).flatMap(AppHttpServerAdapter::publishingArtifact));
    }

    private static Option<String> publishingArtifact(HttpRouteRegistry.RouteInfo route) {
        return Option.from(route.securityBySource()
                                .keySet()
                                .stream()
                                .map(HttpRouteRegistry.RouteSource::artifact)
                                .sorted()
                                .findFirst());
    }

    /// An upload route streams its body into content storage when `[app-http.upload] streaming_ingest` is on and the
    /// node's content storage is bound (U2); otherwise it aggregates the body under a permit, as before.
    private Disposition admit(SecurityContext securityContext,
                              HttpRequest head,
                              UploadSpec spec,
                              Option<String> artifact,
                              String path,
                              String requestId) {
        if (!spec.upload()) {
            return Disposition.aggregate(effectiveMaxBytes(spec));
        }

        if (config.upload().streamingIngest()) {
            return uploadIngest.get()
                               .fold(() -> admitAggregate(securityContext, head, spec, path, requestId),
                                     ingest -> admitStream(ingest,
                                                           securityContext,
                                                           head,
                                                           spec,
                                                           artifact,
                                                           path,
                                                           requestId));
        }

        return admitAggregate(securityContext, head, spec, path, requestId);
    }

    private Disposition admitAggregate(SecurityContext securityContext,
                                       HttpRequest head,
                                       UploadSpec spec,
                                       String path,
                                       String requestId) {
        var maxBytes = effectiveMaxBytes(spec);

        return uploadAdmission.tryAcquire(securityContext.principal().value(),
                                          declaredBytes(head, maxBytes))
                              .fold(cause -> tooManyUploads(cause, path, requestId),
                                    release -> Disposition.aggregate(maxBytes,
                                                                     uploadBounds(spec),
                                                                     release));
    }

    /// Plans the streamed upload (its namespace's store, how its body is read), then takes its permit. A plan that cannot be
    /// made is answered on the headers: 400 for a multipart type without a boundary, else 503 `storage-unavailable`.
    private Disposition admitStream(UploadIngest ingest,
                                    SecurityContext securityContext,
                                    HttpRequest head,
                                    UploadSpec spec,
                                    Option<String> artifact,
                                    String path,
                                    String requestId) {
        return artifact.toResult(NO_SERVING_ARTIFACT)
                       .flatMap(coordinate -> ingest.plan(head, spec, coordinate))
                       .fold(cause -> refuseIngest(UploadIngestError.ingestError(cause),
                                                   path,
                                                   requestId),
                             plan -> streamUnderPermit(plan, securityContext, head, spec, path, requestId));
    }

    /// A streamed upload reserves, from the byte budget, the smaller of its declared length and what it holds in memory
    /// (its writes in flight and its fields budget, [UploadIngest.Plan#memoryBytes]); its limit is the route's (or the
    /// listener's) capped by the ceiling, with no in-memory bound.
    private Disposition streamUnderPermit(UploadIngest.Plan plan,
                                          SecurityContext securityContext,
                                          HttpRequest head,
                                          UploadSpec spec,
                                          String path,
                                          String requestId) {
        var maxBytes = streamMaxBytes(spec);

        return uploadAdmission.tryAcquire(securityContext.principal().value(),
                                          Math.min(declaredBytes(head, maxBytes),
                                                   plan.memoryBytes()))
                              .fold(cause -> tooManyUploads(cause, path, requestId),
                                    release -> Disposition.stream(maxBytes,
                                                                  uploadBounds(spec),
                                                                  plan.sink(release,
                                                                            this::handleRequest,
                                                                            (response, cause) -> refuseUpload(response,
                                                                                                              cause,
                                                                                                              path,
                                                                                                              requestId))));
    }

    private Disposition refuseIngest(UploadIngestError cause, String path, String requestId) {
        return Disposition.reject(response -> refuseUpload(response, cause, path, requestId));
    }

    @Contract
    private void refuseUpload(ResponseWriter response, UploadIngestError cause, String path, String requestId) {
        sendProblem(response, cause, cause.status(), HttpError.clientMessage(cause), path, requestId);
    }

    /// What an upload reserves from the byte budget: its `Content-Length` when it declares one that is a size, else the most
    /// the route accepts. A declared length over the route's limit reserves the limit (the gate refuses it 413 anyway).
    private static long declaredBytes(HttpRequest head, long maxBytes) {
        return head.headers()
                   .get("content-length")
                   .flatMap(value -> Number.parseLong(value.strip()).option())
                   .filter(length -> length >= 0)
                   .map(length -> Math.min(length, maxBytes))
                   .or(maxBytes);
    }

    /// `min(declared or the listener's `max_request_size`, ceiling)`: a streamed body is never held whole, so no in-memory
    /// bound applies.
    private long streamMaxBytes(UploadSpec spec) {
        var declared = spec.maxBodyBytes() > 0
                       ? spec.maxBodyBytes()
                       : config.maxRequestSize();

        return Math.min(declared,
                        config.upload().maxSizeCeiling());
    }

    /// `min(declared or the listener's `max_request_size`, ceiling, IN_MEMORY_LIMIT)`: the operator's ceiling caps what a
    /// slice declares, and no ceiling lifts a body past what one in-memory array can hold.
    private long effectiveMaxBytes(UploadSpec spec) {
        var declared = spec.maxBodyBytes() > 0
                       ? spec.maxBodyBytes()
                       : config.maxRequestSize();

        return Math.min(Math.min(declared,
                                 config.upload().maxSizeCeiling()),
                        IN_MEMORY_LIMIT);
    }

    private BodyBounds uploadBounds(UploadSpec spec) {
        var upload = config.upload();
        var maxDuration = spec.maxDurationMillis() > 0
                          ? TimeSpan.timeSpan(spec.maxDurationMillis()).millis()
                          : UploadConfig.DEFAULT_MAX_DURATION;

        return BodyBounds.bodyBounds(upload.idleTimeout(),
                                     BodyRateLimit.bodyRateLimit(upload.minBodyRate(),
                                                                 UploadConfig.RATE_WINDOW,
                                                                 UploadConfig.RATE_WINDOW),
                                     maxDuration);
    }

    /// 429 when a count cap refused the upload, 503 when the node's byte budget did: both say when to try again.
    private Disposition tooManyUploads(Cause cause, String path, String requestId) {
        var status = cause == UploadAdmission.BYTE_BUDGET
                     ? HttpStatus.SERVICE_UNAVAILABLE
                     : HttpStatus.TOO_MANY_REQUESTS;

        return Disposition.reject(response -> retryLater(response, status, cause, path, requestId));
    }

    private void retryLater(ResponseWriter response, HttpStatus status, Cause cause, String path, String requestId) {
        response.header("Retry-After", String.valueOf(UploadConfig.RETRY_AFTER_SECONDS));
        sendProblem(response, cause, status, HttpError.clientMessage(cause), path, requestId);
    }

    /// Package-private so the gate tests can dispatch a stored upload whose route or security changed after its head.
    @Contract
    void handleRequest(HttpRequest request, ResponseWriter response) {
        var requestId = request.requestId();

        InvocationContext.runWithRequestId(requestId, () -> handleRequestInScope(request, response, requestId));
    }

    private void handleRequestInScope(HttpRequest request, ResponseWriter response, String requestId) {
        var method = request.method().name();
        var path = request.path();

        log.trace("Received {} {} [{}]", method, path, requestId);
        var routeTable = context.currentRoutes();
        var normalizedPath = normalizePath(path);

        if (isHealthEndpoint(normalizedPath)) {
            sendHealthResponse(response, requestId);

            return;
        }
        // #1678 (v1670 R2-N4): ONE local resolution per request; the policy check and the dispatch below both read it.
        var local = httpRoutePublisher.flatMap(pub -> pub.resolveLocal(method, normalizedPath));
        var effectivePolicy = resolveEffectivePolicy(method, normalizedPath, routeTable, local);

        if (requiresAuthentication(effectivePolicy) && config.securityMode() == SecurityMode.NONE) {
            refuseDispatch(request, response, SecurityError.NO_VALIDATOR_CONFIGURED, path, requestId, method);

            return;
        }

        var httpContext = toHttpRequestContext(request, requestId);

        securityValidator.context(httpContext, effectivePolicy)
                         .flatMap(ctx -> enforceRoleIfRequired(ctx, effectivePolicy))
                         .apply(cause -> refuseDispatch(request, response, cause, path, requestId, method),
                                ctx -> dispatchAuthenticated(request,
                                                             response,
                                                             routeTable,
                                                             ctx,
                                                             method,
                                                             normalizedPath,
                                                             path,
                                                             requestId,
                                                             local));
    }

    /// A request refused on dispatch reaches no slice, so an upload the ingress stored for it is deleted [G] first; the
    /// refusal is answered once the delete has finished, whether it succeeded or failed (#2921).
    @Contract
    private void refuseDispatch(HttpRequest request,
                                ResponseWriter response,
                                Cause cause,
                                String path,
                                String requestId,
                                String method) {
        IngestedRequest.discardedUpload(request).onResultRun(() -> handleSecurityFailure(response,
                                                                                         cause,
                                                                                         path,
                                                                                         requestId,
                                                                                         method));
    }

    private SecurityPolicy resolveEffectivePolicy(String method,
                                                  String normalizedPath,
                                                  RouteTable routeTable,
                                                  Option<LocalResolution> local) {
        var routePolicy = findRouteSecurityPolicy(method, normalizedPath, routeTable, local);

        return routePolicy.or(globalSecurityPolicy());
    }

    /// A LOCAL route match governs the request's policy outright: `dispatchToRoute` is local-first,
    /// so a request matching a local route is normally served locally, and the policy that authorizes
    /// it must come from the route that serves it. `Unspecified` on a matched local route therefore
    /// means "inherit the global policy" (`resolveEffectivePolicy` falls back), never "ask a remote
    /// node".
    ///
    /// CLOSED by #884, which is the route-selection work that #866 review G4 deferred this to.
    /// "Matches locally" and "is served locally" used to be decided by two different comparisons
    /// over two different collections; both now resolve through the one
    /// `HttpRoutePublisher.findLocalRoute` call ([#resolveLocalRoute] builds dispatch's key from
    /// its answer), so they cannot diverge. G4's other half -- that `startsWith` against a stored
    /// prefix is not a slash-boundary test -- is closed at the source: `HttpRouteDefinition`
    /// normalizes `pathPrefix` to a trailing slash in its constructor, so a local `/api/v1/pricing`
    /// is stored as `/api/v1/pricing/` and no longer matches `/api/v1/pricing-admin/report`.
    ///
    /// Keying the local branch on the POLICY rather than on the MATCH is what #866 review F2 found:
    /// remote lookup is prefix-based and `computeRouteTable` excludes a remote route only on exact
    /// `method:pathPrefix` identity, so a broader remote prefix survives and can govern a narrower
    /// local path. Once `Public` became adoptable (`isExplicitPolicy` now filters `Unspecified`
    /// instead of `Public`), that fallthrough could WEAKEN a local undeclared route to public --
    /// the exact partially-migrated state the #763 remedy instructions produce.
    private Option<SecurityPolicy> findRouteSecurityPolicy(String method,
                                                           String normalizedPath,
                                                           RouteTable routeTable,
                                                           Option<LocalResolution> local) {
        var localRoute = local.map(LocalResolution::route);

        if (localRoute.isPresent()) {
            return localRoute.map(LocalRouteInfo::security)
                             .filter(AppHttpServerAdapter::isExplicitPolicy);
        }

        return findMatchingRemoteRoute(routeTable.remoteRoutes(),
                                       method,
                                       normalizedPath).map(this::remoteRoutePolicy)
                                      .filter(AppHttpServerAdapter::isExplicitPolicy);
    }

    /// #1659: a route this node does not host is judged by THIS node's committed security overrides wherever one
    /// matches it -- applied to the route's declared policy by the same rule the hosting node uses -- so an
    /// override is enforced, and a relaxed one relaxes, at every ingress without depending on a peer's republish.
    /// With no matching override the replicated policy applies, which the registry reports as the strongest any
    /// serving node published: while they disagree the route is as strict as its strictest node.
    private SecurityPolicy remoteRoutePolicy(HttpRouteRegistry.RouteInfo route) {
        return httpRoutePublisher.flatMap(publisher -> publisher.committedOverride(route.httpMethod(),
                                                                                   route.pathPrefix(),
                                                                                   SecurityPolicy.fromString(route.declaredSecurity())))
                                 .or(() -> SecurityPolicy.fromString(route.security()));
    }

    private static boolean isExplicitPolicy(SecurityPolicy policy) {
        return ! (policy instanceof SecurityPolicy.Unspecified());
    }

    private SecurityPolicy globalSecurityPolicy() {
        return switch (config.securityMode()) {
            case API_KEY -> SecurityPolicy.apiKeyRequired();
            case JWT -> SecurityPolicy.bearerTokenRequired();
            case NONE -> SecurityPolicy.publicRoute();
        };
    }

    private static boolean requiresAuthentication(SecurityPolicy policy) {
        return ! (policy instanceof SecurityPolicy.Public || policy instanceof SecurityPolicy.OptionalAuth);
    }

    private static Result<SecurityContext> enforceRoleIfRequired(SecurityContext context, SecurityPolicy policy) {
        if (policy instanceof SecurityPolicy.RoleRequired(var roleName)) {
            return context.hasRole(roleName)
                   ? Result.success(context)
                   : new SecurityError.InsufficientRole("Access denied: role '" + roleName + "' required").result();
        }

        return Result.success(context);
    }

    /// A multipart request to a route that declares part limits is checked on a bounded blocking executor, so the scan over
    /// a body of hundreds of MiB never holds the event loop; every other request dispatches where it arrived.
    @Contract
    private void dispatchAuthenticated(HttpRequest request,
                                       ResponseWriter response,
                                       RouteTable routeTable,
                                       SecurityContext securityContext,
                                       String method,
                                       String normalizedPath,
                                       String path,
                                       String requestId,
                                       Option<LocalResolution> local) {
        Runnable scoped = () -> dispatchScoped(request,
                                               response,
                                               routeTable,
                                               securityContext,
                                               method,
                                               normalizedPath,
                                               path,
                                               requestId,
                                               local);

        if (needsPartCheck(request, uploadSpecOf(local, routeTable, method, normalizedPath))) {
            partLimitExecutor.submit(() -> runGuarded(scoped, response, path, requestId))
                             .onFailure(cause -> refuseBusy(cause, response, path, requestId));
        } else {
            scoped.run();
        }
    }

    /// A request whose upload the ingress stored was checked against the part limits as it streamed (U2): never again.
    private static boolean needsPartCheck(HttpRequest request, UploadSpec spec) {
        return IngestedRequest.uploadOf(request).isEmpty()
               && spec.hasPartLimits()
               && MultipartParser.isMultipart(request.headers().get("content-type"));
    }

    /// 503 with `Retry-After`: every part-limit worker is busy and the queue is full.
    private void refuseBusy(Cause cause, ResponseWriter response, String path, String requestId) {
        log.warn("[{}] Multipart part-limit check refused, workers and queue are full: {}", requestId, cause.message());
        retryLater(response, HttpStatus.SERVICE_UNAVAILABLE, PART_LIMIT_BUSY, path, requestId);
    }

    /// The executor boundary: what a worker throws is answered 500 here, because nothing above it would answer.
    @Contract
    @SuppressWarnings({"JBCT-PAT-01", "JBCT-EX-01"})  // executor boundary: an exception must be answered, not lost with the worker
    private void runGuarded(Runnable task, ResponseWriter response, String path, String requestId) {
        try {
            task.run();
        } catch (Exception e) {
            log.error("[{}] Error dispatching a multipart request", requestId, e);
            sendProblem(response,
                        HttpStatus.INTERNAL_SERVER_ERROR,
                        HttpStatus.INTERNAL_SERVER_ERROR.message(),
                        path,
                        requestId);
        }
    }

    @Contract
    private void dispatchScoped(HttpRequest request,
                                ResponseWriter response,
                                RouteTable routeTable,
                                SecurityContext securityContext,
                                String method,
                                String normalizedPath,
                                String path,
                                String requestId,
                                Option<LocalResolution> local) {
        var principal = securityContext.principal().value();

        if (config.securityEnabled()) {
            AuditLog.authSuccess(requestId, principal, method, path);
        }

        ScopedValue.where(SecurityContextHolder.scopedValue(),
                          securityContext)
                   .run(() -> InvocationContext.runWithContext(requestId,
                                                               principal,
                                                               selfNodeId.id(),
                                                               0,
                                                               true,
                                                               () -> Deadline.runWith(Deadline.startingNow(requestBudget),
                                                                                      () -> dispatchWithinPartLimits(request,
                                                                                                                     response,
                                                                                                                     routeTable,
                                                                                                                     securityContext,
                                                                                                                     method,
                                                                                                                     normalizedPath,
                                                                                                                     path,
                                                                                                                     requestId,
                                                                                                                     local))));
    }

    /// A multipart body is already bounded by the route's `max_size`; the route's part limits (`max_files`,
    /// `max_file_size`, `max_fields`, `max_field_size`) are checked on its framing (a scan, no decode, no copy), here,
    /// before the request is dispatched, so a request that breaks one is answered 413 whether the slice runs on this node
    /// or another. The body is decoded once, by whoever reads it.
    private void dispatchWithinPartLimits(HttpRequest request,
                                          ResponseWriter response,
                                          RouteTable routeTable,
                                          SecurityContext securityContext,
                                          String method,
                                          String normalizedPath,
                                          String path,
                                          String requestId,
                                          Option<LocalResolution> local) {
        var spec = uploadSpecOf(local, routeTable, method, normalizedPath);

        partLimitBreach(request, spec).onEmpty(() -> dispatchToRoute(request,
                                                                     response,
                                                                     routeTable,
                                                                     securityContext,
                                                                     method,
                                                                     normalizedPath,
                                                                     requestId,
                                                                     local))
                       .onPresent(cause -> sendProblem(response,
                                                       cause,
                                                       cause.httpStatus(),
                                                       HttpError.clientMessage(cause),
                                                       path,
                                                       requestId));
    }

    /// The part limit a multipart `request` exceeds, or the nested part it carries (400), if the route declares any. A body that is not multipart, or is not a
    /// closed multipart, is not a breach: the handler answers it as it always has.
    private static Option<MultipartError> partLimitBreach(HttpRequest request, UploadSpec spec) {
        return IngestedRequest.uploadOf(request).isPresent()
               ? Option.none()
               : spec.partBreach(request.body(),
                                 request.headers().get("content-type").or(""));
    }

    private void dispatchToRoute(HttpRequest request,
                                 ResponseWriter response,
                                 RouteTable routeTable,
                                 SecurityContext securityContext,
                                 String method,
                                 String normalizedPath,
                                 String requestId,
                                 Option<LocalResolution> local) {
        // Local fast path: a request matching a locally-hosted ACTIVE slice dispatches locally
        // REGARDLESS of isRouteReady()/republish-in-progress state. The live publisher registry
        // is the source of truth for local availability — NOT the propagating route-table
        // snapshot, which transiently reports empty during generation churn while the slice
        // instance is still serving. Only requests needing REMOTE forwarding consult the snapshot
        // and the route-ready barrier.
        if (local.isPresent()) {
            dispatchLocalRoute(request,
                               response,
                               routeTable,
                               securityContext,
                               method,
                               normalizedPath,
                               local.unwrap(),
                               requestId);

            return;
        }

        var remoteRouteOpt = findMatchingRemoteRoute(routeTable.remoteRoutes(), method, normalizedPath);

        if (remoteRouteOpt.isPresent()) {
            dispatchRemoteRoute(request, response, remoteRouteOpt.unwrap(), requestId);

            return;
        }

        sendNoRouteFound(response, request, method, requestId);
    }

    private void dispatchLocalRoute(HttpRequest request,
                                    ResponseWriter response,
                                    RouteTable routeTable,
                                    SecurityContext securityContext,
                                    String method,
                                    String normalizedPath,
                                    LocalResolution local,
                                    String requestId) {
        var localRouteKey = routeKeyOf(local.route());

        if (shouldForwardForStrategy(local.route(), method, normalizedPath, routeTable)) {
            var remoteRouteOpt = findRemoteRouteOfTheServingShape(routeTable.remoteRoutes(), method, normalizedPath);

            if (remoteRouteOpt.isPresent()) {
                log.debug("Deployment strategy routing — forwarding {} {} to remote [{}]",
                          method,
                          normalizedPath,
                          requestId);
                dispatchRemoteRoute(request, response, remoteRouteOpt.unwrap(), requestId);

                return;
            }
        }

        handleLocalRoute(request, response, securityContext, localRouteKey, local.router(), requestId);
    }

    private void dispatchRemoteRoute(HttpRequest request,
                                     ResponseWriter response,
                                     HttpRouteRegistry.RouteInfo route,
                                     String requestId) {
        handleRemoteRoute(request, response, route, requestId);
    }

    /// A stored upload whose route no longer resolves reaches no slice: its objects are deleted [G] before it is answered
    /// as any request without a route is, whether the delete succeeded or failed (#2921).
    @Contract
    private void sendNoRouteFound(ResponseWriter response, HttpRequest request, String method, String requestId) {
        IngestedRequest.discardedUpload(request).onResultRun(() -> answerNoRouteFound(response,
                                                                                      request,
                                                                                      method,
                                                                                      requestId));
    }

    private void answerNoRouteFound(ResponseWriter response, HttpRequest request, String method, String requestId) {
        var routeReady = isRouteReady();

        if (!routeReady && httpRoutePublisher.isPresent()) {
            var reason = notReadyReason();

            logRouteNotReadyRejection(reason, method, request.path(), requestId, routeReady, false);
            recordRouteNotReadyRejection(method, request.path());
            sendProblem(response, HttpStatus.SERVICE_UNAVAILABLE, reason, request.path(), requestId);

            return;
        }

        if (routeRegistry.findRoute(method, request.path()).isPresent()) {
            logRouteNotReadyRejection("Route table propagating; registry has it, snapshot not refreshed yet",
                                      method,
                                      request.path(),
                                      requestId,
                                      routeReady,
                                      true);
            recordRouteNotReadyRejection(method, request.path());
            sendProblem(response,
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "Route table propagating; retry after a moment",
                        request.path(),
                        requestId);

            return;
        }

        if (declaredRouteStillLoading(method, request.path())) {
            log.info("503 declared route loading: {} {} [{}]", method, request.path(), requestId);
            response.header("Retry-After", String.valueOf(RETRY_AFTER_SECONDS));
            sendProblem(response,
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "Route is declared and still loading; retry after a moment",
                        request.path(),
                        requestId);

            return;
        }

        log.warn("No route found for {} {} [{}]", method, request.path(), requestId);
        sendProblem(response,
                    HttpStatus.NOT_FOUND,
                    "No route found for " + method + " " + request.path(),
                    request.path(),
                    requestId);
    }

    /// How long a client waits before it retries a declared route that is still loading (#3389, owner ruling Q4: 2 s). A short fixed
    /// hint, not a measured deploy time: a retry that lands before the route is served meets the same 503 with the same hint, so the
    /// figure bounds how often a waiting client asks, and no longer wait is promised by it.
    private static final int RETRY_AFTER_SECONDS = 2;
    private static final long ROUTE_NOT_READY_LOG_EVERY_NTH = 100L;
    private static final String NODE_STARTING_REASON = "Node starting, routes not yet synchronized";
    private static final String NODE_QUIESCED_REASON = "Node quiesced: no quorum";

    /// The ONE read of the declared-route table for a request no route resolves for (#3389): a request is told to retry while any
    /// declared route it reaches is still loading. A row that failed terminally, or no row, is the ordinary 404.
    private boolean declaredRouteStillLoading(String method, String path) {
        return declaredRoutes.statesOf(method, path)
                             .stream()
                             .anyMatch(AppHttpServerAdapter::loading);
    }

    /// Exhaustive on purpose, no `default`: a new [RouteState] must fail to compile here until it decides what a request for it gets.
    /// `Published` is still loading here because this node found no route to serve it: the deploy is not terminal (accepted, Q3).
    private static boolean loading(RouteState state) {
        return switch (state) {
            case RouteState.Declared _ -> true;
            case RouteState.Published _ -> true;
            case RouteState.Failed _ -> false;
        };
    }

    private String notReadyReason() {
        return context.isQuiesced()
               ? NODE_QUIESCED_REASON
               : NODE_STARTING_REASON;
    }

    @Contract
    private void logRouteNotReadyRejection(String reason,
                                           String method,
                                           String path,
                                           String requestId,
                                           boolean routeReady,
                                           boolean registryHasRoute) {
        var count = routeNotReadyRejections.incrementAndGet();

        if (count == 1L || count % ROUTE_NOT_READY_LOG_EVERY_NTH == 0L) {
            log.info("503 route-not-ready ({}): {} {} [{}] routeReady={} registryHasRoute={} occurrence #{}",
                     reason,
                     method,
                     path,
                     requestId,
                     routeReady,
                     registryHasRoute,
                     count);
        }
    }

    @Contract
    private void recordRouteNotReadyRejection(String method, String path) {
        requestObserver.onPresent(obs -> obs.recordRequest(method, path, "5xx", 0L));
    }

    private record RoutingDecision(Artifact artifact, ActiveRouting activeRouting) {}

    private boolean shouldForwardForStrategy(LocalRouteInfo localRoute,
                                             String method,
                                             String normalizedPath,
                                             RouteTable routeTable) {
        return resolveRoutingDecision(localRoute).map(decision -> evaluateRoutingDecision(decision.artifact(),
                                                                                          decision.activeRouting(),
                                                                                          method,
                                                                                          normalizedPath,
                                                                                          routeTable))
                                     .or(false);
    }

    private Option<RoutingDecision> resolveRoutingDecision(LocalRouteInfo localRoute) {
        return strategyCoordinator.flatMap(coordinator -> Artifact.artifact(localRoute.artifactCoord())
                                                                  .option()
                                                                  .flatMap(artifact -> coordinator.activeRouting(artifact.base())
                                                                                                  .map(routing -> new RoutingDecision(artifact,
                                                                                                                                      routing))));
    }

    private boolean evaluateRoutingDecision(Artifact artifact,
                                            ActiveRouting activeRouting,
                                            String method,
                                            String normalizedPath,
                                            RouteTable routeTable) {
        var routing = activeRouting.routing();
        var localVersion = artifact.version();

        if (routing.isAllOld()) {
            return localVersion.equals(activeRouting.newVersion()) && hasMatchingRemoteRoute(routeTable.remoteRoutes(),
                                                                                             method,
                                                                                             normalizedPath);
        }

        if (routing.isAllNew()) {
            return localVersion.equals(activeRouting.oldVersion()) && hasMatchingRemoteRoute(routeTable.remoteRoutes(),
                                                                                             method,
                                                                                             normalizedPath);
        }

        return evaluateWeightedRouting(localVersion, activeRouting, routing, method, normalizedPath, routeTable);
    }

    private boolean evaluateWeightedRouting(Version localVersion,
                                            ActiveRouting activeRouting,
                                            VersionRouting routing,
                                            String method,
                                            String normalizedPath,
                                            RouteTable routeTable) {
        boolean localIsNew = localVersion.equals(activeRouting.newVersion());
        int random = ThreadLocalRandom.current().nextInt(routing.totalWeight());
        boolean shouldRouteToNew = random < routing.newWeight();
        boolean shouldForward = localIsNew
                                ? !shouldRouteToNew
                                : shouldRouteToNew;

        return shouldForward && hasMatchingRemoteRoute(routeTable.remoteRoutes(), method, normalizedPath);
    }

    private boolean hasMatchingRemoteRoute(List<HttpRouteRegistry.RouteInfo> remoteRoutes,
                                           String method,
                                           String normalizedPath) {
        return findRemoteRouteOfTheServingShape(remoteRoutes, method, normalizedPath).isPresent();
    }

    private void handleSecurityFailure(ResponseWriter response,
                                       Cause cause,
                                       String path,
                                       String requestId,
                                       String method) {
        var statusAndMessage = mapSecurityError(cause);

        recordSecurityDenial(cause, path, requestId, method);
        maybeAddAuthenticateHeader(response, statusAndMessage.status(), cause);
        sendProblem(response,
                    statusAndMessage.clientCause(),
                    statusAndMessage.status(),
                    statusAndMessage.clientMessage(),
                    path,
                    requestId);
    }

    @Contract
    private void recordSecurityDenial(Cause cause, String path, String requestId, String method) {
        AuditLog.authFailure(requestId, cause.message(), method, path);
        requestObserver.onPresent(obs -> obs.recordSecurityDenial(classifyDenialType(cause), method, path));
    }

    @Contract
    private void maybeAddAuthenticateHeader(ResponseWriter response, HttpStatus status, Cause cause) {
        if (status == HttpStatus.UNAUTHORIZED) {
            addAuthenticateHeader(response, cause);
        }
    }

    private static String classifyDenialType(Cause cause) {
        if (cause == SecurityError.NO_VALIDATOR_CONFIGURED) {
            return "no_validator";
        }

        return switch (cause) {
            case SecurityError.InsufficientRole _ -> "insufficient_role";
            case SecurityError.AccessDenied _ -> "insufficient_role";
            default -> "auth_failure";
        };
    }

    /// `clientCause` is the cause the client text is taken from: the problem `type` is derived from it, never from the
    /// refused `cause` behind it, so the type says no more than the text does.
    record SecurityStatusMessage(HttpStatus status, String clientMessage, Cause clientCause) {
        static SecurityStatusMessage securityStatusMessage(HttpStatus status, String clientMessage, Cause clientCause) {
            return new SecurityStatusMessage(status, clientMessage, clientCause);
        }
    }

    /// #2926: package-visible so the status of every [SecurityError] case can be asserted without the HTTP pipeline.
    /// 503 with no challenge when the key fetch itself failed (the server, not the credential, is at fault), 401 for every
    /// authentication failure (missing, invalid, expired, wrong issuer/audience, unknown key, bad
    /// signature), 403 only for an authenticated caller lacking a role; the client text never says which check failed,
    /// and neither does the problem `type` (#2791): a refusal whose text hides the check answers the type of
    /// [SecurityError#INVALID_TOKEN].
    static SecurityStatusMessage mapSecurityError(Cause cause) {
        return switch (cause) {
            case SecurityError.MissingCredentials mc -> securityStatusMessage(HttpStatus.UNAUTHORIZED,
                                                                              mc.message(),
                                                                              cause);
            case SecurityError.TokenExpired _ -> securityStatusMessage(HttpStatus.UNAUTHORIZED, "Token expired", cause);
            case SecurityError.SignatureInvalid _, SecurityError.IssuerMismatch _, SecurityError.AudienceMismatch _, SecurityError.KeyNotFound _ -> securityStatusMessage(HttpStatus.UNAUTHORIZED,
                                                                                                                                                                          "Invalid token",
                                                                                                                                                                          SecurityError.INVALID_TOKEN);
            case SecurityError.InvalidCredentials _ -> securityStatusMessage(HttpStatus.UNAUTHORIZED,
                                                                             "Invalid credentials",
                                                                             cause);
            case SecurityError.InsufficientRole _, SecurityError.AccessDenied _ -> securityStatusMessage(HttpStatus.FORBIDDEN,
                                                                                                         cause.message(),
                                                                                                         cause);
            case SecurityError.JwksFetchFailed _ -> securityStatusMessage(HttpStatus.SERVICE_UNAVAILABLE,
                                                                          "Authentication temporarily unavailable",
                                                                          cause);
            default -> securityStatusMessage(HttpStatus.UNAUTHORIZED, "Authentication failed", hiddenCheck(cause));
        };
    }

    /// The generic "Authentication failed" text hides which [SecurityError] refused; a cause that is not one keeps its own
    /// (typed or untyped) derivation.
    private static Cause hiddenCheck(Cause cause) {
        return cause instanceof SecurityError
               ? SecurityError.INVALID_TOKEN
               : cause;
    }

    /// #2156: the JWT challenge names the FIRST configured `auth_schemes` entry. JWT mode without a `JwtConfig` is
    /// refused at config load (#909); the default scheme only satisfies the type.
    private String jwtChallenge(Cause cause) {
        return SecurityError.challenge(config.jwtConfig()
                                             .map(JwtConfig::challengeScheme)
                                             .or(AuthSchemes.DEFAULT.getFirst()),
                                       "Aether",
                                       cause);
    }

    private static String apiKeyChallenge(Cause cause) {
        return SecurityError.challenge("ApiKey", "Aether", cause);
    }

    private void addAuthenticateHeader(ResponseWriter response, Cause cause) {
        switch (config.securityMode()) {
            case JWT -> response.header("WWW-Authenticate", jwtChallenge(cause));
            case API_KEY -> response.header("WWW-Authenticate", apiKeyChallenge(cause));
            case NONE -> {}
        }
    }

    /// #884: dispatch names the local route through the publisher's SINGLE selection rule -- the
    /// very call the authorization path makes ([#findRouteSecurityPolicy] ->
    /// `HttpRoutePublisher.findLocalRoute`) -- so the route whose policy admits a request is the
    /// route that serves it. There is one search, not two that agree by coincidence.
    ///
    /// What was here before was the second search: a scan of `pub.allLocalRoutes()` taking the
    /// first match. That set is a `Set.copyOf` result, an `ImmutableCollections.SetN` whose probe
    /// sequence is seeded from a per-JVM `SALT`, so over a nested prefix pair it picked the parent
    /// on some node starts and the child on others while the policy half picked by an unrelated
    /// hash order. Nothing refused the disagreement, and nothing could observe it: a request could
    /// be authorized under one slice's policy and answered by another slice.
    ///
    /// `findLocalRoute` applies the active security overrides to the route it returns, which
    /// touches `security()` only -- method, prefix and artifact come back unchanged -- so the key
    /// built here is the same key the old scan produced for the route it happened to pick.
    private HttpNodeRouteKey routeKeyOf(LocalRouteInfo route) {
        return HttpNodeRouteKey.httpNodeRouteKey(route.httpMethod(), route.pathPrefix(), selfNodeId);
    }

    /// #1659 (v1670): the LONGEST matching remote prefix wins, the rule the hosting node applies to its local routes
    /// (`HttpRoutePublisher.findLocalRoute`, #884). The forwarded request is served by that longest route and is not
    /// re-authorized there, so authorizing it here by a shorter, broader route -- which `findFirst` over the
    /// ascending registry picked -- let a PUBLIC parent admit requests its protected child would refuse.
    private Option<HttpRouteRegistry.RouteInfo> findMatchingRemoteRoute(List<HttpRouteRegistry.RouteInfo> remoteRoutes,
                                                                        String method,
                                                                        String normalizedPath) {
        return Option.from(remoteRoutes.stream()
                                       .filter(route -> route.httpMethod()
                                                             .equalsIgnoreCase(method))
                                       .filter(route -> pathMatchesPrefix(normalizedPath,
                                                                          route.pathPrefix()))
                                       .max(Comparator.comparingInt(route -> normalizePath(route.pathPrefix()).length()))).map(route -> route.servingShape(normalizedPath));
    }

    /// #1678 (C1): as [#findMatchingRemoteRoute], but only when a remote sibling's SHAPE matches `normalizedPath`. A
    /// deployment-strategy forward must reach a node serving the same route, never the whole base's fallback.
    private Option<HttpRouteRegistry.RouteInfo> findRemoteRouteOfTheServingShape(List<HttpRouteRegistry.RouteInfo> remoteRoutes,
                                                                                 String method,
                                                                                 String normalizedPath) {
        return Option.from(remoteRoutes.stream()
                                       .filter(route -> route.httpMethod()
                                                             .equalsIgnoreCase(method))
                                       .filter(route -> pathMatchesPrefix(normalizedPath,
                                                                          route.pathPrefix()))
                                       .max(Comparator.comparingInt(route -> normalizePath(route.pathPrefix()).length()))).flatMap(route -> route.matchingShape(normalizedPath));
    }

    private boolean pathMatchesPrefix(String normalizedPath, String pathPrefix) {
        var normalizedPrefix = normalizePath(pathPrefix);

        return normalizedPath.equals(normalizedPrefix) || (normalizedPath.length() > normalizedPrefix.length() && normalizedPath.startsWith(normalizedPrefix));
    }

    private String normalizePath(String path) {
        return Option.option(path)
                     .map(String::strip)
                     .filter(s -> !s.isEmpty())
                     .map(AppHttpServerAdapter::ensureLeadingAndTrailingSlash)
                     .or("/");
    }

    private static String ensureLeadingAndTrailingSlash(String path) {
        var withLeading = path.startsWith("/")
                          ? path
                          : "/" + path;

        return withLeading.endsWith("/")
               ? withLeading
               : withLeading + "/";
    }

    private static boolean isHealthEndpoint(String normalizedPath) {
        return "/health/".equals(normalizedPath);
    }

    private void sendHealthResponse(ResponseWriter response, String requestId) {
        var body = "{\"status\":\"UP\",\"nodeId\":\"" + selfNodeId.id() + "\"}";

        response.header(ResponseWriter.X_REQUEST_ID, requestId)
                .header("X-Node-Id",
                        selfNodeId.id())
                .write(org.pragmatica.http.HttpStatus.OK,
                       body.getBytes(StandardCharsets.UTF_8),
                       CommonContentType.APPLICATION_JSON);
    }

    private void handleLocalRoute(HttpRequest request,
                                  ResponseWriter response,
                                  SecurityContext securityContext,
                                  HttpNodeRouteKey routeKey,
                                  Option<SliceRouter> servingRouter,
                                  String requestId) {
        log.trace("Handling local route {} {} [{}]", routeKey.httpMethod(), routeKey.pathPrefix(), requestId);
        servingRouter.onEmpty(() -> handleMissingLocalRouter(response,
                                                             request.path(),
                                                             routeKey,
                                                             requestId))
                     .onPresent(router -> invokeLocalRouter(request,
                                                            response,
                                                            securityContext,
                                                            router,
                                                            routeKey,
                                                            requestId));
    }

    private void handleMissingLocalRouter(ResponseWriter response,
                                          String path,
                                          HttpNodeRouteKey routeKey,
                                          String requestId) {
        log.error("Local router not found for route {} [{}]", routeKey, requestId);
        sendProblem(response, HttpStatus.INTERNAL_SERVER_ERROR, "Local router not found", path, requestId);
    }

    /// #2157: the router is handed the request WITH the context this host validated, so a generated route passes the
    /// caller to the slice method's `Principal`/`SecurityContext` parameter from the request, not from ambient state.
    private void invokeLocalRouter(HttpRequest request,
                                   ResponseWriter response,
                                   SecurityContext securityContext,
                                   SliceRouter router,
                                   HttpNodeRouteKey routeKey,
                                   String requestId) {
        var httpCtx = toHttpRequestContext(request, requestId).withSecurity(securityContext);
        var routeInfo = resolveRouteInfo(routeKey.httpMethod(), routeKey.pathPrefix());
        var startTime = System.nanoTime();

        routeInfo.onPresent(this::recordArrival);
        routeInfo.onPresent(info -> recordMetricsStart(info));
        invocationAdmission.execute(() -> router.handle(httpCtx),
                                    result -> emitLocalResult(result,
                                                              response,
                                                              request,
                                                              requestId,
                                                              routeInfo,
                                                              startTime,
                                                              httpCtx));
    }

    private void emitLocalResult(Result<HttpResponseData> result,
                                 ResponseWriter response,
                                 HttpRequest request,
                                 String requestId,
                                 Option<ResolvedRoute> routeInfo,
                                 long startTime,
                                 HttpRequestContext httpCtx) {
        result.apply(cause -> handleLocalRouterFailure(response,
                                                       request.path(),
                                                       requestId,
                                                       cause,
                                                       routeInfo,
                                                       startTime,
                                                       httpCtx,
                                                       request),
                     data -> handleLocalRouterSuccess(response, data, requestId, routeInfo, startTime, httpCtx));
    }

    private void handleLocalRouterSuccess(ResponseWriter response,
                                          HttpResponseData responseData,
                                          String requestId,
                                          Option<ResolvedRoute> routeInfo,
                                          long startTime,
                                          HttpRequestContext httpCtx) {
        routeInfo.onPresent(info -> recordMetricsSuccess(info,
                                                         startTime,
                                                         httpCtx.body().length,
                                                         responseData.body().length));
        sendResponse(response, responseData, requestId);
    }

    private void handleLocalRouterFailure(ResponseWriter response,
                                          String path,
                                          String requestId,
                                          Cause cause,
                                          Option<ResolvedRoute> routeInfo,
                                          long startTime,
                                          HttpRequestContext httpCtx,
                                          HttpRequest request) {
        routeInfo.onPresent(info -> recordMetricsFailure(info, startTime, httpCtx.body().length, cause));
        discardUnreached(request, cause).onResultRun(() -> handleLocalRouteFailure(response, path, requestId, cause));
    }

    /// A stored upload whose request the node refused before the slice ran (invocation admission, rate limit) reaches no
    /// slice: its objects are deleted [G]. Any other failure may have run the slice, which may have claimed the upload, so
    /// the objects stay for the unclaimed TTL. The refusal is answered once the delete has finished, whether it succeeded
    /// or failed (#2921).
    private static Promise<Unit> discardUnreached(HttpRequest request, Cause cause) {
        return switch (cause) {
            case InvocationAdmission.Error _, RateGuardError.LimitExceeded _ -> IngestedRequest.discardedUpload(request);
            default -> Promise.unitPromise();
        };
    }

    private void handleLocalRouteFailure(ResponseWriter response, String path, String requestId, Cause cause) {
        switch (cause) {
            case org.pragmatica.aether.invoke.InvocationAdmission.Error ignored -> sendProblem(response,
                                                                                               cause,
                                                                                               HttpStatus.SERVICE_UNAVAILABLE,
                                                                                               HttpError.clientMessage(cause),
                                                                                               path,
                                                                                               requestId);
            case RateGuardError.LimitExceeded exceeded -> sendRateLimitResponse(response, path, requestId, exceeded);
            case Cause transientCause when transientCause.isTransient() -> sendProblem(response,
                                                                                       transientCause,
                                                                                       HttpStatus.SERVICE_UNAVAILABLE,
                                                                                       HttpError.clientMessage(transientCause),
                                                                                       path,
                                                                                       requestId);
            default -> {
                log.error("Failed to handle local route [{}]: {}", requestId, cause.message());
                sendProblem(response,
                            cause,
                            HttpStatus.INTERNAL_SERVER_ERROR,
                            "Request processing failed: " + HttpError.clientMessage(cause),
                            path,
                            requestId);
            }
        }
    }

    private void sendRateLimitResponse(ResponseWriter response,
                                       String path,
                                       String requestId,
                                       RateGuardError.LimitExceeded exceeded) {
        log.debug("Rate limit exceeded for [{}]: retry after {}ms", requestId, exceeded.retryAfterMs());
        response.header("Retry-After",
                        String.valueOf(exceeded.retryAfterSeconds()));
        response.header("X-RateLimit-Limit",
                        String.valueOf(exceeded.limit()));
        response.header("X-RateLimit-Remaining",
                        String.valueOf(exceeded.remaining()));
        response.header("X-RateLimit-Reset",
                        String.valueOf(exceeded.resetAtEpochSeconds()));
        sendProblem(response, exceeded, HttpStatus.TOO_MANY_REQUESTS, exceeded.message(), path, requestId);
    }

    /// #2310: the trailers travel with the request, to a local slice and across a forward alike. U2: so does the handle of
    /// an upload the ingress stored, in place of the body.
    private HttpRequestContext toHttpRequestContext(HttpRequest request, String requestId) {
        return HttpRequestContext.httpRequestContext(request.path(),
                                                     request.method().name(),
                                                     request.queryParams().asMap(),
                                                     request.headers().asMap(),
                                                     request.body(),
                                                     request.trailers().asMap(),
                                                     requestId,
                                                     SecurityContext.securityContext(),
                                                     IngestedRequest.uploadOf(request));
    }

    private void handleRemoteRoute(HttpRequest request,
                                   ResponseWriter response,
                                   HttpRouteRegistry.RouteInfo route,
                                   String requestId) {
        log.trace("Handling remote route {} {} -> {} nodes [{}]",
                  route.httpMethod(),
                  route.pathPrefix(),
                  route.nodes().size(),
                  requestId);
        if (httpForwarder.isEmpty()) {
            log.error("HTTP forwarding not configured [{}]", requestId);
            IngestedRequest.discardedUpload(request).onResultRun(() -> sendProblem(response,
                                                                                   HttpStatus.SERVICE_UNAVAILABLE,
                                                                                   "HTTP forwarding not available",
                                                                                   request.path(),
                                                                                   requestId));

            return;
        }

        var httpCtx = toHttpRequestContext(request, requestId);

        httpForwarder.unwrap()
                     .forward(httpCtx, route, requestId)
                     .onSuccess(responseData -> sendResponse(response, responseData, requestId))
                     .onFailure(cause -> answerForwardFailure(request, response, cause, requestId));
    }

    /// The failure is answered only once the unsent upload is deleted, so a client that has the answer can rely on the
    /// objects being gone (#2915).
    private void answerForwardFailure(HttpRequest request, ResponseWriter response, Cause cause, String requestId) {
        discardUnsent(request, cause).onResultRun(() -> sendProblem(response,
                                                                    cause,
                                                                    forwardFailureStatus(cause),
                                                                    HttpError.clientMessage(cause),
                                                                    request.path(),
                                                                    requestId));
    }

    /// Every app listener, HTTP/1.1 and HTTP/3, at start and at certificate rotation, is configured here, so the
    /// request bounds `[app-http]` declares (`max_request_size`, `read_timeout`, `min_body_rate`) reach all of them (F6).
    static HttpServerConfig serverConfig(String name, AppHttpConfig config) {
        return HttpServerConfig.httpServerConfig(name,
                                                 config.port())
                               .withMaxContentLength(config.maxRequestSize())
                               .withReadTimeout(config.readTimeout())
                               .withBodyRateLimit(bodyRateLimit(config));
    }

    /// `[app-http] min_body_rate` with the server's default grace and window (F6).
    private static BodyRateLimit bodyRateLimit(AppHttpConfig config) {
        return BodyRateLimit.bodyRateLimit(config.minBodyRate(),
                                           BodyRateLimit.DEFAULT_GRACE,
                                           BodyRateLimit.DEFAULT_WINDOW);
    }

    /// A stored upload whose forward never left this node ([ForwardError.NotSent], [ForwardError.TooLargeToForward]) reached
    /// no slice: its objects are deleted [G]. A forward that may have reached a node (outcome unknown) keeps them: the
    /// serving node may have claimed the upload.
    private static Promise<Unit> discardUnsent(HttpRequest request, Cause cause) {
        return switch (cause) {
            case ForwardError.NotSent _, ForwardError.TooLargeToForward _ -> IngestedRequest.discardedUpload(request);
            default -> Promise.unitPromise();
        };
    }

    /// A [ForwardError] names its own status: 503 per the 2026-10-07 ruling (know 14a3606152), whose detail says
    /// whether the outcome is unknown or nothing was applied, and 413 for a request no cluster frame can carry. Every
    /// failure the forwarder produces is one; a cause from anywhere else keeps the former 504.
    private static HttpStatus forwardFailureStatus(Cause cause) {
        return cause instanceof ForwardError forwardError
               ? forwardError.status()
               : HttpStatus.GATEWAY_TIMEOUT;
    }

    @Override
    @Contract
    public void onHttpForwardRequest(HttpForwardRequest request) {
        log.trace("Received HttpForwardRequest [{}] correlationId={}", request.requestId(), request.correlationId());
        if (deserializer.isEmpty() || serializer.isEmpty() || clusterNetwork.isEmpty()) {
            log.error("[{}] Cannot handle forward request - missing dependencies", request.requestId());

            return;
        }

        var des = deserializer.unwrap();
        var ser = serializer.unwrap();
        var network = clusterNetwork.unwrap();

        Result.<HttpRequestContext, byte[]> lift1(des::decode,
                                                  request.requestData())
              .onFailure(cause -> refuseUndecodable(network, request, cause))
              .onSuccess(httpCtx -> dispatchForwardedRequest(httpCtx, request, network, ser));
    }

    private void refuseUndecodable(ClusterNetwork network, HttpForwardRequest request, Cause cause) {
        log.error("Deserialization failed [{}]: {} (cause chain: {})",
                  request.requestId(),
                  cause.message(),
                  HttpError.causeChain(cause));
        sendForwardNotApplied(network, request, NotAppliedReason.UNDECODABLE_REQUEST);
    }

    private void logAndSendForwardError(ClusterNetwork network,
                                        HttpForwardRequest request,
                                        String prefix,
                                        Cause cause) {
        log.error("{} [{}]: {} (cause chain: {})",
                  prefix,
                  request.requestId(),
                  cause.message(),
                  HttpError.causeChain(cause));
        sendForwardError(network, request, prefix + ": " + HttpError.clientMessage(cause));
    }

    @Contract
    private void dispatchForwardedRequest(HttpRequestContext httpCtx,
                                          HttpForwardRequest request,
                                          ClusterNetwork network,
                                          Serializer ser) {
        // Stage 2 of deadline propagation: the sender stamped its remaining budget onto the wire.
        // An arrived-expired request is refused without touching the router — the sender's hop
        // timeout has already fired, so computing an answer would be work nobody collects (the
        // zombie-dispatch amplification 02w measured behind every abandoned forward hop).
        var deadline = Deadline.fromWireMillis(request.remainingMillis());

        if (deadline.expired(RECEIVER_BUDGET_FLOOR)) {
            log.warn("[{}] Forwarded request arrived with {} budget remaining; refusing without dispatch",
                     request.requestId(),
                     deadline.remaining());
            sendForwardNotApplied(network, request, NotAppliedReason.BUDGET_EXHAUSTED);

            return;
        }

        Deadline.runWith(deadline, () -> dispatchForwardedWithinBudget(httpCtx, request, network, ser));
    }

    /// Below this much remaining wire budget a forwarded request is refused instead of dispatched:
    /// the answer cannot reach the sender before its hop timeout fires.
    private static final TimeSpan RECEIVER_BUDGET_FLOOR = TimeSpan.timeSpan(50).millis();

    @Contract
    private void dispatchForwardedWithinBudget(HttpRequestContext httpCtx,
                                               HttpForwardRequest request,
                                               ClusterNetwork network,
                                               Serializer ser) {
        var method = httpCtx.method();
        var path = httpCtx.path();
        var normalizedPath = normalizePath(path);
        // #1678 (v1670 R2-N4): ONE resolution names both the route this request is re-authorized against and the
        // router that serves it, so an undeploy between two lookups cannot pair a parent's policy with a child's router.
        var local = httpRoutePublisher.flatMap(pub -> pub.resolveLocal(method, normalizedPath));
        var routerOpt = local.flatMap(LocalResolution::router);

        if (routerOpt.isEmpty()) {
            log.warn("No local router for forwarded request {} {} [{}]", method, path, request.requestId());
            sendForwardNotApplied(network, request, NotAppliedReason.ROUTE_NOT_FOUND);

            return;
        }

        reauthorizeForwarded(httpCtx, request, network, ser, method, normalizedPath, local).onPresent(securityContext -> serveAuthenticatedForwarded(securityContext,
                                                                                                                                                     httpCtx,
                                                                                                                                                     request,
                                                                                                                                                     network,
                                                                                                                                                     ser,
                                                                                                                                                     routerOpt.unwrap(),
                                                                                                                                                     method,
                                                                                                                                                     normalizedPath));
    }

    /// #1678 (v1670 R2-N6): a forwarded request runs its slice under the SecurityContext this host just validated,
    /// bound exactly as the local path binds it (`dispatchAuthenticated`), so slice code reading the principal or its
    /// roles sees the caller whether the request arrived locally or was forwarded.
    @Contract
    private void serveAuthenticatedForwarded(SecurityContext securityContext,
                                             HttpRequestContext httpCtx,
                                             HttpForwardRequest request,
                                             ClusterNetwork network,
                                             Serializer ser,
                                             SliceRouter router,
                                             String method,
                                             String normalizedPath) {
        ScopedValue.where(SecurityContextHolder.scopedValue(),
                          securityContext)
                   .run(() -> InvocationContext.runWithContext(request.requestId(),
                                                               securityContext.principal().value(),
                                                               request.sender().id(),
                                                               0,
                                                               true,
                                                               () -> serveForwarded(httpCtx.withSecurity(securityContext),
                                                                                    request,
                                                                                    network,
                                                                                    ser,
                                                                                    router,
                                                                                    method,
                                                                                    normalizedPath)));
    }

    /// #1659 (v1670): the host RE-AUTHORIZES every forwarded request against the route it will actually serve it by
    /// -- its own longest local match, with its own committed overrides. The ingress authorized against ITS view:
    /// while a route or an override propagates, that view can lack a narrower, stricter child route the host already
    /// serves (`/api/admin/` under a PUBLIC `/api/`), or a stricter override. Authorizing only at the ingress let such
    /// a request through with no check against the route that served it: fail open. Checked at both ends, a request
    /// is served only when BOTH policies admit it, so a propagation window in either direction fails closed. The
    /// forwarded context carries the client's headers, so the credential is the one the ingress saw. A refusal goes
    /// back as the same 401/403 problem response the ingress would send, so the client sees the status.
    private Option<SecurityContext> reauthorizeForwarded(HttpRequestContext httpCtx,
                                                         HttpForwardRequest request,
                                                         ClusterNetwork network,
                                                         Serializer ser,
                                                         String method,
                                                         String normalizedPath,
                                                         Option<LocalResolution> local) {
        var policy = resolveEffectivePolicy(method, normalizedPath, context.currentRoutes(), local);

        if (requiresAuthentication(policy) && config.securityMode() == SecurityMode.NONE) {
            refuseForwarded(SecurityError.NO_VALIDATOR_CONFIGURED, httpCtx, request, network, ser, method);

            return Option.none();
        }

        return securityValidator.context(httpCtx, policy)
                                .flatMap(ctx -> enforceRoleIfRequired(ctx, policy))
                                .onFailure(cause -> refuseForwarded(cause, httpCtx, request, network, ser, method))
                                .option();
    }

    @Contract
    private void refuseForwarded(Cause cause,
                                 HttpRequestContext httpCtx,
                                 HttpForwardRequest request,
                                 ClusterNetwork network,
                                 Serializer ser,
                                 String method) {
        var statusAndMessage = mapSecurityError(cause);
        var status = statusAndMessage.status();
        var problem = ProblemDetail.problemDetail(statusAndMessage.clientCause(),
                                                  status,
                                                  statusAndMessage.clientMessage(),
                                                  httpCtx.path(),
                                                  request.requestId());

        log.warn("[{}] Forwarded {} {} refused by this host's own authorization: {}",
                 request.requestId(),
                 method,
                 httpCtx.path(),
                 cause.message());
        recordSecurityDenial(cause, httpCtx.path(), request.requestId(), method);
        sendForwardSuccess(network, request, ser, problemResponseData(problem, refusalHeaders(status, cause)));
    }

    private Map<String, String> refusalHeaders(HttpStatus status, Cause cause) {
        var contentType = Map.entry("Content-Type", "application/problem+json");

        return switch (config.securityMode()) {
            case JWT -> status == HttpStatus.UNAUTHORIZED
                        ? Map.ofEntries(contentType, Map.entry("WWW-Authenticate", jwtChallenge(cause)))
                        : Map.ofEntries(contentType);
            case API_KEY -> status == HttpStatus.UNAUTHORIZED
                            ? Map.ofEntries(contentType, Map.entry("WWW-Authenticate", apiKeyChallenge(cause)))
                            : Map.ofEntries(contentType);
            case NONE -> Map.ofEntries(contentType);
        };
    }

    @Contract
    private void serveForwarded(HttpRequestContext httpCtx,
                                HttpForwardRequest request,
                                ClusterNetwork network,
                                Serializer ser,
                                SliceRouter router,
                                String method,
                                String normalizedPath) {
        var routeInfo = resolveRouteInfo(method, normalizedPath);
        var startTime = System.nanoTime();

        routeInfo.onPresent(this::recordArrival);
        routeInfo.onPresent(this::recordMetricsStart);
        invocationAdmission.execute(() -> uploadAvailable(httpCtx).flatMap(_ -> router.handle(httpCtx)),
                                    result -> emitForwardResult(result,
                                                                network,
                                                                request,
                                                                ser,
                                                                routeInfo,
                                                                startTime,
                                                                httpCtx));
    }

    /// U2: a forwarded request that carries an upload reaches the slice only when this node's content storage holds every
    /// object its handle names. An object deleted after the ingress stored it, or stored where this node does not read,
    /// fails the request typed ([UploadIngestError.UploadUnavailable], 503) instead of handing the slice a reference that
    /// opens nothing, or opens a deleted object's blocks.
    private Promise<Unit> uploadAvailable(HttpRequestContext httpCtx) {
        return httpCtx.upload()
                      .fold(Promise::unitPromise,
                            upload -> uploadIngest.get()
                                                  .fold(NO_CONTENT_STORAGE::<Unit> promise,
                                                        ingest -> ingest.available(upload)));
    }

    private void emitForwardResult(Result<HttpResponseData> result,
                                   ClusterNetwork network,
                                   HttpForwardRequest request,
                                   Serializer ser,
                                   Option<ResolvedRoute> routeInfo,
                                   long startTime,
                                   HttpRequestContext httpCtx) {
        result.apply(cause -> handleForwardFailure(network, request, cause, routeInfo, startTime, httpCtx),
                     data -> handleForwardSuccess(network, request, ser, data, routeInfo, startTime, httpCtx));
    }

    private void handleForwardSuccess(ClusterNetwork network,
                                      HttpForwardRequest request,
                                      Serializer ser,
                                      HttpResponseData responseData,
                                      Option<ResolvedRoute> routeInfo,
                                      long startTime,
                                      HttpRequestContext httpCtx) {
        routeInfo.onPresent(info -> recordMetricsSuccess(info,
                                                         startTime,
                                                         httpCtx.body().length,
                                                         responseData.body().length));
        sendForwardSuccess(network, request, ser, responseData);
    }

    private void handleForwardFailure(ClusterNetwork network,
                                      HttpForwardRequest request,
                                      Cause cause,
                                      Option<ResolvedRoute> routeInfo,
                                      long startTime,
                                      HttpRequestContext httpCtx) {
        routeInfo.onPresent(info -> recordMetricsFailure(info, startTime, httpCtx.body().length, cause));
        log.warn("[{}] Forwarded request failed (cause chain: {})", request.requestId(), HttpError.causeChain(cause));
        sendForwardError(network, request, HttpError.clientMessage(cause));
    }

    private void sendForwardSuccess(ClusterNetwork network,
                                    HttpForwardRequest request,
                                    Serializer ser,
                                    HttpResponseData responseData) {
        Result.lift1(ser::encode, responseData)
              .onSuccess(payload -> sendForwardPayload(network, request, payload))
              .onFailure(cause -> logAndSendForwardError(network, request, "Response serialization failed", cause));
    }

    /// #2249 F5: a response that does not fit one cluster frame is never sent. The ingress's frame decoder would
    /// reject it and close the whole FORWARD lane from this node, failing every other forward on it. The slice has
    /// already run, so the request is answered, not refused: the ingress receives a small 502 ProblemDetail ("response
    /// too large to forward") as an ordinary answer, which it neither retries nor re-sends.
    private void sendForwardPayload(ClusterNetwork network, HttpForwardRequest request, byte[] payload) {
        var forwardResponse = forwardSuccess(request, payload);

        network.validateOutboundMessage(forwardResponse)
               .onSuccess(_ -> sendForwardResponse(network, request, forwardResponse))
               .onFailure(_ -> sendResponseTooLarge(network, request, payload.length));
    }

    private HttpForwardResponse forwardSuccess(HttpForwardRequest request, byte[] payload) {
        return new HttpForwardResponse(selfNodeId,
                                       request.correlationId(),
                                       request.requestId(),
                                       true,
                                       payload,
                                       request.pipeline());
    }

    private void sendForwardResponse(ClusterNetwork network, HttpForwardRequest request, HttpForwardResponse response) {
        network.send(request.sender(), response);
        log.trace("Sent forward success response [{}]", request.requestId());
    }

    private void sendResponseTooLarge(ClusterNetwork network, HttpForwardRequest request, int payloadBytes) {
        log.warn("[{}] Forwarded response encodes to {} bytes, over the cluster frame limit; answering 502 instead",
                 request.requestId(),
                 payloadBytes);
        var problem = ProblemDetail.problemDetail(HttpStatus.BAD_GATEWAY,
                                                  RESPONSE_TOO_LARGE_DETAIL,
                                                  "",
                                                  request.requestId());
        var response = problemResponseData(problem, Map.of("Content-Type", "application/problem+json"));

        Result.lift1(serializer.unwrap()::encode,
                     response)
              .onSuccess(encoded -> sendForwardResponse(network,
                                                        request,
                                                        forwardSuccess(request, encoded)))
              .onFailure(cause -> sendForwardError(network, request, RESPONSE_TOO_LARGE_DETAIL));
    }

    static final String RESPONSE_TOO_LARGE_DETAIL = "Response too large to forward from the node that served it";

    /// #2244 F1: the three refusals this receiver makes BEFORE any router or slice code runs (request undecodable,
    /// wire budget exhausted on arrival, no local route) prove the request was not applied here, so they are
    /// answered out of band and the sender may re-send them to another node whatever the method. Everything after
    /// dispatch (a slice failure, a response that cannot be encoded) goes back as [HttpForwardResponse] with
    /// `success=false`, which the sender treats as "may have been applied". A host authorization refusal is an
    /// ordinary 401/403 answer and is not re-sent anyway.
    private void sendForwardNotApplied(ClusterNetwork network, HttpForwardRequest request, NotAppliedReason reason) {
        network.send(request.sender(),
                     new HttpForwardNotApplied(selfNodeId,
                                               request.correlationId(),
                                               request.requestId(),
                                               reason,
                                               request.pipeline()));
        log.debug("Sent forward not-applied response [{}]: {}", request.requestId(), reason);
    }

    private void sendForwardError(ClusterNetwork network, HttpForwardRequest request, String errorMessage) {
        var forwardResponse = new HttpForwardResponse(selfNodeId,
                                                      request.correlationId(),
                                                      request.requestId(),
                                                      false,
                                                      errorMessage.getBytes(StandardCharsets.UTF_8),
                                                      request.pipeline());

        network.send(request.sender(), forwardResponse);
        log.trace("Sent forward error response [{}]: {}", request.requestId(), errorMessage);
    }

    @Override
    @Contract
    public void onHttpForwardResponse(HttpForwardResponse response) {
        httpForwarder.onPresent(fwd -> fwd.onHttpForwardResponse(response));
    }

    @Override
    @Contract
    public void onHttpForwardNotApplied(HttpForwardNotApplied notApplied) {
        httpForwarder.onPresent(fwd -> fwd.onHttpForwardNotApplied(notApplied));
    }

    @Override
    @Contract
    public org.pragmatica.lang.Unit onNodeDeparture(NodeId node) {
        httpForwarder.onPresent(forwarder -> forwarder.onNodeDeparture(node));

        return org.pragmatica.lang.Unit.unit();
    }

    @Override
    @Contract
    public void onNodeRemoved(MembershipDecision.NodeRemoved nodeRemoved) {
        httpForwarder.onPresent(fwd -> fwd.onNodeRemoved(nodeRemoved));
    }

    @Override
    @Contract
    public void onNodeDecommissioned(MembershipDecision.NodeDecommissioned nodeDecommissioned) {
        httpForwarder.onPresent(fwd -> fwd.onNodeDecommissioned(nodeDecommissioned));
    }

    // Self-shutdown cleanup hook: kept on TransportObservation stream because self-shutdown is not a cluster decision.
    @Override
    @Contract
    public void onSelfShutdown(TransportObservation.SelfShutdown selfShutdown) {
        httpForwarder.onPresent(fwd -> fwd.onSelfShutdown(selfShutdown));
    }

    private static final org.pragmatica.http.ContentType CONTENT_TYPE_PROBLEM = org.pragmatica.http.ContentType.contentType("application/problem+json",
                                                                                                                            org.pragmatica.http.ContentCategory.JSON);

    private static final Map<Integer, org.pragmatica.http.HttpStatus> STATUS_MAP = Map.ofEntries(Map.entry(200,
                                                                                                           org.pragmatica.http.HttpStatus.OK),
                                                                                                 Map.entry(201,
                                                                                                           org.pragmatica.http.HttpStatus.CREATED),
                                                                                                 Map.entry(202,
                                                                                                           org.pragmatica.http.HttpStatus.ACCEPTED),
                                                                                                 Map.entry(204,
                                                                                                           org.pragmatica.http.HttpStatus.NO_CONTENT),
                                                                                                 Map.entry(301,
                                                                                                           org.pragmatica.http.HttpStatus.MOVED_PERMANENTLY),
                                                                                                 Map.entry(302,
                                                                                                           org.pragmatica.http.HttpStatus.FOUND),
                                                                                                 Map.entry(304,
                                                                                                           org.pragmatica.http.HttpStatus.NOT_MODIFIED),
                                                                                                 Map.entry(307,
                                                                                                           org.pragmatica.http.HttpStatus.TEMPORARY_REDIRECT),
                                                                                                 Map.entry(308,
                                                                                                           org.pragmatica.http.HttpStatus.PERMANENT_REDIRECT),
                                                                                                 Map.entry(400,
                                                                                                           org.pragmatica.http.HttpStatus.BAD_REQUEST),
                                                                                                 Map.entry(401,
                                                                                                           org.pragmatica.http.HttpStatus.UNAUTHORIZED),
                                                                                                 Map.entry(403,
                                                                                                           org.pragmatica.http.HttpStatus.FORBIDDEN),
                                                                                                 Map.entry(404,
                                                                                                           org.pragmatica.http.HttpStatus.NOT_FOUND),
                                                                                                 Map.entry(405,
                                                                                                           org.pragmatica.http.HttpStatus.METHOD_NOT_ALLOWED),
                                                                                                 Map.entry(409,
                                                                                                           org.pragmatica.http.HttpStatus.CONFLICT),
                                                                                                 Map.entry(413,
                                                                                                           org.pragmatica.http.HttpStatus.REQUEST_ENTITY_TOO_LARGE),
                                                                                                 Map.entry(422,
                                                                                                           org.pragmatica.http.HttpStatus.UNPROCESSABLE_ENTITY),
                                                                                                 Map.entry(429,
                                                                                                           org.pragmatica.http.HttpStatus.TOO_MANY_REQUESTS),
                                                                                                 Map.entry(500,
                                                                                                           org.pragmatica.http.HttpStatus.INTERNAL_SERVER_ERROR),
                                                                                                 Map.entry(501,
                                                                                                           org.pragmatica.http.HttpStatus.NOT_IMPLEMENTED),
                                                                                                 Map.entry(502,
                                                                                                           org.pragmatica.http.HttpStatus.BAD_GATEWAY),
                                                                                                 Map.entry(503,
                                                                                                           org.pragmatica.http.HttpStatus.SERVICE_UNAVAILABLE),
                                                                                                 Map.entry(504,
                                                                                                           org.pragmatica.http.HttpStatus.GATEWAY_TIMEOUT));

    /// A problem with no cause behind it (route miss, not ready, loading, no forwarding, unexpected exception): `about:blank`.
    private void sendProblem(ResponseWriter response,
                             HttpStatus status,
                             String detail,
                             String instance,
                             String requestId) {
        writeProblem(response, ProblemDetail.problemDetail(status, detail, instance, requestId), requestId);
    }

    /// A problem a [Cause] caused: its `type` is derived from that cause (#2791, one function, [ProblemDetail#problemDetail]).
    private void sendProblem(ResponseWriter response,
                             Cause cause,
                             HttpStatus status,
                             String detail,
                             String instance,
                             String requestId) {
        writeProblem(response, ProblemDetail.problemDetail(cause, status, detail, instance, requestId), requestId);
    }

    /// The one encoder of a problem for the app listener's own client; the forwarded answers use [#problemResponseData].
    private void writeProblem(ResponseWriter response, ProblemDetail problem, String requestId) {
        response.header(ResponseWriter.X_REQUEST_ID, requestId)
                .header("X-Node-Id",
                        selfNodeId.id())
                .write(toServerStatus(problem.status()),
                       ProblemDetailJson.CODEC.encode(problem),
                       CONTENT_TYPE_PROBLEM);
    }

    /// The one encoder of a problem answered across a forward: the ingress replays status, headers and body.
    private static HttpResponseData problemResponseData(ProblemDetail problem, Map<String, String> headers) {
        return HttpResponseData.httpResponseData(problem.status(), headers, ProblemDetailJson.CODEC.encode(problem));
    }

    private static final int MAX_WARN_BODY_LENGTH = 200;
    /// The most one aggregated body can hold: the array a request body is copied into cannot exceed an int, so no
    /// declaration or ceiling lifts the effective limit past it (a `Content-Length` over it is refused 413 on the head,
    /// never counted in an int). Streaming storage (U2) lifts it.
    static final long IN_MEMORY_LIMIT = Integer.MAX_VALUE - 8L;
    private static final Cause NO_SERVING_ARTIFACT = Causes.cause("No slice artifact serves the upload route");

    private static final Cause NO_CONTENT_STORAGE = Causes.cause("upload-unavailable: this node has no content storage bound");

    private static final Cause PART_LIMIT_BUSY = Causes.cause("Too many multipart uploads are being checked at once; retry shortly");

    private void sendResponse(ResponseWriter response, HttpResponseData responseData, String requestId) {
        if (responseData.statusCode() >= 400) {
            var fullBody = new String(responseData.body(), StandardCharsets.UTF_8);
            var truncatedBody = fullBody.length() > MAX_WARN_BODY_LENGTH
                                ? fullBody.substring(0, MAX_WARN_BODY_LENGTH) + "...(truncated)"
                                : fullBody;

            log.warn("HTTP error response [{}]: {} body={}", requestId, responseData.statusCode(), truncatedBody);
            log.debug("HTTP error response full body [{}]: {}", requestId, fullBody);
        } else {
            log.trace("Sending response [{}]: {} {}", requestId, responseData.statusCode(), responseData.headers());
        }

        var writer = response.header(ResponseWriter.X_REQUEST_ID, requestId).header("X-Node-Id", selfNodeId.id());

        for (var entry : responseData.headers().entrySet()) {
            writer = writer.header(entry.getKey(), entry.getValue());
        }

        var contentType = Option.option(responseData.headers().get("Content-Type"))
                                .map(AppHttpServerAdapter::resolveContentType)
                                .or(CommonContentType.APPLICATION_JSON);

        writer.write(toServerStatus(responseData.statusCode()), responseData.body(), contentType);
    }

    private static org.pragmatica.http.ContentType resolveContentType(String headerText) {
        return matchCommonContentType(headerText).or(() -> org.pragmatica.http.ContentType.contentType(headerText,
                                                                                                       guessCategory(headerText)));
    }

    private static Option<org.pragmatica.http.ContentType> matchCommonContentType(String headerText) {
        return java.util.stream.Stream.<org.pragmatica.http.ContentType> of(CommonContentType.values())
                                      .filter(ct -> ct.headerText()
                                                      .equalsIgnoreCase(headerText))
                                      .findFirst()
                                      .map(Option::option)
                                      .orElseGet(Option::none);
    }

    private static org.pragmatica.http.ContentCategory guessCategory(String headerText) {
        var lower = headerText.toLowerCase(Locale.ROOT);

        if (lower.contains("json")) {
            return org.pragmatica.http.ContentCategory.JSON;
        }

        if (lower.startsWith("text/html") || lower.contains("html")) {
            return org.pragmatica.http.ContentCategory.HTML;
        }

        if (lower.contains("xml")) {
            return org.pragmatica.http.ContentCategory.XML;
        }

        if (lower.startsWith("text/")) {
            return org.pragmatica.http.ContentCategory.TEXT;
        }

        if (lower.contains("x-www-form-urlencoded")) {
            return org.pragmatica.http.ContentCategory.FORM_URLENCODED;
        }

        if (lower.contains("multipart/")) {
            return org.pragmatica.http.ContentCategory.MULTIPART;
        }

        return org.pragmatica.http.ContentCategory.BINARY;
    }

    private static org.pragmatica.http.HttpStatus toServerStatus(int code) {
        return Option.option(STATUS_MAP.get(code)).or(org.pragmatica.http.HttpStatus.INTERNAL_SERVER_ERROR);
    }

    record ResolvedRoute(Artifact artifact, MethodName method) {}

    private Option<ResolvedRoute> resolveRouteInfo(String httpMethod, String path) {
        return metricsCollector.flatMap(_ -> httpRoutePublisher.flatMap(pub -> pub.findLocalRoute(httpMethod, path))
                                                               .flatMap(this::toResolvedRoute));
    }

    private Option<ResolvedRoute> toResolvedRoute(LocalRouteInfo info) {
        return Artifact.artifact(info.artifactCoord())
                       .flatMap(artifact -> MethodName.methodName(info.sliceMethod()).map(method -> new ResolvedRoute(artifact,
                                                                                                                      method)))
                       .option();
    }

    private void recordMetricsStart(ResolvedRoute route) {
        metricsCollector.onPresent(mc -> mc.recordStart(route.artifact(), route.method()));
    }

    /// Rc6 f3a: the EXTERNAL arrival, counted when the route resolves and before the node's admission gate or any
    /// route rate limit runs. Requests refused earlier (authentication, no route, upload caps) have no resolved
    /// route and are not counted per artifact.
    private void recordArrival(ResolvedRoute route) {
        metricsCollector.onPresent(mc -> mc.recordArrival(route.artifact(),
                                                          route.method().name(),
                                                          Origin.EXTERNAL));
    }

    private void recordSettled(ResolvedRoute route, Settlement settlement) {
        metricsCollector.onPresent(mc -> mc.recordSettled(route.artifact(),
                                                          route.method().name(),
                                                          Origin.EXTERNAL,
                                                          settlement));
    }

    /// Admission refusal and the route rate limit are REJECTED; any other failure is FAILED.
    private static Settlement settlementOf(Cause cause) {
        return switch (cause) {
            case org.pragmatica.aether.invoke.InvocationAdmission.Error _ -> Settlement.REJECTED;
            case RateGuardError.LimitExceeded _ -> Settlement.REJECTED;
            default -> Settlement.FAILED;
        };
    }

    private void recordMetricsSuccess(ResolvedRoute route, long startTime, int requestBytes, int responseBytes) {
        var durationNs = System.nanoTime() - startTime;

        recordSettled(route, Settlement.COMPLETED);
        metricsCollector.onPresent(mc -> recordSuccessMetrics(mc, route, durationNs, requestBytes, responseBytes));
    }

    private void recordSuccessMetrics(InvocationMetricsCollector mc,
                                      ResolvedRoute route,
                                      long durationNs,
                                      int requestBytes,
                                      int responseBytes) {
        mc.recordComplete(route.artifact(), route.method());
        mc.recordSuccess(route.artifact(), route.method(), durationNs, requestBytes, responseBytes);
    }

    private void recordMetricsFailure(ResolvedRoute route, long startTime, int requestBytes, Cause cause) {
        var durationNs = System.nanoTime() - startTime;
        var errorType = cause.getClass().getSimpleName();

        recordSettled(route, settlementOf(cause));
        metricsCollector.onPresent(mc -> recordFailureMetrics(mc, route, durationNs, requestBytes, errorType));
    }

    private void recordFailureMetrics(InvocationMetricsCollector mc,
                                      ResolvedRoute route,
                                      long durationNs,
                                      int requestBytes,
                                      String errorType) {
        mc.recordComplete(route.artifact(), route.method());
        mc.recordFailure(route.artifact(), route.method(), durationNs, requestBytes, errorType);
    }
}
