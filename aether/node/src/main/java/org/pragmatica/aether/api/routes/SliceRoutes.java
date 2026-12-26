// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.util.stream.Collectors;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentApplyValue;
import org.pragmatica.aether.slice.kvstore.OpenApply;
import org.pragmatica.aether.slice.kvstore.CommittedReads;
import org.pragmatica.aether.deployment.cluster.AbortResult;
import org.pragmatica.aether.api.ManagementApiResponses.BlueprintAbortResponse;
import org.pragmatica.aether.api.ManagementServerError;
import org.pragmatica.aether.api.OperationalEvent;
import org.pragmatica.aether.api.RequestOrigin;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.deployment.cluster.PublishedBlueprint;
import org.pragmatica.aether.http.security.AuditLog;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.slice.SliceState;
import org.pragmatica.aether.slice.blueprint.Blueprint;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.BlueprintParser;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.blueprint.SliceSpec;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence.SliceTargetFenceError;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence.TargetWrite;
import org.pragmatica.aether.slice.topology.SliceTopology;
import org.pragmatica.aether.slice.topology.TopologyGraph;
import org.pragmatica.aether.slice.topology.TopologyParser;
import org.pragmatica.cluster.state.kvstore.KVCommand.LeaderTransaction;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.config.LayeredConfigProvider;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.http.HttpError;
import org.pragmatica.http.routing.QueryParameter;
import org.pragmatica.http.routing.Route;
import org.pragmatica.http.routing.RouteSource;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.utils.Causes.cause;
import static org.pragmatica.http.routing.PathParameter.aString;
import static org.pragmatica.aether.api.ManagementApiResponses.*;


public final class SliceRoutes implements RouteSource {
    private static final Logger log = LoggerFactory.getLogger(SliceRoutes.class);
    private static final Cause MISSING_ARTIFACT = new ManagementServerError.MissingField("artifact");
    private static final Cause MISSING_INSTANCES = new ManagementServerError.MissingField("instances");
    private static final Cause BLUEPRINT_NOT_FOUND = ManagementServerError.NotFound.literal("Blueprint not found");

    private static final Cause MISSING_ATTEMPT = ManagementServerError.InvalidRequest.literal("attempt is required");

    private static final Cause SLICE_NOT_LOADED = ManagementServerError.NotFound.literal("Slice not loaded or no per-slice config available");

    private static final Cause NOT_IN_BLUEPRINT = ManagementServerError.Conflict.literal("Slice is not part of any active blueprint. Deploy via blueprint.");

    private final Supplier<ManageableNode> nodeSupplier;

    private SliceRoutes(Supplier<ManageableNode> nodeSupplier) {
        this.nodeSupplier = nodeSupplier;
    }

    public static SliceRoutes sliceRoutes(Supplier<ManageableNode> nodeSupplier) {
        return new SliceRoutes(nodeSupplier);
    }

    record ScaleRequest(String artifact, Integer instances, String placement) {}

    /// `force` (#834): accept a publish that re-applies schema versions an operator undid or baselined; absent means false.
    record BlueprintDeployRequest(String artifact, Option<Boolean> force) {}

    record BlueprintAbortRequest(Option<String> attempt) {
        static BlueprintAbortRequest blueprintAbortRequest(Option<String> attempt) {
            return new BlueprintAbortRequest(attempt);
        }
    }

    @Override
    public Stream<Route<?>> routes() {
        return Stream.of(ManagementRoutes.<ClusterSlicesResponse> route(ManagementRoute.SLICES_LIST)
                                         .withQuery(QueryParameter.aString("state"))
                                         .toValue(this::buildClusterSlicesResponse)
                                         .asJson(),
                         ManagementRoutes.<SlicesResponse> route(ManagementRoute.NODE_SLICES).toJson(this::buildNodeSlicesResponse),
                         ManagementRoutes.<SlicesResponse> route(ManagementRoute.NODE_SLICES_GET)
                                         .withPath(aString())
                                         .to(__ -> org.pragmatica.lang.Promise.success(buildNodeSlicesResponse()))
                                         .asJson(),
                         ManagementRoutes.<SlicesStatusResponse> route(ManagementRoute.SLICES_STATUS).toJson(this::buildSlicesStatusResponse),
                         ManagementRoutes.<RoutesResponse> route(ManagementRoute.NODE_ROUTES).toJson(this::buildRoutesResponse),
                         ManagementRoutes.<RoutesResponse> route(ManagementRoute.NODE_ROUTES_GET)
                                         .withPath(aString())
                                         .to(__ -> org.pragmatica.lang.Promise.success(buildRoutesResponse()))
                                         .asJson(),
                         ManagementRoutes.<RoutesResponse> route(ManagementRoute.ROUTES_LIST).toJson(this::buildRoutesResponse),
                         ManagementRoutes.<ScaleResponse> route(ManagementRoute.SLICE_SCALE)
                                         .withBody(ScaleRequest.class)
                                         .toJson(this::handleScale),
                         ManagementRoutes.<BlueprintResponse> route(ManagementRoute.BLUEPRINT_PUBLISH_BODY)
                                         .to(ctx -> handleBlueprint(ctx.bodyAsString()))
                                         .asJson(),
                         ManagementRoutes.<BlueprintListResponse> route(ManagementRoute.BLUEPRINT_LIST).toJson(this::buildBlueprintListResponse),
                         ManagementRoutes.<BlueprintDetailResponse> route(ManagementRoute.BLUEPRINT_GET)
                                         .withPath(aString())
                                         .to(this::handleGetBlueprint)
                                         .asJson(),
                         ManagementRoutes.<BlueprintStatusResponse> route(ManagementRoute.BLUEPRINT_STATUS)
                                         .withPath(aString())
                                         .to(this::handleGetBlueprintStatus)
                                         .asJson(),
                         ManagementRoutes.<BlueprintDeleteResponse> route(ManagementRoute.BLUEPRINT_DELETE)
                                         .withPath(aString())
                                         .to(this::handleDeleteBlueprint)
                                         .asJson(),
                         ManagementRoutes.<BlueprintAbortResponse> route(ManagementRoute.BLUEPRINT_ABORT)
                                         .withPath(aString())
                                         .withBody(BlueprintAbortRequest.class)
                                         .toJson(this::handleAbortBlueprint),
                         ManagementRoutes.<BlueprintResponse> route(ManagementRoute.BLUEPRINT_DEPLOY)
                                         .withBody(BlueprintDeployRequest.class)
                                         .toJson(this::handleBlueprintDeploy),
                         ManagementRoutes.<BlueprintResponse> route(ManagementRoute.BLUEPRINT_PUBLISH_ARTIFACT)
                                         .withBody(BlueprintDeployRequest.class)
                                         .toJson(this::handleBlueprintPublish),
                         ManagementRoutes.<BlueprintValidationResponse> route(ManagementRoute.BLUEPRINT_VALIDATE)
                                         .to(ctx -> handleValidateBlueprint(ctx.bodyAsString()))
                                         .asJson(),
                         ManagementRoutes.<TopologyResponse> route(ManagementRoute.SLICE_TOPOLOGY).toJson(this::buildTopologyResponse),
                         ManagementRoutes.<SliceConfigResponse> route(ManagementRoute.SLICE_CONFIG)
                                         .withPath(aString())
                                         .to(this::handleSliceConfig)
                                         .asJson());
    }

