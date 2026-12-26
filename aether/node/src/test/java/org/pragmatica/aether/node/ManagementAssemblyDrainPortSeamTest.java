// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.node.assembly.LedgerIssuerHarness;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/// C6a-0 assembly pin (#3467, A1 and A2; C6-W0 #3413): the DRAIN channel the management server takes from the quorum-loss unit.
/// The channel is a seam of its own (`DrainAssembly.drainPort`), pinned here on both halves. That the management server
/// holds this very port is pinned at runtime by [NodeDrainPortIdentityBootTest], which replaced the drain assembly-text pins. The one assembly-text pin that
/// remains (#3303, A3c) is on the management validator and flag in `ManagementAssembly`.
class ManagementAssemblyDrainPortSeamTest {
    private static final NodeId TARGET = NodeId.nodeId("node-target").unwrap();
    private static final long TOKEN = 7L;

    /// A1: a request goes through the FSM-aware sink, so the committed ledger AND the FSM both see it; a sink that only enqueued, or
    /// dropped the request, leaves the FSM member un-DEPARTING or the ledger empty. A request is the ledger's ACCEPT (#3413 P11a), and
    /// the FSM is told, on another thread, once the drain is commanded; this one is alone in the queue, so that is at its ACCEPT.
    @Test
    void request_goesThroughTheFsmAwareSink_ledgerAndFsmBothSeeIt() {
        var h = new LedgerIssuerHarness();

        h.labelled(TARGET, "core");
        h.admitted(TARGET, TOKEN);
        var answer = h.port().request(TARGET).await();

        assertThat(answer.isSuccess()).as("instrument check: the ACCEPT committed: %s", answer).isTrue();
        assertThat(LedgerIssuerHarness.queueTargets(h.ledger())).as("the committed ledger holds the command").containsExactly(TARGET);
        await().atMost(Duration.ofSeconds(5))
               .untilAsserted(() -> assertThat(h.fsm.memberStates()).as("the FSM saw DrainRequested").containsEntry(TARGET, "Departing"));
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
    /// the #962 inheritance rule. The app-plane reads are banned where the management server is BUILT (the
    /// `ManagementAssembly.managementServer` method), not source-wide: other assembly code legitimately reads the app
    /// plane's mode (the JWT signer source, #3800). Mutants: a second read of the mode turns the `doesNotContain` red; an
    /// app-plane read inside the management builder turns the scoped check red; a second call, or none, turns
    /// `containsOnlyOnce` red.
    @Test
    void managementServer_buildsTheValidatorAndTheFlagFromOneModeRead() {
        var code = NodeDepartureWiringTest.assemblyCode();
        var builder = managementBuilder(code);

        assertThat(code).containsOnlyOnce("SecurityValidator.managementValidator(");
        assertThat(builder).as("instrument check: the scoped text is the builder that calls the validator")
                           .contains("SecurityValidator.managementValidator(");
        assertThat(code).doesNotContain("managementSecurityEnabled");
        assertThat(code).doesNotContain("managementSecurityMode");
        assertThat(builder).doesNotContain(".securityEnabled()");
        assertThat(builder).doesNotContain(".securityMode()");
    }

    /// The body of `ManagementAssembly.managementServer(ManagementServerInputs)` in the whitespace-stripped assembly text,
    /// by brace matching that skips string literals (the log messages carry `{}`).
    static String managementBuilder(String code) {
        var marker = "staticManagementServermanagementServer(ManagementServerInputsin){";
        var start = code.indexOf(marker);

        assertThat(start).as("the management builder method must exist, or the scoped pin scans nothing").isGreaterThanOrEqualTo(0);
        assertThat(code.indexOf(marker, start + 1)).as("the management builder must be unique").isEqualTo(-1);

        var depth = 1;
        var inString = false;
        var i = start + marker.length();

        while (i < code.length() && depth > 0) {
            var c = code.charAt(i);

            if (inString) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
            } else if (c == '"') {
                inString = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
            }
            i++;
        }
        assertThat(depth).as("the management builder's braces must balance").isZero();

        return code.substring(start, i);
    }
}
