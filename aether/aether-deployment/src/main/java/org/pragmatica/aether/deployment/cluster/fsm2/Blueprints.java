// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import java.util.Map;

import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.AwaitedTarget;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.GoalMode;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.SubmitKind;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.TxDraft;
import org.pragmatica.aether.deployment.cluster.fsm2.TimerId.Kind;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ArtifactJudgmentKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentApplyKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.VersionRoutingKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentApplyValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.VersionRoutingValue;
import org.pragmatica.aether.slice.kvstore.SliceOwnership;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.lang.Option;


/// Blueprint, target and routing intake (spec C2 to C9), the committed-target predicate (R-3.3.5, `CommittedSliceTarget`),
/// and the two reconcile steps that guard the target writes: the awaited-target watch (step 1, #1109) and the intake
/// re-drive (step 2, R-4.1.4).
public sealed interface Blueprints {
    String PLACEMENT_DEFAULT = "CORE_ONLY";
    String AWAITING_TARGET = "slice-start-awaiting-target";
    String DEFERRAL_ENDED = "slice-start-deferral-ended";
    /// The warning code of a refused blueprint and the cause its deployment is closed with.
    String REJECTED = "blueprint-rejected";
    String TARGET_OWNERLESS = "slice-target-ownerless";

    // -- the committed-target predicate ----------------------------------------------------------------------------
    /// `CommittedSliceTarget.permits`: the committed target names this exact version, or, during a rolling update, a
    /// `VersionRoutingKey` names it as the old or the new version. An absent target permits nothing.
    static boolean permits(ClusterModel m, Artifact artifact) {
        var base = artifact.base();
        var version = artifact.version();

        return m.targets.get(base)
                        .map(target -> target.currentVersion()
                                             .equals(version) || routingNames(m, base, version))
                        .or(false);
    }

    /// #2864: the committed target of `artifact` names an owning blueprint that is gone (removed or rolled back, its target not yet
    /// removed).
    static boolean ownerRemoved(ClusterModel m, Artifact artifact) {
        return m.targets.get(artifact.base())
                        .flatMap(SliceTargetValue::owningBlueprint)
                        .map(owner -> !m.blueprints.containsKey(owner))
                        .or(false);
    }

    private static boolean routingNames(ClusterModel m, ArtifactBase base, Version version) {
        return m.routings.get(base)
                         .map(routing -> routing.oldVersion()
                                                .equals(version) || routing.newVersion()
                                                                           .equals(version))
                         .or(false);
    }

    // -- C2, C3, C4: AppBlueprintPut -------------------------------------------------------------------------------
    static ClusterModel onBlueprintPut(ClusterModel m, Ctx ctx, BlueprintId id, AppBlueprintValue value) {
        var expanded = value.blueprint();

        if (!foreignOwners(m, expanded).isEmpty()) {
            return rejected(m, ctx, id, value);
        }

        var put = Routes.classify(m, id, value);

        m.unnotifiedAttempts = m.unnotifiedAttempts.remove(id);
        Indexer.indexBlueprint(m, id, value);
        if (value.registerOnly()) {
            return m;
        }
        // #3389 W1: the routes are drafted in the same drain as the targets, ahead of the goals the targets lead to (the load gate on those goals
        // is `Outbox.goalDraft`'s, a later step of #3389 A2). #3836: `put` is classified above, before `indexBlueprint` replaces the value it is read
        // against; a restore (the rollback re-using the rolled-back attemptId) opens the rows that failure left `Failed`.
        Routes.reconcile(m, ctx, id, put);

        return declare(m, ctx, id, declarable(m, id, expanded).toList(), true);
    }

    /// C2: the slices of `expanded` that a blueprint of another base owns, each with its owner. The same rule as a publish and a rollout start
    /// ([SliceOwnership]), so they and a rebuild agree.
    static Map<ArtifactBase, BlueprintId> foreignOwners(ClusterModel m, ExpandedBlueprint expanded) {
        return SliceOwnership.foreignOwners(expanded, base -> ownerOf(m, base));
    }

    /// The owner the committed target names; without a target, the blueprint whose declaration the mirror holds. A target that names no owner
    /// answers none: nobody knows whose it is, so it refuses no blueprint.
    private static Option<BlueprintId> ownerOf(ClusterModel m, ArtifactBase base) {
        return m.targets.get(base)
                        .map(SliceTargetValue::owningBlueprint)
                        .or(() -> deployingOwner(m, base));
    }

    /// `ownerByBase` holds the blueprint that last indexed the base. A `registerOnly` blueprint deploys nothing, so it owns nothing: behind it
    /// stands any other blueprint that declares the base and deploys it (all of them are versions of one blueprint, C2).
    private static Option<BlueprintId> deployingOwner(ClusterModel m, ArtifactBase base) {
        return m.ownerByBase.get(base)
                            .flatMap(last -> deploys(m, last, base)
                                             ? Option.some(last)
                                             : otherDeployer(m, base));
    }

