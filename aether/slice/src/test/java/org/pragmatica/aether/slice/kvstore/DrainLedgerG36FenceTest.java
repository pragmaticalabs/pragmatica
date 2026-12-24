// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.pragmatica.aether.slice.kvstore.AetherKey.DrainLedgerKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Budget;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.EndKind;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Floor;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Input;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.SettleOutcome;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.TargetRole;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Transition;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DrainEnd;
import org.pragmatica.consensus.drain.EndCause;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.drain.ReportedInstance;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #3413 P5c, ruling G36: the TransitionFenced arm admits a ledger N over the committed ledger P (the EMPTY ledger when none is committed) iff
/// (1) every entry of P, by identity (target, acceptId), stays in N's queue with started_N >= started_P, or leaves with exactly one new end naming
/// it that is a G32 row; (2) P.ends is kept: no end is removed or changed; (3) every end of N.ends \ P.ends closes an entry of P that left in this
/// step; a first write is the step from EMPTY, so it carries no ends. Clause 1 is pinned by `DrainLedgerFenceAttackV1Test` (attack1, attack2);
/// this class pins clause 2 (an end removed or changed), clause 3 (an end that closes no left entry) and the first-write rule for a row-shaped end.
///
/// Every ledger here is built by a PRODUCTION step (`DrainLedgerTransitions.apply`), never spelled out by hand, so the fixtures cannot hold a
/// state the invariant refuses; the `*_isRefused` tests are reds at 770f45c8fb, the `control_*` tests are green at head and under G36 (they bound
/// an over-strict fix: ends are preserved across steps, a production chain commits end to end, a production first ledger carries no ends).
class DrainLedgerG36FenceTest {
    private static final NodeId NODE = NodeId.nodeId("core-7").unwrap();
    private static final NodeId A = NodeId.nodeId("core-3").unwrap();
    private static final NodeId B = NodeId.nodeId("core-4").unwrap();
    private static final long TOKEN_A = 11L;
    private static final long TOKEN_B = 12L;
    private static final LeaderValue LEADER = new LeaderValue(NODE, 5L);
    private static final Budget NO_BUDGET = Budget.budget(Set.of(), Set.of());

    private KVStore<StructuredKey, Object> store;

    @BeforeEach
    void setUp() {
        store = new KVStore<>(MessageRouter.mutable(),
                              new Serializer() {
                                  @Override
                                  public <T> void write(ByteBuf buffer, T value) {}
                              },
                              new Deserializer() {
                                  @Override
                                  public <T> T read(ByteBuf buffer) {
                                      return null;
                                  }
                              });
        store.process(store.createBatch(List.of(new KVCommand.Put<>(LeaderKey.INSTANCE, LEADER))));
    }

    //----- production steps: every fixture is built by DrainLedgerTransitions.apply
    private static DrainLedger produce(Option<DrainLedger> from, Input input) {
        return ((Transition.Next) DrainLedgerTransitions.apply(from, input).unwrap()).next();
    }

    private static DrainLedger accepted(Option<DrainLedger> from, NodeId target, long token) {
        return accepted(from,
                        target,
                        token,
                        AcceptId.acceptId(UUID.randomUUID()));
    }

    private static DrainLedger accepted(Option<DrainLedger> from, NodeId target, long token, AcceptId acceptId) {
        return produce(from,
                       Input.Accept.accept(target,
                                           token,
                                           Origin.OPERATOR,
                                           acceptId,
                                           TargetRole.WORKER,
                                           NO_BUDGET,
                                           Floor.none(),
                                           0L));
    }

    private static DrainLedger started(DrainLedger from, NodeId target, long token) {
        return produce(Option.option(from),
                       Input.Authorize.authorize(target, token, false, Option.none()));
    }

    /// G35 E1 (P11a): a CLEARED withdrawal ends only the MANAGER's entry of the attempt it names, and these fixtures accept as the OPERATOR.
    /// DEAD is a fact kind: it ends an unstarted entry of any origin and records the same CANCELLED end.
    private static DrainLedger cancelled(DrainLedger from, NodeId target) {
        return produce(Option.option(from), Input.End.end(target, EndKind.DEAD));
    }

