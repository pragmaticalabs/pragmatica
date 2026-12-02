// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Budget;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Floor;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Input;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Refusal;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.TargetRole;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Transition;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DrainEnd;
import org.pragmatica.consensus.drain.EndCause;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #3413 G41.1: a terminal fact ends a LIFE of a node, (NodeId, incarnation). The transition function ends only an entry of the fact's life or an
/// earlier one, refuses an ACCEPT for a life at or below the latest terminal fact, and admits one for a later life; the one admission function
/// refuses a step that ends an entry with a fact of an earlier life, and refuses to drop a terminal fact (no input lifts one).
class DrainLedgerLifeScopedFactsTest {
    private static final NodeId A = NodeId.nodeId("core-3").unwrap();
    private static final long TOKEN = 11L;
    private static final Budget NO_BUDGET = Budget.budget(Set.of(), Set.of());

    private static DrainLedger ledgerAt(long life) {
        return produce(Option.none(), acceptAt(life));
    }

    private static Input.Accept acceptAt(long life) {
        return Input.Accept.accept(A, TOKEN, Origin.OPERATOR, AcceptId.acceptId(UUID.randomUUID()), TargetRole.WORKER, NO_BUDGET, Floor.none(), life);
    }

    private static DrainLedger produce(Option<DrainLedger> from, Input input) {
        return ((Transition.Next) DrainLedgerTransitions.apply(from, input).unwrap()).next();
    }

    private static Object refusalOf(Option<DrainLedger> ledger, Input input) {
        return DrainLedgerTransitions.apply(ledger, input).fold(cause -> (Object) cause, _ -> "admitted");
    }

    private static DrainEnd onlyEnd(DrainLedger ledger) {
        assertThat(ledger.ends()).hasSize(1);
        return ledger.ends().getFirst();
    }

    /// (i) The DEAD of life 1 arriving after life 2 holds an entry leaves the entry of life 2 (it is not that life's), and records the dead life 1 (G44:
    /// the ledger holds every dead life as a value, entry or none).
    @Test
    void goneOfLife1_leavesTheEntryOfLife2_andRecordsTheDeadLife() {
        var held = ledgerAt(2L);
        var after = produce(Option.some(held), Input.Gone.gone(A, 1L));

        assertThat(after.queue()).isEqualTo(held.queue());
        assertThat(after.ends()).isEmpty();
        assertThat(after.deadAt(A, 1L)).isTrue();
        assertThat(after.deadAt(A, 2L)).isFalse();
    }

    /// Control for (i): the DEAD of the entry's own life ends it, as TERMINATED naming that life.
    @Test
    void goneOfTheEntrysOwnLife_endsItAtThatLife() {
        var ended = produce(Option.some(ledgerAt(2L)), Input.Gone.gone(A, 2L));

        assertThat(ended.queue()).isEmpty();
        assertThat(onlyEnd(ended).cause()).isEqualTo(EndCause.TERMINATED);
        assertThat(onlyEnd(ended).incarnation()).isEqualTo(2L);
    }

    /// A fact of a LATER life than the entry's ends the entry too (the entry's life is over), and the end names the fact's life.
    @Test
    void goneOfALaterLife_endsAnEarlierLifesEntry_andNamesTheFactsLife() {
        var ended = produce(Option.some(ledgerAt(2L)), Input.Gone.gone(A, 3L));

        assertThat(ended.queue()).isEmpty();
        assertThat(onlyEnd(ended).incarnation()).isEqualTo(3L);
    }

    /// (ii) After the DEAD of life 2: an ACCEPT for life 2 (or an earlier one) is TargetGone, an ACCEPT for life 3 is judged as if no fact existed.
    @Test
    void afterTheDeadOfLife2_acceptsOfLife2AndEarlierAreTargetGone_andLife3IsAdmitted() {
        var ended = Option.some(produce(Option.some(ledgerAt(2L)), Input.Gone.gone(A, 2L)));

        assertThat(refusalOf(ended, acceptAt(2L))).isInstanceOf(Refusal.TargetGone.class);
        assertThat(refusalOf(ended, acceptAt(1L))).isInstanceOf(Refusal.TargetGone.class);
        assertThat(produce(ended, acceptAt(3L)).queue()).singleElement().satisfies(entry -> assertThat(entry.incarnation()).isEqualTo(3L));
    }

    private static DrainLedger endedBy(DrainLedger previous, long factLife) {
        var entry = previous.queue().getFirst();

        return DrainLedger.drainLedger(List.of(),
                                       List.of(DrainEnd.drainEnd(A, entry.acceptId(), entry.processToken(), EndCause.TERMINATED, false, factLife)));
    }

    /// (iii) A hand-built N that ends an entry of life 2 with a TERMINATED end naming life 1 is not a legal step; the same end naming life 2 is.
    @Test
    void admits_refusesAnEndOfAnEarlierLifeOverAnEntryOfALaterOne() {
        var previous = ledgerAt(2L);

        assertThat(endedBy(previous, 1L).admits(previous)).as("a life-1 fact ending a life-2 entry").isFalse();
        assertThat(endedBy(previous, 2L).admits(previous)).as("control: the entry's own life").isTrue();
        assertThat(endedBy(previous, 3L).admits(previous)).as("control: a later life's fact").isTrue();
    }

    /// No step removes a terminal fact: the edge out of DEAD lifts nothing, a later life is simply not blocked.
    @Test
    void admits_refusesDroppingATerminalFact() {
        var previous = produce(Option.some(ledgerAt(2L)), Input.Gone.gone(A, 2L));

        assertThat(DrainLedger.drainLedger(List.of(), List.of()).admits(previous)).isFalse();
        assertThat(previous.admits(previous)).as("control: keeping it").isTrue();
    }
}
