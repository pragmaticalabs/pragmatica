// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.stream.Collectors;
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
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentApplyValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.VersionRoutingValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.utils.Causes;


/// Blueprint, target and routing intake (spec C2 to C9), the committed-target predicate (R-3.3.5, `CommittedSliceTarget`),
/// and the two reconcile steps that guard the target writes: the awaited-target watch (step 1, #1109) and the intake
/// re-drive (step 2, R-4.1.4).
public sealed interface Blueprints {
    String PLACEMENT_DEFAULT = "CORE_ONLY";
    String AWAITING_TARGET = "slice-start-awaiting-target";
    String OWNERLESS_ROLLBACK = "rollback-ownerless-target";
    String TAKEN_ROLLBACK = "rollback-slice-taken";
    String DEFERRAL_ENDED = "slice-start-deferral-ended";

    /// The order of two publishes: by time, equal times by id.
    Comparator<AppBlueprintValue> PUBLISH_ORDER = Comparator.comparingLong(AppBlueprintValue::publishedAt).thenComparing(value -> value.blueprint()
                                                                                                                                       .id()
                                                                                                                                       .asString());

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
        var put = Routes.classify(m, id, value);
        var restored = restored(m, id, value, put);
        // A restored version lost no more than the slices another blueprint took meanwhile: `restoredSlices` leaves those out.
        if (!restored && conflictingOwner(m, value).isPresent()) {
            return rejected(m, ctx, id, value);
        }

        var slices = restored
                     ? restoredSlices(m, value)
                     : declared(expanded);

        m.unnotifiedAttempts = m.unnotifiedAttempts.remove(id);
        Indexer.indexBlueprint(m, id, value);
        if (value.registerOnly()) {
            return m;
        }
        // #3389 W1: the routes are drafted in the same drain as the targets, ahead of the goals the targets lead to (the load gate on those goals
        // is `Outbox.goalDraft`'s, a later step of #3389 A2). #3836: `put` is classified above, before `indexBlueprint` replaces the value it is read
        // against; a restore (the rollback re-using the rolled-back attemptId) opens the rows that failure left `Failed`.
        Routes.reconcile(m, ctx, id, put);

        return restored
               ? declareRestored(m, ctx, id, slices)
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

    /// #4049: the published blueprint that overtook `value` on `base`: the last one published after it that declares the base. The re-drive and
    /// the rollback leave such a base alone; a publish does not ask, or one stamped before it saw another could not take effect.
    static Option<BlueprintId> overtaker(ClusterModel m, AppBlueprintValue value, ArtifactBase base) {
        return overtaker(m, value, base, _ -> true);
    }

    private static Option<BlueprintId> overtaker(ClusterModel m,
                                                 AppBlueprintValue value,
                                                 ArtifactBase base,
                                                 Predicate<BlueprintId> standing) {
        return Option.from(m.blueprints.values()
                                       .stream()
                                       .filter(other -> !other.registerOnly() && PUBLISH_ORDER.compare(other, value) > 0)
                                       .filter(other -> declares(m,
                                                                 other.blueprint().id(),
                                                                 base))
                                       .filter(other -> !heldAgainst(m, other, base))
                                       .filter(other -> standing.test(other.blueprint().id()))
                                       .max(PUBLISH_ORDER)).map(other -> other.blueprint()
                                                                              .id());
    }

    /// The rollback puts `value` before it removes the version it rolls back, so that later version is still published here: it overtakes nothing.
    /// The draft is still in flight: the store completes an apply after it delivered the notifications of its batch.
    private static List<ResolvedSlice> restoredSlices(ClusterModel m, AppBlueprintValue value) {
        return declared(value.blueprint()).stream()
                       .filter(slice -> heldByAnother(m,
                                                      value,
                                                      slice.artifact().base()).isEmpty())
                       .filter(slice -> overtaker(m,
                                                  value,
                                                  slice.artifact().base(),
                                                  id -> !Outcomes.rollsBackTo(m, id, value)).isEmpty())
                       .toList();
    }

    private static List<ResolvedSlice> notOvertaken(ClusterModel m, AppBlueprintValue value) {
        return declared(value.blueprint()).stream()
                       .filter(slice -> overtaker(m,
                                                  value,
                                                  slice.artifact().base()).isEmpty())
                       .toList();
    }

