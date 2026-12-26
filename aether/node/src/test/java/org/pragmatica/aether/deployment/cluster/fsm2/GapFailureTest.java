// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.pragmatica.aether.deployment.cluster.DeploymentAtomicity;
import org.pragmatica.aether.slice.kvstore.AetherKey.ArtifactJudgmentKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.FsmWarningKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentApplyKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentOutcomeKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.lang.Option;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactJudgmentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentApplyValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.consensus.NodeId;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.LcSupport.ATTEMPT;
import static org.pragmatica.aether.deployment.cluster.fsm2.LcSupport.publish;
import static org.assertj.core.api.Assertions.assertThat;


/// Failure handling beyond the NT rows: the exhaustion discriminator (#922), BEST_EFFORT outcome merging, the rollback to a prior
/// version under another id, one rollback per drain, and idempotent handling of a repeated report.
class GapFailureTest {
    private FsmHarness leader(DeploymentAtomicity atomicity) {
        return LcSupport.leader(atomicity, 0.5d, CORE_1, CORE_2, CORE_3);
    }

    /// Red when: the sixth transient failure of an artifact with NO apply outstanding condemns it cluster-wide (#922: a transient on
    /// a workload whose deployment already reached its terminal must keep converging), or its counter is not cleared, or the
    /// operator is not told.
    @Test
    void exhaustion_withNoApplyOutstanding_isNotCondemned() {
        var h = LcSupport.leader(DeploymentAtomicity.ALL_OR_NOTHING, 0.5d, CORE_1);

        SlFixtures.seedTarget(h, ORDERS, 1, 1);
        SlFixtures.seedGoal(h, CORE_1, ORDERS, SliceGoal.LOADED, SlFixtures.G1);
        SlFixtures.seedRow(h, CORE_1, ORDERS, SliceObservedState.LOADING, SlFixtures.G1, 11L);
        SlFixtures.seedJudgment(h,
                                ORDERS,
                                new ArtifactJudgmentValue(false, Map.of(CORE_1, 5), Map.of(), Set.of()));
        h.activate();
        node(h, CORE_1, 11L).fails(ORDERS, false);
        h.drain();
        assertThat(h.warns("retry-exhausted-unsettled")).as("the sixth failure is reported, not condemned").hasSize(1);
        assertThat(h.effects(ClusterEffect.Route.class)).anyMatch(route -> route.event() instanceof RoutedEvent.DeploymentFailed);
        assertThat(h.model().judgment(ORDERS)).as("the counter is cleared and there is no permanent mark: nothing is left to record")
                  .isEqualTo(Option.none());
    }

    /// #2834: once per episode. Red when: a second exhaustion of the same artifact (its counter cleared by the first) raises
    /// `retry-exhausted-unsettled` again while the first is still open.
    @Test
    void exhaustion_repeated_isReportedOncePerEpisode() {
        var h = exhaustedOrders();

        h.seed(new ArtifactJudgmentKey(ORDERS),
               new ArtifactJudgmentValue(false, Map.of(CORE_1, 5), Map.of(), Set.of()));
        h.drain();
        node(h, CORE_1, 11L).fails(ORDERS, false);
        h.drain();
        assertThat(h.warns("retry-exhausted-unsettled")).as("still one open warning").hasSize(1);
    }

    /// #2834 (v3078a): an inherited open `retry-exhausted-unsettled` is not raised again by the successor's own exhaustion. Red when: the
    /// once-per-episode guard in `Failures.exhausted` is removed, so the successor publishes a second opener for a warning still open.
    @Test
    void exhaustion_inheritedOpen_isNotRaisedAgain() {
        var h = LcSupport.leader(DeploymentAtomicity.ALL_OR_NOTHING, 0.5d, CORE_1);

        SlFixtures.seedTarget(h, ORDERS, 1, 1);
        SlFixtures.seedGoal(h, CORE_1, ORDERS, SliceGoal.LOADED, SlFixtures.G1);
        SlFixtures.seedRow(h, CORE_1, ORDERS, SliceObservedState.LOADING, SlFixtures.G1, 11L);
        SlFixtures.seedJudgment(h,
                                ORDERS,
                                new ArtifactJudgmentValue(false, Map.of(CORE_1, 5), Map.of(), Set.of()));
        h.seed(FsmWarningKey.fsmWarningKey("retry-exhausted-unsettled", ORDERS.asString()),
               Fixtures.otherNodesRow(Map.of(), true, "retry exhausted"));
        h.activate();
        node(h, CORE_1, 11L).fails(ORDERS, false);
        h.drain();
        assertThat(h.warns("retry-exhausted-settled")).as("precondition: the inherited warning is not closed").isEmpty();
        assertThat(h.warns("retry-exhausted-unsettled")).as("inherited open warning raised again").isEmpty();
    }

