// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.freshAttempt;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.LEADER;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.ledgerOf;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.openBy;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;


/// #3413 P11a B3+B6: the topology manager's drains over the real writer. The request is the ledger's ACCEPT (origin MANAGER) and the clear is
/// its END CLEARED; a clear that does not commit is absorbed (FER, degrade forward: the entry stays and ends at its own next END), and this
/// class pins that absorbed behaviour, because a comment in `TopologyDrains#clear` never fails when violated.
class TopologyDrainsLedgerTest {
    private static final long TOKEN = 7L;

    @Test
    void request_thenClear_commitsTheAcceptAndTheEnd() {
        var h = new LedgerIssuerHarness();
        var topology = h.topologyDrains();

        h.admitted(A, TOKEN);
        var accepted = topology.request(A, freshAttempt()).await();

        assertThat(accepted.isSuccess()).as("the ACCEPT commits: %s", accepted).isTrue();
        assertThat(queueTargets(h.ledger())).as("the accepted entry is queued").containsExactly(A);
        topology.clear(A);
        assertThat(queueTargets(h.ledger())).as("END CLEARED removed the entry").isEmpty();
        assertThat(h.registry.isDrainRequested(A)).as("the registry mirror follows the ledger").isFalse();
    }

    /// The ACCEPT commits through the fixture's store; every later transaction (the END) fails at the apply seam.
    @Test
    void clear_whoseEndFailsToCommit_doesNotThrow_andLeavesTheLedgerAsItWas() {
        var h = new LedgerIssuerHarness();
        var failures = new AtomicInteger();
        var acceptCommitted = new AtomicBoolean();
        var writer = DrainLedgerWriter.drainLedgerWriter(h::ledger,
                                                         () -> Option.some(LEADER),
                                                         commands -> acceptCommitted.getAndSet(true)
                                                                     ? countedFailure(failures)
                                                                     : h.applier().apply(commands),
                                                         h.tokens,
                                                         h.registry);
        var topology = h.topologyDrainsOver(writer);

        h.admitted(A, TOKEN);
        assertThat(topology.request(A,
                                    freshAttempt()).await().isSuccess()).as("instrument: the ACCEPT committed")
                  .isTrue();
        assertThatCode(() -> topology.clear(A)).as("a failed END is absorbed").doesNotThrowAnyException();
        assertThat(failures.get()).as("instrument: the END reached the apply seam and failed there").isPositive();
        assertThat(writer.queuedTargets()).as("the committed ledger still names A").containsExactly(A);
    }

    /// G35 E1: the clear names the attempt it asked for; a clear of a target no attempt asked for ends nothing, whoever's entry is open.
    @Test
    void clear_ofATargetNoAttemptAskedFor_endsNothing() {
        var h = new LedgerIssuerHarness();
        var topology = h.topologyDrains();

        assertThat(h.commit(Option.none(), ledgerOf(openBy(A, TOKEN, false, Origin.MANAGER)))).as("instrument: the entry is committed").isTrue();
        topology.clear(A);

        assertThat(queueTargets(h.ledger())).as("an entry no attempt of this manager opened stays").containsExactly(A);
    }

    /// G35 E1 under G37: an attempt asks for an entry another issuer's attempt opened (not this manager's) and is refused; the refused attempt is
    /// no owner of that entry (G39 clause 3: a refused request records nothing), so its clear ends nothing.
    @Test
    void clear_ofALaterAttemptThatWasRefused_leavesTheEarlierAttemptsEntry() {
        var h = new LedgerIssuerHarness();
        var topology = h.topologyDrains();

        h.admitted(A, TOKEN);
        assertThat(h.commit(Option.none(), ledgerOf(openBy(A, TOKEN, false, Origin.MANAGER)))).as("instrument: the earlier attempt's entry is committed").isTrue();
        assertThat(topology.request(A,
                                    freshAttempt()).await().isFailure()).as("instrument: the later attempt is refused")
                  .isTrue();
        topology.clear(A);

        assertThat(queueTargets(h.ledger())).as("the refused attempt's clear left the earlier attempt's entry").containsExactly(A);
    }

    private static Promise<List<Object>> countedFailure(AtomicInteger attempts) {
        attempts.incrementAndGet();

        return Causes.cause("apply failed").promise();
    }
}
