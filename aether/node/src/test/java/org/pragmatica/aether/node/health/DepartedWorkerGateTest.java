// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.health;

import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureCause;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureState;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ProcessIncarnation;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.node.health.DepartedWorkerGate.departedWorkerGate;


class DepartedWorkerGateTest {
    private static final NodeId NODE = new NodeId("node");

    @ParameterizedTest
    @EnumSource(value = DepartureCause.class, mode = EnumSource.Mode.EXCLUDE, names = "SELF_SHUTDOWN")
    void departedWorker_isGated_forEveryCauseButSelfShutdown(DepartureCause cause) {
        assertThat(workerGated(departure(DepartureState.DEPARTED, Option.some(cause)))).isTrue();
    }

    @Test
    void departedWorker_isGated_withoutCause() {
        assertThat(workerGated(departure(DepartureState.DEPARTED, Option.none()))).isTrue();
    }

    @Test
    void departedWorker_isNotGated_whenItEndsByItsOwnDrain() {
        assertThat(workerGated(departure(DepartureState.DEPARTED, Option.some(DepartureCause.SELF_SHUTDOWN)))).isFalse();
    }

    @Test
    void admittedOrUnrecordedWorker_isNotGated() {
        assertThat(workerGated(departure(DepartureState.ADMITTED, Option.none()))).isFalse();
        assertThat(workerGated(Option.none())).isFalse();
    }

    @ParameterizedTest
    @EnumSource(DepartureCause.class)
    void core_isNeverGated(DepartureCause cause) {
        assertThat(departedWorkerGate(_ -> departure(DepartureState.DEPARTED, Option.some(cause)), NODE::equals).test(NODE)).isFalse();
    }

    private static boolean workerGated(Option<NodeDepartureValue> departure) {
        return departedWorkerGate(_ -> departure, _ -> false).test(NODE);
    }

    private static Option<NodeDepartureValue> departure(DepartureState state, Option<DepartureCause> cause) {
        return Option.some(new NodeDepartureValue(state, 1L, new ProcessIncarnation(1L, 1L), cause, 1L));
    }
}
