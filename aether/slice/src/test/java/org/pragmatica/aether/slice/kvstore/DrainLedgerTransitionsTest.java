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
import org.pragmatica.consensus.drain.DrainEnd;
import org.pragmatica.consensus.drain.DrainView;
import org.pragmatica.consensus.drain.EndCause;
import org.pragmatica.consensus.drain.EndedAttempt;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.drain.ReportedInstance;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #3413 P5b part 1, r3 Enforcer 3: the legality of a ledger step is the one pure function `apply(expected, input) -> Result<Transition>`.
/// These reds pin ACCEPT, E1 SETTLED, E5 ATTESTED and END (r5 section 2.1) and the invariant that a started core entry leaves only through
/// E1, E4 or E5. Every refusal is paired with an accepted control in the same run, so a refusal is the rule's and not a blanket one.
class DrainLedgerTransitionsTest {
    private static final NodeId A = NodeId.nodeId("core-1").unwrap();
    private static final NodeId B = NodeId.nodeId("core-2").unwrap();
    private static final NodeId C = NodeId.nodeId("core-3").unwrap();
    private static final NodeId W = NodeId.nodeId("worker-9").unwrap();
    private static final long TOKEN_A = 11L;
    private static final long TOKEN_B = 22L;
    private static final long OTHER = 99L;
    private static final NodeId D = NodeId.nodeId("core-4").unwrap();
    private static final NodeId E = NodeId.nodeId("core-5").unwrap();
    private static final NodeId F = NodeId.nodeId("core-6").unwrap();
    private static final NodeId G = NodeId.nodeId("core-7").unwrap();
    private static final Budget ALL_THREE = Budget.budget(Set.of(A, B, C), Set.of(A, B, C));

    /// Seven counted voters: a majority of four stays after any two queued targets and one more accepted (r3 Budget).
    private static final Budget ROOMY = Budget.budget(Set.of(A, B, C, D, E, F, G), Set.of(A, B, C, D, E, F, G));

    private static OpenDrain open(NodeId target, long token, boolean started) {
        return OpenDrain.openDrain(target,
                                   AcceptId.acceptId(UUID.randomUUID()),
                                   token,
                                   Origin.OPERATOR,
                                   started,
                                   Option.none(),
                                   0L);
    }

    private static DrainEnd ended(NodeId target, EndCause cause) {
        return DrainEnd.drainEnd(target,
                                 AcceptId.acceptId(UUID.randomUUID()),
                                 1L,
                                 cause,
                                 false,
                                 0L);
    }

    private static DrainLedger ledger(List<OpenDrain> queue, List<DrainEnd> ends) {
        return DrainLedger.drainLedger(queue, ends);
    }

    /// An unstarted entry of `origin`: a withdrawal kind ends only an entry of its issuer's origin (G27).
    private static OpenDrain openBy(NodeId target, long token, Origin origin) {
        return OpenDrain.openDrain(target,
                                   AcceptId.acceptId(UUID.randomUUID()),
                                   token,
                                   origin,
                                   false,
                                   Option.none(),
                                   0L);
    }

    private static DrainLedger startedAThenB() {
        return ledger(List.of(open(A, TOKEN_A, true), open(B, TOKEN_B, false)), List.of());
    }

    private static Input.Accept accept(NodeId target, long token, TargetRole role, Budget budget) {
        return Input.Accept.accept(target,
                                   token,
                                   Origin.OPERATOR,
                                   AcceptId.acceptId(UUID.randomUUID()),
                                   role,
                                   budget,
                                   Floor.none(),
                                   0L);
    }

    private static Input.Accept acceptOf(NodeId target, AcceptId id) {
        return Input.Accept.accept(target, TOKEN_A, Origin.MANAGER, id, TargetRole.WORKER, ALL_THREE, Floor.none(), 0L);
    }

    private static Result<Transition> run(DrainLedger expected, Input input) {
        return DrainLedgerTransitions.apply(Option.some(expected), input);
    }

    private static DrainLedger nextOf(Result<Transition> result) {
        return ((Transition.Next) result.unwrap()).next();
    }

    private static boolean refusedWith(Result<Transition> result, Class<? extends Refusal> type) {
        return result.fold(type::isInstance, _ -> false);
    }

