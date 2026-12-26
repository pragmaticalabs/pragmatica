// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.api.ManagementServerError;
import org.pragmatica.aether.api.ManagementApiResponses.ApplyConfigRequest;
import org.pragmatica.aether.api.ManagementApiResponses.ApplyConfigResponse;
import org.pragmatica.aether.api.ManagementApiResponses.ApplyOutcome;
import org.pragmatica.aether.api.ManagementApiResponses.CertificateStatusResponse;
import org.pragmatica.aether.api.ManagementApiResponses.ClusterConfigResponse;
import org.pragmatica.aether.api.ManagementApiResponses.ClusterConfigTextResponse;
import org.pragmatica.aether.api.ManagementApiResponses.ClusterStatusNodeInfo;
import org.pragmatica.aether.api.ManagementApiResponses.ClusterStatusResponse;
import org.pragmatica.aether.api.ManagementApiResponses.LoadBalancerStatusInfo;
import org.pragmatica.aether.api.ManagementApiResponses.ProvisionFailureInfo;
import org.pragmatica.aether.api.ManagementApiResponses.ProvisioningCircuitBreakerInfo;
import org.pragmatica.aether.api.ManagementApiResponses.SourceBreakerInfo;
import org.pragmatica.aether.api.ManagementApiResponses.ProvisioningDiagnosticsResponse;
import org.pragmatica.aether.api.ManagementApiResponses.DryRunResponse;
import org.pragmatica.aether.api.ManagementApiResponses.ScaleClusterResponse;
import org.pragmatica.aether.api.ManagementApiResponses.ScaleRequest;
import org.pragmatica.aether.api.ManagementApiResponses.TopologyEntryInfo;
import org.pragmatica.aether.api.ManagementApiResponses.UpgradeRequest;
import org.pragmatica.aether.api.ManagementApiResponses.UpgradeResponse;
import org.pragmatica.aether.config.cluster.ApplyRoute;
import org.pragmatica.aether.config.cluster.ClusterBootstrapConfig;
import org.pragmatica.aether.config.cluster.ClusterBootstrapConfigDiff;
import org.pragmatica.aether.config.cluster.ClusterBootstrapConfigParser;
import org.pragmatica.aether.config.cluster.ClusterBootstrapConfigValidator;
import org.pragmatica.aether.config.cluster.ClusterConfigError;
import org.pragmatica.aether.config.cluster.ClusterUpgradeToml;
import org.pragmatica.aether.config.cluster.CommunityPlacement;
import org.pragmatica.aether.config.cluster.DiffAction;
import org.pragmatica.aether.config.cluster.DiffPlan;
import org.pragmatica.aether.config.cluster.StoredClusterConfig;
import org.pragmatica.aether.deployment.cluster.ClusterConfigApplier;
import org.pragmatica.aether.deployment.cluster.ClusterReplication;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager;
import org.pragmatica.aether.deployment.cluster.UpgradeRunService;
import org.pragmatica.aether.slice.kvstore.AetherValue.UpgradeRunState;
import org.pragmatica.aether.slice.kvstore.AetherValue.UpgradeRunValue;
import org.pragmatica.aether.deployment.membership.view.MembershipView;
import org.pragmatica.aether.metrics.NodeReportedState;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.node.ProvisioningDiagnostics;
import org.pragmatica.aether.slice.delegation.TaskGroup;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AutoHealStateValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopologyEntry;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.HttpStatusAware;
import org.pragmatica.http.routing.Route;
import org.pragmatica.http.routing.RouteSource;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.net.tcp.security.CertificateRenewalScheduler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


@SuppressWarnings({"JBCT-SEQ-01", "JBCT-PAT-01"})
public final class ClusterConfigRoutes implements RouteSource {
    private static final Logger log = LoggerFactory.getLogger(ClusterConfigRoutes.class);

    private final Supplier<ManageableNode> nodeSupplier;
    private final ClusterConfigApplier applier;
    private final ApplyCommitHook commitHook;

    private ClusterConfigRoutes(Supplier<ManageableNode> nodeSupplier,
                                ClusterConfigApplier applier,
                                ApplyCommitHook commitHook) {
        this.nodeSupplier = nodeSupplier;
        this.applier = applier;
        this.commitHook = commitHook;
    }

    public static ClusterConfigRoutes clusterConfigRoutes(Supplier<ManageableNode> nodeSupplier,
                                                          ClusterConfigApplier applier) {
        return new ClusterConfigRoutes(nodeSupplier, applier, ApplyCommitHook.NONE);
    }

    public static ClusterConfigRoutes clusterConfigRoutes(Supplier<ManageableNode> nodeSupplier) {
        return new ClusterConfigRoutes(nodeSupplier,
                                       ClusterConfigApplier.NoTopologyManager.INSTANCE,
                                       ApplyCommitHook.NONE);
    }

    /// The test seam (S9): the same routes with a hook that runs between the checks and the fenced write.
    static ClusterConfigRoutes clusterConfigRoutes(Supplier<ManageableNode> nodeSupplier,
                                                   ClusterConfigApplier applier,
                                                   ApplyCommitHook commitHook) {
        return new ClusterConfigRoutes(nodeSupplier, applier, commitHook);
    }

    @Override
    public Stream<Route<?>> routes() {
        return Stream.of(ManagementRoutes.<ClusterConfigResponse> route(ManagementRoute.CLUSTER_CONFIG_GET)
                                         .to(_ -> buildConfigResponse())
                                         .asJson(),
                         ManagementRoutes.<ClusterConfigTextResponse> route(ManagementRoute.CLUSTER_CONFIG_TEXT_GET)
                                         .to(_ -> buildConfigTextResponse())
                                         .asJson(),
                         ManagementRoutes.<ProvisioningDiagnosticsResponse> route(ManagementRoute.CLUSTER_PROVISIONING_GET)
                                         .to(_ -> buildProvisioningResponse())
                                         .asJson(),
                         ManagementRoutes.<ClusterStatusResponse> route(ManagementRoute.CLUSTER_STATUS)
                                         .to(_ -> buildStatusResponse())
                                         .asJson(),
                         ManagementRoutes.<Object> route(ManagementRoute.CLUSTER_CONFIG_APPLY)
                                         .withBody(ApplyConfigRequest.class)
                                         .toJson(this::handleApplyConfig),
                         ManagementRoutes.<Object> route(ManagementRoute.CLUSTER_CONFIG_PREVIEW)
                                         .withBody(ApplyConfigRequest.class)
                                         .toJson(this::handlePreviewConfig),
                         ManagementRoutes.<ScaleClusterResponse> route(ManagementRoute.CLUSTER_SCALE)
                                         .withBody(ScaleRequest.class)
                                         .toJson(this::handleScale),
                         ManagementRoutes.<UpgradeResponse> route(ManagementRoute.CLUSTER_UPGRADE)
                                         .withBody(UpgradeRequest.class)
                                         .toJson(this::handleUpgrade));
    }

    // Package-private (matching the #335/#835 handleScale precedent) so
    // ClusterConfigRoutesNoConfigTest can drive the real route handler directly.
    Promise<ClusterConfigResponse> buildConfigResponse() {
        return lookupClusterConfig().map(ClusterConfigRoutes::toConfigResponse);
    }

    private Promise<ClusterConfigTextResponse> buildConfigTextResponse() {
        return lookupClusterConfig().map(ClusterConfigRoutes::toConfigTextResponse);
    }

    private static ClusterConfigTextResponse toConfigTextResponse(ClusterConfigValue config) {
        // HTTP boundary: the response keeps its `String` field, and the bootstrap seed (no source TOML)
        // renders as "".
        return new ClusterConfigTextResponse(config.tomlContent().or(""),
                                             config.clusterName(),
                                             config.version(),
                                             config.coreCount(),
                                             toTopologyInfo(config),
                                             config.coreMin(),
                                             config.coreMax(),
                                             config.deploymentType(),
                                             config.configVersion(),
                                             config.updatedAt());
    }

    private static ClusterConfigResponse toConfigResponse(ClusterConfigValue config) {
        return new ClusterConfigResponse(config.clusterName(),
                                         config.version(),
                                         config.coreCount(),
                                         toTopologyInfo(config),
                                         config.coreMin(),
                                         config.coreMax(),
                                         config.deploymentType(),
                                         config.configVersion(),
                                         config.updatedAt());
    }