    /// #4049: the targets a rollback puts back in its own transaction, so a leader lost right after the commit leaves every restored slice its
    /// target. A slice a later publish overtook keeps the target of that publish, and one another blueprint took keeps its owner. Every put
    /// expects the committed value, an absent target included, so a target that moved refuses the rollback, and it is decided anew.
    static List<KVCommand.Mutation<AetherKey, AetherValue>> rollbackTargets(ClusterModel m,
                                                                            Ctx ctx,
                                                                            AppBlueprintValue rolledBack,
                                                                            AppBlueprintValue restored) {
        return restored.registerOnly()
               ? List.of()
               : declared(restored.blueprint()).stream()
                         .filter(slice -> !reportedTaken(m, ctx, restored, slice))
                         .filter(slice -> rollbackOvertaker(m, rolledBack, restored, slice).isEmpty())
                         .flatMap(slice -> rollbackTarget(m, ctx, rolledBack, restored, slice).stream())
                         .toList();
    }

    /// What `rollbackTargets` left a slice for, at the values it saw: a holder gone before the rollback commits refuses the rollback.
    static List<KVCommand.ReadWitness<AetherKey>> rollbackWitnesses(ClusterModel m,
                                                                    AppBlueprintValue rolledBack,
                                                                    AppBlueprintValue restored) {
        return declared(restored.blueprint()).stream()
                       .flatMap(slice -> keeperWitness(m, rolledBack, restored, slice).stream())
                       .distinct()
                       .toList();
    }

    /// Another blueprint took a slice the restored version declares: the operator is told, and the target stays as it is.
    private static boolean reportedTaken(ClusterModel m, Ctx ctx, AppBlueprintValue restored, ResolvedSlice slice) {
        var base = slice.artifact().base();
        var id = restored.blueprint().id();
        var held = heldByAnother(m, restored, base);

        held.onPresent(taken -> ctx.warn(TAKEN_ROLLBACK,
                                         base.asString(),
                                         "The rollback to " + id.asString()
                                        + " leaves " + base.asString()
                                        + " as it is: blueprint " + taken.owner()
                                                                         .asString()
                                        + " holds it now"));

        return held.isPresent();
    }

    private static Option<KVCommand.ReadWitness<AetherKey>> keeperWitness(ClusterModel m,
                                                                          AppBlueprintValue rolledBack,
                                                                          AppBlueprintValue restored,
                                                                          ResolvedSlice slice) {
        return heldByAnother(m,
                             restored,
                             slice.artifact().base()).map(held -> holderWitness(m, held))
                            .orElse(() -> rollbackOvertaker(m, rolledBack, restored, slice).map(overtaker -> ownerWitness(m,
                                                                                                                          overtaker)));
    }

    /// What `heldByAnother` answered from: the target that names the holder, or, where none does, the holder's blueprint.
    private static KVCommand.ReadWitness<AetherKey> holderWitness(ClusterModel m, SliceHeld held) {
        return m.targets.get(held.slice())
                        .filter(target -> target.owningBlueprint()
                                                .isPresent())
                        .map(target -> new KVCommand.ReadWitness<AetherKey>(new SliceTargetKey(held.slice()),
                                                                            Option.some((Object) target)))
                        .or(() -> ownerWitness(m,
                                               held.owner()));
    }

    private static Option<BlueprintId> rollbackOvertaker(ClusterModel m,
                                                         AppBlueprintValue rolledBack,
                                                         AppBlueprintValue restored,
                                                         ResolvedSlice slice) {
        return overtaker(m,
                         restored,
                         slice.artifact().base(),
                         id -> !id.equals(rolledBack.blueprint().id()));
    }

    /// C-4395-OWNER am6: a committed target without an owner gets no owner here, only its version back, and only while it runs what the
    /// rolled-back blueprint declares. An absent target is put with the restored blueprint as its owner.
    private static Option<KVCommand.Mutation<AetherKey, AetherValue>> rollbackTarget(ClusterModel m,
                                                                                     Ctx ctx,
                                                                                     AppBlueprintValue rolledBack,
                                                                                     AppBlueprintValue restored,
                                                                                     ResolvedSlice slice) {
        var base = slice.artifact().base();

        return ownerless(m, base).fold(() -> Option.some(targetPut(m,
                                                                   base,
                                                                   declaredTarget(m,
                                                                                  ctx,
                                                                                  restored.blueprint().id(),
                                                                                  slice))),
                                       target -> Option.some(target)
                                                       .filter(running -> runsRolledBack(running, rolledBack, slice))
                                                       .map(running -> versionBack(m, ctx, running, slice)));
    }

    private static Option<SliceTargetValue> ownerless(ClusterModel m, ArtifactBase base) {
        return m.targets.get(base)
                        .filter(target -> target.owningBlueprint()
                                                .isEmpty());
    }