    private static boolean isUnchanged(Result<Transition> result) {
        return result.unwrap() instanceof Transition.Unchanged;
    }

    private static List<DrainEnd> endsAfter(Result<Transition> result, DrainLedger expected) {
        var added = new ArrayList<>(nextOf(result).ends());

        added.removeAll(expected.ends());

        return added;
    }

    // ---- ACCEPT
    @Test
    void accept_onNoLedger_appendsAnUnstartedEntry() {
        var result = DrainLedgerTransitions.apply(Option.none(), accept(A, TOKEN_A, TargetRole.CORE, ALL_THREE));
        var queue = nextOf(result).queue();

        assertThat(queue).hasSize(1);
        assertThat(queue.getFirst().target()).isEqualTo(A);
        assertThat(queue.getFirst().processToken()).isEqualTo(TOKEN_A);
        assertThat(queue.getFirst().started()).isFalse();
    }

    @Test
    void accept_ofADuplicateWithTheSameToken_isRefused_andOfAnotherTargetIsAccepted() {
        var expected = ledger(List.of(open(A, TOKEN_A, false)), List.of());
        var duplicate = run(expected, accept(A, TOKEN_A, TargetRole.CORE, ALL_THREE));
        var control = run(expected, accept(B, TOKEN_B, TargetRole.CORE, ROOMY));

        assertThat(duplicate.isFailure()).isTrue();
        assertThat(refusedWith(duplicate, Refusal.DuplicateOpenEntry.class)).isTrue();
        assertThat(nextOf(control).queue()).hasSize(2);
    }

    @Test
    void accept_ofADuplicateWithAnUnknownToken_isRefused_onEitherSide() {
        var knownEntry = ledger(List.of(open(A, TOKEN_A, false)), List.of());
        var unknownEntry = ledger(List.of(open(A, 0L, false)), List.of());

        assertThat(run(knownEntry, accept(A, 0L, TargetRole.CORE, ALL_THREE)).isFailure()).isTrue();
        assertThat(run(unknownEntry, accept(A, TOKEN_A, TargetRole.CORE, ALL_THREE)).isFailure()).isTrue();
    }

    @Test
    void accept_ofAStartedEntryDuplicate_isRefused() {
        var expected = ledger(List.of(open(A, TOKEN_A, true)), List.of());

        assertThat(run(expected, accept(A, TOKEN_A, TargetRole.CORE, ALL_THREE)).isFailure()).isTrue();
    }

    @Test
    void accept_withAKnownDifferentToken_supersedesAnUnstartedEntry() {
        var expected = ledger(List.of(open(A, TOKEN_A, false), open(B, TOKEN_B, false)), List.of());
        var result = run(expected, accept(A, OTHER, TargetRole.CORE, ROOMY));
        var next = nextOf(result);

        assertThat(next.queue()).extracting(OpenDrain::target).containsExactly(B, A);
        assertThat(next.queue().getLast().processToken()).isEqualTo(OTHER);
        assertThat(next.queue().getLast().started()).isFalse();
        assertThat(endsAfter(result, expected)).singleElement()
                  .satisfies(end -> {
                                 assertThat(end.target()).isEqualTo(A);
                                 assertThat(end.cause()).isEqualTo(EndCause.SUPERSEDED);
                                 assertThat(end.authorized()).isFalse();
                                 assertThat(end.processToken()).isEqualTo(TOKEN_A);
                             });
    }

    /// G37 (premise changed: the ACCEPT used to stay, and the writer answered it from its read): a started entry of another process is another
    /// attempt's, and the request is refused, never answered success.
    @Test
    void accept_withAKnownDifferentToken_onAStartedEntry_isRefused() {
        var expected = startedAThenB();
        var result = run(expected, accept(A, OTHER, TargetRole.CORE, ALL_THREE));

        assertThat(refusedWith(result, Refusal.DuplicateOpenEntry.class)).isTrue();
    }

    /// G37: the same attempt asking again (an equal AcceptId, a known equal token, the same origin) is a replay: a step that commits the ledger
    /// as it is, so its answer rests on a compare-and-set over the entry it found.
    @Test
    void accept_withTheEqualAcceptId_ofAnOpenEntry_isAReplay_theLedgerUnchanged() {
        var entry = open(A, TOKEN_A, false);
        var expected = ledger(List.of(entry), List.of());
        var result = run(expected, acceptOf(entry, TOKEN_A));

        assertThat(nextOf(result)).isEqualTo(expected);
    }

