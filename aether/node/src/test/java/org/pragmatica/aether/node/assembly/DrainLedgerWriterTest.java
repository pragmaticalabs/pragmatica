// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.ArrayList;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.aether.metrics.DrainSubject;
import org.pragmatica.aether.node.assembly.DrainLedgerWriter.Failure;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Budget;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.EndKind;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Floor;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Input;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Transition;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.TargetRole;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVCommand.RefusalKind;
import org.pragmatica.cluster.state.kvstore.KVCommand.TransactionResult;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.EndedAttempt;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.drain.ReportedInstance;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.BOUND;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// #3413 P11a B2: the writer reads the ledger on each attempt, builds ACCEPT and END through `DrainLedger.apply`, takes the ACCEPT token from
/// `BootTokens` (refused when there is none, G24.4), and commits one leader transaction through the apply seam, re-reading after a lost
/// compare-and-set. Every refusal is paired with a committing control in the same class, so a refusal is the rule's and not a blanket one.
class DrainLedgerWriterTest {
    private static final NodeId A = NodeId.nodeId("core-1").unwrap();
    private static final NodeId B = NodeId.nodeId("core-2").unwrap();
    private static final NodeId C = NodeId.nodeId("core-3").unwrap();
    private static final NodeId D = NodeId.nodeId("core-4").unwrap();
    private static final NodeId E = NodeId.nodeId("core-5").unwrap();
    private static final NodeId F = NodeId.nodeId("core-6").unwrap();
    private static final NodeId G = NodeId.nodeId("core-7").unwrap();
    private static final long TOKEN_A = 11L;
    private static final long TOKEN_B = 22L;
    private static final LeaderValue LEADER = LeaderValue.leaderValue(C, 5L);
    /// Seven counted voters: a majority stays after one queued target and one more accepted.
    private static final Set<NodeId> SEVEN = Set.of(A, B, C, D, E, F, G);
    private static final Budget ROOMY = Budget.budget(SEVEN, SEVEN);

    /// The store and the seam in one fixture: `ledger` is what the writer reads, `commands` what it submitted, and `script` answers each
    /// submission (and may change `ledger` first, as a competing writer would).
    private static final class Fixture {
        final AtomicReference<Option<DrainLedger>> ledger = new AtomicReference<>(none());
        final List<KVCommand.LeaderTransaction<AetherKey, AetherValue>> commands = new ArrayList<>();
        final BootTokens tokens = BootTokens.bootTokens(99L);
        final DrainCommandRegistry registry = DrainCommandRegistry.drainCommandRegistry();
        Function<Integer, Option<KVCommand.Refusal>> script = _ -> none();
        Option<LeaderValue> authority = some(LEADER);

        DrainLedgerWriter writer() {
            return DrainLedgerWriter.drainLedgerWriter(ledger::get, () -> authority, this::submit, tokens, registry);
        }

        @SuppressWarnings("unchecked")
        Promise<List<Object>> submit(List<KVCommand<AetherKey>> batch) {
            var command = (KVCommand.LeaderTransaction<AetherKey, AetherValue>) batch.getFirst();

            commands.add(command);

            return Promise.success(List.of(TransactionResult.transactionResult(command.transactionId(),
                                                                               script.apply(commands.size()))));
        }

        /// A competing writer commits `competing` first: the store changes and this submission is refused on its expected value.
        Option<KVCommand.Refusal> loseTo(DrainLedger competing) {
            ledger.set(some(competing));

            return refusal(RefusalKind.EXPECTED);
        }

        Option<KVCommand.Refusal> loseFirstCallTo(int call, DrainLedger competing) {
            return call == 1
                   ? loseTo(competing)
                   : none();
        }

        DrainLedger committedReplacement(int index) {
            return (DrainLedger) commands.get(index)
                                         .mutations()
                                         .getFirst()
                                         .replacement()
                                         .unwrap();
        }
    }

    private static OpenDrain open(NodeId target, long token) {
        return OpenDrain.openDrain(target,
                                   AcceptId.acceptId(UUID.randomUUID()),
                                   token,
                                   Origin.OPERATOR,
                                   false,
                                   none(),
                                   0L);
    }

