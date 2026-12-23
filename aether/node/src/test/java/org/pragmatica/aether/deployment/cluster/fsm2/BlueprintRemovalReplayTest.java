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
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.SubmitKind;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ArtifactJudgmentKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentApplyKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactJudgmentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentApplyValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.LcSupport.*;
import static org.assertj.core.api.Assertions.assertThat;


/// #4049: a blueprint removal whose write did not commit is kept and sent again by a later reconcile. The replay decides anew, per key:
/// what a blueprint published meanwhile declares stays, what nothing declares is still removed.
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
}
