// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T7 (#3413): capture-once at F3's pair `onSwimFaulty` :564 -> :569. A tenure replaced (deactivate, activate: e to e+1) between the guard and
/// the capture of the epoch must not leave a reap chain running in e+1 for a decision taken in e.
///
/// The real assertion of the pair whose tripwire (the base's two reads: the chain armed under e+1, 13 logged passes) was deleted when the
/// migration made `onSwimFaulty` capture the tenure once.
class CtmTenureCaptureOnceTest {
    private CtmTenureWorld world;

    @BeforeEach
    void setUp() {
        world = CtmTenureWorld.ctmTenureWorld();
        world.armAbandonedReap();
    }

    @AfterEach
    void tearDown() {
        world.close();
    }

    @Test
    void swimFaulty_acrossReactivation_noChainInTheNewTenure() {
        var passes = world.faultyAcrossReactivation();

        assertThat(passes).as("the decision ran on its captured epoch e: at most its own first pass is logged, and its first "
                             + "re-check finds holds(e) false and drops out; no chain runs under e+1")
                         .isLessThanOrEqualTo(1L);
    }
}
