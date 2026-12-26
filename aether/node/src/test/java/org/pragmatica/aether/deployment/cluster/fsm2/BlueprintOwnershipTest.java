// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.Set;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.Settlement;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.SubmitKind;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentOutcomeKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.LcSupport.*;
import static org.assertj.core.api.Assertions.assertThat;


/// #4049: a blueprint delete removes a slice target only when the committed target records the deleted blueprint as its owner. A blueprint
/// that is only registered owns nothing, and the order in which a new leader reads the blueprints decides nothing: the harness hands a new
/// leader its snapshot sorted by key, so the version named last is the one indexed last.
class BlueprintOwnershipTest {
    private static final String V1 = "org.example:app:1.0.0";
    private static final String V2 = "org.example:app:2.0.0";
    private static final String FOREIGN = "org.example:other:1.0.0";
    private static final String THIRD = "org.example:third:1.0.0";
    private static final SliceTargetKey BILLING_TARGET = new SliceTargetKey(BILLING.base());
    private static final SliceTargetKey TARGET = new SliceTargetKey(ORDERS.base());

    /// Every deploy is published a millisecond after the one before it, as in production: at equal times the higher id is the later one.
    private static void deploy(FsmHarness h, String id, String attempt, Artifact artifact) {
        var value = blueprint(id, false, attempt, slice(artifact, 1, 1, Set.of()));

        publish(h,
                AppBlueprintValue.appBlueprintValue(value.blueprint(),
                                                    value.registerOnly(),
                                                    value.attemptId(),
                                                    value.declaredRoutes(),
                                                    ++h.wallMs));
    }

    private static void register(FsmHarness h, String id, Artifact artifact) {
        h.seed(new AppBlueprintKey(blueprintId(id)), blueprint(id, true, "registered", slice(artifact, 1, 1, Set.of())));
        h.drain();
    }

    private static void delete(FsmHarness h, String id) {
        h.clearLog();
        h.seedRemove(new AppBlueprintKey(blueprintId(id)));
        h.drain();
    }

    private static FsmHarness changeLeader(FsmHarness h) {
        h.deliver(new ClusterInput.Deactivate());
        h.commitLeader(FsmHarness.SELF, 3L);
        h.drain();

        return h.activate();
    }

    private static void changeLeaderIf(FsmHarness h, boolean newLeader) {
        if (newLeader) {
            changeLeader(h);
        }
    }

    private static Option<SliceTargetValue> target(FsmHarness h) {
        return h.store.get(TARGET)
                      .filter(SliceTargetValue.class::isInstance)
                      .map(SliceTargetValue.class::cast);
    }

    private static Option<Version> targetVersion(FsmHarness h) {
        return target(h).map(SliceTargetValue::currentVersion);
    }

    private static void assertOwner(FsmHarness h, String id) {
        assertThat(target(h).map(SliceTargetValue::owningBlueprint)).as("control: the owner the committed target records")
                  .isEqualTo(Option.some(blueprintId(id)));
    }

    private static Option<BlueprintId> billingOwner(FsmHarness h) {
        return h.store.get(BILLING_TARGET)
                      .filter(SliceTargetValue.class::isInstance)
                      .map(SliceTargetValue.class::cast)
                      .map(SliceTargetValue::owningBlueprint);
    }

    private static boolean applyIsOpen(FsmHarness h, String id) {
        return h.model()
                .apply(blueprintId(id))
                .filter(apply -> Blueprints.isOpen(h.model(),
                                                   apply))
                .isPresent();
    }

    /// The node follows both goals of a deployment, LOADED and then ACTIVE, so the apply of `id` ends.
    private static void runs(FsmHarness h, String id, Artifact artifact) {
        followed(h, artifact);
        followed(h, artifact);
        assertThat(applyIsOpen(h, id)).as("control: the apply of %s has ended", id).isFalse();
    }

    /// The core that has the goal follows it; the others have none to follow.
    private static void followed(FsmHarness h, Artifact artifact) {
        node(h, CORE_1, 11).follows(artifact);
        node(h, CORE_2, 12).follows(artifact);
        node(h, CORE_3, 13).follows(artifact);
        h.drain();
    }