    private static DrainLedger settled(DrainLedger from, NodeId target, long token) {
        return produce(Option.option(from), Input.Settled.settled(target, token, SettleOutcome.ALL_ACKED));
    }

    //----- commits through the real KVStore (a leader transaction is the only path the arm sees)
    private static KVCommand<StructuredKey> tx(Option<Object> expected, Option<Object> replacement) {
        var mutation = new KVCommand.Mutation<StructuredKey, Object>(DrainLedgerKey.INSTANCE, expected, replacement);

        return new KVCommand.LeaderTransaction<StructuredKey, Object>(DrainLedgerKey.INSTANCE,
                                                                      "tx",
                                                                      LEADER,
                                                                      List.of(),
                                                                      List.of(mutation));
    }

    private boolean step(Option<Object> expected, Option<Object> replacement) {
        return ((KVCommand.TransactionResult) store.process(store.createBatch(List.of(tx(expected, replacement))))
                                                   .getFirst()).accepted();
    }

    private boolean firstWrite(DrainLedger ledger) {
        return step(Option.none(), Option.option(ledger));
    }

    private boolean replace(DrainLedger committed, DrainLedger next) {
        return step(Option.option(committed), Option.option(next));
    }

    private DrainLedger committed(DrainLedger ledger) {
        assertThat(firstWrite(ledger)).as("setup: a production first ledger commits").isTrue();

        return ledger;
    }

    private DrainLedger next(DrainLedger from, DrainLedger to) {
        assertThat(replace(from, to)).as("setup: a production step commits").isTrue();

        return to;
    }

    private Object stored() {
        return store.get(DrainLedgerKey.INSTANCE)
                    .or((Object) null);
    }

    //----- G36 clause 1: an entry is identified by (target, acceptId), and an entry that left is closed
    /// An UNSTARTED entry is swapped for another accept of the same target with no end: the target is unchanged, so only the acceptId tells that the
    /// entry left, and a started flag that does not drop cannot object. Control in the same run: the production supersede (with its end) commits.
    @Test
    void clause1_unstartedEntry_swappedByAcceptIdWithoutAnEnd_isRefused() {
        var open = committed(accepted(Option.none(), A, TOKEN_A));
        var swapped = accepted(Option.none(), A, TOKEN_A);
        var superseded = accepted(Option.option(open), A, TOKEN_B);

        assertThat(swapped.queue().getFirst().acceptId()).as("setup: another accept of the same target")
                  .isNotEqualTo(open.queue().getFirst().acceptId());
        assertThat(superseded.ends()).as("setup: the production supersede records the end").hasSize(1);
        assertThat(replace(open, swapped)).as("the swap leaves the old accept without an end").isFalse();
        assertThat(replace(open, superseded)).as("the writer's own supersede").isTrue();
    }

    /// The entry's target is swapped while its acceptId is kept and no end is recorded: the acceptId alone cannot tell that the entry left, so the
    /// identity is the pair (target, acceptId). Control in the same run: the production supersede of the original target commits.
    @Test
    void clause1_entryWithTargetSwappedAndAcceptIdKept_withoutAnEnd_isRefused() {
        var open = committed(accepted(Option.none(), A, TOKEN_A));
        var keptId = open.queue().getFirst().acceptId();
        var retargeted = accepted(Option.none(), B, TOKEN_B, keptId);
        var superseded = accepted(Option.option(open), A, TOKEN_B);

        assertThat(retargeted.queue().getFirst().acceptId()).as("setup: the acceptId is kept").isEqualTo(keptId);
        assertThat(retargeted.queue().getFirst().target()).as("setup: the target differs")
                  .isNotEqualTo(open.queue().getFirst().target());
        assertThat(retargeted.ends()).as("setup: no end is recorded").isEmpty();
        assertThat(replace(open, retargeted)).as("the retarget leaves the old entry without an end").isFalse();
        assertThat(replace(open, superseded)).as("the writer's own supersede").isTrue();
    }

