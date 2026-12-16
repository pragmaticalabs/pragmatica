// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;
import java.util.function.LongSupplier;

import org.pragmatica.aether.http.ListenerStops;
import org.pragmatica.aether.slice.SliceState;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStore.DeliveryMetrics;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.TimeoutsConfig.ForwardingTimeouts;
import org.pragmatica.aether.http.forward.ForwardError;
import org.pragmatica.aether.http.forward.HttpForwarder;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.aether.management.route.ManagementRouteError;
import org.pragmatica.aether.management.route.MatchedRoute;
import org.pragmatica.aether.management.route.RouteTarget;
import org.pragmatica.aether.slice.delegation.TaskGroup;
import org.pragmatica.aether.slice.stream.SystemStreams;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.http.CommonContentType;
import org.pragmatica.http.ContentCategory;
import org.pragmatica.http.ContentType;
import org.pragmatica.aether.api.routes.AlertRoutes;
import org.pragmatica.aether.api.routes.ApiKeyRoutes;
import org.pragmatica.aether.api.routes.GossipKeyRoutes;
import org.pragmatica.aether.api.routes.WarningsRoutes;
import org.pragmatica.aether.api.routes.ClusterAwaitQuiescedRoute;
import org.pragmatica.aether.api.routes.ClusterConfigRoutes;
import org.pragmatica.aether.deployment.cluster.ClusterConfigApplier;
import org.pragmatica.aether.api.routes.ClusterGenerationRoutes;
import org.pragmatica.aether.api.routes.ClusterJournalRoutes;
import org.pragmatica.aether.api.routes.ClusterTopologyRoutes;
import org.pragmatica.aether.api.routes.ConfigRoutes;
import org.pragmatica.aether.api.routes.ControllerRoutes;
import org.pragmatica.aether.api.routes.DeployRoutes;
import org.pragmatica.aether.api.routes.DhtRoutes;
import org.pragmatica.aether.api.routes.LogLevelRoutes;
import org.pragmatica.aether.api.routes.ManagementRouter;
import org.pragmatica.aether.api.routes.MavenProtocolRoutes;
import org.pragmatica.aether.api.routes.MetricsRoutes;
import org.pragmatica.aether.api.routes.NodeIdRoutes;
import org.pragmatica.aether.api.routes.NodeLifecycleRoutes;
import org.pragmatica.aether.api.routes.NodeReplacementRoutes;
import org.pragmatica.aether.api.routes.UpgradeRunRoutes;
import org.pragmatica.aether.api.routes.CommunityPlacementRoutes;
import org.pragmatica.aether.api.routes.UnconfirmedMarkRoutes;
import org.pragmatica.aether.api.routes.ObservabilityRoutes;
import org.pragmatica.aether.api.routes.AbTestRoutes;
import org.pragmatica.aether.api.routes.RouteHandler;
import org.pragmatica.aether.api.routes.ScheduledTaskRoutes;
import org.pragmatica.aether.api.routes.SchemaRoutes;
import org.pragmatica.aether.api.routes.ProblemResponses;
import org.pragmatica.aether.api.routes.SliceRoutes;
import org.pragmatica.aether.api.routes.StatusRoutes;
import org.pragmatica.aether.api.routes.RetentionRoutes;
import org.pragmatica.aether.api.routes.StorageRoutes;
import org.pragmatica.aether.api.routes.StreamManager;
import org.pragmatica.aether.api.routes.StreamRoutes;
import org.pragmatica.aether.api.routes.TopicRoutes;
import org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardRequest;
import org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardResponse;
import org.pragmatica.aether.http.forward.HttpForwardMessage.Pipeline;
import org.pragmatica.aether.http.handler.HttpRequestContext;
import org.pragmatica.aether.http.handler.HttpResponseData;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.aether.http.handler.security.RoleEnforcer;
import org.pragmatica.aether.http.handler.security.RoutePermission;
import org.pragmatica.aether.http.handler.security.RoutePermissionRegistry;
import org.pragmatica.aether.http.handler.security.SecurityContext;
import org.pragmatica.aether.http.handler.security.SecurityContextHolder;
import org.pragmatica.aether.http.handler.security.SecurityPolicy;
import org.pragmatica.aether.http.security.AdminGrant.RequestScope;
import org.pragmatica.aether.http.security.AuditLog;
import org.pragmatica.aether.http.security.Authenticated;
import org.pragmatica.aether.http.security.SecurityError;
import org.pragmatica.aether.api.OperationalEvent;
import org.pragmatica.aether.config.ApiKeyEntry;
import org.pragmatica.aether.http.security.SecurityValidator;
import org.pragmatica.aether.invoke.InvocationTraceStore;
import org.pragmatica.aether.invoke.ScheduledTaskManager;
import org.pragmatica.aether.invoke.ScheduledTaskRegistry;
import org.pragmatica.aether.invoke.ScheduledTaskStateRegistry;
import org.pragmatica.aether.invoke.SliceInvoker;
import org.pragmatica.aether.deployment.DeploymentMap.SliceDeploymentInfo;
import org.pragmatica.aether.deployment.DeploymentMap.SliceInstanceInfo;
import org.pragmatica.aether.metrics.observability.HttpRequestObserver;
import org.pragmatica.aether.metrics.observability.ObservabilityRegistry;
import org.pragmatica.aether.metrics.observability.AetherMetrics;
import org.pragmatica.aether.http.AetherVersioningMetricsSink;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.concurrent.PublishSlot;
import org.pragmatica.aether.node.stream.ConsensusBatchCounters;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.node.StorageFactory.StorageSetup;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.aether.stream.StreamPartitionManager;
import org.pragmatica.aether.stream.StreamReadRouter;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.http.HttpMethod;
import org.pragmatica.http.HttpError;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.aether.api.routes.EntityCheckpointRoutes;
import org.pragmatica.aether.resource.entity.EntityCheckpointDriver;
import org.pragmatica.dht.DHTAntiEntropy;
import org.pragmatica.dht.DHTNode;
import org.pragmatica.dht.storage.DhtPrefixAccounting;
import org.pragmatica.http.routing.RouteSource;
import org.pragmatica.http.server.HttpServer;
import org.pragmatica.http.server.HttpServerError;
import org.pragmatica.http.server.HttpServerConfig;
import org.pragmatica.http.HttpRequest;
import org.pragmatica.http.server.ResponseWriter;
import org.pragmatica.aether.http.TlsRotation;
import org.pragmatica.storage.DegradeReporter;
import org.pragmatica.storage.PromotionManager;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.net.tcp.ClientAuthPolicy;
import org.pragmatica.net.tcp.QuicSslContextFactory;
import org.pragmatica.http.websocket.WebSocketEndpoint;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.Deadline;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.utility.react.ReactExecutor;

import io.micrometer.core.instrument.MeterRegistry;
import io.netty.channel.EventLoopGroup;
import io.netty.handler.codec.http3.Http3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Unit.unit;


public interface ManagementServer {
    Promise<Unit> start();
    Promise<Unit> stop();
    Promise<Unit> rotateCertificate(org.pragmatica.net.tcp.security.CertificateBundle newBundle);

    /// Binds the operator-event sink for certificate-rotation refusals (and their recovery).
    @Contract
    void setOperatorWarningSink(OperatorWarningSink sink);

    /// The port the HTTP/1.1 listener actually bound. Empty until that listener has bound, again after `stop()`, for the
    /// instant a certificate rotation swaps the listener, and always for an HTTP/3-only server (the QUIC listener reports only
    /// its configured port). For tests and diagnostics: a server configured with port 0 learns its real port here, so a test
    /// never probes a free port and then loses the race to rebind it.
    Option<Integer> boundPort();
    /// The real (Prometheus-backed) meter registry this server publishes `/metrics` from.
    /// Exposed so resource provisioning (#278) can inject the node's actual `MeterRegistry` into
    /// slice-facing interceptors instead of each factory fabricating its own disconnected one.
    MeterRegistry meterRegistry();

    /// A member's departure was confirmed on this node (the FSM's DEAD edge). Lets the operator-drain routes close the
    /// slice-floor refusal they raised for it (#1720): a refused target that departs gets its recovery on the
    /// transition, not at the next floor check of some other target.
    @SuppressWarnings("JBCT-RET-01")
    void onMemberDeparted(NodeId node);

    /// #1543 E: drain `node` for a replacement through the operator admission (never forced).
    Promise<Unit> admitReplacementDrain(NodeId node);
    /// Whether a drain of `node` is already commanded or reported by the node itself (#1543).
    boolean replacementDrainUnderWay(NodeId node);

    @SuppressWarnings("JBCT-RET-01")
    void onHttpForwardRequest(HttpForwardRequest request);

    @SuppressWarnings("JBCT-RET-01")
    void onHttpForwardResponse(HttpForwardResponse response);

    static ManagementServer managementServer(int port,
                                             Supplier<ManageableNode> nodeSupplier,
                                             EntityCheckpointDriver entityCheckpointDriver,
                                             AlertManager alertManager,
                                             ObservabilityConfigRegistry configRegistry,
                                             InvocationTraceStore traceStore,
                                             LogLevelRegistry logLevelRegistry,
                                             Option<DynamicConfigManager> dynamicConfigManager,
                                             ScheduledTaskRegistry scheduledTaskRegistry,
                                             ScheduledTaskManager scheduledTaskManager,
                                             SliceInvoker sliceInvoker,
                                             ScheduledTaskStateRegistry scheduledTaskStateRegistry,
                                             Option<TlsConfig> tls,
                                             SecurityValidator securityValidator,
                                             boolean securityEnabled,
                                             Supplier<Map<String, ApiKeyEntry>> configuredApiKeys,
                                             Option<EventLoopGroup> bossGroup,
                                             Option<EventLoopGroup> workerGroup,
                                             HttpProtocol httpProtocol,
                                             ForwardingTimeouts forwardingTimeouts,
                                             Option<ClusterNetwork> clusterNetwork,
                                             Option<Serializer> serializer,
                                             Option<Deserializer> deserializer,
                                             NodeLifecycleRoutes.DrainPort drainPort,
                                             NodeLifecycleRoutes.SliceFloor sliceFloor) {
        return new ManagementServerImpl(port,
                                        nodeSupplier,
                                        entityCheckpointDriver,
                                        alertManager,
                                        configRegistry,
                                        traceStore,
                                        logLevelRegistry,
                                        dynamicConfigManager,
                                        scheduledTaskRegistry,
                                        scheduledTaskManager,
                                        sliceInvoker,
                                        scheduledTaskStateRegistry,
                                        tls,
                                        securityValidator,
                                        securityEnabled,
                                        configuredApiKeys,
                                        bossGroup,
                                        workerGroup,
                                        httpProtocol,
                                        forwardingTimeouts,
                                        clusterNetwork,
                                        serializer,
                                        deserializer,
                                        drainPort,
                                        sliceFloor);
    }
}

class ManagementServerImpl implements ManagementServer {
    private static final Logger log = LoggerFactory.getLogger(ManagementServerImpl.class);
    private static final int MAX_CONTENT_LENGTH = 64 * 1024 * 1024;

    private final TlsRotation tlsRotation = TlsRotation.tlsRotation("management");
    private final int port;
    private final Supplier<ManageableNode> nodeSupplier;
    private final AlertManager alertManager;
    private final ObservabilityConfigRegistry configRegistry;
    private final InvocationTraceStore traceStore;
    private final LogLevelRegistry logLevelRegistry;
    private final AlertThresholdEvaluator thresholdEvaluator;
    private final StatusWebSocketHandler statusWsHandler;
    private final StatusWebSocketPublisher statusWsPublisher;
    private final EventWebSocketHandler eventWsHandler;
    private final EventWebSocketPublisher eventWsPublisher;
    private final ObservabilityRegistry observability;
    private final HttpRequestObserver requestObserver;
    private final Option<TlsConfig> tls;
    /// The validator the assembly built from the configured mode, called inside every request's scope in every mode: with
    /// security on it matches credentials, with security off it is the OFF validator (it serves every caller and mints
    /// the grant for the `security-off` principal). `securityEnabled` says only whether the result is enforced and audited.
    private final SecurityValidator securityValidator;
    /// The node's config-declared keys, so `GET /api/v1/cluster/keys` can report every credential
    /// this node accepts rather than only the cluster-held ones. A supplier, not a snapshot, so a
    /// future reloadable config is reflected without re-wiring the server.
    private final Supplier<Map<String, ApiKeyEntry>> configuredApiKeys;
    private final boolean securityEnabled;
    private final Option<EventLoopGroup> bossGroup;
    private final Option<EventLoopGroup> workerGroup;
    private final WebSocketAuthenticator wsAuthenticator;
    private final HttpProtocol httpProtocol;
    private final Option<ClusterNetwork> clusterNetwork;
    private final Option<Serializer> forwardSerializer;
    private final Option<Deserializer> forwardDeserializer;
    private final ForwardingTimeouts forwardingTimeouts;

    /// Below this much remaining wire budget a forwarded management request is refused instead of
    /// dispatched: the answer cannot reach the sender before its hop timeout fires.
    private static final TimeSpan RECEIVER_BUDGET_FLOOR = TimeSpan.timeSpan(50).millis();
    /// Re-send window of a management reply whose request carried no budget (`Deadline.NO_BUDGET`): the request budget a
    /// client's management call gets by default.
    private static final TimeSpan UNBUDGETED_REPLY_WINDOW = TimeSpan.timeSpan(10).seconds();

    private final ForwardReplyResender replyResender = ForwardReplyResender.forwardReplyResender();
    private final NodeLifecycleRoutes.SliceFloor sliceFloor;
    private final NodeLifecycleRoutes nodeLifecycleRoutes;

    private final AtomicReference<Option<HttpForwarder>> mgmtForwarderRef = new AtomicReference<>(Option.empty());

    /// #1456: a publish slot, not a bare reference. `stop()` closes it, so a bind that lands
    /// afterwards is handed straight back to its publisher to close instead of being stored where
    /// nobody will ever look again.
    private final PublishSlot<HttpServer> serverSlot = PublishSlot.publishSlot();
    private final PublishSlot<HttpServer> h3ServerSlot = PublishSlot.publishSlot();

    /// #1456 test seam: runs between the H1 bind completing and the just-bound server being published to
    /// [#serverSlot], so a test can call `stop()` inside that window. The window is sub-millisecond in
    /// production, which is why the race is only reachable deterministically from here. No-op unless a test
    /// installs a hook.
    private volatile Runnable beforePublish = () -> {};

    /// #642: the only route source that arms a periodic task. Held so stop() can cancel its sweep —
    /// route sources are otherwise fire-and-forget, and this one outlived its node on the shared
    /// scheduler.
    private final AtomicReference<ApiKeyRoutes> apiKeyRoutesRef = new AtomicReference<>();
    /// The assembled route table, or the cause that refused it (a route name registered twice). A refused table never serves:
    /// [#start()] fails with the cause, so the node does not come up with one handler silently hiding another.
    private final Result<ManagementRouter> router;
    private final StatusRoutes statusRoutes;
    private final JsonMapper probeJsonMapper;
    private final List<RouteHandler> legacyRoutes;