    private record ScaleParams(String artifact, int instances, Option<String> placement) {}

    private Result<ScaleParams> validateScaleRequest(ScaleRequest request) {
        // Sequential, not Result.all: a composite of two refusals is not HttpStatusAware, so the 400 would be lost
        // and a request missing both fields would answer 500 (#954).
        return Option.option(request.artifact())
                     .toResult(MISSING_ARTIFACT)
                     .flatMap(art -> Option.option(request.instances())
                                           .toResult(MISSING_INSTANCES)
                                           .map(inst -> new ScaleParams(art,
                                                                        inst,
                                                                        Option.option(request.placement()))));
    }

    private record ValidatedScale(ScaleParams params, Artifact artifact) {}

    private Promise<ScaleResponse> handleScale(ScaleRequest request) {
        var origin = RequestOrigin.current();

        return validateScaleRequest(request).async()
                                   .flatMap(this::resolveScaleArtifact)
                                   .flatMap(this::guardScaleConstraints)
                                   .flatMap(this::executeScale)
                                   .onSuccess(response -> emitSliceScaled(response, origin))
                                   .onFailure(cause -> log.warn("Scale operation failed: {}",
                                                                cause.message()));
    }

    /// The committed write is the slice's target: instance count and placement.
    @Contract
    private void emitSliceScaled(ScaleResponse response, RequestOrigin origin) {
        nodeSupplier.get()
                    .route(OperationalEvent.ConfigChanged.configChanged(response.artifact(),
                                                                        "slice-target",
                                                                        "scale to " + response.instances(),
                                                                        origin));
    }

    private Promise<ValidatedScale> resolveScaleArtifact(ScaleParams params) {
        return Artifact.artifact(params.artifact())
                       .mapError(cause -> new ManagementServerError.InvalidRequest(cause))
                       .async()
                       .map(artifact -> new ValidatedScale(params, artifact));
    }

    /// The floor comes first: a count below it is a malformed request whatever the slice's state, so it is
    /// refused before any cluster lookup.
    private Promise<ValidatedScale> guardScaleConstraints(ValidatedScale vs) {
        return guardInstanceFloor(vs.params().instances()).async()
                                 .flatMap(_ -> guardBlueprintMembership(vs.artifact()))
                                 .map(_ -> vs);
    }

    /// #1495 (owner ruling): no slice is scaled below [SliceSpec#MIN_INSTANCES] at runtime either.
    private static Result<Unit> guardInstanceFloor(int requestedInstances) {
        return requestedInstances < SliceSpec.MIN_INSTANCES
               ? ScaleRouteError.InstancesBelowFloor.FACTORY.apply(requestedInstances).result()
               : Result.unitResult();
    }

    private Promise<ScaleResponse> executeScale(ValidatedScale vs) {
        return applyDeployCommand(vs.artifact(),
                                  vs.params().instances(),
                                  vs.params().placement()).map(_ -> new ScaleResponse("scaled",
                                                                                      vs.artifact().asString(),
                                                                                      vs.params().instances()));
    }

    private Promise<Unit> guardBlueprintMembership(Artifact artifact) {
        return isPartOfActiveBlueprint(artifact)
               ? Promise.unitPromise()
               : NOT_IN_BLUEPRINT.promise();
    }

    private boolean isPartOfActiveBlueprint(Artifact artifact) {
        return nodeSupplier.get()
                           .blueprintService()
                           .list()
                           .stream()
                           .flatMap(blueprint -> blueprint.loadOrder()
                                                          .stream())
                           .anyMatch(slice -> slice.artifact()
                                                   .base()
                                                   .equals(artifact.base()));
    }

    private Promise<BlueprintResponse> handleBlueprint(String body) {
        var origin = RequestOrigin.current();

        return nodeSupplier.get()
                           .blueprintService()
                           .publish(body)
                           .withSuccess(published -> onBlueprintActivated(published, origin))
                           .map(published -> blueprintResponse("applied", published))
                           .onFailure(cause -> log.warn("Blueprint publish failed: {}",
                                                        cause.message()));
    }

    private static final Cause MISSING_ARTIFACT_COORDS = ManagementServerError.InvalidRequest.literal("Missing 'artifact' field");