    //----- G36 clause 2: P.ends is kept
    /// An end of a committed ledger is removed in a step that closes nothing: no entry left, so a delta check that looks only at departed entries
    /// admits it. Control in the same run: the production END commits.
    @Test
    void clause2_anEndRemoved_isRefused() {
        var open = committed(accepted(Option.none(), A, TOKEN_A));
        var ended = next(open, cancelled(open, A));

        assertThat(ended.ends()).as("setup: the production end is recorded").hasSize(1);
        assertThat(replace(ended,
                           DrainLedger.drainLedger(List.of(),
                                                   List.of()))).as("the committed end removed")
                  .isFalse();
        assertThat(stored()).isSameAs(ended);
    }

    /// One of two committed ends is removed while a new entry is appended in the same step (the append hides the removal from a count check).
    @Test
    void clause2_oneOfTwoEndsRemoved_whileAnEntryIsAppended_isRefused() {
        var both = accepted(Option.option(accepted(Option.none(), A, TOKEN_A)),
                            B,
                            TOKEN_B);
        var open = committed(both);
        var afterA = next(open, cancelled(open, A));
        var afterBoth = next(afterA, cancelled(afterA, B));
        var dropsA = DrainLedger.drainLedger(List.of(),
                                             afterBoth.ends().stream().filter(end -> !end.target()
                                                                                         .equals(A)).toList());

        assertThat(afterBoth.ends()).as("setup: two production ends").hasSize(2);
        assertThat(replace(afterBoth, dropsA)).as("the end of A removed").isFalse();
    }

    /// G36.1: the one admitted replacement is a target's end by the new end of an entry of that target that left in this step. Here the end of A
    /// is removed while B's entry leaves with a legal end of its own: the step closes something, but the end it removes belongs to another target.
    @Test
    void clause2_anEndOfAnotherTargetRemoved_whileALegalEndIsAdded_isRefused() {
        var open = committed(accepted(Option.none(), A, TOKEN_A));
        var ended = next(open, cancelled(open, A));
        var withB = next(ended, accepted(Option.option(ended), B, TOKEN_B));
        var afterB = cancelled(withB, B);
        var dropsA = DrainLedger.drainLedger(afterB.queue(),
                                             afterB.ends().stream().filter(end -> end.target()
                                                                                     .equals(B)).toList());

        assertThat(afterB.ends()).as("setup: production keeps A's end and adds B's").hasSize(2);
        assertThat(replace(withB, dropsA)).as("A's end removed beside B's legal end").isFalse();
        assertThat(stored()).isSameAs(withB);
    }

    /// An end rewritten to another G32 row (CANCELLED -> TERMINATED, both unstarted unauthorized): no entry left and the shape is a table row, so
    /// only "no end is changed" refuses it. attack3 pins the same clause with an UNKNOWN end.
    @Test
    void clause2_anEndChangedToAnotherRow_isRefused() {
        var open = committed(accepted(Option.none(), A, TOKEN_A));
        var ended = next(open, cancelled(open, A));
        var original = ended.ends().getFirst();
        var changed = DrainEnd.drainEnd(original.target(),
                                        original.acceptId(),
                                        original.processToken(),
                                        EndCause.TERMINATED,
                                        original.authorized(),
                                        original.incarnation());

        assertThat(original.cause()).as("setup: the production end is CANCELLED").isEqualTo(EndCause.CANCELLED);
        assertThat(replace(ended,
                           DrainLedger.drainLedger(List.of(),
                                                   List.of(changed)))).as("CANCELLED rewritten to TERMINATED")
                  .isFalse();
    }

