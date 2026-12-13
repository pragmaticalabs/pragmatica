// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Budget;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.EndKind;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Floor;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Input;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.SettleOutcome;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.TargetRole;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Transition;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DrainEnd;
import org.pragmatica.consensus.drain.EndCause;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.drain.ReportedInstance;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #3413 P5b part 2: the rest of the input table (r5 section 2.1), as apply-level reds: AUTHORIZE (with E4 section 0.3's known-token rule),
/// E2a TOKEN_RETIRED, E2b NEW_PROCESS, E3 IDENTITY_REMOVED and E4 TERMINATED, and the apply arms of R1, R4, R6, R7, R9, R14 and F4. A started
/// core entry leaves only through E1, E4 or E5; AUTHORIZE is the only step that starts an entry, and it starts one only with a known token.
/// Every refusal is paired with an accepted control in the same run, so a refusal is the rule's and not a blanket one.
class DrainLedgerTransitionsRowsTest {
    private static final NodeId A = NodeId.nodeId("core-1").unwrap();
    private static final NodeId B = NodeId.nodeId("core-2").unwrap();
    private static final NodeId C = NodeId.nodeId("core-3").unwrap();
    private static final NodeId W = NodeId.nodeId("worker-9").unwrap();
    private static final long T0 = 7L;
    private static final long T1 = 11L;
    private static final long T2 = 22L;
    private static final ReportedInstance INSTANCE = ReportedInstance.reportedInstance("aws", "i-1").unwrap();

    private static final ReportedInstance OTHER_INSTANCE = ReportedInstance.reportedInstance("aws", "i-2").unwrap();

    private static final Budget ROOMY = Budget.budget(Set.of(A,
                                                             B,
                                                             C,
                                                             NodeId.nodeId("core-4").unwrap(),
                                                             NodeId.nodeId("core-5").unwrap(),
                                                             NodeId.nodeId("core-6").unwrap(),
                                                             NodeId.nodeId("core-7").unwrap()),
                                                      Set.of(A,
                                                             B,
                                                             C,
                                                             NodeId.nodeId("core-4").unwrap(),
                                                             NodeId.nodeId("core-5").unwrap(),
                                                             NodeId.nodeId("core-6").unwrap(),
                                                             NodeId.nodeId("core-7").unwrap()));

    private static OpenDrain open(NodeId target, long token, boolean started, Option<ReportedInstance> reported) {
        return OpenDrain.openDrain(target,
                                   AcceptId.acceptId(UUID.randomUUID()),
                                   token,
                                   Origin.OPERATOR,
                                   started,
                                   reported,
                                   0L);
    }

    private static OpenDrain unstarted(NodeId target, long token) {
        return open(target, token, false, Option.none());
    }

    private static OpenDrain started(NodeId target, long token) {
        return open(target, token, true, Option.some(INSTANCE));
    }

    private static DrainLedger ledger(OpenDrain... queue) {
        return DrainLedger.drainLedger(List.of(queue), List.of());
    }

    /// `[A*(T1, INSTANCE), B(T2)]`.
    private static DrainLedger startedAThenB() {
        return ledger(started(A, T1), unstarted(B, T2));
    }

    private static Result<Transition> run(DrainLedger expected, Input input) {
        return DrainLedgerTransitions.apply(Option.some(expected), input);
    }

    private static boolean isUnchanged(Result<Transition> result) {
        return result.unwrap() instanceof Transition.Unchanged;
    }

    private static DrainLedger nextOf(Result<Transition> result) {
        return ((Transition.Next) result.unwrap()).next();
    }

    private static List<NodeId> queueTargets(DrainLedger ledger) {
        return ledger.queue()
                     .stream()
                     .map(OpenDrain::target)
                     .toList();
    }

    private static OpenDrain entryOf(DrainLedger ledger, NodeId target) {
        return ledger.queue()
                     .stream()
                     .filter(entry -> entry.target()
                                           .equals(target))
                     .findFirst()
                     .orElseThrow();
    }

