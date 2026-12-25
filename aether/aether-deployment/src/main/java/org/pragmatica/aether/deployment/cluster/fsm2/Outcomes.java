// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.ArtifactIntent;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.SubmitKind;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.TxDraft;
import org.pragmatica.aether.deployment.cluster.DeploymentAtomicity;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentApplyKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentOutcomeKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactJudgmentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentApplyValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.lang.Option;


/// The deployment verdict and what a fatal failure does to an apply (spec R-2.1, R-4.1.5, R-4.1.6, R-3.3.6).
///
/// The verdict is **durable**: SUCCEEDED is written together with the removal of the apply record in one fenced
/// transaction, on ACTIVE and on every tick (NT-23), so a lost submission is repeated until it lands. A fatal failure
/// under ALL_OR_NOTHING rolls back each open apply that declares the artifact, unless the artifact is in a rolling
/// update (B-055); under BEST_EFFORT it merges the failure into the outcome record (B-056).
public sealed interface Outcomes {
    String MARKED_CAUSE = "A declared slice is marked permanently failed";
    String NOTHING_RESTORED = "rollback-restored-nothing";

    // -- the apply ------------------------------------------------------------------------------------------------
    /// An apply is outstanding for `artifact` when every non-registerOnly blueprint that declares it has an open apply of its
    /// committed attempt, and there is at least one (the discriminator of #922, R-2.7). One declaring blueprint whose apply is
    /// closed or missing is enough to answer no: the open applies of the others do not speak for it.
    static boolean applyOutstanding(ClusterModel m, Artifact artifact) {
        var open = openApplies(m, artifact);

        return ! open.isEmpty() && open.containsAll(declaring(m, artifact));
    }

    private static List<BlueprintId> declaring(ClusterModel m, Artifact artifact) {
        return Idx.members(m.blueprintsByArtifact, artifact)
                  .toList()
                  .stream()
                  .filter(id -> m.blueprints.get(id)
                                            .map(value -> !value.registerOnly())
                                            .or(false))
                  .toList();
    }

    private static List<BlueprintId> openApplies(ClusterModel m, Artifact artifact) {
        return Idx.members(m.blueprintsByArtifact, artifact)
                  .toList()
                  .stream()
                  .filter(id -> m.blueprints.get(id)
                                            .map(value -> !value.registerOnly())
                                            .or(false))
                  .filter(id -> m.applies.get(id)
                                         .map(apply -> Blueprints.isOpen(m, id, apply) && attemptOf(m, id).equals(apply.attemptId()))
                                         .or(false))
                  .sorted(Comparator.comparing(BlueprintId::asString))
                  .toList();
    }

    static String attemptOf(ClusterModel m, BlueprintId id) {
        return m.blueprints.get(id)
                           .map(AppBlueprintValue::attemptId)
                           .or(AppBlueprintValue.NO_ATTEMPT);
    }

    // -- SUCCEEDED (R-4.1.5, NT-23) --------------------------------------------------------------------------------
    /// C10b: an instance of `artifact` is ACTIVE; every open apply that declares it is re-examined.
    static ClusterModel repair(ClusterModel m, Ctx ctx, Artifact artifact) {
        openApplies(m, artifact).forEach(id -> succeedIfComplete(m, ctx, id));

        return m;
    }

    /// Step 9: every open apply is re-examined on every tick, so a SUCCEEDED that was lost is submitted again.
    static ClusterModel sweep(ClusterModel m, Ctx ctx) {
        m.applies.entries()
                 .stream()
                 .sorted(Comparator.comparing(entry -> entry.getKey()
                                                            .asString()))
                 .filter(entry -> Blueprints.isOpen(m,
                                                    entry.getKey(),
                                                    entry.getValue()))
                 .filter(entry -> attemptOf(m,
                                            entry.getKey()).equals(entry.getValue().attemptId()))
                 .forEach(entry -> succeedIfComplete(m,
                                                     ctx,
                                                     entry.getKey()));

        return supersededMarks(Deadlines.sweep(rollbackMarked(m, ctx), ctx));
    }

