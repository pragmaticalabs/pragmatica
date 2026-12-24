// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.Settlement;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.SubmitKind;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ArtifactJudgmentKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentApplyKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentOutcomeKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactJudgmentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentApplyValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.LcSupport.*;
import static org.assertj.core.api.Assertions.assertThat;


/// #4049: a blueprint removal whose write did not commit is kept and sent again by a later reconcile. The replay decides anew, per key:
/// what a blueprint published meanwhile declares stays, what nothing declares is still removed.
///
/// Between that decision and the commit the blueprint can be published again. Each removal, the first and the replayed one, therefore
/// witnesses the blueprint key as the decision saw it, and the applier refuses the removal if the key moved.
class BlueprintRemovalReplayTest {
    private static final String APP = "org.example:app:1.0.0";
    private static final String APP_V2 = "org.example:app:2.0.0";
    private static final String REPUBLISHED = "attempt-2";
    private static final SliceTargetKey ORDERS_TARGET = new SliceTargetKey(ORDERS.base());
    private static final SliceTargetKey BILLING_TARGET = new SliceTargetKey(BILLING.base());
    private static final DeploymentApplyKey APPLY = new DeploymentApplyKey(blueprintId(APP));
    private static final ArtifactJudgmentKey ORDERS_JUDGMENT = new ArtifactJudgmentKey(ORDERS);

    private static AppBlueprintValue app(String id, String attempt, Artifact artifact) {
        return blueprint(id, false, attempt, slice(artifact, 1, 1, Set.of()));
    }

    /// A deployed blueprint whose artifact has a judgment, so its delete removes three keys.
    private static FsmHarness deployedAndJudged() {
        var h = deployed(1);

        h.seed(ORDERS_JUDGMENT,
               new ArtifactJudgmentValue(false, Map.of(CORE_1, 1), Map.of(), Set.of()));
        h.drain();

        return h;
    }

    /// The operator's delete; the removal batch the leader sends for it settles by `policy`.
    private static void deleteUnder(FsmHarness h, FsmHarness.SettlePolicy policy) {
        h.clearLog();
        h.policy = policy;
        h.seedRemove(new AppBlueprintKey(blueprintId(APP)));
        h.drain();
        h.policy = FsmHarness.SettlePolicy.APPLY;
        assertThat(removals(h)).as("control: the removal was sent once").hasSize(1);
        assertThat(h.store.get(ORDERS_TARGET).isPresent()).as("control: the removal did not commit").isTrue();
        assertThat(h.store.get(APPLY).isPresent()).as("control: the apply record is still there").isTrue();
    }

    private static List<ClusterEffect.Submit> removals(FsmHarness h) {
        return h.submits(SubmitKind.BLUEPRINT_REMOVAL);
    }

    private static List<AetherKey> removedKeys(ClusterEffect.Submit removal) {
        return removal.transaction()
                      .mutations()
                      .stream()
                      .map(mutation -> mutation.key())
                      .toList();
    }

    private static Option<SliceTargetValue> target(FsmHarness h, SliceTargetKey key) {
        return h.store.get(key)
                      .filter(SliceTargetValue.class::isInstance)
                      .map(SliceTargetValue.class::cast);
    }

    private static Option<Version> targetVersion(FsmHarness h, SliceTargetKey key) {
        return target(h, key).map(SliceTargetValue::currentVersion);
    }

    private static Option<String> applyAttempt(FsmHarness h, DeploymentApplyKey key) {
        return h.store.get(key)
                      .filter(DeploymentApplyValue.class::isInstance)
                      .map(DeploymentApplyValue.class::cast)
                      .map(DeploymentApplyValue::attemptId);
    }

    /// Lets the write-failed timer fire, with room for the settlements that follow it.
    private static void pastTheRetry(FsmHarness h) {
        h.advance(h.settings.timing().retryBase() + 1_000L);
    }

