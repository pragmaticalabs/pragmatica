// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T7 (#3413): capture-once at F3's pair `onSwimFaulty` :564 -> :569. A tenure replaced (deactivate, activate: e to e+1) between the guard and
/// the capture of the epoch must not leave a reap chain running in e+1 for a decision taken in e.
///
/// A tripwire pair: [#swimFaulty_acrossReactivation_todayTheChainRunsInTheNewTenure] asserts the behaviour at the base (the pin's two reads: the
/// chain is armed under e+1, the first pass plus the 12 re-checks, 13 logged passes); the disabled one is the real assertion. Lane 1
/// part B enables the real one and deletes the tripwire when the migration makes the decision capture once.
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
    void swimFaulty_acrossReactivation_todayTheChainRunsInTheNewTenure() {
        var passes = world.faultyAcrossReactivation();

        assertThat(passes).as("TRIPWIRE for #3413 lane 1: the base captures the epoch AFTER the guard, so a tenure replaced in between "
                             + "arms the chain under e+1: 1 + REAP_LIVENESS_RECHECKS logged passes. When the migration makes "
                             + "onSwimFaulty capture once, this goes red: enable swimFaulty_acrossReactivation_noChainInTheNewTenure "
                             + "and delete this test")
                         .isEqualTo(1L + ClusterTopologyManagerRecord.REAP_LIVENESS_RECHECKS);
    }

    @Disabled("enable in lane 1 part B: CTMR migration")
    @Test
    void swimFaulty_acrossReactivation_noChainInTheNewTenure() {
        var passes = world.faultyAcrossReactivation();

        assertThat(passes).as("the decision ran on its captured epoch e: at most its own first pass is logged, and its first "
                             + "re-check finds holds(e) false and drops out; no chain runs under e+1")
                         .isLessThanOrEqualTo(1L);
    }
}