    /// CF-8 (G2 P2 `newLeader_rollbackIntent_rollbackCompleted`): under ALL_OR_NOTHING the decision to roll back is the durable permanent-failure
    /// mark of a declared artifact of an open apply, not the failure event that wrote it. A rollback lost with its term, refused, expired, or never
    /// sent because the failure was committed by another leader, is derived again on every reconcile, until the apply is gone. A put of the judged
    /// attempt keeps the mark (#4049, `Blueprints.supersededJudgment`). The mark is scoped to
    /// the attempts it judged ([ArtifactJudgmentValue#judgedAttempts]): an apply of any other attempt (a republish) is never rolled back
    /// by it, whichever of the publish batch and the judgment removal commits first. A rollback in flight or a rolling update (B-055) is
    /// respected as in `rollbackFor`.
    private static ClusterModel rollbackMarked(ClusterModel m, Ctx ctx) {
        if (ctx.settings().atomicity() != DeploymentAtomicity.ALL_OR_NOTHING) {
            return m;
        }

        m.applies.entries()
                 .stream()
                 .sorted(Comparator.comparing(entry -> entry.getKey()
                                                            .asString()))
                 .filter(entry -> Blueprints.isOpen(m,
                                                    entry.getKey(),
                                                    entry.getValue()))
                 .filter(entry -> attemptOf(m,
                                            entry.getKey()).equals(entry.getValue().attemptId()))
                 .forEach(entry -> rollbackJudged(m,
                                                  ctx,
                                                  entry.getKey(),
                                                  entry.getValue().attemptId()));

        return m;
    }

    /// Rolls back the apply `attempt` of `id` once per declared artifact whose mark judged that attempt.
    private static ClusterModel rollbackJudged(ClusterModel m, Ctx ctx, BlueprintId id, String attempt) {
        markedArtifacts(m, id, attempt).filter(artifact -> !m.routings.containsKey(artifact.base()))
                       .forEach(artifact -> rollback(m,
                                                     ctx,
                                                     id,
                                                     List.of(artifact.asString()),
                                                     MARKED_CAUSE));

        return m;
    }

    /// The declared artifacts of `id` whose permanent mark judged `attempt`.
    private static Stream<Artifact> markedArtifacts(ClusterModel m, BlueprintId id, String attempt) {
        return declaredArtifacts(m, id).filter(artifact -> judgedAttempt(m, artifact, attempt));
    }

    private static Stream<Artifact> declaredArtifacts(ClusterModel m, BlueprintId id) {
        return m.blueprints.get(id)
                           .stream()
                           .flatMap(value -> value.blueprint()
                                                  .loadOrder()
                                                  .stream())
                           .map(slice -> slice.artifact());
    }

    /// CF-8 (V2771b): a permanent mark is superseded once an open apply of the current attempt declares the artifact and the mark did not
    /// judge that attempt. The publish batch that removes the mark of a republish can be lost across a term change; the mark then
    /// blocks placement of the new attempt for good while rolling nothing back. The leader removes it here, on every tick, at the
    /// observed judgment value, so a newer mark committed meanwhile is never removed. In flight the removal is not sent again; a
    /// refused or lost one is derived again by the next tick (`Outbox.rederive`).
    private static ClusterModel supersededMarks(ClusterModel m) {
        m.applies.entries()
                 .stream()
                 .sorted(Comparator.comparing(entry -> entry.getKey()
                                                            .asString()))
                 .filter(entry -> Blueprints.isOpen(m,
                                                    entry.getKey(),
                                                    entry.getValue()))
                 .filter(entry -> attemptOf(m,
                                            entry.getKey()).equals(entry.getValue().attemptId()))
                 .forEach(entry -> removeSuperseded(m,
                                                    entry.getKey(),
                                                    entry.getValue().attemptId()));

        return m;
    }

    private static ClusterModel removeSuperseded(ClusterModel m, BlueprintId id, String attempt) {
        declaredArtifacts(m, id).filter(artifact -> supersededMark(m, artifact, attempt))
                         .flatMap(artifact -> Blueprints.judgmentRemoval(m, artifact).stream())
                         .filter(mutation -> !inFlight(m,
                                                       SubmitKind.STALE_MARK,
                                                       mutation.key()))
                         .forEach(mutation -> Outbox.direct(m,
                                                            TxDraft.draft(SubmitKind.STALE_MARK,
                                                                          mutation.key(),
                                                                          List.of(mutation))));

        return m;
    }

    private static boolean supersededMark(ClusterModel m, Artifact artifact, String attempt) {
        return m.judgments.get(artifact)
                          .filter(ArtifactJudgmentValue::permanentFailure)
                          .map(judgment -> !judgment.judgedAttempts()
                                                    .contains(attempt))
                          .or(false);
    }

    /// The permanent mark of `artifact`, if any, judged `attempt`.
    static boolean judgedAttempt(ClusterModel m, Artifact artifact, String attempt) {
        return m.judgments.get(artifact)
                          .filter(ArtifactJudgmentValue::permanentFailure)
                          .map(judgment -> judgment.judgedAttempts()
                                                   .contains(attempt))
                          .or(false);
    }