    //----- G36 clause 3: an end closes an entry that left in this step
    /// An end for an identity that was never in P, appended while the queue is unchanged: nothing left, so nothing may be closed.
    @Test
    void clause3_anEndForAnIdentityOfNoEntry_isRefused() {
        var open = committed(accepted(Option.none(), A, TOKEN_A));
        var stray = DrainEnd.drainEnd(B,
                                      AcceptId.acceptId(UUID.randomUUID()),
                                      TOKEN_B,
                                      EndCause.COMPLETED,
                                      false,
                                      0L);

        assertThat(replace(open,
                           DrainLedger.drainLedger(open.queue(),
                                                   List.of(stray)))).as("a stray end, queue unchanged")
                  .isFalse();
        assertThat(stored()).isSameAs(open);
    }

    /// An end that names an entry which STAYS in the queue (same identity): the entry did not leave, so the end closes nothing.
    @Test
    void clause3_anEndNamingAnEntryThatStays_isRefused() {
        var open = committed(accepted(Option.none(), A, TOKEN_A));
        var entry = open.queue().getFirst();
        var premature = DrainEnd.drainEnd(entry.target(),
                                          entry.acceptId(),
                                          entry.processToken(),
                                          EndCause.CANCELLED,
                                          false,
                                          0L);

        assertThat(replace(open,
                           DrainLedger.drainLedger(open.queue(),
                                                   List.of(premature)))).as("entry stays, end appended")
                  .isFalse();
    }

    /// One entry leaves with its legal end and a second end names an identity that never was in P: the extra end closes no left entry.
    @Test
    void clause3_anExtraEndBesideALegalOne_isRefused() {
        var open = committed(accepted(Option.none(), A, TOKEN_A));
        var legal = cancelled(open, A).ends().getFirst();
        var stray = DrainEnd.drainEnd(B,
                                      AcceptId.acceptId(UUID.randomUUID()),
                                      TOKEN_B,
                                      EndCause.COMPLETED,
                                      false,
                                      0L);

        assertThat(replace(open,
                           DrainLedger.drainLedger(List.of(),
                                                   List.of(legal, stray)))).as("legal end plus a stray one")
                  .isFalse();
    }

    //----- G36: a first write is the step from EMPTY and carries no ends
    /// A first ledger whose only content is a row-shaped end (COMPLETED, authorized, a G32 row for a started entry): the table admits the shape,
    /// the empty ledger has no entry for it to close. attack4 pins the UNKNOWN end; this one is the case a table-only first-write check admits.
    @Test
    void firstWrite_carryingARowShapedEnd_isRefused() {
        var end = DrainEnd.drainEnd(A,
                                    AcceptId.acceptId(UUID.randomUUID()),
                                    TOKEN_A,
                                    EndCause.COMPLETED,
                                    true,
                                    0L);

        assertThat(firstWrite(DrainLedger.drainLedger(List.of(),
                                                      List.of(end)))).as("a first write with a row-shaped end")
                  .isFalse();
        assertThat(stored()).as("nothing committed").isNull();
    }

    /// The same with an open entry beside the end: a first write carries no ends whatever else it carries.
    @Test
    void firstWrite_carryingAnEndBesideAnOpenEntry_isRefused() {
        var open = accepted(Option.none(), A, TOKEN_A);
        var end = DrainEnd.drainEnd(B,
                                    AcceptId.acceptId(UUID.randomUUID()),
                                    TOKEN_B,
                                    EndCause.CANCELLED,
                                    false,
                                    0L);

        assertThat(firstWrite(DrainLedger.drainLedger(open.queue(),
                                                      List.of(end)))).as("first write: open entry plus an end")
                  .isFalse();
    }

    //----- controls: green at head and under G36
    /// A production chain commits end to end through the arm: ACCEPT (first write), AUTHORIZE (same identity, started), SETTLED (the started entry
    /// leaves with COMPLETED, authorized), then removal of the empty-queue ledger.
    @Test
    void control_aProductionChain_commitsEndToEnd() {
        var open = committed(accepted(Option.none(), A, TOKEN_A));
        var running = next(open, started(open, A, TOKEN_A));
        var done = next(running, settled(running, A, TOKEN_A));

        assertThat(done.queue()).as("setup: the entry left").isEmpty();
        assertThat(step(Option.option(done), Option.none())).as("an empty-queue ledger is removable").isTrue();
        assertThat(stored()).isNull();
    }