    private static OpenDrain openBy(NodeId target, long token, Origin origin, boolean started) {
        return OpenDrain.openDrain(target,
                                   AcceptId.acceptId(UUID.randomUUID()),
                                   token,
                                   origin,
                                   started,
                                   started
                                   ? some(ReportedInstance.reportedInstance("aws", "i-1").unwrap())
                                   : none(),
                                   0L);
    }

    private static Option<Cause> failureOf(Result<Unit> result) {
        return result.fold(cause -> some(cause), _ -> none());
    }

    private static Result<Unit> acceptAs(Fixture fixture, Origin origin) {
        return acceptAs(fixture,
                        origin,
                        AcceptId.acceptId(UUID.randomUUID()));
    }

    private static Result<Unit> acceptAs(Fixture fixture, Origin origin, AcceptId attempt) {
        return fixture.writer()
                      .accept(A,
                              origin,
                              attempt,
                              fixture.writer().lifeOf(A),
                              TargetRole.CORE,
                              () -> ROOMY,
                              Floor::none)
                      .await();
    }

    private static DrainLedger ledgerOf(OpenDrain... entries) {
        return DrainLedger.drainLedger(List.of(entries), List.of());
    }

    private static void assertQueuedUnstartedForA(OpenDrain entry) {
        assertThat(entry.target()).isEqualTo(A);
        assertThat(entry.processToken()).isEqualTo(TOKEN_A);
        assertThat(entry.started()).isFalse();
    }

    private static Option<KVCommand.Refusal> refusal(RefusalKind kind) {
        return some(KVCommand.Refusal.refusal(kind, none()));
    }

    @Test
    void accept_withRecordedToken_commitsTheNextLedgerOverTheEmptyLedger() {
        var fixture = new Fixture();

        fixture.tokens.admit(A, TOKEN_A);
        var result = fixture.writer()
                            .accept(A,
                                    Origin.OPERATOR,
                                    AcceptId.acceptId(UUID.randomUUID()),
                                    fixture.writer().lifeOf(A),
                                    TargetRole.CORE,
                                    () -> ROOMY,
                                    Floor::none)
                            .await();
        var mutation = fixture.commands.getFirst().mutations().getFirst();

        assertThat(result.isSuccess()).isTrue();
        assertThat(fixture.commands).hasSize(1);
        assertThat(fixture.commands.getFirst().leader()).isEqualTo(LEADER);
        assertThat(mutation.key()).isEqualTo(AetherKey.DrainLedgerKey.INSTANCE);
        assertThat(mutation.expected().isEmpty()).as("no ledger is committed yet").isTrue();
        assertThat(fixture.committedReplacement(0).queue()).singleElement()
                  .satisfies(DrainLedgerWriterTest::assertQueuedUnstartedForA);
    }

    @Test
    void accept_withNoRecordedToken_isRefusedAndNothingIsCommitted() {
        var fixture = new Fixture();
        var writer = fixture.writer();
        var refused = writer.accept(A,
                                    Origin.OPERATOR,
                                    AcceptId.acceptId(UUID.randomUUID()),
                                    writer.lifeOf(A),
                                    TargetRole.CORE,
                                    () -> ROOMY,
                                    Floor::none)
                            .await();

        assertThat(refused.isFailure()).isTrue();
        refused.onFailure(cause -> assertThat(cause).isInstanceOf(Failure.NoBootToken.class));
        assertThat(fixture.commands).as("a refused ACCEPT reaches no commit").isEmpty();
        fixture.tokens.admit(A, TOKEN_A);
        var control = writer.accept(A,
                                    Origin.OPERATOR,
                                    AcceptId.acceptId(UUID.randomUUID()),
                                    writer.lifeOf(A),
                                    TargetRole.CORE,
                                    () -> ROOMY,
                                    Floor::none)
                            .await();

        assertThat(control.isSuccess()).as("the same writer commits once the token is recorded").isTrue();
        assertThat(fixture.commands).hasSize(1);
    }

