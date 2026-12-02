// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Budget;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.EndKind;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Floor;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Input;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Refusal;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.TargetRole;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Transition;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DeadLife;
import org.pragmatica.consensus.drain.EndedAttempt;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #3413 G44 lane B1: the refusal facts (a node's highest dead life, the attempts ended for a target) are values of the ledger that only grow, and the
/// ONE admission function judges every step and every entry against them. Each test pins one consequence the reds of
/// [DrainRefusalFactsRedsTest] do not: the transitions never lower a dead life (the mutant that does must go red here), a recorded fact is
/// replayed as the ledger unchanged, the attempts ended for a target coexist, and `admits` judges an entry's life and attempt by itself.
class DrainLedgerRefusalFactsMonotoneTest {
    private static final NodeId A = NodeId.nodeId("core-3").unwrap();
    private static final long TOKEN = 11L;
    private static final Budget NO_BUDGET = Budget.budget(Set.of(), Set.of());

    private static AcceptId fresh() {
        return AcceptId.acceptId(UUID.randomUUID());
    }

    private static Input.Accept acceptAt(long life, AcceptId id) {
        return Input.Accept.accept(A, TOKEN, Origin.OPERATOR, id, TargetRole.WORKER, NO_BUDGET, Floor.none(), life);
    }

    private static Transition step(Option<DrainLedger> from, Input input) {
        return DrainLedgerTransitions.apply(from, input).unwrap();
    }

    private static DrainLedger produce(Option<DrainLedger> from, Input input) {
        return ((Transition.Next) step(from, input)).next();
    }

    private static Object answerOf(Option<DrainLedger> ledger, Input input) {
        return DrainLedgerTransitions.apply(ledger, input).fold(cause -> (Object) cause, _ -> "admitted");
    }

    /// A DEAD of life 5 and a later DEAD of life 2 (a stale edge): the node's highest dead life stays 5, and an ACCEPT of life 4 is still TargetGone.
    @Test
    void deadLife_staleLowerFact_doesNotLowerTheRecordedOne() {
        var dead5 = produce(Option.none(), Input.Gone.gone(A, 5L));
        var afterStale = step(Option.some(dead5), Input.Gone.gone(A, 2L));

        assertThat(afterStale).as("a dead life at or below the recorded one changes nothing")
                  .isInstanceOf(Transition.Unchanged.class);
        assertThat(dead5.deadLives()).containsExactly(DeadLife.deadLife(A, 5L));
        assertThat(answerOf(Option.some(dead5), acceptAt(4L, fresh()))).isInstanceOf(Refusal.TargetGone.class);
    }

    /// A DEAD of life 2 and a later DEAD of life 5: the one dead life of the node is raised to 5 (never two), so an ACCEPT of life 5 is TargetGone and one
    /// of life 6 is admitted.
    @Test
    void deadLife_higherFact_raisesTheRecordedOne() {
        var dead2 = produce(Option.none(), Input.Gone.gone(A, 2L));
        var dead5 = produce(Option.some(dead2), Input.Gone.gone(A, 5L));

        assertThat(dead5.deadLives()).containsExactly(DeadLife.deadLife(A, 5L));
        assertThat(dead5.admits(dead2)).isTrue();
        assertThat(answerOf(Option.some(dead5), acceptAt(5L, fresh()))).isInstanceOf(Refusal.TargetGone.class);
        assertThat(answerOf(Option.some(dead5), acceptAt(6L, fresh()))).isEqualTo("admitted");
    }

    /// The DEAD of a life with no entry is a committed step (F1): the fact is a value of the ledger, not "nothing to record". Its replay is the ledger
    /// unchanged.
    @Test
    void deadLife_withNoEntry_isRecorded_andItsReplayIsUnchanged() {
        var dead2 = produce(Option.none(), Input.Gone.gone(A, 2L));

        assertThat(dead2.queue()).isEmpty();
        assertThat(dead2.deadLives()).containsExactly(DeadLife.deadLife(A, 2L));
        assertThat(dead2.admits(DrainLedger.drainLedger(List.of(), List.of()))).isTrue();
        assertThat(step(Option.some(dead2), Input.Gone.gone(A, 2L))).isInstanceOf(Transition.Unchanged.class);
    }