    private static DrainEnd endOf(DrainLedger ledger, NodeId target) {
        return ledger.ends()
                     .stream()
                     .filter(end -> end.target()
                                       .equals(target))
                     .findFirst()
                     .orElseThrow();
    }

    private static Input.Authorize authorize(NodeId target, long incarnation) {
        return Input.Authorize.authorize(target, incarnation, false, Option.some(INSTANCE));
    }

    private static void assertEnded(DrainLedger next, NodeId target, EndCause cause, boolean authorized) {
        assertThat(queueTargets(next)).doesNotContain(target);
        assertThat(endOf(next, target).cause()).isEqualTo(cause);
        assertThat(endOf(next, target).authorized()).isEqualTo(authorized);
    }

    // ---- AUTHORIZE (E4 section 0.3, T5 arms a-c)
    @Test
    void t5a_authorize_ofAnUnstartedHeadWithTokenZero_withIncarnationZero_isUnchanged_andWithIncarnationT1StartsIt() {
        var expected = ledger(unstarted(A, 0L), unstarted(B, T2));

        assertThat(isUnchanged(run(expected, authorize(A, 0L)))).isTrue();
        assertThat(entryOf(nextOf(run(expected, authorize(A, T1))), A).started()).isTrue();
    }

    @Test
    void t5b_authorize_ofAnUnknownTokenHead_adoptsTheIncarnationAsTheProcessToken_andKeepsTheQueue() {
        var expected = ledger(unstarted(A, 0L), unstarted(B, T2));
        var next = nextOf(run(expected, authorize(A, T1)));

        assertThat(entryOf(next, A).started()).isTrue();
        assertThat(entryOf(next, A).processToken()).isEqualTo(T1);
        assertThat(entryOf(next, A).reported()).isEqualTo(Option.some(INSTANCE));
        assertThat(queueTargets(next)).containsExactly(A, B);
        assertThat(entryOf(next, B).started()).isFalse();
        assertThat(next.ends()).isEqualTo(expected.ends());
    }

    @Test
    void t5c_authorize_ofAHeadWithTokenT1_withIncarnationT1_startsItWithTokenT1() {
        var next = nextOf(run(ledger(unstarted(A, T1)), authorize(A, T1)));

        assertThat(entryOf(next, A).started()).isTrue();
        assertThat(entryOf(next, A).processToken()).isEqualTo(T1);
    }

    @Test
    void authorize_withAKnownDifferentIncarnation_isUnchanged_andAnEqualOneStarts() {
        var expected = ledger(unstarted(A, T1), unstarted(B, T2));

        assertThat(isUnchanged(run(expected, authorize(A, T0)))).isTrue();
        assertThat(isUnchanged(run(expected, authorize(A, T1)))).isFalse();
    }

    @Test
    void authorize_carriesTheReportedInstance_orNoneWhenThePongReportsNone() {
        var expected = ledger(unstarted(A, T1));
        var without = nextOf(run(expected,
                                 Input.Authorize.authorize(A, T1, false, Option.none())));

        assertThat(entryOf(without, A).started()).isTrue();
        assertThat(entryOf(without, A).reported()).isEqualTo(Option.none());
        assertThat(entryOf(nextOf(run(expected, authorize(A, T1))), A).reported()).isEqualTo(Option.some(INSTANCE));
    }

    @Test
    void authorize_ofANonHead_ofAnAlreadyStartedHead_andOfAnAbsentTarget_isUnchanged() {
        var expected = ledger(unstarted(A, T1), unstarted(B, T2));

        assertThat(isUnchanged(run(expected, authorize(B, T2)))).isTrue();
        assertThat(isUnchanged(run(startedAThenB(), authorize(A, T1)))).isTrue();
        assertThat(isUnchanged(run(expected, authorize(C, T1)))).isTrue();
        assertThat(isUnchanged(DrainLedgerTransitions.apply(Option.none(), authorize(A, T1)))).isTrue();
    }

