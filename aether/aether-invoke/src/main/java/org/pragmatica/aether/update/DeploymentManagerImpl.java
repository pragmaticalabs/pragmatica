// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.update;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.VersionRoutingKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.VersionRoutingValue;
import org.pragmatica.aether.slice.kvstore.SliceOwnership;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence.SliceTargetFenceError;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence.TargetWrite;
import org.pragmatica.aether.update.Deployment.SliceVersions;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVCommand.LeaderTransaction;
import org.pragmatica.cluster.state.kvstore.KVCommand.Mutation;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn0;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.utility.IdGenerator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.aether.update.DeploymentError.BlueprintNotFound.blueprintNotFound;
import static org.pragmatica.aether.update.DeploymentError.DeploymentAlreadyExists.deploymentAlreadyExists;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.aether.update.DeploymentError.DeploymentNotFound.deploymentNotFound;
import static org.pragmatica.aether.update.DeploymentError.NoCurrentVersion.noCurrentVersion;
import static org.pragmatica.aether.update.DeploymentError.SameVersionDeployment.sameVersionDeployment;
import static org.pragmatica.aether.update.DeploymentError.SliceOwnerUnknown.sliceOwnerUnknown;
import static org.pragmatica.aether.update.DeploymentError.SliceOwnershipConflict.sliceOwnershipConflict;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;


final class DeploymentManagerImpl implements DeploymentManager {
    private static final Logger log = LoggerFactory.getLogger(DeploymentManager.class);

    private final ClusterNode<KVCommand<AetherKey>> clusterNode;
    private final KVStore<AetherKey, AetherValue> kvStore;
    private final ConcurrentHashMap<String, Deployment> activeDeployments = new ConcurrentHashMap<>();
    private volatile boolean active;

    DeploymentManagerImpl(ClusterNode<KVCommand<AetherKey>> clusterNode, KVStore<AetherKey, AetherValue> kvStore) {
        this.clusterNode = clusterNode;
        this.kvStore = kvStore;
    }

    @Override
    public Promise<Unit> activate() {
        log.info("Deployment manager active (STRATEGIES task group assigned)");
        active = true;
        restoreState();

        return Promise.success(Unit.unit());
    }

    @Override
    public Unit reloadRestoredState() {
        if (active) {
            restoreState();
        }

        return Unit.unit();
    }

    @Override
    public Promise<Unit> deactivate() {
        log.info("Deployment manager passive (STRATEGIES task group unassigned)");
        active = false;
        activeDeployments.clear();

        return Promise.success(Unit.unit());
    }

    @Override
    public boolean isActive() {
        return active;
    }

    @Override
    public Result<Deployment> start(String blueprintId,
                                    Version newVersion,
                                    DeploymentStrategy strategy,
                                    StrategyConfig config,
                                    HealthThresholds thresholds,
                                    CleanupPolicy cleanupPolicy,
                                    int instances) {
        return requireActive().flatMap(_ -> checkNoActiveDeployment(blueprintId))
                            .flatMap(_ -> resolveBlueprint(blueprintId))
                            .flatMap(blueprint -> SliceOwnershipCheck.ensureMayOwnSlices(kvStore, blueprint))
                            .flatMap(this::checkNoSliceBeingDeployed)
                            .flatMap(blueprint -> resolveSlices(blueprint, newVersion))
                            .flatMap(context -> createDeployment(context,
                                                                 blueprintId,
                                                                 newVersion,
                                                                 strategy,
                                                                 config,
                                                                 thresholds,
                                                                 cleanupPolicy,
                                                                 instances));
    }

    @Override
    public Result<Deployment> promote(String deploymentId) {
        return requireActive().flatMap(_ -> findDeployment(deploymentId))
                            .flatMap(this::applyPromoteRouting);
    }

    @Override
    public Result<Deployment> rollback(String deploymentId) {
        return requireActive().flatMap(_ -> findDeployment(deploymentId))
                            .flatMap(Deployment::rollback)
                            .flatMap(this::applyRollbackRouting);
    }

    @Override
    public Result<Deployment> complete(String deploymentId) {
        return requireActive().flatMap(_ -> findDeployment(deploymentId))
                            .flatMap(Deployment::complete)
                            .flatMap(this::applyCompleteRouting);
    }