    private FsmHarness exhaustedOrders() {
        var h = LcSupport.leader(DeploymentAtomicity.ALL_OR_NOTHING, 0.5d, CORE_1);

        SlFixtures.seedTarget(h, ORDERS, 1, 1);
        SlFixtures.seedGoal(h, CORE_1, ORDERS, SliceGoal.LOADED, SlFixtures.G1);
        SlFixtures.seedRow(h, CORE_1, ORDERS, SliceObservedState.LOADING, SlFixtures.G1, 11L);
        SlFixtures.seedJudgment(h,
                                ORDERS,
                                new ArtifactJudgmentValue(false, Map.of(CORE_1, 5), Map.of(), Set.of()));
        h.activate();
        node(h, CORE_1, 11L).fails(ORDERS, false);
        h.drain();
        assertThat(h.warns("retry-exhausted-unsettled")).hasSize(1);

        return h;
    }

    /// D.6 row 14 (know 7cc9e79f61). Red when: an artifact reported `retry-exhausted-unsettled` that has an ACTIVE instance again is not
    /// closed by `retry-exhausted-settled`, same subject, once; or the close is raised while nothing has changed.
    @Test
    void exhaustion_closedWhenAnInstanceIsActiveAgain() {
        var h = exhaustedOrders();

        h.deliver(new ClusterInput.Reconcile());
        assertThat(h.warns("retry-exhausted-settled")).as("nothing settled yet").isEmpty();
        node(h, CORE_1, 11L).writes(ORDERS, SliceObservedState.ACTIVE);
        h.drain();
        h.deliver(new ClusterInput.Reconcile());
        h.deliver(new ClusterInput.Reconcile());
        var settled = h.warns("retry-exhausted-settled");

        assertThat(settled).hasSize(1);
        assertThat(settled.getFirst().subject()).isEqualTo(ORDERS.asString());
        assertThat(settled.getFirst().message()).doesNotContain(Recoveries.SUBJECT_GONE);
    }

    /// D.6 row 14, the subject-gone close. Red when: removing the target of a reported artifact leaves `retry-exhausted-unsettled` open.
    @Test
    void exhaustion_targetRemoved_closesTheWarning_subjectGone() {
        var h = exhaustedOrders();

        h.seedRemove(new SliceTargetKey(ORDERS.base()));
        h.drain();
        var settled = h.warns("retry-exhausted-settled");

        assertThat(settled).hasSize(1);
        assertThat(settled.getFirst().subject()).isEqualTo(ORDERS.asString());
        assertThat(settled.getFirst().message()).contains(Recoveries.SUBJECT_GONE);
    }

    private static NodeSim node(FsmHarness h, NodeId node, long token) {
        return new NodeSim(h, node, process(token));
    }