    private static void assertRepublishedStands(FsmHarness h) {
        assertThat(targetVersion(h, ORDERS_TARGET)).as("the republished target stays")
                  .isEqualTo(Option.some(ORDERS.version()));
        assertThat(applyAttempt(h, APPLY)).as("the republished apply record stays").isEqualTo(Option.some(REPUBLISHED));
        assertThat(removals(h)).as("nothing of the live blueprint is removed").hasSize(1);
    }

    // Red when: the replay removes the keys at their current values without asking whether the blueprint was published again.
    @Test
    void failedRemoval_republishedBeforeTheReplay_leavesTheNewTargetAndApply() {
        var h = deployed(1);

        deleteUnder(h, FsmHarness.SettlePolicy.FAIL_AND_HOLD);
        h.advance(1L);
        publish(h, app(APP, REPUBLISHED, ORDERS));
        pastTheRetry(h);
        assertRepublishedStands(h);
    }

    // Red when: the same for a removal that never settled, kept by the submission expiry.
    @Test
    void lostRemoval_republishedBeforeTheReplay_leavesTheNewTargetAndApply() {
        var h = deployed(1);

        deleteUnder(h, FsmHarness.SettlePolicy.LOSE);
        h.advance(1L);
        publish(h, app(APP, REPUBLISHED, ORDERS));
        h.advance(h.settings.submissionExpiry() + 60_000L);
        assertRepublishedStands(h);
    }

    // Red when: the same for a removal the applier refused because the republish committed first.
    @Test
    void refusedRemoval_becauseOfARepublish_leavesTheNewTargetAndApply() {
        var h = deployed(1);

        deleteUnder(h, FsmHarness.SettlePolicy.HOLD);
        var removal = removals(h).getFirst();

        h.advance(1L);
        publish(h, app(APP, REPUBLISHED, ORDERS));
        h.settle(removal,
                 h.applyHeld(removal.correlationId()));
        h.drain();
        pastTheRetry(h);
        assertRepublishedStands(h);
    }

    // Red when: the replay removes the judgment of an artifact the republished blueprint declares.
    @Test
    void failedRemoval_ofAJudgedArtifact_republishedBeforeTheReplay_removesNothing() {
        var h = deployedAndJudged();

        deleteUnder(h, FsmHarness.SettlePolicy.FAIL_AND_HOLD);
        assertThat(removedKeys(removals(h).getFirst())).as("control: the delete names the judgment")
                  .contains(ORDERS_JUDGMENT);
        h.advance(1L);
        publish(h, app(APP, REPUBLISHED, ORDERS));
        pastTheRetry(h);
        assertRepublishedStands(h);
    }

    // Red when: the replay asks only for the deleted id (another version of the blueprint owns the base now), or keeps the judgment of a
    // version the owner of the base does not declare.
    @Test
    void failedRemoval_anotherVersionPublishedBeforeTheReplay_leavesItsTarget_andTakesTheOldApply() {
        var h = deployedAndJudged();

        deleteUnder(h, FsmHarness.SettlePolicy.FAIL_AND_HOLD);
        h.advance(1L);
        publish(h, app(APP_V2, REPUBLISHED, ORDERS_V2));
        pastTheRetry(h);
        assertThat(removals(h)).as("sent again once").hasSize(2);
        assertThat(removedKeys(removals(h).getLast())).as("the replay names only what the new version does not declare")
                  .containsExactlyInAnyOrder(APPLY, ORDERS_JUDGMENT);
        assertThat(targetVersion(h, ORDERS_TARGET)).as("the target of the version published now stays")
                  .isEqualTo(Option.some(ORDERS_V2.version()));
        assertThat(applyAttempt(h, new DeploymentApplyKey(blueprintId(APP_V2)))).isEqualTo(Option.some(REPUBLISHED));
        assertThat(h.store.get(APPLY)).as("the deleted version's apply record goes").isEqualTo(Option.none());
    }

    // Red when: a removal that is still wanted is dropped with the check.
    @Test
    void failedRemoval_notRepublished_isReplayedWhole() {
        var h = deployed(1);

        deleteUnder(h, FsmHarness.SettlePolicy.FAIL_AND_HOLD);
        pastTheRetry(h);
        assertThat(removals(h)).as("sent again once").hasSize(2);
        assertThat(removedKeys(removals(h).getLast())).containsExactlyInAnyOrder(ORDERS_TARGET, APPLY);
        assertThat(h.store.get(ORDERS_TARGET)).isEqualTo(Option.none());
        assertThat(h.store.get(APPLY)).isEqualTo(Option.none());
    }

