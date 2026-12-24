// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// The suspicion timings: the hold outlasts the refutation of a verdict reached while its voter was cut off.
class TimingSuspicionTest {
    private static final long REPORT = Timing.DEFAULT.suspicionReport();
    private static final long FLOOR = Timing.suspicionHoldFloor(REPORT);

    @Test
    void defaultHold_meetsItsFloor() {
        assertThat(FLOOR).isEqualTo(10_000L);
        assertThat(Timing.DEFAULT.suspicionHold()).isGreaterThanOrEqualTo(FLOOR);
        assertThat(Timing.DEFAULT.suspicionExpiry()).isEqualTo(3_000L);
    }

    @Test
    void withSuspicion_atTheFloor_replacesBothTimings() {
        Timing.DEFAULT.withSuspicion(2 * REPORT,
                                     Timing.suspicionHoldFloor(2 * REPORT))
                      .onFailure(_ -> Assertions.fail())
                      .onSuccess(timing -> assertThat(timing.suspicionReport()).isEqualTo(2 * REPORT))
                      .onSuccess(timing -> assertThat(timing.suspicionHold()).isEqualTo(Timing.suspicionHoldFloor(2 * REPORT)));
    }

    @Test
    void withSuspicion_belowTheFloor_fails() {
        Timing.DEFAULT.withSuspicion(REPORT, FLOOR - 1)
                      .onSuccess(_ -> Assertions.fail())
                      .onFailure(cause -> assertThat(cause.message()).contains("at least " + FLOOR));
    }

    @Test
    void withSuspicion_nonPositiveInterval_fails() {
        Timing.DEFAULT.withSuspicion(0L, FLOOR)
                      .onSuccess(_ -> Assertions.fail())
                      .onFailure(cause -> assertThat(cause.message()).contains("must be positive"));
        Timing.DEFAULT.withSuspicion(-1L, FLOOR)
                      .onSuccess(_ -> Assertions.fail())
                      .onFailure(cause -> assertThat(cause.message()).contains("must be positive"));
    }
}
