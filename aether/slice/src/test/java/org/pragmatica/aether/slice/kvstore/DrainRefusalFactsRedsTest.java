// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Budget;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.EndKind;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Floor;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Input;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Refusal;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.SettleOutcome;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.TargetRole;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Transition;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DeadLife;
import org.pragmatica.consensus.drain.DrainEnd;
import org.pragmatica.consensus.drain.EndCause;
import org.pragmatica.consensus.drain.EndedAttempt;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #3413 G44 lane A (reds first): refusal facts (a dead life, an ended attempt) are monotone values per target. Each `probe_*` asserts what the rulings
/// (G39.2a/G40, G41, G41.1, G44) require and is RED on the head until lane B; each `control_*` asserts the head's behaviour on the neighbouring input, so a
/// red probe beside a green control is the finding, not a broken fixture. The first four probes are the verifier's (v3413int4, F1, F2, F5, F6); the
/// `probe_admits_*` and `probe_supersede_*` ones are the monotonicity inputs of G44 (a hand-built step that lowers a dead life or drops an ended attempt)
/// and site W5 of s57/facts-i3413-g44a.md.
class DrainRefusalFactsRedsTest {
    private static final NodeId A = NodeId.nodeId("core-3").unwrap();
    private static final NodeId B = NodeId.nodeId("core-5").unwrap();
    private static final long TOKEN = 11L;
    private static final long OTHER_TOKEN = 12L;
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