    /// 1.0.0 is deployed and its apply has ended.
    private static FsmHarness running() {
        var h = deployed(1);

        runs(h, V1, ORDERS);

        return h;
    }

    // Red when: the blueprint indexed last counts as the owner, so a register-only version takes the running one's target with it.
    @ParameterizedTest(name = "new leader: {0}")
    @ValueSource(booleans = {false, true})
    void deletingARegisterOnlyVersion_removesNothingOfTheRunningOne(boolean newLeader) {
        var h = running();

        register(h, V2, ORDERS);
        changeLeaderIf(h, newLeader);
        assertOwner(h, V1);
        delete(h, V2);
        assertThat(h.submits(SubmitKind.BLUEPRINT_REMOVAL)).as("nothing of the running 1.0.0 is removed").isEmpty();
        assertThat(targetVersion(h)).isEqualTo(Option.some(ORDERS.version()));
    }

    // Red when: the same, while 1.0.0's apply is open. Its re-drive declares the target again, so only the submit shows the fault.
    @ParameterizedTest(name = "new leader: {0}")
    @ValueSource(booleans = {false, true})
    void deletingARegisterOnlyVersion_whileTheOtherIsStillDeploying_submitsNoRemoval(boolean newLeader) {
        var h = deployed(1);

        register(h, V2, ORDERS);
        changeLeaderIf(h, newLeader);
        assertThat(applyIsOpen(h, V1)).as("control: the apply of 1.0.0 is open").isTrue();
        assertOwner(h, V1);
        delete(h, V2);
        assertThat(h.submits(SubmitKind.BLUEPRINT_REMOVAL)).as("nothing of the deploying 1.0.0 is removed").isEmpty();
        assertThat(targetVersion(h)).isEqualTo(Option.some(ORDERS.version()));
    }

    // Red when: a register-only version takes the ownership over, so the deployed one's delete leaves its slice running.
    @ParameterizedTest(name = "new leader: {0}")
    @ValueSource(booleans = {false, true})
    void deletingTheDeployedVersion_besideARegisterOnlyOne_removesItsTarget(boolean newLeader) {
        var h = running();

        register(h, V2, ORDERS);
        changeLeaderIf(h, newLeader);
        assertOwner(h, V1);
        delete(h, V1);
        assertThat(target(h)).isEqualTo(Option.none());
    }

    // Red when: the delete of the owner leaves the target, because a version that was only registered declares the slice version that runs and
    // the owner no longer does.
    @Test
    void deletingTheOwnerThatNoLongerDeclaresWhatRuns_besideARegisterOnlyVersionThatDoes_removesItsTarget() {
        var h = running();

        register(h, V2, ORDERS);
        register(h, V1, ORDERS_V2);
        assertOwner(h, V1);
        assertThat(targetVersion(h)).as("control: what runs").isEqualTo(Option.some(ORDERS.version()));
        delete(h, V1);
        assertThat(target(h)).isEqualTo(Option.none());
    }

    // Red when: the owner is taken from the order the blueprints were indexed in.
    @ParameterizedTest(name = "{1} replaced {0}, new leader: {2}")
    @CsvSource({V1 + "," + V2 + ",false", V1 + "," + V2 + ",true", V2 + "," + V1 + ",false", V2 + "," + V1 + ",true"})
    void deletingTheReplacedVersion_keepsTheTargetOfTheRunningOne(String replaced, String running, boolean newLeader) {
        var h = active();

        deploy(h, replaced, "attempt-1", ORDERS);
        deploy(h, running, "attempt-2", ORDERS_V2);
        changeLeaderIf(h, newLeader);
        assertOwner(h, running);
        delete(h, replaced);
        assertThat(targetVersion(h)).isEqualTo(Option.some(ORDERS_V2.version()));
        delete(h, running);
        assertThat(target(h)).as("the running version's own delete removes it").isEqualTo(Option.none());
    }