    ManagementServerImpl(int port,
                         Supplier<ManageableNode> nodeSupplier,
                         EntityCheckpointDriver entityCheckpointDriver,
                         AlertManager alertManager,
                         ObservabilityConfigRegistry configRegistry,
                         InvocationTraceStore traceStore,
                         LogLevelRegistry logLevelRegistry,
                         Option<DynamicConfigManager> dynamicConfigManager,
                         ScheduledTaskRegistry scheduledTaskRegistry,
                         ScheduledTaskManager scheduledTaskManager,
                         SliceInvoker sliceInvoker,
                         ScheduledTaskStateRegistry scheduledTaskStateRegistry,
                         Option<TlsConfig> tls,
                         SecurityValidator securityValidator,
                         boolean securityEnabled,
                         Supplier<Map<String, ApiKeyEntry>> configuredApiKeys,
                         Option<EventLoopGroup> bossGroup,
                         Option<EventLoopGroup> workerGroup,
                         HttpProtocol httpProtocol,
                         ForwardingTimeouts forwardingTimeouts,
                         Option<org.pragmatica.consensus.net.ClusterNetwork> clusterNetwork,
                         Option<org.pragmatica.serialization.Serializer> serializer,
                         Option<org.pragmatica.serialization.Deserializer> deserializer,
                         NodeLifecycleRoutes.DrainPort drainPort,
                         NodeLifecycleRoutes.SliceFloor sliceFloor) {
        this(port,
             nodeSupplier,
             entityCheckpointDriver,
             alertManager,
             configRegistry,
             traceStore,
             logLevelRegistry,
             dynamicConfigManager,
             scheduledTaskRegistry,
             scheduledTaskManager,
             sliceInvoker,
             scheduledTaskStateRegistry,
             tls,
             securityValidator,
             securityEnabled,
             configuredApiKeys,
             bossGroup,
             workerGroup,
             httpProtocol,
             forwardingTimeouts,
             clusterNetwork,
             serializer,
             deserializer,
             drainPort,
             sliceFloor,
             ManagementRouter::managementRouter);
    }

    /// Test seam (the package-private assembly hook, a no-op in production): `routerAssembly` builds the router from the
    /// route sources this server declares. Production passes [ManagementRouter#managementRouter]; a test may add a probe
    /// route, and dispatch still runs through this server's own security gate and request scope.
    ManagementServerImpl(int port,
                         Supplier<ManageableNode> nodeSupplier,
                         EntityCheckpointDriver entityCheckpointDriver,
                         AlertManager alertManager,
                         ObservabilityConfigRegistry configRegistry,
                         InvocationTraceStore traceStore,
                         LogLevelRegistry logLevelRegistry,
                         Option<DynamicConfigManager> dynamicConfigManager,
                         ScheduledTaskRegistry scheduledTaskRegistry,
                         ScheduledTaskManager scheduledTaskManager,
                         SliceInvoker sliceInvoker,
                         ScheduledTaskStateRegistry scheduledTaskStateRegistry,
                         Option<TlsConfig> tls,
                         SecurityValidator securityValidator,
                         boolean securityEnabled,
                         Supplier<Map<String, ApiKeyEntry>> configuredApiKeys,
                         Option<EventLoopGroup> bossGroup,
                         Option<EventLoopGroup> workerGroup,
                         HttpProtocol httpProtocol,
                         ForwardingTimeouts forwardingTimeouts,
                         Option<org.pragmatica.consensus.net.ClusterNetwork> clusterNetwork,
                         Option<org.pragmatica.serialization.Serializer> serializer,
                         Option<org.pragmatica.serialization.Deserializer> deserializer,
                         NodeLifecycleRoutes.DrainPort drainPort,
                         NodeLifecycleRoutes.SliceFloor sliceFloor,
                         Fn1<Result<ManagementRouter>, RouteSource[]> routerAssembly) {
        this.sliceFloor = sliceFloor;
        this.port = port;
        this.nodeSupplier = nodeSupplier;
        this.alertManager = alertManager;
        this.configRegistry = configRegistry;
        this.traceStore = traceStore;
        this.logLevelRegistry = logLevelRegistry;
        this.securityValidator = securityValidator;
        this.securityEnabled = securityEnabled;
        this.configuredApiKeys = configuredApiKeys == null
                                 ? Map::of
                                 : configuredApiKeys;
        this.bossGroup = bossGroup;
        this.workerGroup = workerGroup;
        this.httpProtocol = httpProtocol;
        this.clusterNetwork = clusterNetwork;
        this.forwardSerializer = serializer;
        this.forwardDeserializer = deserializer;
        this.forwardingTimeouts = forwardingTimeouts;
        this.wsAuthenticator = WebSocketAuthenticator.webSocketAuthenticator(securityValidator, securityEnabled);
        this.thresholdEvaluator = AlertThresholdEvaluator.alertThresholdEvaluator(nodeSupplier, alertManager);
        this.statusWsHandler = new StatusWebSocketHandler(wsAuthenticator);
        this.statusWsPublisher = StatusWebSocketPublisher.statusWebSocketPublisher(statusWsHandler,
                                                                                   () -> buildStatusJson(nodeSupplier));
        this.eventWsHandler = new EventWebSocketHandler(wsAuthenticator);
        this.eventWsPublisher = EventWebSocketPublisher.eventWebSocketPublisher(eventWsHandler,
                                                                                () -> nodeSupplier.get()
                                                                                                  .eventAggregator(),
                                                                                ManagementServerImpl::buildEventsJson);
        this.observability = ObservabilityRegistry.prometheus();
        this.requestObserver = HttpRequestObserver.httpRequestObserver(observability);
        this.tls = tls;
        this.probeJsonMapper = JsonMapper.defaultJsonMapper();
        var routeSources = new ArrayList<RouteSource>();

        this.statusRoutes = StatusRoutes.statusRoutes(nodeSupplier,
                                                      () -> nodeSupplier.get()
                                                                        .appHttpServer());
        routeSources.add(statusRoutes);
        routeSources.add(AlertRoutes.alertRoutes(alertManager));
        routeSources.add(org.pragmatica.aether.api.routes.CertificateRoutes.certificateRoutes(nodeSupplier));
        routeSources.add(LogLevelRoutes.logLevelRoutes(logLevelRegistry));
        routeSources.add(ObservabilityRoutes.observabilityRoutes(configRegistry, traceStore));
        routeSources.add(ControllerRoutes.controllerRoutes(nodeSupplier));
        routeSources.add(SliceRoutes.sliceRoutes(nodeSupplier));
        routeSources.add(MetricsRoutes.metricsRoutes(nodeSupplier, observability));
        routeSources.add(DeployRoutes.deployRoutes(nodeSupplier));
        routeSources.add(AbTestRoutes.abTestRoutes(nodeSupplier));
        this.nodeLifecycleRoutes = NodeLifecycleRoutes.withDrainPort(nodeSupplier, drainPort, sliceFloor);
        routeSources.add(nodeLifecycleRoutes);
        routeSources.add(NodeReplacementRoutes.nodeReplacementRoutes(nodeSupplier));
        routeSources.add(UpgradeRunRoutes.upgradeRunRoutes(nodeSupplier));
        routeSources.add(UnconfirmedMarkRoutes.unconfirmedMarkRoutes(nodeSupplier));
        routeSources.add(CommunityPlacementRoutes.communityPlacementRoutes(nodeSupplier));
        routeSources.add(ScheduledTaskRoutes.scheduledTaskRoutes(scheduledTaskRegistry,
                                                                 scheduledTaskManager,
                                                                 nodeSupplier,
                                                                 sliceInvoker,
                                                                 scheduledTaskStateRegistry));
        routeSources.add(ClusterTopologyRoutes.clusterTopologyRoutes(nodeSupplier));
        routeSources.add(ClusterJournalRoutes.clusterJournalRoutes(nodeSupplier));
        routeSources.add(ClusterGenerationRoutes.clusterGenerationRoutes(nodeSupplier));
        routeSources.add(EntityCheckpointRoutes.entityCheckpointRoutes(entityCheckpointDriver,
                                                                       () -> nodeSupplier.get()
                                                                                         .kvStore()));
        routeSources.add(ClusterAwaitQuiescedRoute.clusterAwaitQuiescedRoute(nodeSupplier));
        routeSources.add(WarningsRoutes.warningsRoutes(nodeSupplier));
        routeSources.add(nodeSupplier.get()
                                     .clusterTopologyManager()
                                     .map(ClusterConfigApplier::clusterConfigApplier)
                                     .map(applier -> ClusterConfigRoutes.clusterConfigRoutes(nodeSupplier, applier))
                                     .or(ClusterConfigRoutes.clusterConfigRoutes(nodeSupplier)));
        routeSources.add(SchemaRoutes.schemaRoutes(nodeSupplier));
        routeSources.add(TopicRoutes.topicRoutes(nodeSupplier));
        routeSources.add(StreamRoutes.streamRoutes(nodeSupplier,
                                                   nodeSupplier.get().consumerGroupCoordinator(),
                                                   nodeSupplier.get().consumerGroupRegistry()));
        routeSources.add(org.pragmatica.aether.api.routes.StreamApiRoutes.streamApiRoutes(nodeSupplier,
                                                                                          nodeSupplier.get()
                                                                                                      .streamNamespacesService(),
                                                                                          nodeSupplier.get()
                                                                                                      .consumerGroupCoordinator(),
                                                                                          nodeSupplier.get()
                                                                                                      .consumerGroupRegistry()));
        routeSources.add(org.pragmatica.aether.api.routes.StreamNamespacesRoutes.streamNamespacesRoutes(nodeSupplier.get()
                                                                                                                    .streamNamespacesService()));
        routeSources.add(StorageRoutes.storageRoutes(nodeSupplier));
        routeSources.add(RetentionRoutes.retentionRoutes(nodeSupplier));
        var apiKeyRoutes = ApiKeyRoutes.apiKeyRoutes(nodeSupplier, configuredApiKeys);

        apiKeyRoutesRef.set(apiKeyRoutes);
        routeSources.add(apiKeyRoutes);
        routeSources.add(GossipKeyRoutes.gossipKeyRoutes(nodeSupplier));
        routeSources.add(org.pragmatica.aether.api.routes.BackupRoutes.backupRoutes(nodeSupplier));
        routeSources.add(DhtRoutes.dhtRoutes(nodeSupplier));
        routeSources.add(org.pragmatica.aether.api.routes.VersionRoutes.versionRoutes(nodeSupplier));
        routeSources.add(org.pragmatica.aether.api.routes.WorkerRoutes.workerRoutes(nodeSupplier));
        routeSources.add(org.pragmatica.aether.api.routes.CommunityRoutes.communityRoutes(nodeSupplier));
        routeSources.add(NodeIdRoutes.nodeIdRoutes(nodeSupplier));
        // #525: turns declared-but-unbuilt routes into an honest 501 instead of a bare 404.
        // Registration order is irrelevant (route names are unique); registration itself is not —
        // dropping this source silently resurrects the dead-route class. Reasons live per-route in
        // NotImplementedRoutes, and ManagementRouteCoverageTest fails if a route loses its handler.
        routeSources.add(org.pragmatica.aether.api.routes.NotImplementedRoutes.notImplementedRoutes());
        dynamicConfigManager.onPresent(dcm -> routeSources.add(ConfigRoutes.configRoutes(dcm, nodeSupplier)));
        this.router = routerAssembly.apply(routeSources.toArray(RouteSource[]::new));
        // #520 — the publication gate inside MavenProtocolRoutes must see the SAME posture this
        // server gates management auth on. `securityEnabled` is `config.appHttp().managementSecurityEnabled()`
        // (see ManagementAssembly), so `false` means the management plane's `security_mode = NONE`: no SecurityContext is
        // ever bound and OPERATOR is structurally unholdable. Passing it here unifies the two
        // half-overlapping dev switches instead of leaving the route with its own env-only bypass.
        this.legacyRoutes = List.of(MavenProtocolRoutes.mavenProtocolRoutes(nodeSupplier, () -> securityEnabled));
        installVersioningMetricsSink(nodeSupplier, observability);
    }

    /// Package-visible so a test can ask the router this server actually assembled which handler each declared route resolves to
    /// (#1921). Not a second assembly: the same instance `dispatchManagementRequest` calls.
    Result<ManagementRouter> router() {
        return router;
    }

    /// #198 §11.1: install the AetherMetrics-backed versioning sink into the node's
    /// `HttpRoutePublisher` so versioned-request / deprecated / missing-header counters reach the
    /// Micrometer registry owned here. No-op when the app HTTP server has no publisher.
    @Contract
    private static void installVersioningMetricsSink(Supplier<ManageableNode> nodeSupplier,
                                                     ObservabilityRegistry observability) {
        var sink = AetherVersioningMetricsSink.aetherVersioningMetricsSink(AetherMetrics.aetherMetrics(observability));

        nodeSupplier.get()
                    .appHttpServer()
                    .httpRoutePublisher()
                    .onPresent(publisher -> publisher.setVersioningMetricsSink(sink));
    }

    @Override
    public Option<Integer> boundPort() {
        return serverSlot.current()
                         .map(HttpServer::port);
    }

    @Override
    public MeterRegistry meterRegistry() {
        return observability.registry();
    }

    @Override
    public Promise<Unit> start() {
        return router.async()
                     .flatMap(_ -> startListeners());
    }

    private Promise<Unit> startListeners() {
        log.info("Starting management server on port {} (protocol: {})", port, httpProtocol);
        if (httpProtocol.includesH1()) {
            return startH1Server().flatMap(_ -> httpProtocol.includesH3()
                                                ? startH3Server()
                                                : Promise.success(unit()));
        }

        return startH3Server();
    }

    private Promise<Unit> startH1Server() {
        var serverConfig = buildServerConfig();
        java.util.function.BiConsumer<HttpRequest, ResponseWriter> handler = httpProtocol == HttpProtocol.BOTH
                                                                             ? this::handleRequestWithAltSvc
                                                                             : this::handleRequest;
        var serverPromise = bossGroup.flatMap(bg -> workerGroup.map(wg -> HttpServer.httpServer(serverConfig,
                                                                                                handler,
                                                                                                bg,
                                                                                                wg)))
                                     .or(HttpServer.httpServer(serverConfig, handler));

        return serverPromise.flatMap(this::registerStartedH1Server)
                            .onFailure(cause -> log.error("Failed to start management server on port {}: {}",
                                                          port,
                                                          cause.message()));
    }

    private Promise<Unit> startH3Server() {
        // #2310: the h3 ALPN token, without which no HTTP/3 client completes the QUIC handshake
        var quicTls = tls.map(cfg -> QuicSslContextFactory.createServer(cfg,
                                                                        ClientAuthPolicy.NOT_REQUESTED,
                                                                        Http3.supportedApplicationProtocols()))
                         .or(QuicSslContextFactory.createSelfSignedServer(Http3.supportedApplicationProtocols()));
        // A QUIC context that cannot be built refuses the start: an HTTP/3 listener configured for TLS must not
        // silently not exist (nor, in BOTH mode, leave the node reporting a start that bound only some listeners).
        return quicTls.fold(cause -> quicTlsRefused("management-h3", cause), this::startH3WithSslContext);
    }

    private Promise<Unit> quicTlsRefused(String serverName, Cause cause) {
        var failure = new HttpServerError.TlsFailed(serverName, port, cause);

        log.error("HTTP server '{}' will not start: {}", serverName, failure.message());

        return failure.promise();
    }

    private Promise<Unit> startH3WithSslContext(io.netty.handler.codec.quic.QuicSslContext quicSslContext) {
        var serverConfig = HttpServerConfig.httpServerConfig("management-h3", port).withMaxContentLength(MAX_CONTENT_LENGTH);
        var serverPromise = workerGroup.map(wg -> HttpServer.http3Server(serverConfig,
                                                                         quicSslContext,
                                                                         this::handleRequest,
                                                                         wg))
                                       .or(HttpServer.http3Server(serverConfig, quicSslContext, this::handleRequest));

        return serverPromise.flatMap(this::registerStartedH3Server)
                            .onFailure(cause -> log.error("Failed to start management HTTP/3 server on port {}: {}",
                                                          port,
                                                          cause.message()));
    }