    /// Red when: two artifacts of one blueprint failing fatally in one drain under BEST_EFFORT write two competing outcome
    /// records (one would lose the other's slice) instead of one FAILED record that names both.
    @Test
    void bestEffort_twoFailuresOneDrain_mergeIntoOneOutcomeRecord() {
        var h = leader(DeploymentAtomicity.BEST_EFFORT);

        h.activate();
        LcSupport.publish(h,
                          blueprint("org.example:app:1.0.0",
                                    false,
                                    ATTEMPT,
                                    slice(ORDERS, 1, 1, Set.of()),
                                    slice(BILLING, 1, 1, Set.of())));
        for (var artifact : new Artifact[]{ORDERS, BILLING}) {
            for (var node : h.model().desiredByArtifact.get(artifact).or(PSet.<NodeId> empty()).toList()) {
                node(h, node, 11L).writes(artifact, SliceObservedState.LOADING);
            }
        }

        h.drain();
        h.clearLog();
        for (var artifact : new Artifact[]{ORDERS, BILLING}) {
            for (var node : h.model().desiredByArtifact.get(artifact).or(PSet.<NodeId> empty()).toList()) {
                node(h, node, 11L).fails(artifact, true);
            }
        }

        h.drain();
        var outcomes = h.mutations(DeploymentOutcomeKey.class);

        assertThat(outcomes).as("one outcome mutation").hasSize(1);
        var merged = (DeploymentOutcomeValue) outcomes.getFirst().replacement().or((AetherValue) null);

        assertThat(merged.status()).isEqualTo(DeploymentOutcomeStatus.FAILED);
        assertThat(merged.failingSlices()).containsExactlyInAnyOrder(ORDERS.asString(), BILLING.asString());
    }

    /// Red when: under ALL_OR_NOTHING a transient failure rolls the blueprint back instead of being retried.
    @Test
    void transientFailure_allOrNothing_keepsTheBlueprintAndItsSlices() {
        var h = publishedOrdersAndBilling(DeploymentAtomicity.ALL_OR_NOTHING);

        failOnEveryHost(h, ORDERS, false);
        h.drain();
        assertThat(h.submits(ClusterModel.SubmitKind.ROLLBACK)).isEmpty();
        assertThat(h.store.get(new AppBlueprintKey(blueprintId("org.example:app:1.0.0"))).isPresent()).isTrue();
        assertThat(h.model().desiredByArtifact.get(BILLING).isPresent()).as("the other slice stays placed").isTrue();
        assertThat(h.mutations(SliceDesiredKey.class)).noneMatch(mutation -> mutation.key()
                                                                                     .asString()
                                                                                     .contains(BILLING.asString()));
    }

    /// Red when: under BEST_EFFORT a fatal failure of one slice takes the healthy slices or the blueprint with it, or the
    /// outcome does not carry the failure's own text.
    @Test
    void fatalFailure_bestEffort_leavesTheHealthySlicePlaced() {
        var h = publishedOrdersAndBilling(DeploymentAtomicity.BEST_EFFORT);

        failOnEveryHost(h, ORDERS, true);
        h.drain();
        assertThat(h.submits(ClusterModel.SubmitKind.ROLLBACK)).isEmpty();
        assertThat(h.store.get(new AppBlueprintKey(blueprintId("org.example:app:1.0.0"))).isPresent()).isTrue();
        assertThat(h.store.get(new SliceTargetKey(BILLING.base())).isPresent()).isTrue();
        assertThat(h.model().desiredByArtifact.get(BILLING).isPresent()).as("the healthy slice stays placed").isTrue();
        assertThat(h.store.get(new DeploymentOutcomeKey(blueprintId("org.example:app:1.0.0")))
                          .map(value -> ((DeploymentOutcomeValue) value).cause())).isEqualTo(Option.some("boom"));
    }

    /// Red when: the failing slices an earlier attempt recorded are carried into the outcome of the current attempt.
    @Test
    void outcome_ofAnEarlierAttempt_isNotMergedIntoTheCurrentOne() {
        var h = publishedOrdersAndBilling(DeploymentAtomicity.BEST_EFFORT);

        seedFailedOutcome(h, "org.example:old:1.0.0", "attempt-0");
        failOnEveryHost(h, ORDERS, true);
        h.drain();
        assertThat(failingSlices(h)).containsExactly(ORDERS.asString());
    }

    /// Red when: a failure in a later drain replaces the slices already recorded for the same attempt.
    @Test
    void bestEffort_failuresInTwoDrains_mergeIntoOneOutcomeRecord() {
        var h = publishedOrdersAndBilling(DeploymentAtomicity.BEST_EFFORT);

        failOnEveryHost(h, ORDERS, true);
        h.drain();
        failOnEveryHost(h, BILLING, true);
        h.drain();
        assertThat(failingSlices(h)).containsExactlyInAnyOrder(ORDERS.asString(), BILLING.asString());
    }