    /// A terminal deployment (`COMPLETED`, `ROLLED_BACK`, `FAILED`) stays in the KV as a committed
    /// `DeploymentKey` but is never held in the map after `activate()` (`restoreDeployment` skips it),
    /// so the map alone answers 404 for it after any STRATEGIES reassignment. The committed record is
    /// therefore the fallback: read-only reconstruction, nothing is cached. Every other reader of the
    /// map (`list`, `activeRouting`, `checkNoActiveDeployment`) keeps filtering `isActive`.
    @Override
    public Option<Deployment> status(String deploymentId) {
        return option(activeDeployments.get(deploymentId)).orElse(() -> committedDeployment(deploymentId));
    }

    @Override
    public List<Deployment> list() {
        return activeDeployments.values()
                                .stream()
                                .filter(Deployment::isActive)
                                .toList();
    }

    @Override
    public Option<ActiveRouting> activeRouting(ArtifactBase artifactBase) {
        return Option.from(activeDeployments.values()
                                            .stream()
                                            .filter(Deployment::isActive)
                                            .filter(d -> containsArtifact(d, artifactBase))
                                            .findFirst()).flatMap(d -> activeRouting(d, artifactBase));
    }

    /// Empty for a slice whose version the rollout does not change: there is nothing to split its traffic between.
    private static Option<ActiveRouting> activeRouting(Deployment deployment, ArtifactBase base) {
        return deployment.versionsOf(base)
                         .filter(SliceVersions::isChanged)
                         .map(versions -> new ActiveRouting(deployment.routing(),
                                                            versions.oldVersion(),
                                                            versions.newVersion()));
    }

    private Result<Unit> requireActive() {
        if (!active) {
            return DeploymentError.General.NOT_ASSIGNED.result();
        }

        return Result.unitResult();
    }

    private Result<ExpandedBlueprint> resolveBlueprint(String blueprintId) {
        return BlueprintId.blueprintId(blueprintId).flatMap(this::lookupBlueprint);
    }

    private static final long BLUEPRINT_LOOKUP_BUDGET_MS = 5_000L;
    private static final long BLUEPRINT_LOOKUP_INTERVAL_MS = 100L;

    private Result<ExpandedBlueprint> lookupBlueprint(BlueprintId id) {
        var key = AppBlueprintKey.appBlueprintKey(id);
        var deadline = System.currentTimeMillis() + BLUEPRINT_LOOKUP_BUDGET_MS;

        while (true) {
            var hit = kvStore.get(key)
                             .filter(AppBlueprintValue.class::isInstance)
                             .map(AppBlueprintValue.class::cast)
                             .map(AppBlueprintValue::blueprint);

            if (hit.isPresent() || System.currentTimeMillis() >= deadline) {
                return hit.toResult(blueprintNotFound(id.asString()));
            }

            sleepQuietly(BLUEPRINT_LOOKUP_INTERVAL_MS);
        }
    }

    @SuppressWarnings("JBCT-EX-01")
    @org.pragmatica.lang.Contract
    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Result<Unit> checkNoActiveDeployment(String blueprintId) {
        var existing = activeDeployments.values()
                                        .stream()
                                        .filter(Deployment::isActive)
                                        .anyMatch(d -> d.blueprintId()
                                                        .equals(blueprintId));

        if (existing) {
            return deploymentAlreadyExists(blueprintId).result();
        }

        return Result.unitResult();
    }

    /// A slice base has one committed version routing, and a new leader restores a rollout's own versions from it, so at most one active
    /// deployment holds a base. The refusal names the blueprint that holds it. This reads the deployments this leader knows and the start
    /// commits later: two starts running at the same time can both pass.
    private Result<ExpandedBlueprint> checkNoSliceBeingDeployed(ExpandedBlueprint blueprint) {
        return Option.from(activeDeployments.values()
                                            .stream()
                                            .filter(Deployment::isActive)
                                            .filter(deployment -> sharesSlice(deployment, blueprint))
                                            .findFirst()).fold(() -> Result.success(blueprint),
                                                               holder -> deploymentAlreadyExists(holder.blueprintId()).result());
    }

    private boolean sharesSlice(Deployment deployment, ExpandedBlueprint blueprint) {
        return blueprint.loadOrder()
                        .stream()
                        .map(ResolvedSlice::artifact)
                        .map(Artifact::base)
                        .anyMatch(base -> containsArtifact(deployment, base));
    }

    /// Each slice's new version is the one `blueprint` names for it and its old version the one its own committed target names.
    /// `newVersion` is the blueprint's version and only labels the refusal of a rollout that changes no slice.
    private Result<SliceContext> resolveSlices(ExpandedBlueprint blueprint, Version newVersion) {
        var named = blueprint.loadOrder().stream().map(ResolvedSlice::artifact).toList();

        return firstRunningVersion(named).filter(sameVersionDeployment(newVersion.toString()),
                                                 _ -> changesAnySlice(named))
                                  .map(currentVersion -> sliceContext(named, currentVersion));
    }