    /// #759 — "deployed" must mean every declared instance is verified ACTIVE at response time, not
    /// merely that the publish command committed. `deployStatus` reads `deploymentMap()` to name three
    /// honest outcomes: `degraded` for an already-FAILED instance (reachable for BEST_EFFORT deploys
    /// and for redeploys onto an artifact with a lingering failure — under the default ALL_OR_NOTHING
    /// atomicity a fresh deterministic failure usually loses the race to
    /// `ClusterDeploymentState.rollbackBlueprintForArtifact`'s cleanup before this check runs),
    /// `pending` for the common case where nothing has activated yet, and `deployed` only once every
    /// target instance is already observed ACTIVE.
    private Promise<BlueprintResponse> handleBlueprintDeploy(BlueprintDeployRequest request) {
        var origin = RequestOrigin.current();

        return Option.option(request.artifact())
                     .toResult(MISSING_ARTIFACT_COORDS)
                     .async()
                     .flatMap(coords -> nodeSupplier.get()
                                                    .blueprintService()
                                                    .publishFromArtifact(coords,
                                                                         false,
                                                                         request.force().or(false)))
                     .withSuccess(published -> onBlueprintActivated(published, origin))
                     .map(this::deployBlueprintResponse)
                     .onFailure(cause -> log.warn("Blueprint artifact deploy failed: {}",
                                                  cause.message()));
    }

    private Promise<BlueprintResponse> handleBlueprintPublish(BlueprintDeployRequest request) {
        return Option.option(request.artifact())
                     .toResult(MISSING_ARTIFACT_COORDS)
                     .async()
                     .flatMap(coords -> nodeSupplier.get()
                                                    .blueprintService()
                                                    .publishFromArtifact(coords,
                                                                         true,
                                                                         request.force().or(false)))
                     .map(published -> blueprintResponse("published", published))
                     .onSuccess(r -> log.info("Blueprint {} published (register-only — not activated)",
                                              r.blueprint()))
                     .onFailure(cause -> log.warn("Blueprint artifact publish failed: {}",
                                                  cause.message()));
    }

    /// #887 E2: this used to call `updateSecurityOverrides` in-process on `nodeSupplier.get()`, which
    /// installed the blueprint's security overrides on exactly ONE node -- whichever served this
    /// request. `/blueprints*` is a `taskGroup(DEPLOYMENT)` route, so that is a single node whose
    /// ownership migrates, and every other node kept `SecurityOverrides.EMPTY`. A slice hosted
    /// elsewhere then published its route entry built from EMPTY overrides, so the override was
    /// missing from the KV entry too and no node enforced it.
    ///
    /// Overrides are now derived from the replicated blueprint by
    /// [org.pragmatica.aether.http.SecurityOverrideSynchronizer], on every node, including this one.
    /// Deliberately NOT also pushed here: two writers to one `activeOverrides` reference is the shape
    /// that produced the divergence, and the serving node observing the same `AppBlueprintKey`
    /// notification as its peers is what makes enforcement node-independent rather than merely
    /// node-independent-elsewhere.
    private void onBlueprintActivated(PublishedBlueprint published, RequestOrigin origin) {
        auditAndEmitBlueprintDeployed(published.blueprint().id().asString(),
                                      published.blueprint().loadOrder().size(),
                                      origin);
    }

    private record InstanceCounts(int target, int active, int failed) {}

    private InstanceCounts instanceCounts(ExpandedBlueprint expanded) {
        var node = nodeSupplier.get();
        var target = expanded.loadOrder().stream().mapToInt(ResolvedSlice::instances).sum();
        var active = expanded.loadOrder()
                             .stream()
                             .mapToInt(slice -> countInstancesInState(node,
                                                                      slice.artifact(),
                                                                      SliceState.ACTIVE))
                             .sum();
        var failed = expanded.loadOrder()
                             .stream()
                             .mapToInt(slice -> countInstancesInState(node,
                                                                      slice.artifact(),
                                                                      SliceState.FAILED))
                             .sum();

        return new InstanceCounts(target, active, failed);
    }

    private BlueprintResponse blueprintResponse(String status, PublishedBlueprint published) {
        var counts = instanceCounts(published.blueprint());
        var id = published.blueprint().id().asString();

        return new BlueprintResponse(status,
                                     id,
                                     counts.target(),
                                     counts.active(),
                                     counts.failed(),
                                     blueprintStatusUrl(id),
                                     rejectedStreamBindings(published),
                                     deployWarnings(published));
    }

    private BlueprintResponse deployBlueprintResponse(PublishedBlueprint published) {
        var counts = instanceCounts(published.blueprint());
        var id = published.blueprint().id().asString();

        return new BlueprintResponse(deployStatus(counts),
                                     id,
                                     counts.target(),
                                     counts.active(),
                                     counts.failed(),
                                     blueprintStatusUrl(id),
                                     rejectedStreamBindings(published),
                                     deployWarnings(published));
    }

    /// #1336: every `[streams.*]` declaration the publish did not bind, by field and rule, so the
    /// operator learns at deploy time which alias will fail and why — not from a later
    /// `UnboundStreamAlias` on the slice.
    private static List<RejectedStreamBinding> rejectedStreamBindings(PublishedBlueprint published) {
        return published.rejectedStreamBindings()
                        .stream()
                        .map(failure -> new RejectedStreamBinding(failure.field(),
                                                                  failure.rule(),
                                                                  failure.clientMessage()))
                        .toList();
    }

    /// #1564: every deploy-time warning, so the operator sees the LOUD replication warnings at deploy time.
    private static List<DeployWarning> deployWarnings(PublishedBlueprint published) {
        return published.warnings()
                        .stream()
                        .map(warning -> new DeployWarning(warning.field(),
                                                          warning.rule(),
                                                          warning.message()))
                        .toList();
    }

    private static String deployStatus(InstanceCounts counts) {
        if (counts.failed() > 0) {
            return "degraded";
        }

        return counts.target() > 0 && counts.active() >= counts.target()
               ? "deployed"
               : "pending";
    }

    /// #759 review — the prefix is derived from the registered [ManagementRoute#BLUEPRINT_STATUS]
    /// route rather than duplicated as a literal, so this URL can never drift from the path the
    /// server actually serves (a hardcoded `/api/blueprints/status/` here 404'd against the real
    /// `/api/v1/blueprints/status/` route). `id` is artifact-shaped (`group:artifact:version`), so
    /// its colons must still be percent-encoded to sit in a path segment; see
    /// `aether/docs/reference/management-api.md`.
    private static String blueprintStatusUrl(String id) {
        return ManagementRoute.BLUEPRINT_STATUS.prefix() + "/" + URLEncoder.encode(id, StandardCharsets.UTF_8);
    }

