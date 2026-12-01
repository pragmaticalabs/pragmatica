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
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.lang.Option;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Verifier probe v3413int4 (lane 1): each `probe_*` asserts what the rulings (G39.2a/G40, G41, G41.1) require; each `control_*` asserts the
/// head's behaviour on the neighbouring input, so a red probe beside a green control is the finding, not a broken fixture.
class DrainLedgerVerifierProbeTest {
    private static final NodeId A = NodeId.nodeId("core-3").unwrap();
    private static final long TOKEN = 11L;
    private static final Budget NO_BUDGET = Budget.budget(Set.of(), Set.of());

    private static AcceptId fresh() {
        return AcceptId.acceptId(UUID.randomUUID());
    }

    private static Input.Accept acceptAt(long life, AcceptId id, Origin origin) {
        return Input.Accept.accept(A, TOKEN, origin, id, TargetRole.WORKER, NO_BUDGET, Floor.none(), life);
    }

    private static Input.Accept acceptAt(long life) {
        return acceptAt(life, fresh(), Origin.OPERATOR);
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

    /// G41 invariant / G41.1 (ii): DEAD of life 2 while the ledger holds NO entry of the node, then an ACCEPT for life 2 (a request admitted by
    /// the route before the death, committed after it). Ruled: TargetGone, never an entry no live party ends.
    @Test
    void probe_deadWithNoEntry_thenAcceptOfThatLife_isTargetGone() {
        Option<DrainLedger> empty = Option.none();
        var afterDead = step(empty, Input.Gone.gone(A, 2L));
        var ledger = afterDead instanceof Transition.Next next
                     ? Option.some(next.next())
                     : empty;
        assertThat(answerOf(ledger, acceptAt(2L))).as("ACCEPT of life 2 after the DEAD of life 2 (no entry at the DEAD)")
                                                  .isInstanceOf(Refusal.TargetGone.class);
    }

    /// Control for the probe above: with an entry present at the DEAD, the same ACCEPT is TargetGone at the head.
    @Test
    void control_deadWithAnEntry_thenAcceptOfThatLife_isTargetGone() {
        var ended = Option.some(produce(Option.some(produce(Option.none(), acceptAt(2L))), Input.Gone.gone(A, 2L)));
        assertThat(answerOf(ended, acceptAt(2L))).isInstanceOf(Refusal.TargetGone.class);
    }

    /// G39.2a/G40: END(A1) found nothing (its ACCEPT's outcome unknown), so the marker names A1; a second attempt's END(A2) also found nothing
    /// and replaced the marker; the late ACCEPT(A1) lands. Ruled: refused AttemptEnded (A1's holder already left on its END's answer).
    @Test
    void probe_markerReplacedByASecondAttempt_lateAcceptOfTheFirst_isRefused() {
        var first = fresh();
        var second = fresh();
        var marked = produce(Option.none(), Input.End.end(A, EndKind.CLEARED, first));
        var replaced = produce(Option.some(marked), Input.End.end(A, EndKind.CLEARED, second));
        assertThat(answerOf(Option.some(replaced), acceptAt(5L, first, Origin.MANAGER))).as("late ACCEPT(A1) after END(A1) answered")
                                                                                        .isInstanceOf(Refusal.AttemptEnded.class);
    }

    /// Control: with only END(A1) committed, the late ACCEPT(A1) is refused AttemptEnded at the head.
    @Test
    void control_markerOfTheFirstAttempt_lateAcceptIsRefused() {
        var first = fresh();
        var marked = produce(Option.none(), Input.End.end(A, EndKind.CLEARED, first));
        assertThat(answerOf(Option.some(marked), acceptAt(5L, first, Origin.MANAGER))).isInstanceOf(Refusal.AttemptEnded.class);
    }

    /// G41.1 (one key (node, life) for every drain record): a hand-built N that keeps an entry's (target, acceptId) and rewrites its life from 1 to
    /// 5 moves the entry out of reach of the DEAD of life 1..4. Ruled: the one admission function refuses it.
    @Test
    void probe_admits_refusesRewritingAnEntrysLife() {
        var previous = produce(Option.none(), acceptAt(1L));
        var entry = previous.queue().getFirst();
        var rewritten = DrainLedger.drainLedger(List.of(OpenDrain.openDrain(entry.target(),
                                                                            entry.acceptId(),
                                                                            entry.processToken(),
                                                                            entry.origin(),
                                                                            entry.started(),
                                                                            entry.reported(),
                                                                            5L)),
                                                previous.ends());
        assertThat(rewritten.admits(previous)).as("an entry's life rewritten 1 -> 5").isFalse();
    }

    /// Control: the unchanged ledger is admitted.
    @Test
    void control_admits_unchangedLedger() {
        var previous = produce(Option.none(), acceptAt(1L));
        assertThat(previous.admits(previous)).isTrue();
    }

    /// G41.1 (ii) under a later end: DEAD of life 2 records TERMINATED@2; life 3 drains and completes, and its COMPLETED end replaces the target's one
    /// end slot; an ACCEPT still carrying life 2 (computed before the re-run, DrainLedgerWriter.accept) lands. Ruled: TargetGone.
    @Test
    void probe_terminalFactOverwrittenByALaterLifesEnd_acceptOfTheDeadLife_isTargetGone() {
        var dead = produce(Option.some(produce(Option.none(), acceptAt(2L))), Input.Gone.gone(A, 2L));
        var life3 = produce(Option.some(dead), acceptAt(3L));
        var completed = produce(Option.some(life3), Input.Settled.settled(A, TOKEN));
        assertThat(answerOf(Option.some(completed), acceptAt(2L))).as("ACCEPT of dead life 2 after life 3's COMPLETED end")
                                                                  .isInstanceOf(Refusal.TargetGone.class);
    }
}