    @Test
    void end_ofAnUnstartedEntry_commitsTheLedgerWithTheEntryEnded() {
        var fixture = new Fixture();
        var entry = openBy(A, TOKEN_A, Origin.MANAGER, false);
        var committed = ledgerOf(entry);

        fixture.ledger.set(some(committed));
        var result = fixture.writer().end(A,
                                          EndKind.CLEARED,
                                          entry.acceptId(),
                                          fixture.writer().lifeOf(A)).await();

        assertThat(result.isSuccess()).isTrue();
        assertThat(fixture.commands).hasSize(1);
        assertThat(fixture.commands.getFirst().mutations().getFirst().expected().unwrap()).isEqualTo(committed);
        assertThat(fixture.committedReplacement(0).queue()).isEmpty();
        assertThat(fixture.committedReplacement(0).ends()).singleElement()
                  .satisfies(end -> assertThat(end.target()).isEqualTo(A));
    }

    /// G39.2a, G40: an END naming an attempt finds nothing to end and COMMITS the ended-attempt marker of the target naming that attempt (not an
    /// end: `ends` is untouched), so a late ACCEPT of it is refused.
    @Test
    void end_namingAnAttemptWithNoEntryForTheTarget_commitsTheMarkerNamingIt() {
        var fixture = new Fixture();
        var attempt = AcceptId.acceptId(UUID.randomUUID());

        fixture.ledger.set(some(ledgerOf(open(B, TOKEN_B))));
        var result = fixture.writer().end(A,
                                          EndKind.CLEARED,
                                          attempt,
                                          fixture.writer().lifeOf(A)).await(BOUND);

        assertThat(result.isSuccess()).isTrue();
        assertThat(fixture.commands).as("the marker naming the attempt is a committed step").hasSize(1);
        assertThat(fixture.committedReplacement(0).queue()).extracting(OpenDrain::target).containsExactly(B);
        assertThat(fixture.committedReplacement(0).ends()).as("the marker is not an end").isEmpty();
        assertThat(fixture.committedReplacement(0).endedAttempts()).singleElement()
                  .satisfies(marker -> {
                                 assertThat(marker.target()).isEqualTo(A);
                                 assertThat(marker.acceptId()).isEqualTo(attempt);
                             });
    }

    /// G44.1a (m4 of the G44 proof): the life of the marker is the life the attempt's ACCEPT named, captured at the accept and carried by the END; a
    /// re-admission between the ACCEPT and the END (the registry now reads life 3) must not move it. The marker of the life-2 attempt leaves with the
    /// dead life 2, and the marker of the life-3 attempt that follows it stays.
    @Test
    void end_afterTheTargetWasReadmitted_recordsTheLifeTheAttemptWasAcceptedAt() {
        var fixture = new Fixture();
        var incarnation = new AtomicLong(2L);
        var first = AcceptId.acceptId(UUID.randomUUID());
        var second = AcceptId.acceptId(UUID.randomUUID());

        fixture.registry.bindSubject(DrainSubject.drainSubject(_ -> 0L, _ -> incarnation.get()));
        var acceptedAt = fixture.writer().lifeOf(A);

        incarnation.set(3L);
        fixture.ledger.set(some(ledgerOf(open(B, TOKEN_B))));
        var ended = fixture.writer().end(A, EndKind.CLEARED, first, acceptedAt).await(BOUND);

        assertThat(ended.isSuccess()).isTrue();
        assertThat(acceptedAt).as("instrument: the ACCEPT read life 2").isEqualTo(2L);
        assertThat(fixture.committedReplacement(0).endedAttempts()).singleElement()
                  .satisfies(marker -> assertThat(marker.life()).as("the life of the ACCEPT, not the registry's current one").isEqualTo(2L));

        fixture.ledger.set(some(fixture.committedReplacement(0)));
        var endedAgain = fixture.writer().end(A, EndKind.CLEARED, second, fixture.writer().lifeOf(A)).await(BOUND);

        assertThat(endedAgain.isSuccess()).isTrue();
        var afterDead = DrainLedgerTransitions.apply(some(fixture.committedReplacement(1)), Input.Gone.gone(A, 2L))
                                              .unwrap();

        assertThat(((Transition.Next) afterDead).next().endedAttempts()).extracting(EndedAttempt::acceptId)
                  .as("dead life 2 drops the life-2 marker; the life-3 attempt's marker stays")
                  .containsExactly(second);
    }

