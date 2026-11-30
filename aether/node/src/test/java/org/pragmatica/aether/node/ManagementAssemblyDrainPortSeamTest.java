// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.node.assembly.LedgerIssuerHarness;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;

/// C6a-0 assembly pin (#3467, A1 and A2; C6-W0 #3413): the DRAIN channel the management server takes from the quorum-loss unit.
/// The channel is a seam of its own (`DrainAssembly.drainPort`), pinned here on both halves. That the management server
/// holds this very port is pinned at runtime by [NodeDrainPortIdentityBootTest], which replaced the drain assembly-text pins. The one assembly-text pin that
/// remains (#3303, A3c) is on the management validator and flag in `ManagementAssembly`.
class ManagementAssemblyDrainPortSeamTest {
    private static final NodeId TARGET = NodeId.nodeId("node-target").unwrap();
    private static final long TOKEN = 7L;

    /// A1: a request goes through the FSM-aware sink, so the committed ledger AND the FSM both see it; a sink that only enqueued, or
    /// dropped the request, leaves the FSM member un-DEPARTING or the ledger empty. A request is the ledger's ACCEPT (#3413 P11a), and
    /// the FSM is told only once it is committed.
    @Test
    void request_goesThroughTheFsmAwareSink_ledgerAndFsmBothSeeIt() {
        var h = new LedgerIssuerHarness();

        h.labelled(TARGET, "core");
        h.admitted(TARGET, TOKEN);
        var answer = h.port().request(TARGET).await();

        assertThat(answer.isSuccess()).as("instrument check: the ACCEPT committed: %s", answer).isTrue();
        assertThat(LedgerIssuerHarness.queueTargets(h.ledger())).as("the committed ledger holds the command").containsExactly(TARGET);
        assertThat(h.fsm.memberStates()).as("the FSM saw DrainRequested").containsEntry(TARGET, "Departing");
    }

    /// A2: the pending read is the committed ledger's open entries, read live (an entry committed after the port was built shows).
    @Test
    void pending_isTheCommittedLedgersOpenEntries_readLive() {
        var h = new LedgerIssuerHarness();
        var port = h.port();

        assertThat(port.pending()).isEmpty();

        h.commit(Option.none(), LedgerIssuerHarness.ledgerOf(LedgerIssuerHarness.open(TARGET, TOKEN, false)));

        assertThat(port.pending()).containsExactly(TARGET);
    }

    /// #3303 (A3c): the assembly builds the management validator and the enabled flag from ONE call, so one read of the
    /// configured mode feeds both. A second mode read (a `managementSecurityEnabled()` call, or the mode itself) can
    /// disagree with the validator; deriving the flag from the app plane (`securityEnabled()`, `securityMode()`) breaks
    /// the #962 inheritance rule. Mutants: a second read of the mode turns the `doesNotContain` red; a second call, or
    /// none, turns `containsOnlyOnce` red.
    @Test
    void managementServer_buildsTheValidatorAndTheFlagFromOneModeRead() {
        var code = NodeDepartureWiringTest.assemblyCode();

        assertThat(code).containsOnlyOnce("SecurityValidator.managementValidator(");
        assertThat(code).doesNotContain("managementSecurityEnabled");
        assertThat(code).doesNotContain("managementSecurityMode");
        assertThat(code).doesNotContain(".securityEnabled()");
        assertThat(code).doesNotContain(".securityMode()");
    }
}
