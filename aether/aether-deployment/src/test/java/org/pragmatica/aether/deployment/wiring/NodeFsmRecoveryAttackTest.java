// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.util.Set;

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

/// #3886 round 2, the node side of the recovery (CTO rulings 1 and 2).
///
/// R1 (invariant N): the recovery is one transition of its own, no quorum cycle, so a failed step on ORDERS suspends and unpublishes nothing of BILLING, a
/// serving slice the failed step never touched, and counts no quorum event. R3 (invariant E): a recovery that re-derived nothing (the node is Dormant, or
/// its snapshot read fails) reports no RECOVERED. The pins at the end are behaviour (the recovery's pacing: planted bugs a05, a06).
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
        rig.failSinkOf("DesiredPut");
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

            assertThat(rig.countOf("Rederive")).as("control: the recovery ran").isEqualTo(1);

            return new Disturbance(runs(rig, LocalStep.SUSPEND, BILLING),
                                   publishes,
                                   runs(rig, LocalStep.PUBLISH_ROUTES, BILLING),
                                   rig.metric("QuorumDisappeared", "applied"),
                                   rig.metric("QuorumEstablished", "applied") - quorumUp);
        }
    }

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

            rig.permit(ORDERS).goal(ORDERS, SliceGoal.ACTIVE);
            rig.settle();

            assertThat(rig.interpreter.model().active()).as("control: a step while Dormant re-entered nothing").isFalse();

            return resolved(rig, RECOVERED);
        }
    }

    @Test
    void theRecoveryFindsTheNodeDormant_reportsNoRecovered() {
        assertThat(recoveredWhileDormant()).as("nothing was re-derived, and a step that ran while Dormant is no successful step: nothing recovered").isZero();
    }

    /// The recovery's own snapshot read keeps failing: the recovery re-derives nothing, so it reports nothing, and a failed recovery changes nothing
    /// (the node stays Active and BILLING keeps serving). Returns the RECOVERED events after two failed recoveries.
    private static long recoveredWhileTheRecoverysSnapshotReadKeepsFailing() {
        try (var rig = new NodeRig()) {
            servingBillingThenOrdersFails(rig);
            rig.snapshotFault = new IllegalStateException("injected: the snapshot read fails (v3886a)");

            var reads = rig.snapshots.get();

            rig.clock.advance(FsmRuntime.RECOVERY_DELAY_MS);
            rig.settle();
            rig.awaitThat(() -> rig.snapshots.get() == reads + 1);
            rig.settle();

            assertThat(rig.interpreter.model().active()).as("control: a failed recovery leaves the node Active").isTrue();
            assertThat(runs(rig, LocalStep.SUSPEND, BILLING)).as("control: a failed recovery suspends nothing").isZero();
            assertThat(resolved(rig, RECOVERED)).as("control: a failed re-derivation reports no recovery").isZero();

            rig.clock.advance(FsmRuntime.RECOVERY_DELAY_MS);
            rig.settle();
            rig.awaitThat(() -> rig.snapshots.get() == reads + 2);
            rig.settle();

            assertThat(warned(rig, FAILED)).as("control: the failed recoveries are inside the one episode: no new FAILED (R4)").isEqualTo(1);

            return resolved(rig, RECOVERED);
        }
    }

    @Test
    void theRecoverysSnapshotReadKeepsFailing_noRecoveryIsReported() {
        assertThat(recoveredWhileTheRecoverysSnapshotReadKeepsFailing())
            .as("every recovery failed before it re-derived anything, so none may report the model re-derived")
            .isZero();
    }

    // -- R7 pins: the node's recovery pacing (a05: delay 0, a06: delay 1 ms) ---------------------------------------------------------------

    @Test
    void aFailedStep_armsTheNodesRecoveryOneRecoveryDelayOut_andNothingIsReadEarlier() {
        try (var rig = new NodeRig()) {
            rig.enter();
            rig.permit(ORDERS).settle();

            rig.failSinkOf("DesiredPut");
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