    /// G37: the equal AcceptId does not replay when the token or the origin differs (the token is the authorization, the origin the issuer).
    @Test
    void accept_withTheEqualAcceptId_butAnotherOriginOrAnUnknownToken_isRefused() {
        var entry = open(A, TOKEN_A, false);
        var expected = ledger(List.of(entry), List.of());
        var otherOrigin = Input.Accept.accept(A,
                                              TOKEN_A,
                                              Origin.MANAGER,
                                              entry.acceptId(),
                                              TargetRole.CORE,
                                              ALL_THREE,
                                              Floor.none(),
                                              0L);

        assertThat(refusedWith(run(expected, otherOrigin),
                               Refusal.DuplicateOpenEntry.class)).as("another origin")
                  .isTrue();
        assertThat(refusedWith(run(expected,
                                   acceptOf(entry, 0L)),
                               Refusal.DuplicateOpenEntry.class)).as("an unknown token")
                  .isTrue();
    }

    private static Input.Accept acceptOf(OpenDrain entry, long token) {
        return Input.Accept.accept(entry.target(),
                                   token,
                                   entry.origin(),
                                   entry.acceptId(),
                                   TargetRole.CORE,
                                   ALL_THREE,
                                   Floor.none(),
                                   0L);
    }

    @Test
    void accept_neverDequeuesAStartedCoreEntry() {
        var expected = startedAThenB();
        var next = nextOf(run(expected, accept(C, 33L, TargetRole.CORE, ROOMY)));

        assertThat(next.queue()).extracting(OpenDrain::target).containsExactly(A, B, C);
        assertThat(next.queue().getFirst().started()).isTrue();
    }

    @Test
    void accept_ofACoreTarget_whoseBudgetDoesNotHold_isRefused_andWhenItHoldsIsAccepted() {
        // voters {A,B,C}: a drain of C leaves {A,B} = 2 >= 3/2+1; with B already queued only {A} = 1 remains.
        var queuedB = ledger(List.of(open(B, TOKEN_B, false)), List.of());
        var refused = run(queuedB, accept(C, 33L, TargetRole.CORE, ALL_THREE));
        var held = DrainLedgerTransitions.apply(Option.none(), accept(C, 33L, TargetRole.CORE, ALL_THREE));

        assertThat(refused.isFailure()).isTrue();
        assertThat(refusedWith(refused, Refusal.BudgetNotHeld.class)).isTrue();
        assertThat(nextOf(held).queue()).hasSize(1);
    }

    @Test
    void accept_ofACoreTarget_doesNotCountItsOwnVoterNorACountedNonVoter() {
        var notVoters = Budget.budget(Set.of(A, B, C), Set.of(A, W));

        assertThat(DrainLedgerTransitions.apply(Option.none(), accept(C, 33L, TargetRole.CORE, notVoters)).isFailure()).isTrue();
    }

    @Test
    void accept_ofAWorker_skipsTheBudget() {
        var failing = Budget.budget(Set.of(A, B, C), Set.of());
        var expected = ledger(List.of(open(B, TOKEN_B, false)), List.of());
        var worker = run(expected, accept(W, 44L, TargetRole.WORKER, failing));
        var core = run(expected, accept(C, 33L, TargetRole.CORE, failing));

        assertThat(nextOf(worker).queue()).extracting(OpenDrain::target).containsExactly(B, W);
        assertThat(core.isFailure()).isTrue();
    }

    /// G30 F3: no installed voters is no electorate to protect, and the budget fails closed (the route's former 409 with missing authority).
    /// The control, the same target under an installed electorate, is accepted.
    @Test
    void accept_ofACoreTarget_withNoInstalledVoters_isRefused_andWithThemIsAccepted() {
        var noElectorate = Budget.budget(Set.of(), Set.of(A, B, C));
        var refused = DrainLedgerTransitions.apply(Option.none(), accept(C, 33L, TargetRole.CORE, noElectorate));
        var held = DrainLedgerTransitions.apply(Option.none(), accept(C, 33L, TargetRole.CORE, ALL_THREE));

        assertThat(refusedWith(refused, Refusal.BudgetNotHeld.class)).isTrue();
        assertThat(nextOf(held).queue()).hasSize(1);
    }