    /// CF-8: the attempts a permanent mark of `artifact` decided now judges, those of every blueprint declaring it.
    static Set<String> declaringAttempts(ClusterModel m, Artifact artifact) {
        return Idx.members(m.blueprintsByArtifact, artifact)
                  .toList()
                  .stream()
                  .map(id -> attemptOf(m, id))
                  .collect(Collectors.toSet());
    }

    /// R-2.1: deployed when every declared (`Blueprints.declared`), non-registerOnly slice has at least one counted ACTIVE instance.
    static boolean isDeployed(ClusterModel m, BlueprintId id) {
        return m.blueprints.get(id)
                           .filter(value -> !value.registerOnly())
                           .map(value -> Blueprints.declared(value.blueprint())
                                                   .stream()
                                                   .allMatch(slice -> Rows.activeCount(m,
                                                                                       slice.artifact()) > 0))
                           .or(false);
    }

    private static ClusterModel succeedIfComplete(ClusterModel m, Ctx ctx, BlueprintId id) {
        var apply = m.applies.get(id);

        if (apply.isEmpty() || !isDeployed(m, id) || succeededInFlight(m, id)) {
            return m;
        }

        var committed = m.outcomes.get(id);
        var outcome = DeploymentOutcomeValue.succeeded(ctx.nowMs(),
                                                       successorVersion(committed),
                                                       apply.map(DeploymentApplyValue::attemptId).or(""));
        var outcomeKey = new DeploymentOutcomeKey(id);
        var mutations = new ArrayList<KVCommand.Mutation<AetherKey, AetherValue>>();

        mutations.add(new KVCommand.Mutation<>(outcomeKey,
                                               committed.map(v -> (AetherValue) v),
                                               Option.some((AetherValue) outcome)));
        apply.onPresent(value -> mutations.add(new KVCommand.Mutation<>(new DeploymentApplyKey(id),
                                                                        Option.some((AetherValue) value),
                                                                        Option.none())));
        resetRetries(m, id);
        ctx.emit(new ClusterEffect.Log("deployment " + id.asString() + " deployed: " + coverage(m, id)));
        Outbox.direct(m, TxDraft.draft(SubmitKind.SUCCEEDED, outcomeKey, mutations));

        return m;
    }

    /// R-4.2.3: the retry counts of the declared slices ride the verdict.
    private static ClusterModel resetRetries(ClusterModel m, BlueprintId id) {
        m.blueprints.get(id)
                    .map(value -> value.blueprint()
                                       .loadOrder())
                    .or(List.of())
                    .forEach(slice -> m.judgments.get(slice.artifact())
                                                 .filter(judgment -> !judgment.retries()
                                                                              .isEmpty())
                                                 .onPresent(judgment -> judgment.retries()
                                                                                .keySet()
                                                                                .stream()
                                                                                .sorted()
                                                                                .forEach(node -> Outbox.artifact(m,
                                                                                                                 slice.artifact(),
                                                                                                                 intent -> intent.withOp(new JudgmentOp.ResetRetries(node))))));

        return m;
    }

    static boolean succeededInFlight(ClusterModel m, BlueprintId id) {
        return inFlight(m, SubmitKind.SUCCEEDED, new DeploymentOutcomeKey(id));
    }

    /// Whether a draft of `kind` on `key` is submitted and unsettled, or waits in the outbox.
    static boolean inFlight(ClusterModel m, SubmitKind kind, AetherKey key) {
        return m.submitted.values()
                          .stream()
                          .flatMap(submitted -> submitted.drafts()
                                                         .stream())
                          .anyMatch(draft -> draft.kind() == kind && draft.key()
                                                                          .equals(key)) || m.outbox.stream()
                                                                                                   .anyMatch(draft -> draft.kind() == kind && draft.key()
                                                                                                                                                   .equals(key));
    }

    /// "n of m" (R-2.1): the verdict states the coverage and never implies every instance is ACTIVE.
    static String coverage(ClusterModel m, BlueprintId id) {
        return m.blueprints.get(id)
                           .map(value -> Blueprints.declared(value.blueprint())
                                                   .stream()
                                                   .map(slice -> slice.artifact()
                                                                      .asString()
                                                                + " " + Rows.activeCount(m,
                                                                                         slice.artifact())
                                                                + " of " + slice.instances())
                                                   .toList()
                                                   .toString())
                           .or("");
    }

