// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.util.Set;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.node.machine.LocalStep;
import org.pragmatica.aether.deployment.node.machine.NodeFsmEffect;
import org.pragmatica.aether.deployment.node.machine.NodeFsmInput;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.utility.warning.OperatorWarningCode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.BILLING;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.ORDERS;

/// #3886 round 2, the node side of the recovery (CTO rulings 1 and 2). Each defect has a TRIPWIRE (enabled, asserts what the code does TODAY, its
/// message names the real test to enable) and the real assertions beside it as a `@Disabled` test over the same scenario.
///
/// R1: the recovery is a synthetic quorum cycle, so a failed step on ORDERS also suspends and re-publishes BILLING, a serving slice the failed
/// step never touched, and is counted as a real quorum loss. R3: the recovery of a Dormant node re-derives nothing and still reports RECOVERED.
/// The pins at the end are enabled behaviour (the recovery's pacing: planted bugs a05, a06).
class NodeFsmRecoveryAttackTest {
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

    private static long runs(NodeRig rig, LocalStep step, Artifact artifact) {
        synchronized (rig.localOps.runs) {
            return rig.localOps.runs.stream()
                                    .filter(run -> run.op().step() == step)
                                    .filter(run -> run.op().artifact().filter(artifact::equals).isPresent())
                                    .count();
        }
    }

    /// BILLING serves; then an M2 on ORDERS's goal step fails.
    private static void servingBillingThenOrdersFails(NodeRig rig) {
        rig.enter();
        rig.permit(BILLING).goal(BILLING, SliceGoal.ACTIVE);
        rig.awaitState(BILLING, SliceObservedState.ACTIVE);
        rig.settle();
        rig.loaded = Set.of(BILLING, ORDERS);
        rig.permit(ORDERS).settle();
        rig.failNextSink();
        rig.goal(ORDERS, SliceGoal.ACTIVE);
        rig.awaitThat(() -> warned(rig, FAILED) == 1);
        rig.settle();
    }

    // -- R1: a recovery is not a quorum event and disturbs no serving slice (ruling 1, invariant N) -----------------------------------------

    private record Disturbance(long suspendsOfBilling, long publishesBefore, long publishesAfter, long quorumDisappeared, long quorumEstablished) {}

    /// BILLING serves, a step on ORDERS fails, the recovery period passes and ORDERS is driven.
    private static Disturbance aRecoveryOverAServingSlice() {
        try (var rig = new NodeRig()) {
            servingBillingThenOrdersFails(rig);
            var publishes = runs(rig, LocalStep.PUBLISH_ROUTES, BILLING);

            assertThat(publishes).as("control: BILLING published its routes once").isEqualTo(1);
            assertThat(runs(rig, LocalStep.SUSPEND, BILLING)).as("control: nothing suspended BILLING before the recovery").isZero();

            var quorumUp = rig.metric("QuorumEstablished", "applied");

            rig.clock.advance(FsmRuntime.RECOVERY_DELAY_MS);
            rig.settle();
            rig.awaitState(ORDERS, SliceObservedState.ACTIVE);
            rig.settle();

            assertThat(resolved(rig, RECOVERED)).as("control: the recovery ran").isEqualTo(1);

            return new Disturbance(runs(rig, LocalStep.SUSPEND, BILLING),
                                   publishes,
                                   runs(rig, LocalStep.PUBLISH_ROUTES, BILLING),
                                   rig.metric("QuorumDisappeared", "applied"),
                                   rig.metric("QuorumEstablished", "applied") - quorumUp);
        }
    }

    @Test
    void anUnrelatedStepFails_tripwire_theRecoveryStillSuspendsAndRepublishesAServingSlice() {
        var disturbance = aRecoveryOverAServingSlice();

        assertThat(disturbance.suspendsOfBilling())
            .as("TRIPWIRE #3886 R1: the recovery still suspends a serving slice the failed step never touched (the route Remove commits cluster-wide). "
                + "When the recovery is its own transition this fails with 0: delete this test and enable anUnrelatedStepFails_theRecovery_leavesAServingSliceUndisturbed")
            .isEqualTo(1);
        assertThat(disturbance.publishesAfter()).as("TRIPWIRE #3886 R1: and re-publishes its routes").isEqualTo(disturbance.publishesBefore() + 1);
        assertThat(disturbance.quorumDisappeared()).as("TRIPWIRE #3886 R1: and the recovery is still counted as a quorum loss").isEqualTo(1);
        assertThat(disturbance.quorumEstablished()).as("TRIPWIRE #3886 R1: and as a quorum re-entry").isEqualTo(1);
    }

    @Disabled("#3886 R1 (CTO ruling 1, invariant N): enable when the recovery is one transition that re-derives from the store and is no quorum event; delete the tripwire")
    @Test
    void anUnrelatedStepFails_theRecovery_leavesAServingSliceUndisturbed() {
        var disturbance = aRecoveryOverAServingSlice();

        assertThat(disturbance.suspendsOfBilling())
            .as("a recovery the operator never caused suspends BILLING, which the failed ORDERS step never touched")
            .isZero();
        assertThat(disturbance.publishesAfter()).as("and re-publishes BILLING's routes").isEqualTo(disturbance.publishesBefore());
        assertThat(disturbance.quorumDisappeared()).as("a recovery is never a quorum event: no synthetic QuorumDisappeared").isZero();
        assertThat(disturbance.quorumEstablished()).as("a recovery is never a quorum event: no synthetic QuorumEstablished").isZero();
    }