    private static Option<BlueprintId> otherDeployer(ClusterModel m, ArtifactBase base) {
        return Option.from(m.blueprints.keys()
                                       .stream()
                                       .filter(id -> deploys(m, id, base))
                                       .min(Comparator.comparing(BlueprintId::asString)));
    }

    private static boolean deploys(ClusterModel m, BlueprintId id, ArtifactBase base) {
        return m.blueprints.get(id)
                           .filter(value -> !value.registerOnly())
                           .map(value -> value.blueprint()
                                              .loadOrder()
                                              .stream()
                                              .map(ResolvedSlice::artifact)
                                              .anyMatch(artifact -> artifact.base()
                                                                            .equals(base) && indexed(m, artifact, id)))
                           .or(false);
    }

    private static boolean indexed(ClusterModel m, Artifact artifact, BlueprintId id) {
        return Idx.members(m.blueprintsByArtifact, artifact).contains(id);
    }

    /// The mirror holds the record of `id` without its slices ([Indexer#indexRefused]): it declares a slice another blueprint owns, so it claims
    /// nothing, deploys nothing and declares no route. It stays so until it is published again, or a target names it as the owner.
    static boolean isRefused(ClusterModel m, BlueprintId id) {
        return m.blueprints.get(id)
                           .map(value -> value.blueprint()
                                              .loadOrder()
                                              .stream()
                                              .anyMatch(slice -> !indexed(m,
                                                                          slice.artifact(),
                                                                          id)))
                           .or(false);
    }

    /// A blueprint the mirror already holds with its slices keeps them: they run, and the committed targets name it.
    private static ClusterModel rejected(ClusterModel m, Ctx ctx, BlueprintId id, AppBlueprintValue value) {
        warnRejected(m, ctx, id, value);

        return m.blueprints.containsKey(id) && !isRefused(m, id)
               ? m
               : Indexer.indexRefused(m, id, value);
    }

    private static ClusterModel warnRejected(ClusterModel m, Ctx ctx, BlueprintId id, AppBlueprintValue value) {
        ctx.warn(REJECTED,
                 id.asString(),
                 "Blueprint '" + id.asString()
                + "' rejected: slices already owned by another blueprint: " + foreignOwners(m, value.blueprint()));

        return m;
    }

    // -- admission without a notification: the rebuild and a refusal reindex ---------------------------------------
    /// The rule of C2 for a blueprint read from the committed state. A refusal that is already closed is read from its outcome record: with the
    /// apply record gone, nothing else tells it from a blueprint that deployed long ago.
    static ClusterModel admit(ClusterModel m, BlueprintId id, AppBlueprintValue value) {
        return refusalCommitted(m, id, value) || !foreignOwners(m, value.blueprint()).isEmpty()
               ? Indexer.indexRefused(m, id, value)
               : Indexer.indexBlueprint(m, id, value);
    }

    private static boolean refusalCommitted(ClusterModel m, BlueprintId id, AppBlueprintValue value) {
        return m.outcomes.get(id)
                         .filter(outcome -> outcome.describesAttempt(value.attemptId()))
                         .filter(outcome -> REJECTED.equals(outcome.cause()))
                         .isPresent() && !ownsTarget(m, id, value.blueprint());
    }

    private static boolean ownsTarget(ClusterModel m, BlueprintId id, ExpandedBlueprint expanded) {
        return expanded.loadOrder()
                       .stream()
                       .anyMatch(slice -> m.targets.get(slice.artifact().base())
                                                   .map(target -> SliceOwnership.mayRemove(target, id))
                                                   .or(false));
    }

    /// The order in which a rebuild admits the blueprints: by the time their apply opened, then by id, never the order they are read in. A
    /// blueprint without an apply record comes last: the targets it committed name it, and a slice without a target belongs to the blueprint
    /// that is deploying it.
    static Comparator<BlueprintId> admissionOrder(ClusterModel m) {
        return Comparator.comparingLong((BlueprintId id) -> openedAt(m, id)).thenComparing(BlueprintId::asString);
    }

    private static long openedAt(ClusterModel m, BlueprintId id) {
        return m.applies.get(id)
                        .map(DeploymentApplyValue::openedAt)
                        .or(Long.MAX_VALUE);
    }

    /// The rebuild tells the operator of a refusal that is still to be closed; [#redrive] closes it.
    static ClusterModel warnRefusedApplies(ClusterModel m, Ctx ctx) {
        m.blueprints.entries()
                    .stream()
                    .filter(entry -> hasRefusedApply(m,
                                                     entry.getKey()))
                    .sorted(Comparator.comparing(entry -> entry.getKey()
                                                               .asString()))
                    .forEach(entry -> warnRejected(m,
                                                   ctx,
                                                   entry.getKey(),
                                                   entry.getValue()));

        return m;
    }

