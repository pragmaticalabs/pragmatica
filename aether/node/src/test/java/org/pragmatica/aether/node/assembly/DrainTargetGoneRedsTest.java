// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.Set;

import org.pragmatica.aether.deployment.membership.fsm.MembershipTransitionRecord;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Budget;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Floor;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.TargetRole;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.EndCause;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.freshAttempt;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;
import static org.assertj.core.api.Assertions.assertThat;


/// #3413 G41 (reds first): every open drain entry has an ender. The ender of a target's entry, whatever its origin and started state, is the
/// target's terminal fact (DEAD edge); no entry opens for a target past one (ACCEPT refused `TargetGone`); a later edge out of DEAD (the same
/// process back) lifts that. Driven in production order: the production DEAD-edge hook ([DrainAssembly#clearOperatorDrainOnDeath]) over the
/// real writer and the real store of [LedgerIssuerHarness]. Each red names its input; each control differs only by it and is green at the head.
class DrainTargetGoneRedsTest {
    private static final long TOKEN = 7L;

    private final LedgerIssuerHarness h = new LedgerIssuerHarness();

    private Result<Unit> accept(Origin origin, AcceptId attempt) {
        return h.writer()
                .accept(A,
                        origin,
                        attempt,
                        h.writer().lifeOf(A),
                        TargetRole.WORKER,
                        () -> Budget.budget(Set.of(A),
                                            Set.of(A)),
                        Floor::none)
                .await();
    }

    private void edge(String from, String to) {
        DrainAssembly.clearOperatorDrainOnDeath(h.writer(),
                                                new MembershipTransitionRecord(A, from, to, "test", 1L, "core", 0L));
    }

    private void admittedAndDrained(Origin origin) {
        h.admitted(A, TOKEN);
        assertThat(accept(origin, freshAttempt()).isSuccess()).as("instrument: the ACCEPT committed").isTrue();
        assertThat(queueTargets(h.ledger())).as("instrument: the entry is open").containsExactly(A);
    }

    private static String refusalName(Result<Unit> result) {
        return result.fold(cause -> cause.getClass()
                                         .getSimpleName(),
                           _ -> "accepted");
    }

    /// (i) Red when: an operator drain of X is open and X reaches DEAD: nothing ends the entry (DrainLedgerWriter clearEndedLife is a mirror clear).
    @Test
    void i_operatorEntry_endsAtTheTargetsDeadEdge() {
        admittedAndDrained(Origin.OPERATOR);
        edge("Departing", "Dead");
        assertThat(queueTargets(h.ledger())).as("i: the DEAD edge must END the operator entry").isEmpty();
    }

    /// Control: the same entry, an edge that is no terminal fact (MEMBER to DEPARTING) leaves it open.
    @Test
    void iControl_aNonTerminalEdge_keepsTheEntry() {
        admittedAndDrained(Origin.OPERATOR);
        edge("Member", "Departing");
        assertThat(queueTargets(h.ledger())).containsExactly(A);
    }

    /// (iv) Red when: a STARTED entry (the head, authorized) is open at X's DEAD edge: it ends with the (started, TERMINATED, authorized) row.
    @Test
    void iv_startedEntry_endsAtDeadWithTheAuthorizedRow() {
        h.admitted(A, TOKEN);
        h.commit(Option.none(),
                 LedgerIssuerHarness.ledgerOf(OpenDrain.openDrain(A,
                                                                  freshAttempt(),
                                                                  TOKEN,
                                                                  Origin.OPERATOR,
                                                                  true,
                                                                  Option.none(),
                                                                  0L)));
        edge("Departing", "Dead");
        assertThat(queueTargets(h.ledger())).as("iv: the DEAD edge must END a started entry").isEmpty();
        assertThat(h.ledger().map(DrainLedger::ends).or(List.of())).as("iv: one end, TERMINATED, authorized")
                  .singleElement()
                  .satisfies(end -> {
                                 assertThat(end.cause()).isEqualTo(EndCause.TERMINATED);
                                 assertThat(end.authorized()).isTrue();
                             });
    }

    /// (ii) order 1, red when: the operator entry is open, X dies, then the replacement's REPLACED request (a manager ACCEPT) arrives: no entry
    /// remains open after both land (the request is refused `TargetGone`, never opens one and never answers another-origin).
    @Test
    void ii_deadThenReplacedRequest_leavesNoOpenEntry() {
        admittedAndDrained(Origin.OPERATOR);
        edge("Departing", "Dead");
        var answer = accept(Origin.MANAGER, freshAttempt());

        assertThat(queueTargets(h.ledger())).as("ii/1: no entry open after DEAD then the REPLACED request").isEmpty();
        assertThat(refusalName(answer)).as("ii/1: the request is refused for the target being gone")
                  .isEqualTo("TargetGone");
    }

    /// (ii) order 2, red when: the manager's REPLACED request lands first (its entry is open), then X dies: the DEAD edge ends the manager's entry too.
    @Test
    void ii_replacedRequestThenDead_leavesNoOpenEntry() {
        admittedAndDrained(Origin.MANAGER);
        edge("Departing", "Dead");
        assertThat(queueTargets(h.ledger())).as("ii/2: no entry open after the REPLACED request then DEAD").isEmpty();
    }

    /// (iii) Red when: X's entry ended at its DEAD edge and an ACCEPT of X arrives: refused `TargetGone`, never `OpenEntryOfAnotherOrigin`, never accepted.
    @Test
    void iii_acceptAfterDead_isRefusedTargetGone() {
        admittedAndDrained(Origin.OPERATOR);
        edge("Departing", "Dead");
        assertThat(refusalName(accept(Origin.OPERATOR,
                                      freshAttempt()))).as("iii: ACCEPT after X's DEAD end")
                  .isEqualTo("TargetGone");
    }

    /// Control: no terminal fact, an ACCEPT of a drained-free X is accepted.
    @Test
    void iiiControl_acceptWithNoTerminalFact_isAccepted() {
        h.admitted(A, TOKEN);
        assertThat(refusalName(accept(Origin.MANAGER, freshAttempt()))).isEqualTo("accepted");
    }

    /// X died (entry ended) and came back as a LATER life (the edge out of DEAD at a higher incarnation): no terminal fact blocks it (G41.1: a
    /// new life is never blocked by an old life's end, so there is nothing to lift) and X can be drained again.
    @Test
    void revival_aLaterLifeIsDrainableAgain() {
        admittedAndDrained(Origin.OPERATOR);
        edge("Departing", "Dead");
        h.fsm.onSwimHealthy(A, 2L);
        DrainAssembly.clearOperatorDrainOnDeath(h.writer(),
                                                new MembershipTransitionRecord(A,
                                                                               "Dead",
                                                                               "Member",
                                                                               "test",
                                                                               2L,
                                                                               "core",
                                                                               0L));
        assertThat(refusalName(accept(Origin.OPERATOR,
                                      freshAttempt()))).as("revival: X is drainable again")
                  .isEqualTo("accepted");
    }
}