    private Result<Version> firstRunningVersion(List<Artifact> named) {
        return Option.from(named.stream().findFirst())
                     .toResult(blueprintNotFound("empty blueprint"))
                     .map(Artifact::base)
                     .flatMap(first -> runningVersion(first).toResult(noCurrentVersion(first.asString())));
    }

    private SliceContext sliceContext(List<Artifact> named, Version currentVersion) {
        return SliceContext.sliceContext(named.stream().map(Artifact::base).toList(),
                                         named.stream()
                                              .collect(Collectors.toMap(Artifact::base,
                                                                        this::sliceVersions,
                                                                        (first, _) -> first,
                                                                        LinkedHashMap::new)),
                                         currentVersion);
    }

    /// A slice with no committed target has run no other version, so its old version is the one the blueprint names too.
    private SliceVersions sliceVersions(Artifact named) {
        return SliceVersions.sliceVersions(runningVersion(named.base()).or(named.version()),
                                           named.version());
    }

    private boolean changesAnySlice(List<Artifact> named) {
        return ! named.stream()
                      .allMatch(this::isRunning);
    }

    private boolean isRunning(Artifact named) {
        return runningVersion(named.base()).filter(named.version()::equals)
                             .isPresent();
    }

    private Option<Version> runningVersion(ArtifactBase base) {
        return SliceTargetFence.committedTarget(kvStore,
                                                SliceTargetKey.sliceTargetKey(base))
                               .map(SliceTargetValue::currentVersion);
    }

    /// `currentVersion` is the first slice's, kept as the rollout's reported old version; the slices' own are in `sliceVersions`.
    private record SliceContext(List<ArtifactBase> artifacts,
                                Map<ArtifactBase, SliceVersions> sliceVersions,
                                Version currentVersion) {
        static SliceContext sliceContext(List<ArtifactBase> artifacts,
                                         Map<ArtifactBase, SliceVersions> sliceVersions,
                                         Version currentVersion) {
            return new SliceContext(artifacts, sliceVersions, currentVersion);
        }
    }

    @SuppressWarnings("JBCT-SEQ-01")
    private Result<Deployment> createDeployment(SliceContext context,
                                                String blueprintId,
                                                Version newVersion,
                                                DeploymentStrategy strategy,
                                                StrategyConfig config,
                                                HealthThresholds thresholds,
                                                CleanupPolicy cleanupPolicy,
                                                int instances) {
        var deploymentId = IdGenerator.generate();
        var deployment = Deployment.deployment(deploymentId,
                                               blueprintId,
                                               context.currentVersion(),
                                               newVersion,
                                               strategy,
                                               config,
                                               thresholds,
                                               cleanupPolicy,
                                               context.artifacts(),
                                               context.sliceVersions(),
                                               instances);

        return deployment.deploy()
                         .flatMap(Deployment::deployed)
                         .flatMap(deployed -> persistAndCacheDeployment(deployed, context));
    }

    private Result<Deployment> persistAndCacheDeployment(Deployment deployed, SliceContext context) {
        return applyFenced("deployment-start " + deployed.deploymentId(), () -> startTransaction(deployed, context)).map(_ -> cacheDeployment(deployed));
    }

    /// #2662: the start writes as ONE fenced transaction, rebuilt from a fresh read on every submission: each base's target moved to the
    /// version the blueprint names for it over exactly the value read (with a witness on its owning blueprint), its version routing, and
    /// the deployment record. A base whose target is not committed is created as before (the first slice's absence is already refused by
    /// [#resolveSlices]; a later slice may have none after a register-only publish), but only as a create that expects the target absent
    /// and witnesses the deployment's blueprint: when that blueprint is gone the start is refused rather than creating a target nothing
    /// declares.
    private Result<LeaderTransaction<AetherKey, AetherValue>> startTransaction(Deployment deployment,
                                                                               SliceContext context) {
        var others = new ArrayList<Mutation<AetherKey, AetherValue>>();

        context.sliceVersions().forEach((base, versions) -> others.add(routingPut(base, versions)));
        others.add(deploymentPut(deployment));

        return Result.firstFailureOf(context.sliceVersions()
                                            .entrySet()
                                            .stream()
                                            .map(slice -> startTargetWrite(slice.getKey(),
                                                                           slice.getValue(),
                                                                           deployment))
                                            .toList()).flatMap(writes -> SliceTargetFence.transaction(kvStore,
                                                                                                      writes,
                                                                                                      others));
    }