    private static boolean runsRolledBack(SliceTargetValue target,
                                          AppBlueprintValue rolledBack,
                                          ResolvedSlice restored) {
        var running = restored.artifact().base().withVersion(target.currentVersion());

        return ! running.equals(restored.artifact()) && declared(rolledBack.blueprint()).stream()
                                                                .anyMatch(slice -> slice.artifact()
                                                                                        .equals(running));
    }

    private static KVCommand.Mutation<AetherKey, AetherValue> versionBack(ClusterModel m,
                                                                          Ctx ctx,
                                                                          SliceTargetValue target,
                                                                          ResolvedSlice slice) {
        var artifact = slice.artifact();

        ctx.warn(OWNERLESS_ROLLBACK,
                 artifact.base().asString(),
                 "The rollback sets the SliceTarget of " + artifact.base().asString()
                + " back from version " + target.currentVersion().withQualifier()
                + " to " + artifact.version().withQualifier()
                + "; no blueprint owns this target");

        return targetPut(m,
                         artifact.base(),
                         new SliceTargetValue(artifact.version(),
                                              target.targetInstances(),
                                              target.minInstances(),
                                              Option.none(),
                                              target.placement(),
                                              ctx.nowMs(),
                                              target.maxInstances(),
                                              target.scaleUpThreshold(),
                                              target.scaleDownThreshold()));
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
        var counted = storedBeforePublish(m, value);

        return declared(value.blueprint()).stream()
                       .map(slice -> slice.artifact()
                                          .base())
                       .flatMap(base -> heldByAnother(m, value, base, counted).stream())
                       .findFirst()
                       .map(Option::some)
                       .orElse(Option.none());
    }

    private static Option<SliceHeld> heldByAnother(ClusterModel m, AppBlueprintValue value, ArtifactBase base) {
        return heldByAnother(m, value, base, publishedBefore(value));
    }

    /// The holder of a committed target; without a target only a declaration in progress holds the slice.
    private static Option<SliceHeld> heldByAnother(ClusterModel m,
                                                   AppBlueprintValue value,
                                                   ArtifactBase base,
                                                   Predicate<AppBlueprintValue> counted) {
        return targetHolder(m, base, counted).orElse(() -> claimant(m, base).filter(_ -> !m.targets.containsKey(base)))
                           .filter(owner -> !owner.base()
                                                  .equals(value.blueprint().id().base()))
                           .map(owner -> SliceHeld.sliceHeld(base, owner));
    }

    /// The committed target names the owner of its slice for as long as it exists, whether or not that blueprint still declares the slice or is
    /// still published. A committed target without an owner is held by the first application that declares the slice (C-4395-OWNER am9), read from
    /// the `counted` records: those stored before the judged one.
    private static Option<BlueprintId> targetHolder(ClusterModel m,
                                                    ArtifactBase base,
                                                    Predicate<AppBlueprintValue> counted) {
        return m.targets.get(base)
                        .flatMap(target -> target.owningBlueprint()
                                                 .orElse(() -> firstDeclarer(m, base, counted)));
    }

    private static Option<BlueprintId> firstDeclarer(ClusterModel m,
                                                     ArtifactBase base,
                                                     Predicate<AppBlueprintValue> counted) {
        return Option.from(storedRecords(m).filter(counted)
                                        .sorted(PUBLISH_ORDER.reversed())
                                        .collect(Collectors.groupingBy(other -> other.blueprint()
                                                                                     .id()
                                                                                     .base()))
                                        .values()
                                        .stream()
                                        .flatMap(newestFirst -> declaringSince(newestFirst, base))
                                        .min(PUBLISH_ORDER)).map(first -> first.blueprint()
                                                                               .id());
    }

    /// The version since which an application declares `base` without a break; none when its last version does not declare it.
    private static Stream<AppBlueprintValue> declaringSince(List<AppBlueprintValue> newestFirst, ArtifactBase base) {
        return newestFirst.stream()
                          .takeWhile(version -> declares(version, base))
                          .reduce((_, older) -> older)
                          .stream();
    }

    /// A version published again replaced its record; the apply it opened still has the replaced one.
    private static Stream<AppBlueprintValue> storedRecords(ClusterModel m) {
        var replaced = m.applies.keys()
                                .stream()
                                .filter(m.blueprints::containsKey)
                                .flatMap(id -> m.applies.get(id)
                                                        .flatMap(DeploymentApplyValue::previous)
                                                        .stream());

        return Stream.concat(m.blueprints.values().stream(),
                             replaced)
                     .filter(other -> !other.registerOnly());
    }