    /// The DEAD of the life of an open entry ends the entry AND records the life: a later end of the target does not erase it (F6).
    @Test
    void deadLife_withAnEntry_endsItAndRecordsTheLife() {
        var open = produce(Option.none(), acceptAt(2L, fresh()));
        var dead = produce(Option.some(open), Input.Gone.gone(A, 2L));

        assertThat(dead.queue()).isEmpty();
        assertThat(dead.deadLives()).containsExactly(DeadLife.deadLife(A, 2L));
        assertThat(dead.admits(open)).isTrue();
    }

    /// The attempts ended for a target coexist (F2): END(A1) then END(A2) leave both markers, and each late ACCEPT is refused AttemptEnded. Repeating
    /// END(A1) adds nothing.
    @Test
    void endedAttempts_coexist_andAreNeverReplaced() {
        var first = fresh();
        var second = fresh();
        var marked1 = produce(Option.none(), Input.End.end(A, EndKind.CLEARED, first, 0L));
        var marked2 = produce(Option.some(marked1), Input.End.end(A, EndKind.CLEARED, second, 0L));

        assertThat(marked2.endedAttempts()).hasSize(2);
        assertThat(marked2.admits(marked1)).isTrue();
        assertThat(answerOf(Option.some(marked2), acceptAt(5L, first))).isInstanceOf(Refusal.AttemptEnded.class);
        assertThat(answerOf(Option.some(marked2), acceptAt(5L, second))).isInstanceOf(Refusal.AttemptEnded.class);
        assertThat(step(Option.some(marked2), Input.End.end(A, EndKind.CLEARED, first, 0L))).isInstanceOf(Transition.Unchanged.class);
    }

    /// `admits` judges an entry by the ledger's own refusal facts: N opens an entry of the dead life 2 over an empty P (a first write). Refused.
    @Test
    void admits_refusesAnEntryOfADeadLife() {
        var entry = OpenDrain.openDrain(A, fresh(), TOKEN, Origin.OPERATOR, false, Option.none(), 2L);
        var next = DrainLedger.drainLedger(List.of(entry),
                                           List.of(),
                                           List.of(),
                                           List.of(DeadLife.deadLife(A, 2L)));

        assertThat(next.admits(DrainLedger.drainLedger(List.of(),
                                                       List.of()))).as("an entry of life 2 beside the dead life 2")
                  .isFalse();
    }

    /// Control: the same entry of life 3 beside the dead life 2 is admitted.
    @Test
    void admits_acceptsAnEntryAboveTheDeadLife() {
        var entry = OpenDrain.openDrain(A, fresh(), TOKEN, Origin.OPERATOR, false, Option.none(), 3L);
        var next = DrainLedger.drainLedger(List.of(entry),
                                           List.of(),
                                           List.of(),
                                           List.of(DeadLife.deadLife(A, 2L)));

        assertThat(next.admits(DrainLedger.drainLedger(List.of(),
                                                       List.of(),
                                                       List.of(),
                                                       List.of(DeadLife.deadLife(A, 2L))))).isTrue();
    }

    /// `admits` judges an entry's attempt too: N opens an entry whose attempt an earlier END ended. Refused.
    @Test
    void admits_refusesAnEntryOfAnEndedAttempt() {
        var ended = fresh();
        var entry = OpenDrain.openDrain(A, ended, TOKEN, Origin.MANAGER, false, Option.none(), 5L);
        var previous = DrainLedger.drainLedger(List.of(),
                                               List.of(),
                                               List.of(EndedAttempt.endedAttempt(A, ended, 0L)));
        var next = DrainLedger.drainLedger(List.of(entry), List.of(), previous.endedAttempts());

        assertThat(next.admits(previous)).isFalse();
    }

    /// The same attempt asking again for ANOTHER life is not a replay (the entry's life is part of its identity): it is refused DuplicateOpenEntry,
    /// never answered with the entry of the earlier life.
    @Test
    void accept_ofTheSameAttemptForAnotherLife_isNotAReplay() {
        var id = fresh();
        var open = produce(Option.none(), acceptAt(3L, id));

        assertThat(answerOf(Option.some(open), acceptAt(4L, id))).isInstanceOf(Refusal.DuplicateOpenEntry.class);
        assertThat(step(Option.some(open),
                        acceptAt(3L, id))).as("the same life is the replay")
                  .isInstanceOf(Transition.Next.class);
    }
}
