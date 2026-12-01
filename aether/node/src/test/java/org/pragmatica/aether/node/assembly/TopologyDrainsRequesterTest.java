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
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;
import static org.assertj.core.api.Assertions.assertThat;

/// #2315 round 1, F3, restated on the ledger path (#3413 P11a B7): a drain entry is identified by the node life AND its origin (the operator,
/// or the topology manager), and the ledger holds ONE entry per target (G27/G28). The two issuers therefore never hold two entries of one
/// life: the second issuer's ACCEPT is refused as an open entry of another origin, and a withdrawal (the manager's END CLEARED) ends only an
/// entry of the manager's own origin. Run on the real `BootTokens`, where a node id keeps its token, so both issuers drain the SAME process.
class TopologyDrainsRequesterTest {
    private static final long TOKEN = 7L;

    private final LedgerIssuerHarness h = new LedgerIssuerHarness();
    private final TopologyDrains drains = h.topologyDrains();

    /// Red when: the operator's ACCEPT against the manager's open entry is answered as its own or transfers the entry.
    @Test
    void operatorDrain_requestedAfterTheManagersDrain_isRefused_andTheEntryStaysTheManagers() {
        h.admitted(A, TOKEN);
        assertThat(drains.request(A,
                                  freshAttempt()).await(BOUND).isSuccess()).as("instrument check: the manager's ACCEPT committed")
                  .isTrue();
        var operators = h.port().request(A).await();

        assertThat(operators.isFailure()).as("the entry is the manager's: %s", operators).isTrue();
        assertThat(h.ledger().unwrap().queue()).singleElement().satisfies(entry -> assertThat(entry.origin()).isEqualTo(Origin.MANAGER));
    }

    /// Red when: the manager's request, made while an operator's drain is pending, joins or replaces the operator's entry, so the manager's
    /// clear (grace-terminate, cancel, deactivate) ends a drain the operator has not withdrawn.
    @Test
    void operatorDrain_requestedBeforeTheManagersDrain_survivesTheManagersRequestAndClear() {
        h.admitted(A, TOKEN);
        assertThat(h.port().request(A).await(BOUND).isSuccess()).as("instrument check: the operator's ACCEPT committed")
                  .isTrue();
        var managers = drains.request(A, freshAttempt()).await(BOUND);
        drains.clear(A);

        assertThat(managers.isFailure()).as("the entry is the operator's: %s", managers).isTrue();
        assertThat(queueTargets(h.ledger())).as("the manager's clear ended the operator's drain").containsExactly(A);
        assertThat(h.ledger().unwrap().queue().getFirst().origin()).isEqualTo(Origin.OPERATOR);
    }

    /// Red when: the operator's refused ACCEPT touches the manager's entry (the registry mirror or the ledger), or the manager's own clear no
    /// longer ends it.
    @Test
    void managersDrain_survivesTheOperatorsRefusedRequest_andItsOwnClearEndsIt() {
        h.admitted(A, TOKEN);
        assertThat(drains.request(A, freshAttempt()).await(BOUND).isSuccess()).isTrue();
        var before = h.ledger().unwrap();

        h.port().request(A).await();

        assertThat(h.ledger().unwrap()).as("the operator's refused ACCEPT left the ledger as it was").isEqualTo(before);
        assertThat(h.registry.isDrainRequested(A)).as("the registry mirror still names the manager's drain").isTrue();

        drains.clear(A);

        assertThat(queueTargets(h.ledger())).as("control: the manager's own clear ends it").isEmpty();
        assertThat(h.registry.isDrainRequested(A)).isFalse();
    }
}