    // ---- R4: AUTHORIZE on a DRAINING pong
    @Test
    void r4_authorize_onADrainingPong_isUnchanged_andTheSettledPongThenEndsTheHeadCompleted_notAuthorized() {
        var expected = ledger(unstarted(A, T1), unstarted(B, T2));
        var draining = Input.Authorize.authorize(A, T1, true, Option.some(INSTANCE));

        assertThat(isUnchanged(run(expected, draining))).isTrue();
        assertThat(isUnchanged(run(expected,
                                   Input.Authorize.authorize(A, T1, false, Option.some(INSTANCE))))).isFalse();
        var settled = nextOf(run(expected, Input.Settled.settled(A, T1, SettleOutcome.ALL_ACKED)));

        assertEnded(settled, A, EndCause.COMPLETED, false);
    }

    // ---- R1: DEPARTED racing AUTHORIZE
    @Test
    void r1_departedThenAuthorize_andAuthorizeThenDeparted_leaveExactlyOneOf_startedA_orEndsA() {
        var expected = ledger(unstarted(A, T1), unstarted(B, T2));
        var departed = Input.End.end(A, EndKind.DEPARTED);
        var endFirst = nextOf(run(expected, departed));

        assertEnded(endFirst, A, EndCause.CANCELLED, false);
        assertThat(isUnchanged(run(endFirst, authorize(A, T1)))).isTrue();
        var authorizeFirst = nextOf(run(expected, authorize(A, T1)));

        assertThat(entryOf(authorizeFirst, A).started()).isTrue();
        assertThat(isUnchanged(run(authorizeFirst, departed))).isTrue();
        assertThat(authorizeFirst.ends()).isEmpty();
    }

    // ---- E2a TOKEN_RETIRED / E2b NEW_PROCESS, R6
    @Test
    void e2a_tokenRetired_ofAnUnstartedEntry_atAnyPosition_dequeuesSuperseded_notAuthorized() {
        var head = ledger(unstarted(A, T1), unstarted(B, T2));

        assertEnded(nextOf(run(head, Input.TokenRetired.tokenRetired(A, T1))), A, EndCause.SUPERSEDED, false);
        assertEnded(nextOf(run(startedAThenB(), Input.TokenRetired.tokenRetired(B, T2))), B, EndCause.SUPERSEDED, false);
        assertThat(isUnchanged(run(head, Input.TokenRetired.tokenRetired(C, T1)))).isTrue();
    }

    @Test
    void e2b_newProcess_ofAnUnstartedEntry_withAKnownDifferentToken_dequeuesSuperseded_notAuthorized() {
        var head = ledger(unstarted(A, T1), unstarted(B, T2));

        assertEnded(nextOf(run(head, Input.NewProcess.newProcess(A, T0))), A, EndCause.SUPERSEDED, false);
        assertEnded(nextOf(run(startedAThenB(), Input.NewProcess.newProcess(B, T0))), B, EndCause.SUPERSEDED, false);
    }

    @Test
    void e2b_newProcess_withTheSameOrAnUnknownToken_isUnchanged_onEitherSide() {
        var known = ledger(unstarted(A, T1), unstarted(B, T2));
        var unknown = ledger(unstarted(A, 0L), unstarted(B, T2));

        assertThat(isUnchanged(run(known, Input.NewProcess.newProcess(A, T1)))).isTrue();
        assertThat(isUnchanged(run(known, Input.NewProcess.newProcess(A, 0L)))).isTrue();
        assertThat(isUnchanged(run(unknown, Input.NewProcess.newProcess(A, T0)))).isTrue();
    }