    /// The rebuild tells the operator of each committed target that names no owner: no blueprint may change or remove it.
    static ClusterModel warnOwnerlessTargets(ClusterModel m, Ctx ctx) {
        m.targets.entries()
                 .stream()
                 .filter(entry -> entry.getValue()
                                       .owningBlueprint()
                                       .isEmpty())
                 .map(entry -> entry.getKey()
                                    .asString())
                 .sorted()
                 .forEach(slice -> warnOwnerless(ctx, slice));

        return m;
    }

    private static Ctx warnOwnerless(Ctx ctx, String slice) {
        return ctx.warn(TARGET_OWNERLESS,
                        slice,
                        "The target of slice " + slice
                       + " names no owning blueprint, so it is left as it is and a blueprint that declares the slice is refused. The only way out is to recreate the cluster.");
    }

    /// The open apply belongs to the refused record: the apply of a republish is notified before its blueprint and is not refused by the old one.
    private static boolean hasRefusedApply(ClusterModel m, BlueprintId id) {
        return hasOpenApply(m, id)
               && isRefused(m, id)
               && m.applies.get(id)
                           .map(DeploymentApplyValue::attemptId)
                           .equals(Option.some(Outcomes.attemptOf(m, id)));
    }

    private static List<String> foreignSlices(ClusterModel m, BlueprintId id) {
        return m.blueprints.get(id)
                           .map(value -> foreignOwners(m,
                                                       value.blueprint()))
                           .or(Map.of())
                           .keySet()
                           .stream()
                           .map(ArtifactBase::asString)
                           .toList();
    }

    /// A rollout may start a refused blueprint once the owner of its slices is gone; the target it commits names the blueprint.
    private static ClusterModel admitOwner(ClusterModel m, SliceTargetValue target) {
        target.owningBlueprint()
              .filter(id -> isRefused(m, id))
              .flatMap(m.blueprints::get)
              .onPresent(value -> admit(m,
                                        value.blueprint().id(),
                                        value));

        return m;
    }

    /// C4: the target of each of `slices`, in one transaction, plus the judgment removes of a republish (NT-27). A re-drive
    /// (`republish == false`) repeats the targets and leaves the judgments alone: a permanent failure survives it. The callers leave out
    /// the slices whose target `id` may not write ([#declarable], [#redeclarable]).
    private static ClusterModel declare(ClusterModel m,
                                        Ctx ctx,
                                        BlueprintId id,
                                        List<ResolvedSlice> slices,
                                        boolean republish) {
        var mutations = new ArrayList<KVCommand.Mutation<AetherKey, AetherValue>>();

        slices.forEach(slice -> mutations.addAll(declareSlice(m, ctx, id, slice, republish)));

        return submitTargets(m, id, mutations);
    }

    /// The slices of `expanded` whose target `id` may write: there is none, or it names a version of the same blueprint. A target that names no
    /// owner is never claimed by a declaration, whatever version it runs.
    private static Stream<ResolvedSlice> declarable(ClusterModel m, BlueprintId id, ExpandedBlueprint expanded) {
        return expanded.loadOrder()
                       .stream()
                       .filter(slice -> mayWriteTarget(m,
                                                       id,
                                                       slice.artifact().base()));
    }

    /// The slices a re-drive may repeat: a rollout decides the target of its slice, and the open apply of the replaced version would put that
    /// version back.
    private static Stream<ResolvedSlice> redeclarable(ClusterModel m, BlueprintId id, ExpandedBlueprint expanded) {
        return declarable(m, id, expanded).filter(slice -> !m.routings.containsKey(slice.artifact().base()));
    }

    private static boolean mayWriteTarget(ClusterModel m, BlueprintId id, ArtifactBase base) {
        return m.targets.get(base)
                        .map(target -> SliceOwnership.mayChange(target, id))
                        .or(true);
    }

    /// CF-5 (#2759): a target batch commits only while its owner blueprint is still the value the mirror held when the batch was sent. The
    /// witness makes a put that would land after the blueprint's delete (or after a republish) a refusal by the applier, in any commit
    /// order and across a leader change (plan D.9). A put that commits before the delete is removed by the delete's removal batch only
    /// if that batch commits; a removal batch lost with its leader's term leaves an orphan target until CF-8's reconcile step.
    private static ClusterModel submitTargets(ClusterModel m,
                                              BlueprintId owner,
                                              List<KVCommand.Mutation<AetherKey, AetherValue>> mutations) {
        return mutations.isEmpty()
               ? m
               : Outbox.direct(m,
                               TxDraft.draft(SubmitKind.TARGETS,
                                             mutations.getFirst().key(),
                                             mutations)
                                      .withGuards(List.of(ownerWitness(m, owner))));
    }