    /// Red when: a slice the outcome of this attempt already names is recorded a second time.
    @Test
    void outcome_alreadyNamingTheSlice_doesNotNameItTwice() {
        var h = publishedOrdersAndBilling(DeploymentAtomicity.BEST_EFFORT);

        seedFailedOutcome(h, ORDERS.asString(), ATTEMPT);
        failOnEveryHost(h, ORDERS, true);
        h.drain();
        assertThat(h.mutations(DeploymentOutcomeKey.class)).as("control: the failure was written").isNotEmpty();
        assertThat(failingSlices(h)).containsExactly(ORDERS.asString());
    }

    /// Red when: an outcome already FAILED for this attempt is turned into SUCCEEDED once the surviving slices are active.
    @Test
    void failedOutcome_staysFailed_whenTheSlicesBecomeActive() {
        var control = publishedOrdersAndBilling(DeploymentAtomicity.BEST_EFFORT);

        activateAll(control);
        assertThat(outcome(control).map(DeploymentOutcomeValue::status)).as("control: without the failure it succeeds")
                  .isEqualTo(Option.some(DeploymentOutcomeStatus.SUCCEEDED));
        var h = publishedOrdersAndBilling(DeploymentAtomicity.BEST_EFFORT);

        seedFailedOutcome(h, ORDERS.asString(), ATTEMPT);
        activateAll(h);
        assertThat(outcome(h).map(DeploymentOutcomeValue::status)).isEqualTo(Option.some(DeploymentOutcomeStatus.FAILED));
    }

    /// Red when: the failure of a slice that no AppBlueprint declares writes no outcome although its committed target names the owner.
    @Test
    void fatalFailure_ofAnUndeclaredSlice_writesTheOutcomeOfTheTargetsOwner() {
        var owner = blueprintId("org.example:app:1.0.0");
        var h = LcSupport.leader(DeploymentAtomicity.BEST_EFFORT, 0.5d, CORE_1);

        h.seed(new SliceTargetKey(ORDERS.base()), SlFixtures.ownedTarget(ORDERS, 1, 1, owner));
        SlFixtures.seedGoal(h, CORE_1, ORDERS, SliceGoal.LOADED, SlFixtures.G1);
        SlFixtures.seedRow(h, CORE_1, ORDERS, SliceObservedState.LOADING, SlFixtures.G1, 11L);
        h.activate();
        node(h, CORE_1, 11L).fails(ORDERS, true);
        h.drain();
        assertThat(failingSlices(h)).containsExactly(ORDERS.asString());
    }

    private static void seedFailedOutcome(FsmHarness h, String slice, String attempt) {
        h.seed(new DeploymentOutcomeKey(blueprintId("org.example:app:1.0.0")),
               DeploymentOutcomeValue.failed(List.of(slice), "old", h.wallMs, 2L, attempt));
        h.drain();
    }

    private static Option<DeploymentOutcomeValue> outcome(FsmHarness h) {
        return h.store.get(new DeploymentOutcomeKey(blueprintId("org.example:app:1.0.0")))
                      .map(DeploymentOutcomeValue.class::cast);
    }

    private static List<String> failingSlices(FsmHarness h) {
        return outcome(h).map(DeploymentOutcomeValue::failingSlices)
                      .or(List.of());
    }

    /// The published helper leaves every row at LOADING, which [NodeSim#follows] does not advance: settle LOADED first.
    private static void activateAll(FsmHarness h) {
        for (var artifact : new Artifact[]{ORDERS, BILLING}) {
            for (var node : h.model().desiredByArtifact.get(artifact).or(PSet.<NodeId> empty()).toList()) {
                node(h, node, 11L).writes(artifact, SliceObservedState.LOADED);
            }
        }

        h.drain();
        for (int round = 0; round < 3; round++) {
            for (var artifact : new Artifact[]{ORDERS, BILLING}) {
                for (var node : h.model().desiredByArtifact.get(artifact).or(PSet.<NodeId> empty()).toList()) {
                    node(h, node, 11L).follows(artifact);
                }
            }

            h.drain();
        }
    }

