// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.Map;
import java.util.Set;

import org.pragmatica.aether.metrics.NodeReportedState;
import org.pragmatica.aether.metrics.NodeReportedStateHolder;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// `AetherNode.readyView` is the READY set as the cluster FSM reads it (#3870): `none` until the readiness view has observed anything (no
/// peer entry, local holder not READY), `some(ready)` from the first observation on, `some(empty)` when something reported and nobody is
/// READY. An unwired view is not an empty one: only `some(empty)` is an empty audience.
class ReadyViewTest {
    private static final NodeId SELF = new NodeId("self");
    private static final NodeId PEER = new NodeId("peer");

    @Test
    void nothingObserved_isNone_notEmpty() {
        assertThat(AetherNode.readyView(Map.of(), holder(NodeReportedState.SYNCING), SELF)).isEqualTo(Option.none());
    }

    @Test
    void aPeerThatReportedNotReady_isAnObservedEmptyView() {
        assertThat(AetherNode.readyView(Map.of(PEER, NodeReportedState.SYNCING), holder(NodeReportedState.SYNCING), SELF)).isEqualTo(Option.some(Set.of()));
    }

    @Test
    void aReadyPeer_isListed() {
        assertThat(AetherNode.readyView(Map.of(PEER, NodeReportedState.READY), holder(NodeReportedState.SYNCING), SELF)).isEqualTo(Option.some(Set.of(PEER)));
    }

    @Test
    void selfReadyWithNoPeerEntry_isObserved_andListsSelf() {
        assertThat(AetherNode.readyView(Map.of(), holder(NodeReportedState.READY), SELF)).isEqualTo(Option.some(Set.of(SELF)));
    }

    @Test
    void selfDrainingWithNoPeerEntry_isNone() {
        assertThat(AetherNode.readyView(Map.of(), holder(NodeReportedState.DRAINING), SELF)).isEqualTo(Option.none());
    }

    private static NodeReportedStateHolder holder(NodeReportedState state) {
        return new NodeReportedStateHolder() {
            @Override
            public NodeReportedState current() {
                return state;
            }

            @Override
            @Contract
            public void onSubsystemsReady() {}

            @Override
            @Contract
            public void onDrainStarted() {}

            @Override
            @Contract
            public void onPushSettled() {}
        };
    }
}