    /// A queued worker carries no consensus weight, so it does not deflate a core's budget; a queued core does (the control).
    @Test
    void accept_ofACoreTarget_isNotDeflatedByAQueuedWorker() {
        var queuedWorker = ledger(List.of(open(W, 44L, false)), List.of());
        var queuedCore = ledger(List.of(open(B, TOKEN_B, false)), List.of());
        var core = accept(C, 33L, TargetRole.CORE, ALL_THREE);

        assertThat(nextOf(run(queuedWorker, core)).queue()).extracting(OpenDrain::target).containsExactly(W, C);
        assertThat(refusedWith(run(queuedCore, core), Refusal.BudgetNotHeld.class)).isTrue();
    }

    /// The reported repro: on five cores and four workers, accepting every worker in turn never trips the budget, and the queued workers
    /// leave the first core's drain admitted.
    @Test
    void accept_ofSequentialWorkers_neverTripsTheBudget_onFiveCoresAndFourWorkers() {
        var cores = Set.of(A, B, C, D, E);
        var budget = Budget.budget(cores, cores);
        var current = ledger(List.of(), List.of());

        for (var index = 1; index <= 4; index++) {
            current = nextOf(run(current,
                                 accept(NodeId.nodeId("worker-" + index).unwrap(),
                                        50L + index,
                                        TargetRole.WORKER,
                                        budget)));
        }

        assertThat(current.queue()).hasSize(4);
        assertThat(nextOf(run(current, accept(A, 33L, TargetRole.CORE, budget))).queue()).hasSize(5);
    }

    // ---- E1 SETTLED
    @Test
    void settled_atTheStartedHead_endsCompleted_authorized() {
        var expected = startedAThenB();
        var result = run(expected, Input.Settled.settled(A, TOKEN_A, SettleOutcome.ALL_ACKED));
        var next = nextOf(result);

        assertThat(next.queue()).extracting(OpenDrain::target).containsExactly(B);
        assertThat(endsAfter(result, expected)).singleElement()
                  .satisfies(end -> {
                                 assertThat(end.target()).isEqualTo(A);
                                 assertThat(end.cause()).isEqualTo(EndCause.COMPLETED);
                                 assertThat(end.authorized()).isTrue();
                                 assertThat(end.processToken()).isEqualTo(TOKEN_A);
                             });
    }

    @Test
    void settled_atANonHeadPosition_endsCompleted_notAuthorized_andKeepsTheStartedHead() {
        var expected = startedAThenB();
        var result = run(expected, Input.Settled.settled(B, TOKEN_B, SettleOutcome.ALL_ACKED));
        var next = nextOf(result);

        assertThat(next.queue()).extracting(OpenDrain::target).containsExactly(A);
        assertThat(next.queue().getFirst().started()).isTrue();
        assertThat(endsAfter(result, expected)).singleElement()
                  .satisfies(end -> {
                                 assertThat(end.cause()).isEqualTo(EndCause.COMPLETED);
                                 assertThat(end.authorized()).isFalse();
                             });
    }

    /// #3980 D2. Mutation: `settle` ignores the outcome (always `COMPLETED`), or `DrainEndTable` lacks the at-risk rows.
    @Test
    void settled_dataAtRisk_atTheStartedHead_endsAtRisk_authorized_andTheLedgerAdmitsIt() {
        var expected = startedAThenB();
        var result = run(expected, Input.Settled.settled(A, TOKEN_A, SettleOutcome.DATA_AT_RISK));

        assertThat(endsAfter(result, expected)).singleElement()
                  .satisfies(end -> {
                                 assertThat(end.cause()).isEqualTo(EndCause.COMPLETED_WITH_DATA_AT_RISK);
                                 assertThat(end.authorized()).isTrue();
                             });
        assertThat(nextOf(result).admits(expected)).isTrue();
    }