    /// While a publish is judged live its record is not in the model, so every record there was stored before it, whatever the clock of its node
    /// said. A reindex can put the record there ahead of its notification (#3864); then only the publish order tells.
    private static Predicate<AppBlueprintValue> storedBeforePublish(ClusterModel m, AppBlueprintValue value) {
        return m.blueprints.get(value.blueprint().id())
                           .filter(value::equals)
                           .map(Blueprints::publishedBefore)
                           .or(_ -> true);
    }

    private static Predicate<AppBlueprintValue> publishedBefore(AppBlueprintValue value) {
        return other -> PUBLISH_ORDER.compare(other, value) < 0;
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

        return targetHolder(m,
                            base,
                            publishedBefore(value)).map(owner -> !owner.base()
                                                                       .equals(application))
                           .or(() -> m.applies.keys()
                                              .stream()
                                              .filter(id -> !id.base()
                                                               .equals(application))
                                              .filter(id -> !m.targets.containsKey(base)
                                                            && declares(m, id, base)
                                                            && hasOpenApply(m, id))
                                              .flatMap(id -> m.blueprints.get(id)
                                                                         .stream())
                                              .filter(other -> !other.registerOnly() && PUBLISH_ORDER.compare(other,
                                                                                                              value) < 0)
                                              .anyMatch(other -> !refused(m, other)));
    }