    /// b03 (#3413 G44): the edge out of DEAD (re-admitted at `incarnation`) drops the registry pin of an earlier life, and keeps the pin of that life.
    @Test
    void clearPriorLives_dropsThePinOfAnEarlierLife_andKeepsThePinOfTheReadmittedLife() {
        var fixture = new Fixture();
        var incarnation = new AtomicLong(2L);

        fixture.registry.bindSubject(DrainSubject.drainSubject(_ -> 0L, _ -> incarnation.get()));
        fixture.registry.requestDrain(A, DrainCommandRegistry.Requester.MANAGER);
        incarnation.set(3L);
        fixture.registry.requestDrain(B, DrainCommandRegistry.Requester.MANAGER);

        fixture.writer().clearPriorLives(B, 3L);
        fixture.writer().clearPriorLives(A, 3L);

        assertThat(fixture.registry.isDrainRequested(A)).as("a pin of life 2 is a drain of a life that ended before the re-admission").isFalse();
        assertThat(fixture.registry.isDrainRequested(B)).as("a pin of the re-admitted life is the new life's").isTrue();
    }

    /// An END that names no attempt (a fact kind) finds nothing to end and has no id to record: it succeeds without a commit.
    @Test
    void end_namingNoAttemptWithNoEntryForTheTarget_succeedsWithoutACommit() {
        var fixture = new Fixture();

        fixture.ledger.set(some(ledgerOf(open(B, TOKEN_B))));
        var result = fixture.writer().end(A, EndKind.DEAD).await(BOUND);

        assertThat(result.isSuccess()).isTrue();
        assertThat(fixture.commands).as("a step that changes nothing commits nothing").isEmpty();
    }

    // ---- G37: the answer rests on a committed step (or an END with nothing to end); a replay is the same attempt's equal AcceptId, committed
    @Test
    void g28_endCleared_twiceOnTheManagersEntry_theSecondSucceedsAndCommitsOnlyTheMarker() {
        var fixture = new Fixture();
        var entry = openBy(A, TOKEN_A, Origin.MANAGER, false);

        fixture.ledger.set(some(ledgerOf(entry)));
        var first = fixture.writer().end(A,
                                         EndKind.CLEARED,
                                         entry.acceptId(),
                                         fixture.writer().lifeOf(A)).await();

        fixture.ledger.set(some(fixture.committedReplacement(0)));
        var second = fixture.writer().end(A,
                                          EndKind.CLEARED,
                                          entry.acceptId(),
                                          fixture.writer().lifeOf(A)).await();

        assertThat(first.isSuccess()).isTrue();
        assertThat(second.isSuccess()).as("the retried clear reads no entry of the manager's: its request is not in the ledger")
                  .isTrue();
        assertThat(fixture.commands).as("the first clear ends the entry; the replay finds no entry carrying the id and commits only its marker (G40)")
                  .hasSize(2);
        assertThat(fixture.committedReplacement(1).ends()).as("the replay's marker step leaves ends untouched")
                  .isEqualTo(fixture.committedReplacement(0).ends());
        assertThat(fixture.committedReplacement(1).endedAttempts()).singleElement()
                  .satisfies(marker -> assertThat(marker.acceptId()).isEqualTo(entry.acceptId()));
    }

    @Test
    void g28_end_onAStartedEntry_isRefused_forAFactKindAndForTheWithdrawal() {
        var fixture = new Fixture();
        var entry = openBy(A, TOKEN_A, Origin.MANAGER, true);

        fixture.ledger.set(some(ledgerOf(entry)));
        var cleared = failureOf(fixture.writer()
                                       .end(A,
                                            EndKind.CLEARED,
                                            entry.acceptId(),
                                            fixture.writer().lifeOf(A))
                                       .await());
        var departed = failureOf(fixture.writer().end(A, EndKind.DEPARTED).await());

        assertThat(cleared.isPresent()).as("a started entry of the issuer's origin is still open").isTrue();
        assertThat(departed.isPresent()).as("a started entry is open").isTrue();
        assertThat(cleared.unwrap()).isInstanceOf(Failure.NotHeld.class);
        assertThat(cleared.unwrap().message()).contains("End").contains(A.id());
        assertThat(fixture.commands).isEmpty();
    }