    @Test
    void r6_retirementOfAStartedHeadsToken_isUnchanged_forE2a_andE2b_whileTheUnstartedControlDequeues() {
        var expected = startedAThenB();

        assertThat(isUnchanged(run(expected, Input.TokenRetired.tokenRetired(A, T1)))).isTrue();
        assertThat(isUnchanged(run(expected, Input.TokenRetired.tokenRetired(A, 0L)))).isTrue();
        assertThat(isUnchanged(run(expected, Input.NewProcess.newProcess(A, T0)))).isTrue();
        assertEnded(nextOf(run(ledger(unstarted(A, T1), unstarted(B, T2)), Input.TokenRetired.tokenRetired(A, T1))),
                    A,
                    EndCause.SUPERSEDED,
                    false);
        assertEnded(nextOf(run(ledger(unstarted(A, T1), unstarted(B, T2)), Input.NewProcess.newProcess(A, T0))),
                    A,
                    EndCause.SUPERSEDED,
                    false);
    }

    // ---- R14
    @Test
    void r14_aRetiredUnstartedHead_underARestartedLeader_endsOnAnyEndFact_evenWhenNothingIsRecorded() {
        var expected = ledger(unstarted(A, T0));

        assertEnded(nextOf(run(expected, Input.TokenRetired.tokenRetired(A, 0L))), A, EndCause.SUPERSEDED, false);
        assertThat(nextOf(run(expected, Input.TokenRetired.tokenRetired(A, 0L))).queue()).isEmpty();
        assertEnded(nextOf(run(expected, Input.TokenRetired.tokenRetired(A, T1))), A, EndCause.SUPERSEDED, false);
    }

    // ---- R7
    @Test
    void r7_aStaleTokenAccept_againstAStartedHead_isUnchanged_andAgainstAnUnstartedOneSupersedes() {
        var stale = Input.Accept.accept(A,
                                        T0,
                                        Origin.OPERATOR,
                                        AcceptId.acceptId(UUID.randomUUID()),
                                        TargetRole.CORE,
                                        ROOMY,
                                        Floor.none(),
                                        0L);
        // G37: an ACCEPT against another process's started entry is refused (never answered success); it changes nothing
        assertThat(run(startedAThenB(), stale).fold(DrainLedgerTransitions.Refusal.DuplicateOpenEntry.class::isInstance,
                                                    _ -> false)).isTrue();
        var control = nextOf(run(ledger(unstarted(A, T1), unstarted(B, T2)), stale));

        assertThat(endOf(control, A).cause()).isEqualTo(EndCause.SUPERSEDED);
        assertThat(endOf(control, A).authorized()).isFalse();
        assertThat(queueTargets(control)).containsExactly(B, A);
    }

    // ---- R9
    @Test
    void r9_aSettledSelfDrainedQueuedEntry_isNotAuthorized_andTheStartedHeadsLaterSettledIs_bothKeptInEnds() {
        var afterB = nextOf(run(startedAThenB(), Input.Settled.settled(B, T2, SettleOutcome.ALL_ACKED)));

        assertEnded(afterB, B, EndCause.COMPLETED, false);
        assertThat(queueTargets(afterB)).containsExactly(A);
        var afterA = nextOf(run(afterB, Input.Settled.settled(A, T1, SettleOutcome.ALL_ACKED)));

        assertEnded(afterA, A, EndCause.COMPLETED, true);
        assertThat(afterA.ends()).extracting(DrainEnd::target).containsExactlyInAnyOrder(A, B);
        assertThat(endOf(afterA, B).authorized()).isFalse();
        assertThat(endOf(afterA, B).cause()).isEqualTo(EndCause.COMPLETED);
    }

    // ---- F4
    @Test
    void f4_aKnownDifferentPong_endsAnUnstartedHead_asCancelled_notAuthorized_andNeverAStartedOne() {
        var expected = ledger(unstarted(A, T0));
        var next = nextOf(run(expected, Input.End.end(A, EndKind.INCARNATION_CHANGED)));

        assertThat(next.queue()).isEmpty();
        assertEnded(next, A, EndCause.CANCELLED, false);
        assertThat(isUnchanged(run(startedAThenB(), Input.End.end(A, EndKind.INCARNATION_CHANGED)))).isTrue();
    }