    private BlueprintListResponse buildBlueprintListResponse() {
        var blueprints = nodeSupplier.get().blueprintService().list().stream().map(this::toBlueprintSummary).toList();

        return new BlueprintListResponse(blueprints);
    }

    private BlueprintSummary toBlueprintSummary(ExpandedBlueprint blueprint) {
        return new BlueprintSummary(blueprint.id().asString(),
                                    blueprint.loadOrder().size());
    }

    private Promise<BlueprintDetailResponse> handleGetBlueprint(String id) {
        return RequestParse.asRequest(BlueprintId.blueprintId(id))
                           .async()
                           .flatMap(blueprintId -> nodeSupplier.get()
                                                               .blueprintService()
                                                               .get(blueprintId)
                                                               .async(BLUEPRINT_NOT_FOUND))
                           .map(this::toBlueprintDetailResponse);
    }

    private BlueprintDetailResponse toBlueprintDetailResponse(ExpandedBlueprint blueprint) {
        var slices = blueprint.loadOrder().stream().map(this::toBlueprintSliceInfo).toList();
        var dependencies = blueprint.loadOrder()
                                    .stream()
                                    .filter(ResolvedSlice::isDependency)
                                    .map(s -> s.artifact()
                                               .asString())
                                    .toList();

        return new BlueprintDetailResponse(blueprint.id().asString(),
                                           slices,
                                           dependencies);
    }

    private BlueprintSliceInfo toBlueprintSliceInfo(ResolvedSlice slice) {
        var deps = slice.dependencies().stream().map(Artifact::asString).toList();

        return new BlueprintSliceInfo(slice.artifact().asString(),
                                      slice.instances(),
                                      slice.isDependency(),
                                      deps);
    }

    /// #759 Phase 2 — `outcome(id)` is consulted UNCONDITIONALLY, before `get(id)`. A terminal
    /// `FAILED`/`ROLLED_BACK` outcome is authoritative UNLESS the blueprint is still live: `get(id)`
    /// is re-Put fresh in the same batch as any republish/restore (`BlueprintService.buildAllCommands`,
    /// `restorePreviousBlueprint`), so a present `get(id)` is current, not stale — it is `outcome(id)`
    /// that can be left stale-yet-permanent, since nothing later clears a terminal record for a
    /// blueprint id that stays live and healthy (`BlueprintService.outcome`'s "Scope — one documented
    /// exception" paragraph). #759 review round 3 BLOCKING 3: when the blueprint IS live (`get(id)`
    /// present) and a terminal outcome also exists — the `BEST_EFFORT` case
    /// (`ClusterDeploymentState.recordBestEffortFailureOutcome` writes the outcome without touching
    /// `AppBlueprintKey`) and the `ALL_OR_NOTHING`-restore case alike — the route aggregates the LIVE
    /// per-slice state and reports `PARTIAL` with the outcome's `cause`/`failingSlices`/`timestampMs`
    /// attached, rather than discarding `slices` to `List.of()`. Only when the blueprint is NOT live
    /// (`get(id)` absent — rolled back or deleted) does a terminal outcome answer with the degenerate
    /// `slices = List.of()` response below. When the outcome is `SUCCEEDED` or absent
    /// (`Option.none()` — never deployed, still in flight, or orphaned; see `BlueprintService.outcome`
    /// for why those three are indistinguishable here) the route falls back to the pre-existing
    /// `get(id)`-based logic: present → 200 with live slice detail (unchanged), empty → 404
    /// `BLUEPRINT_NOT_FOUND`.
    private Promise<BlueprintStatusResponse> handleGetBlueprintStatus(String id) {
        return RequestParse.asRequest(BlueprintId.blueprintId(id))
                           .async()
                           .flatMap(this::routeBlueprintStatusByOutcome);
    }

    private Promise<BlueprintStatusResponse> routeBlueprintStatusByOutcome(BlueprintId blueprintId) {
        return nodeSupplier.get()
                           .blueprintService()
                           .attributedOutcome(blueprintId)
                           .filter(SliceRoutes::isTerminalFailureOutcome)
                           .fold(() -> handleGetBlueprintStatusFromStore(blueprintId),
                                 outcome -> resolveTerminalOutcomeStatus(blueprintId, outcome));
    }

    private static boolean isTerminalFailureOutcome(DeploymentOutcomeValue outcome) {
        return outcome.status() == DeploymentOutcomeStatus.FAILED || outcome.status() == DeploymentOutcomeStatus.ROLLED_BACK;
    }

    /// #759 review round 3 BLOCKING 3: a terminal outcome next to a STILL-LIVE blueprint (BEST_EFFORT
    /// partial failure, or a restored-and-healthy blueprint with a lingering ROLLED_BACK/FAILED record)
    /// must not discard the live per-slice detail this PR added — consult `get(blueprintId)` before
    /// deciding which response shape applies.
    private Promise<BlueprintStatusResponse> resolveTerminalOutcomeStatus(BlueprintId blueprintId,
                                                                          DeploymentOutcomeValue outcome) {
        return nodeSupplier.get()
                           .blueprintService()
                           .get(blueprintId)
                           .fold(() -> Promise.success(toBlueprintStatusResponse(blueprintId, outcome)),
                                 blueprint -> Promise.success(toLiveStatusWithOutcome(blueprint, outcome)));
    }

    private Promise<BlueprintStatusResponse> handleGetBlueprintStatusFromStore(BlueprintId blueprintId) {
        return nodeSupplier.get()
                           .blueprintService()
                           .get(blueprintId)
                           .async(BLUEPRINT_NOT_FOUND)
                           .map(this::toBlueprintStatusResponse);
    }