    private Result<TargetWrite> startTargetWrite(ArtifactBase base, SliceVersions versions, Deployment deployment) {
        return targetWrite(SliceTargetKey.sliceTargetKey(base), deployment, versions.newVersion());
    }

    /// The write of the base's target at `version` and the deployment's instance count: over the committed target, or, when none is
    /// committed, a create witnessed by the deployment's blueprint ([SliceTargetFence#createWrite]). A committed target is written only when it
    /// names the deployment's blueprint: another blueprint may have taken the slice since the start was checked.
    private Result<TargetWrite> targetWrite(SliceTargetKey key, Deployment deployment, Version version) {
        return SliceTargetFence.committedTarget(kvStore, key).fold(() -> createTargetWrite(key, deployment, version),
                                                                   read -> updateTargetWrite(key,
                                                                                             deployment,
                                                                                             version,
                                                                                             read));
    }

    private Result<TargetWrite> updateTargetWrite(SliceTargetKey key,
                                                  Deployment deployment,
                                                  Version version,
                                                  SliceTargetValue read) {
        return BlueprintId.blueprintId(deployment.blueprintId())
                          .flatMap(blueprint -> changeable(key.artifactBase(),
                                                           read,
                                                           blueprint))
                          .flatMap(target -> SliceTargetFence.targetWrite(kvStore,
                                                                          key,
                                                                          Option.some(read),
                                                                          target.withVersion(version)
                                                                                .withInstances(deployment.newInstances())));
    }

    private static Result<SliceTargetValue> changeable(ArtifactBase base,
                                                       SliceTargetValue target,
                                                       BlueprintId blueprint) {
        return SliceOwnership.mayChange(target, blueprint)
               ? Result.success(target)
               : notOwned(base, target, blueprint).result();
    }

    private static DeploymentError notOwned(ArtifactBase base, SliceTargetValue target, BlueprintId blueprint) {
        return target.owningBlueprint()
                     .<DeploymentError> map(owner -> sliceOwnershipConflict(blueprint,
                                                                            Map.of(base, owner)))
                     .or(() -> sliceOwnerUnknown(blueprint, base));
    }

    private Result<TargetWrite> createTargetWrite(SliceTargetKey key, Deployment deployment, Version version) {
        return BlueprintId.blueprintId(deployment.blueprintId()).flatMap(blueprint -> SliceTargetFence.createWrite(kvStore,
                                                                                                                   key,
                                                                                                                   blueprint,
                                                                                                                   SliceTargetValue.sliceTargetValue(version,
                                                                                                                                                     deployment.newInstances(),
                                                                                                                                                     Option.some(blueprint))));
    }

    private Result<Deployment> applyPromoteRouting(Deployment deployment) {
        var newRouting = computePromoteRouting(deployment);

        return transitionForPromote(deployment, newRouting).flatMap(this::applyRoutingAndPersist);
    }

    private Result<Deployment> transitionForPromote(Deployment deployment, VersionRouting newRouting) {
        if (newRouting.isAllNew()) {
            return deployment.promote();
        }

        return deployment.route(newRouting);
    }

    /// The routing of every slice and the deployment record are one command set, both taken from `updated`.
    private Result<Deployment> applyRoutingAndPersist(Deployment updated) {
        var commands = buildRoutingCommands(updated);

        return applyConsensus(commands).map(_ -> cacheDeployment(updated));
    }

    private VersionRouting computePromoteRouting(Deployment deployment) {
        return switch (deployment.strategy()) {
            case CANARY -> computeCanaryPromoteRouting(deployment);
            case BLUE_GREEN -> VersionRouting.ALL_NEW;
            case ROLLING -> VersionRouting.ALL_NEW;
        };
    }

    private VersionRouting computeCanaryPromoteRouting(Deployment deployment) {
        if (deployment.strategyConfig() instanceof StrategyConfig.CanaryConfig canaryConfig) {
            var stages = canaryConfig.stages();
            var currentRouting = deployment.routing();

            return advanceCanaryStage(stages, currentRouting);
        }

        return VersionRouting.ALL_NEW;
    }

    private VersionRouting advanceCanaryStage(List<CanaryStage> stages, VersionRouting current) {
        for (int i = 0; i < stages.size(); i++) {
            var stageRouting = stageToRouting(stages.get(i));

            if (isBeforeOrEqual(current, stageRouting) && i + 1 < stages.size()) {
                return stageToRouting(stages.get(i + 1));
            }
        }

        return VersionRouting.ALL_NEW;
    }