    // ---- G27: a withdrawal END ends only its issuer's entry (#2315: the manager's clear never ends an operator's drain)
    private static OpenDrain unstartedBy(NodeId target, long token, Origin origin) {
        return OpenDrain.openDrain(target,
                                   AcceptId.acceptId(UUID.randomUUID()),
                                   token,
                                   origin,
                                   false,
                                   Option.none(),
                                   0L);
    }

    @Test
    void g27_clearedFromTheManager_leavesAnOperatorsUnstartedEntryOpen() {
        var expected = ledger(unstartedBy(A, T1, Origin.OPERATOR));

        assertThat(isUnchanged(run(expected, Input.End.end(A, EndKind.CLEARED)))).isTrue();
    }

    @Test
    void g27_clearedFromTheManager_endsTheManagersOwnUnstartedEntry() {
        var entry = unstartedBy(A, T1, Origin.MANAGER);
        var expected = ledger(entry);

        assertEnded(nextOf(run(expected,
                               Input.End.end(A, EndKind.CLEARED, entry.acceptId(), 0L))),
                    A,
                    EndCause.CANCELLED,
                    false);
    }

    /// G35 E1: an end names the attempt it ends; the manager's entry another attempt opened stays.
    @Test
    void g35_clearedNamingAnotherAttempt_leavesTheManagersUnstartedEntryOpen() {
        var expected = ledger(unstartedBy(A, T1, Origin.MANAGER));
        var another = AcceptId.acceptId(UUID.randomUUID());
        var result = run(expected, Input.End.end(A, EndKind.CLEARED, another, 0L));
        // G39.2a: the END of another attempt finds nothing to end and records an end naming that attempt; the manager's entry stays queued
        assertThat(queueTargets(nextOf(result))).containsExactly(A);
        assertThat(nextOf(result).queue()).isEqualTo(expected.queue());
    }

    /// G35 E1: a withdrawal that names no attempt ends nothing.
    @Test
    void g35_clearedNamingNoAttempt_leavesTheManagersUnstartedEntryOpen() {
        var expected = ledger(unstartedBy(A, T1, Origin.MANAGER));

        assertThat(isUnchanged(run(expected, Input.End.end(A, EndKind.CLEARED)))).isTrue();
    }

    /// G35 E1: a fact kind is a fact about the node, whichever attempt opened the entry.
    @Test
    void g35_aFactKindNamingAnotherAttempt_stillEndsTheEntry() {
        var expected = ledger(unstartedBy(A, T1, Origin.MANAGER));
        var another = AcceptId.acceptId(UUID.randomUUID());

        assertEnded(nextOf(run(expected, Input.End.end(A, EndKind.DEAD, another, 0L))), A, EndCause.CANCELLED, false);
    }

    @Test
    void g27_aFactKind_endsAnOperatorsUnstartedEntry() {
        var expected = ledger(unstartedBy(A, T1, Origin.OPERATOR));

        assertEnded(nextOf(run(expected, Input.End.end(A, EndKind.DEPARTED))), A, EndCause.CANCELLED, false);
    }

    @Test
    void g27_aFactKind_endsTheManagersUnstartedEntryToo() {
        var expected = ledger(unstartedBy(A, T1, Origin.MANAGER));

        assertEnded(nextOf(run(expected, Input.End.end(A, EndKind.DEPARTED))), A, EndCause.CANCELLED, false);
    }

    // ---- E3 IDENTITY_REMOVED
    @Test
    void e3_identityRemoved_ofAStartedWorker_dequeuesCancelled_authorized() {
        var expected = ledger(started(W, T1), unstarted(B, T2));
        var next = nextOf(run(expected, Input.IdentityRemoved.identityRemoved(W, TargetRole.WORKER)));

        assertEnded(next, W, EndCause.CANCELLED, true);
        assertThat(queueTargets(next)).containsExactly(B);
    }