    private BlueprintStatusResponse toBlueprintStatusResponse(BlueprintId blueprintId, DeploymentOutcomeValue outcome) {
        return new BlueprintStatusResponse(blueprintId.asString(),
                                           outcome.status().name(),
                                           List.of(),
                                           outcome.cause(),
                                           outcome.failingSlices(),
                                           outcome.timestampMs(),
                                           openAttempt(blueprintId));
    }

    /// #759 review round 3 BLOCKING 3: the blueprint is live (siblings may still be serving) while a
    /// terminal outcome also exists — neither side alone tells the whole story, so `overallStatus` is
    /// hardcoded `PARTIAL` (not re-derived via `computeOverallStatus`) to signal "consult both `get()`
    /// and `outcome()`, not just one", even on the rare fully-healthy-restore case where live
    /// aggregation alone would otherwise read `DEPLOYED`.
    private BlueprintStatusResponse toLiveStatusWithOutcome(ExpandedBlueprint blueprint,
                                                            DeploymentOutcomeValue outcome) {
        var node = nodeSupplier.get();
        var sliceStatuses = blueprint.loadOrder().stream().map(slice -> computeSliceStatus(node, slice)).toList();

        return new BlueprintStatusResponse(blueprint.id().asString(),
                                           "PARTIAL",
                                           sliceStatuses,
                                           outcome.cause(),
                                           outcome.failingSlices(),
                                           outcome.timestampMs(),
                                           openAttempt(blueprint.id()));
    }

    private BlueprintStatusResponse toBlueprintStatusResponse(ExpandedBlueprint blueprint) {
        var node = nodeSupplier.get();
        var sliceStatuses = blueprint.loadOrder().stream().map(slice -> computeSliceStatus(node, slice)).toList();
        var overallStatus = computeOverallStatus(sliceStatuses);

        return new BlueprintStatusResponse(blueprint.id().asString(),
                                           overallStatus,
                                           sliceStatuses,
                                           "",
                                           List.of(),
                                           0L,
                                           openAttempt(blueprint.id()));
    }

    /// #759 — reads `SliceState.FAILED` alongside `ACTIVE` so a slice with failed instances still
    /// present in `deploymentMap()` (e.g. a `BEST_EFFORT` deploy, or a query landing before
    /// `ALL_OR_NOTHING` rollback cleanup removes the entry) is reported `FAILED` instead of silently
    /// folded into `PENDING`/`DEPLOYING`.
    private BlueprintSliceStatus computeSliceStatus(ManageableNode node, ResolvedSlice slice) {
        var artifact = slice.artifact();
        var targetInstances = slice.instances();
        var activeInstances = countActiveInstances(node, artifact);
        var failedInstances = countInstancesInState(node, artifact, SliceState.FAILED);
        var status = determineSliceDeploymentStatus(targetInstances, activeInstances, failedInstances);

        return new BlueprintSliceStatus(artifact.asString(), targetInstances, activeInstances, failedInstances, status);
    }

    private int countActiveInstances(ManageableNode node, Artifact artifact) {
        return countInstancesInState(node, artifact, SliceState.ACTIVE);
    }

    private static int countInstancesInState(ManageableNode node, Artifact artifact, SliceState state) {
        return (int) node.deploymentMap()
                         .byArtifact(artifact)
                         .values()
                         .stream()
                         .filter(s -> s == state)
                         .count();
    }

    private String determineSliceDeploymentStatus(int target, int active, int failed) {
        if (failed > 0) {
            return "FAILED";
        } else if (active == 0) {
            return "PENDING";
        } else if (active < target) {
            return "DEPLOYING";
        } else if (active == target) {
            return "DEPLOYED";
        } else {
            return "SCALING_DOWN";
        }
    }

    /// #759 review round 4 — `FAILED` overall only when EVERY live slice has failed (or the blueprint
    /// is gone entirely with a terminal `FAILED` outcome, a separate non-live path handled by
    /// `toBlueprintStatusResponse(BlueprintId, DeploymentOutcomeValue)`). A mix of `FAILED` and
    /// non-`FAILED` slices is `PARTIAL` in both atomicity modes: under `ALL_OR_NOTHING` the mix is
    /// transient (rollback moves it on to `ROLLED_BACK`); under `BEST_EFFORT` it can be the durable
    /// state siblings keep serving through. Before this fix, one `FAILED` slice among otherwise
    /// `DEPLOYED` siblings reported overall `FAILED` here, then flipped to `PARTIAL` the moment
    /// `ClusterDeploymentState.recordBestEffortFailureOutcome` landed (`toLiveStatusWithOutcome`
    /// hardcodes `PARTIAL`) — a poller would see the status "improve" with nothing actually changed
    /// on the ground.
    private String computeOverallStatus(List<BlueprintSliceStatus> sliceStatuses) {
        var hasFailed = sliceStatuses.stream().anyMatch(s -> "FAILED".equals(s.status()));
        var allFailed = !sliceStatuses.isEmpty() && sliceStatuses.stream().allMatch(s -> "FAILED".equals(s.status()));
        var hasPending = sliceStatuses.stream().anyMatch(s -> "PENDING".equals(s.status()));
        var hasDeploying = sliceStatuses.stream().anyMatch(s -> "DEPLOYING".equals(s.status()));
        var hasScalingDown = sliceStatuses.stream().anyMatch(s -> "SCALING_DOWN".equals(s.status()));
        var allDeployed = sliceStatuses.stream().allMatch(s -> "DEPLOYED".equals(s.status()));

        if (allFailed) {
            return "FAILED";
        } else if (hasFailed) {
            return "PARTIAL";
        } else if (allDeployed) {
            return "DEPLOYED";
        } else if (hasPending) {
            return "PENDING";
        } else if (hasDeploying || hasScalingDown) {
            return "IN_PROGRESS";
        } else {
            return "PARTIAL";
        }
    }

    private Option<String> openAttempt(BlueprintId blueprintId) {
        return OpenApply.openApply(CommittedReads.committedReads(nodeSupplier.get().kvStore()),
                                   blueprintId.base())
                        .filter(apply -> apply.blueprintId()
                                              .equals(blueprintId))
                        .map(DeploymentApplyValue::attemptId);
    }