    /// The owner blueprint at the value the mirror holds when the batch is built. On the awaited-target re-send (`watch` ->
    /// `submitTargets`) that is the mirror's value at re-send time, not the declaration's; the two differ only after a change that does
    /// not re-declare (registerOnly, or a republish C2 rejected).
    static KVCommand.ReadWitness<AetherKey> ownerWitness(ClusterModel m, BlueprintId owner) {
        return new KVCommand.ReadWitness<>(new AppBlueprintKey(owner),
                                           m.blueprints.get(owner).map(value -> (Object) value));
    }

    /// One declared slice: its target is recorded as in flight and put; a republish drops the artifact's judgment in the same
    /// transaction (G-R.1: one batch), so a refused batch cannot leave the mark erased without the republish.
    private static List<KVCommand.Mutation<AetherKey, AetherValue>> declareSlice(ClusterModel m,
                                                                                 Ctx ctx,
                                                                                 BlueprintId id,
                                                                                 ResolvedSlice slice,
                                                                                 boolean republish) {
        var target = declaredTarget(m, ctx, id, slice);
        var base = slice.artifact().base();

        m.pendingTargetPuts = m.pendingTargetPuts.put(base, target);

        return republish
               ? Stream.concat(Stream.of(targetPut(m, base, target)),
                               judgmentRemoval(m,
                                               slice.artifact()).stream())
                       .toList()
               : List.of(targetPut(m, base, target));
    }

    private static ClusterModel submitAll(ClusterModel m,
                                          SubmitKind kind,
                                          AetherKey key,
                                          List<KVCommand.Mutation<AetherKey, AetherValue>> mutations) {
        return mutations.isEmpty()
               ? m
               : Outbox.direct(m, TxDraft.draft(kind, key, mutations));
    }

    /// The removal of the artifact's committed judgment, at its exact value.
    static Option<KVCommand.Mutation<AetherKey, AetherValue>> judgmentRemoval(ClusterModel m, Artifact artifact) {
        return m.judgments.get(artifact)
                          .map(judgment -> new KVCommand.Mutation<AetherKey, AetherValue>(new ArtifactJudgmentKey(artifact),
                                                                                          Option.some((AetherValue) judgment),
                                                                                          Option.none()));
    }

    private static KVCommand.Mutation<AetherKey, AetherValue> targetPut(ClusterModel m,
                                                                        ArtifactBase base,
                                                                        SliceTargetValue target) {
        return new KVCommand.Mutation<>(new SliceTargetKey(base),
                                        m.targets.get(base).map(v -> (AetherValue) v),
                                        Option.some((AetherValue) target));
    }

    /// The target a publish proposes: the committed value re-declared by the blueprint when one exists, so the placement
    /// the blueprint cannot express and the scale the slice runs at survive (#983); a fresh value with the declared
    /// count and the default placement otherwise. Pure: `updatedAt` is the step's wall clock.
    static SliceTargetValue declaredTarget(ClusterModel m, Ctx ctx, BlueprintId owner, ResolvedSlice slice) {
        var artifact = slice.artifact();
        var some = Option.some(owner);

        return m.targets.get(artifact.base())
                        .map(committed -> redeclared(committed, ctx, artifact, slice, some))
                        .or(() -> new SliceTargetValue(artifact.version(),
                                                       slice.instances(),
                                                       slice.minAvailable(),
                                                       some,
                                                       PLACEMENT_DEFAULT,
                                                       ctx.nowMs(),
                                                       slice.maxInstances(),
                                                       slice.scaleUpThreshold(),
                                                       slice.scaleDownThreshold()));
    }

    /// The carried count is clamped into the new bounds `[minAvailable, maxInstances]`; where they contradict, the minimum wins.
    private static SliceTargetValue redeclared(SliceTargetValue committed,
                                               Ctx ctx,
                                               Artifact artifact,
                                               ResolvedSlice slice,
                                               Option<BlueprintId> owner) {
        var cappedAtMax = slice.maxInstances()
                               .map(max -> Math.min(committed.targetInstances(),
                                                    max))
                               .or(committed.targetInstances());

        return new SliceTargetValue(artifact.version(),
                                    Math.max(slice.minAvailable(), cappedAtMax),
                                    slice.minAvailable(),
                                    owner,
                                    committed.placement(),
                                    ctx.nowMs(),
                                    slice.maxInstances(),
                                    slice.scaleUpThreshold(),
                                    slice.scaleDownThreshold());
    }

    // -- C8, C9: AppBlueprintRemove --------------------------------------------------------------------------------
    static ClusterModel onBlueprintRemove(ClusterModel m, Ctx ctx, BlueprintId id) {
        return m.blueprints.get(id)
                           .fold(() -> m,
                                 removed -> removeKnown(m,
                                                        ctx,
                                                        id,
                                                        removed.blueprint()));
    }

