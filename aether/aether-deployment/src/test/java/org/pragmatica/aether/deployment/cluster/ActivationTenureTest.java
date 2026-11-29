// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import org.pragmatica.aether.deployment.cluster.ActivationTenure.TenureCell;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T1 (#3413): the tenure is one value, written once per `begin` and once per `end`, and no write republishes an earlier epoch. The cell is AT's
/// own write seam, so a recording cell sees every write AT makes; pure, no thread timing.
class ActivationTenureTest {
    private final RecordingCell cell = new RecordingCell();
    private final ActivationTenure tenure = new ActivationTenure(cell);

    @Test
    void writes_beginEndBeginBeginEndBegin_areExactlyOneWritePerChange() {
        tenure.begin();
        tenure.end();
        tenure.begin();
        tenure.begin();
        tenure.end();
        tenure.begin();

        assertThat(cell.writes).as("the second begin writes nothing; every write is 0 or greater than every earlier write")
                               .containsExactly(1L, 0L, 2L, 0L, 3L);
    }

    @Test
    void begin_whileInForce_isANoOpReturningZero() {
        var first = tenure.begin();

        assertThat(tenure.begin()).isZero();
        assertThat(tenure.current()).isEqualTo(first);
    }

    @Test
    void end_withoutATenure_isANoOp() {
        assertThat(tenure.end()).isFalse();
        assertThat(cell.writes).isEmpty();
    }

    @Test
    void end_endsTheTenureOnce() {
        tenure.begin();

        assertThat(tenure.end()).isTrue();
        assertThat(tenure.end()).isFalse();
        assertThat(tenure.current()).isZero();
    }

    @Test
    void current_beforeAnyBegin_isZero() {
        assertThat(tenure.current()).isZero();
    }

    @Test
    void holds_isTrueOnlyForTheEpochInForce() {
        var first = tenure.begin();

        assertThat(tenure.holds(first)).isTrue();

        tenure.end();

        assertThat(tenure.holds(first)).as("an ended tenure").isFalse();

        var second = tenure.begin();

        assertThat(tenure.holds(first)).as("a stale holder never matches a later tenure").isFalse();
        assertThat(tenure.holds(second)).isTrue();
    }

    @Test
    void holds_zero_neverHolds() {
        assertThat(tenure.holds(0)).as("a capture taken while inactive").isFalse();

        tenure.begin();
        tenure.end();

        assertThat(tenure.holds(0)).isFalse();
    }

    @Test
    void activationTenure_production_startsAtZeroAndPublishesEpochs() {
        var production = ActivationTenure.activationTenure();

        assertThat(production.current()).isZero();

        var first = production.begin();
        production.end();

        assertThat(first).isPositive();
        assertThat(production.begin()).isGreaterThan(first);
    }

    /// The test fixture: records every write AT makes to its cell.
    private static final class RecordingCell implements TenureCell {
        private final List<Long> writes = new ArrayList<>();
        private long value;

        @Override
        public long get() {
            return value;
        }

        @Override
        public void set(long next) {
            writes.add(next);
            value = next;
        }
    }
}
