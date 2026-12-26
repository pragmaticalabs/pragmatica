// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.util.Set;
import java.util.concurrent.CountDownLatch;

import org.pragmatica.aether.deployment.node.machine.LocalStep;
import org.pragmatica.aether.deployment.node.machine.NodeFsmEffect;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.utility.warning.OperatorWarningCode;

import org.junit.jupiter.api.Test;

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

    private static void aGoalStepFails(NodeRig rig) {
        rig.enter();
        rig.permit(ORDERS).settle();
        rig.failSinkOf("DesiredPut");
        rig.goal(ORDERS, SliceGoal.ACTIVE);
        rig.awaitThat(() -> warned(rig, FAILED) == 1);
        rig.settle();
    }

    @Test
    void aStepFails_thenTheRecovery_theNodeRederivesAndItsNextPassRuns() {
        try (var rig = new NodeRig()) {
            aGoalStepFails(rig);

            assertThat(rig.stateOf(ORDERS).isPresent()).as("control: the failed step drove nothing").isFalse();
            assertThat(rig.countOf("Rederive")).as("control: no recovery before its period").isZero();

            // The recovery alone (#4373): the failed step also armed a write probe, which drives the slice by itself and races the recovery.
            rig.clock.fire(FsmRuntime.RECOVERY_DELAY_MS);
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

    /// #4373: the recovery lands behind the write probe's chain. The consumer is held after the probe's echo is stepped, with the `LOAD` result already
    /// queued, so the recovery re-derives a `LOADED` row. The slice store reports that load, as the real one does: the chain is resumed, not condemned.
    ///
    /// Why the product cannot re-derive a `LOADED` or `ACTIVATING` row while its load is still invisible:
    ///
    /// - a load that has not answered leaves the row at `LOADING`: a chain step runs only after the committed echo of the write before it
    ///   (`Writes.afterConfirm`), and `Plans.forActive` does not ask the store for `LOADING`;
    /// - `SliceStore.loadSlice` answers only once its entry is resolved, which is what `loaded()` lists;
    /// - `NodeFsmInterpreter.snapshotCut` reads `loaded` before the committed rows, but this FSM's thread writes `LOADED` only after the answer
    ///   and runs `Rederive` itself, so a `LOADED` row in the cut was written after a load the earlier read already saw.
    @Test
    void recovery_landingBehindTheProbesChain_resumesTheLoadedSlice() {
        try (var rig = new NodeRig()) {
            aGoalStepFails(rig);
            rig.loaded = Set.of(ORDERS);
            var probeHeld = new CountDownLatch(1);
            var echoHeld = new CountDownLatch(1);
            var echoes = rig.countOf("ObservedPut");

            rig.gate = probeHeld;
            rig.clock.advance(FsmRuntime.RECOVERY_DELAY_MS - 1);
            rig.awaitThat(() -> rig.countOf("TimerFired") == 1);
            rig.gate = echoHeld;
            probeHeld.countDown();
            rig.awaitThat(() -> rig.countOf("ObservedPut") > echoes);
            rig.clock.fire(FsmRuntime.RECOVERY_DELAY_MS);
            rig.gate = null;
            echoHeld.countDown();
            rig.awaitState(ORDERS, SliceObservedState.ACTIVE);
            rig.settle();

            assertThat(rig.countOf("Rederive")).as("control: the recovery ran").isEqualTo(1);
            assertThat(rig.localOps.count(LocalStep.LOAD)).as("the loaded slice is activated, not loaded again").isEqualTo(1);
        }
    }
}
