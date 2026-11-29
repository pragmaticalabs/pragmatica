// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.Test;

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
        var accepted = topology.request(A).await();

        assertThat(accepted.isSuccess()).as("the ACCEPT commits: %s", accepted).isTrue();
        assertThat(queueTargets(h.ledger())).as("the accepted entry is queued").containsExactly(A);
        topology.clear(A);
        assertThat(queueTargets(h.ledger())).as("END CLEARED removed the entry").isEmpty();
        assertThat(h.registry.isDrainRequested(A)).as("the registry mirror follows the ledger").isFalse();
    }

    @Test
    void clear_whoseEndFailsToCommit_doesNotThrow_andLeavesTheLedgerAsItWas() {
        var h = new LedgerIssuerHarness();
        var committed = ledgerOf(openBy(A, TOKEN, false, Origin.MANAGER));
        var attempts = new AtomicInteger();
        var writer = DrainLedgerWriter.drainLedgerWriter(() -> Option.some(committed),
                                                         () -> Option.some(LEADER),
                                                         commands -> countedFailure(attempts),
                                                         BootTokens.bootTokens(99L),
                                                         DrainCommandRegistry.drainCommandRegistry());
        var topology = TopologyDrains.topologyDrains(writer, MirrorWriters.emptyRoster());

        assertThatCode(() -> topology.clear(A)).as("a failed END is absorbed").doesNotThrowAnyException();
        assertThat(attempts.get()).as("instrument: the END reached the apply seam and failed there").isPositive();
        assertThat(writer.queuedTargets()).as("the committed ledger still names A").containsExactly(A);
    }

    private static Promise<List<Object>> countedFailure(AtomicInteger attempts) {
        attempts.incrementAndGet();

        return Causes.cause("apply failed").promise();
    }
}