    // Red when: deleting one blueprint removes the slices of another.
    @Test
    void removal_ofOneBlueprint_leavesTheSlicesOfAnother() {
        var h = deployed(1);

        publish(h, app("org.example:other:1.0.0", REPUBLISHED, BILLING));
        h.drain();
        assertThat(h.store.get(BILLING_TARGET).isPresent()).as("control: both targets are committed").isTrue();
        h.clearLog();
        h.seedRemove(new AppBlueprintKey(blueprintId(APP)));
        h.drain();
        assertThat(h.store.get(ORDERS_TARGET)).as("control: the delete committed").isEqualTo(Option.none());
        assertThat(h.mutations(SliceTargetKey.class)).as("the delete writes no other blueprint's target")
                                                     .extracting(mutation -> (Object) mutation.key())
                                                     .containsOnly(ORDERS_TARGET);
        assertThat(h.store.get(BILLING_TARGET).isPresent()).isTrue();
        assertThat(h.model().desiredByArtifact.get(BILLING).isPresent()).as("the other blueprint's slice stays placed").isTrue();
    }

    // Red when: the target written for a blueprint's slice does not name that blueprint as its owner.
    @Test
    void writtenTarget_namesItsBlueprintAsOwner() {
        var h = deployed(1);

        assertThat(h.store.get(ORDERS_TARGET)
                          .map(value -> ((SliceTargetValue) value).owningBlueprint())).isEqualTo(Option.some(Option.some(blueprintId(APP))));
    }

    // Red when: the replay removes a target at a value the delete did not see, or a moved target of a deleted blueprint is left for good.
    @Test
    void failedRemoval_targetMovedSinceTheDelete_isLeftToTheOrphanStep() {
        var h = deployed(1);

        deleteUnder(h, FsmHarness.SettlePolicy.FAIL_AND_HOLD);
        h.advance(1L);
        target(h, ORDERS_TARGET).onPresent(target -> h.seed(ORDERS_TARGET, target.withInstances(3)));
        h.drain();
        assertThat(target(h, ORDERS_TARGET).map(SliceTargetValue::targetInstances)).as("control: the target moved")
                  .isEqualTo(Option.some(3));
        pastTheRetry(h);
        assertThat(removals(h)).as("sent again once").hasSize(2);
        assertThat(removedKeys(removals(h).getLast())).as("the replay leaves the moved target").containsExactly(APPLY);
        h.advance(h.settings.timing().tick() * 6);
        assertThat(h.submits(SubmitKind.ORPHAN_TARGET)).as("the orphan step removes it").hasSize(1);
        assertThat(h.store.get(ORDERS_TARGET)).isEqualTo(Option.none());
    }

    // Red when: a republish keeps the target of a slice it no longer declares.
    @Test
    void failedRemoval_republishedWithoutASlice_stillRemovesThatSlicesTarget() {
        var h = active();

        publish(h,
                blueprint(APP, false, ATTEMPT, slice(ORDERS, 1, 1, Set.of()), slice(BILLING, 1, 1, Set.of())));
        deleteUnder(h, FsmHarness.SettlePolicy.FAIL_AND_HOLD);
        assertThat(targetVersion(h, BILLING_TARGET)).as("control: billing's target is committed")
                  .isEqualTo(Option.some(BILLING.version()));
        h.advance(1L);
        publish(h, app(APP, REPUBLISHED, ORDERS));
        pastTheRetry(h);
        assertThat(targetVersion(h, ORDERS_TARGET)).isEqualTo(Option.some(ORDERS.version()));
        assertThat(applyAttempt(h, APPLY)).isEqualTo(Option.some(REPUBLISHED));
        assertThat(h.store.get(BILLING_TARGET)).as("nothing declares billing any more").isEqualTo(Option.none());
    }

