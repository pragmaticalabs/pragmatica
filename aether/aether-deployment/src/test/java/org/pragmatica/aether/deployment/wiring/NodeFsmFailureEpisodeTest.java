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

/// #3886 round 2, R4 (CTO ruling 2, invariant E) on the NODE FSM: a persistent failure is ONE episode. FAILED opens it once; RECOVERED closes it only on a
/// later successful step, never because a recovery ran. One `FsmRuntime` serves both FSMs; the cluster side is `ClusterFsmFailureEpisodeEventStreamTest`.
///
/// The persistent failure is a step that fails once and a recovery whose own snapshot read keeps failing, over five recovery periods.
class NodeFsmFailureEpisodeTest {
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

    private record Episode(long failedAfterPoison, long recoveredAfterPoison, long recoveredAfterRecovery, long failedAfterGoodStep, long recoveredAfterGoodStep) {}

    private static void periodPasses(NodeRig rig) {
        rig.clock.advance(FsmRuntime.RECOVERY_DELAY_MS);
        rig.settle();
    }

    /// A step fails; the recovery's snapshot read keeps failing for five periods; the fault clears and a recovery re-derives; then a good step is driven.
    private static Episode aPoisonOverFivePeriodsThenAGoodStep() {
        try (var rig = new NodeRig()) {
            rig.enter();
            rig.permit(ORDERS).settle();
            rig.failSinkOf("DesiredPut");
            rig.goal(ORDERS, SliceGoal.ACTIVE);
            rig.awaitThat(() -> warned(rig, FAILED) == 1);
            rig.settle();
            rig.snapshotFault = new IllegalStateException("injected: the snapshot read fails (R4)");

            var reads = rig.snapshots.get();

            for (var period = 1; period <= 5; period++) {
                var attempts = reads + period;

                periodPasses(rig);
                rig.awaitThat(() -> rig.snapshots.get() >= attempts);
                rig.settle();
            }

            var failed = warned(rig, FAILED);
            var recovered = resolved(rig, RECOVERED);

            rig.snapshotFault = null;
            periodPasses(rig);
            rig.awaitState(ORDERS, SliceObservedState.ACTIVE);
            rig.settle();

            var afterRecovery = resolved(rig, RECOVERED);

            rig.permit(BILLING).goal(BILLING, SliceGoal.ACTIVE);
            rig.awaitState(BILLING, SliceObservedState.ACTIVE);
            rig.settle();

            return new Episode(failed, recovered, afterRecovery, warned(rig, FAILED), resolved(rig, RECOVERED));
        }
    }

    @Test
    void aPoisonOverFivePeriods_isOneEpisode() {
        var episode = aPoisonOverFivePeriodsThenAGoodStep();

        assertThat(episode.failedAfterPoison()).as("a persistent failure opens ONE episode: exactly one FAILED over five periods").isEqualTo(1);
        assertThat(episode.recoveredAfterPoison()).as("a recovery that failed is not a recovered episode: no RECOVERED while the poison is on").isZero();
        assertThat(episode.recoveredAfterRecovery()).as("a recovery that RAN is not a successful step: still no RECOVERED").isZero();
        assertThat(episode.failedAfterGoodStep()).as("the good step opens no new episode").isEqualTo(1);
        assertThat(episode.recoveredAfterGoodStep()).as("one good step closes the episode: exactly one RECOVERED").isEqualTo(1);
    }
}