    private HttpServerConfig buildServerConfig() {
        var statusWsEndpoint = WebSocketEndpoint.webSocketEndpoint("/ws/status", statusWsHandler);
        var eventWsEndpoint = WebSocketEndpoint.webSocketEndpoint("/ws/events", eventWsHandler);
        var config = HttpServerConfig.httpServerConfig("management", port)
                                     .withMaxContentLength(MAX_CONTENT_LENGTH)
                                     .withWebSocket(statusWsEndpoint)
                                     .withWebSocket(eventWsEndpoint);
        // #967: the node's cluster TlsConfig is Mutual, which makes every listener built from it
        // demand a cluster-CA client certificate. That is right for node-to-node transport and wrong
        // here: management callers authenticate with an API key, and under `auto_generate` the CA is
        // never written to disk, so no operator could present one. It also made the container
        // liveness probe unsatisfiable under any scheme.
        return tls.map(TlsConfig::serverAuthOnly)
                  .map(config::withTls)
                  .or(config);
    }

    /// #1456: the bind can complete after `stop()` has already run. `publishOrReclaim` hands the
    /// server back when the slot is closed, and this side then closes it — nothing else holds a
    /// reference to it, so otherwise its port stays bound, unreachable, for the life of the process.
    ///
    /// `stop()` deliberately does NOT wait for `start()`: #1308 established that a start can stay
    /// pending indefinitely when quorum cannot form, and escaping that is the abort path's purpose.
    /// Closing from the losing publisher's own thread needs no wait at all.
    private Promise<Unit> registerStartedH1Server(HttpServer server) {
        beforePublish.run();

        return serverSlot.publishOrReclaim(server)
                         .fold(() -> activateH1Server(server),
                               ManagementServerImpl::stopOrphanedServer);
    }

    /// #1456 test seam — see [#beforePublish].
    @Contract
    void beforePublishForTest(Runnable hook) {
        beforePublish = hook;
    }

    /// #3754 test seam: the resender [#stop()] must end.
    ForwardReplyResender replyResenderForTest() {
        return replyResender;
    }

    private Promise<Unit> activateH1Server(HttpServer server) {
        onServerStarted(server);

        return Promise.success(unit());
    }

    private Promise<Unit> registerStartedH3Server(HttpServer server) {
        return h3ServerSlot.publishOrReclaim(server)
                           .fold(() -> logH3ServerStarted(server),
                                 ManagementServerImpl::stopOrphanedServer);
    }

    private static Promise<Unit> logH3ServerStarted(HttpServer server) {
        log.info("Management HTTP/3 QUIC server started on port {}", server.port());

        return Promise.success(unit());
    }

    private static Promise<Unit> stopOrphanedServer(HttpServer server) {
        log.warn("Management listener on port {} bound after stop() had already run — closing the orphan (#1456)",
                 server.port());

        return server.stop();
    }

    private void handleRequestWithAltSvc(HttpRequest request, ResponseWriter response) {
        response.header("Alt-Svc", "h3=\":" + port + "\"; ma=3600");
        handleRequest(request, response);
    }

    @Override
    public Promise<Unit> stop() {
        // #3754: ends the lifetime of the reply re-sends, so none armed before this runs after it.
        replyResender.stop();
        thresholdEvaluator.stop();
        statusWsPublisher.stop();
        eventWsPublisher.stop();
        Option.option(apiKeyRoutesRef.get()).onPresent(ApiKeyRoutes::stop);
        // #1456: close() is what orders this against an in-flight start — every later publish is
        // handed back to its publisher to close rather than stored here.
        var h1Stop = serverSlot.close()
                               .map(server -> server.stop()
                                                    .onSuccessRun(() -> log.info("Management HTTP/1.1 server stopped")))
                               .or(Promise.success(unit()));
        var h3Stop = h3ServerSlot.close()
                                 .map(server -> server.stop()
                                                      .onSuccessRun(() -> log.info("Management HTTP/3 server stopped")))
                                 .or(Promise.success(unit()));

        return ListenerStops.bothStopped(h1Stop, h3Stop);
    }

    @Override
    public Promise<Unit> rotateCertificate(org.pragmatica.net.tcp.security.CertificateBundle newBundle) {
        log.info("Rotating management server TLS certificate");
        // The new TLS material is built before the running listeners are touched: a bundle that does not build is
        // refused and the current certificate keeps serving, instead of stopping the listeners and restarting them
        // without TLS.
        return tlsRotation.validate(newBundle,
                                    httpProtocol.includesH1(),
                                    httpProtocol.includesH3())
                          .fold(tlsRotation::<Unit> refuse,
                                _ -> stopHttpServers().flatMap(_ -> restartWithNewBundle(newBundle))
                                                    .onSuccessRun(tlsRotation::applied));
    }

    @Contract
    @Override
    public void setOperatorWarningSink(OperatorWarningSink sink) {
        tlsRotation.useSink(sink);
    }

    /// Certificate rotation empties the slots with `take()` rather than `close()`: the listeners are
    /// being replaced, not shut down, so the slots must stay publishable. A rotation racing a `stop()`
    /// finds them already CLOSED, and the replacement listeners are then closed by their publisher.
    ///
    /// #1612: a stop that fails is logged and the restart goes ahead ([ListenerStops#stoppedForRestart]).
    private Promise<Unit> stopHttpServers() {
        var h1Stop = serverSlot.take().map(HttpServer::stop).or(Promise.success(unit()));
        var h3Stop = h3ServerSlot.take().map(HttpServer::stop).or(Promise.success(unit()));

        return ListenerStops.stoppedForRestart(ListenerStops.bothStopped(h1Stop, h3Stop), log, "Management listeners");
    }

    @SuppressWarnings("JBCT-PAT-01")
    private Promise<Unit> restartWithNewBundle(org.pragmatica.net.tcp.security.CertificateBundle newBundle) {
        var newTlsConfig = buildTlsFromBundle(newBundle);
        var protocol = httpProtocol;

        if (protocol.includesH1()) {
            return restartH1WithTls(newTlsConfig).flatMap(_ -> protocol.includesH3()
                                                               ? restartH3WithBundle(newBundle)
                                                               : Promise.success(unit()));
        }

        return restartH3WithBundle(newBundle);
    }

    private Promise<Unit> restartH1WithTls(Option<TlsConfig> newTls) {
        var statusWsEndpoint = WebSocketEndpoint.webSocketEndpoint("/ws/status", statusWsHandler);
        var eventWsEndpoint = WebSocketEndpoint.webSocketEndpoint("/ws/events", eventWsHandler);
        var config = HttpServerConfig.httpServerConfig("management", port)
                                     .withMaxContentLength(MAX_CONTENT_LENGTH)
                                     .withWebSocket(statusWsEndpoint)
                                     .withWebSocket(eventWsEndpoint);
        var serverConfig = newTls.map(config::withTls).or(config);
        java.util.function.BiConsumer<HttpRequest, ResponseWriter> handler = httpProtocol == HttpProtocol.BOTH
                                                                             ? this::handleRequestWithAltSvc
                                                                             : this::handleRequest;
        var serverPromise = bossGroup.flatMap(bg -> workerGroup.map(wg -> HttpServer.httpServer(serverConfig,
                                                                                                handler,
                                                                                                bg,
                                                                                                wg)))
                                     .or(HttpServer.httpServer(serverConfig, handler));

        return serverPromise.flatMap(this::registerStartedH1Server)
                            .onSuccess(_ -> log.info("Management HTTP/1.1 server restarted with new certificate"))
                            .onFailure(cause -> log.error("Failed to restart management HTTP/1.1 server: {}",
                                                          cause.message()));
    }

    private Promise<Unit> restartH3WithBundle(org.pragmatica.net.tcp.security.CertificateBundle newBundle) {
        var quicTls = QuicSslContextFactory.createServerFromBundle(newBundle,
                                                                   ClientAuthPolicy.NOT_REQUESTED,
                                                                   Http3.supportedApplicationProtocols());

        return quicTls.map(this::startH3WithSslContext)
                      .onFailure(cause -> log.error("Failed to create QUIC SSL context for management server rotation: {}",
                                                    cause.message()))
                      .or(Promise.success(unit()));
    }

    private static Option<TlsConfig> buildTlsFromBundle(org.pragmatica.net.tcp.security.CertificateBundle bundle) {
        var identity = new TlsConfig.Identity.FromProvider(bundle.certificatePem(), bundle.privateKeyPem());
        // #967: server-auth only, matching buildServerConfig(). Carrying the CA as clientAuth here
        // would re-arm ClientAuth.REQUIRE on the first certificate rotation, so a cluster that
        // bootstrapped fine would lose its management API hours later — the harder bug to find.
        return Option.some(new TlsConfig.Server(identity, Option.<TlsConfig.Trust> none()));
    }

    private static long activeSliceCount(ManageableNode node) {
        return node.deploymentMap()
                   .byNode(node.self())
                   .values()
                   .stream()
                   .filter(SliceState.ACTIVE::equals)
                   .count();
    }

    private void onServerStarted(HttpServer server) {
        thresholdEvaluator.start();
        statusWsPublisher.start();
        eventWsPublisher.start();
        observability.registerTransportMetrics(() -> nodeSupplier.get()
                                                                 .transportMetrics());
        // #1573: both gauges were declared and never registered, so the soak dashboards' queries for
        // them read nothing. Cluster size is the membership FSM's counted set (MEMBER + SUSPECT, all roles);
        // active slices are this node's ACTIVE instances.
        observability.registerNodeCount(() -> nodeSupplier.get()
                                                          .membershipFsm()
                                                          .countedMembers()
                                                          .size());
        observability.registerSliceCount(() -> activeSliceCount(nodeSupplier.get()));
        // #674: consensus-load counters on the Prometheus surface, same key vocabulary as the
        // comprehensive response's consensus block (RabiaMetrics.counterMap()).
        observability.registerConsensusMetrics(() -> nodeSupplier.get()
                                                                 .snapshotCollector()
                                                                 .consensusSnapshot()
                                                                 .counterMap());
        registerStreamMemoryMetrics();
        registerStoragePromotionMetrics();
        registerDhtCatchUpMetrics();
        registerKvDispatchMetrics();
        var transport = tls.isPresent()
                        ? "HTTPS"
                        : "HTTP";

        log.info("{} management server started on port {} (protocol: {})", transport, port, httpProtocol);
    }

    private void registerStreamMemoryMetrics() {
        var spm = nodeSupplier.get().streamPartitionManager();
        Supplier<Number> usedBytes = spm::totalAllocatedBytes;
        Supplier<Number> usedRatio = () -> computeStreamMemoryRatio(spm);
        // #2201 A-14: safety-relevant seams still at their default on a node with a WAL; anything but 0 is a wiring defect.
        Supplier<Number> unboundSafetySeams = spm::unboundSafetySeamCount;
        // #2201 D-01: partitions whose WAL fail-stopped; 0 from boot, at least 1 while a partition refuses every publish.
        Supplier<Number> failStoppedWals = spm::failStoppedWalCount;

        observability.gauge("aether.streams.memory.used.bytes", usedBytes);
        observability.gauge("aether.streams.memory.used.ratio", usedRatio);
        observability.gauge("aether.streams.seams.unbound.safety", unboundSafetySeams);
        observability.gauge("aether.streams.wal.failstopped", failStoppedWals);
        registerTruncationBelowVisibleMetrics(spm);
        registerConsensusBatchMetrics();
    }

    /// #2981 step 2 (design 2.2 check 3): truncations asked to cut below a ring's visible offset, by outcome. `refused` (CF >= 2) is a
    /// defect count and should read 0; `retracted` (CF = 1 or non-durable) is an operating count of legitimate rejoin repairs.
    private void registerTruncationBelowVisibleMetrics(StreamPartitionManager spm) {
        Supplier<Number> refused = spm::truncationRefusedBelowVisible;
        Supplier<Number> retracted = spm::truncationRetractedBelowVisible;

        observability.gauge("aether.stream.truncation.below_visible", refused, "outcome", "refused");
        observability.gauge("aether.stream.truncation.below_visible", retracted, "outcome", "retracted");
    }

    /// #2590: consumer progress's load on consensus, cumulative since boot -- the batches the cursor command writer proposed
    /// and their commands by key class. The S7 arms compare them before and after progress moves off consensus.
    /// The node is an adapter boundary here: a node double (a Mockito mock) answers `null` for an accessor it does not stub,
    /// and a missing instrument must not stop the management server from starting.
    @Contract
    private void registerConsensusBatchMetrics() {
        Option.option(nodeSupplier.get().consensusBatchCounters()).onPresent(this::registerConsensusBatchGauges);
    }

    private void registerConsensusBatchGauges(ConsensusBatchCounters counters) {
        Supplier<Number> batches = counters::batches;

        observability.gauge("aether.consensus.cursor.batches", batches);
        for (var keyClass : ConsensusBatchCounters.KeyClass.values()) {
            Supplier<Number> commands = () -> counters.commands(keyClass);

            observability.gauge("aether.consensus.cursor.commands",
                                commands,
                                "class",
                                keyClass.name().toLowerCase(Locale.ROOT));
        }
    }

    /// D1 (KVStore dispatcher design §3.6): the node store's delivery metrics, read from the store at each scrape. `lag.batches` is
    /// seq-based (`enqueuedSeq - deliveredSeq`); `queue.bytes` is an ESTIMATE of the retained old and new values; the high-water
    /// marks and read-ahead counters carry a `phase` tag (`live`, `replay`). The `kv-dispatch-lagging` warning watches the slope of
    /// the first two. The node is an adapter boundary here, as for the consensus batch counters: a node double that answers `null`
    /// for its store registers nothing.
    @Contract
    private void registerKvDispatchMetrics() {
        Option.option(nodeSupplier.get().kvStore()).onPresent(this::registerKvDispatchGauges);
        nodeSupplier.get().reactExecutors().forEach(this::registerReactGauges);
    }

    /// D1-react (KVStore dispatcher design §3.6, owner ruling 7): per C9 component, its react queue depth and high-water mark,
    /// and the side-effect reactions the engine-alive gate dropped. Measured only: no alarm, no overflow policy.
    private void registerReactGauges(ReactExecutor executor) {
        reactGauge("aether.react.queue.depth", executor, executor::queueDepth);
        reactGauge("aether.react.queue.high.water", executor, executor::highWater);
        reactGauge("aether.react.dropped.engine.stopped", executor, executor::droppedEngineStopped);
    }

    private Unit reactGauge(String name, ReactExecutor executor, LongSupplier read) {
        Supplier<Number> value = read::getAsLong;

        observability.gauge(name, value, "component", executor.component());

        return unit();
    }

    private Unit registerKvDispatchGauges(KVStore<AetherKey, AetherValue> store) {
        kvDispatchGauge("aether.kv.dispatch.lag.batches", store, DeliveryMetrics::lagBatches);
        kvDispatchGauge("aether.kv.dispatch.lag.oldest.age.ms", store, DeliveryMetrics::lagOldestAgeMillis);
        kvDispatchGauge("aether.kv.dispatch.queue.depth", store, DeliveryMetrics::queueDepth);
        kvDispatchGauge("aether.kv.dispatch.queue.high.water",
                        store,
                        DeliveryMetrics::queueHighWaterLive,
                        "phase",
                        "live");
        kvDispatchGauge("aether.kv.dispatch.queue.high.water",
                        store,
                        DeliveryMetrics::queueHighWaterReplay,
                        "phase",
                        "replay");
        kvDispatchGauge("aether.kv.dispatch.queue.bytes", store, DeliveryMetrics::queueBytesEstimate);
        kvDispatchGauge("aether.kv.dispatch.readahead.reads",
                        store,
                        DeliveryMetrics::readAheadReadsLive,
                        "phase",
                        "live");
        kvDispatchGauge("aether.kv.dispatch.readahead.reads",
                        store,
                        DeliveryMetrics::readAheadReadsReplay,
                        "phase",
                        "replay");
        kvDispatchGauge("aether.kv.dispatch.readahead.snapshot.reads",
                        store,
                        DeliveryMetrics::snapshotReadAheadsLive,
                        "phase",
                        "live");
        kvDispatchGauge("aether.kv.dispatch.readahead.snapshot.reads",
                        store,
                        DeliveryMetrics::snapshotReadAheadsReplay,
                        "phase",
                        "replay");
        kvDispatchGauge("aether.kv.dispatch.slow.handlers", store, DeliveryMetrics::slowHandlers);
        kvDispatchGauge("aether.kv.dispatch.slow.handler.max.nanos", store, DeliveryMetrics::slowHandlerMaxNanos);

        return unit();
    }