    private static ClusterModel removeKnown(ClusterModel m, Ctx ctx, BlueprintId id, ExpandedBlueprint expanded) {
        if (expanded.loadOrder().stream().anyMatch(slice -> updating(m, id, slice.artifact()))) {
            ctx.warn("blueprint-delete-refused",
                     id.asString(),
                     "Cannot delete blueprint '" + id.asString() + "': a rolling update is active");

            return m;
        }

        var owned = ownedSlices(m, id, expanded);

        dropPendingTargets(m, id, expanded);

        return removeOwned(m, ctx, id, owned);
    }

    /// A rolling update of `id`'s own slice runs between two versions and this is one of them. Both blueprints are refused, whichever of them the
    /// target names. The routing of a slice another blueprint owns does not hold `id` back.
    private static boolean updating(ClusterModel m, BlueprintId id, Artifact artifact) {
        return routingNames(m, artifact.base(), artifact.version()) && m.targets.get(artifact.base())
                                                                                .map(target -> SliceOwnership.mayChange(target,
                                                                                                                        id))
                                                                                .or(false);
    }

    private static List<ResolvedSlice> ownedSlices(ClusterModel m, BlueprintId id, ExpandedBlueprint expanded) {
        return expanded.loadOrder()
                       .stream()
                       .filter(slice -> owns(m,
                                             id,
                                             slice.artifact().base()))
                       .toList();
    }

    /// The slice goes with `id` only when its committed target names `id` and no put of another version is in flight. An in-flight put of `id`
    /// alone is not enough: it is refused once `id` is gone, and the committed target still runs the version another blueprint declares.
    /// Without a committed target the in-flight put decides, and without either the indexed owner.
    private static boolean owns(ClusterModel m, BlueprintId id, ArtifactBase base) {
        var pendingNamesId = m.pendingTargetPuts.get(base).map(pending -> SliceOwnership.mayRemove(pending, id));

        return m.targets.get(base)
                        .map(target -> pendingNamesId.or(true) && SliceOwnership.mayRemove(target, id))
                        .or(() -> pendingNamesId.or(() -> indexedOwner(m, id, base)));
    }

    private static boolean indexedOwner(ClusterModel m, BlueprintId id, ArtifactBase base) {
        return m.ownerByBase.get(base)
                            .map(id::equals)
                            .or(false);
    }

    /// The in-flight puts that name `id` end with it: their owner is gone, so they are refused or never sent again.
    private static void dropPendingTargets(ClusterModel m, BlueprintId id, ExpandedBlueprint expanded) {
        expanded.loadOrder()
                .stream()
                .map(slice -> slice.artifact()
                                   .base())
                .filter(base -> m.pendingTargetPuts.get(base)
                                                   .map(pending -> SliceOwnership.mayRemove(pending, id))
                                                   .or(false))
                .forEach(base -> m.pendingTargetPuts = m.pendingTargetPuts.remove(base));
    }

    private static ClusterModel removeOwned(ClusterModel m, Ctx ctx, BlueprintId id, List<ResolvedSlice> owned) {
        var mutations = new ArrayList<KVCommand.Mutation<AetherKey, AetherValue>>();

        Indexer.removeBlueprint(m, id);
        // #3389 W4: the blueprint is gone from the model, so the diff removes every row it owns.
        Routes.reconcile(m, ctx, id);
        owned.forEach(slice -> removeSlice(m, ctx, slice, mutations));
        m.applies.get(id)
                 .onPresent(apply -> mutations.add(new KVCommand.Mutation<>(new DeploymentApplyKey(id),
                                                                            Option.some((AetherValue) apply),
                                                                            Option.none())));
        // The draft is keyed by the blueprint, so a refused removal still knows whose targets it may remove when it is derived again.
        submitAll(m, SubmitKind.BLUEPRINT_REMOVAL, new AppBlueprintKey(id), mutations);

        return Lifecycle.schedule(m,
                                  ctx,
                                  TimerId.timerId(Kind.RECONCILE, "blueprint-removed:" + id.asString()),
                                  5_000L);
    }

    /// One slice of a removed blueprint: its instances and its judgment go; its committed target is removed. Its in-flight target is gone already
    /// ([#dropPendingTargets]).
    private static ClusterModel removeSlice(ClusterModel m,
                                            Ctx ctx,
                                            ResolvedSlice slice,
                                            List<KVCommand.Mutation<AetherKey, AetherValue>> mutations) {
        var base = slice.artifact().base();

        deallocateAll(m, ctx, base, "blueprint-removed");
        judgmentRemoval(m, slice.artifact()).onPresent(mutations::add);
        m.targets.get(base)
                 .onPresent(target -> mutations.add(new KVCommand.Mutation<>(new SliceTargetKey(base),
                                                                             Option.some((AetherValue) target),
                                                                             Option.none())));

        return m;
    }

