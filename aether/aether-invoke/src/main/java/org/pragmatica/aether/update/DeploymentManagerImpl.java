// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.update;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.VersionRoutingValue;
import org.pragmatica.aether.slice.kvstore.OpenApply;
import org.pragmatica.aether.slice.kvstore.OpenApply.CommittedApply;
import org.pragmatica.aether.slice.kvstore.SliceOwnership;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence.SliceTargetFenceError;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence.TargetWrite;
import org.pragmatica.aether.update.Deployment.SliceVersions;
import org.pragmatica.aether.update.StrategyConfig.CanaryConfig;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVCommand.LeaderTransaction;
import org.pragmatica.cluster.state.kvstore.KVCommand.Mutation;
import org.pragmatica.cluster.state.kvstore.KVCommand.ReadWitness;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn0;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.utility.IdGenerator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.aether.update.DeploymentError.BlueprintApplyOpen.blueprintApplyOpen;
import static org.pragmatica.aether.update.DeploymentError.BlueprintNotFound.blueprintNotFound;
import static org.pragmatica.aether.update.DeploymentError.DeploymentAlreadyExists.deploymentAlreadyExists;
import static org.pragmatica.aether.update.DeploymentError.DeploymentChanged.deploymentChanged;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.aether.update.DeploymentError.DeploymentNotFound.deploymentNotFound;
import static org.pragmatica.aether.update.DeploymentError.DeploymentUnreadable.deploymentUnreadable;
import static org.pragmatica.aether.update.DeploymentError.NoCurrentVersion.noCurrentVersion;
import static org.pragmatica.aether.update.DeploymentError.SameVersionDeployment.sameVersionDeployment;
import static org.pragmatica.aether.update.DeploymentError.StartBasisChanged.startBasisChanged;
import static org.pragmatica.aether.update.DeploymentError.TargetContended.targetContended;
import static org.pragmatica.lang.Option.option;


/// #4328: a deployment record changes only by a leader transaction ([#commitFenced]). The applier refuses it unless the committed leader is
/// this node and the committed record equals, component for component, the one the command was built from (for a start: none). A command
/// refused because the record changed is not repeated here: it fails with a 409 naming the state found, and nothing of it is written.
final class DeploymentManagerImpl implements DeploymentManager {
    private static final Logger log = LoggerFactory.getLogger(DeploymentManager.class);
    private static final Cause THRESHOLDS_FORMAT = Causes.cause("Expected 'error rate:latency:manual approval'");

    private final ClusterNode<KVCommand<AetherKey>> clusterNode;
    private final KVStore<AetherKey, AetherValue> kvStore;
    private final TimeSpan applyDeadline;
    private final ConcurrentHashMap<String, TrackedDeployment> tracked = new ConcurrentHashMap<>();
    /// Starts reported failed whose record was not committed at that moment; each may still commit. Kept over a deactivation: the start can
    /// commit after the next activation has already restored the records.
    private final Set<String> unconfirmedStarts = ConcurrentHashMap.newKeySet();
    private volatile boolean active;

    /// A deployment and the committed record it stands for. The record is kept as read or written, never derived again from the deployment:
    /// only the canary stages of a strategy config are stored, so a derived record would not equal the committed one.
    private record TrackedDeployment(Deployment deployment, DeploymentValue stored) {
        static TrackedDeployment trackedDeployment(Deployment deployment, DeploymentValue stored) {
            return new TrackedDeployment(deployment, stored);
        }

        /// This entry while it still stands for the record `committed` was made from, else `committed`.
        TrackedDeployment unlessSuperseded(TrackedDeployment committed) {
            return stored.equals(committed.stored())
                   ? this
                   : committed;
        }
    }

    DeploymentManagerImpl(ClusterNode<KVCommand<AetherKey>> clusterNode,
                          KVStore<AetherKey, AetherValue> kvStore,
                          TimeSpan applyDeadline) {
        this.clusterNode = clusterNode;
        this.kvStore = kvStore;
        this.applyDeadline = applyDeadline;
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
        tracked.clear();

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
        return requireActive().flatMap(_ -> checkCanaryStages(strategy, config))
                            .flatMap(_ -> requireNoActiveVersion(blueprintId))
                            .flatMap(_ -> resolveBlueprint(blueprintId))
                            .flatMap(blueprint -> SliceOwnershipCheck.ensureMayOwnSlices(kvStore, blueprint))
                            .ensureWith(this::requireNoSharedSlice)
                            .flatMap(this::checkNoSliceHeldUnreadably)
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
        return requireActive().flatMap(_ -> findTracked(deploymentId))
                            .flatMap(this::commitPromote);
    }

    @Override
    public Result<Deployment> rollback(String deploymentId) {
        return requireActive().flatMap(_ -> rollbackCommitted(deploymentId));
    }

    @Override
    public Result<Deployment> complete(String deploymentId) {
        return requireActive().flatMap(_ -> findTracked(deploymentId))
                            .flatMap(this::commitComplete);
    }

    /// A terminal deployment (`COMPLETED`, `ROLLED_BACK`, `FAILED`) stays in the KV as a committed
    /// `DeploymentKey` but is never held in the map after `activate()` (`restoreDeployment` skips it),
    /// so the map alone answers 404 for it after any STRATEGIES reassignment. The committed record is
    /// therefore the fallback: read-only reconstruction, nothing is cached. Every other reader of the
    /// map (`list`, `activeRouting`) keeps filtering `isActive`.
    @Override
    public Result<Deployment> status(String deploymentId) {
        return option(tracked.get(deploymentId)).fold(() -> committedDeployment(deploymentId),
                                                      Result::success)
                     .map(TrackedDeployment::deployment);
    }

    @Override
    public List<Deployment> list() {
        return activeDeployments().toList();
    }