    static long successorVersion(Option<DeploymentOutcomeValue> committed) {
        return committed.map(outcome -> outcome.outcomeVersion() + 1)
                        .or(DeploymentOutcomeValue.FIRST_VERSION);
    }

    // -- rollback (R-4.1.6, NT-25, NT-26) ---------------------------------------------------------------------------
    /// A fatal failure of `artifact` under ALL_OR_NOTHING: each open apply that declares it is rolled back in one
    /// attempt-fenced transaction, unless the artifact is in a rolling update (B-055).
    static ClusterModel rollbackFor(ClusterModel m, Ctx ctx, Artifact artifact, String cause) {
        if (m.routings.containsKey(artifact.base())) {
            return m;
        }

        openApplies(m, artifact).forEach(id -> rollback(m,
                                                        ctx,
                                                        id,
                                                        List.of(artifact.asString()),
                                                        cause));

        return m;
    }

    private static ClusterModel rollback(ClusterModel m, Ctx ctx, BlueprintId id, List<String> failing, String cause) {
        if (rollbackInFlight(m, id)) {
            return m;
        }

        var blueprint = m.blueprints.get(id);
        var apply = m.applies.get(id);

        if (blueprint.isEmpty() || apply.isEmpty()) {
            return m;
        }

        var committed = m.outcomes.get(id);
        var attempt = apply.map(DeploymentApplyValue::attemptId).or("");
        var named = apply.flatMap(DeploymentApplyValue::previous);
        var previous = named.flatMap(recorded -> held(m, recorded));
        var unrestored = named.filter(_ -> previous.isEmpty()).map(recorded -> nothingRestored(id, recorded));
        var outcome = DeploymentOutcomeValue.rolledBack(failing,
                                                        unrestored.map(told -> cause + "; " + told).or(cause),
                                                        ctx.nowMs(),
                                                        successorVersion(committed),
                                                        attempt);
        var outcomeKey = new DeploymentOutcomeKey(id);
        var newer = previous.flatMap(restored -> newerPublish(m, id, restored));
        var putBack = previous.filter(_ -> newer.isEmpty());
        var mutations = new ArrayList<KVCommand.Mutation<AetherKey, AetherValue>>();
        // The targets go first: the notifications follow the order of the mutations, and the removal of the rolled-back version reads the owner a
        // target names.
        mutations.addAll(restoredTargets(m, ctx, blueprint, putBack));
        mutations.addAll(restoration(m, id, blueprint, previous, attempt));
        mutations.add(new KVCommand.Mutation<>(outcomeKey,
                                               committed.map(v -> (AetherValue) v),
                                               Option.some((AetherValue) outcome)));
        apply.onPresent(value -> mutations.add(new KVCommand.Mutation<>(new DeploymentApplyKey(id),
                                                                        Option.some((AetherValue) value),
                                                                        Option.none())));
        mutations.addAll(repointedApplies(m, id, previous.map(restored -> standing(id, restored, attempt))));
        var witnesses = newer.map(value -> List.of(Blueprints.ownerWitness(m,
                                                                           value.blueprint().id())))
                             .or(() -> overtakerWitnesses(m, blueprint, putBack));

        Outbox.direct(m,
                      TxDraft.draft(SubmitKind.ROLLBACK, new AppBlueprintKey(id), mutations).withGuards(witnesses));

        return m;
    }

    /// #4534: the apply named `predecessor`, and [#held] has nothing to deploy for it: its own rollback removed it. A first publish names none.
    private static String nothingRestored(BlueprintId id, AppBlueprintValue predecessor) {
        return id.asString()
             + " was rolled back and nothing was restored: its predecessor " + predecessor.blueprint()
                                                                                          .id()
                                                                                          .asString()
             + " was rolled back too, so there is no earlier version to go back to. Publish an earlier version again.";
    }

    /// #4534: a rollback whose outcome says that nothing was restored is told to the operator once it was accepted. A refused one changed nothing
    /// and tells nothing.
    static ClusterModel accepted(ClusterModel m, Ctx ctx, TxDraft draft) {
        if (draft.kind() == SubmitKind.ROLLBACK && draft.key() instanceof AppBlueprintKey(var id)) {
            toldInOutcome(id, draft).onPresent(told -> ctx.warn(NOTHING_RESTORED,
                                                                id.asString(),
                                                                told)
                                                          .emit(ClusterEffect.LogWarning.logWarning(told)));
        }

        return m;
    }