    // Red when: a target put in flight counts as the committed target: the committed one still belongs to 1.0.0.
    @Test
    void deletingAVersionWhoseTargetIsStillInFlight_keepsTheCommittedTargetOfAnother() {
        var h = running();

        h.holdKinds = Set.of(SubmitKind.TARGETS);
        deploy(h, V2, "attempt-2", ORDERS_V2);
        assertOwner(h, V1);
        delete(h, V2);
        assertThat(targetVersion(h)).isEqualTo(Option.some(ORDERS.version()));
    }

    // Red when: the delete of the replaced version ignores the put in flight of the version that takes the slice over.
    @Test
    void deletingTheOwner_whileAnotherVersionTakesTheSliceOver_keepsTheTarget() {
        var h = running();

        h.holdKinds = Set.of(SubmitKind.TARGETS);
        deploy(h, V2, "attempt-2", ORDERS_V2);
        delete(h, V1);
        assertThat(targetVersion(h)).isEqualTo(Option.some(ORDERS.version()));
    }

    // Red when: the replay of a removal that failed asks the indexing order whether the target is declared again.
    @Test
    void failedRemoval_besideAReplacedVersionIndexedLast_isReplayed() {
        var h = active();

        deploy(h, V2, "attempt-1", ORDERS_V2);
        runs(h, V2, ORDERS_V2);
        deploy(h, V1, "attempt-2", ORDERS);
        runs(h, V1, ORDERS);
        changeLeader(h);
        h.policy = FsmHarness.SettlePolicy.FAIL_AND_HOLD;
        delete(h, V1);
        h.policy = FsmHarness.SettlePolicy.APPLY;
        assertThat(targetVersion(h)).as("control: the removal did not commit").isEqualTo(Option.some(ORDERS.version()));
        h.advance(h.settings.timing().retryBase() + 1_000L);
        assertThat(target(h)).isEqualTo(Option.none());
    }

    // Red when: the target of a deleted version is left as it was beside a version that is still deploying: that one takes the slice over.
    @Test
    void failedRemoval_besideAVersionStillDeploying_leavesTheSliceToThatVersion() {
        var h = running();

        h.holdKinds = Set.of(SubmitKind.TARGETS);
        deploy(h, V2, "attempt-2", ORDERS_V2);
        h.holdKinds = Set.of();
        assertThat(applyIsOpen(h, V2)).as("control: the apply of 2.0.0 is open").isTrue();
        assertOwner(h, V1);
        h.policy = FsmHarness.SettlePolicy.FAIL_AND_HOLD;
        delete(h, V1);
        h.policy = FsmHarness.SettlePolicy.APPLY;
        h.advance(h.settings.timing().awaitedTarget() + h.settings.timing().tick() * 2);
        assertOwner(h, V2);
        assertThat(targetVersion(h)).isEqualTo(Option.some(ORDERS_V2.version()));
    }

    // Red when: a replaced version that is still published keeps the target of a deleted one from being an orphan.
    @Test
    void removalLostWithTheTerm_besideAReplacedVersion_isMadeUpByTheNewLeader() {
        var h = running();

        deploy(h, V2, "attempt-2", ORDERS_V2);
        runs(h, V2, ORDERS_V2);
        h.policy = FsmHarness.SettlePolicy.LOSE;
        delete(h, V2);
        h.policy = FsmHarness.SettlePolicy.APPLY;
        changeLeader(h);
        assertThat(targetVersion(h)).as("control: the orphan is committed").isEqualTo(Option.some(ORDERS_V2.version()));
        h.advance(h.settings.timing().tick() * 6);
        assertThat(target(h)).isEqualTo(Option.none());
    }