    // -- R3: no RECOVERED for a node that is not active (ruling 2) --------------------------------------------------------------------------

    /// A step fails, then a genuine quorum loss makes the node Dormant, then the recovery period passes. Returns the RECOVERED events.
    private static long recoveredWhileDormant() {
        try (var rig = new NodeRig()) {
            servingBillingThenOrdersFails(rig);
            rig.interpreter.deliver(new NodeFsmInput.QuorumDisappeared());
            rig.settle();

            assertThat(rig.interpreter.model().active()).as("control: the node is Dormant").isFalse();
            assertThat(resolved(rig, RECOVERED)).as("control: nothing recovered yet").isZero();

            rig.clock.advance(FsmRuntime.RECOVERY_DELAY_MS);
            rig.settle();

            assertThat(rig.interpreter.model().active()).as("control: nothing re-entered the node").isFalse();

            return resolved(rig, RECOVERED);
        }
    }

    @Test
    void theRecoveryFindsTheNodeDormant_tripwire_stillReportsRecovered() {
        assertThat(recoveredWhileDormant())
            .as("TRIPWIRE #3886 R3: a recovery that finds the node Dormant re-derives nothing and still publishes RECOVERED. "
                + "When that is fixed this fails with 0: delete this test and enable theRecoveryFindsTheNodeDormant_reportsNoRecovered")
            .isEqualTo(1);
    }

    @Disabled("#3886 R3 (CTO ruling 2, invariant E): enable when RECOVERED is never published while Dormant or inactive; delete the tripwire")
    @Test
    void theRecoveryFindsTheNodeDormant_reportsNoRecovered() {
        assertThat(recoveredWhileDormant()).as("nothing was re-derived, so nothing recovered").isZero();
    }

    /// The same defect through the attack's own route: the recovery cycle's entry fails and leaves the node Dormant; the next recovery must not
    /// report the model re-derived. (This route disappears with R1's cycle: delete the pair then, the Dormant pair above stays.)
    private static long recoveredAfterTheCyclesEntryFailed() {
        try (var rig = new NodeRig()) {
            servingBillingThenOrdersFails(rig);
            rig.snapshotFault = new IllegalStateException("injected: the snapshot read fails (v3886a)");

            rig.clock.advance(FsmRuntime.RECOVERY_DELAY_MS);
            rig.settle();
            rig.awaitThat(() -> warned(rig, FAILED) == 2);
            rig.settle();

            assertThat(rig.interpreter.model().active()).as("control: the recovery's cycle left the node Dormant").isFalse();
            assertThat(runs(rig, LocalStep.SUSPEND, BILLING)).as("control: the cycle suspended BILLING").isEqualTo(1);
            assertThat(resolved(rig, RECOVERED)).as("control: a failed re-derivation reports no recovery").isZero();

            rig.clock.advance(FsmRuntime.RECOVERY_DELAY_MS);
            rig.settle();

            assertThat(rig.interpreter.model().active()).as("control: nothing re-entered the node").isFalse();

            return resolved(rig, RECOVERED);
        }
    }

    @Test
    void theRecoverysEntryKeepsFailing_tripwire_theNextRecoveryStillReportsRecovered() {
        assertThat(recoveredAfterTheCyclesEntryFailed())
            .as("TRIPWIRE #3886 R3 (cycle route): the next recovery still reports RECOVERED over a Dormant node. "
                + "When that is fixed this fails with 0: enable theRecoverysEntryKeepsFailing_noRecoveryIsReportedWhileTheNodeIsDormant")
            .isEqualTo(1);
    }

    @Disabled("#3886 R3 (CTO ruling 2): enable with the Dormant pair; delete the tripwire")
    @Test
    void theRecoverysEntryKeepsFailing_noRecoveryIsReportedWhileTheNodeIsDormant() {
        assertThat(recoveredAfterTheCyclesEntryFailed())
            .as("the next recovery finds the node Dormant, re-derives nothing, and must not report the model re-derived")
            .isZero();
    }

    // -- R7 pins: the node's recovery pacing (a05: delay 0, a06: delay 1 ms) ---------------------------------------------------------------

    @Test
    void aFailedStep_armsTheNodesRecoveryOneRecoveryDelayOut_andNothingIsReadEarlier() {
        try (var rig = new NodeRig()) {
            rig.enter();
            rig.permit(ORDERS).settle();

            rig.failNextSink();
            rig.goal(ORDERS, SliceGoal.ACTIVE);
            rig.awaitThat(() -> warned(rig, FAILED) == 1);
            rig.settle();

            assertThat(rig.clock.entries.getLast().delayMs).as("the recovery, the last timer armed, is RECOVERY_DELAY_MS out").isEqualTo(FsmRuntime.RECOVERY_DELAY_MS);

            var reads = rig.snapshots.get();

            rig.clock.advance(FsmRuntime.RECOVERY_DELAY_MS - 1);
            rig.settle();

            assertThat(rig.snapshots.get()).as("nothing re-derives before the period has passed").isEqualTo(reads);

            rig.clock.advance(1);
            rig.settle();
            rig.awaitThat(() -> rig.snapshots.get() > reads);

            assertThat(rig.snapshots.get()).as("the recovery re-reads the committed store once the period has passed").isEqualTo(reads + 1);
        }
    }
}