    // -- C5, C6: SliceTarget ---------------------------------------------------------------------------------------
    static ClusterModel onTargetPut(ClusterModel m, Ctx ctx, SliceTargetKey key, SliceTargetValue value) {
        var base = key.artifactBase();

        Indexer.indexTarget(m, key, value);
        admitOwner(m, value);
        m.pendingTargetPuts.get(base)
                           .filter(pending -> pending.currentVersion()
                                                     .equals(value.currentVersion()))
                           .onPresent(_ -> m.pendingTargetPuts = m.pendingTargetPuts.remove(base));
        endAwaited(m,
                   ctx,
                   base.withVersion(value.currentVersion()),
                   "the committed target now names it");
        if (!m.routings.containsKey(base)) {
            otherVersions(m, base, value.currentVersion()).forEach(old -> deallocate(m, ctx, old, "superseded-version"));
        }

        return Reconcile.request(m, ctx);
    }

    /// C6: drop the target, the view entries and the pending put (NT-11: nothing is resubmitted after a foreign remove).
    static ClusterModel onTargetRemove(ClusterModel m, Ctx ctx, SliceTargetKey key) {
        var base = key.artifactBase();

        Indexer.removeTarget(m, key);
        m.pendingTargetPuts = m.pendingTargetPuts.remove(base);
        Idx.members(m.versionsByBase, base)
           .toList()
           .forEach(artifact -> endAwaited(m, ctx, artifact, "the target was removed"));
        m.awaitedTargets.keys()
                        .stream()
                        .filter(artifact -> artifact.base()
                                                    .equals(base))
                        .forEach(artifact -> endAwaited(m, ctx, artifact, "the target was removed"));
        deallocateAll(m, ctx, base, "target-removed");
        Placement.closeReported(m,
                                ctx,
                                base,
                                Recoveries.gone(base.asString(), "the target was removed"));
        Placement.closeEmptyAudience(m,
                                     ctx,
                                     base,
                                     Recoveries.gone(base.asString(), "the target was removed"));
        Failures.closeReported(m,
                               ctx,
                               base,
                               Recoveries.gone(base.asString(), "the target was removed"));

        return Reconcile.request(m, ctx);
    }

    // -- C7: VersionRouting ----------------------------------------------------------------------------------------
    static ClusterModel onRoutingPut(ClusterModel m, Ctx ctx, VersionRoutingKey key, VersionRoutingValue value) {
        Indexer.indexRouting(m, key, value);

        return Reconcile.request(m, ctx);
    }

    /// The rolling update is complete: every version of the base that is not the target's is deallocated (NT-12).
    static ClusterModel onRoutingRemove(ClusterModel m, Ctx ctx, VersionRoutingKey key) {
        var base = key.artifactBase();

        Indexer.removeRouting(m, key);
        m.targets.get(base)
                 .onPresent(target -> otherVersions(m,
                                                    base,
                                                    target.currentVersion()).forEach(old -> deallocate(m,
                                                                                                       ctx,
                                                                                                       old,
                                                                                                       "rolling-update-complete")));

        return Reconcile.request(m, ctx);
    }

    // -- deallocation ----------------------------------------------------------------------------------------------
    private static List<Artifact> otherVersions(ClusterModel m, ArtifactBase base, Version keep) {
        return Idx.members(m.versionsByBase, base)
                  .toList()
                  .stream()
                  .filter(artifact -> !artifact.version()
                                               .equals(keep))
                  .sorted(Comparator.comparing(Artifact::asString))
                  .toList();
    }

    /// Every instance of every version of the base gets goal UNLOADED.
    static ClusterModel deallocateAll(ClusterModel m, Ctx ctx, ArtifactBase base, String why) {
        Idx.members(m.versionsByBase, base)
           .toList()
           .stream()
           .sorted(Comparator.comparing(Artifact::asString))
           .forEach(artifact -> deallocate(m, ctx, artifact, why));

        return m;
    }

    /// Goal UNLOADED, at a fresh generation, for every instance of `artifact` that is not already heading there.
    static ClusterModel deallocate(ClusterModel m, Ctx ctx, Artifact artifact, String why) {
        Rows.allInstances(m, artifact).forEach(pair -> Outbox.goal(m,
                                                                   pair,
                                                                   SliceGoal.UNLOADED,
                                                                   GoalMode.FRESH,
                                                                   Option.none(),
                                                                   why));

        return m;
    }