    // Red when: a rejected blueprint, which a new leader indexes like any other, becomes the owner and the owner's next publish is rejected.
    @Test
    void ownersRepublish_afterALeaderChange_isNotRejectedForARejectedBlueprint() {
        var h = running();

        deploy(h, FOREIGN, "attempt-9", ORDERS);
        assertThat(h.warns("blueprint-rejected")).as("control: the foreign blueprint is rejected").hasSize(1);
        changeLeader(h);
        h.clearLog();
        deploy(h, V1, "attempt-2", ORDERS_V2);
        assertThat(h.warns("blueprint-rejected")).isEmpty();
        assertThat(targetVersion(h)).isEqualTo(Option.some(ORDERS_V2.version()));
    }

    // Red when: a registration claims the slices it names against a blueprint that deploys them.
    @Test
    void aRegistration_doesNotKeepAnotherBlueprintFromDeploying() {
        var h = active();

        register(h, FOREIGN, ORDERS);
        deploy(h, V1, ATTEMPT, ORDERS);
        assertThat(h.warns("blueprint-rejected")).isEmpty();
        assertOwner(h, V1);
    }

    // Red when: a slice moves to another blueprint while the target that names its owner is committed, or stays taken once that target is gone.
    @Test
    void aSliceItsOwnerDropped_staysWithItUntilItsTargetIsGone_thenCanBeDeployedByAnotherBlueprint() {
        var h = running();

        deploy(h, V1, "attempt-2", BILLING);
        assertOwner(h, V1);
        deploy(h, FOREIGN, "attempt-9", ORDERS);
        assertThat(h.warns("blueprint-rejected")).hasSize(1);
        assertOwner(h, V1);
        // Neither a republish without the slice nor a delete after it removes this target (#4505), so the removal is committed here.
        h.clearLog();
        h.seedRemove(TARGET);
        h.drain();
        deploy(h, FOREIGN, "attempt-10", ORDERS);
        assertThat(h.warns("blueprint-rejected")).isEmpty();
        assertOwner(h, FOREIGN);
    }

    /// 2.0.0 of the owner drops ORDERS, and 1.0.0, which the target names, is deleted: the engine submits the removal of the target.
    private static FsmHarness dropped(Set<SubmitKind> held) {
        var h = running();

        deploy(h, V2, "attempt-2", BILLING);
        assertOwner(h, V1);
        h.holdKinds = held;
        delete(h, V1);
        assertThat(h.submits(SubmitKind.BLUEPRINT_REMOVAL)).as("control: the removal of the target is submitted")
                  .hasSize(1);

        return h;
    }

    private static void assertRefusedForTheOwner(FsmHarness h) {
        var foreign = blueprint(FOREIGN, false, "attempt-9", slice(ORDERS, 1, 1, Set.of()));
        var held = Blueprints.SliceHeld.sliceHeld(ORDERS.base(), blueprintId(V1));

        h.clearLog();
        deploy(h, FOREIGN, "attempt-9", ORDERS);
        assertThat(h.warns("blueprint-rejected")).singleElement()
                  .satisfies(warn -> assertThat(warn.message()).contains(ORDERS.base().asString(),
                                                                         V1,
                                                                         "delete that blueprint version"));
        assertThat(Blueprints.conflictingOwner(h.model(), foreign)).isEqualTo(Option.some(held));
        assertThat(h.submits(SubmitKind.TARGETS)).as("the refused blueprint writes no target").isEmpty();
        assertOwner(h, V1);
    }

    // Red when: a slice whose target is gone still belongs to the blueprint that dropped it.
    @Test
    void aSliceItsOwnerDropped_isFreeOnceItsTargetIsRemoved() {
        var h = dropped(Set.of());

        assertThat(target(h)).as("control: the removal has settled").isEqualTo(Option.none());
        assertThat(h.model().blueprints.containsKey(blueprintId(V2))).as("control: the owner's application is still published")
                  .isTrue();
        deploy(h, FOREIGN, "attempt-9", ORDERS);
        assertThat(h.warns("blueprint-rejected")).isEmpty();
        assertOwner(h, FOREIGN);
    }

    // Red when: a slice is free as soon as its owner is deleted, while the target that names the owner is still committed.
    @Test
    void aSliceItsOwnerDropped_isRefusedUntilTheRemovalOfItsTargetSettles() {
        assertRefusedForTheOwner(dropped(Set.of(SubmitKind.BLUEPRINT_REMOVAL)));
    }

