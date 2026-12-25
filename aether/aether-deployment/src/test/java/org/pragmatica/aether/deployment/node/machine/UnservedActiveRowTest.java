// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.node.machine;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherValue.Generation;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.node.machine.NodeHarness.ARTIFACT;
import static org.pragmatica.aether.deployment.node.machine.NodeHarness.G1;
import static org.pragmatica.aether.deployment.node.machine.NodeHarness.G2;

/// #4049, the level rule: with a quorum, a committed goal ACTIVE, a committed row ACTIVE and no chain running, a slice that is not serving is
/// reactivated, whatever dropped its chain. A failure whose FAILED row did not commit is written again instead.
class UnservedActiveRowTest {
    private static final String REASON = "the routes were refused";

    private static NodeHarness serving() {
        var h = new NodeHarness();

        h.establish().permit(ARTIFACT).goal(ARTIFACT, SliceGoal.ACTIVE, G1);
        assertThat(state(h)).isEqualTo(SliceObservedState.ACTIVE);

        return h.clearEffects();
    }

    /// The reactivation after a quorum loss is running `step`.
    private static NodeHarness reactivatingAt(LocalStep step) {
        var h = serving();

        h.feed(new NodeFsmInput.QuorumDisappeared()).hold(step).clearEffects().establish();
        assertThat(h.localSteps()).as("precondition: the reactivation reached the held step").contains(step);
        h.holdSteps.put(step, false);

        return h.clearEffects();
    }

    /// The reactivation failed and unpublished; its FAILED row is submitted and not committed.
    private static NodeHarness failedUncommitted() {
        var h = serving();

        h.feed(new NodeFsmInput.QuorumDisappeared())
         .script(LocalStep.PUBLISH_ROUTES, LocalOutcome.failed(Causes.cause(REASON)))
         .loseWritesOf(SliceObservedState.FAILED)
         .clearEffects()
         .establish();
        assertThat(h.submitsOf(SliceObservedState.FAILED)).as("precondition: FAILED is submitted").hasSize(1);
        assertThat(state(h)).as("precondition: and not committed").isEqualTo(SliceObservedState.ACTIVE);

        return h;
    }

    private static NodeHarness healthyAgain(NodeHarness h) {
        return h.script(LocalStep.PUBLISH_ROUTES, LocalOutcome.done()).loseWritesOf().clearEffects();
    }

    private static NodeHarness rederive(NodeHarness h) {
        return h.feed(new NodeFsmInput.Rederive(h.snapshot()));
    }

    private static SliceObservedState state(NodeHarness h) {
        return h.state(ARTIFACT).or(SliceObservedState.UNKNOWN);
    }

    private static long reactivations(NodeHarness h) {
        return h.localSteps().stream().filter(step -> step == LocalStep.REGISTER_BRIDGE).count();
    }

    private static void assertServingAgain(NodeHarness h) {
        assertThat(reactivations(h)).as("reactivated once").isEqualTo(1L);
        assertThat(h.localSteps()).contains(LocalStep.BUILD_LEGS, LocalStep.PUBLISH_ROUTES);
        assertThat(h.record(ARTIFACT).serving()).isTrue();
        assertThat(state(h)).isEqualTo(SliceObservedState.ACTIVE);
    }

    private static void assertFailedAgain(NodeHarness h) {
        assertThat(state(h)).as("the lost FAILED row is written again").isEqualTo(SliceObservedState.FAILED);
        assertThat(h.observed(ARTIFACT).flatMap(SliceObservedValue::failureReason).or("")).contains(REASON);
        assertThat(reactivations(h)).as("not replaced by a reactivation").isZero();
    }

    // ---------------------------------------------------------------- W1: the failure's row is lost with the quorum
    @Test
    void failureNotCommittedBeforeTheLoss_isWrittenAgainAtTheReturn() {
        var h = failedUncommitted();

        h.feed(new NodeFsmInput.QuorumDisappeared());
        healthyAgain(h).establish();

        assertFailedAgain(h);
        assertThat(h.submitsOf(SliceObservedState.FAILED)).as("written once").hasSize(1);
    }

    @Test
    void failureNotCommittedBeforeARederive_isWrittenAgain() {
        assertFailedAgain(rederive(healthyAgain(failedUncommitted())));
    }

    @Test
    void failureOfAnOlderGoal_isDropped_andTheSliceIsReactivated() {
        var h = failedUncommitted();

        h.feed(new NodeFsmInput.QuorumDisappeared());
        healthyAgain(h).goal(ARTIFACT, SliceGoal.ACTIVE, G2).clearEffects().establish();

        assertServingAgain(h);
        assertThat(h.submitsOf(SliceObservedState.FAILED)).isEmpty();
    }