    @Override
    public List<Deployment> listUnreadable() {
        return committedRecords().stream()
                               .filter(stored -> reconstructDeployment(stored).isFailure())
                               .flatMap(stored -> standIn(stored).stream())
                               .toList();
    }

    @Override
    public Option<ActiveRouting> activeRouting(ArtifactBase artifactBase) {
        return Option.from(activeDeployments().filter(d -> containsArtifact(d, artifactBase)).findFirst()).flatMap(d -> activeRouting(d,
                                                                                                                                      artifactBase));
    }

    /// Empty for a slice whose version the rollout does not change: there is nothing to split its traffic between.
    private static Option<ActiveRouting> activeRouting(Deployment deployment, ArtifactBase base) {
        return deployment.versionsOf(base)
                         .filter(SliceVersions::isChanged)
                         .map(versions -> new ActiveRouting(deployment.routing(),
                                                            versions.oldVersion(),
                                                            versions.newVersion()));
    }

    private Stream<Deployment> activeDeployments() {
        adoptLateStarts();

        return tracked.values()
                      .stream()
                      .map(TrackedDeployment::deployment)
                      .filter(Deployment::isActive);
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
            var hit = committedBlueprint(key);

            if (hit.isPresent() || System.currentTimeMillis() >= deadline) {
                return hit.toResult(blueprintNotFound(id.asString()));
            }

            sleepQuietly(BLUEPRINT_LOOKUP_INTERVAL_MS);
        }
    }

    private Option<ExpandedBlueprint> committedBlueprint(AppBlueprintKey key) {
        return kvStore.get(key)
                      .filter(AppBlueprintValue.class::isInstance)
                      .map(AppBlueprintValue.class::cast)
                      .map(AppBlueprintValue::blueprint);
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

    /// A canary is only started with stages that can be stored and walked: the record is what every later promote reads them from.
    private static Result<Unit> checkCanaryStages(DeploymentStrategy strategy, StrategyConfig config) {
        if (strategy != DeploymentStrategy.CANARY) {
            return Result.unitResult();
        }

        return config instanceof CanaryConfig canary
               ? CanaryStage.risingStages(canary.stages()).mapToUnit()
               : DeploymentError.General.INVALID_STRATEGY_CONFIG.result();
    }

    /// Of the versions of one blueprint (the same `group:artifact`) at most one is rolled out at a time. Needs no blueprint lookup, so a start
    /// is refused for it before waiting for its blueprint.
    private Result<Unit> requireNoActiveVersion(String blueprintId) {
        return BlueprintId.blueprintId(blueprintId)
                          .map(BlueprintId::base)
                          .flatMap(base -> requireNoneActive(deployment -> isVersionOf(deployment, base)));
    }

    private static boolean isVersionOf(Deployment deployment, ArtifactBase blueprintBase) {
        return BlueprintId.blueprintId(deployment.blueprintId())
                          .map(BlueprintId::base)
                          .fold(_ -> false, blueprintBase::equals);
    }

    /// A slice base has one committed version routing, and a new leader restores a rollout's own versions from it, so at most one active
    /// deployment holds a base.
    private Result<Unit> requireNoSharedSlice(ExpandedBlueprint blueprint) {
        return requireNoneActive(deployment -> sharesSlice(deployment, blueprint));
    }

    /// Over the COMMITTED records, not the tracked ones: another start may have committed since. The refusal names the deployment found and
    /// its own blueprint.
    private Result<Unit> requireNoneActive(Predicate<Deployment> overlaps) {
        var holders = new ArrayList<Deployment>();

        kvStore.forEach(DeploymentKey.class,
                        DeploymentValue.class,
                        (_, value) -> trackedFrom(value).option()
                                                 .map(TrackedDeployment::deployment)
                                                 .filter(Deployment::isActive)
                                                 .filter(overlaps)
                                                 .onPresent(holders::add));

        return holders.isEmpty()
               ? Result.unitResult()
               : deploymentAlreadyExists(holders.getFirst().blueprintId(),
                                         holders.getFirst().deploymentId(),
                                         holders.getFirst().state()).result();
    }

    /// A rollout whose record cannot be read is not among the deployments this leader holds, but it can still be rolled back, and that
    /// would undo a second rollout of the same slice. The refusal names it, says why it cannot be read and names the rollback. Only a
    /// rollback ends such a rollout, so one that cannot be rolled back does not hold its slices.
    private Result<ExpandedBlueprint> checkNoSliceHeldUnreadably(ExpandedBlueprint blueprint) {
        return Option.from(committedRecords().stream()
                                           .filter(stored -> holdsSlice(stored, blueprint))
                                           .map(this::reconstructDeployment)
                                           .filter(Result::isFailure)
                                           .findFirst()).fold(() -> Result.success(blueprint),
                                                              unreadable -> unreadable.map(_ -> blueprint));
    }

    private static boolean holdsSlice(DeploymentValue stored, ExpandedBlueprint blueprint) {
        return rollbackIdentity(stored).filter(identity -> namesAnyOf(blueprint,
                                                                      identity.artifacts()))
                               .isPresent();
    }

    private static boolean namesAnyOf(ExpandedBlueprint blueprint, List<ArtifactBase> bases) {
        return blueprint.loadOrder()
                        .stream()
                        .map(ResolvedSlice::artifact)
                        .map(Artifact::base)
                        .anyMatch(bases::contains);
    }

    private List<DeploymentValue> committedRecords() {
        var records = new ArrayList<DeploymentValue>();

        kvStore.forEach(DeploymentKey.class, DeploymentValue.class, (_, value) -> records.add(value));

        return records;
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
        return committedSlices(blueprint).filter(sameVersionDeployment(newVersion.toString()),
                                                 _ -> changesAnySlice(namedSlices(blueprint)));
    }

    /// The slices `blueprint` names with their committed versions, whether or not a rollout would change any of them.
    private Result<SliceContext> committedSlices(ExpandedBlueprint blueprint) {
        var named = namedSlices(blueprint);

        return firstRunningVersion(named).map(currentVersion -> sliceContext(named, currentVersion));
    }

    private static List<Artifact> namedSlices(ExpandedBlueprint blueprint) {
        return blueprint.loadOrder()
                        .stream()
                        .map(ResolvedSlice::artifact)
                        .toList();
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
                         .flatMap(deployed -> commitStart(deployed, context));
    }

    private Result<Deployment> commitStart(Deployment deployed, SliceContext context) {
        return commitFenced("deployment-start",
                            deployed,
                            () -> startTransaction(deployed, context),
                            () -> requireStartable(deployed, context));
    }

    /// What a start is decided on, checked against the committed state on every submission: no version of the blueprint and none of its slices
    /// is being deployed, no apply of a version of the blueprint is open, and its slices and their versions are still those the deployment was
    /// created from. The overlap comes first: while
    /// the other deployment is active it is the reason for the refusal, also when it has changed the basis. A start rebuilt over other slices
    /// would deploy what the blueprint no longer declares, and one rebuilt over another current version would roll back to a version that is
    /// not running.
    private Result<Unit> requireStartable(Deployment deployment, SliceContext context) {
        return requireNoActiveVersion(deployment.blueprintId()).flatMap(_ -> blueprintOf(deployment))
                                     .ensureWith(this::requireNoSharedSlice)
                                     .ensureWith(this::requireNoOpenApply)
                                     .flatMap(this::checkNoSliceHeldUnreadably)
                                     .flatMap(blueprint -> requireSameBasis(deployment, context, blueprint));
    }

    /// #4395: an apply writes the targets of its blueprint until it ends, and its rollback restores them, so it would undo the rollout.
    private Result<Unit> requireNoOpenApply(ExpandedBlueprint blueprint) {
        return OpenApply.openApplyOf(kvStore,
                                     blueprint.id().base())
                        .map(open -> applyOpen(blueprint.id(),
                                               open).<Unit> result())
                        .or(Result.unitResult());
    }

    /// The state is always IN_PROGRESS: any other outcome of the attempt means that its apply is not open.
    private DeploymentError applyOpen(BlueprintId blueprint, CommittedApply open) {
        return blueprintApplyOpen(blueprint,
                                  open.blueprint(),
                                  DeploymentOutcomeStatus.IN_PROGRESS.name(),
                                  open.apply().openedAt(),
                                  applyDeadline);
    }

    private Result<ExpandedBlueprint> blueprintOf(Deployment deployment) {
        return blueprintKey(deployment).flatMap(key -> committedBlueprint(key).toResult(blueprintNotFound(deployment.blueprintId())));
    }

    /// The basis is compared before asking whether the rollout still changes a slice: a start that lost to another version's rollout would
    /// otherwise be refused as a deployment of the version already running, which is not the one that runs.
    private Result<Unit> requireSameBasis(Deployment deployment, SliceContext context, ExpandedBlueprint blueprint) {
        return committedSlices(blueprint).flatMap(committed -> requireEqual(deployment, context, committed))
                              .flatMap(_ -> resolveSlices(blueprint,
                                                          deployment.newVersion()))
                              .mapToUnit();
    }

    private static Result<Unit> requireEqual(Deployment deployment, SliceContext context, SliceContext committed) {
        return context.equals(committed)
               ? Result.unitResult()
               : startBasisChanged(deployment.blueprintId(), committed.sliceVersions()).result();
    }

    private static Result<AppBlueprintKey> blueprintKey(Deployment deployment) {
        return BlueprintId.blueprintId(deployment.blueprintId()).map(AppBlueprintKey::appBlueprintKey);
    }

    /// #2662: the start writes as ONE fenced transaction, rebuilt from a fresh read on every submission: each base's target moved to the
    /// version the blueprint names for it over exactly the value read (with a witness on its owning blueprint), its version routing, and
    /// the deployment record. A base whose target is not committed is created as before (the first slice's absence is already refused by
    /// [#resolveSlices]; a later slice may have none after a register-only publish), but only as a create that expects the target absent
    /// and witnesses the deployment's blueprint: when that blueprint is gone the start is refused rather than creating a target nothing
    /// declares.
    ///
    /// Every target write also witnesses the deployment's blueprint. Two starts of one blueprint normally exclude each other on the routing
    /// and target of a slice both deploy; when the blueprint is republished with other slices between them they share none, and the
    /// witness is what refuses the one built before the republish.
    ///
    /// #4395: they also witness every record that says whether an apply of the blueprint is open ([OpenApply#witnesses]), so a start and the
    /// publish that opens an apply of a version committed at the read never both commit when the publish commits first.
    ///
    /// The routings come before the targets: the deployment engine unloads every other version of a base whose target changes while it knows
    /// no version routing for it, so with the target first the version being replaced would be unloaded as the rollout starts.
    private Result<LeaderTransaction<AetherKey, AetherValue>> startTransaction(Deployment deployment,
                                                                               SliceContext context) {
        var routings = context.sliceVersions()
                              .entrySet()
                              .stream()
                              .map(slice -> routingPut(slice.getKey(),
                                                       slice.getValue(),
                                                       deployment.routing()))
                              .toList();
        var record = List.of(recordMutation(deployment, Option.none()));

        return Result.firstFailureOf(context.sliceVersions()
                                            .entrySet()
                                            .stream()
                                            .map(slice -> startTargetWrite(slice.getKey(),
                                                                           slice.getValue(),
                                                                           deployment))
                                            .toList())
                     .flatMap(writes -> blueprintKey(deployment).map(key -> witnessed(writes, key)))
                     .flatMap(writes -> SliceTargetFence.transaction(kvStore, routings, writes, record));
    }

    private List<TargetWrite> witnessed(List<TargetWrite> writes, AppBlueprintKey key) {
        var witness = new ReadWitness<AetherKey>(key,
                                                 kvStore.get(key).map(Object.class::cast));
        var witnesses = Stream.concat(Stream.of(witness),
                                      OpenApply.witnesses(kvStore,
                                                          key.blueprintId().base()).stream())
                              .toList();

        return writes.stream()
                     .map(write -> withWitnesses(write, witnesses))
                     .toList();
    }

    private static TargetWrite withWitnesses(TargetWrite write, List<ReadWitness<AetherKey>> witnesses) {
        return new TargetWrite(write.mutation(),
                               Stream.concat(write.guards().stream(),
                                             witnesses.stream()).toList());
    }

    private Result<TargetWrite> startTargetWrite(ArtifactBase base, SliceVersions versions, Deployment deployment) {
        return targetWrite(SliceTargetKey.sliceTargetKey(base), deployment, versions.newVersion());
    }

    /// The write of the base's target at `version` and the deployment's instance count: over the committed target, or, when none is
    /// committed, a create witnessed by the deployment's blueprint ([SliceTargetFence#createWrite]). A committed target is written only when no
    /// other application holds it: another blueprint may have taken the slice since the start was checked. Its owner stays as it was read.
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
                          .flatMap(blueprint -> SliceOwnershipCheck.ensureMayWrite(kvStore,
                                                                                   key.artifactBase(),
                                                                                   read,
                                                                                   blueprint))
                          .flatMap(target -> SliceTargetFence.targetWrite(kvStore,
                                                                          key,
                                                                          Option.some(read),
                                                                          target.withVersion(version)
                                                                                .withInstances(deployment.newInstances())));
    }

    private Result<TargetWrite> createTargetWrite(SliceTargetKey key, Deployment deployment, Version version) {
        return BlueprintId.blueprintId(deployment.blueprintId()).flatMap(blueprint -> SliceTargetFence.createWrite(kvStore,
                                                                                                                   key,
                                                                                                                   blueprint,
                                                                                                                   SliceTargetValue.ownedTarget(version,
                                                                                                                                                deployment.newInstances(),
                                                                                                                                                blueprint)));
    }

    private Result<Deployment> commitPromote(TrackedDeployment before) {
        return transitionForPromote(before.deployment(), computePromoteRouting(before.deployment())).flatMap(updated -> commitUpdate("deployment-promote",
                                                                                                                                     before,
                                                                                                                                     updated,
                                                                                                                                     () -> promoteTransaction(before,
                                                                                                                                                              updated)));
    }

    private Result<Deployment> transitionForPromote(Deployment deployment, VersionRouting newRouting) {
        if (newRouting.isAllNew()) {
            return deployment.promote();
        }

        return deployment.route(newRouting);
    }

    /// The routing of every slice and the deployment record are one transaction, both taken from `updated`.
    private Result<LeaderTransaction<AetherKey, AetherValue>> promoteTransaction(TrackedDeployment before,
                                                                                 Deployment updated) {
        var others = new ArrayList<Mutation<AetherKey, AetherValue>>();

        updated.artifacts().stream().distinct().forEach(base -> promotedRouting(base, updated).onPresent(others::add));
        others.add(recordMutation(updated,
                                  Option.some(before.stored())));

        return SliceTargetFence.transaction(kvStore, List.of(), others);
    }

    /// Nothing for a slice whose versions are not known: its routing is never written with another slice's versions.
    private Option<Mutation<AetherKey, AetherValue>> promotedRouting(ArtifactBase base, Deployment updated) {
        return updated.versionsOf(base)
                      .map(versions -> routingPut(base,
                                                  versions,
                                                  updated.routing()));
    }

    private VersionRouting computePromoteRouting(Deployment deployment) {
        return switch (deployment.strategy()) {
            case CANARY -> computeCanaryPromoteRouting(deployment);
            case BLUE_GREEN -> VersionRouting.ALL_NEW;
            case ROLLING -> VersionRouting.ALL_NEW;
        };
    }

    private VersionRouting computeCanaryPromoteRouting(Deployment deployment) {
        if (deployment.strategyConfig() instanceof CanaryConfig canaryConfig) {
            var stages = canaryConfig.stages();
            var currentRouting = deployment.routing();

            return advanceCanaryStage(stages, currentRouting);
        }

        return VersionRouting.ALL_NEW;
    }

    /// The first stage above the traffic share the new version has now, then all traffic.
    private static VersionRouting advanceCanaryStage(List<CanaryStage> stages, VersionRouting current) {
        return Option.from(stages.stream().filter(stage -> stage.isAbove(current)).findFirst())
                     .map(CanaryStage::toRouting)
                     .or(VersionRouting.ALL_NEW);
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
    private Result<Deployment> rollbackCommitted(String deploymentId) {
        return unreadableRecord(deploymentId).fold(() -> findTracked(deploymentId).flatMap(this::commitRollback),
                                                   this::rollbackUnreadable);
    }

    private Option<DeploymentValue> unreadableRecord(String deploymentId) {
        return committedRecord(deploymentId).filter(stored -> reconstructDeployment(stored).isFailure());
    }

    private Result<Deployment> commitRollback(TrackedDeployment before) {
        return before.deployment()
                     .rollback()
                     .flatMap(Deployment::rolledBack)
                     .flatMap(finalized -> commitUpdate("deployment-rollback",
                                                        before,
                                                        finalized,
                                                        () -> rollbackTransaction(finalized,
                                                                                  recordMutation(finalized,
                                                                                                 Option.some(before.stored())))));
    }

    /// A record that cannot be read still names the versions to go back to as long as its identity is readable. The transaction expects
    /// the stored record and changes only its state, so what could not be read stays as it was found. The result is not tracked: its
    /// unreadable settings are stand-ins for the answer to the caller.
    private Result<Deployment> rollbackUnreadable(DeploymentValue stored) {
        return parseIdentity(stored).mapError(cause -> deploymentUnreadable(stored.deploymentId(),
                                                                            false,
                                                                            cause))
                            .map(identity -> withStandInSettings(stored, identity))
                            .flatMap(Deployment::rollback)
                            .flatMap(Deployment::rolledBack)
                            .flatMap(finalized -> commitUnreadableRollback(stored, finalized));
    }

    private Result<Deployment> commitUnreadableRollback(DeploymentValue stored, Deployment finalized) {
        return applyFenced("deployment-rollback " + finalized.deploymentId(),
                           () -> ownLeaderTransaction(() -> rollbackTransaction(finalized,
                                                                                stateChange(stored, finalized)),
                                                      () -> requireUnchanged(stored))).map(_ -> finalized)
                          .onSuccess(_ -> syncWithCommitted(finalized.deploymentId()));
    }

    private static Mutation<AetherKey, AetherValue> stateChange(DeploymentValue stored, Deployment finalized) {
        return new Mutation<>(DeploymentKey.deploymentKey(stored.deploymentId()),
                              Option.some(stored),
                              Option.some(stored.withState(finalized.state().name(),
                                                           finalized.updatedAt())));
    }

    private Result<LeaderTransaction<AetherKey, AetherValue>> rollbackTransaction(Deployment finalized,
                                                                                  Mutation<AetherKey, AetherValue> recordChange) {
        var writes = finalized.artifacts()
                              .stream()
                              .distinct()
                              .flatMap(base -> rollbackTargetWrite(base, finalized).stream())
                              .toList();

        return endTransaction(finalized, recordChange, writes);
    }

    /// The transaction that ends a rollout: `writes`, the removal of every routing it committed, and `recordChange`, its terminal record.
    private Result<LeaderTransaction<AetherKey, AetherValue>> endTransaction(Deployment ended,
                                                                             Mutation<AetherKey, AetherValue> recordChange,
                                                                             List<TargetWrite> writes) {
        var others = new ArrayList<Mutation<AetherKey, AetherValue>>();

        ended.artifacts().stream().distinct().forEach(base -> routingRemoval(base).onPresent(others::add));
        others.add(recordChange);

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
               : read.owningBlueprint()
                     .fold(() -> restoringOwnerless(key, finalized, oldVersion, read),
                           _ -> updateTargetWrite(key, finalized, oldVersion, read));
    }

    /// The restore of a target that names no owner. The operator is told either way: the version a slice runs changes, or stays, on a target
    /// that no blueprint is recorded for.
    private Result<TargetWrite> restoringOwnerless(SliceTargetKey key,
                                                   Deployment finalized,
                                                   Version oldVersion,
                                                   SliceTargetValue read) {
        return updateTargetWrite(key, finalized, oldVersion, read).onSuccess(_ -> log.warn("Deployment {} rollback sets the target of {} back to {}; the target names no owner",
                                                                                           finalized.deploymentId(),
                                                                                           key.artifactBase(),
                                                                                           oldVersion.withQualifier()))
                                .onFailure(cause -> log.warn("Deployment {} rollback leaves the target of {} at {}; the target names no owner: {}",
                                                             finalized.deploymentId(),
                                                             key.artifactBase(),
                                                             read.currentVersion().withQualifier(),
                                                             cause.message()));
    }

    /// The removal of the base's version routing over the value read; nothing when none is committed.
    private Option<Mutation<AetherKey, AetherValue>> routingRemoval(ArtifactBase base) {
        var key = VersionRoutingKey.versionRoutingKey(base);

        return kvStore.get(key)
                      .map(read -> new Mutation<AetherKey, AetherValue>(key,
                                                                        Option.some(read),
                                                                        Option.none()));
    }

    /// The base's version routing: its own two versions, weighted by `routing`, over the value read.
    private Mutation<AetherKey, AetherValue> routingPut(ArtifactBase base,
                                                        SliceVersions versions,
                                                        VersionRouting routing) {
        var key = VersionRoutingKey.versionRoutingKey(base);
        var value = VersionRoutingValue.versionRoutingValue(versions.oldVersion(),
                                                            versions.newVersion())
                                       .withRouting(routing.newWeight(),
                                                    routing.oldWeight());

        return new Mutation<>(key, kvStore.get(key), Option.some(value));
    }

    /// The deployment record over exactly the record the command was built from (none for a start), on every rebuild as on the first
    /// submission. The whole stored value is compared, so a component added to it later is covered.
    private static Mutation<AetherKey, AetherValue> recordMutation(Deployment deployment,
                                                                   Option<DeploymentValue> builtFrom) {
        return new Mutation<>(DeploymentKey.deploymentKey(deployment.deploymentId()),
                              builtFrom.map(AetherValue.class::cast),
                              Option.some(deploymentValue(deployment)));
    }

    /// The completion is ONE fenced transaction, rebuilt from a fresh read on every submission: the routing removals, the deployment record
    /// that ends the rollout, and the new owner of every target the rollout moved. Until then a target keeps naming the blueprint it had
    /// before the start, so that a rollback needs no lookup; no committed state has the rollout ended and the target still naming the
    /// replaced blueprint, whose delete would remove the running version.
    private Result<Deployment> commitComplete(TrackedDeployment before) {
        return before.deployment()
                     .complete()
                     .flatMap(completed -> commitUpdate("deployment-complete",
                                                        before,
                                                        completed,
                                                        () -> completeTransaction(before, completed)));
    }

    private Result<LeaderTransaction<AetherKey, AetherValue>> completeTransaction(TrackedDeployment before,
                                                                                  Deployment completed) {
        return BlueprintId.blueprintId(completed.blueprintId())
                          .flatMap(blueprint -> completedTargets(completed, blueprint))
                          .flatMap(writes -> endTransaction(completed,
                                                            recordMutation(completed,
                                                                           Option.some(before.stored())),
                                                            writes));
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
                                               canaryStageComponents(deployment, CanaryStage::trafficPercent),
                                               canaryStageComponents(deployment, CanaryStage::observationMinutes),
                                               serializeThresholds(deployment.thresholds()),
                                               deployment.cleanupPolicy().name(),
                                               artifactsStr,
                                               deployment.newInstances(),
                                               deployment.createdAt(),
                                               deployment.updatedAt());
    }

    private static List<Integer> canaryStageComponents(Deployment deployment,
                                                       Function<CanaryStage, Integer> component) {
        return deployment.strategyConfig() instanceof CanaryConfig canary
               ? canary.stages()
                       .stream()
                       .map(component)
                       .toList()
               : List.of();
    }

    private static String serializeThresholds(HealthThresholds t) {
        return t.maxErrorRate() + ":" + t.maxLatency()
                                         .millis() + ":" + t.requireManualApproval();
    }

    private Result<Deployment> commitUpdate(String write,
                                            TrackedDeployment before,
                                            Deployment updated,
                                            Fn0<Result<LeaderTransaction<AetherKey, AetherValue>>> build) {
        return commitFenced(write, updated, build, () -> requireUnchanged(before.stored()));
    }

    private Result<Unit> requireUnchanged(DeploymentValue builtFrom) {
        var deploymentId = builtFrom.deploymentId();

        return committedRecord(deploymentId).toResult(deploymentNotFound(deploymentId))
                              .flatMap(committed -> requireSameRecord(builtFrom, committed));
    }

    private static Result<Unit> requireSameRecord(DeploymentValue builtFrom, DeploymentValue committed) {
        return builtFrom.equals(committed)
               ? Result.unitResult()
               : deploymentChanged(committed.deploymentId(), committed.state(), committed.routing()).result();
    }

    /// The one write path of a deployment record. Whether it commits or not, the tracked entry ends equal to the committed record: a failed
    /// apply may still have committed, and a refused one met a record this node did not hold.
    private Result<Deployment> commitFenced(String write,
                                            Deployment updated,
                                            Fn0<Result<LeaderTransaction<AetherKey, AetherValue>>> build,
                                            Fn0<Result<Unit>> precondition) {
        return applyFenced(write + " " + updated.deploymentId(),
                           () -> ownLeaderTransaction(build, precondition)).map(_ -> updated)
                          .onSuccess(this::trackCommitted)
                          .onFailure(cause -> syncAfterFailure(updated.deploymentId(),
                                                               cause));
    }

    /// A refused transaction writes nothing, ever. One whose apply failed may commit later, so a start that left no record is remembered.
    private Unit syncAfterFailure(String deploymentId, Cause cause) {
        syncWithCommitted(deploymentId);
        if (cause instanceof DeploymentError.ConsensusFailure && !tracked.containsKey(deploymentId)) {
            unconfirmedStarts.add(deploymentId);
        }

        return Unit.unit();
    }

    /// Tracks every remembered start that has committed since. Called by every reader of the map but [#status], which falls back to the
    /// committed record by itself: a late start is operable, listed and routed from its commit on, not from the next restore. A passive
    /// manager tracks nothing.
    private Unit adoptLateStarts() {
        if (active) {
            unconfirmedStarts.removeIf(this::adoptedIfCommitted);
        }

        return Unit.unit();
    }

    private boolean adoptedIfCommitted(String deploymentId) {
        return committedRecord(deploymentId).onPresent(_ -> syncWithCommitted(deploymentId))
                              .isPresent();
    }

    /// The transaction `build` makes, stamped with this node's leadership and decided on `precondition`. The precondition is checked AFTER
    /// `build` has read what its mutations expect: a change that commits before those reads is seen by the check, and one that commits
    /// after them is refused by the applier. Checked before the reads, a change between the two would be neither.
    private Result<LeaderTransaction<AetherKey, AetherValue>> ownLeaderTransaction(Fn0<Result<LeaderTransaction<AetherKey, AetherValue>>> build,
                                                                                   Fn0<Result<Unit>> precondition) {
        return build.apply()
                    .flatMap(this::requireOwnLeadership)
                    .ensureWith(_ -> precondition.apply());
    }

    /// [SliceTargetFence#transaction] stamps whichever leader is committed, so the applier alone would accept a deposed node that has
    /// already applied its successor.
    private Result<LeaderTransaction<AetherKey, AetherValue>> requireOwnLeadership(LeaderTransaction<AetherKey, AetherValue> transaction) {
        return transaction.leader()
                          .leader()
                          .equals(clusterNode.self())
               ? Result.success(transaction)
               : DeploymentError.General.NOT_ASSIGNED.result();
    }

    /// #2662: a fenced write, rebuilt by `build` from a fresh read while refused (bounded by [SliceTargetFence#MAX_REBUILDS]). A fence
    /// refusal and a refusal `build` decides are reported as themselves; any other failure is the consensus apply's.
    @SuppressWarnings("JBCT-RET-01")
    private Result<Unit> applyFenced(String write, Fn0<Result<LeaderTransaction<AetherKey, AetherValue>>> build) {
        return SliceTargetFence.submit(write, clusterNode::apply, build)
                               .await()
                               .mapError(cause -> refusalOrConsensusFailure(cause, build));
    }

    private static Cause refusalOrConsensusFailure(Cause cause,
                                                   Fn0<Result<LeaderTransaction<AetherKey, AetherValue>>> build) {
        return switch (cause) {
            case SliceTargetFenceError.Contended contended -> lastRefusal(contended, build);
            case SliceTargetFenceError refusal -> refusal;
            case DeploymentError refusal -> refusal;
            default -> DeploymentError.ConsensusFailure.consensusFailure(cause);
        };
    }

    /// `Contended` invites the client to send the request again, which a deployment command must not do. When the last submission was
    /// refused because the command no longer applies, one more build says so, and that is the answer; else only the targets contended.
    private static Cause lastRefusal(SliceTargetFenceError.Contended contended,
                                     Fn0<Result<LeaderTransaction<AetherKey, AetherValue>>> build) {
        return build.apply()
                    .fold(refusal -> refusal,
                          _ -> targetContended(contended.write(),
                                               contended.submissions()));
    }

    private Unit trackCommitted(Deployment deployment) {
        var deploymentId = deployment.deploymentId();

        tracked.put(deploymentId, TrackedDeployment.trackedDeployment(deployment, deploymentValue(deployment)));
        syncWithCommitted(deploymentId);
        log.info("Deployment {} for blueprint {} in state {}",
                 deploymentId,
                 deployment.blueprintId(),
                 deployment.state());

        return Unit.unit();
    }

    /// Brings the tracked entry to the committed record. An entry that already stands for that record is kept: the committed record alone
    /// carries only the canary stages of the strategy config the deployment was started with. The record is read outside the map's lock (the store has its own
    /// monitor, and the restore hook may arrive holding it), so it is read again after the entry is written: whichever thread writes the
    /// entry last also sees the last committed record.
    private Unit syncWithCommitted(String deploymentId) {
        var committed = committedRecord(deploymentId);

        committed.flatMap(value -> trackedFrom(value).option())
                 .onEmpty(() -> tracked.remove(deploymentId))
                 .onPresent(entry -> tracked.merge(deploymentId, entry, TrackedDeployment::unlessSuperseded));

        return committedRecord(deploymentId).equals(committed)
               ? Unit.unit()
               : syncWithCommitted(deploymentId);
    }

    /// An ended deployment is not restored into the map, so its committed record answers for it: a command then fails on the state it found
    /// instead of claiming the deployment does not exist. A record that cannot be read answers with the reason. An active record missing from
    /// the map was neither started nor restored here and is not operable yet.
    private Result<TrackedDeployment> findTracked(String deploymentId) {
        adoptLateStarts();

        return option(tracked.get(deploymentId)).fold(() -> endedDeployment(deploymentId), Result::success);
    }

    private Result<TrackedDeployment> endedDeployment(String deploymentId) {
        return committedDeployment(deploymentId).filter(deploymentNotFound(deploymentId),
                                                        entry -> entry.deployment()
                                                                      .isTerminal());
    }

    @SuppressWarnings("JBCT-RET-01")
    private void restoreState() {
        var beforeCount = tracked.size();

        kvStore.forEach(DeploymentKey.class, DeploymentValue.class, (_, value) -> restoreDeployment(value));
        var restoredCount = tracked.size() - beforeCount;

        if (restoredCount > 0) {
            log.info("Restored {} deployments from KV-Store", restoredCount);
        }
    }

    private Result<TrackedDeployment> committedDeployment(String deploymentId) {
        return committedRecord(deploymentId).toResult(deploymentNotFound(deploymentId))
                              .flatMap(this::trackedFrom);
    }

    private Option<DeploymentValue> committedRecord(String deploymentId) {
        return kvStore.get(DeploymentKey.deploymentKey(deploymentId))
                      .filter(DeploymentValue.class::isInstance)
                      .map(DeploymentValue.class::cast);
    }

    private Result<TrackedDeployment> trackedFrom(DeploymentValue committed) {
        return reconstructDeployment(committed).map(deployment -> TrackedDeployment.trackedDeployment(deployment,
                                                                                                      committed));
    }

    /// The committed record is the authority: a copy this leader held from before a restore is not served in place of one that cannot be
    /// read. That deployment stays addressable by id, and `status` and every operation on it report the reason logged here.
    @SuppressWarnings("JBCT-RET-01")
    private void restoreDeployment(DeploymentValue dv) {
        var isActive = trackedFrom(dv).onFailure(cause -> log.warn("{}",
                                                                   cause.message()))
                                  .fold(_ -> false,
                                        entry -> entry.deployment()
                                                      .isActive());

        if (isActive || tracked.containsKey(dv.deploymentId())) {
            syncWithCommitted(dv.deploymentId());
        }
    }

    /// What a rollback needs to know of a stored deployment.
    private record StoredIdentity(Version oldVersion,
                                  Version newVersion,
                                  DeploymentState state,
                                  DeploymentStrategy strategy,
                                  List<ArtifactBase> artifacts) {
        static StoredIdentity storedIdentity(Version oldVersion,
                                             Version newVersion,
                                             DeploymentState state,
                                             DeploymentStrategy strategy,
                                             List<ArtifactBase> artifacts) {
            return new StoredIdentity(oldVersion, newVersion, state, strategy, artifacts);
        }

        boolean canBeRolledBack() {
            return state.validTransitions()
                        .contains(DeploymentState.ROLLING_BACK);
        }
    }

    /// A stored field that does not parse is corrupt data, not a caller error and not an absent deployment: the failure names the field,
    /// and nothing is replaced by a default.
    private Result<Deployment> reconstructDeployment(DeploymentValue dv) {
        return parseIdentity(dv).flatMap(identity -> withStoredSettings(dv, identity))
                            .mapError(cause -> deploymentUnreadable(dv.deploymentId(),
                                                                    rollbackIdentity(dv).isPresent(),
                                                                    cause));
    }

    /// Present when a rollback of the stored deployment would be carried out, whether or not the rest of the record can be read.
    private static Option<StoredIdentity> rollbackIdentity(DeploymentValue dv) {
        return parseIdentity(dv).option()
                            .filter(StoredIdentity::canBeRolledBack);
    }

    private static Result<StoredIdentity> parseIdentity(DeploymentValue dv) {
        return Result.all(storedField("old version",
                                      dv.oldVersion(),
                                      Version::version),
                          storedField("new version",
                                      dv.newVersion(),
                                      Version::version),
                          storedField("state",
                                      dv.state(),
                                      text -> Result.lift(() -> DeploymentState.valueOf(text))),
                          storedField("strategy",
                                      dv.strategy(),
                                      text -> Result.lift(() -> DeploymentStrategy.valueOf(text))),
                          storedField("artifacts",
                                      dv.artifacts(),
                                      DeploymentManagerImpl::parseArtifacts))
                     .map(StoredIdentity::storedIdentity);
    }

    private Result<Deployment> withStoredSettings(DeploymentValue dv, StoredIdentity identity) {
        return Result.all(parseStrategyConfig(identity.strategy(),
                                              dv),
                          parseRouting(dv),
                          storedField("thresholds",
                                      dv.thresholds(),
                                      DeploymentManagerImpl::parseThresholds),
                          storedField("cleanup policy",
                                      dv.cleanupPolicy(),
                                      text -> Result.lift(() -> CleanupPolicy.valueOf(text))))
                     .map((config, routing, thresholds, cleanupPolicy) -> storedDeployment(dv,
                                                                                           identity,
                                                                                           config,
                                                                                           routing,
                                                                                           thresholds,
                                                                                           cleanupPolicy));
    }

    private Option<Deployment> standIn(DeploymentValue dv) {
        return rollbackIdentity(dv).map(identity -> withStandInSettings(dv, identity));
    }

    /// For the answers to a rollback and a list only, never stored: the traffic split when it is readable, and no stages.
    private Deployment withStandInSettings(DeploymentValue dv, StoredIdentity identity) {
        return storedDeployment(dv,
                                identity,
                                new CanaryConfig(List.of(), CanaryAnalysisConfig.DEFAULT),
                                parseRouting(dv).or(VersionRouting.ALL_OLD),
                                HealthThresholds.DEFAULT,
                                CleanupPolicy.GRACE_PERIOD);
    }

    private Deployment storedDeployment(DeploymentValue dv,
                                        StoredIdentity identity,
                                        StrategyConfig config,
                                        VersionRouting routing,
                                        HealthThresholds thresholds,
                                        CleanupPolicy cleanupPolicy) {
        return new Deployment(dv.deploymentId(),
                              dv.blueprintId(),
                              identity.oldVersion(),
                              identity.newVersion(),
                              identity.state(),
                              identity.strategy(),
                              config,
                              routing,
                              thresholds,
                              cleanupPolicy,
                              identity.artifacts(),
                              committedVersions(identity.artifacts()),
                              dv.newInstances(),
                              dv.createdAt(),
                              dv.updatedAt());
    }

    private static Result<VersionRouting> parseRouting(DeploymentValue dv) {
        return storedField("routing", dv.routing(), VersionRouting::versionRouting);
    }

    private static <T> Result<T> storedField(String field, String text, Fn1<Result<T>, String> parser) {
        return parser.apply(text)
                     .mapError(cause -> unreadableField(field, text, cause));
    }

    private static Cause unreadableField(String field, String text, Cause origin) {
        return Causes.cause("the stored " + field + " '" + text + "' is not valid", Option.some(origin));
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

    private static Result<List<ArtifactBase>> parseArtifacts(String artifactsStr) {
        return Result.allOf(Stream.of(artifactsStr.split(",", -1)).map(String::trim).map(ArtifactBase::artifactBase));
    }

    private static Result<HealthThresholds> parseThresholds(String thresholdsStr) {
        var parts = thresholdsStr.split(":");

        if (parts.length != 3) {
            return THRESHOLDS_FORMAT.result();
        }

        return parseApprovalFlag(parts[2]).flatMap(manualApproval -> parseLimits(parts[0], parts[1], manualApproval));
    }

    /// Only the two texts [#serializeThresholds] writes: anything else read as `false` would turn manual approval off.
    private static Result<Boolean> parseApprovalFlag(String text) {
        return switch (text) {
            case "true" -> Result.success(true);
            case "false" -> Result.success(false);
            default -> THRESHOLDS_FORMAT.result();
        };
    }

    private static Result<HealthThresholds> parseLimits(String errorRate,
                                                        String latencyMillis,
                                                        boolean manualApproval) {
        return Result.lift(() -> HealthThresholds.healthThresholds(Double.parseDouble(errorRate),
                                                                   Long.parseLong(latencyMillis),
                                                                   manualApproval)).flatMap(r -> r);
    }

    private static Result<StrategyConfig> parseStrategyConfig(DeploymentStrategy strategy, DeploymentValue dv) {
        return switch (strategy) {
            case CANARY -> parseCanaryConfig(dv);
            case BLUE_GREEN -> Result.success(new StrategyConfig.BlueGreenConfig(timeSpan(30).seconds()));
            case ROLLING -> Result.success(new StrategyConfig.RollingConfig(false));
        };
    }

    private static Result<StrategyConfig> parseCanaryConfig(DeploymentValue dv) {
        return CanaryStage.risingStages(dv.canaryStagePercents(),
                                        dv.canaryStageMinutes())
                          .flatMap(stages -> CanaryConfig.canaryConfig(stages, CanaryAnalysisConfig.DEFAULT))
                          .map(StrategyConfig.class::cast)
                          .mapError(cause -> unreadableField("canary stages",
                                                             dv.canaryStagePercents()
                                                            + " percent, " + dv.canaryStageMinutes()
                                                            + " minutes",
                                                             cause));
    }

    private boolean containsArtifact(Deployment deployment, ArtifactBase artifactBase) {
        return deployment.artifacts()
                         .stream()
                         .anyMatch(a -> a.equals(artifactBase));
    }
}