    /// G35 E1: a clear naming another attempt than the one that opened the manager's entry leaves that entry queued; since G39.2a it commits an end
    /// naming the other attempt (nothing to end for it).
    @Test
    void g35_endCleared_namingAnotherAttempt_succeedsAndTheManagersEntryStays() {
        var fixture = new Fixture();
        var committed = ledgerOf(openBy(A, TOKEN_A, Origin.MANAGER, false));

        fixture.ledger.set(some(committed));
        var result = fixture.writer()
                            .end(A,
                                 EndKind.CLEARED,
                                 AcceptId.acceptId(UUID.randomUUID()),
                                 fixture.writer().lifeOf(A))
                            .await();

        assertThat(result.isSuccess()).isTrue();
        assertThat(fixture.commands).hasSize(1);
        assertThat(fixture.committedReplacement(0).queue()).as("E1: another attempt's clear leaves the entry")
                  .isEqualTo(committed.queue());
    }

    @Test
    void g28_endCleared_onAnOperatorsUnstartedEntry_succeedsAndTheEntryStays() {
        var fixture = new Fixture();
        var entry = openBy(A, TOKEN_A, Origin.OPERATOR, false);
        var committed = ledgerOf(entry);

        fixture.ledger.set(some(committed));
        var result = fixture.writer().end(A,
                                          EndKind.CLEARED,
                                          entry.acceptId(),
                                          fixture.writer().lifeOf(A)).await();

        assertThat(result.isSuccess()).as("the manager's request is not in the ledger: nothing of it is held open")
                  .isTrue();
        assertThat(fixture.commands).isEmpty();
        assertThat(fixture.ledger.get().unwrap()).as("G27: the operator's drain stays").isEqualTo(committed);
    }

    @Test
    void g28_endOfAFactKind_onAnUnstartedEntryOfAnyOrigin_commits_asBefore() {
        var fixture = new Fixture();

        fixture.ledger.set(some(ledgerOf(openBy(A, TOKEN_A, Origin.OPERATOR, false))));
        var result = fixture.writer().end(A, EndKind.DEPARTED).await();

        assertThat(result.isSuccess()).isTrue();
        assertThat(fixture.committedReplacement(0).queue()).isEmpty();
    }

    /// G37 (premise changed from G28's token-and-origin replay, which answered success with no commit): the same attempt asking again is
    /// recognised by the equal AcceptId INSIDE the step and committed as the ledger unchanged, over the entry it found.
    @Test
    void g37_accept_replayWithTheSameAttempt_commitsTheLedgerUnchanged_andSucceedsWithoutASecondEntry() {
        var fixture = new Fixture();
        var entry = openBy(A, TOKEN_A, Origin.OPERATOR, false);
        var committed = ledgerOf(entry);

        fixture.tokens.admit(A, TOKEN_A);
        fixture.ledger.set(some(committed));
        var result = acceptAs(fixture, Origin.OPERATOR, entry.acceptId());

        assertThat(result.isSuccess()).as("the same attempt asking again").isTrue();
        assertThat(fixture.commands).as("the answer rests on a committed step").hasSize(1);
        assertThat(fixture.commands.getFirst().mutations().getFirst().expected().unwrap()).as("over the entry it found")
                  .isEqualTo(committed);
        assertThat(fixture.committedReplacement(0)).as("the ledger unchanged").isEqualTo(committed);
    }

    /// G37 (premise changed: G28 answered this success): the same token and origin under ANOTHER AcceptId is another attempt, refused.
    @Test
    void g37_accept_sameTokenAndOrigin_underAnotherAttempt_isRefused_andNothingIsCommitted() {
        var fixture = new Fixture();
        var committed = ledgerOf(openBy(A, TOKEN_A, Origin.OPERATOR, false));

        fixture.tokens.admit(A, TOKEN_A);
        fixture.ledger.set(some(committed));
        var failure = failureOf(acceptAs(fixture, Origin.OPERATOR));

        assertThat(failure.isPresent()).as("another attempt's open entry is never answered success").isTrue();
        assertThat(failure.unwrap()).isInstanceOf(Failure.NotHeld.class);
        assertThat(fixture.commands).isEmpty();
        assertThat(fixture.registry.isDrainRequested(A)).as("a refused request mirrors nothing").isFalse();
    }

