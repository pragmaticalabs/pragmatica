// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.stream.Stream;
import java.util.Map;
import java.util.function.Predicate;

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
import org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactJudgmentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentApplyValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.VersionRoutingValue;
import org.pragmatica.aether.slice.kvstore.OpenApply;
import org.pragmatica.aether.slice.kvstore.SliceOwnership;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.aether.slice.kvstore.SliceOwnership.PUBLISH_ORDER;


/// Blueprint, target and routing intake (spec C2 to C9), the committed-target predicate (R-3.3.5, `CommittedSliceTarget`),
/// and the two reconcile steps that guard the target writes: the awaited-target watch (step 1, #1109) and the intake
/// re-drive (step 2, R-4.1.4).
public sealed interface Blueprints {
    String PLACEMENT_DEFAULT = "CORE_ONLY";
    String AWAITING_TARGET = "slice-start-awaiting-target";
    String TAKEN_ROLLBACK = "rollback-slice-taken";
    String DROPPED_TARGET = "rollout-dropped-target";
    String DEFERRAL_ENDED = "slice-start-deferral-ended";
    /// The warning code of a refused blueprint and the cause its deployment is closed with.
    String REJECTED = "blueprint-rejected";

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
                        .map(SliceTargetValue::owningBlueprint)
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
        var put = Routes.classify(m, id, value);

        if (put == Routes.Put.ACTIVATED) {
            return Routes.reconcile(Indexer.indexBlueprint(m, id, value), ctx, id, put);
        }

        var restored = restored(m, id, value, put);
        // A restored version lost no more than the slices another blueprint took meanwhile: the rollback left those as they are.
        if (!restored && conflictingOwner(m, value).isPresent()) {
            return rejected(m, ctx, id, value);
        }

        var slices = declared(expanded);

        m.unnotifiedAttempts = m.unnotifiedAttempts.remove(id);
        m.refusedPublishes = m.refusedPublishes.remove(id);
        Indexer.indexBlueprint(m, id, value);
        if (value.registerOnly()) {
            return m;
        }
        // #3389 W1: the routes are drafted in the same drain as the targets, ahead of the goals the targets lead to (the load gate on those goals
        // is `Outbox.goalDraft`'s, a later step of #3389 A2). #3836: `put` is classified above, before `indexBlueprint` replaces the value it is read
        // against; a restore (the rollback re-using the rolled-back attemptId) opens the rows that failure left `Failed`.
        Routes.reconcile(m, ctx, id, put);