    private static List<TopologyEntryInfo> toTopologyInfo(ClusterConfigValue config) {
        return config.desiredTopology()
                     .stream()
                     .map(entry -> new TopologyEntryInfo(entry.sourceName(),
                                                         entry.role(),
                                                         entry.count()))
                     .toList();
    }

    /// #336 observability — flatten the assembled provisioning diagnostics into a readable JSON view.
    /// `provisioningDiagnostics()` is present only on the leader that owns a `ClusterTopologyManager`;
    /// elsewhere it is empty, in which case an explanatory `leader=false` body is returned (matching how
    /// sibling routes surface "no data" — a valid body rather than an error).
    private Promise<ProvisioningDiagnosticsResponse> buildProvisioningResponse() {
        return Promise.success(nodeSupplier.get()
                                           .provisioningDiagnostics()
                                           .map(ClusterConfigRoutes::toProvisioningResponse)
                                           .or(NOT_LEADER_PROVISIONING));
    }

    static ProvisioningDiagnosticsResponse toProvisioningResponse(ProvisioningDiagnostics diagnostics) {
        var decision = diagnostics.decision();
        var breaker = diagnostics.circuitBreaker();
        var deficit = Math.max(0,
                               decision.configuredCoreCount() - decision.effective());

        return new ProvisioningDiagnosticsResponse(true,
                                                   decision.configuredCoreCount(),
                                                   decision.countedCoreMembers(),
                                                   decision.effective(),
                                                   deficit,
                                                   decision.armedForProvisioning(),
                                                   decision.reachedFullMembership(),
                                                   decision.quorumSafe(),
                                                   decision.trigger().name(),
                                                   decision.reason(),
                                                   decision.deficitAgeMs(),
                                                   new ProvisioningCircuitBreakerInfo(breaker.consecutiveFailures(),
                                                                                      breaker.tripped(),
                                                                                      breaker.nextAllowedMs(),
                                                                                      sourceBreakers(diagnostics.circuitBreakers())),
                                                   diagnostics.lastProvisionFailure()
                                                              .map(ClusterConfigRoutes::toFailureInfo),
                                                   diagnostics.inventoryWait().isPresent(),
                                                   diagnostics.inventoryWaits(),
                                                   diagnostics.inventoryWait().map(ClusterConfigRoutes::toFailureInfo));
    }

    private static Map<String, SourceBreakerInfo> sourceBreakers(Map<String, ClusterTopologyManager.CircuitBreakerState> states) {
        var infos = new TreeMap<String, SourceBreakerInfo>();

        states.forEach((source, state) -> infos.put(source, toSourceBreaker(state)));

        return infos;
    }

    private static SourceBreakerInfo toSourceBreaker(ClusterTopologyManager.CircuitBreakerState state) {
        return new SourceBreakerInfo(state.consecutiveFailures(), state.tripped(), state.nextAllowedMs());
    }

    private static ProvisionFailureInfo toFailureInfo(ClusterTopologyManager.LastProvisionFailure failure) {
        return new ProvisionFailureInfo(failure.cause(), failure.atEpochMs());
    }

    private static final ProvisioningDiagnosticsResponse NOT_LEADER_PROVISIONING = new ProvisioningDiagnosticsResponse(false,
                                                                                                                       0,
                                                                                                                       0,
                                                                                                                       0,
                                                                                                                       0,
                                                                                                                       false,
                                                                                                                       false,
                                                                                                                       false,
                                                                                                                       "NONE",
                                                                                                                       "Provisioning diagnostics available only on the leader that owns a cluster topology manager",
                                                                                                                       0L,
                                                                                                                       new ProvisioningCircuitBreakerInfo(0,
                                                                                                                                                          false,
                                                                                                                                                          0L,
                                                                                                                                                          Map.of()),
                                                                                                                       Option.none(),
                                                                                                                       false,
                                                                                                                       0L,
                                                                                                                       Option.none());

    // Package-private (matching the #335/#835 handleScale precedent) so
    // ClusterConfigRoutesNoConfigTest can drive the real route handler directly.
    Promise<ClusterStatusResponse> buildStatusResponse() {
        var node = nodeSupplier.get();

        return lookupClusterConfig().map(config -> assembleStatus(node, config));
    }

    private ClusterStatusResponse assembleStatus(ManageableNode node, ClusterConfigValue config) {
        var leaderId = node.leader().map(NodeId::id).or("none");
        var nodeInfos = buildNodeInfos(node, leaderId);
        var sliceCount = node.sliceStore().loaded().size();
        var sliceInstances = countSliceInstances(node);
        var certExpiry = buildCertificateExpiry(node);
        var lbInfo = buildLoadBalancerInfo(node);

        return new ClusterStatusResponse(config.clusterName(),
                                         config.version(),
                                         config.coreCount(),
                                         actualCoreCount(node),
                                         reconcilerStateName(node),
                                         leaderId,
                                         nodeInfos,
                                         sliceCount,
                                         sliceInstances,
                                         certExpiry.map(CertificateStatusResponse::expiresAt).or("N/A"),
                                         certExpiry.map(CertificateStatusResponse::secondsUntilExpiry).or(0L),
                                         config.configVersion(),
                                         node.uptimeSeconds(),
                                         lbInfo);
    }

    private static int countSliceInstances(ManageableNode node) {
        return node.deploymentMap()
                   .allDeployments()
                   .stream()
                   .mapToInt(d -> d.instances()
                                   .size())
                   .sum();
    }

    /// #583: core-scoped count shared by `assembleStatus`'s `actualCoreCount` and
    /// `reconcilerStateName` — `connectedNodeCount()+1` counted every connected peer regardless
    /// of role, so worker nodes could push both the reported core count and the convergence
    /// state past a role-blind threshold while genuinely below the configured core minimum.
    /// `coreCountedMembers()` already includes self when self is core.
    private static int actualCoreCount(ManageableNode node) {
        return node.membershipFsm()
                   .coreCountedMembers()
                   .size();
    }

    private static List<ClusterStatusNodeInfo> buildNodeInfos(ManageableNode node, String leaderId) {
        var leaderOpt = node.leader();
        var view = node.membershipView();
        var topology = node.topologyManager();
        var roleOverrides = collectRoleOverrides(node);
        // RC1 membership-v2: per-peer state sourced from the NTT-derived generation
        // snapshot's
        // `coreMembers` lifecycle enum (mirrors StatusRoutes.lifecycleStateMap). Empty when no
        // snapshot has been published yet.
        var kvStateMap = reportedStateMap(node);

        return node.metricsCollector()
                   .allMetrics()
                   .keySet()
                   .stream()
                   .map(nid -> toStatusNodeInfo(nid,
                                                leaderOpt,
                                                view,
                                                topology,
                                                roleOverrides,
                                                kvStateMap.getOrDefault(nid, ""),
                                                leaderId))
                   .toList();
    }

    /// #583: demotion/manual-promotion overrides ONLY, mirrors StatusRoutes.collectRoleOverrides
    /// (same KV table, same "not a general role map" caveat — see that method's doc).
    private static Map<String, String> collectRoleOverrides(ManageableNode node) {
        var roleMap = new HashMap<String, String>();

        node.kvStore()
            .forEach(ActivationDirectiveKey.class,
                     ActivationDirectiveValue.class,
                     (key, value) -> roleMap.put(key.nodeId().id(),
                                                 value.role()));

        return roleMap;
    }

    private static ClusterStatusNodeInfo toStatusNodeInfo(NodeId nid,
                                                          Option<NodeId> leaderOpt,
                                                          MembershipView view,
                                                          TopologyManager topology,
                                                          Map<String, String> roleOverrides,
                                                          String kvState,
                                                          String leaderId) {
        // derivedStatus — operator-visible projection, mirrors StatusRoutes.toNodeInfo:
        // present peers surface their real reported work-state (READY when no pong yet);
        // absent peers show UNKNOWN.
        var derivedStatus = view.isPresent(nid)
                            ? presentDisplay(kvState)
                            : "UNKNOWN";
        var role = resolveNodeRole(nid, topology, roleOverrides);

        return new ClusterStatusNodeInfo(nid.id(),
                                         role,
                                         kvState,
                                         derivedStatus,
                                         AetherNode.VERSION,
                                         nid.id().equals(leaderId));
    }