    private Unit kvDispatchGauge(String name,
                                 KVStore<AetherKey, AetherValue> store,
                                 ToLongFunction<DeliveryMetrics> read,
                                 String... tags) {
        Supplier<Number> value = () -> read.applyAsLong(store.deliveryMetrics());

        observability.gauge(name, value, tags);

        return unit();
    }

    /// Promotion of each storage instance that promotes (an inert one has nothing to report), cumulative since boot, read
    /// from the instance's own manager. `failed` rising while `blocks` stands still is the condition behind the
    /// `storage-promotion-stalled` operator event.
    private void registerStoragePromotionMetrics() {
        nodeSupplier.get().storageSetups().forEach(this::registerPromotionGauges);
    }

    private void registerPromotionGauges(String instance, StorageSetup setup) {
        registerDiskDegradedGauge(observability, instance, setup.degrade());
        var manager = setup.promotionManager();

        if (manager == PromotionManager.NOOP) {
            return;
        }

        Supplier<Number> blocks = () -> manager.stats()
                                               .blocksPromoted();
        Supplier<Number> bytes = () -> manager.stats()
                                              .bytesMoved();
        Supplier<Number> failed = () -> manager.stats()
                                               .failed();
        Supplier<Number> cycles = () -> manager.stats()
                                               .cycles();

        observability.gauge("aether.storage.promotion.blocks", blocks, "instance", instance);
        observability.gauge("aether.storage.promotion.bytes", bytes, "instance", instance);
        observability.gauge("aether.storage.promotion.failed", failed, "instance", instance);
        observability.gauge("aether.storage.promotion.cycles", cycles, "instance", instance);
    }

    /// A0b: 1 while the instance runs without its disk tier (it degraded at boot to memory plus the shared tier), else 0. The
    /// same condition raises the `storage-disk-tier-unavailable` operator warning.
    static Unit registerDiskDegradedGauge(ObservabilityRegistry observability,
                                          String instance,
                                          DegradeReporter degrade) {
        Supplier<Number> degraded = () -> degrade.isDegraded(OperatorWarningCode.STORAGE_DISK_TIER_UNAVAILABLE)
                                          ? 1
                                          : 0;

        observability.gauge("aether.storage.disk.degraded", degraded, "instance", instance);

        return unit();
    }

    /// #1777: DHT partitions still catching up after `DHTAntiEntropy.STUCK_AFTER_ROUNDS` rounds — non-zero means a
    /// partition this node replicates cannot be filled (every source that may hold it is silent).
    private void registerDhtCatchUpMetrics() {
        Supplier<Number> stuck = () -> nodeSupplier.get()
                                                   .dhtNode()
                                                   .map(DHTNode::stuckCatchUpPartitions)
                                                   .or(0);

        observability.gauge("aether.dht.catchup.stuck.partitions", stuck);
        registerDhtTombstoneMetrics();
    }

    /// #1777 track 3: tombstones held and collected, stray partitions dropped, and partitions without a recent full
    /// agreement round — non-zero means a co-replica is silent, diverged or catching up, so that partition's expired
    /// tombstones cannot be collected yet (memory, not data, is what that costs).
    private void registerDhtTombstoneMetrics() {
        var agreementWindow = org.pragmatica.lang.io.TimeSpan.timeSpan(3 * DHTAntiEntropy.DEFAULT_ANTI_ENTROPY_INTERVAL.millis())
                                                             .millis();

        observability.gauge("aether.dht.tombstones", dhtGauge(DHTNode::tombstoneCount));
        observability.gauge("aether.dht.tombstones.collected", dhtGauge(DHTNode::collectedTombstoneCount));
        observability.gauge("aether.dht.strays.purged.partitions", dhtGauge(DHTNode::purgedStrayPartitionCount));
        observability.gauge("aether.dht.gc.unagreed.partitions",
                            dhtGauge(node -> node.unagreedPartitions(agreementWindow)));
        registerDhtRepairMetrics();
        registerDhtPrefixMetrics();
    }

    /// #2258, the DHT engine's byte accounting per registered prefix (and `other`): the live bytes and the tombstone bytes, which
    /// count toward the near-full warning; the cap of `stream-segments`; and the client puts refused for it. The labels are
    /// bounded by the engine's registered table.
    private void registerDhtPrefixMetrics() {
        nodeSupplier.get().dhtNode().onPresent(this::registerDhtPrefixGauges);
    }

    private void registerDhtPrefixGauges(DHTNode dht) {
        var storage = dht.storage();

        storage.accountedPrefixes()
               .forEach(prefix -> {
                            Supplier<Number> live = () -> storage.usedBytes(prefix);
                            Supplier<Number> tombstones = () -> storage.tombstoneBytes(prefix);

                            observability.gauge("aether.dht.prefix.bytes", live, "prefix", prefix);
                            observability.gauge("aether.dht.prefix.tombstone.bytes", tombstones, "prefix", prefix);
                        });
        Supplier<Number> cap = () -> storage.maxBytes(DhtPrefixAccounting.STREAM_SEGMENTS);
        Supplier<Number> refused = storage::refusedPuts;

        observability.gauge("aether.dht.prefix.max.bytes", cap, "prefix", DhtPrefixAccounting.STREAM_SEGMENTS);
        observability.gauge("aether.dht.prefix.refused.puts", refused);
    }

    /// A6, the DHT repair plane: the repair deficit — partitions this node replicates that are catching up or
    /// diverged and not yet repaired, where a further loss can lose entries; the repair pages and bytes sent; and
    /// the verified single-replica reads that moved past a replica, found a corrupt copy, or fell back to the
    /// quorum. Legacy peers and exchanges are non-zero only during a rolling upgrade.
    private void registerDhtRepairMetrics() {
        observability.gauge("aether.dht.repair.deficit.partitions", dhtGauge(DHTNode::repairDeficitPartitions));
        observability.gauge("aether.dht.repair.pages.sent",
                            dhtGauge(node -> node.repair()
                                                 .pagesSent()));
        observability.gauge("aether.dht.repair.bytes.sent",
                            dhtGauge(node -> node.repair()
                                                 .pageBytesSent()));
        observability.gauge("aether.dht.repair.legacy.peers",
                            dhtGauge(node -> node.repair()
                                                 .legacyPeerCount()));
        observability.gauge("aether.dht.repair.legacy.exchanges",
                            dhtGauge(node -> node.repair()
                                                 .legacyExchanges()));
        observability.gauge("aether.dht.read.verified.fallbacks",
                            dhtGauge(node -> node.repair()
                                                 .verifiedReadFallbacks()));
        observability.gauge("aether.dht.read.verified.mismatches",
                            dhtGauge(node -> node.repair()
                                                 .verifiedReadMismatches()));
        observability.gauge("aether.dht.read.verified.quorum.fallbacks",
                            dhtGauge(node -> node.repair()
                                                 .verifiedReadQuorumFallbacks()));
    }

    private Supplier<Number> dhtGauge(org.pragmatica.lang.Functions.Fn1<Number, DHTNode> reading) {
        return () -> nodeSupplier.get()
                                 .dhtNode()
                                 .map(reading)
                                 .or(0);
    }

    private static double computeStreamMemoryRatio(StreamPartitionManager spm) {
        return spm.maxTotalBytes() > 0
               ? (double) spm.totalAllocatedBytes() / spm.maxTotalBytes()
               : 0.0;
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\")
                    .replace("\"", "\\\"");
    }

    @SuppressWarnings("JBCT-PAT-01")
    private static String buildStatusJson(Supplier<ManageableNode> nodeSupplier) {
        var node = nodeSupplier.get();
        var leaderId = node.leader().map(leader -> leader.id()).or("");
        var allMetrics = node.metricsCollector().allMetrics();
        var deployments = node.deploymentMap().allDeployments();
        var sb = new StringBuilder(4096);

        sb.append("{\"uptimeSeconds\":").append(node.uptimeSeconds());
        appendNodeMetrics(sb, allMetrics, leaderId);
        appendSlices(sb, deployments);
        appendClusterInfo(sb, allMetrics, leaderId);
        sb.append("}");

        return sb.toString();
    }

    @SuppressWarnings("JBCT-PAT-01")
    private static void appendNodeMetrics(StringBuilder sb,
                                          Map<NodeId, Map<String, Double>> allMetrics,
                                          String leaderId) {
        sb.append(",\"nodeMetrics\":[");
        boolean first = true;

        for (var entry : allMetrics.entrySet()) {
            if (!first) sb.append(",");

            appendSingleNodeMetric(sb,
                                   entry.getKey().id(),
                                   entry.getValue(),
                                   leaderId);
            first = false;
        }

        sb.append("]");
    }

    private static void appendSingleNodeMetric(StringBuilder sb,
                                               String nodeId,
                                               Map<String, Double> metrics,
                                               String leaderId) {
        var cpuUsage = metrics.getOrDefault("cpu.usage", 0.0);
        var heapUsed = metrics.getOrDefault("heap.used", 0.0);
        var heapMax = metrics.getOrDefault("heap.max", 1.0);

        sb.append("{\"nodeId\":\"").append(escapeJson(nodeId)).append("\"");
        sb.append(",\"isLeader\":").append(leaderId.equals(nodeId));
        sb.append(",\"cpuUsage\":").append(cpuUsage);
        sb.append(",\"heapUsedMb\":").append((long)(heapUsed / 1024 / 1024));
        sb.append(",\"heapMaxMb\":").append((long)(heapMax / 1024 / 1024));
        sb.append("}");
    }

    @SuppressWarnings("JBCT-PAT-01")
    private static void appendSlices(StringBuilder sb, List<SliceDeploymentInfo> deployments) {
        sb.append(",\"slices\":[");
        boolean first = true;

        for (var info : deployments) {
            if (!first) sb.append(",");

            appendSingleSlice(sb, info);
            first = false;
        }

        sb.append("]");
    }

    @SuppressWarnings("JBCT-PAT-01")
    private static void appendSingleSlice(StringBuilder sb, SliceDeploymentInfo info) {
        sb.append("{\"artifact\":\"").append(escapeJson(info.artifact())).append("\"");
        sb.append(",\"state\":\"").append(info.aggregateState().name()).append("\"");
        appendSliceInstances(sb, info.instances());
        sb.append("}");
    }

    @SuppressWarnings("JBCT-PAT-01")
    private static void appendSliceInstances(StringBuilder sb, List<SliceInstanceInfo> instances) {
        sb.append(",\"instances\":[");
        boolean first = true;

        for (var inst : instances) {
            if (!first) sb.append(",");

            sb.append("{\"nodeId\":\"").append(escapeJson(inst.nodeId())).append("\"");
            sb.append(",\"state\":\"").append(inst.state().name()).append("\"}");
            first = false;
        }

        sb.append("]");
    }

    @SuppressWarnings("JBCT-PAT-01")
    private static void appendClusterInfo(StringBuilder sb,
                                          Map<NodeId, Map<String, Double>> allMetrics,
                                          String leaderId) {
        sb.append(",\"cluster\":{\"nodes\":[");
        boolean first = true;

        for (var entry : allMetrics.entrySet()) {
            if (!first) sb.append(",");

            var nodeId = entry.getKey().id();

            sb.append("{\"id\":\"").append(escapeJson(nodeId)).append("\"");
            sb.append(",\"isLeader\":").append(leaderId.equals(nodeId));
            sb.append("}");
            first = false;
        }

        sb.append("],\"leaderId\":\"");
        sb.append(escapeJson(leaderId));
        sb.append("\",\"nodeCount\":").append(allMetrics.size());
        sb.append("}");
    }

    @SuppressWarnings("JBCT-PAT-01")
    static String buildEventsJson(List<ClusterEvent> events) {
        var sb = new StringBuilder(256);

        sb.append("[");
        var first = true;

        for (var event : events) {
            if (!first) sb.append(",");

            appendEventJson(sb, event);
            first = false;
        }

        sb.append("]");

        return sb.toString();
    }

    @SuppressWarnings("JBCT-PAT-01")
    private static void appendEventJson(StringBuilder sb, ClusterEvent event) {
        // Preserve the legacy `timestamp` JSON field name for WS read-compat, but
        // source it from the HLC's physical-millis half (the sealed ClusterEvent carries `at()`,
        // an HlcTimestamp, instead of the old wall-clock Instant). `type` is the record variant
        // simple name (e.g. "NodeJoined") now that EventType is a sealed hierarchy, not an enum.
        sb.append("{\"timestamp\":\"").append(Instant.ofEpochMilli(event.at().physicalMillis())).append("\"");
        sb.append(",\"type\":\"").append(event.getClass().getSimpleName()).append("\"");
        sb.append(",\"severity\":\"").append(event.severity().name()).append("\"");
        sb.append(",\"summary\":\"").append(escapeJson(event.summary())).append("\"");
        sb.append(",\"details\":{");
        var firstDetail = true;

        for (var entry : event.details().entrySet()) {
            if (!firstDetail) sb.append(",");

            sb.append("\"")
              .append(escapeJson(entry.getKey()))
              .append("\":\"")
              .append(escapeJson(entry.getValue()))
              .append("\"");
            firstDetail = false;
        }

        sb.append("}}");
    }

    /// Package-visible so the local-path security gate is pinnable (#1121): `ManagementServerSecurityCouplingTest` drives it
    /// with security disabled and enabled. Widening only, no behaviour change: the server callback remains the only production caller, and
    /// the RET-01 suppression is the cost of widening a terminal `void` sink, as on `dispatchManagementRequest`.
    @SuppressWarnings({"JBCT-PAT-01", "JBCT-RET-01"})
    void handleRequest(HttpRequest ctx, ResponseWriter response) {
        var startTime = System.nanoTime();
        var path = ctx.path();
        var method = ctx.method();
        var methodName = method.name();

        log.debug("Received {} {}", method, path);
        var instrumented = InstrumentedResponseWriter.instrumentedResponseWriter(response);

        if (handleProbeRequest(path, instrumented)) {
            recordRequestMetrics(methodName, path, instrumented, startTime);

            return;
        }

        if (rejectSystemStreamWrite(ctx, instrumented, path, methodName)) {
            recordRequestMetrics(methodName, path, instrumented, startTime);

            return;
        }
        // The request scope opens before the validation and closes when `run` returns or throws, so an ADMIN grant
        // minted by the validator is live for this request's dispatch and dead after it. It opens in EVERY mode: with
        // security off the grant comes from the OFF validator, never from a code path that skips validation.
        RequestScope.requestScope().run(() -> dispatchSecuredManagementRequest(ctx,
                                                                               instrumented,
                                                                               path,
                                                                               method,
                                                                               startTime));
    }

    /// The local path, run inside the request's scope: validate, then dispatch with the [Authenticated] the validation
    /// returned, passed as an argument down to the router. With security off the validation is the OFF validator's: it
    /// serves every caller and a refusal fails closed.
    @SuppressWarnings("JBCT-PAT-01")
    private void dispatchSecuredManagementRequest(HttpRequest ctx,
                                                  InstrumentedResponseWriter instrumented,
                                                  String path,
                                                  HttpMethod method,
                                                  long startTime) {
        var methodName = method.name();
        var auth = validateRequestSecurity(ctx, instrumented, path, method);

        if (auth.isFailure()) {
            recordRequestMetrics(methodName, path, instrumented, startTime);

            return;
        }

        auth.onSuccess(authenticated -> dispatchAuthenticated(ctx, instrumented, methodName, startTime, authenticated));
    }

