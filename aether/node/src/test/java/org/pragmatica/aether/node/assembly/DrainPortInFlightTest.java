// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;

/// #3413 P11a B7: the ledger-backed [org.pragmatica.aether.api.routes.NodeLifecycleRoutes.DrainPort]'s read of an ACCEPT that is in flight
/// and not yet committed. The route's replacement admission joins a drain another caller has in flight only when `pending` names the
/// target (`NodeLifecycleRoutes#admitUnlessPending`), and the port's contract is that `pending` reads "the targets with a request in flight
/// or in the leader's registry". The ledger-backed port's `pending` is the committed queue alone (`DrainAssembly#drainPort`).
///
/// The read is taken inside the writer's read-to-commit window ([LedgerIssuerHarness#beforeNextLedgerCommit]), where the ACCEPT is in flight.
/// `inFlight` of the ledger-backed port answers nothing at all (`DrainSink#acknowledging`), so the route's join of an ACCEPT in flight has
/// no source in production: the first caller's request and a repeat are two ACCEPTs, the second refused as a duplicate once the first commits.
/// The real assertion is disabled beside a tripwire that pins today's answer: the CTO decides whether `pending` or `inFlight` closes it.
class DrainPortInFlightTest {
    @Test
    @Disabled("#3413 P11a B7 GAP: DrainAssembly#drainPort pending is the committed queue; enable with pending (or inFlight) naming an ACCEPT in flight")
    void pending_namesATargetWhoseAcceptIsInFlight_notYetCommitted() {
        var h = new LedgerIssuerHarness();
        var window = inTheWindow(h);

        assertThat(window.get()).as("control: the window ran").isNotNull();
        assertThat(window.get()).as("pending names the target whose ACCEPT is in flight").contains(A);
    }

    @Test
    void tripwire_pendingIsTheCommittedQueueAlone_soAnAcceptInFlightIsNotNamed() {
        var h = new LedgerIssuerHarness();
        var window = inTheWindow(h);

        assertThat(window.get()).as("control: the window ran").isNotNull();
        assertThat(h.ledger().map(DrainLedger::queue).or(List.of())).as("control: nothing is committed yet, after the request it is").hasSize(1);
        assertThat(window.get()).as("pending does not name the in-flight ACCEPT: enable the test above when it does").doesNotContain(A);
    }

    private static AtomicReference<Set<NodeId>> inTheWindow(LedgerIssuerHarness h) {
        var inWindow = new AtomicReference<Set<NodeId>>();
        var port = h.port();

        h.admitted(A, 7L);
        h.beforeNextLedgerCommit(() -> inWindow.set(port.pending()));
        port.request(A).await();

        return inWindow;
    }
}
