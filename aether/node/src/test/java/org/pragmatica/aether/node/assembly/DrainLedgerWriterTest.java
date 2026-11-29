// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.aether.node.assembly.DrainLedgerWriter.Failure;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Budget;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.EndKind;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.TargetRole;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVCommand.RefusalKind;
import org.pragmatica.cluster.state.kvstore.KVCommand.TransactionResult;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;

import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;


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
        Function<Integer, Option<KVCommand.Refusal>> script = _ -> none();
        Option<LeaderValue> authority = some(LEADER);

        DrainLedgerWriter writer() {
            return DrainLedgerWriter.drainLedgerWriter(ledger::get, () -> authority, this::submit, tokens, DrainCommandRegistry.drainCommandRegistry());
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
                                   none());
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
                                    TargetRole.CORE,
                                    () -> ROOMY)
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
                                    TargetRole.CORE,
                                    () -> ROOMY)
                            .await();

        assertThat(refused.isFailure()).isTrue();
        refused.onFailure(cause -> assertThat(cause).isInstanceOf(Failure.NoBootToken.class));
        assertThat(fixture.commands).as("a refused ACCEPT reaches no commit").isEmpty();
        fixture.tokens.admit(A, TOKEN_A);
        var control = writer.accept(A,
                                    Origin.OPERATOR,
                                    AcceptId.acceptId(UUID.randomUUID()),
                                    TargetRole.CORE,
                                    () -> ROOMY)
                            .await();

        assertThat(control.isSuccess()).as("the same writer commits once the token is recorded").isTrue();
        assertThat(fixture.commands).hasSize(1);
    }

    @Test
    void end_ofAnUnstartedEntry_commitsTheLedgerWithTheEntryEnded() {
        var fixture = new Fixture();
        var committed = ledgerOf(open(A, TOKEN_A));

        fixture.ledger.set(some(committed));
        var result = fixture.writer().end(A, EndKind.CLEARED).await();

        assertThat(result.isSuccess()).isTrue();
        assertThat(fixture.commands).hasSize(1);
        assertThat(fixture.commands.getFirst().mutations().getFirst().expected().unwrap()).isEqualTo(committed);
        assertThat(fixture.committedReplacement(0).queue()).isEmpty();
        assertThat(fixture.committedReplacement(0).ends()).singleElement()
                  .satisfies(end -> assertThat(end.target()).isEqualTo(A));
    }

    @Test
    void end_withNoEntryForTheTarget_isRefusedWithoutACommit() {
        var fixture = new Fixture();

        fixture.ledger.set(some(ledgerOf(open(B, TOKEN_B))));
        var result = fixture.writer().end(A, EndKind.CLEARED).await();

        assertThat(result.isFailure()).as("G28: Unchanged is a refusal for END as for ACCEPT").isTrue();
        result.onFailure(cause -> assertThat(cause).isInstanceOf(DrainLedgerWriter.Failure.NotHeld.class));
        assertThat(fixture.commands).as("a step that changes nothing commits nothing").isEmpty();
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
                                    TargetRole.CORE,
                                    () -> ROOMY)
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
                                    TargetRole.CORE,
                                    () -> ROOMY)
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
                                    TargetRole.CORE,
                                    () -> ROOMY)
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
                                    TargetRole.CORE,
                                    () -> ROOMY)
                            .await();

        assertThat(result.isFailure()).isTrue();
        result.onFailure(cause -> assertThat(cause).isSameAs(Failure.NotActive.NOT_ACTIVE));
        assertThat(fixture.commands).isEmpty();
    }
}