    private Result<Authenticated> validateRequestSecurity(HttpRequest ctx,
                                                          ResponseWriter response,
                                                          String path,
                                                          HttpMethod method) {
        return securityEnabled
               ? validateManagementSecurity(ctx, response, path, method)
               : validateOffManagement(ctx, response, path, method);
    }

    /// Security off: the validator the assembly built for this mode answers, so a grant comes from `validate` as in every
    /// mode. No enforcement (the OFF caller is served every route), no access audit and no holder binding: the request is
    /// anonymous to the routes, and only the grant says the plane is open.
    private Result<Authenticated> validateOffManagement(HttpRequest ctx,
                                                        ResponseWriter response,
                                                        String path,
                                                        HttpMethod method) {
        return securityValidator.validate(toManagementRequestContext(ctx, path),
                                          SecurityPolicy.apiKeyRequired())
                                .onFailure(cause -> handleManagementSecurityFailure(response,
                                                                                    cause,
                                                                                    path,
                                                                                    method.name(),
                                                                                    ctx.requestId()));
    }

    /// With security on the validated context is bound for the dispatch (#1983); with it off the context is empty and
    /// nothing is bound.
    private void dispatchAuthenticated(HttpRequest ctx,
                                       InstrumentedResponseWriter instrumented,
                                       String methodName,
                                       long startTime,
                                       Authenticated authenticated) {
        if (securityEnabled) {
            ScopedValue.where(SecurityContextHolder.scopedValue(),
                              authenticated.context())
                       .run(() -> dispatchManagementRequest(ctx, instrumented, methodName, startTime, authenticated));

            return;
        }

        dispatchManagementRequest(ctx, instrumented, methodName, startTime, authenticated);
    }

    /// Package-visible so the WIRING is pinnable, not merely [#answersPartitionLocally] in isolation —
    /// the same reason [#sendForwardedResponse] is. The owner decision being correct says nothing
    /// about this method still consulting it, and a decision that is correct and never called is
    /// exactly the defect #1039's receive path shipped with. `ManagementServerForwardDispatchTest`
    /// drives this entry; deleting the [#tryForwardToRouteOwner] call below must redden it.
    ///
    /// Not `private` purely for the test, and not a behaviour change: `handleRequest` remains the only
    /// production caller, on both of its branches.
    ///
    /// The suppression is a cost of that widening, not a new exemption on new code: `void` was already
    /// this method's shape, and JBCT-RET-01 simply does not inspect `private` methods. It is the right
    /// shape — this is a terminal sink that writes to a `ResponseWriter`, reached from the server's
    /// `BiConsumer<HttpRequest, ResponseWriter>` callback, so there is no caller that could act on a
    /// returned failure. Narrow `@SuppressWarnings` rather than `@Contract`, which would exempt this
    /// method from EVERY JBCT rule; the two neighbours on the forward path suppress the same rule the
    /// same way.
    @SuppressWarnings("JBCT-RET-01")
    void dispatchManagementRequest(HttpRequest ctx,
                                   InstrumentedResponseWriter instrumented,
                                   String methodName,
                                   long startTime) {
        dispatchManagementRequest(ctx,
                                  instrumented,
                                  methodName,
                                  startTime,
                                  Authenticated.authenticated(SecurityContext.securityContext()));
    }

    /// Dispatches with the request's [Authenticated]: the router hands it to a granted route. The 4-argument overload
    /// above passes an ungranted one, for tests that validate nothing; no production path uses it.
    private void dispatchManagementRequest(HttpRequest ctx,
                                           InstrumentedResponseWriter instrumented,
                                           String methodName,
                                           long startTime,
                                           Authenticated authenticated) {
        var path = ctx.path();

        if (tryForwardToRouteOwner(ctx, instrumented, methodName, startTime)) {
            return;
        }

        if (router.map(table -> table.handle(ctx, instrumented, authenticated)).or(false)) {
            recordRequestMetrics(methodName, path, instrumented, startTime);

            return;
        }

        for (var handler : legacyRoutes) {
            if (handler.handle(ctx, instrumented)) {
                recordRequestMetrics(methodName, path, instrumented, startTime);

                return;
            }
        }

        writeUnmatched(ctx, instrumented);
        recordRequestMetrics(methodName, path, instrumented, startTime);
    }

    /// A path no route answers for this method. When the path is registered for OTHER methods the refusal is `405` with the
    /// `Allow` list (RFC 9110 15.5.6), not `404`: `404` says the resource does not exist, and a client cannot tell a refused
    /// write verb on a known path from a mistyped one. A path no method knows stays [#writeNotFound].
    private static void writeUnmatched(HttpRequest ctx, ResponseWriter response) {
        var allowed = allowedMethods(ctx.path());

        if (allowed.isEmpty()) {
            writeNotFound(response, ctx.path());

            return;
        }

        response.header("Allow", allowed);
        ProblemResponses.writeProblem(response,
                                      HttpStatus.METHOD_NOT_ALLOWED,
                                      "Method not allowed for " + ctx.path() + "; allowed: " + allowed,
                                      ctx.path(),
                                      ctx.requestId());
    }

    /// The methods the declared routes answer for `path`, in [HttpMethod] order, comma-separated; empty when none does.
    private static String allowedMethods(String path) {
        return Stream.of(HttpMethod.values())
                     .filter(method -> ManagementRoute.match(method, path).isSuccess())
                     .map(HttpMethod::name)
                     .collect(Collectors.joining(", "));
    }

    /// The body shape (`File not found: <path>`, text/plain) is what the retired static-file fallback
    /// answered for every unmatched path, and operator runbooks quote it; kept so a mistyped or
    /// unversioned path reads the same as before.
    private static void writeNotFound(ResponseWriter response, String path) {
        response.write(HttpStatus.NOT_FOUND,
                       ("File not found: " + path).getBytes(StandardCharsets.UTF_8),
                       CommonContentType.TEXT_PLAIN);
    }

    private boolean tryForwardToRouteOwner(HttpRequest ctx,
                                           InstrumentedResponseWriter response,
                                           String methodName,
                                           long startTime) {
        var methodOpt = parseRoutingMethod(ctx.method().name());

        if (methodOpt.isEmpty()) {
            return false;
        }

        var matched = ManagementRoute.match(methodOpt.unwrap(), ctx.path()).option();

        if (matched.isEmpty()) {
            return false;
        }

        var matchedRoute = matched.unwrap();
        var target = matchedRoute.route().target();

        if (refuseMalformedForwardParams(ctx, response, methodName, startTime, matchedRoute)) {
            return true;
        }

        return switch (target) {
            case RouteTarget.LocalNode __ -> false;
            case RouteTarget.AnyCoreNode __ -> tryForwardIfNotCore(ctx, response, methodName, startTime);
            case RouteTarget.TaskGroupTarget(var group) -> tryForwardIfNotOwner(ctx,
                                                                                response,
                                                                                methodName,
                                                                                startTime,
                                                                                group);
            case RouteTarget.LeaderNode __ -> tryForwardIfNotLeader(ctx, response, methodName, startTime);
            case RouteTarget.NodeIdParam(var paramIndex) -> tryForwardIfNotTargetNode(ctx,
                                                                                      response,
                                                                                      methodName,
                                                                                      startTime,
                                                                                      matchedRoute,
                                                                                      paramIndex);
            case RouteTarget.PartitionOwner(var partitionParamIndex) -> tryForwardIfNotPartitionOwner(ctx,
                                                                                                      response,
                                                                                                      methodName,
                                                                                                      startTime,
                                                                                                      matchedRoute,
                                                                                                      partitionParamIndex);
        };
    }

    /// #1921: a forwarded route is validated BEFORE it leaves this node. A node id, partition or stream address the caller got
    /// wrong resolves no target, and the forwarder reports that as "owner unresolved" or "invalid node id", which
    /// `sendForwardError` surfaces as 503: the cluster is unavailable, when the request was malformed. FORM only: a well-formed id
    /// the roster does not list and no connection serves is #1964's 404 ([#unknownClusterMember]); one it lists but this node is not connected to is still the forwarder's 503,
    /// because that is a statement about the cluster.
    private boolean refuseMalformedForwardParams(HttpRequest ctx,
                                                 InstrumentedResponseWriter response,
                                                 String methodName,
                                                 long startTime,
                                                 MatchedRoute matched) {
        return malformedForwardParam(matched).fold(() -> false,
                                                   cause -> refuseForward(ctx, response, methodName, startTime, cause));
    }

    private boolean refuseForward(HttpRequest ctx,
                                  InstrumentedResponseWriter response,
                                  String methodName,
                                  long startTime,
                                  Cause cause) {
        ProblemResponses.writeProblem(response, cause, ctx.path(), ctx.requestId());
        recordRequestMetrics(methodName, ctx.path(), response, startTime);

        return true;
    }

    /// Package-visible pure decision behind [#refuseMalformedForwardParams], like [#answersPartitionLocally].
    static Option<Cause> malformedForwardParam(MatchedRoute matched) {
        return switch (matched.route()
                              .target()) {
            case RouteTarget.NodeIdParam(var paramIndex) -> paramAt(matched, paramIndex).flatMap(id -> NodeId.nodeId(id).fold(cause -> Option.some(ManagementServerError.InvalidRequest.because("Invalid node id '" + id
                                                                                                                                                                                               + "'",
                                                                                                                                                                                                cause)),
                                                                                                                              _ -> Option.none()));
            case RouteTarget.PartitionOwner(var partitionParamIndex) -> malformedPartitionOwnerParam(matched,
                                                                                                     partitionParamIndex);
            default -> Option.none();
        };
    }

    private static Option<Cause> malformedPartitionOwnerParam(MatchedRoute matched, int partitionParamIndex) {
        var partition = paramAt(matched, partitionParamIndex).flatMap(raw -> Result.lift(Causes::fromThrowable,
                                                                                         () -> Integer.valueOf(raw))
                                                                                   .fold(_ -> Option.some(ManagementServerError.InvalidRequest.literal("Invalid partition '" + raw
                                                                                                                                                      + "': not an integer")),
                                                                                         _ -> Option.none()));

        return partition.isPresent()
               ? partition.map(cause -> (Cause) cause)
               : malformedStreamAddress(matched);
    }

    private static Option<Cause> malformedStreamAddress(MatchedRoute matched) {
        return Option.all(matched.param("namespace"),
                          matched.param("stream"),
                          matched.param("version"))
                     .flatMap((ns, stream, version) -> ResourceAddress.resourceAddress(ns, stream, version).fold(cause -> Option.some(new ManagementServerError.InvalidRequest(cause)),
                                                                                                                 _ -> Option.none()));
    }

    private static Option<String> paramAt(MatchedRoute matched, int index) {
        var names = matched.route().paramNames();

        return index < 0 || index >= names.size()
               ? Option.none()
               : matched.param(names.get(index));
    }

    private boolean tryForwardIfNotLeader(HttpRequest ctx,
                                          InstrumentedResponseWriter response,
                                          String methodName,
                                          long startTime) {
        var node = nodeSupplier.get();

        if (node.isLeader()) {
            return false;
        }

        forwardManagementRequest(ctx, response, methodName, startTime);

        return true;
    }

    private boolean tryForwardIfNotCore(HttpRequest ctx,
                                        InstrumentedResponseWriter response,
                                        String methodName,
                                        long startTime) {
        var node = nodeSupplier.get();

        if (node.hasCompleteClusterView()) {
            return false;
        }

        forwardManagementRequest(ctx, response, methodName, startTime);

        return true;
    }

    private boolean tryForwardIfNotOwner(HttpRequest ctx,
                                         InstrumentedResponseWriter response,
                                         String methodName,
                                         long startTime,
                                         TaskGroup group) {
        var node = nodeSupplier.get();
        var ownerResult = node.taskGroupOwnerResolver().apply(group);

        if (ownerResult.isFailure()) {
            return false;
        }

        var owner = ownerResult.unwrap();

        if (owner.equals(node.self())) {
            return false;
        }

        forwardManagementRequest(ctx, response, methodName, startTime);

        return true;
    }

    /// Forward if the path-param-named node id != local node. The forwarder also re-checks
    /// (locality + connectedness) but we short-circuit here to avoid an unnecessary forwarder
    /// instantiation when the target is local.
    private boolean tryForwardIfNotTargetNode(HttpRequest ctx,
                                              InstrumentedResponseWriter response,
                                              String methodName,
                                              long startTime,
                                              org.pragmatica.aether.management.route.MatchedRoute matched,
                                              int paramIndex) {
        var paramNames = matched.route().paramNames();

        if (paramIndex < 0 || paramIndex >= paramNames.size()) {
            return false;
        }

        var targetId = matched.params().get(paramNames.get(paramIndex));

        if (targetId == null) {
            return false;
        }

        var node = nodeSupplier.get();

        if (targetId.equals(node.self().id())) {
            return false;
        }

        return forwardAndHandled(ctx, response, methodName, startTime, unknownClusterMember(targetId, node));
    }

    private boolean forwardAndHandled(HttpRequest ctx,
                                      InstrumentedResponseWriter response,
                                      String methodName,
                                      long startTime,
                                      Option<Cause> unlisted) {
        forwardManagementRequest(ctx, response, methodName, startTime, unlisted);

        return true;
    }

    /// #1964: roster = `membershipFsm().memberStates()`, the roster `NodeReplacementWiring` reads for `UnknownNode`. A well-formed id
    /// the roster does not list is no cluster member, but it is still forwarded: a peer can be connected before the roster observes it, and
    /// only the forwarder knows connectedness. So the 404 is decided AFTER the forwarder: when it answers `targetDisconnected` for an
    /// unlisted id (neither listed nor connected) the answer becomes this 404. A connected id is forwarded as before; a listed id,
    /// DEAD included, keeps the forwarder's 503. A node whose roster is scoped (a worker) cannot call an absent id unknown, so it
    /// keeps the forwarder's answer; what a worker answers for another worker's id is a follow-up. Package-visible like [#malformedForwardParam].
    static Option<Cause> unknownClusterMember(String targetId, ManageableNode node) {
        return node.hasCompleteClusterView()
               ? NodeId.nodeId(targetId).fold(_ -> Option.<Cause> none(),
                                              id -> notListed(id,
                                                              node.membershipFsm().memberStates()))
               : Option.<Cause> none();
    }

    private static Option<Cause> notListed(NodeId id, Map<NodeId, String> roster) {
        return roster.containsKey(id)
               ? Option.<Cause> none()
               : Option.<Cause> some(ManagementServerError.NotFound.literal("Unknown node '" + id.id()
                                                                           + "': not a cluster member"));
    }

    /// Forward unless THIS node is the partition's HRW owner (#1039). Short-circuits only the one case
    /// that is definitively local, exactly as [#tryForwardIfNotTargetNode] does; every other case —
    /// a different owner, an owner that cannot be resolved at all — goes to the forwarder, which
    /// re-resolves through the SAME resolver and turns an unresolvable owner into
    /// `ManagementRouteError.PartitionOwnerUnresolved`, surfaced as a 503 by `sendForwardError`.
    ///
    /// Deliberately NOT answered locally when the owner is unresolvable: a local answer would carry
    /// `servedByOwner=false` and an empty replica ring, which reads exactly like a genuinely empty
    /// partition. That indistinguishability IS #1039.
    private boolean tryForwardIfNotPartitionOwner(HttpRequest ctx,
                                                  InstrumentedResponseWriter response,
                                                  String methodName,
                                                  long startTime,
                                                  MatchedRoute matched,
                                                  int partitionParamIndex) {
        var node = nodeSupplier.get();

        if (answersPartitionLocally(resolvePartitionOwner(matched, partitionParamIndex), node.self())) {
            return false;
        }

        forwardManagementRequest(ctx, response, methodName, startTime);

        return true;
    }

