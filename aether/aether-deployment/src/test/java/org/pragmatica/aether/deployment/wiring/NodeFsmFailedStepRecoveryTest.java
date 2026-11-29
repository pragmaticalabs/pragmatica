// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.node.machine.NodeFsmEffect;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.utility.warning.OperatorWarningCode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.BILLING;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.ORDERS;

/// #3886, the node FSM: a failed step is repaired at `FsmRuntime.handle`, and the node's re-derivation is its own `Rederive` transition
/// (a fresh snapshot of the committed store replaces the Active model in place; no quorum event, R1). The step that fails here is an M2: its dispatch throws on the
/// first effect after the state was committed, so the effects that would have driven the goal are lost and nothing but the recovery can drive it.
class NodeFsmFailedStepRecoveryTest {
    private static final String FAILED = OperatorWarningCode.DEPLOYMENT_FSM_STEP_FAILED.code();
    private static final String RECOVERED = OperatorWarningCode.DEPLOYMENT_FSM_STEP_RECOVERED.code();

    private static long warned(NodeRig rig, String code) {
        synchronized (rig.sunk) {
            return rig.sunk.stream()
                           .filter(NodeFsmEffect.Warn.class::isInstance)
                           .map(NodeFsmEffect.Warn.class::cast)
                           .filter(warn -> warn.code().equals(code))
                           .count();
        }
    }

    private static long resolved(NodeRig rig, String code) {
        synchronized (rig.sunk) {
            return rig.sunk.stream()
                           .filter(NodeFsmEffect.WarnResolved.class::isInstance)
                           .map(NodeFsmEffect.WarnResolved.class::cast)
                           .filter(warn -> warn.code().equals(code))
                           .count();
        }
    }

    @Test
    void aStepFails_thenTheRecovery_theNodeRederivesAndItsNextPassRuns() {
        try (var rig = new NodeRig()) {
            rig.enter();
            rig.permit(ORDERS).settle();
            rig.failNextSink();
            rig.goal(ORDERS, SliceGoal.ACTIVE);
            rig.awaitThat(() -> warned(rig, FAILED) == 1);
            rig.settle();

            assertThat(rig.stateOf(ORDERS).isPresent()).as("control: the failed step drove nothing").isFalse();
            assertThat(rig.countOf("Rederive")).as("control: no recovery before its period").isZero();

            rig.clock.advance(FsmRuntime.RECOVERY_DELAY_MS);
            rig.settle();
            rig.awaitState(ORDERS, SliceObservedState.ACTIVE);

            assertThat(rig.countOf("Rederive")).as("the recovery is the Rederive transition").isEqualTo(1);
            assertThat(rig.countOf("QuorumDisappeared")).as("the recovery is no quorum event").isZero();
            assertThat(resolved(rig, RECOVERED)).as("the recovery that ran closes nothing (R4)").isZero();

            rig.permit(BILLING).goal(BILLING, SliceGoal.ACTIVE);
            rig.awaitState(BILLING, SliceObservedState.ACTIVE);
            rig.settle();

            assertThat(resolved(rig, RECOVERED)).as("the event is closed by the next successful step").isEqualTo(1);
        }
    }
}