    private static Option<String> toldInOutcome(BlueprintId id, TxDraft rollback) {
        return Option.from(rollback.mutations()
                                   .stream()
                                   .filter(mutation -> mutation.key()
                                                               .equals(new DeploymentApplyKey(id)))
                                   .findFirst())
                     .flatMap(KVCommand.Mutation::expected)
                     .filter(DeploymentApplyValue.class::isInstance)
                     .map(DeploymentApplyValue.class::cast)
                     .flatMap(DeploymentApplyValue::previous)
                     .map(predecessor -> nothingRestored(id, predecessor))
                     .filter(told -> outcomeSays(rollback, told));
    }

    private static boolean outcomeSays(TxDraft rollback, String told) {
        return rollback.mutations()
                       .stream()
                       .anyMatch(mutation -> mutation.replacement()
                                                     .filter(value -> value instanceof DeploymentOutcomeValue outcome && outcome.cause()
                                                                                                                                .endsWith(told))
                                                     .isPresent());
    }

    /// #4534: the previous record an apply holds only points to a version. If a rollback put another record of that version back since, the
    /// stored record stands and its content is deployed: the recorded copy is content that already failed.
    /// Without a stored record the copy is deployed only if the version was deleted, which takes its outcome along. A version its own rollback
    /// removed is not: an apply committed while that rollback was in flight still names it, because [#repointedApplies] could not see that apply.
    private static Option<AppBlueprintValue> held(ClusterModel m, AppBlueprintValue recorded) {
        var stored = m.blueprints.get(recorded.blueprint().id());

        return stored.filter(value -> rolledBack(m, value))
                     .filter(value -> !value.equals(underAttempt(recorded,
                                                                 value.attemptId())))
                     .orElse(() -> Option.some(recorded).filter(copy -> stored.isPresent() || !rolledBack(m, copy)));
    }

    /// #4534: every other open apply that recorded the version this rollback takes back gets what the rollback leaves in its place ([#otherThan]),
    /// so the transaction leaves none of them naming itself or a version without a row. Each put expects the apply as it was read: one that closed
    /// or changed meanwhile refuses the rollback, and it is decided anew. The apply of a deleted blueprint is left to its removal, which expects
    /// the record as the delete saw it.
    private static List<KVCommand.Mutation<AetherKey, AetherValue>> repointedApplies(ClusterModel m,
                                                                                     BlueprintId id,
                                                                                     Option<AppBlueprintValue> standing) {
        return m.applies.entries()
                        .stream()
                        .filter(entry -> !entry.getKey()
                                               .equals(id) && m.blueprints.containsKey(entry.getKey()))
                        .filter(entry -> Blueprints.isOpen(m,
                                                           entry.getKey(),
                                                           entry.getValue()))
                        .filter(entry -> names(entry.getValue(),
                                               id))
                        .sorted(Comparator.comparing(entry -> entry.getKey()
                                                                   .asString()))
                        .map(entry -> repointed(entry.getKey(),
                                                entry.getValue(),
                                                otherThan(entry.getKey(),
                                                          standing)))
                        .toList();
    }

    /// What the open apply of `id` can go back to: a version whose row this transaction leaves in place, other than `id` itself. With none, `id` ends
    /// like a failed first publish.
    private static Option<AppBlueprintValue> otherThan(BlueprintId id, Option<AppBlueprintValue> standing) {
        return standing.filter(left -> !left.blueprint()
                                            .id()
                                            .equals(id));
    }

    private static boolean names(DeploymentApplyValue apply, BlueprintId id) {
        return apply.previous()
                    .filter(recorded -> recorded.blueprint()
                                                .id()
                                                .equals(id))
                    .isPresent();
    }

    private static KVCommand.Mutation<AetherKey, AetherValue> repointed(BlueprintId id,
                                                                        DeploymentApplyValue apply,
                                                                        Option<AppBlueprintValue> previous) {
        return new KVCommand.Mutation<>(new DeploymentApplyKey(id),
                                        Option.some((AetherValue) apply),
                                        Option.some((AetherValue) new DeploymentApplyValue(apply.attemptId(),
                                                                                           previous,
                                                                                           apply.openedAt())));
    }

    /// The record the rollback of `id` leaves: a same-id restore is stored under the attempt it rolls back ([#restoration]).
    private static AppBlueprintValue standing(BlueprintId id, AppBlueprintValue restored, String attempt) {
        return restored.blueprint()
                       .id()
                       .equals(id)
               ? underAttempt(restored, attempt)
               : restored;
    }