    private Promise<BlueprintAbortResponse> handleAbortBlueprint(String id, BlueprintAbortRequest request) {
        var origin = RequestOrigin.current();

        return Result.all(RequestParse.asRequest(BlueprintId.blueprintId(id)),
                          request.attempt().filter(attempt -> !attempt.isBlank()).toResult(MISSING_ATTEMPT))
                     .async()
                     .flatMap((blueprintId, attempt) -> abortBlueprint(blueprintId, attempt, origin));
    }

    private Promise<BlueprintAbortResponse> abortBlueprint(BlueprintId blueprintId,
                                                           String attempt,
                                                           RequestOrigin origin) {
        return submitAbort(blueprintId, attempt).onSuccess(result -> auditAndEmitAccepted(result, origin))
                          .flatMap(result -> abortAnswer(blueprintId, attempt, result).async())
                          .onFailure(cause -> log.warn("Blueprint abort failed: {}",
                                                       cause.message()));
    }

    private Promise<AbortResult> submitAbort(BlueprintId blueprintId, String attempt) {
        return nodeSupplier.get()
                           .blueprintService()
                           .abort(blueprintId, attempt);
    }

    private void auditAndEmitAccepted(AbortResult result, RequestOrigin origin) {
        switch (result) {
            case AbortResult.Aborted aborted -> auditAndEmitBlueprintAborted(aborted.id(), aborted.attempt(), origin);
            case AbortResult.Pending pending -> auditAndEmitBlueprintAborted(pending.id(), pending.attempt(), origin);
            case AbortResult.AlreadyAborted _, AbortResult.StaleAttempt _, AbortResult.NothingOpen _, AbortResult.UnknownBlueprint _ -> {}
        }
    }

    private void auditAndEmitBlueprintAborted(BlueprintId blueprintId, String attempt, RequestOrigin origin) {
        AuditLog.blueprintAborted(blueprintId.asString(), attempt);
        nodeSupplier.get().route(OperationalEvent.BlueprintAborted.blueprintAborted(blueprintId.asString(), origin));
    }

    private static Result<BlueprintAbortResponse> abortAnswer(BlueprintId blueprintId,
                                                              String attempt,
                                                              AbortResult result) {
        return switch (result) {
            case AbortResult.Aborted aborted -> success(abortedResponse(aborted));
            case AbortResult.Pending pending -> success(pendingResponse(pending));
            case AbortResult.AlreadyAborted ended -> success(alreadyAbortedResponse(ended));
            case AbortResult.StaleAttempt stale -> staleRefusal(blueprintId, attempt, stale).result();
            case AbortResult.NothingOpen nothing -> nothingOpenRefusal(blueprintId, attempt, nothing.ended()).result();
            case AbortResult.UnknownBlueprint _ -> BLUEPRINT_NOT_FOUND.result();
        };
    }

    private static BlueprintAbortResponse abortedResponse(AbortResult.Aborted aborted) {
        return BlueprintAbortResponse.blueprintAbortResponse(BlueprintAbortResponse.ABORTED,
                                                             aborted.id().asString(),
                                                             aborted.attempt(),
                                                             aborted.restored().map(BlueprintId::asString),
                                                             none());
    }

    private static BlueprintAbortResponse alreadyAbortedResponse(AbortResult.AlreadyAborted ended) {
        return BlueprintAbortResponse.blueprintAbortResponse(BlueprintAbortResponse.ALREADY_ABORTED,
                                                             ended.id().asString(),
                                                             ended.attempt(),
                                                             none(),
                                                             none());
    }

    private static BlueprintAbortResponse pendingResponse(AbortResult.Pending pending) {
        return BlueprintAbortResponse.blueprintAbortResponse(BlueprintAbortResponse.PENDING,
                                                             pending.id().asString(),
                                                             pending.attempt(),
                                                             none(),
                                                             some(waitingOn(pending.rollingUpdates())));
    }

    private static String waitingOn(List<ArtifactBase> rollingUpdates) {
        return rollingUpdates.isEmpty()
               ? "the leader to commit the rollback"
               : "the rolling updates of " + rollingUpdates.stream()
                                                           .map(ArtifactBase::asString)
                                                           .collect(Collectors.joining(", "))
                + " to end";
    }

    private static Cause staleRefusal(BlueprintId blueprintId, String attempt, AbortResult.StaleAttempt stale) {
        return conflict("Attempt " + attempt
                       + " of blueprint " + blueprintId.asString()
                       + " is not the open deployment; nothing was changed. The open one is blueprint " + stale.openId()
                                                                                                               .asString()
                       + ", attempt " + stale.openAttempt()
                       + ". To end it: aether blueprints abort " + stale.openId()
                                                                        .asString()
                       + " --attempt " + stale.openAttempt());
    }

    private static Cause nothingOpenRefusal(BlueprintId blueprintId,
                                            String attempt,
                                            Option<DeploymentOutcomeValue> ended) {
        var how = ended.map(outcome -> "ended as " + outcome.status()
                                                            .name()).or("has no known outcome");

        return conflict("No deployment of blueprint " + blueprintId.asString()
                       + " is open; nothing was changed. Attempt " + attempt
                       + " " + how
                       + ".");
    }

    private static Cause conflict(String message) {
        return new ManagementServerError.Conflict(cause(message));
    }

    private Promise<BlueprintDeleteResponse> handleDeleteBlueprint(String id) {
        var origin = RequestOrigin.current();

        return RequestParse.asRequest(BlueprintId.blueprintId(id))
                           .async()
                           .flatMap(blueprintId -> nodeSupplier.get()
                                                               .blueprintService()
                                                               .delete(blueprintId)
                                                               .map(_ -> new BlueprintDeleteResponse("deleted",
                                                                                                     blueprintId.asString())))
                           .onSuccess(r -> auditAndEmitBlueprintDeleted(r.id(),
                                                                        origin))
                           .onFailure(cause -> log.warn("Blueprint delete failed: {}",
                                                        cause.message()));
    }