    @Test
    void g28_accept_againstAnEntryOfAnotherOrigin_isRefusedAsOpenEntryOfAnotherOrigin() {
        var fixture = new Fixture();

        fixture.tokens.admit(A, TOKEN_A);
        fixture.ledger.set(some(ledgerOf(openBy(A, TOKEN_A, Origin.MANAGER, false))));
        var failure = failureOf(acceptAs(fixture, Origin.OPERATOR));

        assertThat(failure.isPresent()).isTrue();
        assertThat(failure.unwrap()).isInstanceOf(Failure.OpenEntryOfAnotherOrigin.class);
        assertThat(fixture.commands).isEmpty();
    }

    @Test
    void g28_accept_againstAnEntryWithAnUnknownToken_isRefused_aReplayCannotBeToldFromAnotherProcess() {
        var fixture = new Fixture();

        fixture.tokens.admit(A, TOKEN_A);
        fixture.ledger.set(some(ledgerOf(openBy(A, 0L, Origin.OPERATOR, false))));
        var failure = failureOf(acceptAs(fixture, Origin.OPERATOR));

        assertThat(failure.isPresent()).isTrue();
        assertThat(failure.unwrap()).isInstanceOf(Failure.NotHeld.class);
        assertThat(fixture.commands).isEmpty();
    }

    @Test
    void g28_accept_aKnownDifferentTokenAgainstAStartedHead_isRefused_andNamesTheInput() {
        var fixture = new Fixture();

        fixture.tokens.admit(A, TOKEN_B);
        fixture.ledger.set(some(ledgerOf(openBy(A, TOKEN_A, Origin.OPERATOR, true))));
        var failure = failureOf(acceptAs(fixture, Origin.OPERATOR));

        assertThat(failure.isPresent()).isTrue();
        assertThat(failure.unwrap()).isInstanceOf(Failure.NotHeld.class);
        assertThat(failure.unwrap().message()).contains("Accept").contains(A.id());
        assertThat(fixture.commands).isEmpty();
    }

    // ---- the mirror is a projection of the STORED ledger entry, written after a request succeeded (G37)
    @Test
    void g37_accept_replayOfTheSameAttempt_rederivesTheRegistryMirror() {
        var fixture = new Fixture();
        var entry = openBy(A, TOKEN_A, Origin.OPERATOR, false);

        fixture.tokens.admit(A, TOKEN_A);
        fixture.ledger.set(some(ledgerOf(entry)));
        var result = acceptAs(fixture, Origin.OPERATOR, entry.acceptId());

        assertThat(result.isSuccess()).isTrue();
        assertThat(fixture.registry.isDrainRequested(A)).as("a mirror write the process did not survive is re-derived by the replay")
                  .isTrue();
    }

    @Test
    void g28_endCleared_thatHoldsOnAnOperatorsEntry_leavesTheOperatorsPin() {
        var fixture = new Fixture();
        var entry = openBy(A, TOKEN_A, Origin.OPERATOR, false);

        fixture.ledger.set(some(ledgerOf(entry)));
        fixture.registry.requestDrain(A, DrainCommandRegistry.Requester.OPERATOR);
        var result = fixture.writer().end(A,
                                          EndKind.CLEARED,
                                          entry.acceptId(),
                                          fixture.writer().lifeOf(A)).await();

        assertThat(result.isSuccess()).isTrue();
        assertThat(fixture.registry.isDrainRequested(A)).as("#2315: the manager's clear never drops the operator's drain")
                  .isTrue();
    }

    @Test
    void g28_refusedRequest_writesNoRegistryMirror() {
        var fixture = new Fixture();

        fixture.tokens.admit(A, TOKEN_A);
        fixture.ledger.set(some(ledgerOf(openBy(A, TOKEN_A, Origin.MANAGER, false))));
        var failure = failureOf(acceptAs(fixture, Origin.OPERATOR));

        assertThat(failure.isPresent()).isTrue();
        assertThat(fixture.registry.isDrainRequested(A)).as("a refused request leaves the mirror as it was").isFalse();
    }

