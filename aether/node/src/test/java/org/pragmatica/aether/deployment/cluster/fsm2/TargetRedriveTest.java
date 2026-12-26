// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Set;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.Settlement;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.SubmitKind;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentOutcomeKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentApplyValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.LcSupport.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.SlFixtures.goalOf;
import static org.assertj.core.api.Assertions.assertThat;


/// P3-G, G1: the intake re-drive (R-4.1.4) re-submits an open apply's target batch only when a target is neither committed nor in flight.
/// The first declaration's put is in flight until it commits, is refused (the awaited-target sweep re-sends it at its bound, 6.2), or is
/// dropped unsent: a suspension, a failed settlement or an expiry releases it, so those paths re-drive at their next reconcile as before.
/// A put whose base no open apply owns is not released: the awaited-target watch keeps re-sending it at its bound (NT-11, `SlBlueprintTest`).
/// NT-107 (`LifecycleTest`) is the suspension arm's pin.
class TargetRedriveTest {
    private static final String APP = "org.example:app:1.0.0";

    /// Red when: the reconcile that runs while the first declaration's put is still in flight submits the batch again (the E-01 duplicate,
    /// one refused round per deploy).
    @Test
    void aReconcileBeforeTheTargetCommits_submitsNoSecondTargetBatch() {
        var h = active();

        h.policy = FsmHarness.SettlePolicy.HOLD;
        publish(h, blueprint(APP, false, ATTEMPT, slice(ORDERS, 3, 1, Set.of())));
        var first = h.submits(SubmitKind.TARGETS).getFirst();

        h.deliver(new ClusterInput.Reconcile());
        h.policy = FsmHarness.SettlePolicy.APPLY;
        h.applyHeld(first.correlationId());
        h.drain();

        assertThat(h.store.get(first.transaction().key()).isPresent()).as("control: the declaration's target committed").isTrue();
        assertThat(h.submits(SubmitKind.TARGETS)).as("one target batch per declaration").hasSize(1);
    }

    /// Red when: a committed target is re-driven (the committed conjunct of the re-drive's guard).
    @Test
    void aCommittedTarget_isNotReDriven() {
        var h = active();

        publish(h, blueprint(APP, false, ATTEMPT, slice(ORDERS, 3, 1, Set.of())));
        assertThat(h.model().targets.get(ORDERS.base()).isPresent()).as("control: the target committed").isTrue();
        h.deliver(new ClusterInput.Reconcile());

        assertThat(h.submits(SubmitKind.TARGETS)).hasSize(1);
    }

    /// A newer publish of the blueprint is committed, its own apply record is not. Red when: the record the older attempt left behind sends the
    /// target batch of the newer attempt.
    @Test
    void anApplyRecordOfAnOlderAttempt_isNotReDriven() {
        var h = active();
        var id = blueprintId(APP);

        publish(h, blueprint(APP, false, ATTEMPT, slice(ORDERS, 3, 1, Set.of())));
        h.seed(new DeploymentOutcomeKey(id), DeploymentOutcomeValue.inProgress(h.wallMs, 2L, "attempt-2"));
        h.seed(new AppBlueprintKey(id), blueprint(APP, false, "attempt-2", slice(ORDERS, 3, 1, Set.of())));
        h.drain();
        h.seedRemove(new SliceTargetKey(ORDERS.base()));
        h.clearLog();
        h.advanceBySeconds(300);

        assertThat(h.model().apply(id).map(DeploymentApplyValue::attemptId)).as("control: the older record").isEqualTo(Option.some(ATTEMPT));
        assertThat(h.submits(SubmitKind.TARGETS)).isEmpty();
    }

    /// Red when: an open apply is re-driven while a put of another version of the same base is in flight. The in-flight key is the base:
    /// both puts would expect the same committed target, so the second could only be refused. Two blueprint versions of one application
    /// may both be open; the later declaration holds the base's put.
    @Test
    void aPutInFlightForAnotherVersionOfTheBase_suppressesTheReDrive() {
        var h = active();

        h.policy = FsmHarness.SettlePolicy.HOLD;
        publish(h, blueprint(APP, false, ATTEMPT, slice(ORDERS, 3, 1, Set.of())));
        publish(h, blueprint("org.example:app:2.0.0", false, "attempt-2", slice(ORDERS_V2, 3, 1, Set.of())));
        assertThat(h.model().pendingTargetPuts.get(ORDERS.base()).map(SliceTargetValue::currentVersion))
                  .as("control: the base's put in flight names the later version")
                  .isEqualTo(Option.some(ORDERS_V2.version()));
        h.deliver(new ClusterInput.Reconcile());

        assertThat(h.submits(SubmitKind.TARGETS)).as("one batch per declaration, no re-drive of the earlier version").hasSize(2);
    }