    private VersionRouting stageToRouting(CanaryStage stage) {
        int pct = stage.trafficPercent();

        if (pct <= 0) {
            return VersionRouting.ALL_OLD;
        }

        if (pct >= 100) {
            return VersionRouting.ALL_NEW;
        }

        return VersionRouting.versionRouting(pct, 100 - pct).unwrap();
    }

    private boolean isBeforeOrEqual(VersionRouting current, VersionRouting stageRouting) {
        return current.newVersionPercentage() <= stageRouting.newVersionPercentage();
    }

    /// #1068: a rollback ends the rolling update the same way `complete` does — the `VersionRoutingKey`
    /// is REMOVED, not rewritten all-old. `ROLLED_BACK` is terminal, so nothing later would remove it,
    /// and while it exists the rolled-back NEW version stays permitted (`CommittedSliceTarget`) and the
    /// leader keeps its instances allocated (`activeRoutings`). Request routing never read the entry —
    /// `activeRouting` filters terminal deployments — so nothing loses it. ORDER IS LOAD-BEARING: the
    /// target must be restored to the old version BEFORE the routing removal is observed, because the
    /// leader's `handleRoutingRemoval` deallocates every version the committed target does not name. Both
    /// are mutations of one transaction, whose applier commits every mutation before any notification.
    ///
    /// #2662: the rollback writes are ONE fenced transaction, rebuilt from a fresh read on every submission. The target restore expects the
    /// value read and witnesses its owning blueprint; a target that is not committed is created as before, witnessed by the deployment's
    /// blueprint. A base whose committed target names an owner that is not committed, or whose target is absent while the deployment's
    /// blueprint is not committed, is not restored: writing it would keep alive (or re-create) the target of a deleted blueprint, and there
    /// is nothing left to roll back. A base that a publish during the rollout moved to another version stays there: its target names the
    /// publish's blueprint, which does not declare the old version. Each base goes back to its own old version; one whose versions are not
    /// known (its routing was not committed when this node restored the deployment) is not restored either, never to another slice's
    /// version. The routing removal and the deployment record still commit, so the deployment ends.
    private Result<Deployment> applyRollbackRouting(Deployment deployment) {
        return deployment.rolledBack()
                         .flatMap(finalized -> applyFenced("deployment-rollback " + finalized.deploymentId(),
                                                           () -> rollbackTransaction(finalized)).map(_ -> cacheDeployment(finalized)));
    }

    private Result<LeaderTransaction<AetherKey, AetherValue>> rollbackTransaction(Deployment finalized) {
        var writes = finalized.artifacts()
                              .stream()
                              .distinct()
                              .flatMap(base -> rollbackTargetWrite(base, finalized).stream())
                              .toList();

        return endTransaction(finalized, writes);
    }

    /// The transaction that ends a rollout: `writes`, the removal of every routing it committed, and its terminal record.
    private Result<LeaderTransaction<AetherKey, AetherValue>> endTransaction(Deployment ended,
                                                                             List<TargetWrite> writes) {
        var others = new ArrayList<Mutation<AetherKey, AetherValue>>();

        ended.artifacts().stream().distinct().forEach(base -> routingRemoval(base).onPresent(others::add));
        others.add(deploymentPut(ended));

        return SliceTargetFence.transaction(kvStore, writes, others);
    }

    private Option<TargetWrite> rollbackTargetWrite(ArtifactBase base, Deployment finalized) {
        return finalized.versionsOf(base)
                        .toResult(noCurrentVersion(base.asString()))
                        .flatMap(versions -> restoringWrite(base,
                                                            finalized,
                                                            versions.oldVersion()))
                        .onFailure(cause -> log.info("Deployment {} rollback does not restore the target of {}: {}",
                                                     finalized.deploymentId(),
                                                     base,
                                                     cause.message()))
                        .option();
    }

    /// The write of the base's target at `oldVersion`. The check and the write use one read: a publish between two reads would be overwritten.
    private Result<TargetWrite> restoringWrite(ArtifactBase base, Deployment finalized, Version oldVersion) {
        var key = SliceTargetKey.sliceTargetKey(base);

        return SliceTargetFence.committedTarget(kvStore, key).fold(() -> createTargetWrite(key, finalized, oldVersion),
                                                                   read -> restoringUpdate(key,
                                                                                           finalized,
                                                                                           oldVersion,
                                                                                           read));
    }