    // Red when: a registration, which deploys nothing, counts as a republish and keeps the deleted blueprint's target.
    @Test
    void failedRemoval_onlyRegisteredAgain_isStillReplayed() {
        var h = deployed(1);

        deleteUnder(h, FsmHarness.SettlePolicy.FAIL_AND_HOLD);
        h.advance(1L);
        h.seed(new AppBlueprintKey(blueprintId(APP)), blueprint(APP, true, REPUBLISHED, slice(ORDERS, 1, 1, Set.of())));
        h.drain();
        pastTheRetry(h);
        assertThat(h.store.get(ORDERS_TARGET)).isEqualTo(Option.none());
        assertThat(h.store.get(APPLY)).isEqualTo(Option.none());
    }

    // Red when: the replay takes a target or an apply record at the value it has now: the publish batch is in the store, and its records
    // reach the FSM before its blueprint does.
    @Test
    void failedRemoval_replayedBeforeTheRepublishedBlueprintIsSeen_leavesTheNewApply() {
        var h = deployed(1);

        deleteUnder(h, FsmHarness.SettlePolicy.FAIL_AND_HOLD);
        h.advance(1L);
        h.seed(APPLY, new DeploymentApplyValue(REPUBLISHED, Option.none(), h.wallMs));
        h.drain();
        pastTheRetry(h);
        assertThat(applyAttempt(h, APPLY)).as("a newer publish's apply record stays")
                  .isEqualTo(Option.some(REPUBLISHED));
    }

    /// A deployment that SUCCEEDED, so its apply record is gone and the removal names the target alone. It was scaled to three: a target
    /// that is lost and declared again comes back at the declared count of one.
    private static FsmHarness succeededAtThree() {
        var h = deployed(1);

        h.seedRemove(APPLY);
        target(h, ORDERS_TARGET).onPresent(target -> h.seed(ORDERS_TARGET, target.withInstances(3)));
        h.drain();
        assertThat(instances(h)).as("control: scaled to three").isEqualTo(Option.some(3));

        return h;
    }

    private static Option<Integer> instances(FsmHarness h) {
        return target(h, ORDERS_TARGET).map(SliceTargetValue::targetInstances);
    }

    /// The operator's delete; the first removal is sent and has not committed yet.
    private static ClusterEffect.Submit deleteWithTheRemovalHeld(FsmHarness h) {
        h.clearLog();
        h.holdKinds = Set.of(SubmitKind.BLUEPRINT_REMOVAL);
        h.seedRemove(new AppBlueprintKey(blueprintId(APP)));
        h.drain();
        h.holdKinds = Set.of();
        assertThat(removals(h)).as("control: the removal was sent once").hasSize(1);
        assertThat(removedKeys(removals(h).getFirst())).as("control: the removal names the target alone")
                  .containsExactly(ORDERS_TARGET);

        return removals(h).getFirst();
    }

    /// The batch `BlueprintService` commits for a publish. It is in the store; the leader has not seen it. Returns the notifications to come.
    private static ClusterInput[] republishUnseen(FsmHarness h) {
        var id = blueprintId(APP);
        var batch = List.of(new ClusterInput.KvPut(new DeploymentOutcomeKey(id),
                                                   DeploymentOutcomeValue.inProgress(h.wallMs, 2L, REPUBLISHED)),
                            new ClusterInput.KvPut(APPLY, new DeploymentApplyValue(REPUBLISHED, Option.none(), h.wallMs)),
                            new ClusterInput.KvPut(new AppBlueprintKey(id), app(APP, REPUBLISHED, ORDERS)));

        batch.forEach(put -> h.seedQuietly(put.key(), put.value()));

        return batch.toArray(ClusterInput[]::new);
    }

    /// The held removal reaches the applier after the republish; the leader learns the verdict first, the republish second.
    private static void commitAfterTheRepublish(FsmHarness h, ClusterEffect.Submit removal) {
        var notifications = republishUnseen(h);
        var verdict = h.applyHeld(removal.correlationId());

        assertThat(instances(h)).as("the removal does not delete the target of the republished blueprint")
                  .isEqualTo(Option.some(3));
        h.settleHeld(removal, verdict);
        h.deliverTogether(notifications);
        h.drain();
        h.advance(h.settings.timing().tick() * 6);
    }