    /// Package-visible pure decision behind [#tryForwardIfNotPartitionOwner] — the same convention
    /// [#isSystemStreamWriteOverHttp] and [#resolvePermission] follow, because the dispatch decision
    /// around it cannot be driven without a live listener.
    ///
    /// The `or(false)` is the load-bearing half. An UNRESOLVED owner must FORWARD, so the forwarder
    /// re-resolves and answers `PartitionOwnerUnresolved`. Defaulting the other way would answer
    /// locally with `servedByOwner=false` and an empty replica ring — #1039 restored, and silent,
    /// because that response is indistinguishable from a genuinely empty partition.
    static boolean answersPartitionLocally(Option<NodeId> owner, NodeId self) {
        return owner.map(self::equals)
                    .or(false);
    }

    /// The HRW owner of the partition a [RouteTarget.PartitionOwner] route addresses.
    ///
    /// One derivation, not two: the engine key comes from [#resolveEngineKey] (the same reduction the
    /// pre-auth write gate uses, which is `StreamManager.engineKey` off route params), and the owner
    /// comes from `StreamReadRouter.resolveOwner` — the very resolver `replicaSnapshot` reads to
    /// compute `servedByOwner`. Forwarder and handler therefore agree by construction; a separately
    /// wired resolution could send the request to a node that then answers `servedByOwner=false`,
    /// which is the defect again, one hop further away.
    private Option<NodeId> resolvePartitionOwner(MatchedRoute matched, int partitionParamIndex) {
        return partitionOwner(matched,
                              partitionParamIndex,
                              nodeSupplier.get().streamReadRouter());
    }

    /// Package-visible and static so the WHOLE derivation is pinnable — engine key, partition param and
    /// owner lookup composed — rather than each piece in isolation. The composition is where this can
    /// go wrong: a correct engine key paired with a partition read out of the `version` slot resolves a
    /// perfectly well-formed owner for the wrong partition, and no test of either half would see it.
    /// The only line left outside the pin is the `nodeSupplier.get().streamReadRouter()` hop above.
    static Option<NodeId> partitionOwner(MatchedRoute matched, int partitionParamIndex, StreamReadRouter router) {
        return Option.all(resolveEngineKey(matched), partitionParam(matched, partitionParamIndex)).flatMap(router::resolveOwner);
    }

    private static Option<Integer> partitionParam(MatchedRoute matched, int partitionParamIndex) {
        var names = matched.route().paramNames();

        return partitionParamIndex < 0 || partitionParamIndex >= names.size()
               ? Option.empty()
               : matched.param(names.get(partitionParamIndex))
                        .flatMap(ManagementServerImpl::parsePartition);
    }

    private static Option<Integer> parsePartition(String raw) {
        return Result.lift(Causes::fromThrowable,
                           () -> Integer.valueOf(raw))
                     .option();
    }

    private void forwardManagementRequest(HttpRequest ctx,
                                          InstrumentedResponseWriter response,
                                          String methodName,
                                          long startTime) {
        forwardManagementRequest(ctx, response, methodName, startTime, Option.none());
    }

    private void forwardManagementRequest(HttpRequest ctx,
                                          InstrumentedResponseWriter response,
                                          String methodName,
                                          long startTime,
                                          Option<Cause> unlisted) {
        var path = ctx.path();
        var requestId = ctx.requestId();

        ensureMgmtForwarder().fold(() -> sendForwardUnavailable(response, path, requestId, methodName, startTime),
                                   forwarder -> forwardViaForwarder(forwarder,
                                                                    ctx,
                                                                    response,
                                                                    methodName,
                                                                    startTime,
                                                                    path,
                                                                    requestId,
                                                                    unlisted));
    }

    /// Budget minted at the forward decision: `forwardManagement` captures the ambient deadline
    /// synchronously at entry, and every hop, task-group retry and re-query under this request
    /// consumes from that one budget.
    private Unit forwardViaForwarder(HttpForwarder forwarder,
                                     HttpRequest ctx,
                                     InstrumentedResponseWriter response,
                                     String methodName,
                                     long startTime,
                                     String path,
                                     String requestId,
                                     Option<Cause> unlisted) {
        Deadline.runWith(Deadline.startingNow(forwardingTimeouts.managementRequestBudget()),
                         () -> forwarder.forwardManagement(toManagementRequestContext(ctx, path),
                                                           requestId,
                                                           Option.none())
                         // Option.none() is the SECURITY-RELEVANT argument, not a placeholder (#1039).
                         // This is the client-facing entry, so the request has taken no internal hop
                         // and the owner-forward loop guard must not treat it as one. Passing hop
                         // state explicitly is what keeps it out of the request itself: an earlier
                         // design carried it in an `X-Aether-Owner-Forwarded-By` header, which a
                         // caller could set to change this node's dispatch decision.
                        )
                .onSuccess(responseData -> sendForwardedResponse(response, responseData))
                .onFailure(cause -> sendForwardFailure(response, path, requestId, cause, unlisted))
                .onResultRun(() -> recordRequestMetrics(methodName, path, response, startTime));

        return Unit.unit();
    }

    private Option<HttpForwarder> ensureMgmtForwarder() {
        var existing = mgmtForwarderRef.get();

        if (existing.isPresent()) {
            return existing;
        }

        if (clusterNetwork.isEmpty() || forwardSerializer.isEmpty() || forwardDeserializer.isEmpty()) {
            return Option.empty();
        }

        var node = nodeSupplier.get();
        var fwd = HttpForwarder.httpForwarder(node.self(),
                                              node.httpRouteRegistry(),
                                              clusterNetwork.unwrap(),
                                              forwardSerializer.unwrap(),
                                              forwardDeserializer.unwrap(),
                                              forwardingTimeouts.managementTimeout(),
                                              forwardingTimeouts.retryDelay().millis(),
                                              forwardingTimeouts.maxRetries(),
                                              () -> coreNodeIds(node),
                                              node.taskGroupOwnerResolver(),
                                              () -> nodeSupplier.get()
                                                                .leader(),
        // Method reference, not a captured node: this forwarder is
        // built once and cached, so the owner must be re-read from
        // the CURRENT node on every dispatch. A captured `node`
        // would pin a membership view from forwarder-construction
        // time, which on this endpoint is the view least likely to
        // still be right (it is queried during failover).
                                              this::resolvePartitionOwner);
        var wrapped = Option.<HttpForwarder> some(fwd);

        return mgmtForwarderRef.compareAndSet(existing, wrapped)
               ? wrapped
               : mgmtForwarderRef.get();
    }

    private static Set<NodeId> coreNodeIds(ManageableNode node) {
        return node.coreNodeIds();
    }

    private static Option<org.pragmatica.http.HttpMethod> parseRoutingMethod(String raw) {
        return Result.lift(Causes::fromThrowable,
                           () -> org.pragmatica.http.HttpMethod.valueOf(raw.toUpperCase(Locale.ROOT)))
                     .option();
    }

    /// Package-visible and static so the WIRING is pinnable, not merely [#copyForwardedHeaders] in
    /// isolation. A test that exercises the helper directly stays green if this method stops calling
    /// it -- which is precisely the regression the header propagation exists to prevent, and the
    /// shape that has let wiring rot behind passing tests in this repo before.
    static ResponseWriter sendForwardedResponse(InstrumentedResponseWriter response, HttpResponseData responseData) {
        var contentType = Option.option(responseData.headers().get("Content-Type"))
                                .map(ct -> ContentType.contentType(ct, ContentCategory.JSON))
                                .or(CommonContentType.APPLICATION_JSON);

        copyForwardedHeaders(responseData, response);
        response.write(toServerStatus(responseData.statusCode()), responseData.body(), contentType);

        return response;
    }

    /// Copy the answering node's headers onto the outgoing response. `Content-Type` is skipped
    /// because it is consumed as the typed `ContentType` argument to `write` and would otherwise be
    /// emitted twice.
    ///
    /// This exists for `X-Aether-Served-By`, which `HttpForwarder` stamps onto a leader-forwarded
    /// response so a caller can tell WHICH node produced the body. Previously only `Content-Type`
    /// was copied out, so that stamp was computed and then dropped -- making a forwarded response
    /// indistinguishable at the client from one the receiving node answered itself. That is the
    /// "hall of mirrors" the stamp exists to prevent, and it silently defeated the header for every
    /// HTTP client.
    ///
    /// Package-visible so the propagation contract is pinnable without standing up the pipeline.
    static ResponseWriter copyForwardedHeaders(HttpResponseData responseData, ResponseWriter response) {
        responseData.headers().forEach((name, value) -> {
            if (!isReframedHeader(name)) {
                response.header(name, value);
            }
        });

        return response;
    }

    /// Headers that describe the FORWARDED response's own framing rather than its content, and so
    /// must not be copied onto a response this server re-writes. `Content-Type` is consumed as the
    /// typed argument to `write`; the rest describe a body length or transfer that no longer applies.
    /// No such header currently reaches this path -- verified repo-wide -- so this is a guard against
    /// forwarded responses gaining richer headers later, not a live defect.
    private static boolean isReframedHeader(String name) {
        return "Content-Type".equalsIgnoreCase(name) || "Content-Length".equalsIgnoreCase(name) || "Transfer-Encoding".equalsIgnoreCase(name) || "Connection".equalsIgnoreCase(name);
    }

    /// An unlisted id the forwarder found not connected is #1964's 404; every other failure is the forwarder's own.
    private void sendForwardFailure(InstrumentedResponseWriter response,
                                    String path,
                                    String requestId,
                                    Cause cause,
                                    Option<Cause> unlisted) {
        notMemberAnswer(cause, unlisted).onPresent(notMember -> ProblemResponses.writeProblem(response,
                                                                                              notMember,
                                                                                              path,
                                                                                              requestId))
                       .onEmpty(() -> sendForwardError(response, path, requestId, cause));
    }

    /// Package-visible pure decision behind [#sendForwardFailure]: the 404 replaces ONLY `targetDisconnected`; a failure of a forward that
    /// did reach a connected peer (timeout, send failure) says nothing about membership and keeps the forwarder's answer.
    static Option<Cause> notMemberAnswer(Cause cause, Option<Cause> unlisted) {
        return unlisted.filter(_ -> cause instanceof ManagementRouteError.TargetDisconnected);
    }

    private void sendForwardError(InstrumentedResponseWriter response, String path, String requestId, Cause cause) {
        log.warn("Management forward failed [{}] {}: {}", requestId, path, cause.message());
        ProblemResponses.writeProblem(response,
                                      cause,
                                      managementForwardFailureStatus(cause),
                                      "Management forward failed: " + HttpError.clientMessage(cause),
                                      path,
                                      requestId);
    }

    /// A [ForwardError] names its own status (503 per the 2026-10-07 ruling, know 14a3606152, or 413 for a request
    /// no cluster frame can carry); every other management forward failure stays a 503.
    private static HttpStatus managementForwardFailureStatus(Cause cause) {
        return cause instanceof ForwardError forwardError
               ? forwardError.status()
               : HttpStatus.SERVICE_UNAVAILABLE;
    }

    private Unit sendForwardUnavailable(InstrumentedResponseWriter response,
                                        String path,
                                        String requestId,
                                        String methodName,
                                        long startTime) {
        log.warn("Management forwarder unavailable [{}] {} {}", requestId, methodName, path);
        ProblemResponses.writeProblem(response,
                                      org.pragmatica.http.HttpStatus.SERVICE_UNAVAILABLE,
                                      "Management forwarding not yet available",
                                      path,
                                      requestId);
        recordRequestMetrics(methodName, path, response, startTime);

        return Unit.unit();
    }

    private static HttpStatus toServerStatus(int code) {
        for (var status : HttpStatus.values()) {
            if (status.code() == code) {
                return status;
            }
        }

        return HttpStatus.INTERNAL_SERVER_ERROR;
    }

    private void recordRequestMetrics(String method, String path, InstrumentedResponseWriter writer, long startTime) {
        var durationNanos = System.nanoTime() - startTime;

        requestObserver.recordRequest(method, path, writer.statusCategory(), durationNanos);
    }

    @SuppressWarnings("JBCT-RET-01")
    @Override
    public void onHttpForwardResponse(HttpForwardResponse response) {
        ensureMgmtForwarder().onPresent(fwd -> fwd.onHttpForwardResponse(response));
    }

    @Override
    public Promise<Unit> admitReplacementDrain(NodeId node) {
        return nodeLifecycleRoutes.admitReplacementDrain(node);
    }

    @Override
    public boolean replacementDrainUnderWay(NodeId node) {
        return nodeLifecycleRoutes.drainUnderWay(node);
    }

    @Override
    @SuppressWarnings("JBCT-RET-01")
    public void onMemberDeparted(NodeId node) {
        nodeLifecycleRoutes.onMemberDeparted(node);
    }

    @SuppressWarnings({"JBCT-RET-01", "JBCT-PAT-01"})
    @Override
    public void onHttpForwardRequest(HttpForwardRequest request) {
        log.trace("Received management HttpForwardRequest [{}] correlationId={}",
                  request.requestId(),
                  request.correlationId());
        if (forwardDeserializer.isEmpty() || forwardSerializer.isEmpty() || clusterNetwork.isEmpty()) {
            log.error("[{}] Cannot handle management forward request - missing dependencies", request.requestId());

            return;
        }

        var des = forwardDeserializer.unwrap();
        var ser = forwardSerializer.unwrap();
        var network = clusterNetwork.unwrap();

        Result.<HttpRequestContext, byte[]> lift1(des::decode,
                                                  request.requestData())
              .onFailure(cause -> sendManagementForwardFailure(network, request, "Deserialization failed: ", cause))
              .onSuccess(context -> dispatchManagementForward(context, request, network, ser));
    }

    @SuppressWarnings("JBCT-PAT-01")
    private void dispatchManagementForward(HttpRequestContext context,
                                           HttpForwardRequest request,
                                           ClusterNetwork network,
                                           Serializer ser) {
        // Stage 2 of deadline propagation, management pipeline: a request whose sender's budget is
        // already gone is refused before touching the router — its answer has no collector. A live
        // budget is re-minted and BOUND for the dispatch, so a handler that forwards again or waits
        // on cluster state consumes the sender's remaining budget instead of its full defaults.
        var deadline = Deadline.fromWireMillis(request.remainingMillis());

        if (deadline.expired(RECEIVER_BUDGET_FLOOR)) {
            log.warn("[{}] Management forward arrived with {} budget remaining; refusing without dispatch",
                     request.requestId(),
                     deadline.remaining());
            sendManagementForwardError(network, request, "Sender request budget exhausted before dispatch");

            return;
        }

        Deadline.runWith(deadline, () -> dispatchManagementForwardWithinBudget(context, request, network, ser));
    }

    @SuppressWarnings("JBCT-PAT-01")
    private void dispatchManagementForwardWithinBudget(HttpRequestContext context,
                                                       HttpForwardRequest request,
                                                       ClusterNetwork network,
                                                       Serializer ser) {
        ForwardedRequestContext.forwardedRequestContext(context)
                               .onEmpty(() -> sendManagementForwardError(network,
                                                                         request,
                                                                         "Unsupported HTTP method: " + context.method()))
                               .onPresent(serverCtx -> dispatchScopedManagementForward(context,
                                                                                       request,
                                                                                       network,
                                                                                       ser,
                                                                                       serverCtx));
    }