    private Result<TargetWrite> restoringUpdate(SliceTargetKey key,
                                                Deployment finalized,
                                                Version oldVersion,
                                                SliceTargetValue read) {
        return movedOn(key.artifactBase(), finalized, read)
               ? Causes.cause("a publish during the rollout moved it to " + read.currentVersion().withQualifier()).result()
               : updateTargetWrite(key, finalized, oldVersion, read);
    }

    /// The removal of the base's version routing over the value read; nothing when none is committed.
    private Option<Mutation<AetherKey, AetherValue>> routingRemoval(ArtifactBase base) {
        var key = VersionRoutingKey.versionRoutingKey(base);

        return kvStore.get(key)
                      .map(read -> new Mutation<AetherKey, AetherValue>(key,
                                                                        Option.some(read),
                                                                        Option.none()));
    }

    private Mutation<AetherKey, AetherValue> routingPut(ArtifactBase base, SliceVersions versions) {
        var key = VersionRoutingKey.versionRoutingKey(base);

        return new Mutation<>(key,
                              kvStore.get(key),
                              Option.some(VersionRoutingValue.versionRoutingValue(versions.oldVersion(),
                                                                                  versions.newVersion())));
    }

    private Mutation<AetherKey, AetherValue> deploymentPut(Deployment deployment) {
        var key = DeploymentKey.deploymentKey(deployment.deploymentId());

        return new Mutation<>(key, kvStore.get(key), Option.some(deploymentValue(deployment)));
    }

    /// The completion is ONE fenced transaction, rebuilt from a fresh read on every submission: the routing removals, the deployment record
    /// that ends the rollout, and the new owner of every target the rollout moved. Until then a target keeps naming the blueprint it had
    /// before the start, so that a rollback needs no lookup; no committed state has the rollout ended and the target still naming the
    /// replaced blueprint, whose delete would remove the running version.
    private Result<Deployment> applyCompleteRouting(Deployment deployment) {
        return applyFenced("deployment-complete " + deployment.deploymentId(), () -> completeTransaction(deployment)).map(_ -> cacheDeployment(deployment));
    }

    private Result<LeaderTransaction<AetherKey, AetherValue>> completeTransaction(Deployment deployment) {
        return BlueprintId.blueprintId(deployment.blueprintId())
                          .flatMap(blueprint -> completedTargets(deployment, blueprint))
                          .flatMap(writes -> endTransaction(deployment, writes));
    }

    private Result<List<TargetWrite>> completedTargets(Deployment deployment, BlueprintId blueprint) {
        return Result.firstFailureOf(deployment.artifacts()
                                               .stream()
                                               .distinct()
                                               .flatMap(base -> completedTarget(base, deployment, blueprint).stream())
                                               .toList());
    }

    /// The base's target with the deployment's blueprint as its owner. Empty, and the target is left as it is, when none is committed, when
    /// `blueprint` may not change it, or when it no longer runs the version of the rollout. A blueprint that is not committed fails the
    /// write and with it the completion ([SliceTargetFence#targetWrite]): the rollout can then only be rolled back.
    private Option<Result<TargetWrite>> completedTarget(ArtifactBase base,
                                                        Deployment deployment,
                                                        BlueprintId blueprint) {
        var key = SliceTargetKey.sliceTargetKey(base);

        return SliceTargetFence.committedTarget(kvStore, key)
                               .filter(read -> SliceOwnership.mayChange(read, blueprint))
                               .filter(read -> !movedOn(base, deployment, read))
                               .map(read -> SliceTargetFence.targetWrite(kvStore,
                                                                         key,
                                                                         Option.some(read),
                                                                         read.withOwner(blueprint)));
    }

    /// Whether the target runs another version than the one this rollout moved it to: a publish during the rollout deployed it since.
    private static boolean movedOn(ArtifactBase base, Deployment deployment, SliceTargetValue target) {
        return deployment.versionsOf(base)
                         .map(SliceVersions::newVersion)
                         .filter(rolledOut -> !rolledOut.equals(target.currentVersion()))
                         .isPresent();
    }

    private List<KVCommand<AetherKey>> buildRoutingCommands(Deployment deployment) {
        var commands = new ArrayList<KVCommand<AetherKey>>();

        for (var base : deployment.artifacts()) {
            deployment.versionsOf(base)
                      .onPresent(versions -> addVersionRoutingWeighted(commands,
                                                                       base,
                                                                       versions,
                                                                       deployment.routing()));
        }

        addDeploymentCommand(commands, deployment);

        return commands;
    }