    /// Red when: a refused target batch is re-driven by the next reconcile (6.2: one re-send per bound), or is never re-sent at the bound.
    @Test
    void aRefusedTargetBatch_isResentAtTheBound_notByTheNextReconcile() {
        var h = active();

        h.policy = FsmHarness.SettlePolicy.HOLD;
        publish(h, blueprint(APP, false, ATTEMPT, slice(ORDERS, 3, 1, Set.of())));
        var first = h.submits(SubmitKind.TARGETS).getFirst();

        h.held.clear();
        h.policy = FsmHarness.SettlePolicy.APPLY;
        h.settleHeld(first, h.refused(first));
        h.deliver(new ClusterInput.Reconcile());
        h.advance(h.settings.timing().awaitedTarget() - 1_000L);
        assertThat(h.submits(SubmitKind.TARGETS)).as("not by a reconcile or a tick inside the bound").hasSize(1);
        h.advance(31_000L);

        assertThat(h.submits(SubmitKind.TARGETS)).as("re-sent once the bound has passed").hasSize(2);
    }

    /// #2141. Red when: the re-sent put does not expect the value it was built against (none here), so a target that commits between the build of
    /// the re-send and its commit, here the same version at the count of the autoscaler, is overwritten with the older count.
    @Test
    void aTargetCommittedBetweenTheResendAndItsCommit_isKept() {
        var h = active();

        refuseTheFirstBatch(h, blueprint(APP, false, ATTEMPT, slice(ORDERS, 3, 1, Set.of())));
        h.policy = FsmHarness.SettlePolicy.HOLD;
        h.advance(h.settings.timing().awaitedTarget() + 30_000L);
        var resent = h.submits(SubmitKind.TARGETS).getLast();

        assertThat(h.submits(SubmitKind.TARGETS)).as("control: re-sent once").hasSize(2);
        h.seedQuietly(new SliceTargetKey(ORDERS.base()), scaled(ORDERS, APP, 7));
        assertThat(h.applyHeld(resent.correlationId())).as("the re-send").isInstanceOf(Settlement.Refused.class);
        assertThat(h.store.get(new SliceTargetKey(ORDERS.base()))).as("the committed target")
                  .isEqualTo(Option.some(scaled(ORDERS, APP, 7)));
    }

    /// #2141. Red when: the re-send repeats the put as it was first built, so the count the autoscaler committed on the running version while
    /// the put of the next version was lost is written back; or when it is declared from another slice of the blueprint (BILLING comes first).
    @Test
    void aCountCommittedOnTheRunningVersionWhileThePutWaits_survivesTheResend() {
        var h = active();
        var next = "org.example:app:2.0.0";

        publish(h, blueprint(APP, false, ATTEMPT, slice(ORDERS, 1, 1, Set.of())));
        h.clearLog();
        refuseTheFirstBatch(h,
                            blueprint(next, false, "attempt-2", slice(BILLING, 1, 1, Set.of()), slice(ORDERS_V2, 1, 1, Set.of())));
        h.seed(new SliceTargetKey(ORDERS.base()), scaled(ORDERS, APP, 5));
        h.drain();
        h.advance(h.settings.timing().awaitedTarget() + 30_000L);
        var target = (SliceTargetValue) h.store.get(new SliceTargetKey(ORDERS.base())).unwrap();

        assertThat(target.currentVersion()).as("control: the re-send committed").isEqualTo(ORDERS_V2.version());
        assertThat(target.targetInstances()).as("the count of the autoscaler").isEqualTo(5);
    }

    /// #2141. Red when: the re-send sends the put of a blueprint that is only registered by now, so a slice nobody deploys gets a target.
    @Test
    void aPutWhoseOwnerIsOnlyRegisteredByNow_isNotSentAgain() {
        var h = active();

        refuseTheFirstBatch(h, blueprint(APP, false, ATTEMPT, slice(ORDERS, 3, 1, Set.of())));
        publish(h, blueprint(APP, true, "attempt-2", slice(ORDERS, 3, 1, Set.of())));
        h.advance(h.settings.timing().awaitedTarget() + 30_000L);
        assertThat(h.submits(SubmitKind.TARGETS)).as("the refused batch only").hasSize(1);
        assertThat(h.store.get(new SliceTargetKey(ORDERS.base())).isPresent()).as("the target of ORDERS").isFalse();
    }

