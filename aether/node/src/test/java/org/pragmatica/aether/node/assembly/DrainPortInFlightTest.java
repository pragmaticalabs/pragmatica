// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.node.assembly;

import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;

/// #3413 P11a B7: the ledger-backed [org.pragmatica.aether.api.routes.NodeLifecycleRoutes.DrainPort]'s read of an ACCEPT that is in flight
/// and not yet committed. The route's replacement admission joins a drain another caller has in flight only when `pending` names the
/// target (`NodeLifecycleRoutes#admitUnlessPending`), and the port's contract is that `pending` reads "the targets with a request in flight
/// or in the leader's registry". The ledger-backed port's `pending` is the committed queue alone (`DrainAssembly#drainPort`).
///
/// The read is taken inside the writer's read-to-commit window ([LedgerIssuerHarness#beforeNextLedgerCommit]), where the ACCEPT is in flight.
class DrainPortInFlightTest {
    @Test
    void pending_namesATargetWhoseAcceptIsInFlight_notYetCommitted() {
        var h = new LedgerIssuerHarness();
        var inWindow = new AtomicReference<Set<NodeId>>();
        var inFlightInWindow = new AtomicReference<Option<Promise<Unit>>>();
        var port = h.port();

        h.admitted(A, 7L);
        h.beforeNextLedgerCommit(() -> record(port, inWindow, inFlightInWindow));

        port.request(A).await();

        assertThat(inFlightInWindow.get()).as("control: the port's own in-flight read sees the request").isNotNull();
        assertThat(inFlightInWindow.get().isPresent()).as("control: in flight inside the window").isTrue();
        assertThat(inWindow.get()).as("pending names the target whose ACCEPT is in flight").contains(A);
    }

    private static void record(org.pragmatica.aether.api.routes.NodeLifecycleRoutes.DrainPort port,
                               AtomicReference<Set<NodeId>> pending,
                               AtomicReference<Option<Promise<Unit>>> inFlight) {
        pending.set(port.pending());
        inFlight.set(port.inFlight(A));
    }
}