    private void addVersionRoutingWeighted(List<KVCommand<AetherKey>> commands,
                                           ArtifactBase base,
                                           SliceVersions versions,
                                           VersionRouting routing) {
        var key = VersionRoutingKey.versionRoutingKey(base);
        var value = VersionRoutingValue.versionRoutingValue(versions.oldVersion(),
                                                            versions.newVersion())
                                       .withRouting(routing.newWeight(),
                                                    routing.oldWeight());

        commands.add(new KVCommand.Put<>(key, value));
    }

    private void addDeploymentCommand(List<KVCommand<AetherKey>> commands, Deployment deployment) {
        commands.add(new KVCommand.Put<>(DeploymentKey.deploymentKey(deployment.deploymentId()),
                                         deploymentValue(deployment)));
    }

    @SuppressWarnings("JBCT-SEQ-01")
    private static DeploymentValue deploymentValue(Deployment deployment) {
        var artifactsStr = deployment.artifacts()
                                     .stream()
                                     .map(ArtifactBase::asString)
                                     .reduce((a, b) -> a + "," + b)
                                     .orElse("");

        return DeploymentValue.deploymentValue(deployment.deploymentId(),
                                               deployment.blueprintId(),
                                               deployment.oldVersion().withQualifier(),
                                               deployment.newVersion().withQualifier(),
                                               deployment.strategy().name(),
                                               deployment.state().name(),
                                               deployment.routing().toString(),
                                               deployment.strategyConfig().toString(),
                                               serializeThresholds(deployment.thresholds()),
                                               deployment.cleanupPolicy().name(),
                                               artifactsStr,
                                               deployment.newInstances(),
                                               deployment.createdAt(),
                                               deployment.updatedAt());
    }

    private static String serializeThresholds(HealthThresholds t) {
        return t.maxErrorRate() + ":" + t.maxLatency()
                                         .millis() + ":" + t.requireManualApproval();
    }

    /// #2662: a fenced write, rebuilt by `build` from a fresh read while refused (bounded by [SliceTargetFence#MAX_REBUILDS]). A fence
    /// refusal and a refusal `build` decides are reported as themselves; any other failure is the consensus apply's.
    @SuppressWarnings("JBCT-RET-01")
    private Result<Unit> applyFenced(String write, Fn0<Result<LeaderTransaction<AetherKey, AetherValue>>> build) {
        return SliceTargetFence.submit(write, clusterNode::apply, build)
                               .await()
                               .mapError(DeploymentManagerImpl::refusalOrConsensusFailure);
    }

    private static Cause refusalOrConsensusFailure(Cause cause) {
        return cause instanceof SliceTargetFenceError || cause instanceof DeploymentError
               ? cause
               : DeploymentError.ConsensusFailure.consensusFailure(cause);
    }

    @SuppressWarnings("JBCT-RET-01")
    private Result<Unit> applyConsensus(List<KVCommand<AetherKey>> commands) {
        if (commands.isEmpty()) {
            return Result.unitResult();
        }

        return clusterNode.apply(commands)
                          .await()
                          .mapToUnit()
                          .mapError(DeploymentError.ConsensusFailure::consensusFailure);
    }

    private Deployment cacheDeployment(Deployment deployment) {
        activeDeployments.put(deployment.deploymentId(), deployment);
        log.info("Deployment {} for blueprint {} in state {}",
                 deployment.deploymentId(),
                 deployment.blueprintId(),
                 deployment.state());

        return deployment;
    }

    private Result<Deployment> findDeployment(String deploymentId) {
        return option(activeDeployments.get(deploymentId)).toResult(deploymentNotFound(deploymentId));
    }

    @SuppressWarnings("JBCT-RET-01")
    private void restoreState() {
        var beforeCount = activeDeployments.size();

        kvStore.forEach(DeploymentKey.class, DeploymentValue.class, (_, value) -> restoreDeployment(value));
        var restoredCount = activeDeployments.size() - beforeCount;

        if (restoredCount > 0) {
            log.info("Restored {} deployments from KV-Store", restoredCount);
        }
    }

    private Option<Deployment> committedDeployment(String deploymentId) {
        return kvStore.get(DeploymentKey.deploymentKey(deploymentId))
                      .filter(DeploymentValue.class::isInstance)
                      .map(DeploymentValue.class::cast)
                      .flatMap(this::reconstructDeployment);
    }

    @SuppressWarnings("JBCT-RET-01")
    private void restoreDeployment(DeploymentValue dv) {
        reconstructDeployment(dv).filter(Deployment::isActive)
                             .onPresent(deployment -> activeDeployments.put(deployment.deploymentId(),
                                                                            deployment));
    }