    @Test
    void settled_dataAtRisk_atANonHeadPosition_endsAtRisk_notAuthorized_andTheLedgerAdmitsIt() {
        var expected = startedAThenB();
        var result = run(expected, Input.Settled.settled(B, TOKEN_B, SettleOutcome.DATA_AT_RISK));

        assertThat(endsAfter(result, expected)).singleElement()
                  .satisfies(end -> {
                                 assertThat(end.cause()).isEqualTo(EndCause.COMPLETED_WITH_DATA_AT_RISK);
                                 assertThat(end.authorized()).isFalse();
                             });
        assertThat(nextOf(result).admits(expected)).isTrue();
    }

    @Test
    void settleOutcome_everyOutcomeNamesItsCause() {
        assertThat(SettleOutcome.ALL_ACKED.cause()).isEqualTo(EndCause.COMPLETED);
        assertThat(SettleOutcome.DATA_AT_RISK.cause()).isEqualTo(EndCause.COMPLETED_WITH_DATA_AT_RISK);
    }

    @Test
    void settled_withAKnownDifferentIncarnation_isUnchanged_andAnUnknownOrEqualOneDequeues() {
        var expected = startedAThenB();

        assertThat(isUnchanged(run(expected, Input.Settled.settled(A, OTHER, SettleOutcome.ALL_ACKED)))).isTrue();
        assertThat(nextOf(run(expected, Input.Settled.settled(A, 0L, SettleOutcome.ALL_ACKED))).queue()).hasSize(1);
        assertThat(nextOf(run(expected, Input.Settled.settled(A, TOKEN_A, SettleOutcome.ALL_ACKED))).queue()).hasSize(1);
    }

    @Test
    void settled_ofATargetWithNoOpenEntry_isUnchanged() {
        assertThat(isUnchanged(run(startedAThenB(), Input.Settled.settled(C, 33L, SettleOutcome.ALL_ACKED)))).isTrue();
        assertThat(isUnchanged(DrainLedgerTransitions.apply(Option.none(), Input.Settled.settled(A, TOKEN_A, SettleOutcome.ALL_ACKED)))).isTrue();
    }

    @Test
    void settled_replacesAnEarlierEndOfTheSameTarget_soTheLedgerStaysValid() {
        var expected = ledger(List.of(open(A, TOKEN_A, true)),
                              List.of(ended(A, EndCause.CANCELLED), ended(B, EndCause.COMPLETED)));
        var next = nextOf(run(expected, Input.Settled.settled(A, TOKEN_A, SettleOutcome.ALL_ACKED)));

        assertThat(next.ends()).extracting(DrainEnd::target).containsExactlyInAnyOrder(A, B);
        assertThat(next.ends()).filteredOn(end -> end.target()
                                                     .equals(A))
                  .singleElement()
                  .extracting(DrainEnd::cause)
                  .isEqualTo(EndCause.COMPLETED);
    }

    // ---- E5 ATTESTED
    @Test
    void attested_atTheStartedHead_endsAttested_authorized() {
        var expected = startedAThenB();
        var result = run(expected, attestedEntry(expected, A));

        assertThat(nextOf(result).queue()).extracting(OpenDrain::target).containsExactly(B);
        assertThat(endsAfter(result, expected)).singleElement()
                  .satisfies(end -> {
                                 assertThat(end.cause()).isEqualTo(EndCause.ATTESTED);
                                 assertThat(end.authorized()).isTrue();
                             });
    }

    @Test
    void attested_atAnUnstartedPosition_endsAttested_notAuthorized_andOfAnAbsentTargetIsUnchanged() {
        var expected = startedAThenB();
        var result = run(expected, attestedEntry(expected, B));

        assertThat(endsAfter(result, expected)).singleElement()
                  .satisfies(end -> {
                                 assertThat(end.cause()).isEqualTo(EndCause.ATTESTED);
                                 assertThat(end.authorized()).isFalse();
                             });
        assertThat(isUnchanged(run(expected, Input.Attested.attested(C, AcceptId.acceptId(UUID.randomUUID()), TOKEN_A)))).isTrue();
    }

    /// P14c (v3898 F3): the statement names the entry it was made about. E1 of A ends and E2 of A opens (another attempt, the SAME process token): the
    /// statement about E1 is refused and E2 stays open.
    @Test
    void attested_namingAnEntryOfAnotherAttempt_isRefused_andTheOpenEntryStays() {
        var expected = startedAThenB();
        var e1 = attestedEntry(expected, A);
        var e2Open = nextOf(run(nextOf(run(expected, Input.Settled.settled(A, TOKEN_A, SettleOutcome.ALL_ACKED))), accept(A, TOKEN_A, TargetRole.WORKER, ALL_THREE)));

        assertThat(refusedWith(run(e2Open, e1), Refusal.EntryReplaced.class)).isTrue();
        assertThat(e2Open.queue()).extracting(OpenDrain::target).contains(A);
    }