    private void auditAndEmitBlueprintDeployed(String blueprintId, int sliceCount, RequestOrigin origin) {
        AuditLog.blueprintDeployed(blueprintId, sliceCount);
        nodeSupplier.get().route(OperationalEvent.BlueprintDeployed.blueprintDeployed(blueprintId, origin));
    }

    private void auditAndEmitBlueprintDeleted(String blueprintId, RequestOrigin origin) {
        AuditLog.blueprintDeleted(blueprintId);
        nodeSupplier.get().route(OperationalEvent.BlueprintDeleted.blueprintDeleted(blueprintId, origin));
    }

    private Promise<BlueprintValidationResponse> handleValidateBlueprint(String body) {
        var warnings = BlueprintParser.detectUnrecognizedSections(body);
        // Not an absorbed failure: a refusal IS this route's answer (`valid=false` with the cause's message), so it
        // is reported to the caller, never dropped. #811: the refusal set is the one a deploy would give.
        return nodeSupplier.get()
                           .blueprintService()
                           .validateDeployable(body)
                           .map(blueprint -> successValidationResponse(blueprint, warnings))
                           .recover(cause -> failedValidationResponse(cause, warnings));
    }

    private static BlueprintValidationResponse failedValidationResponse(Cause cause, List<String> warnings) {
        return new BlueprintValidationResponse(false,
                                               "",
                                               0,
                                               List.of(HttpError.clientMessage(cause)),
                                               warnings);
    }

    private static BlueprintValidationResponse successValidationResponse(Blueprint blueprint, List<String> warnings) {
        return new BlueprintValidationResponse(true,
                                               blueprint.id().asString(),
                                               blueprint.slices().size(),
                                               List.of(),
                                               warnings);
    }

    /// #2662: the scale write is fenced: ONE leader transaction whose mutation expects the target read and whose witness holds the
    /// target's owning blueprint at its committed value, rebuilt from a fresh read while refused (bounded by
    /// [SliceTargetFence#MAX_REBUILDS]). A target the blueprint has been deleted from under, or that moved, is refused (409) rather
    /// than re-created or reverted.
    ///
    /// A slice with no target is refused (409): a scale changes the count of a deployed slice, and only a deployment creates its target.
    private Promise<Unit> applyDeployCommand(Artifact artifact, int instances, Option<String> placement) {
        var node = nodeSupplier.get();

        return SliceTargetFence.submit("scale " + artifact.base().asString(),
                                       node::apply,
                                       () -> scaleTransaction(node.kvStore(),
                                                              artifact,
                                                              instances,
                                                              placement))
                               .mapError(SliceRoutes::scaleRefusal);
    }

    private static Result<LeaderTransaction<AetherKey, AetherValue>> scaleTransaction(KVStore<AetherKey, AetherValue> store,
                                                                                      Artifact artifact,
                                                                                      int instances,
                                                                                      Option<String> placement) {
        var key = SliceTargetKey.sliceTargetKey(artifact.base());

        return SliceTargetFence.presentTarget(store, key)
                               .flatMap(read -> scaleWrite(store, key, read, instances, placement))
                               .flatMap(write -> SliceTargetFence.transaction(store,
                                                                              List.of(write),
                                                                              List.of()));
    }

    /// The minimum is checked on the target this write expects, so a rebuild over a republished target is held to the republished minimum.
    private static Result<TargetWrite> scaleWrite(KVStore<AetherKey, AetherValue> store,
                                                  SliceTargetKey key,
                                                  SliceTargetValue read,
                                                  int instances,
                                                  Option<String> placement) {
        return guardMinInstances(read, instances).flatMap(_ -> SliceTargetFence.targetWrite(store,
                                                                                            key,
                                                                                            Option.some(read),
                                                                                            applyScaleToExisting(read,
                                                                                                                 instances,
                                                                                                                 placement)));
    }

    private static Result<Unit> guardMinInstances(SliceTargetValue target, int requestedInstances) {
        return requestedInstances < target.effectiveMinInstances()
               ? ScaleRouteError.InstancesBelowMinAvailable.FACTORY.apply(requestedInstances,
                                                                          target.effectiveMinInstances())
                                                                   .result()
               : Result.unitResult();
    }

    /// A fence refusal is a state of the cluster the request lost to (409), or an election in progress (503); anything else is the apply's.
    private static Cause scaleRefusal(Cause cause) {
        return switch (cause) {
            case SliceTargetFenceError.NoCommittedLeader refusal -> new ManagementServerError.ServiceUnavailable(refusal);
            case SliceTargetFenceError refusal -> new ManagementServerError.Conflict(refusal);
            default -> cause;
        };
    }

    private static AetherValue.SliceTargetValue applyScaleToExisting(AetherValue.SliceTargetValue existing,
                                                                     int instances,
                                                                     Option<String> placement) {
        var updated = existing.withInstances(instances);

        return placement.map(updated::withPlacement)
                        .or(updated);
    }

    private Promise<SliceConfigResponse> handleSliceConfig(String id) {
        return RequestParse.asRequest(Artifact.artifact(id))
                           .async()
                           .flatMap(this::buildSliceConfigResponse);
    }

    private Promise<SliceConfigResponse> buildSliceConfigResponse(Artifact artifact) {
        return nodeSupplier.get()
                           .sliceStore()
                           .sliceComposite(artifact)
                           .async(SLICE_NOT_LOADED)
                           .map(composite -> projectSliceConfig(artifact, composite));
    }

    private static SliceConfigResponse projectSliceConfig(Artifact artifact, ConfigurationProvider composite) {
        var entries = composite.keys().stream().sorted().map(key -> attribute(key, composite)).toList();

        return new SliceConfigResponse(artifact.asString(), entries);
    }

    private static SliceConfigEntry attribute(String key, ConfigurationProvider composite) {
        var value = composite.getString(key).or("");
        var source = composite instanceof LayeredConfigProvider layered
                     ? layered.sourceOf(key).map(LayeredConfigProvider.SourceAttribution::layerName).or("unknown")
                     : composite.displayName();

        return new SliceConfigEntry(key, value, source);
    }

