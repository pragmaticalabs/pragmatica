// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.forge;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The reservation holds its block: a block a reservation holds is never offered again, and is offered again once released. A
/// reservation that probed and closed (the pick-then-close this class replaces) would offer a held block to the next caller.
/// Each test pins the base it reserved by making it the ONLY candidate of the second reservation, so the verdict does not depend
/// on which candidate the random scan started from. The scan is 31700-31900 by 10 (a block spans 102 ports), registered in
/// TEST_PORT_ALLOCATION.md.
class ForgeTestPortsTest {
    private static final ForgeTestPorts.Range SCAN = new ForgeTestPorts.Range(31700, 31900, 10, 1, 10, 20);

    private static ForgeTestPorts.Range only(int base) {
        return new ForgeTestPorts.Range(base, base, 10, 1, 10, 20);
    }

    @Test
    void reserve_holdsTheBlock_soTheSameBaseIsNotOfferedAgain() {
        try (var held = ForgeTestPorts.reserve(SCAN, Set.of())) {
            assertThatThrownBy(() -> ForgeTestPorts.reserve(only(held.base()), Set.of()))
                .as("the held block is not free to a second reservation, and the scan names its range")
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining(Integer.toString(held.base()));
        }
    }

    @Test
    void close_releasesTheBlock_andIsIdempotent() {
        var reservation = ForgeTestPorts.reserve(SCAN, Set.of());
        var base = reservation.base();

        reservation.close();
        reservation.close();

        try (var again = ForgeTestPorts.reserve(only(base), Set.of())) {
            assertThat(again.base()).as("a released block is offered again").isEqualTo(base);
        }
    }

    @Test
    void handOver_releasesTheBlockBeforeTheStartRuns_andReturnsWhatTheStartReturns() {
        var reservation = ForgeTestPorts.reserve(SCAN, Set.of());
        var base = reservation.base();
        var offeredAtStart = new AtomicReference<Integer>();

        var result = reservation.handOver(() -> startThatReserves(base, offeredAtStart));

        assertThat(result).isEqualTo("started");
        assertThat(offeredAtStart.get()).as("the block is free at the moment the start runs").isEqualTo(base);
    }

    private static String startThatReserves(int base, AtomicReference<Integer> offered) {
        try (var again = ForgeTestPorts.reserve(only(base), Set.of())) {
            offered.set(again.base());
        }

        return "started";
    }

    @Test
    void reserve_skipsExcludedBases_andFailsNamingTheRangeWhenNoneIsLeft() {
        var excluded = new HashSet<Integer>();

        for (int base = 31700; base <= 31900; base += 10) {
            excluded.add(base);
        }

        assertThatThrownBy(() -> ForgeTestPorts.reserve(SCAN, excluded)).isInstanceOf(AssertionError.class)
                                                                         .hasMessageContaining("31700")
                                                                         .hasMessageContaining("31900");

        excluded.remove(31800);

        try (var only = ForgeTestPorts.reserve(SCAN, excluded)) {
            assertThat(only.base()).isEqualTo(31800);
        }
    }
}
