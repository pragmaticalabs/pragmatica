// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.Set;

import org.pragmatica.aether.deployment.membership.fsm.MembershipTransitionRecord;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Budget;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Floor;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.TargetRole;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.freshAttempt;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;
import static org.assertj.core.api.Assertions.assertThat;


/// #3413 G41.1 (reds first): a terminal fact ends a LIFE of a node, (NodeId, incarnation), not a node id. A drain entry is opened against the
/// life the membership view held at its ACCEPT; the DEAD edge of life L ends only an entry of life L or earlier, and an ACCEPT is refused
/// `TargetGone` only for a life at or below the latest terminal fact recorded for the node. Driven in production order: the production DEAD-edge hook
/// ([DrainAssembly#clearOperatorDrainOnDeath]) over the real writer, the real store and the real membership view of [LedgerIssuerHarness].
class DrainLifeScopedFactsRedsTest {
    private static final long TOKEN = 7L;

    private final LedgerIssuerHarness h = new LedgerIssuerHarness();

    private Result<Unit> accept(Origin origin) {
        return h.writer()
                .accept(A,
                        origin,
                        freshAttempt(),
                        h.writer().lifeOf(A),
                        TargetRole.WORKER,
                        () -> Budget.budget(Set.of(A),
                                            Set.of(A)),
                        Floor::none)
                .await();
    }

    private void edge(String from, String to, long incarnation) {
        DrainAssembly.clearOperatorDrainOnDeath(h.writer(),
                                                new MembershipTransitionRecord(A,
                                                                               from,
                                                                               to,
                                                                               "test",
                                                                               incarnation,
                                                                               "core",
                                                                               0L));
    }

    /// The membership view reaches `incarnation` for A, then the operator's drain of that life is accepted.
    private void drainedAtLife(long incarnation) {
        h.admitted(A, TOKEN);
        h.fsm.onSwimHealthy(A, incarnation);
        assertThat(h.fsm.memberIncarnations().get(A)).as("instrument: the view holds the life").isEqualTo(incarnation);
        assertThat(accept(Origin.OPERATOR).isSuccess()).as("instrument: the ACCEPT committed").isTrue();
        assertThat(queueTargets(h.ledger())).as("instrument: the entry is open").containsExactly(A);
    }

    private static String refusalName(Result<Unit> result) {
        return result.fold(cause -> cause.getClass()
                                         .getSimpleName(),
                           _ -> "accepted");
    }

    /// (i) Red when: the DEAD edge of life 1 arrives late, after life 2 holds an open entry: the entry of life 2 is not that life's and stays
    /// (at 52a06d89ac the edge carries no life to the ledger step and ends it).
    @Test
    void i_lateDeadEdgeOfLife1_keepsTheEntryOfLife2() {
        drainedAtLife(2L);
        edge("Departing", "Dead", 1L);
        assertThat(queueTargets(h.ledger())).as("i: an entry of life 2 is not ended by the DEAD of life 1")
                  .containsExactly(A);
        assertThat(h.registry.isDrainRequested(A)).as("i: the mirror still holds the entry of life 2").isTrue();
    }

    /// Control for (i): the DEAD edge of the entry's own life ends it.
    @Test
    void iControl_deadEdgeOfTheEntrysOwnLife_endsIt() {
        drainedAtLife(2L);
        edge("Departing", "Dead", 2L);
        assertThat(queueTargets(h.ledger())).isEmpty();
    }

    /// (ii) DEAD of life 2, then an ACCEPT for life 2: refused TargetGone (green at 52a06d89ac too: the instrument that the fact is recorded).
    @Test
    void ii_acceptOfTheEndedLife_isRefusedTargetGone() {
        drainedAtLife(2L);
        edge("Departing", "Dead", 2L);
        assertThat(refusalName(accept(Origin.OPERATOR))).isEqualTo("TargetGone");
    }

    /// (ii) Red when: DEAD of life 2, the node is re-admitted as life 3, then an ACCEPT for life 3: admitted, as if no terminal fact existed
    /// (at 52a06d89ac only the edge out of DEAD lifts the fact, and the life is not what judges the ACCEPT).
    @Test
    void ii_acceptOfALaterLife_isAdmittedWithoutAnyEdgeOutOfDead() {
        drainedAtLife(2L);
        edge("Departing", "Dead", 2L);
        h.fsm.onSwimHealthy(A, 3L);
        assertThat(refusalName(accept(Origin.OPERATOR))).as("ii: life 3 is judged as if no terminal fact existed")
                  .isEqualTo("accepted");
    }
}