    /// The attempt of `value` ended rolled back: a stored `value` is what that rollback restored and no publish of its own.
    private static boolean rolledBack(ClusterModel m, AppBlueprintValue value) {
        return m.outcomes.get(value.blueprint().id())
                         .filter(outcome -> outcome.describesAttempt(value.attemptId()))
                         .filter(outcome -> outcome.status() == DeploymentOutcomeStatus.ROLLED_BACK)
                         .isPresent();
    }

    /// #4395: the committed row of the version the rollback of `id` restores, if that version was published again after `restored` was recorded.
    /// The rollback leaves that publish its row and its targets, and witnesses the row, so a publish deleted meanwhile refuses the rollback.
    /// The row a rolled-back publish left is `restored` under the attempt of that publish: it is no newer publish.
    private static Option<AppBlueprintValue> newerPublish(ClusterModel m, BlueprintId id, AppBlueprintValue restored) {
        var restoredId = restored.blueprint().id();

        return m.blueprints.get(restoredId)
                           .filter(_ -> !restoredId.equals(id))
                           .filter(committed -> !committed.attemptId()
                                                          .equals(restored.attemptId()))
                           .filter(committed -> !committed.equals(underAttempt(restored,
                                                                               committed.attemptId())));
    }

    private static AppBlueprintValue underAttempt(AppBlueprintValue value, String attempt) {
        return AppBlueprintValue.appBlueprintValue(value.blueprint(),
                                                   value.registerOnly(),
                                                   attempt,
                                                   value.declaredRoutes(),
                                                   value.publishedAt());
    }

    private static List<KVCommand.Mutation<AetherKey, AetherValue>> restoredTargets(ClusterModel m,
                                                                                    Ctx ctx,
                                                                                    Option<AppBlueprintValue> rolledBack,
                                                                                    Option<AppBlueprintValue> previous) {
        return Option.all(rolledBack, previous)
                     .map((rolled, restored) -> Blueprints.rollbackTargets(m, ctx, rolled, restored))
                     .or(List.of());
    }

    private static List<KVCommand.ReadWitness<AetherKey>> overtakerWitnesses(ClusterModel m,
                                                                             Option<AppBlueprintValue> rolledBack,
                                                                             Option<AppBlueprintValue> previous) {
        return Option.all(rolledBack, previous)
                     .map((rolled, restored) -> Blueprints.rollbackWitnesses(m, rolled, restored))
                     .or(List.of());
    }

    /// `value` is what an apply overwrote, so a put of exactly this value is the rollback of that apply: a publish is stamped anew.
    static boolean isPreviousOfAnApply(ClusterModel m, AppBlueprintValue value) {
        return m.applies.values()
                        .stream()
                        .anyMatch(apply -> apply.previous()
                                                .equals(Option.some(value)));
    }

    /// R-4.1.2: `previous` is the same-id value the attempt overwrote, or the blueprint of the prior committed version
    /// (a different id), or none, which means delete. A same-id restore carries the rolled-back attempt's id so the
    /// ROLLED_BACK terminal attributes to the committed blueprint and closes it (#972); a different-id restore keeps its own
    /// committed attempt id and the rolled-back blueprint is removed, unless a newer publish of that id stands ([#newerPublish]). Targets of
    /// slices the attempt added go with it.
    private static List<KVCommand.Mutation<AetherKey, AetherValue>> restoration(ClusterModel m,
                                                                                BlueprintId id,
                                                                                Option<AppBlueprintValue> rolledBack,
                                                                                Option<AppBlueprintValue> previous,
                                                                                String attempt) {
        var mutations = new ArrayList<KVCommand.Mutation<AetherKey, AetherValue>>();
        var key = new AppBlueprintKey(id);

        previous.fold(() -> mutations.add(new KVCommand.Mutation<>(key,
                                                                   rolledBack.map(v -> (AetherValue) v),
                                                                   Option.none())),
                      restored -> restore(m, id, rolledBack, restored, attempt, mutations));

        return mutations;
    }