    private FsmHarness publishedOrdersAndBilling(DeploymentAtomicity atomicity) {
        var h = leader(atomicity);

        h.activate();
        LcSupport.publish(h,
                          blueprint("org.example:app:1.0.0",
                                    false,
                                    ATTEMPT,
                                    slice(ORDERS, 1, 1, Set.of()),
                                    slice(BILLING, 1, 1, Set.of())));
        for (var artifact : new Artifact[]{ORDERS, BILLING}) {
            for (var node : h.model().desiredByArtifact.get(artifact).or(PSet.<NodeId> empty()).toList()) {
                node(h, node, 11L).writes(artifact, SliceObservedState.LOADING);
            }
        }

        h.drain();
        h.clearLog();

        return h;
    }

    private static void failOnEveryHost(FsmHarness h, Artifact artifact, boolean fatal) {
        var hosts = h.model().desiredByArtifact.get(artifact).or(PSet.<NodeId> empty()).toList();

        assertThat(hosts).as("control: the slice was placed").isNotEmpty();
        for (var node : hosts) {
            node(h, node, 11L).fails(artifact, fatal);
        }
    }

    private static Option<Version> ordersTarget(FsmHarness h) {
        return h.store.get(new SliceTargetKey(ORDERS.base()))
                      .map(value -> ((SliceTargetValue) value).currentVersion());
    }

    /// Red when: a fatal failure with a prior version recorded under ANOTHER blueprint id restores it by overwriting the failed id
    /// (the failed blueprint stays) instead of putting the prior id and removing the failed one in the same transaction; or the slice target
    /// stays at the failed version, because that one is still published when the prior one is put (#4049).
    @Test
    void rollback_toAPriorVersionUnderAnotherId_putsItAndRemovesTheFailedOne() {
        var h = leader(DeploymentAtomicity.ALL_OR_NOTHING);
        var prior = blueprint("org.example:app:0.9.0", false, "attempt-0", slice(ORDERS, 1, 1, Set.of()));

        h.seed(new AppBlueprintKey(prior.blueprint().id()),
               prior);
        h.seed(new SliceTargetKey(ORDERS.base()),
               new SliceTargetValue(ORDERS.version(),
                                    1,
                                    1,
                                    prior.blueprint().id(),
                                    "CORE_ONLY",
                                    h.wallMs,
                                    Option.none(),
                                    Option.none(),
                                    Option.none()));
        h.activate();
        var next = blueprint("org.example:app:1.0.0", false, ATTEMPT, slice(ORDERS_V2, 1, 1, Set.of()));
        var nextId = next.blueprint().id();

        h.seed(new DeploymentOutcomeKey(nextId), DeploymentOutcomeValue.inProgress(h.wallMs, 1L, ATTEMPT));
        h.seed(DeploymentApplyKey.deploymentApplyKey(nextId),
               DeploymentApplyValue.deploymentApplyValue(nextId,
                                                         ATTEMPT,
                                                         Option.some(prior),
                                                         h.wallMs,
                                                         h.targetsBefore(next, Option.some(prior))));
        h.seed(new AppBlueprintKey(nextId), next);
        h.drain();
        assertThat(ordersTarget(h)).as("control: the failed version is the target")
                  .isEqualTo(Option.some(ORDERS_V2.version()));
        var sim = node(h, CORE_1, 11L);

        sim.follows(ORDERS_V2);
        h.drain();
        sim.fails(ORDERS_V2, true);
        h.drain();
        assertThat(ordersTarget(h)).as("the prior version is the target again").isEqualTo(Option.some(ORDERS.version()));
        assertThat(h.store.get(new AppBlueprintKey(nextId)).isPresent()).as("the failed blueprint is gone").isFalse();
        assertThat(h.store.get(new AppBlueprintKey(prior.blueprint().id()))).as("the prior one is restored under its own id")
                  .isEqualTo(Option.some((AetherValue) prior));
        assertThat(h.store.get(new DeploymentOutcomeKey(nextId)).map(value -> ((DeploymentOutcomeValue) value).status())).isEqualTo(Option.some(DeploymentOutcomeStatus.ROLLED_BACK));
        assertThat(h.store.get(new DeploymentOutcomeKey(nextId)).map(value -> ((DeploymentOutcomeValue) value).cause())).as("the outcome says why")
                  .isEqualTo(Option.some("boom"));
        assertThat(h.store.get(DeploymentApplyKey.deploymentApplyKey(nextId)).isPresent()).as("the apply record goes with the rollback")
                  .isFalse();
    }

