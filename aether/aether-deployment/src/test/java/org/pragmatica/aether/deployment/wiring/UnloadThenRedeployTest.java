// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import org.pragmatica.aether.deployment.node.machine.LocalStep;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.wiring.WiringFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;


/// The node side of an undeploy overtaken by a redeploy: the unload is still running when the ACTIVE goal commits. The node finishes the
/// unload and then follows the newer goal, so the slice is loaded again without any further write of the leader.
class UnloadThenRedeployTest {
    @Test
    void activeGoalDuringARunningUnload_theSliceIsLoadedAgain() {
        try (var rig = new NodeRig()) {
            rig.permit(ORDERS).goal(ORDERS, SliceGoal.ACTIVE).enter();
            rig.awaitState(ORDERS, SliceObservedState.ACTIVE);
            rig.localOps.held.add(LocalStep.UNLOAD);
            rig.goal(ORDERS, SliceGoal.UNLOADED);
            rig.awaitThat(() -> rig.localOps.count(LocalStep.UNLOAD) == 1);
            assertThat(rig.stateOf(ORDERS)).as("control: unloading")
                      .isEqualTo(Option.some(SliceObservedState.UNLOADING));
            rig.goal(ORDERS, SliceGoal.ACTIVE).settle();
            rig.localOps.release(LocalStep.UNLOAD);
            rig.awaitState(ORDERS, SliceObservedState.ACTIVE);
            rig.settle();
            assertThat(rig.stateOf(ORDERS)).as("stays active").isEqualTo(Option.some(SliceObservedState.ACTIVE));
            assertThat(rig.localOps.count(LocalStep.LOAD)).as("loaded again after the unload").isEqualTo(2L);
        }
    }
}