    // Red when: a slice is free as soon as its owner stops declaring it. A republish without the slice removes no target, however long it
    // runs: if this control fails because the target is gone, the republish now removes it and the slice is rightly free.
    @Test
    void aSliceItsOwnerRepublishedWithout_keepsItsTargetAndIsRefused() {
        var h = running();

        deploy(h, V1, "attempt-2", BILLING);
        runs(h, V1, BILLING);
        var before = h.model().tickCount;

        for (int tick = 0; tick < 10; tick++) {
            h.advance(h.settings.timing().tick() + 1);
        }

        assertThat(h.model().tickCount - before).as("control: more ticks than an orphan target survives")
                  .isGreaterThan(2L * Orphans.ORPHAN_TARGET_TICKS);
        assertRefusedForTheOwner(h);
    }

    // Red when: the release of a failed put asks the blueprint indexed last, not the one the put names, for an open apply.
    @Test
    void failedPut_besideAnotherVersionIndexedLater_isReleasedForItsOwnersApply() {
        var h = active();

        h.holdKinds = Set.of(SubmitKind.TARGETS);
        deploy(h, V1, ATTEMPT, ORDERS);
        register(h, V2, ORDERS);
        assertThat(h.model().pendingTargetPuts.containsKey(ORDERS.base())).as("control: the put is in flight").isTrue();
        h.settleHeld(h.submits(SubmitKind.TARGETS).getFirst(),
                     new Settlement.Failed("injected"));
        assertThat(h.model().pendingTargetPuts.containsKey(ORDERS.base())).as("released, so the open apply sends it again")
                  .isFalse();
    }

    /// Publishes `slices` as a later blueprint of the other application, over `previous` if it had one.
    private static void deployForeign(FsmHarness h,
                                      String attempt,
                                      Option<AppBlueprintValue> previous,
                                      ResolvedSlice... slices) {
        publish(h, foreign(++h.wallMs, attempt, slices), previous);
    }

    private static AppBlueprintValue foreign(long publishedAt, String attempt, ResolvedSlice... slices) {
        var value = blueprint(FOREIGN, false, attempt, slices);

        return AppBlueprintValue.appBlueprintValue(value.blueprint(),
                                                   value.registerOnly(),
                                                   value.attemptId(),
                                                   value.declaredRoutes(),
                                                   publishedAt);
    }

    private static ResolvedSlice one(Artifact artifact) {
        return slice(artifact, 1, 1, Set.of());
    }

    /// The other application is refused, the rollback of the refusal is still in flight when the term ends, and a new leader has indexed the
    /// refused row and sent the rollback again. The caller holds [SubmitKind#ROLLBACK] from before the publish.
    private static void assertRefusedAndIndexed(FsmHarness h) {
        assertRefused(h);
        assertIndexedByANewLeader(h);
    }

    private static void assertRefused(FsmHarness h) {
        assertThat(h.warns("blueprint-rejected")).as("control: the other application is refused").hasSize(1);
    }

    private static void assertIndexedByANewLeader(FsmHarness h) {
        var sent = h.submits(SubmitKind.ROLLBACK).size();

        changeLeader(h);
        assertThat(h.model().blueprints.containsKey(blueprintId(FOREIGN))).as("control: the new leader indexed it")
                  .isTrue();
        assertThat(applyIsOpen(h, FOREIGN)).as("control: its apply is open").isTrue();
        assertThat(h.submits(SubmitKind.ROLLBACK)).as("control: the new leader sent the rollback again")
                  .hasSizeGreaterThan(sent);
    }

    /// The rollback the new leader sent commits.
    private static void commitRollback(FsmHarness h) {
        var rollback = h.submits(SubmitKind.ROLLBACK).getLast();

        h.holdKinds = Set.of();
        h.settleHeld(rollback,
                     h.applyHeld(rollback.correlationId()));
    }

