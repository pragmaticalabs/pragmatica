// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.drain.Origin;

import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.BOUND;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.freshAttempt;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.B;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;
import static org.assertj.core.api.Assertions.assertThat;

/// #2315, failure input (c) at the topology manager's boundary, restated on the ledger path (#3413 P11a B7): the manager's grace-terminate
/// or withdrawal clears with a node id, and by then the entry may be an operator's. The clear is the ledger's END CLEARED, so a withdrawal
/// ends only an entry of the manager's origin (G27) and the committed ledger, not a held id, decides what a clear touches.
class TopologyDrainsTest {
    private static final long TOKEN = 7L;

    private final LedgerIssuerHarness h = new LedgerIssuerHarness();
    private final TopologyDrains drains = h.topologyDrains();

    @Test
    void clear_endsTheDrainTheManagerSet_andLeavesTheNodeFreeToBeDrainedAgain() {
        h.admitted(A, TOKEN);
        assertThat(drains.request(A,
                                  freshAttempt()).await(BOUND).isSuccess()).as("instrument check: the ACCEPT committed")
                  .isTrue();
        drains.clear(A);

        assertThat(queueTargets(h.ledger())).as("the committed ledger no longer names the node").isEmpty();
        assertThat(h.registry.isDrainRequested(A)).as("the registry mirror follows the ledger").isFalse();
        assertThat(drains.request(A,
                                  freshAttempt()).await(BOUND).isSuccess()).as("nothing of the ended drain is held: a fresh ACCEPT commits")
                  .isTrue();
        assertThat(queueTargets(h.ledger())).containsExactly(A);
    }

    @Test
    void clear_afterAnOperatorsNewerDrainOfTheNode_leavesTheNewerEntry() {
        h.admitted(A, TOKEN);
        assertThat(drains.request(A, freshAttempt()).await(BOUND).isSuccess()).isTrue();
        drains.clear(A);
        assertThat(h.port().request(A).await().isSuccess()).as("instrument check: the operator's ACCEPT committed").isTrue();

        drains.clear(A);

        assertThat(queueTargets(h.ledger())).as("the manager's withdrawal does not end the operator's entry").containsExactly(A);
        assertThat(h.ledger().unwrap().queue().getFirst().origin()).isEqualTo(Origin.OPERATOR);
        assertThat(h.registry.isDrainRequested(A)).as("the registry mirror still names the operator's drain").isTrue();
    }

    @Test
    void clear_ofANodeTheManagerNeverDrained_clearsNothing() {
        h.admitted(A, TOKEN);
        h.admitted(B, TOKEN + 1);
        assertThat(h.port().request(B).await().isSuccess()).isTrue();

        drains.clear(A);
        drains.clear(B);

        assertThat(queueTargets(h.ledger())).as("an operator's drain is not the manager's to end").containsExactly(B);
        assertThat(h.registry.isDrainRequested(B)).isTrue();
    }
}