    private static ClusterModel rejected(ClusterModel m, Ctx ctx, BlueprintId id, AppBlueprintValue value) {
        ctx.warn("blueprint-rejected",
                 id.asString(),
                 "Blueprint '" + id.asString()
                + "' rejected: " + conflictingOwner(m, value).map(SliceHeld::clientMessage).or(""));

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

    /// C4: the target of every declared slice, in one transaction, plus the judgment removes of a republish (NT-27, [#supersededJudgment]). A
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

    /// The slices of a restored blueprint. The rollback put their targets itself ([#rollbackTargets]), so only a slice that still lacks its
    /// target is declared. The judgments go either way, also one of the attempt the restored value carries: that is the rolled-back attempt, and
    /// a mark can commit after the rollback was drafted.
    private static ClusterModel declareRestored(ClusterModel m, Ctx ctx, BlueprintId id, List<ResolvedSlice> slices) {
        var mutations = new ArrayList<KVCommand.Mutation<AetherKey, AetherValue>>();

        slices.forEach(slice -> mutations.addAll(targetRestored(m, id, slice)
                                                 ? judgmentOnly(m, slice)
                                                 : declareSlice(m, ctx, id, slice, judgmentRemoval(m, slice.artifact()))));

        return submitTargets(m, id, mutations);
    }

    /// The committed target runs the slice for `id`, or has no owner and is not taken over (C-4395-OWNER am6).
    private static boolean targetRestored(ClusterModel m, BlueprintId id, ResolvedSlice slice) {
        var base = slice.artifact().base();

        return ownerless(m, base).isPresent() || m.targets.get(base)
                                                          .filter(target -> target.owningBlueprint()
                                                                                  .equals(Option.some(id)))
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
        if (declared(expanded).stream()
                    .anyMatch(slice -> routingNames(m,
                                                    slice.artifact().base(),
                                                    slice.artifact().version()))) {
            ctx.warn("blueprint-delete-refused",
                     id.asString(),
                     "Cannot delete blueprint '" + id.asString() + "': a rolling update is active");

            return m;
        }

        return removeOwned(m, ctx, id, ownedSlices(m, id, expanded));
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
                            .isPresent()
               && m.targets.get(base)
                           .map(target -> target.owningBlueprint()
                                                .equals(Option.some(id)))
                           .or(true)
               && successor(m, base).isEmpty();
    }

    /// The owner the put in flight records, if that blueprint is still published, else the owner the committed target records.
    private static Option<BlueprintId> recordedOwner(ClusterModel m, ArtifactBase base) {
        return m.pendingTargetPuts.get(base)
                                  .filter(pending -> ownerPublished(m, pending))
                                  .orElse(() -> m.targets.get(base))
                                  .flatMap(SliceTargetValue::owningBlueprint);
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

    /// A completed rollout moves the target's version and leaves the replaced blueprint recorded as its owner: the slice belongs to the
    /// other version of that blueprint which declares what runs now, while the recorded owner does not.
    static Option<BlueprintId> successor(ClusterModel m, ArtifactBase base) {
        return m.targets.get(base)
                        .flatMap(target -> target.owningBlueprint()
                                                 .flatMap(owner -> successor(m,
                                                                             base.withVersion(target.currentVersion()),
                                                                             owner)));
    }

    private static Option<BlueprintId> successor(ClusterModel m, Artifact running, BlueprintId owner) {
        var declaring = Idx.members(m.blueprintsByArtifact, running);

        return declaring.contains(owner)
               ? Option.none()
               : Option.from(declaring.toList().stream().filter(id -> id.base()
                                                                        .equals(owner.base())).findFirst());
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
        submitRemoval(m, id, mutations);

        return Lifecycle.schedule(m,
                                  ctx,
                                  TimerId.timerId(Kind.RECONCILE, "blueprint-removed:" + id.asString()),
                                  5_000L);
    }

    /// One slice of a removed blueprint: its in-flight target, its instances and its judgment go; its committed target is removed.
    private static ClusterModel removeSlice(ClusterModel m,
                                            Ctx ctx,
                                            ResolvedSlice slice,
                                            List<KVCommand.Mutation<AetherKey, AetherValue>> mutations) {
        var base = slice.artifact().base();

        m.pendingTargetPuts = m.pendingTargetPuts.remove(base);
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
    /// A put whose target committed, or whose blueprint is gone, is forgotten and the wait ends.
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

        if (permits(m, artifact) || !m.blueprintsByArtifact.containsKey(artifact) || !ownerDeclares(m, pending, artifact)) {
            endAwaited(m,
                       ctx,
                       artifact,
                       permits(m, artifact)
                       ? "the committed target now names it"
                       : "the blueprint is no longer desired");
            m.pendingTargetPuts = m.pendingTargetPuts.remove(base);

            return m;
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
            pending.owningBlueprint().onPresent(owner -> resend(m, ctx, owner, artifact, pending));
        }

        return m;
    }

    /// #2141: the put is sent again only onto the committed value it was derived from: absent stays expected absent, so a target committed
    /// meanwhile refuses it. A target that still names the running version is declared afresh, so a count committed since the first put survives.
    private static ClusterModel resend(ClusterModel m,
                                       Ctx ctx,
                                       BlueprintId owner,
                                       Artifact artifact,
                                       SliceTargetValue pending) {
        var base = artifact.base();
        var target = m.targets.get(base)
                              .flatMap(_ -> declaredSlice(m, owner, artifact))
                              .map(slice -> declaredTarget(m, ctx, owner, slice))
                              .or(pending);

        m.pendingTargetPuts = m.pendingTargetPuts.put(base, target);

        return submitTargets(m, owner, List.of(targetPut(m, base, target)));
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
        return pending.owningBlueprint()
                      .flatMap(owner -> declaredSlice(m, owner, artifact))
                      .isPresent();
    }

    private static boolean ownerPublished(ClusterModel m, SliceTargetValue pending) {
        return pending.owningBlueprint()
                      .filter(m.blueprints::containsKey)
                      .isPresent();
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
    /// once per bound per blueprint.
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
        var throttled = m.redriveAt.get(id).map(at -> ctx.monoNs() - at < boundNs).or(false);

        if (!throttled) {
            m.blueprints.get(id)
                        .filter(value -> !value.registerOnly())
                        .filter(value -> hasUncommittedTarget(m, value) && !refused(m, value))
                        .onPresent(value -> redeclare(m, ctx, id, value));
        }

        return m;
    }

    /// A slice needs the batch again when its target is neither committed nor in flight. The first declaration's put is in flight until it
    /// commits, is refused (then the awaited-target sweep re-sends it at its bound, 6.2) or is dropped unsent ([#releaseUnsent]); without
    /// the in-flight conjunct the first reconcile after a publish re-submits the batch the declaration just sent (P3-G, G1).
    private static boolean hasUncommittedTarget(ClusterModel m, AppBlueprintValue value) {
        return notOvertaken(m, value).stream()
                           .anyMatch(slice -> !m.targets.get(slice.artifact().base())
                                                        .map(target -> target.currentVersion()
                                                                             .equals(slice.artifact().version()))
                                                        .or(false) && !inFlight(m,
                                                                                slice.artifact()));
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
        return pending.owningBlueprint()
                      .filter(m.blueprints::containsKey)
                      .filter(id -> hasOpenApply(m, id))
                      .isPresent();
    }

    private static boolean hasOpenApply(ClusterModel m, BlueprintId id) {
        return m.applies.get(id)
                        .filter(apply -> isOpen(m, id, apply))
                        .isPresent();
    }

    private static ClusterModel redeclare(ClusterModel m, Ctx ctx, BlueprintId id, AppBlueprintValue value) {
        m.redriveAt = m.redriveAt.put(id, ctx.monoNs());
        declare(m, ctx, id, notOvertaken(m, value), false);

        return m;
    }

    record unused() implements Blueprints {}
}