    private void dispatchScopedManagementForward(HttpRequestContext context,
                                                 HttpForwardRequest request,
                                                 ClusterNetwork network,
                                                 Serializer ser,
                                                 ForwardedRequestContext serverCtx) {
        var responseCapture = ForwardedResponseWriter.forwardedResponseWriter();
        // The forwarded request's own scope, opened on this node as on the node that took the client call, in every mode:
        // the receiving node validates again, and a grant it mints is live for this dispatch only.
        RequestScope.requestScope().run(() -> dispatchSecuredManagementForward(context,
                                                                               request,
                                                                               network,
                                                                               ser,
                                                                               serverCtx,
                                                                               responseCapture));
    }

    /// The forwarded path, run inside the request's scope: validate (the OFF validator when security is off), then
    /// dispatch with the [Authenticated] the validation returned. A refusal is relayed to the forwarding node.
    @SuppressWarnings("JBCT-PAT-01")
    private void dispatchSecuredManagementForward(HttpRequestContext context,
                                                  HttpForwardRequest request,
                                                  ClusterNetwork network,
                                                  Serializer ser,
                                                  ForwardedRequestContext serverCtx,
                                                  ForwardedResponseWriter responseCapture) {
        var validated = validateRequestSecurity(serverCtx, responseCapture, context.path(), serverCtx.method());

        if (validated.isFailure()) {
            responseCapture.completion()
                           .onSuccess(responseData -> sendManagementForwardSuccess(network, request, ser, responseData))
                           .onFailure(cause -> sendManagementForwardFailure(network, request, "", cause));

            return;
        }
        // #1983: the context this owner just validated is bound for the dispatch, exactly as the node that took the
        // client call binds it (handleRequest), so a handler reading the principal or its role sees the caller whether
        // the request arrived locally or forwarded. Discarding it left every reader on ANONYMOUS. With security off
        // nothing is bound, as on the local path.
        validated.onSuccess(authenticated -> dispatchAuthenticatedForward(context,
                                                                          request,
                                                                          network,
                                                                          ser,
                                                                          serverCtx,
                                                                          responseCapture,
                                                                          authenticated));
    }

    private void dispatchAuthenticatedForward(HttpRequestContext context,
                                              HttpForwardRequest request,
                                              ClusterNetwork network,
                                              Serializer ser,
                                              ForwardedRequestContext serverCtx,
                                              ForwardedResponseWriter responseCapture,
                                              Authenticated authenticated) {
        if (securityEnabled) {
            ScopedValue.where(SecurityContextHolder.scopedValue(),
                              authenticated.context())
                       .run(() -> dispatchValidatedManagementForward(context,
                                                                     request,
                                                                     network,
                                                                     ser,
                                                                     serverCtx,
                                                                     responseCapture,
                                                                     authenticated));

            return;
        }

        dispatchValidatedManagementForward(context, request, network, ser, serverCtx, responseCapture, authenticated);
    }

    @SuppressWarnings("JBCT-PAT-01")
    private void dispatchValidatedManagementForward(HttpRequestContext context,
                                                    HttpForwardRequest request,
                                                    ClusterNetwork network,
                                                    Serializer ser,
                                                    ForwardedRequestContext serverCtx,
                                                    ForwardedResponseWriter responseCapture,
                                                    Authenticated authenticated) {
        // #1039 receive-side owner guard. A forwarded request is dispatched by `router.handle` right
        // below and never re-enters `dispatchManagementRequest`, so `tryForwardIfNotPartitionOwner`
        // does NOT run on this node — without this check a receiver that disagrees with the sender
        // about the owner answers anyway and returns 200 with `servedByOwner=false`, which is the
        // ambiguous answer #1039 exists to remove.
        if (checkCompleteView(context.method(),
                              context.path(),
                              nodeSupplier.get().hasCompleteClusterView()).flatMap(_ -> checkForwardedPartitionOwner(context.method(),
                                                                                                                     context.path(),
                                                                                                                     nodeSupplier.get()
                                                                                                                                 .self(),
                                                                                                                     request.sender(),
                                                                                                                     this::resolvePartitionOwner))
                             .onFailure(cause -> sendManagementForwardFailure(network, request, "", cause))
                             .isFailure()) {
            return;
        }

        if (router.map(table -> table.handle(serverCtx, responseCapture, authenticated)).or(false)) {
            responseCapture.completion()
                           .onSuccess(responseData -> sendManagementForwardSuccess(network, request, ser, responseData))
                           .onFailure(cause -> sendManagementForwardFailure(network, request, "", cause));

            return;
        }

        for (var handler : legacyRoutes) {
            if (handler.handle(serverCtx, responseCapture)) {
                responseCapture.completion()
                               .onSuccess(responseData -> sendManagementForwardSuccess(network,
                                                                                       request,
                                                                                       ser,
                                                                                       responseData))
                               .onFailure(cause -> sendManagementForwardFailure(network, request, "", cause));

                return;
            }
        }

        var notFoundBody = ProblemResponses.renderProblemBytes(org.pragmatica.http.HttpStatus.NOT_FOUND,
                                                               "No route found for " + context.method()
                                                              + " " + context.path(),
                                                               context.path(),
                                                               context.requestId());
        var notFound = new HttpResponseData(HttpStatus.NOT_FOUND.code(),
                                            Map.of("Content-Type", ProblemResponses.problemContentType()),
                                            notFoundBody);

        sendManagementForwardSuccess(network, request, ser, notFound);
    }

    /// Does this node accept a request that reached it by owner forwarding (#1039)?
    ///
    /// Package-visible, static and pure for the same reason [#answersPartitionLocally] is: the
    /// dispatch around it cannot be driven without a live listener, so the DECISION is the thing a
    /// test can hold. Success means "dispatch it"; a failure is the cause the receiver sends back,
    /// which [HttpForwarder#onHttpForwardResponse] hands to the sender's `sendForwardError` as a 503.
    ///
    /// Only [RouteTarget.PartitionOwner] routes are judged, and for those the arrival IS the evidence
    /// of a prior hop: `forwardToPartitionOwner` is the single path that forwards them, so a
    /// partition-owner route arriving over the cluster channel has been owner-forwarded exactly once.
    /// Every other target is dispatched exactly as before — a leader-, core-, task-group- or
    /// node-targeted forward is not an owner decision and must not be re-judged here.
    ///
    /// The refusal does NOT re-forward. A second hop is what could cycle; the sender already resolved
    /// an owner, so a receiver that resolves a different one has observed the skew itself, and naming
    /// it terminates the disagreement in one round instead of trading it back.
    ///
    /// An unmatched route yields success: `router.handle` and the legacy handlers below it own the
    /// 404, and refusing here would turn an unknown path into a 503.
    static Result<Unit> checkCompleteView(String methodName, String path, boolean completeView) {
        var requiresCore = parseRoutingMethod(methodName).flatMap(method -> ManagementRoute.match(method, path).option())
                                             .map(matched -> matched.route()
                                                                    .target() instanceof RouteTarget.AnyCoreNode)
                                             .or(false);

        return requiresCore && !completeView
               ? new ManagementRouteError.IncompleteClusterView().result()
               : Result.unitResult();
    }

    static Result<Unit> checkForwardedPartitionOwner(String methodName,
                                                     String path,
                                                     NodeId self,
                                                     NodeId sender,
                                                     HttpForwarder.PartitionOwnerResolver ownerResolver) {
        var matched = parseRoutingMethod(methodName).flatMap(method -> ManagementRoute.match(method, path).option());

        if (matched.isEmpty()) {
            return Result.unitResult();
        }

        var matchedRoute = matched.unwrap();

        return switch (matchedRoute.route()
                                   .target()) {
            case RouteTarget.PartitionOwner(var partitionParamIndex) -> checkOwnerIsSelf(matchedRoute,
                                                                                         partitionParamIndex,
                                                                                         path,
                                                                                         self,
                                                                                         sender,
                                                                                         ownerResolver);
            // Exhaustive by design rather than a `default`: a new RouteTarget must make this decision
            // deliberately instead of inheriting "dispatch anyway".
            case RouteTarget.LocalNode _, RouteTarget.AnyCoreNode _, RouteTarget.TaskGroupTarget _, RouteTarget.LeaderNode _, RouteTarget.NodeIdParam _ -> Result.unitResult();
        };
    }

    /// The owner comparison behind [#checkForwardedPartitionOwner], split out so the switch above
    /// stays a routing decision and this stays the ownership decision.
    ///
    /// An unresolvable owner fails rather than defaulting to local, for the reason spelled out on
    /// [#answersPartitionLocally]: answering locally would emit `servedByOwner=false` with an empty
    /// replica ring, indistinguishable from a genuinely empty partition.
    private static Result<Unit> checkOwnerIsSelf(MatchedRoute matched,
                                                 int partitionParamIndex,
                                                 String path,
                                                 NodeId self,
                                                 NodeId sender,
                                                 HttpForwarder.PartitionOwnerResolver ownerResolver) {
        var routeName = matched.route().name();
        var owner = ownerResolver.resolve(matched, partitionParamIndex);

        if (owner.isEmpty()) {
            return ManagementRouteError.partitionOwnerUnresolved(routeName, path).result();
        }

        if (owner.unwrap().equals(self)) {
            return Result.unitResult();
        }

        return ManagementRouteError.ownerForwardLoop(routeName,
                                                     sender.id())
                                   .result();
    }

    private void sendManagementForwardSuccess(ClusterNetwork network,
                                              HttpForwardRequest request,
                                              Serializer ser,
                                              HttpResponseData responseData) {
        Result.lift1(ser::encode, responseData)
              .onSuccess(payload -> sendManagementForwardPayload(network, request, payload))
              .onFailure(cause -> sendManagementForwardFailure(network,
                                                               request,
                                                               "Response serialization failed: ",
                                                               cause));
    }

    private void sendManagementForwardPayload(ClusterNetwork network, HttpForwardRequest request, byte[] payload) {
        var forwardResponse = new HttpForwardResponse(nodeSupplier.get().self(),
                                                      request.correlationId(),
                                                      request.requestId(),
                                                      true,
                                                      payload,
                                                      Pipeline.MANAGEMENT);

        sendManagementForwardReply(network, request, forwardResponse);
        log.trace("Sent management forward success response [{}]", request.requestId());
    }

    private void sendManagementForwardFailure(ClusterNetwork network,
                                              HttpForwardRequest request,
                                              String prefix,
                                              Cause cause) {
        log.warn("[{}] Management forward request failed (cause chain: {})",
                 request.requestId(),
                 HttpError.causeChain(cause));
        sendManagementForwardError(network, request, prefix + HttpError.clientMessage(cause));
    }

    private void sendManagementForwardError(ClusterNetwork network, HttpForwardRequest request, String errorMessage) {
        log.warn("Management forward error [{}]: {}", request.requestId(), errorMessage);
        var forwardResponse = new HttpForwardResponse(nodeSupplier.get().self(),
                                                      request.correlationId(),
                                                      request.requestId(),
                                                      false,
                                                      errorMessage.getBytes(StandardCharsets.UTF_8),
                                                      Pipeline.MANAGEMENT);

        sendManagementForwardReply(network, request, forwardResponse);
    }

    /// #2569 / #2583 P2: the reply is re-sent while the transport proves it did not write it (see [ForwardReplyResender]),
    /// for as long as the requester can still be waiting. The window is the budget the request arrived with, measured from
    /// this first reply send: it can only overstate what is left, and a reply that outlives its requester is ignored there.
    private void sendManagementForwardReply(ClusterNetwork network,
                                            HttpForwardRequest request,
                                            HttpForwardResponse reply) {
        replyResender.deliver(network,
                              request.sender(),
                              reply,
                              Deadline.fromWireMillis(request.remainingMillis()).bounded(UNBUDGETED_REPLY_WINDOW));
    }

    @SuppressWarnings("JBCT-PAT-01")
    private boolean handleProbeRequest(String path, ResponseWriter response) {
        if ("/health/live".equals(path)) {
            var liveness = statusRoutes.buildLivenessResponse();
            var httpStatus = "UP".equals(liveness.status())
                             ? HttpStatus.OK
                             : HttpStatus.SERVICE_UNAVAILABLE;

            writeProbeJson(response, liveness, httpStatus);

            return true;
        }

        if ("/health/ready".equals(path)) {
            var readiness = statusRoutes.buildReadinessResponse();
            var httpStatus = "UP".equals(readiness.status())
                             ? HttpStatus.OK
                             : HttpStatus.SERVICE_UNAVAILABLE;

            writeProbeJson(response, readiness, httpStatus);

            return true;
        }

        return false;
    }

    private void writeProbeJson(ResponseWriter response, Object value, HttpStatus httpStatus) {
        probeJsonMapper.writeAsString(value)
                       .onSuccess(json -> response.respond(httpStatus, json))
                       .onFailure(cause -> ProblemResponses.writeProblem(response,
                                                                         cause,
                                                                         org.pragmatica.http.HttpStatus.INTERNAL_SERVER_ERROR,
                                                                         HttpError.clientMessage(cause),
                                                                         "/health",
                                                                         ""));
    }

    /// Spec event-stream-namespaces §6.1/§12.2: writes to `system:*` streams are forbidden over the
    /// HTTP surface regardless of caller role — the framework holds the only producer reference to
    /// system streams. The compile-time SPI split already blocks app code; this is the HTTP-path
    /// guard. It runs ahead of (and independent of) the role/auth pipeline so a `system:*` publish
    /// returns 405 Method Not Allowed even when management security is disabled.
    ///
    /// Identity resolution reuses the same canonicalization the dispatch path uses:
    /// [ManagementRoute#match] resolves the concrete route + params (the same call
    /// [#resolvePermission] makes for the same request), and the target engine key is derived the
    /// same way [StreamManager#engineKey] derives it for the real handler — a canonical
    /// `(namespace, stream, version)` [ResourceAddress] for the catalog-form routes. A key is
    /// forbidden iff it names one of [SystemStreams#ALL].
    ///
    /// [ManagementRoute#STREAM_CREATE] is deliberately excluded from
    /// [#STREAM_IDENTITY_WRITE_ROUTES]: its target name is a JSON body field (`StreamCreateRequest`),
    /// not a path param, so this pre-auth gate cannot see it without a second, parallel body parser —
    /// which condition 1 rules out (identity resolution must reuse the dispatch path's
    /// canonicalization, not grow a private one). The honest consequence: CREATE's protection is
    /// **not pre-auth**. It is a separate, handler-level guard —
    /// `StreamApiRoutes#createStream(StreamCreateRequest)` (moved from `StreamRoutes` by #968) — that runs unconditionally as the first statement of the
    /// sole method that ever mints a stream, before any state change, with no early-return path
    /// around it. That guard exists in addition to (not instead of) `createStreamWithConfig`'s
    /// idempotent create-if-absent behavior: idempotency alone only protects a name collision
    /// *after* `SystemStreamBootstrap` has registered [SystemStreams#ALL] at cluster startup: a
    /// CREATE racing ahead of bootstrap would otherwise find `streamInfo(name)` empty and mint a
    /// caller-controlled config under a reserved name. The handler-level guard is pinned
    /// adversarially in `StreamRoutesCreateSystemStreamTest`, including against a caller with full
    /// privileges naming a framework stream in the body — auth level does not matter here because
    /// the check runs regardless of it.
    ///
    /// [ManagementRoute#CONSUMER_GROUP_JOIN]/[ManagementRoute#CONSUMER_GROUP_LEAVE] are likewise not
    /// covered here: their target stream name travels in the request body
    /// (`JoinGroupRequest`/`LeaveGroupRequest`), not the path, and this gate only inspects
    /// method+path. Since #742 they carry the same post-auth, handler-level guard as CREATE —
    /// `StreamRoutes#joinGroup`/`#leaveGroup`, first statement, same predicate, pinned by
    /// `StreamRoutesGroupSystemStreamTest`. The path-identity reshape (management-api-versioning-spec.md
    /// §3.3) remains deferred (ruled 2026-08-30, #754), not merely untidy: catalog `deleteGroup`
    /// evicts every consumer at a stream address, so a naive fold of `LEAVE` onto it would be a
    /// destructive semantic inversion under the same user-facing verb (legacy `LEAVE` removes one
    /// named consumer). That design fix is #754's, independent of the guard.
    ///
    /// A route match whose params fail to resolve to a [ResourceAddress] (malformed namespace or
    /// version) fails closed — treated as forbidden, not passed through.
    private boolean rejectSystemStreamWrite(HttpRequest ctx, ResponseWriter response, String path, String methodName) {
        if (!isSystemStreamWriteOverHttp(methodName, path)) {
            return false;
        }

        ProblemResponses.writeProblem(response,
                                      org.pragmatica.http.HttpStatus.METHOD_NOT_ALLOWED,
                                      "Writes to system:* streams are not permitted over HTTP",
                                      path,
                                      ctx.requestId());

        return true;
    }