    private static boolean restore(ClusterModel m,
                                   BlueprintId id,
                                   Option<AppBlueprintValue> rolledBack,
                                   AppBlueprintValue restored,
                                   String attempt,
                                   List<KVCommand.Mutation<AetherKey, AetherValue>> mutations) {
        var restoredId = restored.blueprint().id();
        var newer = newerPublish(m, id, restored);

        if (restoredId.equals(id)) {
            mutations.add(new KVCommand.Mutation<>(new AppBlueprintKey(id),
                                                   rolledBack.map(v -> (AetherValue) v),
                                                   Option.some((AetherValue) underAttempt(restored, attempt))));
        } else {
            if (newer.isEmpty()) {
                mutations.add(new KVCommand.Mutation<>(new AppBlueprintKey(restoredId),
                                                       m.blueprints.get(restoredId).map(v -> (AetherValue) v),
                                                       Option.some((AetherValue) restored)));
            }

            mutations.add(new KVCommand.Mutation<>(new AppBlueprintKey(id),
                                                   rolledBack.map(v -> (AetherValue) v),
                                                   Option.none()));
        }

        rolledBack.onPresent(rolled -> mutations.addAll(removedTargets(m, rolled, newer.or(restored))));

        return true;
    }

    /// The slices the rolled-back attempt added (their base is not declared by the restored blueprint): their targets go, except where a later
    /// publish overtook the base or another application holds it (#4049).
    private static List<KVCommand.Mutation<AetherKey, AetherValue>> removedTargets(ClusterModel m,
                                                                                   AppBlueprintValue rolledBack,
                                                                                   AppBlueprintValue restored) {
        var kept = restored.blueprint().loadOrder().stream().map(slice -> slice.artifact()
                                                                               .base()).toList();

        return rolledBack.blueprint()
                         .loadOrder()
                         .stream()
                         .map(slice -> slice.artifact()
                                            .base())
                         .filter(base -> !kept.contains(base) && Blueprints.overtaker(m, rolledBack, base).isEmpty())
                         .filter(base -> !Blueprints.heldAgainst(m, rolledBack, base))
                         .distinct()
                         .flatMap(base -> m.targets.get(base)
                                                   .stream()
                                                   .map(target -> removal(base, target)))
                         .toList();
    }

    private static KVCommand.Mutation<AetherKey, AetherValue> removal(ArtifactBase base,
                                                                      AetherValue.SliceTargetValue target) {
        return new KVCommand.Mutation<>(new SliceTargetKey(base), Option.some((AetherValue) target), Option.none());
    }

    /// #2864: a rollback of a blueprint that declares `artifact` is queued or in flight.
    static boolean rollingBack(ClusterModel m, Artifact artifact) {
        return Idx.members(m.blueprintsByArtifact, artifact)
                  .toList()
                  .stream()
                  .anyMatch(id -> rollbackInFlight(m, id));
    }

    /// A rollback of `id`, queued or in flight, puts `restored` back.
    static boolean rollsBackTo(ClusterModel m, BlueprintId id, AppBlueprintValue restored) {
        return Stream.concat(m.submitted.values().stream().flatMap(submitted -> submitted.drafts()
                                                                                         .stream()),
                             m.outbox.stream())
                     .filter(draft -> draft.kind() == SubmitKind.ROLLBACK && draft.key()
                                                                                  .equals(new AppBlueprintKey(id)))
                     .flatMap(draft -> draft.mutations()
                                            .stream())
                     .anyMatch(mutation -> mutation.replacement()
                                                   .equals(Option.some((AetherValue) restored)));
    }

    private static boolean rollbackInFlight(ClusterModel m, BlueprintId id) {
        var key = new AppBlueprintKey(id);

        return m.submitted.values()
                          .stream()
                          .flatMap(submitted -> submitted.drafts()
                                                         .stream())
                          .anyMatch(draft -> draft.kind() == SubmitKind.ROLLBACK && draft.key()
                                                                                         .equals(key)) || m.outbox.stream()
                                                                                                                  .anyMatch(draft -> draft.kind() == SubmitKind.ROLLBACK && draft.key()
                                                                                                                                                                                 .equals(key));
    }

    // -- the apply deadline (R-4.1.7, #970) ------------------------------------------------------------------------
    /// ALL_OR_NOTHING: the apply that never resolved is rolled back like a retry exhaustion (#922), with the cause `apply-deadline-exceeded`
    /// and the slices that are not ACTIVE as the failing ones.
    static ClusterModel rollbackOnDeadline(ClusterModel m, Ctx ctx, BlueprintId id, List<String> failing) {
        return rollback(m, ctx, id, failing, Deadlines.cause(m, id));
    }