    /// #2141. An older version of the application still declares ORDERS, so the artifact stays wanted. Red when: the re-send sends the put of a
    /// blueprint that was published again without the slice.
    @Test
    void aPutWhoseOwnerWasPublishedAgainWithoutTheSlice_isNotSentAgain() {
        var h = active();
        var next = "org.example:app:2.0.0";
        var key = new SliceTargetKey(ORDERS.base());

        refuseTheFirstBatch(h, blueprint(APP, false, ATTEMPT, slice(ORDERS, 3, 1, Set.of())));
        h.clearLog();
        refuseTheFirstBatch(h, blueprint(next, false, "attempt-2", slice(ORDERS, 3, 1, Set.of())));
        assertThat(h.model().pendingTargetPuts.get(ORDERS.base()).map(SliceTargetValue::owningBlueprint))
                  .as("control: the pending put is the next version's")
                  .isEqualTo(Option.some(blueprintId(next)));
        publish(h, blueprint(next, false, "attempt-3", slice(BILLING, 1, 1, Set.of())));
        h.clearLog();
        h.advance(h.settings.timing().awaitedTarget() + 30_000L);

        assertThat(h.submits(SubmitKind.TARGETS).stream()
                    .flatMap(submit -> submit.transaction().mutations().stream())
                    .filter(mutation -> mutation.key().equals(key))
                    .map(mutation -> mutation.replacement().map(SliceTargetValue.class::cast).map(SliceTargetValue::owningBlueprint)))
                  .as("the owners the puts of ORDERS name")
                  .doesNotContain(Option.some(blueprintId(next)));
    }

    /// #2141. Red when: the re-send puts another value in flight than the one it sends, so a failed re-send does not release it and the open apply
    /// is not re-driven before the next bound.
    @Test
    void aFailedResendOverACommittedCount_isReDrivenByTheRetryReconcile() {
        var h = active();
        var next = "org.example:app:2.0.0";

        publish(h, blueprint(APP, false, ATTEMPT, slice(ORDERS, 1, 1, Set.of())));
        h.clearLog();
        refuseTheFirstBatch(h, blueprint(next, false, "attempt-2", slice(ORDERS_V2, 1, 1, Set.of())));
        h.seed(new SliceTargetKey(ORDERS.base()), scaled(ORDERS, APP, 5));
        h.drain();
        h.policy = FsmHarness.SettlePolicy.FAIL_AND_HOLD;
        h.advance(h.settings.timing().awaitedTarget() + 30_000L);
        h.advance(h.settings.timing().retryBase() + 500L);

        assertThat(h.submits(SubmitKind.TARGETS)).as("the refused batch, the failed re-send, the re-drive").hasSize(3);
    }

    /// #4395 with #2141 and #4534. The republish of a running blueprint is refused by the engine, and the rollback of it is refused once because the
    /// count of orders moved. Red when: a refusal reindex that reads the rejected republish drops the slices the mirror holds for the blueprint, so
    /// orders is unloaded while the rollback is still to commit.
    @Test
    void aRejectedRepublishReadFromARefusal_keepsTheCommittedTarget() {
        var h = active();
        var holder = "org.example:holder:1.0.0";
        var first = blueprint(APP, false, ATTEMPT, slice(ORDERS, 1, 1, Set.of()));
        var again = blueprint(APP, false, "attempt-2", slice(ORDERS, 1, 1, Set.of()), slice(BILLING, 1, 1, Set.of()));

        publish(h, first);
        node(h, CORE_1, 11).follows(ORDERS);
        h.drain();
        node(h, CORE_1, 11).follows(ORDERS);
        h.drain();
        assertThat(goalOf(h, CORE_1, ORDERS)).as("control: orders runs").isEqualTo(Option.some(SliceGoal.ACTIVE));
        publish(h, blueprint(holder, false, "holder", slice(BILLING, 1, 1, Set.of())));
        h.holdKinds = Set.of(SubmitKind.ROLLBACK);
        publish(h, again, Option.some(first));
        var refused = h.submits(SubmitKind.ROLLBACK).getLast();

        h.seed(new SliceTargetKey(ORDERS.base()), scaled(ORDERS, APP, 2));
        h.held.remove(refused.correlationId());
        h.settleHeld(refused, h.refused(refused));
        h.advance(h.settings.timing().tick() * 3);
        assertThat(goalOf(h, CORE_1, ORDERS)).as("orders while the rollback is in flight").isEqualTo(Option.some(SliceGoal.ACTIVE));
        var rollback = h.submits(SubmitKind.ROLLBACK).getLast();

        h.settleHeld(rollback, h.applyHeld(rollback.correlationId()));
        assertThat(h.store.get(new AppBlueprintKey(blueprintId(APP))).map(AppBlueprintValue.class::cast).map(AppBlueprintValue::blueprint))
                  .as("the version that ran is back").isEqualTo(Option.some(first.blueprint()));
        assertThat(h.store.get(new SliceTargetKey(ORDERS.base())).map(SliceTargetValue.class::cast).map(TargetRedriveTest::ownerAndCount))
                  .as("target of orders").isEqualTo(Option.some(APP + " x2"));
    }