        assertThat(answerOf(ledger,
                            acceptAt(2L))).as("ACCEPT of life 2 after the DEAD of life 2 (no entry at the DEAD)")
                  .isInstanceOf(Refusal.TargetGone.class);
    }

    /// Control for the probe above: with an entry present at the DEAD, the same ACCEPT is TargetGone at the head.
    @Test
    void control_deadWithAnEntry_thenAcceptOfThatLife_isTargetGone() {
        var ended = Option.some(produce(Option.some(produce(Option.none(), acceptAt(2L))),
                                        Input.Gone.gone(A, 2L)));

        assertThat(answerOf(ended, acceptAt(2L))).isInstanceOf(Refusal.TargetGone.class);
    }

    /// G39.2a/G40: END(A1) found nothing (its ACCEPT's outcome unknown), so the marker names A1; a second attempt's END(A2) also found nothing
    /// and replaced the marker; the late ACCEPT(A1) lands. Ruled: refused AttemptEnded (A1's holder already left on its END's answer).
    @Test
    void probe_markerReplacedByASecondAttempt_lateAcceptOfTheFirst_isRefused() {
        var first = fresh();
        var second = fresh();
        var marked = produce(Option.none(), Input.End.end(A, EndKind.CLEARED, first, 5L));
        var replaced = produce(Option.some(marked), Input.End.end(A, EndKind.CLEARED, second, 5L));

        assertThat(answerOf(Option.some(replaced),
                            acceptAt(5L, first, Origin.MANAGER))).as("late ACCEPT(A1) after END(A1) answered")
                  .isInstanceOf(Refusal.AttemptEnded.class);
    }

    /// Control: with only END(A1) committed, the late ACCEPT(A1) is refused AttemptEnded at the head.
    @Test
    void control_markerOfTheFirstAttempt_lateAcceptIsRefused() {
        var first = fresh();
        var marked = produce(Option.none(), Input.End.end(A, EndKind.CLEARED, first, 5L));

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
        var dead = produce(Option.some(produce(Option.none(), acceptAt(2L))),
                           Input.Gone.gone(A, 2L));
        var life3 = produce(Option.some(dead), acceptAt(3L));
        var completed = produce(Option.some(life3), Input.Settled.settled(A, TOKEN, SettleOutcome.ALL_ACKED));

        assertThat(answerOf(Option.some(completed),
                            acceptAt(2L))).as("ACCEPT of dead life 2 after life 3's COMPLETED end")
                  .isInstanceOf(Refusal.TargetGone.class);
    }

    /// G44 (W5 of the facts file): a superseding ACCEPT writes its SUPERSEDED end through the one end slot, so it erases the dead life recorded there.
    /// DEAD of life 2 records TERMINATED@2; an entry of life 3 opens, and an ACCEPT of life 3 with another known token supersedes it. Ruled (G44: no
    /// transition lowers or drops a refusal fact): an ACCEPT of the dead life 2 is still TargetGone.
    @Test
    void probe_supersede_eraseTheDeadLife_acceptOfTheDeadLife_isTargetGone() {
        var dead = produce(Option.some(produce(Option.none(), acceptAt(2L))),
                           Input.Gone.gone(A, 2L));
        var life3 = produce(Option.some(dead), acceptAt(3L));
        var superseded = produce(Option.some(life3),
                                 Input.Accept.accept(A,
                                                     OTHER_TOKEN,
                                                     Origin.OPERATOR,
                                                     fresh(),
                                                     TargetRole.WORKER,
                                                     NO_BUDGET,
                                                     Floor.none(),
                                                     3L));

        assertThat(answerOf(Option.some(superseded),
                            acceptAt(2L))).as("ACCEPT of dead life 2 after an ACCEPT of life 3 superseded the entry of life 3")
                  .isInstanceOf(Refusal.TargetGone.class);
    }

    /// Control: the supersede itself is what the head does (one entry of the new token, the old one ended SUPERSEDED), so the probe above fails on the
    /// dead life and not on a fixture that never superseded.
    @Test
    void control_supersede_replacesTheUnstartedEntry() {
        var life3 = produce(Option.none(), acceptAt(3L));
        var superseded = produce(Option.some(life3),
                                 Input.Accept.accept(A,
                                                     OTHER_TOKEN,
                                                     Origin.OPERATOR,
                                                     fresh(),
                                                     TargetRole.WORKER,
                                                     NO_BUDGET,
                                                     Floor.none(),
                                                     3L));

        assertThat(superseded.queue()).hasSize(1);
        assertThat(superseded.queue().getFirst().processToken()).isEqualTo(OTHER_TOKEN);
        assertThat(superseded.ends()).extracting(DrainEnd::cause).containsExactly(EndCause.SUPERSEDED);
    }

    /// G44 (mono, dead life dropped): P holds the dead life 5 of the node and an open entry of life 6; N ends that entry COMPLETED and carries no dead
    /// life, so the node's highest dead life is gone (the shape of the head's one-slot end, where a COMPLETED end replaced the TERMINATED fact). Ruled:
    /// the one admission function refuses a step that drops a dead life.
    @Test
    void probe_admits_refusesDroppingADeadLife() {
        var previous = DrainLedger.drainLedger(List.of(entryOf(6L, true)), List.of(), List.of(), List.of(deadLife(5L)));
        var next = DrainLedger.drainLedger(List.of(),
                                           List.of(endOf(previous.queue().getFirst(),
                                                         EndCause.COMPLETED,
                                                         true,
                                                         6L)));

        assertThat(next.admits(previous)).as("dead life 5 dropped by a COMPLETED end of life 6").isFalse();
    }

    /// G44 (mono, dead life lowered): P holds the dead life 5 and an open unstarted entry of life 3; N ends that entry TERMINATED@4 (a terminal fact of life
    /// 4 is at or above the entry's, so the entry-closing rule admits it) and records the dead life 4, which lowers the node's highest dead life from 5 to 4.
    @Test
    void probe_admits_refusesLoweringADeadLife() {
        var previous = DrainLedger.drainLedger(List.of(entryOf(3L, false)), List.of(), List.of(), List.of(deadLife(5L)));
        var next = DrainLedger.drainLedger(List.of(),
                                           List.of(endOf(previous.queue().getFirst(),
                                                         EndCause.TERMINATED,
                                                         false,
                                                         4L)),
                                           List.of(),
                                           List.of(deadLife(4L)));

        assertThat(next.admits(previous)).as("highest dead life 5 lowered to 4").isFalse();
    }

    /// Control for the two above: the same step with the dead life RAISED (6 over 5) is admitted at the head and stays admitted.
    @Test
    void control_admits_acceptsRaisingTheDeadLife() {
        var previous = DrainLedger.drainLedger(List.of(entryOf(6L, true)), List.of(), List.of(), List.of(deadLife(5L)));
        var next = DrainLedger.drainLedger(List.of(),
                                           List.of(endOf(previous.queue().getFirst(),
                                                         EndCause.TERMINATED,
                                                         true,
                                                         6L)),
                                           List.of(),
                                           List.of(deadLife(6L)));

        assertThat(next.admits(previous)).as("highest dead life 5 raised to 6").isTrue();
    }

    /// G44 (mono, ended attempt dropped): P holds the marker of attempt a1; N holds only the marker of a second attempt a2 of the same target, which
    /// replaces it. Ruled: the attempts ended for a target only grow, so the step is refused.
    @Test
    void probe_admits_refusesDroppingAnEndedAttempt() {
        var first = EndedAttempt.endedAttempt(A, fresh(), 5L);
        var second = EndedAttempt.endedAttempt(A, fresh(), 5L);
        var previous = DrainLedger.drainLedger(List.of(), List.of(), List.of(first));
        var next = DrainLedger.drainLedger(List.of(), List.of(), List.of(second));

        assertThat(next.admits(previous)).as("marker of a1 replaced by the marker of a2").isFalse();
    }

    /// G44.1 (a) red: N attempts END on one target while no entry carries them (N markers), then the target's life dies (the terminal fact of life 2). A
    /// marker a dead life subsumes must leave in the SAME step (the dead life refuses every ACCEPT the marker refused), so no marker of the target stays and
    /// the step is admitted. Each marker carries the life its ACCEPT named (here 2, carried by `Input.End`).
    @Test
    void probe_g441_nAttemptsOnOneTarget_thenTheTargetDies_noMarkerOfTheTargetStays() {
        var ledger = Option.<DrainLedger> none();

        for (var i = 0; i < 5; i++) {
            ledger = Option.some(produce(ledger, Input.End.end(A, EndKind.CLEARED, fresh(), 2L)));
        }

        var before = ledger.unwrap();

        assertThat(before.endedAttempts()).as("instrument: five attempts were ended on the target").hasSize(5);
        var after = produce(ledger, Input.Gone.gone(A, 2L));

        assertThat(after.endedAttempts()).as("G44.1: the target's life 2 died; the markers it subsumes leave (no unbounded growth)")
                  .isEmpty();
        assertThat(after.admits(before)).as("G44.1: the shrink is admitted because the dead life subsuming the markers is in the NEXT ledger")
                  .isTrue();
        assertThat(after.deadLives()).as("the subsuming fact stays").containsExactly(deadLife(2L));
    }

    /// Control for (a): the markers of ANOTHER target are not subsumed by A's death and stay (green at the head and after the fix: a fix that clears too much goes red).
    @Test
    void control_g441_aTargetDies_theMarkersOfAnotherTargetStay() {
        var other = NodeId.nodeId("core-4").unwrap();
        var marked = produce(Option.none(), Input.End.end(other, EndKind.CLEARED, fresh(), 2L));
        var after = produce(Option.some(marked), Input.Gone.gone(A, 2L));

        assertThat(after.endedAttempts()).as("the marker of another target").hasSize(1);
        assertThat(after.admits(marked)).isTrue();
    }

    /// G44.1 life scope (m1 of the G44 proof): a dead life subsumes only the markers of its own life or an earlier one. The marker of an attempt that
    /// ACCEPTed at life 2 stays while the target's dead life is only 1 (a rule that ignores the life drops it, and a late ACCEPT of life 2 would then
    /// be admitted twice); the dead life 2 drops it in the step that raises it.
    @Test
    void probe_g441_markerOfLife2_staysWhileOnlyLife1IsDead_andLeavesWithDeadLife2() {
        var marked = produce(Option.none(), Input.End.end(A, EndKind.CLEARED, fresh(), 2L));
        var lowerDead = produce(Option.some(marked), Input.Gone.gone(A, 1L));

        assertThat(lowerDead.endedAttempts()).as("the marker of life 2 survives the dead life 1").hasSize(1);
        assertThat(lowerDead.deadLives()).as("instrument: the dead life 1 was committed").containsExactly(deadLife(1L));

        var upperDead = produce(Option.some(lowerDead), Input.Gone.gone(A, 2L));

        assertThat(upperDead.endedAttempts()).as("the dead life 2 subsumes the marker of life 2").isEmpty();
    }

    /// G44.1 (b) tripwire (green today, must stay green): P holds the marker of an attempt whose life is NOT dead (no dead life of the node); N drops it.
    /// A removal is admitted only with its subsuming fact in N, and none is. Today the list never shrinks (`containsAll`), so this passes for the old
    /// reason; lane B must keep it passing for the new one (the marker's life above every dead life). Lane B: give the marker a life above the dead one.
    @Test
    void control_g441_admitsRefusesDroppingAnEndedAttemptWhoseLifeIsNotDead() {
        var marker = EndedAttempt.endedAttempt(A, fresh(), 2L);
        var previous = DrainLedger.drainLedger(List.of(), List.of(), List.of(marker), List.of(deadLife(1L)));
        var next = DrainLedger.drainLedger(List.of(), List.of(), List.of(), List.of(deadLife(1L)));

        assertThat(next.admits(previous)).as("marker dropped with no dead life at or above its life").isFalse();
    }

    /// G44.1 (c) tripwire (green today, must stay green): the dead life of a node is dropped while the node's identity still exists (nothing in the step
    /// is an IdentityRemoved). Refused today because a dead life may only be kept or raised; the pin below (d1) keeps it closed.
    @Test
    void control_g441_admitsRefusesDroppingADeadLifeWhileTheIdentityExists() {
        var previous = DrainLedger.drainLedger(List.of(), List.of(), List.of(), List.of(deadLife(2L)));
        var next = DrainLedger.drainLedger(List.of(), List.of());

        assertThat(next.admits(previous)).as("dead life 2 dropped by a step that is no identity removal").isFalse();
    }

    /// G44.1a (d1) pin: the identity of the node is removed (IdentityRemoved of a worker) while the ledger holds its dead life and no entry. Dead lives are
    /// NEVER dropped (one per target, bounded by the node identities ever admitted; nothing emits IdentityRemoved in aether main): the transition leaves the
    /// ledger as it is, and a step that drops the dead life stays refused (control_g441_admitsRefusesDroppingADeadLifeWhileTheIdentityExists).
    @Test
    void pin_g441a_identityRemoved_keepsTheDeadLifeOfTheTarget() {
        var before = DrainLedger.drainLedger(List.of(), List.of(), List.of(), List.of(deadLife(2L)));
        var transition = step(Option.some(before), Input.IdentityRemoved.identityRemoved(A, TargetRole.WORKER));

        assertThat(transition).as("IdentityRemoved of a node with a dead life and no entry changes nothing")
                  .isInstanceOf(Transition.Unchanged.class);
        assertThat(before.deadLives()).as("the dead life stays").containsExactly(deadLife(2L));
    }

    //----- G44 ledger-rule survivors (#3413 g44k1): one test per mutant that survived v3413g44m
    /// A raised dead life replaces only the dead life of its own target: the dead life of another node stays (INV-L2 is per target).
    @Test
    void goneOfAnotherTarget_keepsTheDeadLifeOfTheFirst() {
        var first = produce(Option.none(), Input.Gone.gone(A, 2L));
        var both = produce(Option.some(first), Input.Gone.gone(B, 3L));

        assertThat(both.deadLives()).containsExactlyInAnyOrder(deadLife(2L), DeadLife.deadLife(B, 3L));
    }

    /// An END naming an attempt whose life a dead life already reaches records no marker (that dead life refuses every ACCEPT the marker would);
    /// control: an attempt of a life above the dead life is recorded.
    @Test
    void endNamingAnAttemptWhoseLifeIsDead_recordsNoMarker() {
        var dead = Option.some(produce(Option.none(), Input.Gone.gone(A, 2L)));

        assertThat(step(dead,
                        Input.End.end(A, EndKind.CLEARED, fresh(), 2L))).as("life 2 is dead")
                  .isInstanceOf(Transition.Unchanged.class);
        assertThat(produce(dead,
                           Input.End.end(A, EndKind.CLEARED, fresh(), 3L)).endedAttempts()).as("control: life 3 is above the dead life")
                  .hasSize(1);
    }

    /// An END that names no attempt carries the unknown life 0 and, finding no entry, records nothing.
    @Test
    void endNamingNoAttempt_carriesLifeZero_andRecordsNothingOnTheEmptyLedger() {
        var end = Input.End.end(A, EndKind.CLEARED);

        assertThat(end.attempt()).isEqualTo(Option.none());
        assertThat(end.life()).isZero();
        assertThat(step(Option.none(), end)).isInstanceOf(Transition.Unchanged.class);
    }

    /// The AUTHORIZE step carries the dead lives of the ledger (a dead life of a lower life than the entry's).
    @Test
    void authorizeStep_keepsTheDeadLives() {
        var held = DrainLedger.drainLedger(List.of(entryOf(3L, false)), List.of(), List.of(), List.of(deadLife(2L)));
        var started = produce(Option.some(held), Input.Authorize.authorize(A, TOKEN, false, Option.none()));

        assertThat(started.queue().getFirst().started()).as("setup: the step authorized the head").isTrue();
        assertThat(started.deadLives()).containsExactly(deadLife(2L));
    }

    /// The END-marker step carries the dead lives of the ledger.
    @Test
    void endMarkerStep_keepsTheDeadLives() {
        var dead = DrainLedger.drainLedger(List.of(), List.of(), List.of(), List.of(deadLife(2L)));
        var marked = produce(Option.some(dead), Input.End.end(A, EndKind.CLEARED, fresh(), 3L));

        assertThat(marked.endedAttempts()).as("setup: the marker is recorded").hasSize(1);
        assertThat(marked.deadLives()).containsExactly(deadLife(2L));
    }

    /// A step that adds a marker may not change `ends`: here an entry leaves with its end while the attempt of another entry is marked.
    @Test
    void admits_refusesAStepThatAddsAMarkerAndChangesEnds() {
        var entry = entryOf(3L, false);
        var previous = DrainLedger.drainLedger(List.of(entry), List.of());
        var end = endOf(entry, EndCause.TERMINATED, false, 3L);
        var marker = EndedAttempt.endedAttempt(A, fresh(), 3L);
        var endOnly = DrainLedger.drainLedger(List.of(), List.of(end));
        var endAndMarker = DrainLedger.drainLedger(List.of(), List.of(end), List.of(marker));

        assertThat(endOnly.admits(previous)).as("control: the end alone is legal").isTrue();
        assertThat(endAndMarker.admits(previous)).as("the end and a marker in one step").isFalse();
    }

    /// The ledger copies the list it is built from: mutating the argument afterwards does not change it.
    @Test
    void ledgerBuiltFromAMutableList_isNotChangedByMutatingTheList() {
        var lives = new ArrayList<DeadLife>(List.of(deadLife(2L)));
        var ledger = DrainLedger.drainLedger(List.of(), List.of(), List.of(), lives);

        lives.add(DeadLife.deadLife(B, 1L));

        assertThat(ledger.deadLives()).containsExactly(deadLife(2L));
    }

    /// The end a non-terminal-fact transition builds names the life of the entry it ends, never 0.
    @Test
    void endOfAnEntryByAnEnd_namesTheLifeOfTheEntry() {
        var open = produce(Option.none(), acceptAt(3L));
        var left = produce(Option.some(open), Input.End.end(A, EndKind.DEAD));

        assertThat(left.ends()).hasSize(1);
        assertThat(left.ends().getFirst().incarnation()).isEqualTo(3L);
    }

    private static OpenDrain entryOf(long life, boolean started) {
        return OpenDrain.openDrain(A, fresh(), TOKEN, Origin.OPERATOR, started, Option.none(), life);
    }

    private static DeadLife deadLife(long life) {
        return DeadLife.deadLife(A, life);
    }

    private static DrainEnd endOf(OpenDrain entry, EndCause cause, boolean authorized, long life) {
        return DrainEnd.drainEnd(entry.target(), entry.acceptId(), entry.processToken(), cause, authorized, life);
    }
}