    @Test
    void accept_thatWouldBreakTheVoterMajority_failsWithTheBudgetRefusal_notAsNotHeld() {
        var fixture = new Fixture();
        var lone = Budget.budget(Set.of(A), Set.of(A));

        fixture.tokens.admit(A, TOKEN_A);
        var failure = failureOf(fixture.writer()
                                       .accept(A,
                                               Origin.OPERATOR,
                                               AcceptId.acceptId(UUID.randomUUID()),
                                               fixture.writer().lifeOf(A),
                                               TargetRole.CORE,
                                               () -> lone,
                                               Floor::none)
                                       .await());

        assertThat(failure.isPresent()).isTrue();
        assertThat(failure.unwrap()).as("a refusal that is no duplicate of an open entry passes through unchanged")
                  .isInstanceOf(DrainLedgerTransitions.Refusal.BudgetNotHeld.class);
        assertThat(fixture.commands).isEmpty();
    }

    @Test
    void lostCompareAndSet_rereadsTheLedgerAndRerunsTheStepOverIt() {
        var fixture = new Fixture();
        var competing = ledgerOf(open(B, TOKEN_B));

        fixture.tokens.admit(A, TOKEN_A);
        fixture.script = call -> fixture.loseFirstCallTo(call, competing);
        var result = fixture.writer()
                            .accept(A,
                                    Origin.OPERATOR,
                                    AcceptId.acceptId(UUID.randomUUID()),
                                    fixture.writer().lifeOf(A),
                                    TargetRole.CORE,
                                    () -> ROOMY,
                                    Floor::none)
                            .await();

        assertThat(result.isSuccess()).isTrue();
        assertThat(fixture.commands).as("one lost attempt and one committed attempt").hasSize(2);
        assertThat(fixture.commands.get(0).mutations().getFirst().expected().isEmpty()).as("first attempt read the empty ledger")
                  .isTrue();
        assertThat(fixture.commands.get(1).mutations().getFirst().expected().unwrap()).as("second attempt re-read the ledger")
                  .isEqualTo(competing);
        assertThat(fixture.committedReplacement(1).queue()).extracting(OpenDrain::target).containsExactly(B, A);
    }

    @Test
    void lostCompareAndSet_onEveryAttempt_failsContendedAfterTheBound() {
        var fixture = new Fixture();

        fixture.tokens.admit(A, TOKEN_A);
        fixture.script = _ -> refusal(RefusalKind.WITNESS);
        var result = fixture.writer()
                            .accept(A,
                                    Origin.OPERATOR,
                                    AcceptId.acceptId(UUID.randomUUID()),
                                    fixture.writer().lifeOf(A),
                                    TargetRole.CORE,
                                    () -> ROOMY,
                                    Floor::none)
                            .await();

        assertThat(result.isFailure()).isTrue();
        result.onFailure(cause -> assertThat(cause).isInstanceOf(Failure.Contended.class));
        assertThat(fixture.commands).hasSize(DrainLedgerWriter.MAX_ATTEMPTS);
    }

    @Test
    void deterministicRefusal_failsAtOnceWithoutARetry() {
        var fixture = new Fixture();

        fixture.tokens.admit(A, TOKEN_A);
        fixture.script = _ -> refusal(RefusalKind.LEADER);
        var result = fixture.writer()
                            .accept(A,
                                    Origin.OPERATOR,
                                    AcceptId.acceptId(UUID.randomUUID()),
                                    fixture.writer().lifeOf(A),
                                    TargetRole.CORE,
                                    () -> ROOMY,
                                    Floor::none)
                            .await();

        assertThat(result.isFailure()).isTrue();
        result.onFailure(cause -> assertThat(cause).isInstanceOf(Failure.Refused.class));
        assertThat(fixture.commands).hasSize(1);
    }