    // -- step 1: the awaited-target watch (#1109, B-036) ------------------------------------------------------------
    /// A target put that has not committed is watched. Once the artifact has waited for the bound, the operator is told
    /// once, and the put is re-submitted at most once per bound while the blueprint is still desired (6.2: 1 per 2 min).
    /// A put whose target committed, or whose blueprint is gone, is forgotten and the wait ends. So is a put over a target that committed
    /// meanwhile and that its blueprint may not change: a re-send expects the target the mirror holds now, so it would replace it.
    static ClusterModel sweepAwaited(ClusterModel m, Ctx ctx) {
        var bound = ctx.settings().timing().awaitedTarget();

        m.pendingTargetPuts.entries()
                           .stream()
                           .sorted(Comparator.comparing(entry -> entry.getKey()
                                                                      .toString()))
                           .forEach(entry -> watch(m,
                                                   ctx,
                                                   entry.getKey(),
                                                   entry.getValue(),
                                                   bound));

        return m;
    }

    private static ClusterModel watch(ClusterModel m,
                                      Ctx ctx,
                                      ArtifactBase base,
                                      SliceTargetValue pending,
                                      long bound) {
        var artifact = base.withVersion(pending.currentVersion());

        if (permits(m, artifact) || !m.blueprintsByArtifact.containsKey(artifact) || !ownerPublished(m, pending)) {
            return forgetPending(m,
                                 ctx,
                                 artifact,
                                 permits(m, artifact)
                                 ? "the committed target now names it"
                                 : "the blueprint is no longer desired");
        }

        if (!ownerMayWriteTarget(m, base, pending)) {
            return forgetPending(m, ctx, artifact, "the committed target does not name its blueprint");
        }

        var existing = m.awaitedTargets.get(artifact).or(new AwaitedTarget(ctx.nowMs(), false, ctx.nowMs()));
        var due = ctx.nowMs() - existing.sinceMs() >= bound;
        var warn = due && !existing.warned();
        var resubmit = due && ctx.nowMs() - existing.lastResubmitMs() >= bound;

        m.awaitedTargets = m.awaitedTargets.put(artifact,
                                                new AwaitedTarget(existing.sinceMs(),
                                                                  existing.warned() || warn,
                                                                  resubmit
                                                                  ? ctx.nowMs()
                                                                  : existing.lastResubmitMs()));
        if (warn) {
            ctx.warn(AWAITING_TARGET,
                     artifact.asString(),
                     "Leader " + ctx.self().id()
                    + " has awaited a committed SliceTarget for " + artifact.asString()
                    + " for " + (ctx.nowMs() - existing.sinceMs())
                    + " ms");
        }

        if (resubmit) {
            pending.owningBlueprint().onPresent(owner -> submitTargets(m, owner, List.of(targetPut(m, base, pending))));
        }

        return m;
    }

    /// The blueprint that declared the pending put is still published: a re-send is witnessed on it (CF-5), so a put whose owner is
    /// gone is not re-sent at all.
    private static boolean ownerPublished(ClusterModel m, SliceTargetValue pending) {
        return pending.owningBlueprint()
                      .filter(m.blueprints::containsKey)
                      .isPresent();
    }

    private static boolean ownerMayWriteTarget(ClusterModel m, ArtifactBase base, SliceTargetValue pending) {
        return pending.owningBlueprint()
                      .filter(owner -> mayWriteTarget(m, owner, base))
                      .isPresent();
    }

    private static ClusterModel forgetPending(ClusterModel m, Ctx ctx, Artifact artifact, String why) {
        endAwaited(m, ctx, artifact, why);
        m.pendingTargetPuts = m.pendingTargetPuts.remove(artifact.base());

        return m;
    }

    private static ClusterModel endAwaited(ClusterModel m, Ctx ctx, Artifact artifact, String why) {
        m.awaitedTargets.get(artifact).onPresent(awaited -> finishWait(m, ctx, artifact, awaited, why));

        return m;
    }

    private static ClusterModel finishWait(ClusterModel m,
                                           Ctx ctx,
                                           Artifact artifact,
                                           AwaitedTarget awaited,
                                           String why) {
        m.awaitedTargets = m.awaitedTargets.remove(artifact);
        if (awaited.warned()) {
            ctx.warn(DEFERRAL_ENDED,
                     artifact.asString(),
                     "Leader " + ctx.self().id()
                    + " no longer awaits a committed SliceTarget for " + artifact.asString()
                    + ": " + why);
        }

        return m;
    }

    // -- step 2: the intake re-drive (R-4.1.4, NT-83) ----------------------------------------------------------------
    /// R-2.7: an apply is open while its record exists and no terminal outcome for that attempt is committed.
    static boolean isOpen(ClusterModel m, BlueprintId id, DeploymentApplyValue apply) {
        return m.outcomes.get(id)
                         .filter(outcome -> outcome.describesAttempt(apply.attemptId()))
                         .map(outcome -> outcome.status() == DeploymentOutcomeStatus.IN_PROGRESS)
                         .or(true);
    }

