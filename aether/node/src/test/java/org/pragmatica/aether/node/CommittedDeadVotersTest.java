// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.node;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.node.assembly.TopologyAssembly;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.DeadLife;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;

/// O-1219-R, C-RAB-R1 (2) and am3: the two inputs the core voter reconciler's remove-first step reads in production. The committed-dead
/// set comes only from the consensus-committed drain ledger's `deadLives` (never from local suspicion), and the floor is 3.
class CommittedDeadVotersTest {
    private static final NodeId C = new NodeId("c");
    private static final NodeId D = new NodeId("d");

    @Test
    void deadTargets_areTheTargetsOfTheCommittedLedgersDeadLives() {
        var ledger = DrainLedger.drainLedger(List.of(), List.of(), List.of(), List.of(DeadLife.deadLife(C, 4), DeadLife.deadLife(D, 1)));

        assertThat(CommittedDeadVoters.deadTargets(Option.some(ledger))).containsExactlyInAnyOrder(C, D);
    }

    @Test
    void deadTargets_withoutACommittedLedger_isEmpty() {
        assertThat(CommittedDeadVoters.deadTargets(Option.none())).isEmpty();
    }

    @Test
    void voterFloor_isThree_notTheCommittedCoreMin() {
        assertThat(TopologyAssembly.DEFAULT_VOTER_FLOOR).isEqualTo(3);
    }
}