    /// Pure decision used by [#rejectSystemStreamWrite] — package-visible so the 405 gate can be
    /// unit-tested without standing up the HTTP pipeline. A request is a system-stream write iff it
    /// route-matches one of [#STREAM_IDENTITY_WRITE_ROUTES] and the resolved engine key names a
    /// framework stream (or the route matched but the params didn't resolve at all — fail closed).
    static boolean isSystemStreamWriteOverHttp(String methodName, String path) {
        return parseRoutingMethod(methodName).flatMap(m -> ManagementRoute.match(m, path).option())
                                 .filter(matched -> STREAM_IDENTITY_WRITE_ROUTES.contains(matched.route()))
                                 .map(ManagementServerImpl::isForbiddenWrite)
                                 .or(false);
    }

    private static boolean isForbiddenWrite(MatchedRoute matched) {
        return resolveEngineKey(matched).map(SystemStreams::isForbiddenEngineKey)
                               .or(true);
    }

    /// Mirrors [StreamManager#engineKey]'s two-shape resolution off a [MatchedRoute]'s raw params
    /// instead of an already-built [ResourceAddress].
    ///
    /// [ManagementRoute#STREAM_REPLICAS] joins the write routes here (#1039) rather than growing a
    /// second reduction for the owner-forwarding dispatch path: it carries the same
    /// (namespace, stream, version) identity params, and one declaration resolving to two engine keys
    /// is the defect tracked by #1040. This method's identity is now read by BOTH the pre-auth write
    /// gate and owner dispatch, so a change to the reduction moves them together.
    ///
    /// Package-visible so the identity reduction is pinnable directly against
    /// `StreamManager.engineKey` — the same reason [#isSystemStreamWriteOverHttp] and
    /// [#resolvePermission] are.
    static Option<String> resolveEngineKey(MatchedRoute matched) {
        return switch (matched.route()) {
            case STREAMS_PUBLISH, STREAMS_PUBLISH_BATCH, STREAMS_CREATE, STREAMS_DELETE, STREAMS_GROUP_CREATE, STREAMS_GROUP_DELETE, STREAM_REPLICAS -> matched.param("namespace").flatMap(ns -> matched.param("stream")
                                                                                                                                                                                                        .flatMap(stream -> matched.param("version")
                                                                                                                                                                                                                                  .flatMap(ver -> ResourceAddress.resourceAddress(ns,
                                                                                                                                                                                                                                                                                  stream,
                                                                                                                                                                                                                                                                                  ver).option()))).map(StreamManager::engineKey);
            default -> Option.empty();
        };
    }

    /// Identity-bearing write routes this pre-auth path gate covers — see
    /// [#rejectSystemStreamWrite]'s doc for why [ManagementRoute#STREAM_CREATE] and the
    /// `CONSUMER_GROUP_*` routes are covered instead by a post-auth, handler-level guard (body-carried
    /// identity). `STREAMS_PUBLISH_BATCH` was missing from this set until #742's review: the batch
    /// form wrote to the framework's own ring while the single form was refused. `STREAMS_CREATE`
    /// (#1224) carries path-based identity from the start — unlike the legacy `STREAM_CREATE` this
    /// gate cannot see, so it belongs here rather than needing its own handler-level guard.
    private static final Set<ManagementRoute> STREAM_IDENTITY_WRITE_ROUTES = Set.of(ManagementRoute.STREAMS_PUBLISH,
                                                                                    ManagementRoute.STREAMS_PUBLISH_BATCH,
                                                                                    ManagementRoute.STREAMS_CREATE,
                                                                                    ManagementRoute.STREAMS_DELETE,
                                                                                    ManagementRoute.STREAMS_GROUP_CREATE,
                                                                                    ManagementRoute.STREAMS_GROUP_DELETE);

    private Result<Authenticated> validateManagementSecurity(HttpRequest ctx,
                                                             ResponseWriter response,
                                                             String path,
                                                             HttpMethod method) {
        var httpContext = toManagementRequestContext(ctx, path);
        var policy = SecurityPolicy.apiKeyRequired();
        var methodName = method.name();
        var permission = resolvePermission(methodName, path);

        return securityValidator.validate(httpContext, policy)
                                .flatMap(authenticated -> enforceAndAuditDenial(authenticated,
                                                                                permission,
                                                                                methodName,
                                                                                path))
                                .onFailure(cause -> handleManagementSecurityFailure(response,
                                                                                    cause,
                                                                                    path,
                                                                                    methodName,
                                                                                    ctx.requestId()))
                                .onSuccess(authenticated -> logManagementAccess(authenticated.context(),
                                                                                methodName,
                                                                                path));
    }

    /// #299: per-operation authorization. Resolve the minimum role by EXACT route match
    /// ([ManagementRoute#match]) against the per-operation table, rather than coarse path-prefix
    /// containment. A path with no matching ManagementRoute (e.g. an unknown or future route) falls
    /// back to the prefix registry, which itself denies-by-default (ADMIN) for unrecognized mutations.
    /// Package-visible for the same reason as [#resolveSecurityErrorStatus] below: a test asserting
    /// that a boot-window request is refused by AUTHENTICATION must show, in the same run, that the
    /// route it aimed at resolves to a permission the refused caller would otherwise have satisfied
    /// -- otherwise "denied" is indistinguishable from "never matched a route" (#908).
    ///
    /// #1101 — the prefix fallback must never resolve WEAKER than an exact route the path extends.
    /// `DELETE /api/v1/config/nodes/<id>/<key>/junk` has no exact match (one segment too many), the
    /// prefix `/api/v1/config` is OPERATOR, and the exact `CONFIG_NODE_DELETE` it extends is ADMIN —
    /// so an OPERATOR key authorised for a request the router then dispatched to the ADMIN handler.
    /// The fallback is now the STRICTEST of the prefix rule and every same-method exact route in the
    /// same resource family (the path up to and including the first segment after `/api/v1` — or
    /// `/repository`): deny-by-default for an unmatched mutation wherever a stricter exact route
    /// lives. The routing half (an over-length path is a miss) lives in
    /// `RequestRouter.selectBestRoute`, and neither half alone is the fix.
    static RoutePermission resolvePermission(String methodName, String path) {
        var method = parseRoutingMethod(methodName);
        var exact = method.flatMap(m -> ManagementRoute.match(m, path).option())
                          .map(matched -> ManagementRoutePermissions.permissionFor(matched.route()));

        if (exact.isPresent()) {
            return exact.unwrap();
        }

        var fallback = RoutePermissionRegistry.resolve(methodName, path);

        return method.map(m -> strictestOf(fallback,
                                           extendedExactRoutes(m, path)))
                     .or(fallback);
    }

    /// Exact routes of the same method in the request's resource family — every route an unmatched
    /// request under that family could be aiming at, however the extra segments are placed.
    private static List<ManagementRoute> extendedExactRoutes(org.pragmatica.http.HttpMethod method, String path) {
        var family = resourceFamily(path);

        return Stream.of(ManagementRoute.values())
                     .filter(route -> route.method() == method)
                     .filter(route -> resourceFamily(route.prefix()).equals(family))
                     .toList();
    }

    /// `/api/v1/config/nodes/x` → `/api/v1/config`; `/repository/org/x` → `/repository`; anything
    /// else → its first segment.
    private static String resourceFamily(String path) {
        var segments = path.split("/");
        var depth = path.startsWith("/api/v1/")
                    ? 4
                    : 2;

        return String.join("/",
                           Arrays.copyOfRange(segments, 0, Math.min(depth, segments.length)));
    }

    /// ADMIN(0) outranks OPERATOR(1) outranks VIEWER(2): the smallest ordinal is the strictest.
    private static RoutePermission strictestOf(RoutePermission fallback, List<ManagementRoute> extended) {
        return extended.stream()
                       .map(ManagementRoutePermissions::permissionFor)
                       .reduce(fallback,
                               (a, b) -> a.minimumRole()
                                          .ordinal() <= b.minimumRole()
                                                         .ordinal()
                                         ? a
                                         : b);
    }

    /// Enforces on the validated context and keeps the [Authenticated] whole: a grant is minted only at the credential
    /// match, never here.
    private Result<Authenticated> enforceAndAuditDenial(Authenticated authenticated,
                                                        RoutePermission permission,
                                                        String method,
                                                        String path) {
        var sc = authenticated.context();

        return RoleEnforcer.enforce(sc, permission)
                           .onFailure(_ -> auditAccessDenied(sc, method, path, permission))
                           .map(_ -> authenticated);
    }

    private void auditAccessDenied(SecurityContext sc, String method, String path, RoutePermission permission) {
        var principal = sc.isAuthenticated()
                        ? sc.principal().value()
                        : "anonymous";
        var actualRole = sc.authorizationRole().name();
        var requiredRole = permission.minimumRole().name();

        AuditLog.accessDenied(principal, method, path, actualRole, requiredRole);
        nodeSupplier.get()
                    .route(OperationalEvent.AccessDenied.accessDenied(principal, method, path, actualRole, requiredRole));
    }

    private static void logManagementAccess(SecurityContext securityContext, String method, String path) {
        var principal = securityContext.isAuthenticated()
                        ? securityContext.principal().value()
                        : "anonymous";

        AuditLog.managementAccess("mgmt", principal, method, path);
    }

    private static HttpRequestContext toManagementRequestContext(HttpRequest ctx, String path) {
        return HttpRequestContext.httpRequestContext(path,
                                                     ctx.method().name(),
                                                     ctx.queryParams().asMap(),
                                                     ctx.headers().asMap(),
                                                     ctx.body(),
                                                     ctx.trailers().asMap(),
                                                     "mgmt",
                                                     SecurityContext.securityContext());
    }

    @SuppressWarnings("JBCT-PAT-01")
    private void handleManagementSecurityFailure(ResponseWriter response,
                                                 Cause cause,
                                                 String path,
                                                 String method,
                                                 String requestId) {
        AuditLog.authFailure("mgmt", cause.message(), method, path);
        var status = resolveSecurityErrorStatus(cause);

        requestObserver.recordSecurityDenial(classifyDenialType(cause), method, path);
        if (status == HttpStatus.UNAUTHORIZED) {
            response.header("WWW-Authenticate", authenticateChallenge(cause));
        }

        ProblemResponses.writeProblem(response, cause, toRoutingStatus(status), denialDetail(cause), path, requestId);
    }

    /// #2926: `ApiKey realm="Aether"`, plus the RFC 6750 section 3.1 `error` auth-param when a credential was
    /// presented and refused. Package-visible so the exact challenge can be asserted without the HTTP pipeline.
    static String authenticateChallenge(Cause cause) {
        return SecurityError.challenge("ApiKey", "Aether", cause);
    }

    private static final String AUTHENTICATION_DENIAL = "Management API authentication refused: ";

    private static final String AUTHORIZATION_DENIAL = "Management API authorization refused (authorization_role axis: ADMIN > OPERATOR > VIEWER, set per key as"
                                                     + " authorization_role; the roles that gate app-HTTP routes are a separate axis and do not apply here): ";

    /// #962: the refusal names the PLANE and, for an authorization refusal, the AXIS. App-HTTP api-key mode arms this
    /// plane too (same keys, same bootstrap admin key), but the two planes check different things: app-HTTP route
    /// policies test the key's `roles`, this plane tests its `authorization_role`. A bare "role VIEWER cannot access
    /// OPERATOR endpoint" named neither, so an operator who had just enabled api-key mode for the application plane
    /// diagnosed the wrong component. Package-visible for the same reason as [#resolveSecurityErrorStatus].
    static String denialDetail(Cause cause) {
        return switch (cause) {
            case SecurityError.AccessDenied _, RoleEnforcer.AuthorizationError.AccessDenied _ -> AUTHORIZATION_DENIAL + HttpError.clientMessage(cause);
            default -> AUTHENTICATION_DENIAL + HttpError.clientMessage(cause);
        };
    }

    private static org.pragmatica.http.HttpStatus toRoutingStatus(HttpStatus status) {
        for (var s : org.pragmatica.http.HttpStatus.values()) {
            if (s.code() == status.code()) {
                return s;
            }
        }

        return org.pragmatica.http.HttpStatus.INTERNAL_SERVER_ERROR;
    }

    private static String classifyDenialType(Cause cause) {
        return switch (cause) {
            case SecurityError.MissingCredentials _ -> "auth_failure";
            case SecurityError.InvalidCredentials _ -> "auth_failure";
            case SecurityError.AccessDenied _ -> "insufficient_role";
            case SecurityError.InsufficientRole _ -> "insufficient_role";
            case RoleEnforcer.AuthorizationError.AccessDenied _ -> "insufficient_role";
            default -> "auth_failure";
        };
    }

    /// Package-visible so the status an authentication failure actually reaches the response writer
    /// with can be asserted without standing up the HTTP pipeline -- the same reason
    /// [#isSystemStreamWriteOverHttp] is (see `ManagementBootWindowAuthTest`, #908). This switch,
    /// not [org.pragmatica.aether.http.security.SecurityError#httpStatus()], is what decides the
    /// wire status on this plane.
    static HttpStatus resolveSecurityErrorStatus(Cause cause) {
        return switch (cause) {
            case SecurityError.MissingCredentials _ -> HttpStatus.UNAUTHORIZED;
            case SecurityError.InvalidCredentials _ -> HttpStatus.UNAUTHORIZED;
            case SecurityError.AccessDenied _ -> HttpStatus.FORBIDDEN;
            case SecurityError.InsufficientRole _ -> HttpStatus.FORBIDDEN;
            case RoleEnforcer.AuthorizationError.AccessDenied _ -> HttpStatus.FORBIDDEN;
            case SecurityError.JwksFetchFailed _ -> HttpStatus.SERVICE_UNAVAILABLE;
            default -> HttpStatus.UNAUTHORIZED;
        };
    }
}

@SuppressWarnings("JBCT-RET-01")
final class InstrumentedResponseWriter implements ResponseWriter {
    private final ResponseWriter delegate;
    private int statusCode;

    private InstrumentedResponseWriter(ResponseWriter delegate) {
        this.delegate = delegate;
    }

    static InstrumentedResponseWriter instrumentedResponseWriter(ResponseWriter delegate) {
        return new InstrumentedResponseWriter(delegate);
    }

    @Override
    public void write(org.pragmatica.http.HttpStatus status, byte[] body, org.pragmatica.http.ContentType contentType) {
        statusCode = status.code();
        delegate.write(status, body, contentType);
    }

    @Override
    public ResponseWriter header(String name, String value) {
        delegate.header(name, value);

        return this;
    }

    String statusCategory() {
        if (statusCode >= 500) {
            return "5xx";
        }

        if (statusCode >= 400) {
            return "4xx";
        }

        return "2xx";
    }
}