    /// An open apply whose blueprint is committed but whose targets are not all committed gets C4's batch again, at most
    /// once per bound per blueprint. The open apply of a refused blueprint is closed instead.
    static ClusterModel redrive(ClusterModel m, Ctx ctx) {
        var bound = ctx.settings().timing().awaitedTarget() * 1_000_000L;

        m.applies.entries()
                 .stream()
                 .sorted(Comparator.comparing(entry -> entry.getKey()
                                                            .asString()))
                 .filter(entry -> isOpen(m,
                                         entry.getKey(),
                                         entry.getValue()))
                 .forEach(entry -> redriveOne(m,
                                              ctx,
                                              entry.getKey(),
                                              entry.getValue(),
                                              bound));

        return m;
    }

    private static ClusterModel redriveOne(ClusterModel m,
                                           Ctx ctx,
                                           BlueprintId id,
                                           DeploymentApplyValue apply,
                                           long boundNs) {
        if (hasRefusedApply(m, id)) {
            return Outcomes.fail(m, ctx, id, foreignSlices(m, id), REJECTED);
        }

        var throttled = m.redriveAt.get(id).map(at -> ctx.monoNs() - at < boundNs).or(false);

        if (!throttled) {
            m.blueprints.get(id)
                        .filter(value -> !value.registerOnly())
                        .map(AppBlueprintValue::blueprint)
                        .filter(expanded -> hasUncommittedTarget(m, id, expanded))
                        .onPresent(expanded -> redeclare(m, ctx, id, expanded));
        }

        return m;
    }

    /// A slice needs the batch again when its target is neither committed nor in flight. The first declaration's put is in flight until it
    /// commits, is refused (then the awaited-target sweep re-sends it at its bound, 6.2) or is dropped unsent ([#releaseUnsent]); without
    /// the in-flight conjunct the first reconcile after a publish re-submits the batch the declaration just sent (P3-G, G1). A slice the batch
    /// leaves out never needs it.
    private static boolean hasUncommittedTarget(ClusterModel m, BlueprintId id, ExpandedBlueprint expanded) {
        return redeclarable(m, id, expanded).anyMatch(slice -> !m.targets.get(slice.artifact().base())
                                                                         .map(target -> target.currentVersion()
                                                                                              .equals(slice.artifact()
                                                                                                           .version()))
                                                                         .or(false) && !inFlight(m, slice.artifact()));
    }

    /// A put for the artifact's base is in flight, of any version. The key is the base, not the version: a second put on the same
    /// `SliceTargetKey`, built from the same mirror, expects the same committed value as the one in flight, so at most one of the two can
    /// be accepted; re-driving another version while one is in flight only adds a refused round. Once the put in flight settles, the
    /// re-drive judges the committed target afresh.
    private static boolean inFlight(ClusterModel m, Artifact artifact) {
        return m.pendingTargetPuts.containsKey(artifact.base());
    }

    /// A draft that is dropped without being sent (suspension), fails, or expires no longer holds its target puts in flight, so the next
    /// reconcile re-drives an open apply at once instead of at the awaited-target bound (G1). Only a pending put this draft carries, at its
    /// exact value, is released: an entry a newer declaration has replaced is kept, and a draft of another kind carries no pending put.
    /// A put whose base no open apply owns is kept: nothing would re-drive it, and the awaited-target watch re-sends it at its bound (NT-11).
    static ClusterModel releaseUnsent(ClusterModel m, TxDraft draft) {
        draft.mutations().forEach(mutation -> releaseTarget(m, mutation));

        return m;
    }

    private static ClusterModel releaseTarget(ClusterModel m, KVCommand.Mutation<AetherKey, AetherValue> mutation) {
        if (mutation.key() instanceof SliceTargetKey key) {
            m.pendingTargetPuts.get(key.artifactBase())
                               .filter(pending -> mutation.replacement()
                                                          .equals(Option.some((AetherValue) pending)))
                               .filter(_ -> reDriven(m,
                                                     key.artifactBase()))
                               .onPresent(_ -> m.pendingTargetPuts = m.pendingTargetPuts.remove(key.artifactBase()));
        }

        return m;
    }

    /// The blueprint that owns the base has an open apply, so the intake re-drive (R-4.1.4) re-sends the batch once the put is released.
    private static boolean reDriven(ClusterModel m, ArtifactBase base) {
        return m.ownerByBase.get(base)
                            .filter(id -> hasOpenApply(m, id))
                            .isPresent();
    }

    private static boolean hasOpenApply(ClusterModel m, BlueprintId id) {
        return m.applies.get(id)
                        .filter(apply -> isOpen(m, id, apply))
                        .isPresent();
    }

    private static ClusterModel redeclare(ClusterModel m, Ctx ctx, BlueprintId id, ExpandedBlueprint expanded) {
        m.redriveAt = m.redriveAt.put(id, ctx.monoNs());
        declare(m, ctx, id, redeclarable(m, id, expanded).toList(), false);

        return m;
    }

    record unused() implements Blueprints {}
}