    /// Red when: two fatal failures of one blueprint's artifacts in one drain submit two rollbacks (the second would be refused
    /// as a whole by the first one's fence and burn the six-submission budget).
    @Test
    void twoFatalFailures_oneDrain_submitOneRollback() {
        var h = leader(DeploymentAtomicity.ALL_OR_NOTHING);

        h.activate();
        LcSupport.publish(h,
                          blueprint("org.example:app:1.0.0",
                                    false,
                                    ATTEMPT,
                                    slice(ORDERS, 1, 1, Set.of()),
                                    slice(BILLING, 1, 1, Set.of())));
        for (var artifact : new Artifact[]{ORDERS, BILLING}) {
            for (var node : h.model().desiredByArtifact.get(artifact).or(PSet.<NodeId> empty()).toList()) {
                node(h, node, 11L).writes(artifact, SliceObservedState.LOADING);
            }
        }

        h.drain();
        h.policy = FsmHarness.SettlePolicy.HOLD;
        h.clearLog();
        for (var artifact : new Artifact[]{ORDERS, BILLING}) {
            for (var node : h.model().desiredByArtifact.get(artifact).or(PSet.<NodeId> empty()).toList()) {
                node(h, node, 11L).fails(artifact, true);
            }
        }

        h.drain();
        assertThat(h.submits(ClusterModel.SubmitKind.ROLLBACK)).hasSize(1);
    }

    /// Red when: the same FAILED notification delivered twice in one drain writes two UNLOADED goals (two generations) for the pair.
    @Test
    void repeatedFailedReport_isHandledOnce() {
        var h = leader(DeploymentAtomicity.ALL_OR_NOTHING);

        SlFixtures.seedTarget(h, ORDERS, 1, 1);
        h.activate();
        node(h, CORE_1, 11L).follows(ORDERS);
        h.drain();
        h.policy = FsmHarness.SettlePolicy.HOLD;
        h.clearLog();
        node(h, CORE_1, 11L).fails(ORDERS, false);
        h.mailbox.addLast(h.mailbox.peekFirst());
        h.drain();
        assertThat(h.mutations(SliceDesiredKey.class)).as("one UNLOADED goal").hasSize(1);
        assertThat(h.model().desired(SlicePair.slicePair(CORE_1, ORDERS)).map(value -> value.goal())).as("held: not committed")
                  .isEqualTo(Option.some(SliceGoal.ACTIVE));
    }

    /// #2220 (C-2220-1): a node whose write chain is exhausted reports FAILED non-fatal (NodeFsmWriteTest NT-68: the typed `WriteExhausted`
    /// is the reason, `fatal` false). Red when: that report leaves the pair stuck at goal UNLOADED, so the slice is not driven again once
    /// the retry delay (`Failures.transientFailure`, retry timer; 2 s, well before the 30 s tick that would also reconcile) has passed, or the retry is not counted in the durable judgment.
    @Test
    void nonFatalFailed_afterTheRetryDelay_isDrivenToLoadedAgain() {
        var h = LcSupport.leader(DeploymentAtomicity.BEST_EFFORT, 0.5d, CORE_1);
        var node = node(h, CORE_1, 11L);

        h.activate();
        publish(h, blueprint("org.example:app:1.0.0", false, ATTEMPT, slice(ORDERS, 1, 1, Set.of())));
        h.advance(30_000L);
        node.writes(ORDERS, SliceObservedState.LOADING).fails(ORDERS, false);
        h.drain();
        node.follows(ORDERS);
        h.drain();
        h.advance(2_000L);
        h.drain();
        assertThat(h.model().desired(SlicePair.slicePair(CORE_1, ORDERS)).map(value -> value.goal())).as("re-driven after the retry delay")
                  .isEqualTo(Option.some(SliceGoal.LOADED));
        assertThat(h.store.get(new ArtifactJudgmentKey(ORDERS))
                          .map(v -> ((ArtifactJudgmentValue) v).retries()
                                                               .get(CORE_1))).as("the retry is counted")
                  .isEqualTo(Option.some(1));
    }
}
