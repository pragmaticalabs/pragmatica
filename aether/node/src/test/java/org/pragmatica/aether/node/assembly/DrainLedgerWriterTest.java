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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.function.Function;

import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.aether.metrics.DrainPin;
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
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import org.apache.logging.log4j.Level;
import org.awaitility.core.ConditionTimeoutException;
import org.junit.jupiter.api.Test;
import org.pragmatica.testlogging.LogCapture;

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
        final MembershipFsm fsm = MembershipFsm.membershipFsm();
        Function<Integer, Option<KVCommand.Refusal>> script = _ -> none();
        Option<LeaderValue> authority = some(LEADER);

        Fixture() {
            SEVEN.forEach(node -> fsm.onSwimHealthy(node, 0L));
        }

        /// The membership the writer projects against (INV-P): the seven voters are tracked at life 0, the life of an entry the fixture opens.
        Supplier<Option<MembershipFsm>> membership() {
            return () -> some(fsm);
        }

        DrainLedgerWriter writer() {
            return DrainLedgerWriter.drainLedgerWriter(ledger::get, () -> authority, this::submit, tokens, registry, membership());
        }

        /// The writer whose retries run when the test calls [ManualRetryClock#runDue].
        DrainLedgerWriter writerOn(ManualRetryClock clock) {
            return new DrainLedgerWriter(ledger::get,
                                         () -> authority,
                                         this::submit,
                                         tokens,
                                         registry,
                                         membership(),
                                         DrainLedgerWriter.Rederiving.rederiving(clock), DrainLedgerWriter.noPinListener());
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

    private static OpenDrain openAt(NodeId target, long token, long life) {
        return OpenDrain.openDrain(target,
                                   AcceptId.acceptId(UUID.randomUUID()),
                                   token,
                                   Origin.OPERATOR,
                                   false,
                                   none(),
                                   life);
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

        fixture.registry.bindSubject(DrainSubject.drainSubject(_ -> incarnation.get()));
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

    /// b03 (#3413 G44), #3980 D1 (INV-P'): the edge out of DEAD (re-admitted at `incarnation`) projects the registry again, and membership no longer holds the
    /// node Dead: the head, of whatever life, is pinned at its own life. The producer does not judge process identity; the receiver's token compare does.
    @Test
    void clearPriorLives_pinsTheHeadAtItsOwnLife_whateverLifeMembershipNowHolds() {
        var fixture = new Fixture();

        fixture.fsm.onSwimHealthy(A, 3L);
        fixture.ledger.set(some(ledgerOf(openAt(A, TOKEN_A, 2L))));
        fixture.writer().clearPriorLives(A, 3L);

        assertThat(fixture.registry.pinOf(A).map(DrainPin::incarnation)).as("the head of life 2 is pinned at life 2, the node being a member of life 3").isEqualTo(some(2L));
    }

    /// The same edge with membership holding the node Dead at the head's life or later (the Gone not yet committed): no pin.
    @Test
    void clearEndedLife_pinsNothing_whileMembershipHoldsTheHeadsTargetDead() {
        var fixture = new Fixture();

        fixture.ledger.set(some(ledgerOf(openAt(A, TOKEN_A, 0L))));
        fixture.fsm.onSwimDeparted(A, 0L);
        fixture.writer().clearEndedLife(A, 0L);

        assertThat(fixture.registry.isDrainRequested(A)).as("membership holds A Dead at the head's life").isFalse();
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
        fixture.registry.projectExactly(Option.some(DrainCommandRegistry.Head.head(A,
                                                                                    DrainCommandRegistry.Requester.OPERATOR,
                                                                                    fixture.writer().lifeOf(A),
                                                                                    TOKEN_A)), 1L);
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

    private static final Duration LONG_ENOUGH = Duration.ofSeconds(8);

    private static Fixture notActiveWithDeadLifeToCommit() {
        var fixture = new Fixture();

        fixture.ledger.set(some(ledgerOf(open(B, TOKEN_B))));
        fixture.authority = none();
        return fixture;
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

    /// w03a: a retry of an earlier tenure finds itself unheld and ends, when the manager deactivated and activated again (production order: begin,
    /// cancel, begin). The retries run on the test's clock: both ticks (the stale tenure's and the current one's) are run by the test, in one call, so
    /// the absence is decided after the stale tick provably ran (instrument: two ticks ran), not after a delay.
    @Test
    void rederive_aRetryOfAnEarlierTenure_afterTheManagerReactivated_endsAndWritesNothing() {
        var fixture = notActiveWithDeadLifeToCommit();
        var clock = new ManualRetryClock();
        var writer = fixture.writerOn(clock);
        var earlier = writer.beginTenure();

        writer.rederiveGone(earlier, () -> Map.of(A, 2L));
        writer.cancelRederive();
        var current = writer.beginTenure();
        writer.rederiveGone(current, () -> Map.of(D, 5L));
        assertThat(fixture.commands).as("instrument: both first attempts read NotActive").isEmpty();
        fixture.authority = some(LEADER);

        assertThat(clock.runDue()).as("instrument: the stale tenure's tick and the current tenure's tick both ran").isEqualTo(2);
        assertThat(fixture.commands).as("positive control: the current tenure's key committed, the stale tenure's wrote nothing").hasSize(1);
        assertThat(fixture.committedReplacement(0).deadAt(D, 5L)).as("the one transaction is the current tenure's").isTrue();
        assertThat(fixture.committedReplacement(0).deadAt(A, 2L)).as("the earlier tenure's key was not committed").isFalse();
        assertThat(clock.queued()).as("the stale tenure's retry ended: nothing is queued").isZero();
    }

    /// w01: a stamp that is no longer current is not admitted, so it cannot displace the key the current tenure holds: here the manager deactivates and
    /// activates again (production order: begin, cancel, begin) and the newer tenure admits the key while the older activation's read of the dead
    /// lives is still running, and the older one then offers the same key.
    @Test
    void rederive_anOlderStampOfferingTheKeyOfTheCurrentTenure_doesNotDisplaceIt() {
        var fixture = notActiveWithDeadLifeToCommit();
        var writer = fixture.writer();
        var older = writer.beginTenure();

        writer.rederiveGone(older,
                            () -> {
                                writer.cancelRederive();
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

    // ---- G45.3 lane A reds: the tenure orders every write (invariants: 1 a pending entry is never replaced by an older stamp; 2 a terminal-fact
    // submit, first attempt and every inner retry, happens only while its stamp is current; 3 every pending entry is removed by its own done or by
    // cancel). Facts: oss/internal/s57/facts-i3413-g453a.md.

    /// Invariant 2, inner retries (verifier probe b): a compare-and-set lost by the reconciler's Gone is re-run inside the attempt, and the manager
    /// deactivates while the first transaction is in flight. No transaction may be submitted after the tenure ended. Driven by the production event
    /// (a deactivate while a transaction is in flight, through the fixture's submit hook); no reflection.
    @Test
    void invariant2_innerCasRerun_afterDeactivateDuringTheInFlightTransaction_submitsNoSecondTransaction() {
        var fixture = new Fixture();
        var writer = fixture.writer();
        var tenure = writer.beginTenure();

        fixture.ledger.set(some(ledgerOf(open(B, TOKEN_B))));
        fixture.script = call -> call == 1
                                 ? cancelledMidFlight(writer)
                                 : none();
        writer.rederiveGone(tenure, () -> Map.of(A, 2L));

        assertThat(fixture.commands).as("transactions submitted; the 2nd was the inner re-run after cancelRederive").hasSize(1);
    }

    /// Control of the inner-retry red: the same lost compare-and-set with NO deactivate: the inner re-run commits (2 transactions), so the red's second
    /// transaction is the re-run.
    @Test
    void invariant2_control_innerCasRerun_noDeactivate_commitsOnTheSecond() {
        var fixture = new Fixture();
        var writer = fixture.writer();
        var tenure = writer.beginTenure();

        fixture.ledger.set(some(ledgerOf(open(B, TOKEN_B))));
        fixture.script = call -> call == 1
                                 ? refusal(RefusalKind.WITNESS)
                                 : none();
        writer.rederiveGone(tenure, () -> Map.of(A, 2L));

        assertThat(fixture.commands).hasSize(2);
    }

    /// Invariant 2, first attempt: the tenure ends after the reconciler's check that the key is held and before the transaction is submitted (here at the
    /// read of the authority, the step right before the submit; the authority Supplier is a production constructor argument). The first attempt must
    /// not write after the tenure ended.
    @Test
    void invariant2_firstAttempt_tenureEndsBetweenTheHeldCheckAndTheSubmit_submitsNothing() {
        var fixture = new Fixture();
        var ref = new AtomicReference<DrainLedgerWriter>();
        var writer = DrainLedgerWriter.drainLedgerWriter(fixture.ledger::get,
                                                         () -> cancelledBeforeTheSubmit(ref),
                                                         fixture::submit,
                                                         fixture.tokens,
                                                         fixture.registry,
                                                         fixture.membership());

        ref.set(writer);
        fixture.ledger.set(some(ledgerOf(open(B, TOKEN_B))));
        writer.rederiveGone(writer.beginTenure(), () -> Map.of(A, 2L));

        assertThat(fixture.commands).as("a transaction was submitted after cancelRederive: the first attempt checked the tenure too early").isEmpty();
    }

    /// Control of the first-attempt red: the same writer whose authority read does not cancel: the first attempt submits its one transaction.
    @Test
    void invariant2_control_firstAttempt_tenureStillCurrentAtTheSubmit_submitsOnce() {
        var fixture = new Fixture();
        var writer = fixture.writer();

        fixture.ledger.set(some(ledgerOf(open(B, TOKEN_B))));
        writer.rederiveGone(writer.beginTenure(), () -> Map.of(A, 2L));

        assertThat(fixture.commands).hasSize(1);
    }

    /// Invariant 1 (verifier probe r): an edge read tenure S1 (live) and is preempted inside the admission; meanwhile the manager deactivates,
    /// activates again (S2) and the S2 activation feed admits the same (target, life), whose first attempt reads NotActive and is scheduled for retry.
    /// The edge's admission of S1 then lands. The new tenure must still commit. SEAM (no production order reaches the window inside admit): the pending
    /// map runs the S2 sequence at its first mutating call, which is the edge's admission, whichever atomic form the admission takes.
    @Test
    void invariant1_staleAdmitLandingOverTheCurrentTenuresKey_theCurrentTenuresRetryStillCommits() throws Exception {
        var fixture = notActiveWithDeadLifeToCommit();
        var writer = fixture.writer();
        var preempted = new PreemptedPending(() -> reactivatedAndFed(writer));

        writer.beginTenure();
        swapPending(writer, preempted);
        writer.clearEndedLife(A, 2L);
        assertThat(preempted.fired()).as("instrument: the edge's admission ran the preemption").isTrue();
        assertThat(fixture.commands).as("instrument: the first attempts read NotActive").isEmpty();
        fixture.authority = some(LEADER);

        assertThat(within(LONG_ENOUGH, () -> !fixture.commands.isEmpty())).as("the S2 tenure's retry committed the dead life").isTrue();
    }

    /// Control of the invariant-1 red: the same deactivate, activation and feed, then the edge arrives AFTER them (reads S2, joins): the retry commits.
    @Test
    void invariant1_control_edgeAfterTheReactivation_theRetryCommits() {
        var fixture = notActiveWithDeadLifeToCommit();
        var writer = fixture.writer();

        writer.beginTenure();
        reactivatedAndFed(writer);
        writer.clearEndedLife(A, 2L);
        assertThat(fixture.commands).as("instrument: the first attempts read NotActive").isEmpty();
        fixture.authority = some(LEADER);

        assertThat(within(LONG_ENOUGH, () -> !fixture.commands.isEmpty())).isTrue();
    }

    /// Invariant 1, the join: a key already pending under the same stamp is joined, not attempted a second time (one retry chain per key and tenure).
    /// Observed at the authority read, the first step of every attempt that reaches the submit: two feeds of the key read it once. The retry runs on
    /// the test's clock, so no tick arrives between the feeds; the one tick the test then runs is the control (one retry chain: one more read, not two).
    @Test
    void invariant1_sameStampOfferingAPendingKey_joinsAndStartsNoSecondAttempt() {
        var fixture = notActiveWithDeadLifeToCommit();
        var reads = new AtomicLong();
        var clock = new ManualRetryClock();
        var writer = new DrainLedgerWriter(fixture.ledger::get,
                                           () -> notActiveCounted(reads),
                                           fixture::submit,
                                           fixture.tokens,
                                           fixture.registry,
                                           fixture.membership(),
                                           DrainLedgerWriter.Rederiving.rederiving(clock), DrainLedgerWriter.noPinListener());
        var tenure = writer.beginTenure();

        writer.rederiveGone(tenure, () -> Map.of(A, 2L));
        assertThat(reads.get()).as("instrument: the first feed's attempt read the authority").isEqualTo(1L);
        writer.rederiveGone(tenure, () -> Map.of(A, 2L));

        assertThat(reads.get()).as("the second feed joined the pending key: no second attempt").isEqualTo(1L);
        assertThat(clock.runDue()).as("control: the one retry chain has one tick").isEqualTo(1);
        assertThat(reads.get()).as("control: the tick is the second read, the join started no chain of its own").isEqualTo(2L);
    }

    private static Option<LeaderValue> notActiveCounted(AtomicLong reads) {
        reads.incrementAndGet();

        return none();
    }

    /// Invariant 3 (the cancel race): the tenure ends while an admission of it is between its check and its put. The put lands after cancel's clear, so
    /// an entry outlives its tenure; cancel owns the removal of every entry of its tenure. SEAM: as above (the first mutating call of the pending map
    /// runs the cancel); the map is read by reflection.
    @Test
    void invariant3_cancelDuringAnAdmission_leavesNoEntryBehind() throws Exception {
        var fixture = notActiveWithDeadLifeToCommit();
        var writer = fixture.writer();
        var preempted = new PreemptedPending(writer::cancelRederive);

        writer.beginTenure();
        swapPending(writer, preempted);
        writer.clearEndedLife(A, 2L);

        assertThat(preempted.fired()).as("instrument: the admission ran the preemption").isTrue();
        assertThat(pendingOf(writer)).as("an entry of the ended tenure is still pending after cancel").isEmpty();
    }

    /// Invariant 3 observed: cancel's clear. An admitted key is pending (instrument: the observation reaches the entry), and the tenure's end removes
    /// it. Read by reflection: without this read the clear is invisible, because a later admission replaces a stale entry.
    @Test
    void invariant3_cancel_removesEveryPendingEntryOfTheTenure() throws Exception {
        var fixture = notActiveWithDeadLifeToCommit();
        var writer = fixture.writer();

        writer.beginTenure();
        writer.clearEndedLife(A, 2L);
        assertThat(pendingOf(writer)).as("instrument: the admitted key is pending (its first attempt read NotActive)").hasSize(1);

        writer.cancelRederive();

        assertThat(pendingOf(writer)).as("cancel removed the tenure's entries").isEmpty();
    }

    private static Option<KVCommand.Refusal> cancelledMidFlight(DrainLedgerWriter writer) {
        writer.cancelRederive();

        return refusal(RefusalKind.WITNESS);
    }

    private static Option<LeaderValue> cancelledBeforeTheSubmit(AtomicReference<DrainLedgerWriter> ref) {
        ref.get().cancelRederive();

        return some(LEADER);
    }

    /// The manager's deactivate and next activation, then the activation feed of the same dead life (the S2 sequence).
    private static void reactivatedAndFed(DrainLedgerWriter writer) {
        writer.cancelRederive();
        var current = writer.beginTenure();

        writer.rederiveGone(current, () -> Map.of(A, 2L));
    }

    private static boolean within(Duration limit, BooleanSupplier condition) {
        try {
            await().atMost(limit).until(condition::getAsBoolean);
            return true;
        } catch (ConditionTimeoutException e) {
            return false;
        }
    }

    /// The preemption seam: a pending map that runs `preemption` once, at the first mutating call it receives, before that call is performed.
    private static final class PreemptedPending extends ConcurrentHashMap<Object, Long> {
        private final AtomicBoolean fired = new AtomicBoolean();
        private final Runnable preemption;

        PreemptedPending(Runnable preemption) {
            this.preemption = preemption;
        }

        boolean fired() {
            return fired.get();
        }

        private void preempt() {
            if (fired.compareAndSet(false, true)) {
                preemption.run();
            }
        }

        @Override
        public Long put(Object key, Long value) {
            preempt();
            return super.put(key, value);
        }

        @Override
        public Long putIfAbsent(Object key, Long value) {
            preempt();
            return super.putIfAbsent(key, value);
        }

        @Override
        public Long compute(Object key, BiFunction<? super Object, ? super Long, ? extends Long> update) {
            preempt();
            return super.compute(key, update);
        }

        @Override
        public Long computeIfAbsent(Object key, Function<? super Object, ? extends Long> create) {
            preempt();
            return super.computeIfAbsent(key, create);
        }

        @Override
        public Long merge(Object key, Long value, BiFunction<? super Long, ? super Long, ? extends Long> combine) {
            preempt();
            return super.merge(key, value, combine);
        }
    }

    private static void swapPending(DrainLedgerWriter writer, ConcurrentMap<Object, Long> map) throws Exception {
        var field = DrainLedgerWriter.Rederiving.class.getDeclaredField("pending");

        field.setAccessible(true);
        field.set(writer.rederiving(), map);
    }

    @SuppressWarnings("unchecked")
    private static ConcurrentMap<Object, Long> pendingOf(DrainLedgerWriter writer) throws Exception {
        var field = DrainLedgerWriter.Rederiving.class.getDeclaredField("pending");

        field.setAccessible(true);
        return (ConcurrentMap<Object, Long>) field.get(writer.rederiving());
    }

    /// Invariant 3 (cancel's order): cancel ends the tenure and then clears the map. An admission that begins right after the clear reads no tenure, so
    /// it leaves no entry; clearing before the tenure ends lets that admission survive its tenure. SEAM: the pending map runs the admission right
    /// after its clear.
    @Test
    void invariant3_admissionRightAfterCancelsClear_leavesNoEntryBehind() throws Exception {
        var fixture = notActiveWithDeadLifeToCommit();
        var writer = fixture.writer();
        var cleared = new ClearedThen(() -> writer.clearEndedLife(A, 2L));

        writer.beginTenure();
        swapPending(writer, cleared);
        writer.cancelRederive();

        assertThat(cleared.fired()).as("instrument: the admission ran right after the clear").isTrue();
        assertThat(pendingOf(writer)).as("an entry admitted after cancel's clear outlives the tenure").isEmpty();
    }

    /// Control of the cancel-order test: the same admission right after a clear while the tenure is still current leaves an entry (the observation can see one).
    @Test
    void invariant3_control_admissionRightAfterAClearInsideTheTenure_leavesAnEntry() throws Exception {
        var fixture = notActiveWithDeadLifeToCommit();
        var writer = fixture.writer();
        var cleared = new ClearedThen(() -> writer.clearEndedLife(A, 2L));

        writer.beginTenure();
        swapPending(writer, cleared);
        cleared.clear();

        assertThat(cleared.fired()).as("instrument: the admission ran right after the clear").isTrue();
        assertThat(pendingOf(writer)).as("control: the admission inside the tenure is pending").hasSize(1);
    }

    private static final class ClearedThen extends ConcurrentHashMap<Object, Long> {
        private final AtomicBoolean fired = new AtomicBoolean();
        private final Runnable after;

        ClearedThen(Runnable after) {
            this.after = after;
        }

        boolean fired() {
            return fired.get();
        }

        @Override
        public void clear() {
            super.clear();
            if (fired.compareAndSet(false, true)) {
                after.run();
            }
        }
    }

    /// L3 (the log of a persistent refusal): a refusal that is not a commit is retried until the life is committed or the tenure ends, so the fact is
    /// not dropped; each (key, tenure) logs the refusal at WARN once, and its later ticks at DEBUG. The retries run on the test's clock: two ticks of one
    /// refusal are one feed and one run. Controls in the same test: a second key logs its own WARN, and the same key in a new tenure logs again.
    @Test
    void persistentRefusal_retriedEveryTick_logsWarnOncePerKeyAndTenure() {
        var fixture = new Fixture();
        var clock = new ManualRetryClock();
        var writer = fixture.writerOn(clock);

        fixture.ledger.set(some(ledgerOf(open(B, TOKEN_B))));
        fixture.script = _ -> refusal(RefusalKind.LEADER);
        try (var captured = LogCapture.capture(DrainLedgerWriter.class, Level.DEBUG, false)) {
            var tenure = writer.beginTenure();

            writer.rederiveGone(tenure, () -> Map.of(A, 2L));
            assertThat(captured.messages(Level.WARN).size()).as("instrument: the first attempt's refusal is logged at WARN").isEqualTo(1);
            assertThat(clock.runDue()).as("instrument: the retry's tick ran").isEqualTo(1);

            assertThat(fixture.commands).as("the refusal was submitted on both attempts: the retry continued").hasSize(2);
            assertThat(clock.queued()).as("the retry is still alive after the second refusal").isEqualTo(1);
            assertThat(captured.messages(Level.WARN).size()).as("two ticks of one refusal log one WARN").isEqualTo(1);
            assertThat(captured.messages(Level.DEBUG).size()).as("the second tick logged at DEBUG").isEqualTo(1);

            writer.rederiveGone(tenure, () -> Map.of(D, 5L));
            assertThat(captured.messages(Level.WARN).size()).as("control: another key's first refusal logs its own WARN").isEqualTo(2);

            writer.cancelRederive();
            var next = writer.beginTenure();
            writer.rederiveGone(next, () -> Map.of(A, 2L));
            assertThat(captured.messages(Level.WARN).size()).as("control: the same key in a new tenure logs again").isEqualTo(3);
        }
    }
}