    /// The same attempt under another process (a known different token) is another statement too: both halves of the identity are compared.
    @Test
    void attested_namingTheSameAttemptOfAnotherProcess_isRefused() {
        var expected = startedAThenB();
        var entry = entryOf(expected, A);
        var other = Input.Attested.attested(A, entry.acceptId(), OTHER);

        assertThat(refusedWith(run(expected, other), Refusal.EntryReplaced.class)).isTrue();
    }

    /// The statement of an entry that is still the open one is not refused: the control of the two refusals above.
    @Test
    void attested_namingTheOpenEntry_isNotRefused() {
        var expected = startedAThenB();
        var entry = entryOf(expected, A);

        assertThat(run(expected, Input.Attested.attested(A, entry.acceptId(), entry.processToken())).isSuccess()).isTrue();
    }

    private static OpenDrain entryOf(DrainLedger ledger, NodeId target) {
        return ledger.queue()
                     .stream()
                     .filter(entry -> entry.target().equals(target))
                     .findFirst()
                     .orElseThrow();
    }

    private static Input.Attested attestedEntry(DrainLedger ledger, NodeId target) {
        var entry = entryOf(ledger, target);

        return Input.Attested.attested(target, entry.acceptId(), entry.processToken());
    }

    // ---- END
    @Test
    void end_ofAnUnstartedEntry_dequeuesCancelled_forEveryKind() {
        for (var kind : EndKind.values()) {
            var entryB = openBy(B,
                                TOKEN_B,
                                kind.withdrawnBy().or(Origin.OPERATOR));
            var expected = ledger(List.of(open(A, TOKEN_A, true), entryB), List.of());
            var result = run(expected,
                             Input.End.end(B, kind, entryB.acceptId(), 0L));

            assertThat(nextOf(result).queue()).as("kind %s", kind).extracting(OpenDrain::target).containsExactly(A);
            assertThat(endsAfter(result, expected)).as("kind %s", kind)
                      .singleElement()
                      .satisfies(end -> {
                                     assertThat(end.target()).isEqualTo(B);
                                     assertThat(end.cause()).isEqualTo(EndCause.CANCELLED);
                                     assertThat(end.authorized()).isFalse();
                                 });
        }
    }

    @Test
    void end_ofAStartedCoreEntry_isUnchanged_forEveryKind() {
        for (var kind : EndKind.values()) {
            assertThat(isUnchanged(run(startedAThenB(), Input.End.end(A, kind)))).as("kind %s", kind).isTrue();
        }
    }

    @Test
    void end_ofAbsentTarget_isUnchanged() {
        assertThat(isUnchanged(run(startedAThenB(), Input.End.end(C, EndKind.DEAD)))).isTrue();
    }

    /// G39.2a, G40: an END(id) that finds nothing records the marker of the target naming id (in `endedAttempts`, never in `ends`); the same END
    /// again changes nothing; an END naming another id replaces the marker (one marker per target).
    @Test
    void end_namingAnAttemptNoEntryCarries_recordsAMarkerOnce_perTarget_andNoEnd() {
        var id = AcceptId.acceptId(UUID.randomUUID());
        var other = AcceptId.acceptId(UUID.randomUUID());
        var expected = startedAThenB();
        var first = run(expected, Input.End.end(C, EndKind.CLEARED, id, 0L));

        assertThat(nextOf(first).queue()).as("the queue is untouched").isEqualTo(expected.queue());
        assertThat(nextOf(first).ends()).as("the marker is not an end").isEqualTo(expected.ends());
        assertThat(nextOf(first).endedAttempts()).containsExactly(EndedAttempt.endedAttempt(C, id, 0L));
        assertThat(isUnchanged(run(nextOf(first),
                                   Input.End.end(C, EndKind.CLEARED, id, 0L)))).as("the same END again")
                  .isTrue();
        assertThat(nextOf(run(nextOf(first),
                              Input.End.end(C, EndKind.CLEARED, other, 0L))).endedAttempts()).as("another id is held beside the marker (G44: no step replaces one)")
                  .containsExactly(EndedAttempt.endedAttempt(C, id, 0L),
                                   EndedAttempt.endedAttempt(C, other, 0L));
    }