    @Test
    void noCommittedAuthority_failsNotActiveAndSubmitsNothing() {
        var fixture = new Fixture();

        fixture.tokens.admit(A, TOKEN_A);
        fixture.authority = none();
        var result = fixture.writer()
                            .accept(A,
                                    Origin.OPERATOR,
                                    AcceptId.acceptId(UUID.randomUUID()),
                                    fixture.writer().lifeOf(A),
                                    TargetRole.CORE,
                                    () -> ROOMY,
                                    Floor::none)
                            .await();

        assertThat(result.isFailure()).isTrue();
        result.onFailure(cause -> assertThat(cause).isSameAs(Failure.NotActive.NOT_ACTIVE));
        assertThat(fixture.commands).isEmpty();
    }

    // ---- G45.2: the reconciler's tenure guards, each pinned alone through the tenure seam (beginTenure). Ledger transactions are the fixture's `commands`.

    private static final Duration RETRIES = Duration.ofSeconds(3);
    private static final Duration LONG_ENOUGH = Duration.ofSeconds(8);

    private static Fixture notActiveWithDeadLifeToCommit() {
        var fixture = new Fixture();

        fixture.ledger.set(some(ledgerOf(open(B, TOKEN_B))));
        fixture.authority = none();
        return fixture;
    }

    private static void awaitRetries() {
        await().pollDelay(RETRIES).atMost(RETRIES.plusSeconds(5)).until(() -> true);
    }

    /// Control of the tenure guards: the retry of the tenure that is still current commits the dead life once the authority arrives.
    @Test
    void rederive_control_theRetryOfTheCurrentTenure_commitsTheDeadLifeOnceTheAuthorityArrives() {
        var fixture = notActiveWithDeadLifeToCommit();
        var writer = fixture.writer();
        var current = writer.beginTenure();

        writer.rederiveGone(current, () -> Map.of(A, 2L));
        assertThat(fixture.commands).as("instrument: the first attempt found no authority").isEmpty();
        fixture.authority = some(LEADER);

        await().atMost(LONG_ENOUGH).until(() -> !fixture.commands.isEmpty());
    }

    /// w03a: a retry of an earlier tenure finds itself unheld and ends, when another tenure began (no cancel between: its pending key was never cleared).
    @Test
    void rederive_aRetryOfAnEarlierTenure_afterAnotherTenureBegan_endsAndWritesNothing() {
        var fixture = notActiveWithDeadLifeToCommit();
        var writer = fixture.writer();
        var earlier = writer.beginTenure();

        writer.rederiveGone(earlier, () -> Map.of(A, 2L));
        writer.beginTenure();
        fixture.authority = some(LEADER);
        awaitRetries();

        assertThat(fixture.commands).as("the earlier tenure's retry wrote no terminal fact").isEmpty();
    }

    /// w01: a stamp that is no longer current is not admitted, so it cannot displace the key the current tenure holds: here a newer tenure begins and
    /// admits the key while the older activation's read of the dead lives is still running, and the older one then offers the same key.
    @Test
    void rederive_anOlderStampOfferingTheKeyOfTheCurrentTenure_doesNotDisplaceIt() {
        var fixture = notActiveWithDeadLifeToCommit();
        var writer = fixture.writer();
        var older = writer.beginTenure();

        writer.rederiveGone(older,
                            () -> {
                                var current = writer.beginTenure();

                                writer.rederiveGone(current, () -> Map.of(A, 2L));
                                return Map.of(A, 2L);
                            });
        fixture.authority = some(LEADER);

        await().atMost(LONG_ENOUGH).until(() -> !fixture.commands.isEmpty());
    }

    /// w04: a dead life that was committed is released, so the same life fed again in the tenure is attempted again (the key is held only while it is
    /// being committed).
    @Test
    void rederive_aCommittedDeadLife_fedAgainInTheTenure_isAttemptedAgain() {
        var fixture = new Fixture();
        var writer = fixture.writer();
        var tenure = writer.beginTenure();

        fixture.ledger.set(some(ledgerOf(open(B, TOKEN_B))));
        writer.rederiveGone(tenure, () -> Map.of(A, 2L));
        assertThat(fixture.commands).as("instrument: the first feed committed").hasSize(1);
        writer.rederiveGone(tenure, () -> Map.of(A, 2L));

        assertThat(fixture.commands).as("the committed key was released: the second feed attempted again").hasSize(2);
    }
}