    /// A refused publish ends by the rollback to what it replaced, and is reported as refused: an apply must not stay open for ever.
    private static void assertRefusalRolledBack(FsmHarness h) {
        var outcome = (DeploymentOutcomeValue) h.store.get(new DeploymentOutcomeKey(blueprintId(FOREIGN))).unwrap();

        assertThat(applyIsOpen(h, FOREIGN)).as("the apply of the refused blueprint has ended").isFalse();
        assertThat(outcome.status()).isEqualTo(DeploymentOutcomeStatus.ROLLED_BACK);
        assertThat(outcome.cause()).isEqualTo(Blueprints.REJECTED);
        assertThat(outcome.attemptId()).isEqualTo("attempt-9");
    }

    /// The refused publish replaced nothing, so its rollback leaves no record.
    private static void assertRefusedRecordRemoved(FsmHarness h) {
        assertRefusalRolledBack(h);
        assertThat(h.store.get(new AppBlueprintKey(blueprintId(FOREIGN)))).as("the refused record is removed")
                  .isEqualTo(Option.none());
    }

    private static void ticks(FsmHarness h, int count) {
        for (int tick = 0; tick < count; tick++) {
            h.advance(h.settings.timing().tick() + 1);
        }
    }

    // Red when: the intake re-drive declares the slices of an open apply without asking who holds them.
    @Test
    void refusedBlueprintAfterLeaderChange_ofAnotherVersion_isNotRedriven() {
        var h = running();

        h.holdKinds = Set.of(SubmitKind.ROLLBACK);
        deployForeign(h, "attempt-9", Option.none(), one(ORDERS_V2));
        assertRefusedAndIndexed(h);
        ticks(h, 10);
        assertOwner(h, V1);
        assertThat(targetVersion(h)).isEqualTo(Option.some(ORDERS.version()));
        commitRollback(h);
        assertRefusedRecordRemoved(h);
        assertOwner(h, V1);
        assertThat(targetVersion(h)).isEqualTo(Option.some(ORDERS.version()));
    }

    // Red when: the re-drive refuses only the held slice, or asks only about the slice that has no target: the blueprint is refused whole.
    @Test
    void refusedBlueprintAfterLeaderChange_withASliceNobodyHolds_declaresNothing() {
        var h = running();

        h.holdKinds = Set.of(SubmitKind.ROLLBACK);
        deployForeign(h, "attempt-9", Option.none(), one(ORDERS), one(BILLING));
        assertRefusedAndIndexed(h);
        ticks(h, 10);
        assertOwner(h, V1);
        assertThat(h.store.get(BILLING_TARGET)).as("no slice of a refused blueprint is declared")
                  .isEqualTo(Option.none());
        commitRollback(h);
        assertRefusedRecordRemoved(h);
        ticks(h, 10);
        assertOwner(h, V1);
        assertThat(h.store.get(BILLING_TARGET)).isEqualTo(Option.none());
    }

    // Red when: without a committed target the later publish, which was refused, wins the slice from the one that was accepted.
    @Test
    void refusedBlueprintAfterLeaderChange_whileTheOwnersTargetNeverCommitted_leavesTheSliceToTheOwner() {
        var h = active();

        h.holdKinds = Set.of(SubmitKind.TARGETS);
        deploy(h, V1, ATTEMPT, ORDERS);
        h.holdKinds = Set.of(SubmitKind.TARGETS, SubmitKind.ROLLBACK);
        deployForeign(h, "attempt-9", Option.none(), one(ORDERS_V2));
        assertThat(target(h)).as("control: no target is committed").isEqualTo(Option.none());
        assertRefusedAndIndexed(h);
        h.holdKinds = Set.of(SubmitKind.ROLLBACK);
        ticks(h, 10);
        assertOwner(h, V1);
        assertThat(targetVersion(h)).isEqualTo(Option.some(ORDERS.version()));
        commitRollback(h);
        assertRefusedRecordRemoved(h);
        assertOwner(h, V1);
        assertThat(targetVersion(h)).isEqualTo(Option.some(ORDERS.version()));
    }