        return restored
               ? declareRestored(m, id, slices)
               : declare(m, ctx, id, slices, true);
    }

    /// The put is a rollback's restore, also of a blueprint deleted meanwhile: its attempt has ended, and a publish brings a new one. A delete
    /// that took the outcome along leaves the apply that recorded the value as its previous one; the rollback removes that apply after this put.
    private static boolean restored(ClusterModel m, BlueprintId id, AppBlueprintValue value, Routes.Put put) {
        return put == Routes.Put.RESTORED || Outcomes.isPreviousOfAnApply(m, value) || m.outcomes.get(id)
                                                                                                 .filter(outcome -> outcome.describesAttempt(value.attemptId()))
                                                                                                 .filter(outcome -> outcome.status() != DeploymentOutcomeStatus.IN_PROGRESS)
                                                                                                 .isPresent();
    }

    /// #4534: the targets a rollback gives back in its own transaction, so a leader lost right after the commit leaves every slice its target. The
    /// record the publish took decides: each slice goes back to the version and the owner it had then, and one that had none, or whose owner is
    /// gone, loses its target. A slice another application took meanwhile stays with it. Every mutation expects the committed value, an absent
    /// target included, so a target that moved refuses the rollback, and it is decided anew.
    static List<KVCommand.Mutation<AetherKey, AetherValue>> rollbackTargets(ClusterModel m,
                                                                            Ctx ctx,
                                                                            DeploymentApplyValue apply,
                                                                            AppBlueprintValue previous) {
        return recordedSlices(apply).filter(recorded -> !reportedTaken(m, ctx, previous, recorded))
                             .flatMap(recorded -> rollbackTarget(m, ctx, apply, previous, recorded).stream())
                             .toList();
    }

    /// The judgments of the slices [#rollbackTargets] gives back, also to an owner whose row the rollback does not write. They go in the same
    /// transaction: a permanent mark left behind stops the placement of the slice, and no open apply is left that would remove it. A mark queued
    /// in this drain commits in a transaction of its own ahead of this one, so the rollback expects it: it never commits before its mark.
    static List<KVCommand.Mutation<AetherKey, AetherValue>> rollbackJudgments(ClusterModel m,
                                                                              DeploymentApplyValue apply,
                                                                              AppBlueprintValue previous) {
        return givenBack(m, apply, previous).flatMap(artifact -> Outbox.queuedJudgment(m, artifact)
                                                                       .map(judgment -> judgmentRemoval(artifact,
                                                                                                        judgment))
                                                                       .stream())
                        .toList();
    }

    /// The slices the rollback gives back, each in the version its recorded owner ran.
    private static Stream<Artifact> givenBack(ClusterModel m, DeploymentApplyValue apply, AppBlueprintValue previous) {
        return recordedSlices(apply).filter(recorded -> heldByAnother(m,
                                                                      previous,
                                                                      recorded.getKey()).isEmpty())
                             .flatMap(recorded -> givenBackArtifact(m, apply, previous, recorded).stream());
    }

    private static Option<Artifact> givenBackArtifact(ClusterModel m,
                                                      DeploymentApplyValue apply,
                                                      AppBlueprintValue previous,
                                                      Map.Entry<ArtifactBase, Option<SliceTargetValue>> recorded) {
        return Option.all(recorded.getValue(),
                          recordedOwnerRow(m, apply, previous, recorded))
                     .map((target, _) -> recorded.getKey()
                                                 .withVersion(target.currentVersion()));
    }

    /// What `rollbackTargets` decided from and does not write, at the values it saw: the holder of a slice it left, the row of an owner the
    /// rollback does not put back, and the absence of a target or of a judgment (a mark in flight). Each of them refuses the rollback when it
    /// moves first.
    static List<KVCommand.ReadWitness<AetherKey>> rollbackWitnesses(ClusterModel m,
                                                                    DeploymentApplyValue apply,
                                                                    AppBlueprintValue previous) {
        return Stream.concat(recordedSlices(apply).flatMap(recorded -> rollbackWitness(m, apply, previous, recorded).stream()),
                             unjudgedWitnesses(m, apply, previous))
                     .distinct()
                     .toList();
    }

    private static Stream<KVCommand.ReadWitness<AetherKey>> unjudgedWitnesses(ClusterModel m,
                                                                              DeploymentApplyValue apply,
                                                                              AppBlueprintValue previous) {
        return givenBack(m, apply, previous).filter(artifact -> Outbox.queuedJudgment(m, artifact).isEmpty())
                        .map(artifact -> new KVCommand.ReadWitness<>(new ArtifactJudgmentKey(artifact),
                                                                     Option.none()));
    }

    private static Stream<Map.Entry<ArtifactBase, Option<SliceTargetValue>>> recordedSlices(DeploymentApplyValue apply) {
        return apply.targetsBefore()
                    .entrySet()
                    .stream()
                    .sorted(Comparator.comparing(recorded -> recorded.getKey()
                                                                     .asString()));
    }

    /// Another blueprint took the slice: its target stays as it is, and the operator is told where the slice ran before the publish.
    private static boolean reportedTaken(ClusterModel m,
                                         Ctx ctx,
                                         AppBlueprintValue previous,
                                         Map.Entry<ArtifactBase, Option<SliceTargetValue>> recorded) {
        var base = recorded.getKey();
        var id = previous.blueprint().id();
        var held = heldByAnother(m, previous, base);

        held.filter(_ -> recorded.getValue()
                                 .isPresent())
            .onPresent(taken -> ctx.warn(TAKEN_ROLLBACK,
                                         base.asString(),
                                         "The rollback to " + id.asString()
                                        + " leaves " + base.asString()
                                        + " as it is: blueprint " + taken.owner()
                                                                         .asString()
                                        + " holds it now"));

        return held.isPresent();
    }

    private static Option<KVCommand.Mutation<AetherKey, AetherValue>> rollbackTarget(ClusterModel m,
                                                                                     Ctx ctx,
                                                                                     DeploymentApplyValue apply,
                                                                                     AppBlueprintValue previous,
                                                                                     Map.Entry<ArtifactBase, Option<SliceTargetValue>> recorded) {
        var base = recorded.getKey();

        return Option.all(recorded.getValue(),
                          recordedOwnerRow(m, apply, previous, recorded))
                     .map((target, owner) -> targetPut(m,
                                                       base,
                                                       targetBefore(m, ctx, owner, base, target)))
                     .orElse(() -> targetRemoval(m, base));
    }

    /// The row of the recorded owner as the rollback leaves it: it puts `previous` back and removes the version it rolls back.
    private static Option<AppBlueprintValue> recordedOwnerRow(ClusterModel m,
                                                              DeploymentApplyValue apply,
                                                              AppBlueprintValue previous,
                                                              Map.Entry<ArtifactBase, Option<SliceTargetValue>> recorded) {
        return recorded.getValue()
                       .map(SliceTargetValue::owningBlueprint)
                       .flatMap(owner -> rowAfterRollback(m, apply, previous, owner));
    }

    private static Option<AppBlueprintValue> rowAfterRollback(ClusterModel m,
                                                              DeploymentApplyValue apply,
                                                              AppBlueprintValue previous,
                                                              BlueprintId owner) {
        if (owner.equals(previous.blueprint().id())) {
            return Option.some(previous);
        }

        return owner.equals(apply.blueprintId())
               ? Option.none()
               : m.blueprints.get(owner);
    }

    /// The recorded version and owner. The bounds are the owner's where it declares that version, else the recorded ones; the count and the
    /// placement are today's.
    private static SliceTargetValue targetBefore(ClusterModel m,
                                                 Ctx ctx,
                                                 AppBlueprintValue owner,
                                                 ArtifactBase base,
                                                 SliceTargetValue recorded) {
        return Option.from(declared(owner.blueprint()).stream()
                                   .filter(slice -> slice.artifact()
                                                         .equals(base.withVersion(recorded.currentVersion())))
                                   .findFirst())
                     .map(slice -> declaredTarget(m,
                                                  ctx,
                                                  owner.blueprint().id(),
                                                  slice))
                     .or(() -> overCommitted(m, ctx, base, recorded));
    }

    private static Option<KVCommand.Mutation<AetherKey, AetherValue>> targetRemoval(ClusterModel m, ArtifactBase base) {
        return m.targets.get(base)
                        .map(target -> new KVCommand.Mutation<>(new SliceTargetKey(base),
                                                                Option.some((AetherValue) target),
                                                                Option.none()));
    }

    private static Option<KVCommand.ReadWitness<AetherKey>> rollbackWitness(ClusterModel m,
                                                                            DeploymentApplyValue apply,
                                                                            AppBlueprintValue previous,
                                                                            Map.Entry<ArtifactBase, Option<SliceTargetValue>> recorded) {
        var base = recorded.getKey();

        return heldByAnother(m, previous, base).map(held -> holderWitness(m, held))
                            .orElse(() -> ownWitness(m, apply, previous, recorded));
    }

    private static Option<KVCommand.ReadWitness<AetherKey>> ownWitness(ClusterModel m,
                                                                       DeploymentApplyValue apply,
                                                                       AppBlueprintValue previous,
                                                                       Map.Entry<ArtifactBase, Option<SliceTargetValue>> recorded) {
        return recordedOwnerRow(m, apply, previous, recorded).fold(() -> absentTargetWitness(m, recorded.getKey()),
                                                                   owner -> keptOwnerWitness(m, previous, owner));
    }

    private static Option<KVCommand.ReadWitness<AetherKey>> absentTargetWitness(ClusterModel m, ArtifactBase base) {
        return m.targets.containsKey(base)
               ? Option.none()
               : Option.some(new KVCommand.ReadWitness<>(new SliceTargetKey(base), Option.none()));
    }

    /// The rollback writes the row of `previous` itself, which expects the committed one.
    private static Option<KVCommand.ReadWitness<AetherKey>> keptOwnerWitness(ClusterModel m,
                                                                             AppBlueprintValue previous,
                                                                             AppBlueprintValue owner) {
        var id = owner.blueprint().id();

        return id.equals(previous.blueprint().id())
               ? Option.none()
               : Option.some(ownerWitness(m, id));
    }

    /// What `heldByAnother` answered from: the target that names the holder, or, without a target, the holder's blueprint.
    private static KVCommand.ReadWitness<AetherKey> holderWitness(ClusterModel m, SliceHeld held) {
        return m.targets.get(held.slice())
                        .map(target -> new KVCommand.ReadWitness<AetherKey>(new SliceTargetKey(held.slice()),
                                                                            Option.some((Object) target)))
                        .or(() -> ownerWitness(m,
                                               held.owner()));
    }

    /// Why C2 refuses a blueprint: a slice it declares, the blueprint that holds the slice, and the way out.
    record SliceHeld(ArtifactBase slice, BlueprintId owner, String message) implements Cause {
        private static final Fn2<SliceHeld, ArtifactBase, BlueprintId> FACTORY = Causes.forTwoValues("slice '%s' is held by blueprint '%s': delete that blueprint version, then publish this one again once it no longer holds the slice",
                                                                                                     SliceHeld::new);

        static SliceHeld sliceHeld(ArtifactBase slice, BlueprintId owner) {
            return FACTORY.apply(slice, owner);
        }
    }

    /// C2: another blueprint (of a different base) already holds a slice of this one.
    static Option<SliceHeld> conflictingOwner(ClusterModel m, AppBlueprintValue value) {
        return declared(value.blueprint()).stream()
                       .map(slice -> slice.artifact()
                                          .base())
                       .flatMap(base -> heldByAnother(m, value, base).stream())
                       .findFirst()
                       .map(Option::some)
                       .orElse(Option.none());
    }

    /// The holder of a committed target; without a target only a declaration in progress holds the slice.
    private static Option<SliceHeld> heldByAnother(ClusterModel m, AppBlueprintValue value, ArtifactBase base) {
        return targetHolder(m, base).orElse(() -> claimant(m, base))
                           .filter(owner -> !owner.base()
                                                  .equals(value.blueprint().id().base()))
                           .map(owner -> SliceHeld.sliceHeld(base, owner));
    }

    /// The committed target names the owner of its slice for as long as it exists, whether or not that blueprint still declares the slice or is
    /// still published.
    private static Option<BlueprintId> targetHolder(ClusterModel m, ArtifactBase base) {
        return m.targets.get(base)
                        .map(SliceTargetValue::owningBlueprint);
    }

    /// #4049: C2 refused `value`. No record says so, and a new leader indexes a refused blueprint like any other, so C2 is judged again from the
    /// committed state. A blueprint is refused whole.
    private static boolean refused(ClusterModel m, AppBlueprintValue value) {
        return declared(value.blueprint()).stream()
                       .anyMatch(slice -> heldAgainst(m,
                                                      value,
                                                      slice.artifact().base()));
    }

    /// Another application holds `base`: it holds the committed target ([#targetHolder]) or, without a target, it published first and is still
    /// deploying the slice.
    static boolean heldAgainst(ClusterModel m, AppBlueprintValue value, ArtifactBase base) {
        var application = value.blueprint().id().base();

        return targetHolder(m, base).map(owner -> !owner.base()
                                                        .equals(application))
                           .or(() -> m.applies.values()
                                              .stream()
                                              .filter(apply -> !apply.blueprintId()
                                                                     .base()
                                                                     .equals(application))
                                              .filter(apply -> declares(m,
                                                                        apply.blueprintId(),
                                                                        base) && isOpen(m, apply))
                                              .flatMap(apply -> m.blueprints.get(apply.blueprintId())
                                                                            .stream())
                                              .filter(other -> !other.registerOnly() && PUBLISH_ORDER.compare(other,
                                                                                                              value) < 0)
                                              .anyMatch(other -> !refused(m, other)));
    }

    /// C2: the slices of `value` that another application holds, each with its holder ([#heldByAnother]).
    static Map<ArtifactBase, BlueprintId> foreignOwners(ClusterModel m, AppBlueprintValue value) {
        return SliceOwnership.foreignOwners(value.blueprint(),
                                            base -> heldByAnother(m, value, base).map(SliceHeld::owner));
    }

    /// The mirror counts `artifact` among the slices of `id`.
    static boolean indexed(ClusterModel m, Artifact artifact, BlueprintId id) {
        return Idx.members(m.blueprintsByArtifact, artifact).contains(id);
    }

    /// The mirror holds the stored version of `id` without all of its slices ([Indexer#indexRefused]): its publish was refused, so it owns only the
    /// slices whose committed target names it. It stays so until it is published again, or the targets of all its slices name it.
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

    private static ClusterModel rejected(ClusterModel m, Ctx ctx, BlueprintId id, AppBlueprintValue value) {
        warnRejected(m, ctx, id, value);

        return Reconcile.request(keepsSlices(m, id)
                                 ? noteRefusedPublish(m, id, value)
                                 : Indexer.indexRefused(m, id, value),
                                 ctx);
    }

    /// A blueprint the mirror already holds with its slices keeps them when a later publish of it is refused: they run, and the committed targets
    /// name it. Only the apply of the refused publish ends ([#redrive]). The notification ([#rejected]) and a refusal reindex ([#admit]) share this.
    private static boolean keepsSlices(ClusterModel m, BlueprintId id) {
        return m.blueprints.containsKey(id) && !isRefused(m, id);
    }

    private static ClusterModel noteRefusedPublish(ClusterModel m, BlueprintId id, AppBlueprintValue value) {
        m.refusedPublishes = m.refusedPublishes.put(id, value);

        return m;
    }

    /// The committed row of `id` as far as the notifications tell: the refused publish, where [ClusterModel#blueprints] keeps the earlier value.
    static Option<AppBlueprintValue> committed(ClusterModel m, BlueprintId id) {
        return m.refusedPublishes.get(id)
                                 .orElse(() -> m.blueprints.get(id));
    }

    private static ClusterModel warnRejected(ClusterModel m, Ctx ctx, BlueprintId id, AppBlueprintValue value) {
        ctx.warn(REJECTED,
                 id.asString(),
                 "Blueprint '" + id.asString()
                + "' rejected: " + conflictingOwner(m, value).map(SliceHeld::clientMessage).or(""));

        return m;
    }

    // -- admission without a notification: the rebuild and a refusal reindex ---------------------------------------
    /// The rule of C2 for a blueprint read from the committed state.
    static ClusterModel admit(ClusterModel m, BlueprintId id, AppBlueprintValue value) {
        if (!refused(m, value)) {
            return Indexer.indexBlueprint(m, id, value);
        }

        return keepsSlices(m, id) && !heldSlicesLost(m, id)
               ? noteRefusedPublish(m, id, value)
               : Indexer.indexRefused(m, id, value);
    }

    /// The version the mirror holds is itself refused by now: another application took one of its slices, so it has nothing to keep. A read of
    /// the committed state can find that; the notification of a rejected publish leaves it to this read.
    private static boolean heldSlicesLost(ClusterModel m, BlueprintId id) {
        return m.blueprints.get(id)
                           .map(held -> refused(m, held))
                           .or(false);
    }

    /// The committed target of `base` names exactly `id`.
    static boolean ownsTarget(ClusterModel m, BlueprintId id, ArtifactBase base) {
        return m.targets.get(base)
                        .map(target -> SliceOwnership.mayRemove(target, id))
                        .or(false);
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

    /// An open apply is at the attempt of the committed blueprint ([OpenApply#isOpen]), so it is the refused record's own and not a republish's.
    private static boolean hasRefusedApply(ClusterModel m, BlueprintId id) {
        return hasOpenApply(m, id) && isRefused(m, id);
    }

    private static List<String> foreignSlices(ClusterModel m, Option<AppBlueprintValue> refused) {
        return refused.map(value -> foreignOwners(m, value))
                      .or(Map.of())
                      .keySet()
                      .stream()
                      .map(ArtifactBase::asString)
                      .toList();
    }

    /// A target that lands gives its slice to the refused blueprint it names: one a rollout started, or a put in flight at the refusal.
    private static ClusterModel admitOwner(ClusterModel m, SliceTargetValue target) {
        m.blueprints.get(target.owningBlueprint())
                    .filter(value -> isRefused(m,
                                               value.blueprint().id()))
                    .onPresent(value -> admit(m,
                                              value.blueprint().id(),
                                              value));

        return m;
    }

    /// The slices a blueprint declares: one per base. A load order that names two versions of one base declares the last one; a batch naming the
    /// one target key twice is refused whole by the applier, every time (`RefusalKind.DISTINCT`).
    static List<ResolvedSlice> declared(ExpandedBlueprint expanded) {
        var lastByBase = new LinkedHashMap<ArtifactBase, ResolvedSlice>();

        expanded.loadOrder().forEach(slice -> lastByBase.put(slice.artifact().base(),
                                                             slice));

        return List.copyOf(lastByBase.values());
    }

    /// C4: the target of each of `slices`, in one transaction, plus the judgment removes of a republish (NT-27, [#supersededJudgment]). A
    /// re-drive (`republish == false`) repeats the targets and leaves the judgments alone: a permanent failure survives it.
    private static ClusterModel declare(ClusterModel m,
                                        Ctx ctx,
                                        BlueprintId id,
                                        List<ResolvedSlice> slices,
                                        boolean republish) {
        var mutations = new ArrayList<KVCommand.Mutation<AetherKey, AetherValue>>();

        slices.forEach(slice -> mutations.addAll(declareSlice(m,
                                                              ctx,
                                                              id,
                                                              slice,
                                                              supersededJudgment(m, id, slice.artifact(), republish))));

        return submitTargets(m, id, mutations);
    }

    /// The removal of the artifact's judgment by a republish of `id`, unless its permanent mark judged the attempt being put (#4049): a late put of a
    /// failed attempt does not take back that failure, and the rollback is derived from the mark until it commits (`Outcomes.rollbackMarked`).
    private static Option<KVCommand.Mutation<AetherKey, AetherValue>> supersededJudgment(ClusterModel m,
                                                                                         BlueprintId id,
                                                                                         Artifact artifact,
                                                                                         boolean republish) {
        return republish && !Outcomes.judgedAttempt(m, artifact, Outcomes.attemptOf(m, id))
               ? judgmentRemoval(m, artifact)
               : Option.none();
    }

    /// The slices of a restored blueprint. The rollback decided their targets itself ([#rollbackTargets]), so none is declared here. The judgments
    /// of the slices it gave back to `id` go, also one of the attempt the restored value carries: that is the rolled-back attempt, and a mark can
    /// commit after the rollback was drafted.
    private static ClusterModel declareRestored(ClusterModel m, BlueprintId id, List<ResolvedSlice> slices) {
        return submitTargets(m,
                             id,
                             slices.stream()
                                   .filter(slice -> targetRestored(m, id, slice))
                                   .flatMap(slice -> judgmentOnly(m, slice).stream())
                                   .toList());
    }

    /// The slices a re-drive may repeat: a rollout decides the target of its slice, and the open apply of the replaced version would put that
    /// version back.
    private static List<ResolvedSlice> redeclarable(ClusterModel m, AppBlueprintValue value) {
        return declared(value.blueprint()).stream()
                       .filter(slice -> !m.routings.containsKey(slice.artifact().base()))
                       .toList();
    }

    /// The committed target runs the slice for `id`.
    private static boolean targetRestored(ClusterModel m, BlueprintId id, ResolvedSlice slice) {
        var base = slice.artifact().base();

        return m.targets.get(base)
                        .filter(target -> target.owningBlueprint()
                                                .equals(id))
                        .filter(target -> target.currentVersion()
                                                .equals(slice.artifact().version()))
                        .isPresent();
    }

    /// The put in flight, if any, is the rolled-back version's.
    private static List<KVCommand.Mutation<AetherKey, AetherValue>> judgmentOnly(ClusterModel m, ResolvedSlice slice) {
        m.pendingTargetPuts = m.pendingTargetPuts.remove(slice.artifact().base());

        return judgmentRemoval(m,
                               slice.artifact()).stream()
                              .toList();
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

    /// The owner blueprint at the value the mirror holds when the batch is built. On the awaited-target re-send (`watch` -> `resend` ->
    /// `submitTargets`) that is the mirror's value at re-send time, not the declaration's; the two differ only after a change that does
    /// not re-declare (a republish C2 rejected; an owner that is only registered by now is not re-sent, [#ownerDeclares]).
    static KVCommand.ReadWitness<AetherKey> ownerWitness(ClusterModel m, BlueprintId owner) {
        return new KVCommand.ReadWitness<>(new AppBlueprintKey(owner),
                                           m.blueprints.get(owner).map(value -> (Object) value));
    }

    /// One declared slice: its target is recorded as in flight and put; `judgment`, the removal of the artifact's judgment if the caller drops
    /// it, goes in the same transaction (G-R.1: one batch), so a refused batch cannot leave the mark erased without the put.
    private static List<KVCommand.Mutation<AetherKey, AetherValue>> declareSlice(ClusterModel m,
                                                                                 Ctx ctx,
                                                                                 BlueprintId id,
                                                                                 ResolvedSlice slice,
                                                                                 Option<KVCommand.Mutation<AetherKey, AetherValue>> judgment) {
        var target = declaredTarget(m, ctx, id, slice);
        var base = slice.artifact().base();

        m.pendingTargetPuts = m.pendingTargetPuts.put(base, target);

        return Stream.concat(Stream.of(targetPut(m, base, target)),
                             judgment.stream())
                     .toList();
    }

    /// #4049: a removal batch commits only while its blueprint is still absent, as the mirror holds it when the batch is built: a republish
    /// that commits first makes the applier refuse the batch, so it deletes no target of a present blueprint. The expected values alone do
    /// not see the republish: it leaves the target as it is until the leader declares it. The refused batch is decided anew by
    /// `Outbox.refreshedRemoval`.
    private static ClusterModel submitRemoval(ClusterModel m,
                                              BlueprintId removed,
                                              List<KVCommand.Mutation<AetherKey, AetherValue>> mutations) {
        return mutations.isEmpty()
               ? m
               : Outbox.direct(m,
                               TxDraft.draft(SubmitKind.BLUEPRINT_REMOVAL,
                                             mutations.getFirst().key(),
                                             mutations)
                                      .withGuards(List.of(ownerWitness(m, removed))));
    }

    /// The removal of the artifact's committed judgment, at its exact value.
    static Option<KVCommand.Mutation<AetherKey, AetherValue>> judgmentRemoval(ClusterModel m, Artifact artifact) {
        return m.judgments.get(artifact)
                          .map(judgment -> judgmentRemoval(artifact, judgment));
    }

    private static KVCommand.Mutation<AetherKey, AetherValue> judgmentRemoval(Artifact artifact,
                                                                              ArtifactJudgmentValue judgment) {
        return new KVCommand.Mutation<>(new ArtifactJudgmentKey(artifact),
                                        Option.some((AetherValue) judgment),
                                        Option.none());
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

        return overCommitted(m,
                             ctx,
                             artifact.base(),
                             new SliceTargetValue(artifact.version(),
                                                  slice.instances(),
                                                  slice.minAvailable(),
                                                  owner,
                                                  PLACEMENT_DEFAULT,
                                                  ctx.nowMs(),
                                                  slice.maxInstances(),
                                                  slice.scaleUpThreshold(),
                                                  slice.scaleDownThreshold()));
    }

    private static SliceTargetValue overCommitted(ClusterModel m,
                                                  Ctx ctx,
                                                  ArtifactBase base,
                                                  SliceTargetValue declared) {
        return m.targets.get(base)
                        .map(committed -> redeclared(committed, ctx, declared))
                        .or(declared);
    }

    /// The carried count is clamped into the new bounds `[minAvailable, maxInstances]`; where they contradict, the minimum wins.
    private static SliceTargetValue redeclared(SliceTargetValue committed, Ctx ctx, SliceTargetValue declared) {
        var cappedAtMax = declared.maxInstances()
                                  .map(max -> Math.min(committed.targetInstances(),
                                                       max))
                                  .or(committed.targetInstances());

        return new SliceTargetValue(declared.currentVersion(),
                                    Math.max(declared.minInstances(), cappedAtMax),
                                    declared.minInstances(),
                                    declared.owningBlueprint(),
                                    committed.placement(),
                                    ctx.nowMs(),
                                    declared.maxInstances(),
                                    declared.scaleUpThreshold(),
                                    declared.scaleDownThreshold());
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
        if (declared(expanded).stream().anyMatch(slice -> updating(m, id, slice.artifact()))) {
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
        return declared(expanded).stream()
                       .filter(slice -> owns(m,
                                             id,
                                             slice.artifact().base()))
                       .toList();
    }

    /// #4049: the committed target names its owner; the index, whose order differs after a leader change, answers only for a base with no
    /// target. A put in flight of another published version takes the slice over, so its target stays.
    private static boolean owns(ClusterModel m, BlueprintId id, ArtifactBase base) {
        return recordedOwner(m, base).orElse(() -> m.ownerByBase.get(base))
                            .filter(id::equals)
                            .isPresent() && m.targets.get(base)
                                                     .map(target -> target.owningBlueprint()
                                                                          .equals(id))
                                                     .or(true);
    }

    /// The owner the put in flight records, if that blueprint is still published, else the owner the committed target records.
    private static Option<BlueprintId> recordedOwner(ClusterModel m, ArtifactBase base) {
        return m.pendingTargetPuts.get(base)
                                  .filter(pending -> ownerPublished(m, pending))
                                  .orElse(() -> m.targets.get(base))
                                  .map(SliceTargetValue::owningBlueprint);
    }

    /// The published blueprint that holds the base: the recorded owner while it still declares the slice, or the one whose open apply is
    /// about to put its target.
    static Option<BlueprintId> claimant(ClusterModel m, ArtifactBase base) {
        return recordedOwner(m, base).filter(owner -> declares(m, owner, base))
                            .orElse(() -> m.ownerByBase.get(base)
                                                       .filter(id -> hasOpenApply(m, id)));
    }

    private static boolean declares(ClusterModel m, BlueprintId id, ArtifactBase base) {
        return m.blueprints.get(id)
                           .filter(value -> declares(value, base))
                           .isPresent();
    }

    private static boolean declares(AppBlueprintValue value, ArtifactBase base) {
        return declared(value.blueprint()).stream()
                       .anyMatch(slice -> slice.artifact()
                                               .base()
                                               .equals(base));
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
        m.apply(id)
         .onPresent(apply -> mutations.add(new KVCommand.Mutation<>(DeploymentApplyKey.deploymentApplyKey(id),
                                                                    Option.some((AetherValue) apply),
                                                                    Option.none())));
        submitRemoval(m, id, mutations);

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
                           .filter(pending -> landed(m, base, pending))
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
    /// #4395: a rollout decides the target of its slice, and its start commits the routing and the target together. A put still pending then was
    /// built over the target the start replaced: sent again, it would take the slice from the rolled-out version, also after the rollout ends.
    /// The routing tells this, not the publish stamps: they follow node clocks, so they can order a valid publish before the one it replaces.
    static ClusterModel onRoutingPut(ClusterModel m, Ctx ctx, VersionRoutingKey key, VersionRoutingValue value) {
        var base = key.artifactBase();

        Indexer.indexRouting(m, key, value);
        m.pendingTargetPuts.get(base).onPresent(pending -> dropPending(m, ctx, base, pending, value));

        return Reconcile.request(m, ctx);
    }

    /// The operator is told, by the event and by a line in the leader's log, because the dropped version was published and does not run. Once: the
    /// put is gone, and no re-drive repeats it while the slice has a routing. A put of the version being rolled out is forgotten without a word:
    /// that version is deployed.
    private static ClusterModel dropPending(ClusterModel m,
                                            Ctx ctx,
                                            ArtifactBase base,
                                            SliceTargetValue pending,
                                            VersionRoutingValue rollout) {
        var dropped = base.withVersion(pending.currentVersion());

        if (!pending.currentVersion().equals(rollout.newVersion())) {
            var message = droppedMessage(base, dropped, pending, rollout);

            ctx.warn(DROPPED_TARGET, base.asString(), message).emit(new ClusterEffect.LogWarning(message));
        }

        return forgetPending(m, ctx, dropped, "a rollout took the slice over");
    }

    private static String droppedMessage(ArtifactBase base,
                                         Artifact dropped,
                                         SliceTargetValue pending,
                                         VersionRoutingValue rollout) {
        var application = pending.owningBlueprint().base().asString();
        var version = pending.owningBlueprint().artifact().version().withQualifier();

        return "The rolling update from " + base.withVersion(rollout.oldVersion())
                                                .asString()
             + " to " + base.withVersion(rollout.newVersion())
                            .asString()
             + " drops " + dropped.asString()
             + " with " + pending.targetInstances()
             + " instances, which " + application
             + " published in version " + version
             + ": that publish had not taken the slice when the rolling update started. If version " + version
             + " of " + application
             + " is still wanted, publish it again after the rolling update.";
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
    /// A put whose target committed, or whose blueprint is gone or no longer deploys it ([#ownerDeclares]), is forgotten and the wait ends.
    /// So is a put over a target that committed meanwhile and that its blueprint may not change: a re-send expects the target the mirror
    /// holds now, so it would replace it.
    /// A put a rollout overtook is not here any more: [#onRoutingPut] forgot it.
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
        var landed = landed(m, base, pending);

        if (landed || !ownerDeclares(m, pending, artifact)) {
            return forgetPending(m,
                                 ctx,
                                 artifact,
                                 landed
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
            resend(m, ctx, artifact, pending);
        }

        return m;
    }

    /// The put goes out over the target the mirror holds now. #2141: it expects that value (absent stays expected absent), so a target
    /// committed meanwhile refuses it. Over a committed target the slice is declared afresh from its blueprint, so the count and the placement
    /// of that target survive; with none the put is sent as it was built.
    private static ClusterModel resend(ClusterModel m, Ctx ctx, Artifact artifact, SliceTargetValue pending) {
        var base = artifact.base();
        var owner = pending.owningBlueprint();
        var target = m.targets.get(base)
                              .flatMap(_ -> declaredSlice(m, owner, artifact))
                              .map(slice -> declaredTarget(m, ctx, owner, slice))
                              .or(pending);

        m.pendingTargetPuts = m.pendingTargetPuts.put(base, target);

        return submitTargets(m, owner, List.of(targetPut(m, base, target)));
    }

    /// The committed target names the version of the pending put with the owner and the bounds the put declares. Another write of the target
    /// at the same version makes the store refuse the put, so the version alone does not tell that the put landed. During a rolling
    /// update it does: the put must not change a target the rollout moves.
    private static boolean landed(ClusterModel m, ArtifactBase base, SliceTargetValue pending) {
        var declared = m.targets.get(base).filter(target -> sameDeclaration(target, pending)).isPresent();

        return permits(m,
                       base.withVersion(pending.currentVersion())) && (declared || m.routings.containsKey(base));
    }

    private static boolean sameDeclaration(SliceTargetValue target, SliceTargetValue pending) {
        return target.owningBlueprint()
                     .equals(pending.owningBlueprint())
               && target.minInstances() == pending.minInstances()
               && target.maxInstances()
                        .equals(pending.maxInstances())
               && target.scaleUpThreshold()
                        .equals(pending.scaleUpThreshold())
               && target.scaleDownThreshold()
                        .equals(pending.scaleDownThreshold());
    }

    private static Option<ResolvedSlice> declaredSlice(ClusterModel m, BlueprintId owner, Artifact artifact) {
        return m.blueprints.get(owner)
                           .filter(value -> !value.registerOnly())
                           .flatMap(value -> Option.from(declared(value.blueprint()).stream()
                                                                 .filter(slice -> slice.artifact()
                                                                                       .equals(artifact))
                                                                 .findFirst()));
    }

    /// The blueprint that declared the pending put still deploys `artifact`: a re-send is witnessed on it (CF-5), so a put whose owner is
    /// gone, was published again without the slice, or is only registered now is not re-sent at all.
    private static boolean ownerDeclares(ClusterModel m, SliceTargetValue pending, Artifact artifact) {
        return declaredSlice(m, pending.owningBlueprint(), artifact).isPresent();
    }

    private static boolean ownerPublished(ClusterModel m, SliceTargetValue pending) {
        return m.blueprints.containsKey(pending.owningBlueprint());
    }

    private static boolean ownerMayWriteTarget(ClusterModel m, ArtifactBase base, SliceTargetValue pending) {
        return m.blueprints.get(pending.owningBlueprint())
                           .filter(value -> mayWriteTarget(m, value, base))
                           .isPresent();
    }

    /// No other application holds the committed target ([#targetHolder]); a slice without a target is free to get one.
    private static boolean mayWriteTarget(ClusterModel m, AppBlueprintValue value, ArtifactBase base) {
        return SliceOwnership.foreignOwner(value.blueprint().id(),
                                           targetHolder(m, base))
                             .isEmpty();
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
    /// R-2.7: [OpenApply#isOpen] over the mirror. Between the notification of an apply record and that of its blueprint, one publish batch,
    /// the record is not open.
    static boolean isOpen(ClusterModel m, DeploymentApplyValue apply) {
        return OpenApply.isOpen(m.blueprints.get(apply.blueprintId()),
                                apply,
                                m.outcomes.get(apply.blueprintId()));
    }

    /// The open applies, at most one per application, in the order of the versions they deploy.
    static List<DeploymentApplyValue> openApplies(ClusterModel m) {
        return applies(m, apply -> isOpen(m, apply));
    }

    private static List<DeploymentApplyValue> applies(ClusterModel m, Predicate<DeploymentApplyValue> wanted) {
        return m.applies.values()
                        .stream()
                        .filter(wanted)
                        .sorted(Comparator.comparing(apply -> apply.blueprintId()
                                                                   .asString()))
                        .toList();
    }

    /// An open apply whose blueprint is committed but whose targets are not all committed gets C4's batch again, at most
    /// once per bound per blueprint. The open apply of a refused blueprint or publish is rolled back instead.
    static ClusterModel redrive(ClusterModel m, Ctx ctx) {
        var bound = ctx.settings().timing().awaitedTarget() * 1_000_000L;

        applies(m, apply -> isOpen(m, apply) || isRefusedPublish(m, apply)).forEach(apply -> redriveOne(m,
                                                                                                        ctx,
                                                                                                        apply,
                                                                                                        bound));

        return m;
    }

    /// The apply of a publish the engine refused while the mirror keeps the earlier value. The end is sent again until it lands: the committed
    /// removal of the apply record drops the entry ([Indexer#removeApply]).
    private static boolean isRefusedPublish(ClusterModel m, DeploymentApplyValue apply) {
        var id = apply.blueprintId();

        return ! isOpen(m, apply) && OpenApply.isOpen(m.refusedPublishes.get(id), apply, m.outcomes.get(id));
    }

    private static ClusterModel redriveOne(ClusterModel m, Ctx ctx, DeploymentApplyValue apply, long boundNs) {
        var id = apply.blueprintId();

        if (isRefusedPublish(m, apply) || hasRefusedApply(m, id)) {
            return Outcomes.rollback(m, ctx, id, foreignSlices(m, committed(m, id)), REJECTED);
        }

        var throttled = m.redriveAt.get(id).map(at -> ctx.monoNs() - at < boundNs).or(false);

        if (!throttled) {
            m.blueprints.get(id)
                        .filter(value -> !value.registerOnly())
                        .filter(value -> hasUncommittedTarget(m, ctx, value) && !refused(m, value))
                        .onPresent(value -> redeclare(m, ctx, id, value));
        }

        return m;
    }

    /// A slice needs the batch again when the target it declares has neither landed ([#landed]) nor is in flight. The first declaration's put is in
    /// flight until it commits, is refused (then the awaited-target sweep re-sends it at its bound, 6.2) or is dropped unsent
    /// ([#releaseUnsent]); without the in-flight conjunct the first reconcile after a publish re-submits the batch the declaration just sent
    /// (P3-G, G1). A slice the batch leaves out never needs it.
    private static boolean hasUncommittedTarget(ClusterModel m, Ctx ctx, AppBlueprintValue value) {
        return redeclarable(m, value).stream()
                           .filter(slice -> !inFlight(m,
                                                      slice.artifact()))
                           .anyMatch(slice -> !landed(m,
                                                      slice.artifact().base(),
                                                      declaredTarget(m,
                                                                     ctx,
                                                                     value.blueprint().id(),
                                                                     slice)));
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
                               .filter(pending -> reDriven(m, pending))
                               .onPresent(_ -> m.pendingTargetPuts = m.pendingTargetPuts.remove(key.artifactBase()));
        }

        return m;
    }

    /// The blueprint that declared the put has an open apply, so the intake re-drive (R-4.1.4) re-sends the batch once the put is released.
    private static boolean reDriven(ClusterModel m, SliceTargetValue pending) {
        return ownerPublished(m, pending) && hasOpenApply(m, pending.owningBlueprint());
    }

    static boolean hasOpenApply(ClusterModel m, BlueprintId id) {
        return m.apply(id)
                .filter(apply -> isOpen(m, apply))
                .isPresent();
    }

    private static ClusterModel redeclare(ClusterModel m, Ctx ctx, BlueprintId id, AppBlueprintValue value) {
        m.redriveAt = m.redriveAt.put(id, ctx.monoNs());
        declare(m, ctx, id, redeclarable(m, value), false);

        return m;
    }

    record unused() implements Blueprints {}
}