    @Test
    void e3_identityRemoved_ofACoreTarget_ofAnUnstartedWorker_andOfAnAbsentOne_isUnchanged() {
        assertThat(isUnchanged(run(startedAThenB(), Input.IdentityRemoved.identityRemoved(A, TargetRole.CORE)))).isTrue();
        assertThat(isUnchanged(run(ledger(unstarted(W, T1)), Input.IdentityRemoved.identityRemoved(W, TargetRole.WORKER)))).isTrue();
        assertThat(isUnchanged(run(startedAThenB(), Input.IdentityRemoved.identityRemoved(W, TargetRole.WORKER)))).isTrue();
    }

    // ---- E4 TERMINATED, T4
    @Test
    void e4_terminated_ofAStartedEntry_withItsTokenAndItsReportedInstance_dequeuesTerminated_authorized() {
        var next = nextOf(run(startedAThenB(), Input.Terminated.terminated(A, T1, INSTANCE)));

        assertEnded(next, A, EndCause.TERMINATED, true);
        assertThat(endOf(next, A).processToken()).isEqualTo(T1);
        assertThat(queueTargets(next)).containsExactly(B);
    }

    @Test
    void e4_terminated_withAnotherToken_anotherInstance_noReportedOnTheEntry_orAnUnstartedEntry_isUnchanged() {
        assertThat(isUnchanged(run(startedAThenB(), Input.Terminated.terminated(A, T2, INSTANCE)))).isTrue();
        assertThat(isUnchanged(run(startedAThenB(), Input.Terminated.terminated(A, T1, OTHER_INSTANCE)))).isTrue();
        assertThat(isUnchanged(run(ledger(open(A, T1, true, Option.none())),
                                   Input.Terminated.terminated(A, T1, INSTANCE)))).isTrue();
        assertThat(isUnchanged(run(ledger(open(A, T1, false, Option.some(INSTANCE))),
                                   Input.Terminated.terminated(A, T1, INSTANCE)))).isTrue();
        assertThat(isUnchanged(run(startedAThenB(), Input.Terminated.terminated(C, T1, INSTANCE)))).isTrue();
    }

    @Test
    void t4_terminated_withTokenZero_onAHandBuiltStartedEntryWithTokenZero_isUnchanged_andTheSameWithTokenT1Ends() {
        var handBuilt = ledger(open(A, 0L, true, Option.some(INSTANCE)));

        assertThat(isUnchanged(run(handBuilt, Input.Terminated.terminated(A, 0L, INSTANCE)))).isTrue();
        assertThat(isUnchanged(run(ledger(started(A, T1)), Input.Terminated.terminated(A, T1, INSTANCE)))).isFalse();
    }

    // ---- the invariant: a started core entry leaves only through E1, E4 or E5
    @Test
    void aStartedCoreEntry_leavesOnlyThroughE1E4E5_andNoOtherInputKindMovesIt() {
        var expected = startedAThenB();
        var inert = new ArrayList<Input>();
        // G37: an ACCEPT against the started entry is refused (never answered success), so it moves nothing either
        assertThat(run(expected,
                       Input.Accept.accept(A,
                                           T0,
                                           Origin.OPERATOR,
                                           AcceptId.acceptId(UUID.randomUUID()),
                                           TargetRole.CORE,
                                           ROOMY,
                                           Floor.none(),
                                           0L)).fold(DrainLedgerTransitions.Refusal.DuplicateOpenEntry.class::isInstance,
                                                     _ -> false)).isTrue();
        inert.add(authorize(A, T1));
        inert.add(Input.TokenRetired.tokenRetired(A, T1));
        inert.add(Input.NewProcess.newProcess(A, T0));
        inert.add(Input.IdentityRemoved.identityRemoved(A, TargetRole.CORE));
        for (var kind : EndKind.values()) {
            inert.add(Input.End.end(A, kind));
        }

        for (var input : inert) {
            assertThat(isUnchanged(run(expected, input))).as("%s", input).isTrue();
        }

        for (var leaving : List.<Input> of(Input.Settled.settled(A, T1, SettleOutcome.ALL_ACKED),
                                           attestedEntry(expected, A),
                                           Input.Terminated.terminated(A, T1, INSTANCE))) {
            assertThat(queueTargets(nextOf(run(expected, leaving)))).as("%s", leaving).containsExactly(B);
        }
    }