    private static String ownerAndCount(SliceTargetValue target) {
        return target.owningBlueprint().asString() + " x" + target.targetInstances();
    }

    private static void refuseTheFirstBatch(FsmHarness h, AppBlueprintValue value) {
        h.policy = FsmHarness.SettlePolicy.HOLD;
        publish(h, value);
        var first = h.submits(SubmitKind.TARGETS).getFirst();

        h.held.clear();
        h.policy = FsmHarness.SettlePolicy.APPLY;
        h.settleHeld(first, h.refused(first));
    }

    private static SliceTargetValue scaled(Artifact artifact, String owner, int instances) {
        return new SliceTargetValue(artifact.version(),
                                    instances,
                                    1,
                                    blueprintId(owner),
                                    "CORE_ONLY",
                                    FsmHarness.START_WALL,
                                    Option.none(),
                                    Option.none(),
                                    Option.none());
    }

    /// Red when: a failed target batch keeps its put in flight, so the `retryBase` reconcile does not re-drive it (it would wait for the
    /// awaited-target bound).
    @Test
    void aFailedTargetBatch_isReDrivenByTheRetryReconcile() {
        var h = active();

        h.policy = FsmHarness.SettlePolicy.FAIL_AND_HOLD;
        publish(h, blueprint(APP, false, ATTEMPT, slice(ORDERS, 3, 1, Set.of())));
        h.policy = FsmHarness.SettlePolicy.APPLY;
        assertThat(h.metricTotal("aether_deployment_fsm_submissions_total",
                                 t -> "TARGETS".equals(t.get("kind")) && "failed".equals(t.get("outcome")))).as("control: the batch failed")
                  .isEqualTo(1L);
        h.advance(h.settings.timing().retryBase() + 500L);

        assertThat(h.submits(SubmitKind.TARGETS)).as("re-driven one retryBase later").hasSize(2);
    }

    /// Red when: a failed put whose base no open apply owns is released: nothing would re-drive it, so it must stay watched and be re-sent by
    /// the awaited-target watch at its bound (NT-11's failure arm).
    @Test
    void aFailedPut_withNoOpenApply_staysWatched_andIsResentAtTheBound() {
        var h = active();

        h.policy = FsmHarness.SettlePolicy.FAIL_AND_HOLD;
        h.seed(new AppBlueprintKey(blueprintId(APP)), blueprint(APP, false, ATTEMPT, slice(ORDERS, 3, 1, Set.of())));
        h.drain();
        h.policy = FsmHarness.SettlePolicy.APPLY;
        h.held.clear();
        assertThat(h.model().pendingTargetPuts.containsKey(ORDERS.base())).as("the put stays watched").isTrue();
        h.advance(h.settings.timing().retryBase() + 500L);
        assertThat(h.submits(SubmitKind.TARGETS)).as("control: no open apply, so no re-drive").hasSize(1);
        h.advance(h.settings.timing().awaitedTarget() + 30_000L);

        assertThat(h.submits(SubmitKind.TARGETS)).as("re-sent by the awaited-target watch").hasSize(2);
    }