    /// G39.2a: an END naming the attempt of the target's open entry is not "nothing to end": a started entry stays (E1, E4, E5 only), and no
    /// marker is written over it.
    @Test
    void end_namingTheAttemptOfAStartedEntry_isUnchanged_andWritesNoMarker() {
        var expected = startedAThenB();

        assertThat(isUnchanged(run(expected,
                                   Input.End.end(A,
                                                 EndKind.DEAD,
                                                 expected.queue().getFirst().acceptId(),
                                                 0L)))).isTrue();
    }

    /// G39.2a, G40: an ACCEPT whose AcceptId the target's marker names is refused inside the step; another id is accepted.
    @Test
    void accept_ofAnAttemptTheTargetsEndNames_isRefused_andOfAnotherAttemptIsAccepted() {
        var id = AcceptId.acceptId(UUID.randomUUID());
        var ended = nextOf(run(ledger(List.of(), List.of()),
                               Input.End.end(C, EndKind.CLEARED, id, 0L)));

        assertThat(refusedWith(run(ended,
                                   acceptOf(C, id)),
                               Refusal.AttemptEnded.class)).as("the late ACCEPT(id)")
                  .isTrue();
        assertThat(nextOf(run(ended,
                              acceptOf(C,
                                       AcceptId.acceptId(UUID.randomUUID())))).queue()).as("another attempt")
                  .extracting(OpenDrain::target)
                  .containsExactly(C);
    }

    /// G39.2b, resolved by G40: a marker END over a target's COMPLETED end (built through the production SETTLED transition) leaves `ends` as
    /// they were, so `DrainView.plannedGone` stays true. Also pinned in the fence order by `DrainLedgerG40MarkerTest`.
    @Test
    void markerOverACompletedEnd_leavesEndsUntouched_andPlannedGoneStaysTrue() {
        var settled = nextOf(run(startedAThenB(), Input.Settled.settled(A, TOKEN_A, SettleOutcome.ALL_ACKED)));
        var marked = nextOf(run(settled,
                                Input.End.end(A,
                                              EndKind.CLEARED,
                                              AcceptId.acceptId(UUID.randomUUID()),
                                              0L)));

        assertThat(marked.ends()).as("ends unchanged by the marker step").isEqualTo(settled.ends());
        assertThat(DrainView.drainView(1L,
                                       settled.queue(),
                                       settled.ends()).plannedGone(A, TOKEN_A)).as("control: the COMPLETED end alone is planned-gone")
                  .isTrue();
        assertThat(DrainView.drainView(2L,
                                       marked.queue(),
                                       marked.ends()).plannedGone(A, TOKEN_A)).as("planned-gone survives the marker")
                  .isTrue();
    }

    @Test
    void aStartedHeadStaysHead_untilItsSettled_underEveryEndKind() {
        // r3 red (1), apply level: DEPARTED-like kinds never move A; SETTLED(A) then does.
        var expected = startedAThenB();

        for (var kind : EndKind.values()) {
            assertThat(isUnchanged(run(expected, Input.End.end(A, kind)))).as("kind %s", kind).isTrue();
        }

        assertThat(nextOf(run(expected, Input.Settled.settled(A, TOKEN_A, SettleOutcome.ALL_ACKED))).queue().getFirst().target()).isEqualTo(B);
    }

    // ---- r3 red (2), determinism
    private static List<DrainLedger> ledgers() {
        return List.of(ledger(List.of(), List.of()),
                       startedAThenB(),
                       ledger(List.of(open(A, TOKEN_A, false), open(B, 0L, false)),
                              List.of(ended(C, EndCause.COMPLETED))),
                       ledger(List.of(open(A, TOKEN_A, true)), List.of(ended(A, EndCause.CANCELLED))));
    }