    // Red when: a refused blueprint holds its other slices against an application that was accepted for them after the refusal, or its
    // rollback takes the slice that application declared.
    @Test
    void refusedBlueprintAfterLeaderChange_holdsNoSliceAgainstALaterApplication() {
        var h = running();

        h.holdKinds = Set.of(SubmitKind.ROLLBACK);
        deployForeign(h, "attempt-9", Option.none(), one(ORDERS_V2), one(BILLING));
        h.holdKinds = Set.of(SubmitKind.TARGETS, SubmitKind.ROLLBACK);
        deploy(h, THIRD, "attempt-3", BILLING);
        assertRefusedAndIndexed(h);
        assertThat(applyIsOpen(h, THIRD)).as("control: the apply of the accepted application is open").isTrue();
        assertThat(h.store.get(BILLING_TARGET)).as("control: its target never committed").isEqualTo(Option.none());
        h.holdKinds = Set.of(SubmitKind.ROLLBACK);
        ticks(h, 10);
        assertThat(billingOwner(h)).isEqualTo(Option.some(blueprintId(THIRD)));
        assertOwner(h, V1);
        commitRollback(h);
        assertRefusedRecordRemoved(h);
        assertThat(billingOwner(h)).isEqualTo(Option.some(blueprintId(THIRD)));
        assertOwner(h, V1);
    }

    // Red when: the rollback of a refused republish removes or rewrites the target of a slice that another application owns, or does not
    // put back what the publish replaced.
    @Test
    void refusedBlueprintAfterLeaderChange_rolledBack_keepsTheOwnersTarget() {
        var h = running();
        var previous = foreign(++h.wallMs, "attempt-8", one(BILLING));

        publish(h, previous);
        h.holdKinds = Set.of(SubmitKind.ROLLBACK);
        deployForeign(h, "attempt-9", Option.some(previous), one(BILLING), one(ORDERS));
        assertRefusedAndIndexed(h);
        commitRollback(h);
        assertRefusalRolledBack(h);
        assertThat(h.store.get(new AppBlueprintKey(blueprintId(FOREIGN)))
                          .map(AppBlueprintValue.class::cast)
                          .map(AppBlueprintValue::blueprint)).as("the predecessor is back")
                  .isEqualTo(Option.some(previous.blueprint()));
        h.clearLog();
        h.advance(h.settings.timing().applyDeadline() + h.settings.timing().tick() * 2);
        assertRefusalRolledBack(h);
        assertThat(h.submits(SubmitKind.ROLLBACK)).as("the refusal is closed once").isEmpty();
        assertThat(billingOwner(h)).isEqualTo(Option.some(blueprintId(FOREIGN)));
        assertOwner(h, V1);
        assertThat(targetVersion(h)).isEqualTo(Option.some(ORDERS.version()));
    }

    // Red when: the refused blueprint holds the slice after its apply ended, so the target of the deleted owner stays for ever.
    @Test
    void refusedBlueprintAfterLeaderChange_whoseOwnerIsDeleted_removesTheTargetThatNamesTheDeletedOwner() {
        var h = running();

        h.holdKinds = Set.of(SubmitKind.ROLLBACK);
        deployForeign(h, "attempt-9", Option.none(), one(ORDERS_V2));
        assertRefused(h);
        h.policy = FsmHarness.SettlePolicy.LOSE;
        delete(h, V1);
        h.policy = FsmHarness.SettlePolicy.APPLY;
        assertIndexedByANewLeader(h);
        commitRollback(h);
        assertRefusedRecordRemoved(h);
        assertOwner(h, V1);
        h.clearLog();
        ticks(h, 10);
        assertThat(target(h)).isEqualTo(Option.none());
        assertThat(h.submits(SubmitKind.ORPHAN_TARGET)).hasSize(1);
        assertThat(h.submits(SubmitKind.TARGETS)).as("the refused blueprint writes no target").isEmpty();
    }