    /// The FAILED write of before the loss commits after the return, while the repeated one is lost: the pair ends FAILED, once.
    @Test
    void theOldFailedWrite_committingAfterTheReturn_settlesThePair() {
        var h = failedUncommitted();
        var old = h.submitsOf(SliceObservedState.FAILED).getFirst();

        h.feed(new NodeFsmInput.QuorumDisappeared());
        healthyAgain(h).loseWritesOf(SliceObservedState.FAILED).establish();
        assertThat(state(h)).as("precondition: the repeated write is lost").isEqualTo(SliceObservedState.ACTIVE);
        h.loseWritesOf().applyLate(old);

        assertFailedAgain(h);
        assertThat(h.record(ARTIFACT).isIdle()).as("nothing is left in flight").isTrue();
    }

    // ---------------------------------------------------------------- W2: a rederive drops the running reactivation
    @Test
    void rederive_whileTheBridgeIsRegistering_reactivates() {
        assertServingAgain(rederive(reactivatingAt(LocalStep.REGISTER_BRIDGE)));
    }

    @Test
    void rederive_whileTheRoutesArePublishing_reactivates() {
        assertServingAgain(rederive(reactivatingAt(LocalStep.PUBLISH_ROUTES)));
    }

    // ---------------------------------------------------------------- what the rule must not do
    @Test
    void aSliceBeingTakenDown_isNotWoken() {
        for (var goal : new SliceGoal[]{SliceGoal.LOADED, SliceGoal.UNLOADED}) {
            var h = reactivatingAt(LocalStep.PUBLISH_ROUTES);

            h.goal(ARTIFACT, goal, G2).clearEffects();
            rederive(h);

            assertThat(reactivations(h)).as("goal %s", goal).isZero();
            assertThat(h.record(ARTIFACT).serving()).isFalse();
        }
    }

    @Test
    void aSliceWithoutACommittedTarget_waitsForIt() {
        var h = reactivatingAt(LocalStep.PUBLISH_ROUTES);

        h.targets.remove(ARTIFACT.base());
        h.feed(new NodeFsmInput.TargetRemove(ARTIFACT.base())).clearEffects();
        rederive(h);
        assertThat(reactivations(h)).as("withheld").isZero();

        h.permit(ARTIFACT);
        assertServingAgain(h);
    }

    @Test
    void aReactivationThatFails_endsFailed_andIsNotRepeated() {
        var h = reactivatingAt(LocalStep.PUBLISH_ROUTES);

        h.script(LocalStep.PUBLISH_ROUTES, LocalOutcome.failed(Causes.cause(REASON)));
        rederive(h);
        for (int i = 0; i < 20; i++) {
            h.goal(ARTIFACT, SliceGoal.ACTIVE, G1);
        }

        assertThat(state(h)).isEqualTo(SliceObservedState.FAILED);
        assertThat(reactivations(h)).as("one attempt").isEqualTo(1L);
        assertThat(h.submitsOf(SliceObservedState.FAILED)).as("one FAILED row").hasSize(1);
    }

    @Test
    void aRunningReactivation_isNotStartedASecondTime() {
        var h = serving();

        h.feed(new NodeFsmInput.QuorumDisappeared()).hold(LocalStep.REGISTER_BRIDGE).clearEffects().establish();
        for (int i = 0; i < 5; i++) {
            h.goal(ARTIFACT, SliceGoal.ACTIVE, G1);
        }
        assertThat(reactivations(h)).as("while it runs").isEqualTo(1L);

        h.holdSteps.put(LocalStep.REGISTER_BRIDGE, false);
        h.settle(LocalStep.REGISTER_BRIDGE, LocalOutcome.done());

        assertServingAgain(h);
    }

    /// The machine has no tick: the rule runs when a goal, a target or a rederive makes the pair be evaluated. Each round gives it all three,
    /// so this shows that no evaluation of a serving slice reactivates it, and not that a timer is silent.
    @Test
    void aServingSlice_isNeverReactivated() {
        var h = serving();

        for (int i = 0; i < 300; i++) {
            h.goal(ARTIFACT, SliceGoal.ACTIVE, new Generation(G1.viewSequence(), i + 1L));
            h.permit(ARTIFACT);
            h.feed(new NodeFsmInput.ConfigChanged("quiet-" + i));
            rederive(h);
        }

        assertThat(h.localSteps()).as("only the notices of the config changes").hasSize(300).containsOnly(LocalStep.NOTIFY_CONFIG);
        assertThat(h.record(ARTIFACT).serving()).isTrue();
        assertThat(state(h)).isEqualTo(SliceObservedState.ACTIVE);
    }
}