    /// The committed ends survive a step that appends another entry: a fix that rebuilt `ends` from the departed entries alone would refuse this.
    @Test
    void control_committedEnds_surviveAStepThatAppendsAnEntry() {
        var open = committed(accepted(Option.none(), A, TOKEN_A));
        var ended = next(open, cancelled(open, A));
        var appended = accepted(Option.option(ended), B, TOKEN_B);

        assertThat(appended.ends()).as("setup: production keeps the end").isEqualTo(ended.ends());
        assertThat(replace(ended, appended)).as("append keeps the committed end").isTrue();
        assertThat(stored()).isSameAs(appended);
    }

    /// G36 clause 2 allows exactly one change of a committed end: a target's NEW end replaces its earlier one (INV-L2, `endsWith`). A target that
    /// ended, was accepted again and ends again must commit; a fix that required every committed end to survive verbatim would refuse the writer.
    @Test
    void control_aTargetsNewEnd_replacesItsEarlierEnd_commits() {
        var open = committed(accepted(Option.none(), A, TOKEN_A));
        var ended = next(open, cancelled(open, A));
        var again = next(ended, accepted(Option.option(ended), A, TOKEN_B));
        var endedAgain = cancelled(again, A);

        assertThat(endedAgain.ends()).as("setup: production replaces the earlier end of A")
                  .hasSize(1)
                  .doesNotContainAnyElementsOf(ended.ends());
        assertThat(replace(again, endedAgain)).as("the replaced end is the writer's own step").isTrue();
        assertThat(stored()).isSameAs(endedAgain);
    }

    /// G36's premise (b): no production step from the EMPTY ledger yields an end. Every Input applied to `Option.none()` is either unchanged or a
    /// ledger with no ends.
    @Test
    void control_firstLedger_everyProductionInput_carriesNoEnds() {
        var reported = ReportedInstance.reportedInstance("pod", "p-1").unwrap();
        var inputs = List.<Input> of(Input.Accept.accept(A,
                                                         TOKEN_A,
                                                         Origin.OPERATOR,
                                                         AcceptId.acceptId(UUID.randomUUID()),
                                                         TargetRole.WORKER,
                                                         NO_BUDGET,
                                                         Floor.none(),
                                                         0L),
                                     Input.Accept.accept(A,
                                                         TOKEN_A,
                                                         Origin.OPERATOR,
                                                         AcceptId.acceptId(UUID.randomUUID()),
                                                         TargetRole.CORE,
                                                         Budget.budget(Set.of(A, B, NODE), Set.of(A, B, NODE)),
                                                         Floor.none(),
                                                         0L),
                                     Input.Settled.settled(A, TOKEN_A, SettleOutcome.ALL_ACKED),
                                     Input.Attested.attested(A, AcceptId.acceptId(UUID.randomUUID()), TOKEN_A),
                                     Input.End.end(A,
                                                   EndKind.CLEARED,
                                                   AcceptId.acceptId(UUID.randomUUID()),
                                                   0L),
                                     Input.Authorize.authorize(A, TOKEN_A, false, Option.none()),
                                     Input.TokenRetired.tokenRetired(A, TOKEN_A),
                                     Input.NewProcess.newProcess(A, TOKEN_B),
                                     Input.IdentityRemoved.identityRemoved(A, TargetRole.WORKER),
                                     Input.Terminated.terminated(A, TOKEN_A, reported));
        var endsProduced = inputs.stream()
                                 .map(input -> DrainLedgerTransitions.apply(Option.none(),
                                                                            input)
                                                                     .unwrap())
                                 .filter(Transition.Next.class::isInstance)
                                 .map(Transition.Next.class::cast)
                                 .mapToInt(next -> next.next()
                                                       .ends()
                                                       .size())
                                 .sum();

        assertThat(inputs).as("one input per production Input kind").hasSize(10);
        assertThat(endsProduced).as("ends carried by any ledger a production step builds from EMPTY").isZero();
    }
}
