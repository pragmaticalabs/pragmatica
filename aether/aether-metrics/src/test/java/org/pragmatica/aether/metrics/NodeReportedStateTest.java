// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


class NodeReportedStateTest {
    /// SETTLED is a wire value of its own, and a draining one. Mutation: map "SETTLED" to SYNCING in `fromWire`.
    @Test
    void settledParsesAndIsDraining() {
        assertThat(NodeReportedState.fromWire("SETTLED")).isEqualTo(NodeReportedState.SETTLED);
        assertThat(NodeReportedState.SETTLED.name()).isEqualTo("SETTLED");
        assertThat(NodeReportedState.SETTLED.isDraining()).isTrue();
        assertThat(NodeReportedState.DRAINING.isDraining()).isTrue();
    }

    @Test
    void nonDrainingStates_areNotDraining() {
        assertThat(NodeReportedState.READY.isDraining()).isFalse();
        assertThat(NodeReportedState.SYNCING.isDraining()).isFalse();
    }

    /// The draining wire names are exactly `DRAINING` and `SETTLED`, and the enum has exactly four states. The cli cannot reach
    /// this enum, so `ClusterDrainCommandSettledTest` pins the same literal set against `ClusterDrainCommand.isDrainingState`.
    /// Mutation: make `isDraining()` false for SETTLED, or add a state without updating both tests.
    @Test
    void drainingSet_matchesTheLiteralSetThatTheCliPins() {
        assertThat(Arrays.stream(NodeReportedState.values()).map(Enum::name).toList())
            .containsExactly("SYNCING", "READY", "DRAINING", "SETTLED");
        assertThat(Arrays.stream(NodeReportedState.values()).filter(NodeReportedState::isDraining).map(Enum::name).toList())
            .isEqualTo(List.of("DRAINING", "SETTLED"));
    }
}