    /// #583: label first (present for every node, including cluster-minted workers that never
    /// receive an override), the override map on top for an operator's explicit
    /// demotion/promotion. Lowercase per this endpoint's documented contract
    /// (management-api.md `/api/cluster/status`) — deliberately NOT `TopologyEntry.CORE_ROLE`,
    /// which names an unrelated concept (`ClusterConfigValue.desiredTopology`'s declared shape,
    /// not this runtime `NodeInfo` label).
    private static String resolveNodeRole(NodeId nid, TopologyManager topology, Map<String, String> roleOverrides) {
        var override = Option.option(roleOverrides.get(nid.id()));
        var label = topology.get(nid).flatMap(info -> Option.option(info.labels().get(NodeInfo.LABEL_ROLE)));

        return override.orElse(label)
                       .map(text -> text.toLowerCase(Locale.ROOT))
                       .or("core");
    }

    private static String presentDisplay(String reportedState) {
        return reportedState.isEmpty()
               ? NodeReportedState.READY.name()
               : reportedState;
    }

    /// Membership-v2 finale: per-peer work-state display map sourced from the real
    /// node-authoritative `NodeReportedState` (SYNCING / READY / DRAINING) carried on the metrics
    /// pong — the synthetic per-node lifecycle enum was removed. Empty when no pong observed yet.
    private static Map<NodeId, String> reportedStateMap(ManageableNode node) {
        return node.metricsCollector()
                   .reportedStates()
                   .entrySet()
                   .stream()
                   .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,
                                                         entry -> entry.getValue()
                                                                       .name()));
    }

    private static String reconcilerStateName(ManageableNode node) {
        return actualCoreCount(node) >= node.topologyConfig()
                                            .clusterSize()
               ? "CONVERGED"
               : "RECONCILING";
    }

    private static Option<CertificateStatusResponse> buildCertificateExpiry(ManageableNode node) {
        return node.certRenewalScheduler()
                   .map(scheduler -> toCertStatus(node.tlsEnabled(),
                                                  scheduler));
    }

    private static CertificateStatusResponse toCertStatus(boolean tlsEnabled, CertificateRenewalScheduler scheduler) {
        return new CertificateStatusResponse(tlsEnabled,
                                             scheduler.currentNotAfter().toString(),
                                             scheduler.secondsUntilExpiry(),
                                             scheduler.lastRenewalAt().toString(),
                                             scheduler.renewalStatus().name());
    }

    private static Option<LoadBalancerStatusInfo> buildLoadBalancerInfo(ManageableNode node) {
        return node.taskGroupOwnerResolver()
                   .apply(TaskGroup.DEPLOYMENT)
                   .option()
                   .flatMap(ownerId -> node.topologyManager()
                                           .get(ownerId)
                                           .map(info -> toLbStatusInfo(ownerId, info, node)));
    }

    private static LoadBalancerStatusInfo toLbStatusInfo(NodeId ownerId, NodeInfo info, ManageableNode node) {
        var host = info.address().host();
        var appEndpoint = "http://" + host + ":" + node.appHttpPort();
        var mgmtEndpoint = "http://" + host + ":" + node.managementPort();

        return new LoadBalancerStatusInfo("elected", ownerId.id(), appEndpoint, mgmtEndpoint);
    }

    /// Package-visible so the apply pipeline can be driven from a test with a constructed request,
    /// exercising the real routing/store path without faking JSON deserialization.
    Promise<Object> handleApplyConfig(ApplyConfigRequest request) {
        return planFor(request).flatMap(this::executePlan);
    }

    /// `POST /api/v1/cluster/config-preview` (#4480): what applying the same request would do, refusals included. It plans
    /// and describes; it has no path to [#executePlan], the one place a plan is stored. What an apply refuses only while
    /// committing (no leader, a competing write) depends on the moment of the commit and is not previewed.
    Promise<Object> handlePreviewConfig(ApplyConfigRequest request) {
        return planFor(request).flatMap(ClusterConfigRoutes::describePlan);
    }

    private Promise<ApplyPlan> planFor(ApplyConfigRequest request) {
        return parseAndValidateConfig(request.tomlContent()).async()
                                     .flatMap(desired -> routeApply(desired, request));
    }

    /// Whether anything is stored decides the route — and it is decided on the OPTION, never on a
    /// failed lookup promise.
    ///
    /// This read `lookupClusterConfig().flatMap(processApply).orElse(storeInitialConfig)`, which
    /// cannot tell the lookup's own NOT_FOUND from a refusal raised INSIDE `processApply`. Every
    /// version conflict, immutable-field change and unfenced overwrite was therefore swallowed and
    /// re-run as a first-time store, answering the operator with success for a request the cluster
    /// had just rejected. Asking "is anything stored?" before the apply runs leaves an apply failure
    /// nowhere to fall through to, so it propagates to the caller as the response.
    private Promise<ApplyPlan> routeApply(ClusterBootstrapConfig desired, ApplyConfigRequest request) {
        return storedClusterConfig().fold(() -> planInitialStore(desired, request.tomlContent()),
                                          stored -> processApply(stored, desired, request));
    }

    /// The desired shape the cluster reconciles toward: every (source, role) the operator declared,
    /// carried in cluster state so cores can provision workers from it (RFC-0017). Previously only a
    /// single cluster-wide core count survived this boundary, which is why worker counts could not
    /// be acted on by the cluster at all.
    private static List<AetherValue.TopologyEntry> topologyOf(ClusterBootstrapConfig desired) {
        return desired.sources()
                      .entrySet()
                      .stream()
                      .flatMap(source -> source.getValue()
                                               .roles()
                                               .entrySet()
                                               .stream()
                                               .map(role -> new AetherValue.TopologyEntry(source.getKey(),
                                                                                          role.getKey().value(),
                                                                                          role.getValue().count().or(0))))
                      .toList();
    }

    /// Version stamped on the first config a cluster ever commits.
    private static final long INITIAL_CONFIG_VERSION = 1L;

    private static Promise<ApplyPlan> planInitialStore(ClusterBootstrapConfig desired, String tomlContent) {
        return Promise.success(ApplyPlan.Store.store(intendedConfig(desired, tomlContent, INITIAL_CONFIG_VERSION),
                                                     WriteFence.writeFence(Option.none()),
                                                     desired.derivedCoreCount(),
                                                     0,
                                                     List.of("Store the first cluster configuration; there is none to compare with.")));
    }

    /// The BootstrapModule self-seed is REPLACED, never diffed.
    ///
    /// Every node self-seeds a `ClusterConfigValue` at formation carrying no source TOML
    /// ([ClusterConfigValue#tomlContent] is empty) and a core-only topology, so a cluster has a committed
    /// config before the operator's TOML ever arrives. That seed holds no diffable document. When it was
    /// the empty string, the diff path parsed it, the parser's top-level `config_version` gate refused it,
    /// and every apply against a freshly formed cluster failed there; combined with the swallowed-failure
    /// fall-through this route used to have, the operator's real TOML (worker counts included) was dropped
    /// while the POST answered success. The typed shape (#1812) makes the seed a branch of this fold rather
    /// than a predicate each reader re-derives.
    ///
    /// Replacement is what BootstrapModule's own comment — "Bootstrap replaces it with the real
    /// per-source spec at formation" — already promised; the version still advances by one, so the
    /// RFC-0018 successor fence is satisfied and the write is confirmed like any other.
    ///
    /// #686: a request carrying a `route` must carry a real `expectedVersion`; the wildcard `0` is refused before anything
    /// else, whatever is stored, because the route check judges the plan against one exact committed config.
    private Promise<ApplyPlan> processApply(ClusterConfigValue stored,
                                            ClusterBootstrapConfig desired,
                                            ApplyConfigRequest request) {
        if (request.route().isPresent() && request.expectedVersion() == 0) {
            return new ClusterConfigError.UnfencedOverwrite(stored.configVersion()).promise();
        }

        return StoredClusterConfig.storedClusterConfig(stored.tomlContent()).fold(() -> planSeedReplacement(stored,
                                                                                                            desired,
                                                                                                            request.tomlContent()),
                                                                                  storedConfig -> checkVersionAsync(stored.configVersion(),
                                                                                                                    request.expectedVersion()).flatMap(_ -> executeDiff(stored,
                                                                                                                                                                        storedConfig,
                                                                                                                                                                        desired,
                                                                                                                                                                        request)),
                                                                                  cause -> checkVersionAsync(stored.configVersion(),
                                                                                                             request.expectedVersion()).flatMap(_ -> cause.promise()));
    }

    /// A stored value without a document cannot be compared, so the apply replaces it without a version check.
    private static Promise<ApplyPlan> planSeedReplacement(ClusterConfigValue stored,
                                                          ClusterBootstrapConfig desired,
                                                          String tomlContent) {
        return Promise.success(ApplyPlan.Store.store(intendedConfig(desired, tomlContent, stored.configVersion() + 1),
                                                     WriteFence.writeFence(Option.some(stored)),
                                                     desired.derivedCoreCount(),
                                                     stored.configVersion(),
                                                     List.of("Replace the self-written seed, which has no document to compare with.")));
    }

    /// Pure decision for the #289 fence — package-visible so it can be unit-tested without standing up
    /// a node + KV store. True iff a populated config (`storedVersion >= 1`) is about to be overwritten
    /// by an unfenced push (`expectedVersion == 0`). `expectedVersion=0` is the "fresh cluster"
    /// sentinel that bypasses the CAS check in [#checkVersionAsync]; allowing it to mutate an existing
    /// config would let a re-run of `aether cluster bootstrap` (which always posts `expectedVersion:0`)
    /// or a concurrent bootstrap blind-overwrite mutable cluster config.
    static boolean isUnfencedOverwrite(long storedVersion, long expectedVersion) {
        return storedVersion >= 1 && expectedVersion == 0;
    }

    private Promise<ApplyPlan> executeDiff(ClusterConfigValue stored,
                                           ClusterBootstrapConfig storedConfig,
                                           ClusterBootstrapConfig desired,
                                           ApplyConfigRequest request) {
        var plan = ClusterBootstrapConfigDiff.diff(storedConfig, desired);
        var removed = storedConfig.communities()
                                  .keySet()
                                  .stream()
                                  .filter(id -> !desired.communities()
                                                        .containsKey(id))
                                  .toList();

        if (removed.stream().anyMatch(id -> !communityRetired(id))) {
            return new ClusterConfigError.ParseFailed("Set community.target_size=0 and wait for DISSOLVED before removing its placement policy").promise();
        }

        if (!removed.isEmpty() && desired.communities().isEmpty() && topologyOf(desired).stream()
                                                                               .anyMatch(entry -> entry.role()
                                                                                                       .equals("worker") && entry.count() > 0)) {
            return new ClusterConfigError.ParseFailed("Removing the final community requires all legacy source worker counts to be zero in the same config").promise();
        }

        if (plan.hasImmutableChanges()) {
            return buildImmutableChangeError(plan).promise();
        }

        if (plan.isEmpty()) {
            // No-op (e.g. an idempotent bootstrap retry of the identical config): nothing to store, answered as UNCHANGED.
            // The #289 fence is intentionally NOT applied here so a benign retry-after-success stays
            // idempotent; only a real mutation is fenced below.
            return Promise.success(ApplyPlan.Unchanged.unchanged(stored));
        }
        // #289: a real mutation against an already-populated config must carry a real expectedVersion;
        // reject the unfenced `expectedVersion=0` push that would blind-overwrite mutable config.
        if (isUnfencedOverwrite(stored.configVersion(), request.expectedVersion())) {
            return new ClusterConfigError.UnfencedOverwrite(stored.configVersion()).promise();
        }

        var validationActions = !removed.isEmpty() && desired.communities().isEmpty()
                                ? plan.allActions().stream().filter(action -> !workerCountChange(action)).toList()
                                : plan.allActions();
        // #686: with a route, check 2 decides the route of every pool-changing action; without one, the pre-#686 rule.
        // The write is fenced on `stored`, and on the auto-heal value read here, before check 2 reads it for its own decision.
        var fence = writeFence(stored, request.route());

        return request.route()
                      .fold(() -> applier.validate(validationActions),
                            route -> applier.validateRoute(route, validationActions, storedConfig, desired))
                      .map(_ -> ApplyPlan.Store.store(intendedConfig(desired,
                                                                     request.tomlContent(),
                                                                     stored.configVersion() + 1),
                                                      fence,
                                                      desired.derivedCoreCount(),
                                                      stored.configVersion(),
                                                      plan.allActions()
                                                          .stream()
                                                          .map(ClusterConfigRoutes::formatAction)
                                                          .toList()));
    }

    /// M7 / S8: a write is fenced on the config it was checked against; a routed one also on the auto-heal value, `none` included.
    private WriteFence writeFence(ClusterConfigValue stored, Option<ApplyRoute> route) {
        var base = WriteFence.writeFence(Option.some(stored));

        return route.fold(() -> base,
                          _ -> base.witnessing(AutoHealObservation.autoHealObservation(autoHealState())));
    }

    private static boolean workerCountChange(DiffAction action) {
        return switch (action) {
            case DiffAction.ScaleUp scale -> scale.role() == org.pragmatica.aether.config.cluster.NodeRole.WORKER;
            case DiffAction.ScaleDown scale -> scale.role() == org.pragmatica.aether.config.cluster.NodeRole.WORKER;
            default -> false;
        };
    }

    private boolean communityRetired(String community) {
        var store = nodeSupplier.get().kvStore();

        if (store.getTyped(new AetherKey.CommunityKey(community),
                           AetherValue.CommunityValue.class)
                 .filter(value -> value.state() == org.pragmatica.aether.slice.kvstore.CommunityState.DISSOLVED && value.targetSize() == 0)
                 .isEmpty() || store.getTyped(new AetherKey.CommunityPlacementOperationKey(community),
                                              AetherValue.CommunityPlacementOperationValue.class)
                                    .filter(AetherValue.CommunityPlacementOperationValue::active)
                                    .isPresent()) {
            return false;
        }

        var assigned = new java.util.concurrent.atomic.AtomicBoolean();

        store.forEach(AetherKey.ActivationDirectiveKey.class,
                      AetherValue.ActivationDirectiveValue.class,
                      (_, value) -> {
                          if (value.communityId()
                                   .equals(community)) {
                              assigned.set(true);
                          }
                      });

        return ! assigned.get();
    }

    private Result<List<KVCommand.ReadWitness<AetherKey>>> retirementGuards(Option<ClusterConfigValue> before,
                                                                            ClusterConfigValue after) {
        return Result.all(communitiesOf(before.flatMap(ClusterConfigValue::tomlContent)),
                          communitiesOf(after.tomlContent()))
                     .flatMap(this::retirementGuards);
    }

    /// None declared without a text; the parse error for a text that cannot be read (#4398): which communities it retires is then unknown.
    private static Result<Map<String, CommunityPlacement>> communitiesOf(Option<String> text) {
        return StoredClusterConfig.storedClusterConfig(text)
                                  .readable()
                                  .map(stored -> stored.map(ClusterBootstrapConfig::communities)
                                                       .or(Map.of()));
    }

    private Result<List<KVCommand.ReadWitness<AetherKey>>> retirementGuards(Map<String, CommunityPlacement> previous,
                                                                            Map<String, CommunityPlacement> next) {
        var guards = new java.util.ArrayList<KVCommand.ReadWitness<AetherKey>>();

        for (var id : previous.keySet()) {
            if (next.containsKey(id)) {
                continue;
            }

            var communityKey = new AetherKey.CommunityKey(id);
            var operationKey = new AetherKey.CommunityPlacementOperationKey(id);
            var community = nodeSupplier.get().kvStore().getTyped(communityKey, AetherValue.CommunityValue.class);
            var operation = nodeSupplier.get()
                                        .kvStore()
                                        .getTyped(operationKey, AetherValue.CommunityPlacementOperationValue.class);

            if (community.filter(value -> value.state() == org.pragmatica.aether.slice.kvstore.CommunityState.DISSOLVED && value.targetSize() == 0)
                         .isEmpty() || operation.filter(AetherValue.CommunityPlacementOperationValue::active)
                                                .isPresent()) {
                return new ClusterConfigError.ParseFailed("Community retirement changed before config commit: " + id).result();
            }

            guards.add(new KVCommand.ReadWitness<>(communityKey, community.map(value -> (Object) value)));
            guards.add(new KVCommand.ReadWitness<>(operationKey, operation.map(value -> (Object) value)));
        }

        return Result.success(List.copyOf(guards));
    }

    private static ClusterConfigError.ValidationFailed buildImmutableChangeError(DiffPlan plan) {
        // #578 review Issue 2: DiffPlan.immutable() is always populated with the ImmutableFieldChange
        // variant (ClusterBootstrapConfigDiff is its only producer) — field() names the config key
        // ("cluster.name"), description() is a full sentence. Passing description() here made the
        // resulting message read "Field 'cluster.name is immutable and cannot be changed' is immutable
        // after bootstrap." The description() fallback below is defensive only; it's unreachable today.
        var errors = plan.immutable()
                         .stream()
                         .map(a -> (ClusterConfigError) new ClusterConfigError.ImmutableFieldChange(a instanceof DiffAction.ImmutableFieldChange(var field)
                                                                                                    ? field
                                                                                                    : a.description()))
                         .toList();

        return new ClusterConfigError.ValidationFailed(errors);
    }

    private static Result<ClusterBootstrapConfig> parseAndValidateConfig(String tomlContent) {
        return ClusterBootstrapConfigParser.parseSubmitted(tomlContent).flatMap(ClusterBootstrapConfigValidator::validate);
    }

    private static Promise<Object> checkVersionAsync(long storedVersion, long expectedVersion) {
        if (expectedVersion != 0 && storedVersion != expectedVersion) {
            return new ClusterConfigError.VersionConflict(expectedVersion, storedVersion).promise();
        }

        return Promise.unitPromise().map(u -> (Object) u);
    }

    private static ClusterConfigValue intendedConfig(ClusterBootstrapConfig desired,
                                                     String tomlContent,
                                                     long newVersion) {
        var cluster = desired.cluster();
        var coreCount = desired.derivedCoreCount();
        var coreMin = desired.coreTopology().min().or(coreCount);
        var coreMax = desired.coreTopology().max().or(coreCount);
        var sourceType = desired.sources().values().stream().map(s -> s.type()
                                                                       .value()).findFirst().orElse("unknown");
        // KV boundary: `ClusterConfigValue` keeps a `String` cluster name (the `aether/slice` module
        // deliberately does not depend on this layer), so the parsed name is rendered here.
        var configValue = new ClusterConfigValue(Option.some(tomlContent),
                                                 cluster.name().value(),
                                                 cluster.version(),
                                                 topologyOf(desired),
                                                 coreMin,
                                                 coreMax,
                                                 sourceType,
                                                 newVersion,
                                                 System.currentTimeMillis());

        return configValue;
    }

    /// The only place an apply stores, the first store of an empty cluster included. All of them go through the confirmed
    /// fenced write: the RFC-0018 successor fence rejects a stale put SILENTLY, so a bare `Put` would answer the operator
    /// with a version for a write that never landed.
    private Promise<Object> executePlan(ApplyPlan plan) {
        return switch (plan) {
            case ApplyPlan.Unchanged unchanged -> Promise.success(unchangedResponse(unchanged.stored()));
            case ApplyPlan.Store store -> storePlanned(store);
        };
    }

    private Promise<Object> storePlanned(ApplyPlan.Store plan) {
        var intended = plan.intended();

        return storeFencedConfig(plan.fence(), intended).map(fresh -> new ApplyConfigResponse(fresh.configVersion(),
                                                                                              intended.clusterName(),
                                                                                              plan.coreCount(),
                                                                                              intended.updatedAt(),
                                                                                              ApplyOutcome.STORED));
    }

    private static Promise<Object> describePlan(ApplyPlan plan) {
        return switch (plan) {
            case ApplyPlan.Unchanged unchanged -> Promise.success(unchangedResponse(unchanged.stored()));
            case ApplyPlan.Store store -> describeStore(store).async();
        };
    }

    /// [ClusterReplication#admissible] is the refusal [#storeFencedConfig] would give, so a preview gives it too.
    private static Result<Object> describeStore(ApplyPlan.Store plan) {
        return ClusterReplication.admissible(plan.intended()).map(intended -> new DryRunResponse(intended.clusterName(),
                                                                                                 plan.fromVersion(),
                                                                                                 intended.configVersion(),
                                                                                                 plan.plannedChanges(),
                                                                                                 plan.plannedChanges()
                                                                                                     .size(),
                                                                                                 0,
                                                                                                 ApplyOutcome.WOULD_STORE));
    }

    private static Object unchangedResponse(ClusterConfigValue stored) {
        return new DryRunResponse(stored.clusterName(),
                                  stored.configVersion(),
                                  stored.configVersion(),
                                  List.of(),
                                  0,
                                  0,
                                  ApplyOutcome.UNCHANGED);
    }

    private static String formatAction(DiffAction action) {
        return action.symbol() + " " + action.description();
    }

    /// #335: this used to route through [#lookupClusterConfig], which folds absence into the bare,
    /// statusless [#ConfigNotFoundError] the read routes use — an operator saw a 500 that read like
    /// server failure. A `ScaleRequest` carries only source/role/count/expectedVersion, never enough
    /// to synthesize a fresh `ClusterConfigValue`: version, deployment type, the full topology and
    /// core bounds have no source but the operator (the #290 bootstrap path derives all of those from
    /// a full TOML document). Cluster name is the one exception — every running node already knows it
    /// (`AetherNodeConfig.clusterName()`, stamped from `AETHER_CLUSTER_NAME` at boot) — but that value
    /// isn't reachable here: `ManageableNode` exposes no accessor for it. Either way there is no honest
    /// way to bootstrap a config from this route today. This branches on [#storedClusterConfig]
    /// directly so the no-config case gets a typed refusal naming the real recovery, not a guess and
    /// not a 500.
    Promise<ScaleClusterResponse> handleScale(ScaleRequest request) {
        return storedClusterConfig().fold(() -> noConfigForScale(request), stored -> applyScale(stored, request));
    }

    private static Promise<ScaleClusterResponse> noConfigForScale(ScaleRequest request) {
        var role = effectiveRole(request.role().flatMap(ClusterConfigRoutes::nonBlank));
        var source = request.source().flatMap(ClusterConfigRoutes::nonBlank).or("");

        return new ClusterConfigError.NoConfigToScale(source, role, request.count()).promise();
    }

    /// `source` and `role` are optional, and an operator who did not name a source may also send `""`. Absent
    /// and blank mean the same thing to this route — "I did not say" — and deciding that once, here, keeps the
    /// judgement in one place.
    /// A stored text that cannot be read refuses every scale with its parse error (#4398): whether communities own the capacity is not known.
    private Promise<ScaleClusterResponse> applyScale(ClusterConfigValue stored, ScaleRequest request) {
        return StoredClusterConfig.storedClusterConfig(stored.tomlContent()).fold(() -> scaleDeclared(stored,
                                                                                                      false,
                                                                                                      request),
                                                                                  config -> scaleDeclared(stored,
                                                                                                          !config.communities()
                                                                                                                 .isEmpty(),
                                                                                                          request),
                                                                                  Cause::promise);
    }

    private Promise<ScaleClusterResponse> scaleDeclared(ClusterConfigValue stored,
                                                        boolean explicitCommunities,
                                                        ScaleRequest request) {
        var role = effectiveRole(request.role().flatMap(ClusterConfigRoutes::nonBlank));
        var source = request.source().flatMap(ClusterConfigRoutes::nonBlank);

        if (explicitCommunities && role.equals(org.pragmatica.aether.config.cluster.NodeRole.WORKER.value())) {
            return new ClusterConfigError.ParseFailed("Explicit communities own worker capacity; change community.target_size").promise();
        }

        return checkVersionAsync(stored.configVersion(),
                                 request.expectedVersion()).flatMap(_ -> Promise.resolved(resolveScaleTarget(stored,
                                                                                                             source,
                                                                                                             role)))
                                .flatMap(resolved -> Promise.resolved(validateScale(stored,
                                                                                    resolved,
                                                                                    role,
                                                                                    request.count())))
                                .flatMap(resolved -> Promise.resolved(fenceScaleWrite(stored,
                                                                                      resolved,
                                                                                      request.expectedVersion())))
                                .flatMap(resolved -> executeScale(stored,
                                                                  resolved,
                                                                  role,
                                                                  request.count()));
    }

    /// #1086: the #289 fence on the scale path. [#checkVersionAsync] treats `expectedVersion=0` as the
    /// fresh-cluster bypass, so a scale body carrying an explicit `expectedVersion:0` rewrote a populated
    /// config's desired count with no fence at all. (An omitted or `null` field never reaches here: the
    /// record field is a primitive `long`, the wired codec refuses it at decode time and
    /// `RequestContext.jsonBody` answers 400.) Every stored config a scale can reach is
    /// populated (`INITIAL_CONFIG_VERSION`, and the bootstrap seed is stamped 1), so 0 here is never a
    /// first write — it is a mismatch, refused like any other. Placed where #289 placed it on
    /// apply-config: at the write, after the validator, so a request the validator refuses anyway still
    /// answers with the validator's own cause.
    private static Result<String> fenceScaleWrite(ClusterConfigValue stored, String source, long expectedVersion) {
        return isUnfencedOverwrite(stored.configVersion(), expectedVersion)
               ? new ClusterConfigError.UnfencedOverwrite(stored.configVersion()).result()
               : Result.success(source);
    }

    static Option<String> nonBlank(String value) {
        return Option.option(value).filter(candidate -> !candidate.isBlank());
    }

    static String effectiveRole(Option<String> role) {
        return role.or(TopologyEntry.CORE_ROLE);
    }

    /// Resolve which source absorbs the scale, refusing rather than guessing.
    ///
    /// An absent source is inferred only when exactly one source declares the role. A named source
    /// must already be declared: appending an undeclared (source, role) would turn a typo into a
    /// provisioning target.
    static Result<String> resolveScaleTarget(ClusterConfigValue stored, Option<String> source, String role) {
        return source.fold(() -> inferScaleTarget(stored, role), named -> declaredTargetOrRefusal(stored, named, role));
    }

    private static Result<String> declaredTargetOrRefusal(ClusterConfigValue stored, String source, String role) {
        return stored.declares(source, role)
               ? Result.success(source)
               : new ClusterConfigError.UnknownScaleTarget(source, role, declaredTargets(stored)).result();
    }

    private static Result<String> inferScaleTarget(ClusterConfigValue stored, String role) {
        var candidates = stored.sourcesWithRole(role);

        if (candidates.size() > 1) {
            return new ClusterConfigError.AmbiguousScaleSource(role, candidates).result();
        }

        return candidates.isEmpty()
               ? new ClusterConfigError.UnknownScaleTarget("", role, declaredTargets(stored)).result()
               : Result.success(candidates.getFirst());
    }

    private static List<String> declaredTargets(ClusterConfigValue stored) {
        return stored.desiredTopology()
                     .stream()
                     .map(entry -> entry.sourceName() + "/" + entry.role())
                     .toList();
    }

    private Promise<ScaleClusterResponse> executeScale(ClusterConfigValue stored,
                                                       String source,
                                                       String role,
                                                       int count) {
        var previousCount = stored.desiredCountFor(source, role);
        var scaled = stored.withDesiredCount(source, role, count);

        return storeFencedConfig(WriteFence.writeFence(Option.some(stored)),
                                 scaled).map(fresh -> new ScaleClusterResponse(true,
                                                                               source,
                                                                               role,
                                                                               previousCount,
                                                                               count,
                                                                               fresh.configVersion()));
    }

    /// Quorum arithmetic constrains CORE nodes only — it is what keeps a majority reachable. Worker
    /// and spot counts carry no such constraint, so applying `coreMin`/`coreMax` to them would
    /// refuse legitimate scales.
    ///
    /// For cores the check runs against the resulting CLUSTER-WIDE total, not the per-source count.
    /// Scaling one core source to 1 is valid when another source carries 2; checking the per-source
    /// number would reject that, and checking the old stored scalar would miss the other source
    /// entirely.
    static Result<String> validateScale(ClusterConfigValue stored, String source, String role, int count) {
        if (!TopologyEntry.CORE_ROLE.equalsIgnoreCase(role)) {
            // Zero is legitimate for worker/spot tiers — "drain all workers" is a real operation and
            // the RFC-0017 teardown path scales to zero before sweeping. Only negatives are nonsense.
            return count < 0
                   ? new ClusterConfigError.InvalidCoreCount(count).result()
                   : Result.success(source);
        }

        var clusterTotal = stored.coreCount() - stored.desiredCountFor(source, TopologyEntry.CORE_ROLE) + count;

        if (clusterTotal < 3) {
            return new ClusterConfigError.QuorumSafetyViolation(clusterTotal, 3).result();
        }

        if (clusterTotal % 2 == 0) {
            return new ClusterConfigError.InvalidCoreCount(clusterTotal).result();
        }

        if (clusterTotal < stored.coreMin()) {
            return new ClusterConfigError.QuorumSafetyViolation(clusterTotal, stored.coreMin()).result();
        }

        if (clusterTotal > stored.coreMax()) {
            return new ClusterConfigError.InvalidCoreMax(stored.coreMax(), clusterTotal).result();
        }

        return Result.success(source);
    }

    /// #837: this used to route unconditionally through [#lookupClusterConfig], which folds
    /// absence into the bare, statusless [#ConfigNotFoundError] the other read routes use — an
    /// operator saw a 500 that read like server failure right after a volume wipe. Same shape as
    /// #335's [#handleScale] fix: branch on [#storedClusterConfig] directly so absence gets a
    /// typed 409 naming the real recovery (`aether cluster bootstrap`), not a guess and not a 500.
    // Package-private (matching the #335/#835 handleScale precedent) so
    // ClusterConfigRoutesNoConfigTest can drive the real route handler directly.
    Promise<UpgradeResponse> handleUpgrade(UpgradeRequest request) {
        if (!ClusterUpgradeToml.isUpgradeVersion(request.targetVersion())) {
            return new ClusterConfigError.InvalidUpgradeVersion(request.targetVersion()).promise();
        }

        return storedClusterConfig().fold(() -> noConfigForUpgrade(request), stored -> initiateUpgrade(stored, request));
    }

    private static Promise<UpgradeResponse> noConfigForUpgrade(UpgradeRequest request) {
        return new ClusterConfigError.NoConfigToUpgrade(request.targetVersion()).promise();
    }

    private Promise<UpgradeResponse> initiateUpgrade(ClusterConfigValue stored, UpgradeRequest request) {
        var currentVersion = stored.version();
        var targetVersion = request.targetVersion();
        var runs = nodeSupplier.get().upgradeRunService();

        if (currentVersion.equals(targetVersion)) {
            // A re-issued upgrade: the version is already stored, so the only thing left to do is the run, if one is still owed.
            return runs.start(targetVersion)
                       .replaceResult(started -> reissued(runs, targetVersion, started));
        }

        if (runs.status().filter(UpgradeRunValue::live).isPresent()) {
            return ManagementServerError.Conflict.literal("An upgrade run to " + runs.status()
                                                                                     .unwrap()
                                                                                     .targetVersion()
                                                         + " is still live; pause/resume/abort it (GET /api/v1/upgrade/status), or wait for it to end").promise();
        }

        return checkVersionAsync(stored.configVersion(),
                                 request.expectedVersion()).flatMap(_ -> Promise.resolved(fenceUpgradeWrite(stored,
                                                                                                            request.expectedVersion())))
                                .flatMap(_ -> upgradedToml(stored, targetVersion).async())
                                .flatMap(toml -> {
                                             log.info("Cluster upgrade initiated: {} -> {}",
                                                      currentVersion,
                                                      targetVersion);

                                             return storeUpgradedVersion(stored, toml, targetVersion).flatMap(_ -> startRun(runs,
                                                                                                                            targetVersion))
                                                                        .map(_ -> new UpgradeResponse("INITIATED",
                                                                                                      currentVersion,
                                                                                                      targetVersion));
                                         });
    }

    private static Result<UpgradeResponse> reissued(UpgradeRunService runs,
                                                    String version,
                                                    Result<UpgradeRunValue> started) {
        return started.fold(refusal -> refusedReissue(runs, version, refusal),
                            _ -> Result.success(new UpgradeResponse("INITIATED", version, version)));
    }

    /// A live run towards this version is the one the request asks for, so the request attaches to it: "already at version" would report a
    /// cluster still being replaced as done (#3454). With every node on the version, or no run service on this node, there is nothing to
    /// start. Any other refusal (a live run towards another version, not the leader, a concurrent change) is a real answer and is surfaced.
    private static Result<UpgradeResponse> refusedReissue(UpgradeRunService runs, String version, Cause refusal) {
        return switch (refusal) {
            case UpgradeRunService.Refusal.AlreadyRunning live when live.targetVersion().equals(version) -> Result.success(new UpgradeResponse(attachedStatus(runs),
                                                                                                                                               version,
                                                                                                                                               version));
            case UpgradeRunService.Refusal.NothingToReplace _, UpgradeRunService.Refusal.Unavailable _ -> new UpgradeError.AlreadyAtVersion(version).result();
            default -> refusal.result();
        };
    }

    /// Attaching never resumes a paused run, so the answer says that it is paused.
    private static String attachedStatus(UpgradeRunService runs) {
        return runs.status()
                   .filter(run -> run.state() == UpgradeRunState.PAUSED)
                   .fold(() -> "ATTACHED",
                         _ -> "ATTACHED_PAUSED");
    }

    /// #1543 F: the version is stored, so the rolling replacement of the running nodes follows. Nothing to replace (every node already
    /// reports it) and a node without the service leave the stored version as the whole effect, as before; any other refusal is surfaced.
    private static Promise<Unit> startRun(UpgradeRunService runs, String targetVersion) {
        return runs.start(targetVersion)
                   .map(_ -> Option.<Cause> none())
                   .recover(Option::some)
                   .flatMap(failure -> failure.filter(cause -> !(cause instanceof UpgradeRunService.Refusal.NothingToReplace || cause instanceof UpgradeRunService.Refusal.Unavailable))
                                              .fold(Promise::unitPromise,
                                                    cause -> cause.<Unit> promise()));
    }

    /// #1424: the client-side fence on the upgrade path, the third mutating cluster-config route to carry it
    /// (apply-config #289, scale #1086). Without it two operators issuing different `targetVersion`s, or an
    /// upgrade landing beside a scale or apply, resolved as last intent wins: the store-level successor CAS
    /// closes the lost UPDATE, but nothing let an operator say "upgrade only if the config is still at version
    /// N". [#checkVersionAsync] refuses a stale non-zero version; this refuses the `expectedVersion=0` wildcard
    /// it would otherwise honour, exactly as [#fenceScaleWrite] does, because every stored config an upgrade can
    /// reach is populated (`INITIAL_CONFIG_VERSION`; the bootstrap seed is stamped 1). Placed after the
    /// already-at-version check, so a no-op upgrade keeps its own answer.
    private static Result<Unit> fenceUpgradeWrite(ClusterConfigValue stored, long expectedVersion) {
        return isUnfencedOverwrite(stored.configVersion(), expectedVersion)
               ? new ClusterConfigError.UnfencedOverwrite(stored.configVersion()).result()
               : Result.unitResult();
    }

    /// Commit the complete desired config with its expected version and current leader in one
    /// transaction; correlate the result even when consensus merges this request with another batch.
    /// #1564 (B1): every config this route commits — apply, scale, version upgrade — is refused, typed, unless the
    /// `system:cluster-events` factors it implies resolve ([ClusterReplication#admissible]).
    private Promise<ClusterConfigValue> storeFencedConfig(WriteFence fence, ClusterConfigValue intended) {
        return ClusterReplication.admissible(intended)
                                 .async()
                                 .flatMap(this::afterCommitHook)
                                 .flatMap(admitted -> commitFencedConfig(fence, admitted));
    }

    /// S9: the test seam, run after the caller read what the write is fenced on and before the transaction is submitted.
    private Promise<ClusterConfigValue> afterCommitHook(ClusterConfigValue admitted) {
        return commitHook.beforeFencedWrite()
                         .map(_ -> admitted);
    }

    /// M7: the mutation's `expected` is the value the caller fenced on, never a re-read taken here. A re-read at this point
    /// would adopt whatever a competing write committed between the caller's check and this submit, and the CAS would pass
    /// against a value the request was never checked against.
    private Promise<ClusterConfigValue> commitFencedConfig(WriteFence fence, ClusterConfigValue intended) {
        var node = nodeSupplier.get();
        var committedLeader = node.kvStore()
                                  .getTyped(org.pragmatica.cluster.state.kvstore.LeaderKey.INSTANCE,
                                            org.pragmatica.cluster.state.kvstore.LeaderValue.class);
        // No committed leader is an election in progress, which is transient (503, as the forward layer answers it).
        // A committed leader that is not this node is a state this node refuses (409): retry against the leader.
        if (committedLeader.isEmpty()) {
            return ManagementServerError.ServiceUnavailable.literal("No core leader is committed yet; an election is in progress. Retry shortly.").<ClusterConfigValue> promise();
        }

        return committedLeader.filter(leader -> node.isLeader() && leader.leader()
                                                                         .equals(node.self()))
                              .fold(() -> ManagementServerError.Conflict.literal("Current core leader required for config update").<ClusterConfigValue> promise(),
                                    leader -> submitFenced(node, leader, fence, intended));
    }

    private Promise<ClusterConfigValue> submitFenced(ManageableNode node,
                                                     org.pragmatica.cluster.state.kvstore.LeaderValue leader,
                                                     WriteFence fence,
                                                     ClusterConfigValue intended) {
        var id = java.util.UUID.randomUUID().toString();
        var mutation = new KVCommand.Mutation<AetherKey, AetherValue>(ClusterConfigKey.CURRENT,
                                                                      fence.expected().map(value -> value),
                                                                      Option.some(intended));

        return retirementGuards(fence.expected(),
                                intended).map(guards -> withAutoHealWitness(guards, fence))
                               .async()
                               .flatMap(guards -> node.<Object> apply(List.of(new KVCommand.LeaderTransaction<AetherKey, AetherValue>(ClusterConfigKey.CURRENT,
                                                                                                                                      id,
                                                                                                                                      leader,
                                                                                                                                      guards,
                                                                                                                                      List.of(mutation)))))
                               .flatMap(results -> settle(fence, intended, id, results));
    }

    /// S8: the auto-heal value the route check decided on is part of the read set, `none` included, so the first write of
    /// the key fails the transaction as surely as a flip does. Whole-value witness, as in `RollbackManager`.
    private static List<KVCommand.ReadWitness<AetherKey>> withAutoHealWitness(List<KVCommand.ReadWitness<AetherKey>> guards,
                                                                              WriteFence fence) {
        return Stream.concat(guards.stream(),
                             fence.autoHeal().map(AutoHealObservation::witness).stream())
                     .toList();
    }

    private Promise<ClusterConfigValue> settle(WriteFence fence,
                                               ClusterConfigValue intended,
                                               String transactionId,
                                               List<Object> results) {
        var accepted = results.stream()
                              .filter(KVCommand.TransactionResult.class::isInstance)
                              .map(KVCommand.TransactionResult.class::cast)
                              .anyMatch(result -> result.transactionId()
                                                        .equals(transactionId) && result.accepted());

        return accepted
               ? Promise.success(intended)
               : refusalAfter(fence, intended).promise();
    }

    /// S1: a refused transaction is told apart by re-reading what it was fenced on. The config moving, the auto-heal value
    /// moving, or neither (a retirement guard changed), each one typed so a client does not treat every refusal as a version
    /// conflict.
    private Cause refusalAfter(WriteFence fence, ClusterConfigValue intended) {
        var now = storedClusterConfig();

        if (!now.equals(fence.expected())) {
            return new ClusterConfigError.VersionConflict(fence.expected().map(ClusterConfigValue::configVersion).or(0L),
                                                          now.map(ClusterConfigValue::configVersion).or(0L));
        }

        var nowState = autoHealState();

        return fence.autoHeal()
                    .filter(observation -> !observation.state()
                                                       .equals(nowState))
                    .map(observation -> autoHealChanged(observation, nowState))
                    .or(() -> retirementRefusal(fence, intended));
    }

    private static Cause autoHealChanged(AutoHealObservation observed, Option<AutoHealStateValue> nowState) {
        return new ClusterConfigError.AutoHealChanged(observed.setting(),
                                                      AutoHealObservation.autoHealObservation(nowState).setting());
    }

    /// Neither value moved, so the community retirement guard did. Its own refusal, as before the typed split; when that
    /// check passes again (the guard moved and moved back) the transaction lost an ABA and the honest answer is a conflict.
    private Cause retirementRefusal(WriteFence fence, ClusterConfigValue intended) {
        return retirementGuards(fence.expected(), intended).fold(cause -> cause,
                                                                 _ -> new ClusterConfigError.VersionConflict(fence.expected()
                                                                                                                  .map(ClusterConfigValue::configVersion)
                                                                                                                  .or(0L),
                                                                                                             intended.configVersion()));
    }

    private Option<AutoHealStateValue> autoHealState() {
        return nodeSupplier.get()
                           .kvStore()
                           .getTyped(AetherKey.AutoHealStateKey.SINGLETON, AutoHealStateValue.class);
    }

    /// What an apply decided to do with a document, before anything is stored. Planning makes the refusals an apply makes
    /// from what it can read before committing.
    private sealed interface ApplyPlan {
        record Store(ClusterConfigValue intended,
                     WriteFence fence,
                     int coreCount,
                     long fromVersion,
                     List<String> plannedChanges) implements ApplyPlan {
            static Store store(ClusterConfigValue intended,
                               WriteFence fence,
                               int coreCount,
                               long fromVersion,
                               List<String> plannedChanges) {
                return new Store(intended, fence, coreCount, fromVersion, plannedChanges);
            }
        }

        record Unchanged(ClusterConfigValue stored) implements ApplyPlan {
            static Unchanged unchanged(ClusterConfigValue stored) {
                return new Unchanged(stored);
            }
        }
    }

    /// What a write is fenced on. `expected` is the config the caller read and checked the request against: the CAS value of
    /// the mutation. `autoHeal` is present only when the route check decided on the auto-heal value.
    record WriteFence(Option<ClusterConfigValue> expected, Option<AutoHealObservation> autoHeal) {
        static WriteFence writeFence(Option<ClusterConfigValue> expected) {
            return new WriteFence(expected, Option.none());
        }

        WriteFence witnessing(AutoHealObservation observation) {
            return new WriteFence(expected, Option.some(observation));
        }
    }

    /// The auto-heal value as the route check read it, `none` (key absent) included. A component of its own because a
    /// witness of an absent key is a different fact from no witness at all, and `Option<Option<...>>` says neither.
    record AutoHealObservation(Option<AutoHealStateValue> state) {
        static AutoHealObservation autoHealObservation(Option<AutoHealStateValue> state) {
            return new AutoHealObservation(state);
        }

        KVCommand.ReadWitness<AetherKey> witness() {
            return new KVCommand.ReadWitness<>(AetherKey.AutoHealStateKey.SINGLETON, state.map(value -> (Object) value));
        }

        ClusterConfigError.AutoHealSetting setting() {
            return state.fold(() -> ClusterConfigError.AutoHealSetting.ABSENT,
                              value -> value.enabled()
                                       ? ClusterConfigError.AutoHealSetting.ENABLED
                                       : ClusterConfigError.AutoHealSetting.DISABLED);
        }
    }

    /// S9: the seam between the route check's reads and the fenced write. Production runs [#NONE]; a test injects a
    /// competing write here and so forces the order that makes the fence observable.
    interface ApplyCommitHook {
        ApplyCommitHook NONE = Promise::unitPromise;
        Promise<Unit> beforeFencedWrite();
    }

    /// #1543 part C: the committed TOML's `[cluster] version` is what replacements render (image tag, jar URL),
    /// so the upgrade rewrites it — the TOML stays the single source of truth and a later `apply` of that TOML
    /// cannot revert the upgrade. Refused (409) when a role's runtime profile pins the launch artifact, which
    /// would make the new version a recorded no-op. A seed with no committed TOML has nothing to rewrite and
    /// renders no replacement user data, so only the stored version moves, as before.
    private static Result<Option<String>> upgradedToml(ClusterConfigValue stored, String targetVersion) {
        return stored.tomlContent()
                     .fold(() -> Result.success(Option.<String> none()),
                           toml -> upgradeToml(toml, targetVersion));
    }

    private static Result<Option<String>> upgradeToml(String toml, String targetVersion) {
        return StoredClusterConfig.storedClusterConfig(Option.some(toml)).fold(() -> Result.success(Option.none()),
                                                                               config -> pinnedRefusal(config,
                                                                                                       targetVersion).flatMap(_ -> ClusterUpgradeToml.withVersion(toml,
                                                                                                                                                                  targetVersion))
                                                                                                      .map(Option::some),
                                                                               Cause::result);
    }

    private static Result<Unit> pinnedRefusal(ClusterBootstrapConfig config, String targetVersion) {
        return dockerImageRefusal(config, targetVersion).flatMap(_ -> literalPinRefusal(config, targetVersion));
    }

    private static Result<Unit> dockerImageRefusal(ClusterBootstrapConfig config, String targetVersion) {
        var unversioned = ClusterUpgradeToml.dockerSourcesWithoutVersionedImage(config);

        return unversioned.isEmpty()
               ? Result.unitResult()
               : new ClusterConfigError.UpgradeDockerImageUnversioned(targetVersion, unversioned).result();
    }

    private static Result<Unit> literalPinRefusal(ClusterBootstrapConfig config, String targetVersion) {
        var pinned = ClusterUpgradeToml.pinnedRuntimeProfiles(config);

        return pinned.isEmpty()
               ? Result.unitResult()
               : new ClusterConfigError.UpgradeVersionPinned(targetVersion, pinned).result();
    }

    private Promise<Object> storeUpgradedVersion(ClusterConfigValue stored, Option<String> toml, String targetVersion) {
        var configValue = new ClusterConfigValue(toml.isPresent()
                                                 ? toml
                                                 : stored.tomlContent(),
                                                 stored.clusterName(),
                                                 targetVersion,
                                                 stored.desiredTopology(),
                                                 stored.coreMin(),
                                                 stored.coreMax(),
                                                 stored.deploymentType(),
                                                 stored.configVersion() + 1,
                                                 System.currentTimeMillis());

        return storeFencedConfig(WriteFence.writeFence(Option.some(stored)),
                                 configValue).map(fresh -> (Object) fresh);
    }

    sealed interface UpgradeError extends Cause {
        record AlreadyAtVersion(String version) implements UpgradeError {
            @Override
            public String message() {
                return "Cluster is already at version " + version;
            }
        }
    }

    private Promise<ClusterConfigValue> lookupClusterConfig() {
        return storedClusterConfig().async(ConfigNotFoundError.NOT_FOUND);
    }

    /// Committed cluster config as an OPTION — absence is a state, not a failure.
    ///
    /// [#lookupClusterConfig] keeps the promise-shaped view for the read routes, which genuinely
    /// want "no config" to be an error response. [#routeApply] needs the distinction preserved, and
    /// so does [#handleScale] (#335) — a scale request answers absence with its own typed refusal,
    /// not the read routes' bare not-found.
    private Option<ClusterConfigValue> storedClusterConfig() {
        return nodeSupplier.get()
                           .kvStore()
                           .get(ClusterConfigKey.CURRENT)
                           .flatMap(ClusterConfigRoutes::narrowToConfig);
    }

    private static Option<ClusterConfigValue> narrowToConfig(AetherValue value) {
        return value instanceof ClusterConfigValue config
               ? Option.some(config)
               : Option.empty();
    }

    /// #837: statusless before this fix — `HttpStatusAware` was missing, so
    /// `ProblemResponses.resolveStatus` fell through to its 500 default for every reader of
    /// [#lookupClusterConfig] (`GET /api/v1/cluster/config`, `GET /api/v1/cluster/status`) after a
    /// volume wipe left no stored config. Absence of a resource on a GET is 404, not server
    /// failure — [#handleScale] and [#handleUpgrade] bypass this enum entirely (they need a
    /// different status and a recovery-command message), but the two plain reads share this one
    /// typed cause.
    private enum ConfigNotFoundError implements Cause, HttpStatusAware {
        NOT_FOUND("No cluster configuration stored");
        private final String message;
        ConfigNotFoundError(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.NOT_FOUND;
        }
    }
}