    private TopologyResponse buildTopologyResponse() {
        var topologies = collectSliceTopologies();
        var graph = TopologyGraph.build(topologies);

        return toTopologyResponse(graph);
    }

    private List<SliceTopology> collectSliceTopologies() {
        var node = nodeSupplier.get();
        var loaded = node.sliceStore().loaded();

        log.debug("buildTopologyResponse: loaded slices={}", loaded.size());
        var topologies = loaded.stream()
                               .flatMap(ls -> TopologyParser.parse(ls.slice(),
                                                                   ls.artifact().asString())
                                                            .stream())
                               .toList();

        log.debug("buildTopologyResponse: topologies={}", topologies.size());

        return topologies;
    }

    private TopologyResponse toTopologyResponse(TopologyGraph graph) {
        log.debug("buildTopologyResponse: graph nodes={}, edges={}",
                  graph.nodes().size(),
                  graph.edges().size());
        var nodes = graph.nodes()
                         .stream()
                         .map(n -> new TopologyNodeInfo(n.id(),
                                                        n.type().name(),
                                                        n.label(),
                                                        n.sliceArtifact()))
                         .toList();
        var edges = graph.edges()
                         .stream()
                         .map(e -> new TopologyEdgeInfo(e.from(),
                                                        e.to(),
                                                        e.style().name(),
                                                        e.topicConfig()))
                         .toList();

        return new TopologyResponse(nodes, edges);
    }

    private SlicesResponse buildNodeSlicesResponse() {
        var node = nodeSupplier.get();
        var slices = node.sliceStore().loaded().stream().map(slice -> slice.artifact()
                                                                           .asString()).toList();

        return new SlicesResponse(slices);
    }

    private ClusterSlicesResponse buildClusterSlicesResponse(Option<String> stateFilter) {
        var node = nodeSupplier.get();
        var targets = collectSliceTargets(node);
        var normalizedFilter = stateFilter.map(RouteFilters::parseStateFilter);
        var slices = node.deploymentMap()
                         .allDeployments()
                         .stream()
                         .map(info -> toClusterSliceInfo(info, targets, normalizedFilter))
                         .filter(slice -> slice.instances()
                                               .size() > 0 || normalizedFilter.isEmpty())
                         .toList();

        return new ClusterSlicesResponse(slices);
    }

    private Map<String, SliceTargetValue> collectSliceTargets(ManageableNode node) {
        var targets = new HashMap<String, SliceTargetValue>();

        node.kvStore()
            .forEach(SliceTargetKey.class,
                     SliceTargetValue.class,
                     (key, value) -> targets.put(key.artifactBase().asString(),
                                                 value));

        return targets;
    }

    private static ClusterSliceInfo toClusterSliceInfo(DeploymentMap.SliceDeploymentInfo info,
                                                       Map<String, SliceTargetValue> targets,
                                                       Option<Set<String>> normalizedFilter) {
        var artifactStr = info.artifact();
        var artifactBase = artifactStr.contains(":")
                           ? artifactStr.substring(0, artifactStr.lastIndexOf(':'))
                           : artifactStr;
        var target = Option.option(targets.get(artifactBase));
        var instances = info.instances()
                            .stream()
                            .filter(i -> normalizedFilter.map(set -> set.contains(i.state().name()))
                                                         .or(true))
                            .map(i -> new ClusterSliceInstance(i.nodeId(),
                                                               i.state().name(),
                                                               ""))
                            .toList();

        return new ClusterSliceInfo(artifactStr,
                                    target.map(SliceTargetValue::targetInstances).or(instances.size()),
                                    target.map(SliceTargetValue::effectiveMinInstances).or(1),
                                    target.map(t -> t.currentVersion()
                                                     .withQualifier()).or(""),
                                    instances);
    }

    /// Cluster-wide HTTP route table, shared by three declared routes.
    ///
    /// `HttpRouteRegistry` is already cluster-wide — each `RouteInfo` carries the node ids serving
    /// that path — so `/api/routes` (ROUTES_LIST) and `/api/nodes/routes` (NODE_ROUTES) answer from
    /// the same assembly; there is nothing per-node left to aggregate.
    ///
    /// #525: ROUTES_LIST was declared and consumed by both `aether routes` and the (since removed)
    /// dashboard's routes panel, but was never registered — so the live panel fetched an endpoint
    /// that answered 404.
    private RoutesResponse buildRoutesResponse() {
        var node = nodeSupplier.get();
        var routes = node.httpRouteRegistry().allRoutes().stream().map(this::toRouteInfo).toList();

        return new RoutesResponse(routes);
    }

    private RouteInfo toRouteInfo(org.pragmatica.aether.http.HttpRouteRegistry.RouteInfo route) {
        List<String> nodeIds = route.nodes().stream().map(NodeId::id).toList();

        return new RouteInfo(route.httpMethod(), route.pathPrefix(), nodeIds, route.security());
    }

    private SlicesStatusResponse buildSlicesStatusResponse() {
        var node = nodeSupplier.get();
        var slices = node.deploymentMap().allDeployments().stream().map(this::toSliceStatusFromDeployment).toList();

        return new SlicesStatusResponse(slices);
    }

    private SliceStatus toSliceStatusFromDeployment(DeploymentMap.SliceDeploymentInfo info) {
        var instanceInfos = info.instances().stream().map(this::toSliceInstanceInfoFromDeployment).toList();

        return new SliceStatus(info.artifact(),
                               info.aggregateState().name(),
                               instanceInfos);
    }

    private SliceInstanceInfo toSliceInstanceInfoFromDeployment(DeploymentMap.SliceInstanceInfo inst) {
        var health = inst.state() == SliceState.ACTIVE
                     ? "HEALTHY"
                     : "UNHEALTHY";

        return new SliceInstanceInfo(inst.nodeId(),
                                     inst.state().name(),
                                     health);
    }
}