    private record StoredNames(DeploymentState state, DeploymentStrategy strategy, CleanupPolicy cleanupPolicy) {}

    /// A stored enum name that no longer parses is corrupt data, not a caller error: it is absent here
    /// (`status` answers 404, `activate()` skips the one record) exactly like an unparsable version or
    /// routing, instead of throwing out of the request or aborting the whole restore.
    private Result<StoredNames> parseStoredNames(DeploymentValue dv) {
        return Result.lift(Causes::fromThrowable,
                           () -> new StoredNames(DeploymentState.valueOf(dv.state()),
                                                 DeploymentStrategy.valueOf(dv.strategy()),
                                                 CleanupPolicy.valueOf(dv.cleanupPolicy())));
    }

    private Option<Deployment> reconstructDeployment(DeploymentValue dv) {
        var names = parseStoredNames(dv);
        var routing = VersionRouting.versionRouting(dv.routing());
        var version = Version.version(dv.oldVersion());
        var newVersion = Version.version(dv.newVersion());

        if (names.isFailure() || routing.isFailure() || version.isFailure() || newVersion.isFailure()) {
            log.warn("Failed to restore deployment {}: invalid stored data", dv.deploymentId());

            return none();
        }

        var stored = names.unwrap();
        var artifacts = parseArtifacts(dv.artifacts());
        var thresholds = parseThresholds(dv.thresholds());

        return Option.some(new Deployment(dv.deploymentId(),
                                          dv.blueprintId(),
                                          version.unwrap(),
                                          newVersion.unwrap(),
                                          stored.state(),
                                          stored.strategy(),
                                          parseStrategyConfig(stored.strategy(), dv.strategyConfig()),
                                          routing.unwrap(),
                                          thresholds,
                                          stored.cleanupPolicy(),
                                          artifacts,
                                          committedVersions(artifacts),
                                          dv.newInstances(),
                                          dv.createdAt(),
                                          dv.updatedAt()));
    }

    /// The slices' own versions, from the version routing the start committed with the deployment record. A terminal deployment has none:
    /// its routing is removed when it ends.
    private Map<ArtifactBase, SliceVersions> committedVersions(List<ArtifactBase> bases) {
        return bases.stream()
                    .distinct()
                    .flatMap(base -> committedVersions(base).stream())
                    .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private Option<Map.Entry<ArtifactBase, SliceVersions>> committedVersions(ArtifactBase base) {
        return kvStore.get(VersionRoutingKey.versionRoutingKey(base))
                      .filter(VersionRoutingValue.class::isInstance)
                      .map(VersionRoutingValue.class::cast)
                      .map(routing -> Map.entry(base,
                                                SliceVersions.sliceVersions(routing.oldVersion(),
                                                                            routing.newVersion())));
    }

    private List<ArtifactBase> parseArtifacts(String artifactsStr) {
        if (artifactsStr.isEmpty()) {
            return List.of();
        }

        var results = new ArrayList<ArtifactBase>();

        for (var part : artifactsStr.split(",")) {
            ArtifactBase.artifactBase(part.trim())
                        .onSuccess(results::add)
                        .onFailure(cause -> log.warn("Failed to parse artifact '{}': {}",
                                                     part,
                                                     cause.message()));
        }

        return List.copyOf(results);
    }

    private HealthThresholds parseThresholds(String thresholdsStr) {
        if (thresholdsStr.isEmpty()) {
            return HealthThresholds.DEFAULT;
        }

        var parts = thresholdsStr.split(":");

        if (parts.length != 3) {
            return HealthThresholds.DEFAULT;
        }

        return Result.lift(() -> HealthThresholds.healthThresholds(Double.parseDouble(parts[0]),
                                                                   Long.parseLong(parts[1]),
                                                                   Boolean.parseBoolean(parts[2])))
                     .flatMap(r -> r)
                     .or(HealthThresholds.DEFAULT);
    }

    private StrategyConfig parseStrategyConfig(DeploymentStrategy strategy, String configStr) {
        return switch (strategy) {
            case CANARY -> new StrategyConfig.CanaryConfig(CanaryStage.defaultStages(), CanaryAnalysisConfig.DEFAULT);
            case BLUE_GREEN -> new StrategyConfig.BlueGreenConfig(timeSpan(30).seconds());
            case ROLLING -> new StrategyConfig.RollingConfig(false);
        };
    }

    private boolean containsArtifact(Deployment deployment, ArtifactBase artifactBase) {
        return deployment.artifacts()
                         .stream()
                         .anyMatch(a -> a.equals(artifactBase));
    }
}