    // Red when: the first removal does not witness the blueprint absent.
    @Test
    void firstRemoval_republishCommittedBeforeIt_keepsTheTarget() {
        var h = succeededAtThree();
        var removal = deleteWithTheRemovalHeld(h);

        commitAfterTheRepublish(h, removal);
        assertThat(instances(h)).as("the target keeps its scale").isEqualTo(Option.some(3));
        assertThat(removals(h)).as("the refused removal is dropped, not sent again").hasSize(1);
        assertThat(h.model().parked).as("and not kept").isEmpty();
    }

    // Red when: the replayed removal does not witness the blueprint, although the first one does.
    @Test
    void replayedRemoval_republishCommittedBeforeIt_keepsTheTarget() {
        var h = succeededAtThree();
        var first = deleteWithTheRemovalHeld(h);

        h.settleHeld(first, new Settlement.Failed("injected"));
        h.holdKinds = Set.of(SubmitKind.BLUEPRINT_REMOVAL);
        pastTheRetry(h);
        h.holdKinds = Set.of();
        assertThat(removals(h)).as("control: sent again once").hasSize(2);
        commitAfterTheRepublish(h, removals(h).getLast());
        assertThat(instances(h)).as("the target keeps its scale").isEqualTo(Option.some(3));
        assertThat(removals(h)).as("the refused replay is dropped, not sent again").hasSize(2);
        assertThat(h.model().parked).as("and not kept").isEmpty();
    }

    // Red when: the replay witnesses the blueprint absent whatever the mirror holds: a registration, which deploys nothing, would have
    // every replay refused, without end.
    @Test
    void firstRemoval_registrationCommittedBeforeIt_isRefusedOnceThenRemovesTheTarget() {
        var h = succeededAtThree();
        var removal = deleteWithTheRemovalHeld(h);

        h.seedQuietly(new AppBlueprintKey(blueprintId(APP)),
                      blueprint(APP, true, REPUBLISHED, slice(ORDERS, 1, 1, Set.of())));
        h.settleHeld(removal, h.applyHeld(removal.correlationId()));
        h.advance(h.settings.timing().tick() * 6);
        assertThat(removals(h)).as("refused once, then sent again once").hasSize(2);
        assertThat(h.store.get(ORDERS_TARGET)).as("a registration keeps no target").isEqualTo(Option.none());
        assertThat(h.model().parked).isEmpty();
    }

    // A known limit, and the operator's way out: `aether blueprint delete` removes the blueprint key.
    // Red when: a target left by a republish that dropped its slice is removed without the operator (the limit is gone: turn this around), or
    // the delete of the blueprint no longer removes it.
    @Test
    void movedTarget_republishedWithoutItsSlice_staysUntilTheBlueprintIsDeleted() {
        var h = active();

        publish(h,
                blueprint(APP, false, ATTEMPT, slice(ORDERS, 1, 1, Set.of()), slice(BILLING, 1, 1, Set.of())));
        deleteUnder(h, FsmHarness.SettlePolicy.FAIL_AND_HOLD);
        h.advance(1L);
        target(h, BILLING_TARGET).onPresent(target -> h.seed(BILLING_TARGET, target.withInstances(3)));
        h.drain();
        publish(h, app(APP, REPUBLISHED, ORDERS));
        pastTheRetry(h);
        h.advance(h.settings.timing().tick() * 6);
        assertThat(h.store.get(BILLING_TARGET).isPresent()).as("the limit: nothing removes it while the blueprint is there")
                  .isTrue();
        h.seedRemove(new AppBlueprintKey(blueprintId(APP)));
        h.drain();
        h.advance(h.settings.timing().tick() * 6);
        assertThat(h.store.get(BILLING_TARGET)).as("the delete of the blueprint removes it").isEqualTo(Option.none());
    }
}