    /// Red when: the wait that raised `slice-start-awaiting-target` ends without its recovery, so the operator's view keeps it open.
    @Test
    void anAwaitedTargetThatArrives_endsTheWarnedDeferral() {
        var h = active();

        h.policy = FsmHarness.SettlePolicy.FAIL_AND_HOLD;
        h.seed(new AppBlueprintKey(blueprintId(APP)), blueprint(APP, false, ATTEMPT, slice(ORDERS, 3, 1, Set.of())));
        h.drain();
        h.policy = FsmHarness.SettlePolicy.APPLY;
        h.held.clear();
        h.advance(h.settings.timing().awaitedTarget() + 30_000L);
        h.drain();

        assertThat(h.warns("slice-start-awaiting-target")).as("control: the wait warned").hasSize(1);
        assertThat(h.warns("slice-start-deferral-ended")).hasSize(1);
        assertThat(h.warns("slice-start-deferral-ended").getFirst().message()).contains("the committed target now names it");
    }

    /// Red when: a failed put is released while its blueprint's apply record is present but closed (a terminal outcome for its attempt): the
    /// re-drive serves open applies only, so the put must stay watched and be re-sent at the bound.
    @Test
    void aFailedPut_withAClosedApply_staysWatched_andIsResentAtTheBound() {
        var h = active();
        var value = blueprint(APP, false, ATTEMPT, slice(ORDERS, 3, 1, Set.of()));
        var id = value.blueprint().id();

        h.policy = FsmHarness.SettlePolicy.HOLD;
        publish(h, value);
        var put = h.submits(SubmitKind.TARGETS).getFirst();

        h.seed(new DeploymentOutcomeKey(id), DeploymentOutcomeValue.failed(List.of(), "closed", h.wallMs, 2L, ATTEMPT));
        h.drain();
        h.held.remove(put.correlationId());
        h.settleHeld(put, new ClusterInput.Settlement.Failed("injected"));
        h.policy = FsmHarness.SettlePolicy.APPLY;
        h.held.clear();
        assertThat(h.submits(SubmitKind.TARGETS)).as("control: the declaration's batch").hasSize(1);
        assertThat(h.model().pendingTargetPuts.containsKey(ORDERS.base())).as("the put stays watched").isTrue();
        h.advance(h.settings.timing().awaitedTarget() + 30_000L);

        assertThat(h.submits(SubmitKind.TARGETS)).as("re-sent by the awaited-target watch").hasSize(2);
    }

    /// Red when: a failed batch releases a put that a newer declaration has replaced, so the next reconcile re-drives a batch that is in
    /// flight.
    @Test
    void aFailedOlderBatch_keepsTheNewerDeclarationsPutInFlight() {
        var h = active();

        h.policy = FsmHarness.SettlePolicy.HOLD;
        publish(h, blueprint(APP, false, ATTEMPT, slice(ORDERS, 3, 1, Set.of())));
        var older = h.submits(SubmitKind.TARGETS).getFirst();

        publish(h, blueprint(APP, false, "attempt-2", slice(ORDERS_V2, 3, 1, Set.of())));
        assertThat(h.submits(SubmitKind.TARGETS)).as("control: the newer declaration's batch").hasSize(2);
        h.held.remove(older.correlationId());
        h.settleHeld(older, new ClusterInput.Settlement.Failed("injected"));
        h.deliver(new ClusterInput.Reconcile());

        assertThat(h.submits(SubmitKind.TARGETS)).as("the newer put stays in flight: no re-drive").hasSize(2);
    }

    /// Red when: an expired target batch keeps its put in flight, so the reconcile that expires it does not re-drive it.
    @Test
    void anExpiredTargetBatch_isReDrivenByTheReconcileThatExpiresIt() {
        var h = active();

        h.policy = FsmHarness.SettlePolicy.HOLD;
        publish(h, blueprint(APP, false, ATTEMPT, slice(ORDERS, 3, 1, Set.of())));
        h.held.clear();
        h.policy = FsmHarness.SettlePolicy.APPLY;
        h.advance(h.settings.submissionExpiry() + 30_000L);
        assertThat(h.metricTotal("aether_deployment_fsm_submissions_total",
                                 t -> "TARGETS".equals(t.get("kind")) && "lost".equals(t.get("outcome")))).as("control: the batch expired")
                  .isEqualTo(1L);

        assertThat(h.submits(SubmitKind.TARGETS)).as("re-driven by the reconcile that expired it, inside the awaited-target bound")
                  .hasSize(2);
    }
}