    /// P5b part 2: AUTHORIZE (both lifecycle readings, a zero and a known incarnation), E2a, E2b, E3 (both roles) and E4.
    private static List<Input> partTwoInputs(NodeId target) {
        var reported = Option.some(ReportedInstance.reportedInstance("aws", "i-1").unwrap());

        return List.of(Input.Authorize.authorize(target, TOKEN_A, false, reported),
                       Input.Authorize.authorize(target, 0L, false, reported),
                       Input.Authorize.authorize(target, OTHER, true, Option.none()),
                       Input.TokenRetired.tokenRetired(target, 0L),
                       Input.TokenRetired.tokenRetired(target, TOKEN_A),
                       Input.NewProcess.newProcess(target, OTHER),
                       Input.IdentityRemoved.identityRemoved(target, TargetRole.WORKER),
                       Input.IdentityRemoved.identityRemoved(target, TargetRole.CORE),
                       Input.Terminated.terminated(target,
                                                   TOKEN_A,
                                                   ReportedInstance.reportedInstance("aws", "i-1").unwrap()));
    }

    private static List<Input> everyInputKind() {
        var inputs = new ArrayList<Input>();

        for (var target : List.of(A, B, C, W)) {
            inputs.add(accept(target, TOKEN_A, TargetRole.CORE, ALL_THREE));
            inputs.add(accept(target,
                              OTHER,
                              TargetRole.WORKER,
                              Budget.budget(Set.of(), Set.of())));
            inputs.add(Input.Settled.settled(target, TOKEN_A, SettleOutcome.ALL_ACKED));
            inputs.add(Input.Settled.settled(target, OTHER, SettleOutcome.ALL_ACKED));
            inputs.add(Input.Attested.attested(target, AcceptId.acceptId(new UUID(0L, 1L)), TOKEN_A));
            for (var kind : EndKind.values()) {
                inputs.add(Input.End.end(target, kind));
            }

            inputs.addAll(partTwoInputs(target));
        }

        return inputs;
    }

    @Test
    void everyCompletedEnd_comesFromASettledInput() {
        var completedSeen = 0;

        for (var expected : ledgers()) {
            for (var input : everyInputKind()) {
                var result = run(expected, input);
                var added = new ArrayList<>(result.fold(_ -> List.<DrainEnd> of(),
                                                        transition -> transition instanceof Transition.Next next
                                                                      ? next.next()
                                                                            .ends()
                                                                      : List.<DrainEnd> of()));

                added.removeAll(expected.ends());
                var completed = added.stream().filter(end -> end.cause() == EndCause.COMPLETED).count();

                assertThat(completed).as("%s over %s", input, expected)
                          .isLessThanOrEqualTo(input instanceof Input.Settled
                                               ? 1
                                               : 0);
                completedSeen += (int) completed;
            }
        }

        assertThat(completedSeen).as("the control: some SETTLED input did produce a COMPLETED end").isPositive();
    }

    @Test
    void sameExpectedAndInput_twice_giveEqualTransitions_forEveryInputKind() {
        for (var expected : ledgers()) {
            for (var input : everyInputKind()) {
                assertThat(run(expected, input)).as("%s over %s", input, expected).isEqualTo(run(expected, input));
            }
        }

        for (var input : everyInputKind()) {
            assertThat(DrainLedgerTransitions.apply(Option.none(), input)).isEqualTo(DrainLedgerTransitions.apply(Option.none(),
                                                                                                                  input));
        }
    }

    @Test
    void everyInput_failsOnlyWithARefusal_andNeverThrows() {
        for (var expected : ledgers()) {
            for (var input : everyInputKind()) {
                var result = run(expected, input);

                assertThat(result.isSuccess() || result.fold(cause -> cause instanceof Refusal, _ -> false)).as("%s over %s",
                                                                                                                input,
                                                                                                                expected)
                          .isTrue();
            }
        }
    }

    @Test
    void theLedgerEntryPoint_delegatesToTheTransitionFunction() {
        var expected = startedAThenB();
        var input = Input.Settled.settled(A, TOKEN_A, SettleOutcome.ALL_ACKED);

        assertThat(DrainLedger.apply(Option.some(expected), input)).isEqualTo(DrainLedgerTransitions.apply(Option.some(expected),
                                                                                                           input));
        assertThat(isUnchanged(DrainLedger.apply(Option.some(expected), Input.End.end(A, EndKind.DEPARTED)))).isTrue();
    }
}
