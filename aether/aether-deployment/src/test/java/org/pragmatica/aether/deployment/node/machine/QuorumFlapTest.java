// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.node.machine;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.node.machine.NodeHarness.ARTIFACT;
import static org.pragmatica.aether.deployment.node.machine.NodeHarness.G1;
import static org.pragmatica.aether.deployment.node.machine.NodeHarness.G2;

/// #4049: a quorum loss that lands while a chain runs. The invariant: a node without quorum serves no slice, and after the last quorum return
/// every slice whose committed row is ACTIVE is registered again (bridge, legs, routes).
class QuorumFlapTest {
    private static NodeHarness serving() {
        var h = new NodeHarness();

        h.establish().permit(ARTIFACT).goal(ARTIFACT, SliceGoal.ACTIVE, G1);
        assertThat(h.state(ARTIFACT).or(SliceObservedState.UNKNOWN)).isEqualTo(SliceObservedState.ACTIVE);

        return h;
    }

    /// Quorum lost, back, and lost again while the reactivation runs `step`.
    private static NodeHarness lostAgainAt(LocalStep step) {
        var h = serving();

        h.feed(new NodeFsmInput.QuorumDisappeared());
        h.hold(step);

        return returnedThenLostAt(h, step);
    }

    private static NodeHarness returnedThenLostAt(NodeHarness h, LocalStep step) {
        h.clearEffects().establish();
        assertThat(h.localSteps()).as("precondition: the reactivation reached the held step").contains(step);
        h.clearEffects().feed(new NodeFsmInput.QuorumDisappeared());
        assertThat(h.localSteps()).as("the loss takes down what the reactivation registered").containsExactly(LocalStep.SUSPEND);
        assertThat(h.state(ARTIFACT).or(SliceObservedState.UNKNOWN)).as("a loss writes nothing").isEqualTo(SliceObservedState.ACTIVE);

        return h;
    }

    private static void returnedAndServing(NodeHarness h, LocalStep held) {
        h.holdSteps.put(held, false);
        h.clearEffects().establish();

        assertThat(h.state(ARTIFACT).or(SliceObservedState.UNKNOWN)).as("the committed row").isEqualTo(SliceObservedState.ACTIVE);
        assertThat(h.record(ARTIFACT).serving()).as("serving after the last return").isTrue();
        assertThat(h.localSteps()).as("registered again after the last return")
                                  .contains(LocalStep.REGISTER_BRIDGE, LocalStep.BUILD_LEGS, LocalStep.PUBLISH_ROUTES);
    }

    @Test
    void twoCompleteCycles_reactivateBothTimes() {
        var h = serving();

        h.feed(new NodeFsmInput.QuorumDisappeared()).establish();
        h.clearEffects().feed(new NodeFsmInput.QuorumDisappeared());

        assertThat(h.localSteps()).containsExactly(LocalStep.SUSPEND);
        returnedAndServing(h, LocalStep.REGISTER_BRIDGE);
    }

    @Test
    void secondLoss_whileTheBridgeIsRegistering_isReactivated() {
        returnedAndServing(lostAgainAt(LocalStep.REGISTER_BRIDGE), LocalStep.REGISTER_BRIDGE);
    }

    @Test
    void secondLoss_whileTheLegsAreBuilt_isReactivated() {
        returnedAndServing(lostAgainAt(LocalStep.BUILD_LEGS), LocalStep.BUILD_LEGS);
    }

    @Test
    void secondLoss_whileTheRoutesArePublishing_isReactivated() {
        returnedAndServing(lostAgainAt(LocalStep.PUBLISH_ROUTES), LocalStep.PUBLISH_ROUTES);
    }

    @Test
    void thirdLossInARow_isReactivated() {
        var h = returnedThenLostAt(lostAgainAt(LocalStep.PUBLISH_ROUTES), LocalStep.PUBLISH_ROUTES);

        returnedAndServing(h, LocalStep.PUBLISH_ROUTES);
    }

    /// A first activation has registered the bridge by then; its row still says ACTIVATING, so the next entry resumes the activation.
    @Test
    void loss_duringAFirstActivation_takesTheBridgeDown_andTheReturnActivates() {
        var h = new NodeHarness();

        h.hold(LocalStep.BUILD_LEGS).establish().permit(ARTIFACT).goal(ARTIFACT, SliceGoal.ACTIVE, G1);
        assertThat(h.localSteps()).as("precondition: the bridge is registered").contains(LocalStep.REGISTER_BRIDGE, LocalStep.BUILD_LEGS);
        assertThat(h.state(ARTIFACT).or(SliceObservedState.UNKNOWN)).isEqualTo(SliceObservedState.ACTIVATING);
        h.clearEffects().feed(new NodeFsmInput.QuorumDisappeared());

        assertThat(h.localSteps()).as("a node without quorum serves nothing").containsExactly(LocalStep.SUSPEND);
        returnedAndServing(h, LocalStep.BUILD_LEGS);
    }

    /// Before its DEACTIVATING row commits a deactivation has unregistered nothing: the bridge and the routes are still up.
    @Test
    void loss_duringADeactivation_takesTheSliceDown_andTheReturnFinishesTheDeactivation() {
        var h = serving();

        h.hold(LocalStep.PREPARE_TEARDOWN).clearEffects().goal(ARTIFACT, SliceGoal.LOADED, G2);
        assertThat(h.localSteps()).as("precondition: the deactivation runs").containsExactly(LocalStep.PREPARE_TEARDOWN);
        h.clearEffects().feed(new NodeFsmInput.QuorumDisappeared());

        assertThat(h.localSteps()).as("a node without quorum serves nothing").containsExactly(LocalStep.SUSPEND);

        h.holdSteps.put(LocalStep.PREPARE_TEARDOWN, false);
        h.clearEffects().establish();

        assertThat(h.state(ARTIFACT).or(SliceObservedState.UNKNOWN)).isEqualTo(SliceObservedState.LOADED);
        assertThat(h.record(ARTIFACT).serving()).isFalse();
        assertThat(h.localSteps()).as("the deactivation, not a reactivation").doesNotContain(LocalStep.REGISTER_BRIDGE);
    }
}