    /// BEST_EFFORT: the apply that never resolved is closed FAILED with the slices that are not ACTIVE, in one transaction with the apply
    /// record's removal; nothing is rolled back. The outcome of an open apply is IN_PROGRESS or absent, so no earlier failure needs merging.
    static ClusterModel failOnDeadline(ClusterModel m, Ctx ctx, BlueprintId id, List<String> failing) {
        var apply = m.applies.get(id);
        var outcomeKey = new DeploymentOutcomeKey(id);

        if (apply.isEmpty() || inFlight(m, SubmitKind.OUTCOME, outcomeKey)) {
            return m;
        }

        var committed = m.outcomes.get(id);
        var outcome = DeploymentOutcomeValue.failed(failing,
                                                    Deadlines.cause(m, id),
                                                    ctx.nowMs(),
                                                    successorVersion(committed),
                                                    apply.map(DeploymentApplyValue::attemptId).or(""));
        var mutations = new ArrayList<KVCommand.Mutation<AetherKey, AetherValue>>();

        mutations.add(new KVCommand.Mutation<>(outcomeKey,
                                               committed.map(v -> (AetherValue) v),
                                               Option.some((AetherValue) outcome)));
        apply.onPresent(value -> mutations.add(new KVCommand.Mutation<>(new DeploymentApplyKey(id),
                                                                        Option.some((AetherValue) value),
                                                                        Option.none())));
        Outbox.direct(m, TxDraft.draft(SubmitKind.OUTCOME, outcomeKey, mutations));

        return m;
    }

    // -- BEST_EFFORT (B-056) ----------------------------------------------------------------------------------------
    /// BEST_EFFORT: the failure joins the FAILED outcome record of the owning blueprint, in the artifact's own
    /// transaction. The failing slices of one drain merge into one record.
    static ClusterModel recordBestEffortFailure(ClusterModel m, Ctx ctx, Artifact artifact, String cause) {
        outcomeOwner(m, artifact).onPresent(id -> mergeFailure(m, ctx, id, artifact, cause));

        return m;
    }

    /// The owning blueprint of a failure: the blueprint mirror first, the committed target's owner when the mirror cannot
    /// answer (#805).
    private static Option<BlueprintId> outcomeOwner(ClusterModel m, Artifact artifact) {
        return Idx.members(m.blueprintsByArtifact, artifact)
                  .toList()
                  .stream()
                  .sorted(Comparator.comparing(BlueprintId::asString))
                  .findFirst()
                  .map(Option::some)
                  .orElseGet(() -> Schemas.owner(m, artifact));
    }

    private static ClusterModel mergeFailure(ClusterModel m, Ctx ctx, BlueprintId id, Artifact artifact, String cause) {
        var key = new DeploymentOutcomeKey(id);
        var committed = m.outcomes.get(id);
        var attempt = attemptOf(m, id);
        var slices = new ArrayList<String>(committed.filter(outcome -> outcome.describesAttempt(attempt))
                                                    .map(DeploymentOutcomeValue::failingSlices)
                                                    .or(List.of()));

        slices.addAll(drainFailures(m, key));
        if (!slices.contains(artifact.asString())) {
            slices.add(artifact.asString());
        }

        var value = DeploymentOutcomeValue.failed(slices, cause, ctx.nowMs(), successorVersion(committed), attempt);
        var mutation = new KVCommand.Mutation<AetherKey, AetherValue>(key,
                                                                      committed.map(v -> (AetherValue) v),
                                                                      Option.some((AetherValue) value));

        Outbox.artifact(m, artifact, intent -> intent.withExtra(mutation));

        return m;
    }

    /// The failing slices already merged into this drain's outcome mutation (removed here, re-added merged).
    private static List<String> drainFailures(ClusterModel m, AetherKey key) {
        return m.artifactIntents.entries()
                                .stream()
                                .flatMap(entry -> takeFailures(m,
                                                               entry.getKey(),
                                                               entry.getValue(),
                                                               key).stream())
                                .toList();
    }

    /// The failing slices of the outcome extras of `key` that one artifact's intent holds; the intent keeps its other extras.
    private static List<String> takeFailures(ClusterModel m, Artifact artifact, ArtifactIntent intent, AetherKey key) {
        var kept = intent.extras().stream().filter(extra -> !extra.key()
                                                                  .equals(key)).toList();
        var taken = intent.extras()
                          .stream()
                          .filter(extra -> extra.key()
                                                .equals(key))
                          .flatMap(extra -> extra.replacement()
                                                 .stream())
                          .flatMap(value -> ((DeploymentOutcomeValue) value).failingSlices()
                                                                            .stream())
                          .toList();

        if (kept.size() != intent.extras().size()) {
            m.artifactIntents = m.artifactIntents.put(artifact,
                                                      new ArtifactIntent(intent.ops(),
                                                                         intent.goals(),
                                                                         kept,
                                                                         intent.routed()));
        }

        return taken;
    }

    record unused() implements Outcomes {}
}