    // ---- T5 arm (d): started => processToken != 0, over random sequences of every input kind
    /// The E5 statement about the open entry of `target` in `ledger` (a statement about no entry when none is open: the target's own attempt, never an entry's).
    private static Input.Attested attestedEntry(DrainLedger ledger, NodeId target) {
        return ledger.queue()
                     .stream()
                     .filter(entry -> entry.target().equals(target))
                     .findFirst()
                     .map(entry -> Input.Attested.attested(target, entry.acceptId(), entry.processToken()))
                     .orElseGet(() -> Input.Attested.attested(target, AcceptId.acceptId(UUID.randomUUID()), 0L));
    }

    private static Input randomInput(Random random, DrainLedger current) {
        var target = List.of(A, B, C, W).get(random.nextInt(4));
        var token = new long[]{0L, T0, T1, T2}[random.nextInt(4)];
        var role = target.equals(W)
                   ? TargetRole.WORKER
                   : TargetRole.CORE;

        return switch (random.nextInt(10)) {
            case 0 -> Input.Accept.accept(target,
                                          token,
                                          Origin.OPERATOR,
                                          AcceptId.acceptId(UUID.randomUUID()),
                                          role,
                                          ROOMY,
                                          Floor.none(),
                                          0L);
            case 1, 2 -> Input.Authorize.authorize(target,
                                                   token,
                                                   random.nextInt(5) == 0,
                                                   random.nextBoolean()
                                                   ? Option.some(INSTANCE)
                                                   : Option.none());
            case 3 -> Input.Settled.settled(target, token, SettleOutcome.ALL_ACKED);
            case 4 -> attestedEntry(current, target);
            case 5 -> Input.End.end(target,
                                    EndKind.values() [random.nextInt(EndKind.values().length)]);
            case 6 -> Input.TokenRetired.tokenRetired(target, token);
            case 7 -> Input.NewProcess.newProcess(target, token);
            case 8 -> Input.IdentityRemoved.identityRemoved(target, role);
            default -> Input.Terminated.terminated(target, token, INSTANCE);
        };
    }

    private static DrainLedger stepped(DrainLedger current, Input input) {
        return run(current, input).fold(_ -> current,
                                        transition -> transition instanceof Transition.Next next
                                                      ? next.next()
                                                      : current);
    }

    private static boolean hasTerminatedEnd(DrainLedger ledger) {
        return ledger.ends()
                     .stream()
                     .anyMatch(end -> end.cause() == EndCause.TERMINATED);
    }

    @Test
    void t5d_everyLedgerValue_reachedByAnySequenceOfInputs_satisfies_startedImpliesAKnownToken() {
        var random = new Random(3413L);
        var startedSeen = 0;
        var terminatedSeen = 0;

        for (var sequence = 0; sequence < 300; sequence++) {
            var current = DrainLedger.drainLedger(List.of(), List.of());

            for (var step = 0; step < 40; step++) {
                current = stepped(current, randomInput(random, current));
                for (var entry : current.queue()) {
                    assertThat(!entry.started() || entry.processToken() != 0L).as("%s", current).isTrue();
                    startedSeen += entry.started()
                                   ? 1
                                   : 0;
                }

                terminatedSeen += hasTerminatedEnd(current)
                                  ? 1
                                  : 0;
            }
        }

        assertThat(startedSeen).as("the control: AUTHORIZE did start entries").isPositive();
        assertThat(terminatedSeen).as("the control: E4 did end entries").isPositive();
    }
}
