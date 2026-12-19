// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.node.assembly;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.DeadLife;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;

/// O-1219-R, C-RAB-R1 (2): the two inputs the core voter reconciler's remove-first step reads in production. The committed-dead
/// set comes only from the consensus-committed drain ledger (never from local suspicion), and the floor from the committed
/// cluster configuration's `coreMin`.
class CommittedDeadVotersWiringTest {
    private static final NodeId C = new NodeId("c");
    private static final NodeId D = new NodeId("d");

    @Test
    void committedDeadNodes_areTheTargetsOfTheCommittedLedgersDeadLives() {
        var ledger = DrainLedger.drainLedger(List.of(), List.of(), List.of(), List.of(DeadLife.deadLife(C, 4), DeadLife.deadLife(D, 1)));

        assertThat(TopologyAssembly.committedDeadNodes(Option.some(ledger))).containsExactlyInAnyOrder(C, D);
    }

    @Test
    void committedDeadNodes_withoutACommittedLedger_isEmpty() {
        assertThat(TopologyAssembly.committedDeadNodes(Option.none())).isEmpty();
    }

    @Test
    void voterFloor_isTheCommittedCoreMin_elseThree() {
        var config = ClusterConfigValue.bootstrapSeed("cluster", "1", List.of(), 5, 7, "local", 1L);

        assertThat(TopologyAssembly.voterFloor(Option.some(config))).isEqualTo(5);
        assertThat(TopologyAssembly.voterFloor(Option.none())).isEqualTo(TopologyAssembly.DEFAULT_VOTER_FLOOR).isEqualTo(3);
    }
}