    /// 1.0.0 runs and is deleted beside 2.0.0, its removal is lost with the term, and a new leader finds the target it left.
    private static void ownerDeletedAndRemovalLost(FsmHarness h) {
        h.policy = FsmHarness.SettlePolicy.LOSE;
        delete(h, V1);
        h.policy = FsmHarness.SettlePolicy.APPLY;
        changeLeader(h);
        assertThat(targetVersion(h)).as("control: the target the deleted version left is committed")
                  .isEqualTo(Option.some(ORDERS.version()));
    }

    // Red when: a version whose apply completed leaves the target with the version it replaced, because both declare the same slice version.
    @Test
    void completedApply_ofAVersionThatDeclaresTheRunningSliceVersion_takesTheTargetOver() {
        var h = running();

        assertOwner(h, V1);
        deploy(h, V2, "attempt-2", ORDERS);
        runs(h, V2, ORDERS);
        assertThat(((DeploymentOutcomeValue) h.store.get(new DeploymentOutcomeKey(blueprintId(V2))).unwrap()).status()).as("control: the apply of 2.0.0 completed")
                  .isEqualTo(DeploymentOutcomeStatus.SUCCEEDED);
        assertThat(targetVersion(h)).isEqualTo(Option.some(ORDERS.version()));
        assertThat(target(h).map(SliceTargetValue::owningBlueprint)).as("the owner is the version whose apply completed")
                  .isEqualTo(Option.some(blueprintId(V2)));
    }

    // Red when: a published version that declares another version of the slice and has no apply keeps the target of a deleted one.
    @Test
    void orphanTarget_besideARegisteredVersionThatDeclaresAnotherSliceVersion_isRemoved() {
        var h = running();

        register(h, V2, ORDERS_V2);
        ownerDeletedAndRemovalLost(h);
        ticks(h, 10);
        assertThat(target(h)).isEqualTo(Option.none());
        assertThat(h.submits(SubmitKind.ORPHAN_TARGET)).hasSize(1);
    }

    // Red when: a version that was only registered keeps the target of a deleted one, because it declares the slice version that runs.
    @Test
    void orphanTarget_besideARegisteredVersionThatDeclaresTheRunningSliceVersion_isRemoved() {
        var h = running();

        register(h, V2, ORDERS);
        ownerDeletedAndRemovalLost(h);
        ticks(h, 10);
        assertThat(target(h)).isEqualTo(Option.none());
        assertThat(h.submits(SubmitKind.ORPHAN_TARGET)).hasSize(1);
    }

    // Red when: the target is removed while another version has an open apply for the slice, or stays with a deleted owner once that apply
    // has ended without success.
    @Test
    void orphanTarget_besideAVersionWithAnOpenApply_isKeptUntilThatApplyEnds() {
        var h = running();

        h.holdKinds = Set.of(SubmitKind.TARGETS);
        deploy(h, V2, "attempt-2", ORDERS_V2);
        ownerDeletedAndRemovalLost(h);
        ticks(h, 10);
        assertThat(applyIsOpen(h, V2)).as("control: the apply of 2.0.0 is open").isTrue();
        assertThat(targetVersion(h)).isEqualTo(Option.some(ORDERS.version()));
        assertThat(h.submits(SubmitKind.ORPHAN_TARGET)).isEmpty();
        h.advance(h.settings.timing().applyDeadline() + h.settings.timing().tick() * 2);
        assertThat(applyIsOpen(h, V2)).as("control: the apply of 2.0.0 has ended").isFalse();
        assertThat(((DeploymentOutcomeValue) h.store.get(new DeploymentOutcomeKey(blueprintId(V2))).unwrap()).status()).as("control: without success")
                  .isEqualTo(DeploymentOutcomeStatus.ROLLED_BACK);
        h.holdKinds = Set.of();
        ticks(h, 20);
        assertThat(target(h).map(SliceTargetValue::owningBlueprint)
                         .filter(owner -> !h.model().blueprints
                                            .containsKey(owner))).as("no target names a deleted version")
                  .isEqualTo(Option.none());
    }
}
