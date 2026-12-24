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
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Refusal;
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
import org.pragmatica.consensus.drain.DrainView;
import org.pragmatica.consensus.drain.EndedAttempt;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #3413 G40: the ended-attempt marker is not an end. `DrainLedger.ends` means only "an entry left, with this cause"; the G39.2a marker lives in
/// `endedAttempts` (at most one AcceptId per target), written only by an END(id) that finds no entry carrying id. Every ledger a step produces is
/// built by the PRODUCTION transition function and committed through the real KVStore fence, so each red is the production order at work: (i) and
/// (ii) are the two breaking inputs of the G39.2a end-shaped marker, (iii) and (iv) are the clause 4 of the one admission function.
class DrainLedgerG40MarkerTest {
    private static final NodeId NODE = NodeId.nodeId("core-7").unwrap();
    private static final NodeId A = NodeId.nodeId("core-3").unwrap();
    private static final NodeId C = NodeId.nodeId("core-5").unwrap();
    private static final long TOKEN_A = 11L;
    private static final long TOKEN_C = 13L;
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

    private static AcceptId newId() {
        return AcceptId.acceptId(UUID.randomUUID());
    }

    private static Transition applied(Option<DrainLedger> from, Input input) {
        return DrainLedgerTransitions.apply(from, input).unwrap();
    }

    private static DrainLedger produce(Option<DrainLedger> from, Input input) {
        return ((Transition.Next) applied(from, input)).next();
    }

    private static Input.Accept acceptOf(NodeId target, long token, AcceptId id) {
        return Input.Accept.accept(target, token, Origin.OPERATOR, id, TargetRole.WORKER, NO_BUDGET, Floor.none(), 0L);
    }

    private boolean step(Option<Object> expected, Option<Object> replacement) {
        var mutation = new KVCommand.Mutation<StructuredKey, Object>(DrainLedgerKey.INSTANCE, expected, replacement);
        var command = new KVCommand.LeaderTransaction<StructuredKey, Object>(DrainLedgerKey.INSTANCE,
                                                                             "tx",
                                                                             LEADER,
                                                                             List.of(),
                                                                             List.of(mutation));

        return ((KVCommand.TransactionResult) store.process(store.createBatch(List.of(command)))
                                                   .getFirst()).accepted();
    }

    //----- (i) END(id) on the EMPTY ledger
    /// The marker is written from EMPTY, so the fence must admit it (the end-shaped marker closed no leaver and was refused here): then the late
    /// ACCEPT(id) is refused inside the step, no entry exists, and another attempt of the same target is still accepted.
    @Test
    void i_endOfAnAttemptOnTheEmptyLedger_commits_thenTheLateAcceptIsRefused_andNoEntryExists() {
        var id = newId();
        var marked = produce(Option.none(), Input.End.end(C, EndKind.CLEARED, id, 0L));

        assertThat(step(Option.none(),
                        Option.option(marked))).as("the fence admits the marker from the EMPTY ledger")
                  .isTrue();
        assertThat(marked.queue()).as("no entry exists").isEmpty();
        assertThat(marked.ends()).as("the marker is not an end").isEmpty();
        assertThat(marked.endedAttempts()).containsExactly(EndedAttempt.endedAttempt(C, id, 0L));
        var late = DrainLedgerTransitions.apply(Option.option(marked), acceptOf(C, TOKEN_C, id));

        assertThat(late.isFailure()).as("the late ACCEPT(id) is refused").isTrue();
        late.onFailure(cause -> assertThat(cause).isInstanceOf(Refusal.AttemptEnded.class));
        assertThat(produce(Option.option(marked),
                           acceptOf(C,
                                    TOKEN_C,
                                    newId())).queue()).as("another attempt is accepted")
                  .extracting(entry -> entry.target())
                  .containsExactly(C);
    }

    //----- (ii) END(id)-nothing over a COMPLETED end
    /// The marker no longer replaces the target's end record: a COMPLETED end stays, so `plannedGone` stays true (G39.2b resolved).
    @Test
    void ii_endOfAnAttemptNothingCarries_overACompletedEnd_leavesEndsUntouched_andPlannedGoneTrue() {
        var open = produce(Option.none(), acceptOf(A, TOKEN_A, newId()));
        var started = produce(Option.option(open),
                              Input.Authorize.authorize(A, TOKEN_A, false, Option.none()));
        var settled = produce(Option.option(started), Input.Settled.settled(A, TOKEN_A, SettleOutcome.ALL_ACKED));
        var marked = produce(Option.option(settled), Input.End.end(A, EndKind.CLEARED, newId(), 0L));

        assertThat(marked.ends()).as("ends unchanged by a marker step").isEqualTo(settled.ends());
        assertThat(marked.endedAttempts()).as("the marker is recorded beside it").hasSize(1);
        assertThat(DrainView.drainView(1L,
                                       settled.queue(),
                                       settled.ends()).plannedGone(A, TOKEN_A)).as("control: the COMPLETED end alone")
                  .isTrue();
        assertThat(DrainView.drainView(2L,
                                       marked.queue(),
                                       marked.ends()).plannedGone(A, TOKEN_A)).as("plannedGone after the marker")
                  .isTrue();
        assertThat(step(Option.none(), Option.option(open))).as("setup: the open ledger commits").isTrue();
        assertThat(step(Option.option(open), Option.option(started))).as("setup: the started ledger commits").isTrue();
        assertThat(step(Option.option(started),
                        Option.option(settled))).as("setup: the completed ledger commits")
                  .isTrue();
        assertThat(step(Option.option(settled),
                        Option.option(marked))).as("the marker step commits through the fence")
                  .isTrue();
    }

    //----- (iii) a marker naming an attempt an entry carries
    /// A hand-built N whose marker equals the AcceptId of an entry of N is refused, over P that holds the entry and over EMPTY (first write);
    /// control in the same run: a marker of another attempt beside the same entry is admitted.
    @Test
    void iii_aMarkerNamingAnAttemptAnEntryOfNCarries_isRefused() {
        var id = newId();
        var open = produce(Option.none(), acceptOf(C, TOKEN_C, id));
        var named = DrainLedger.drainLedger(open.queue(),
                                            open.ends(),
                                            List.of(EndedAttempt.endedAttempt(C, id, 0L)));
        var other = DrainLedger.drainLedger(open.queue(),
                                            open.ends(),
                                            List.of(EndedAttempt.endedAttempt(C, newId(), 0L)));

        assertThat(named.admits(open)).as("over P holding the entry").isFalse();
        assertThat(named.admits(DrainLedger.drainLedger(List.of(), List.of()))).as("first write").isFalse();
        assertThat(other.admits(open)).as("control: a marker of another attempt of the target").isTrue();
    }

    /// An entry of P that left in the same step as its attempt becomes a marker is the same lie: P held an entry with that AcceptId.
    @Test
    void iii_aMarkerNamingAnAttemptAnEntryOfPCarries_isRefused() {
        var id = newId();
        var open = produce(Option.none(), acceptOf(C, TOKEN_C, id));
        var left = produce(Option.option(open), Input.End.end(C, EndKind.DEAD));
        var named = DrainLedger.drainLedger(left.queue(),
                                            left.ends(),
                                            List.of(EndedAttempt.endedAttempt(C, id, 0L)));

        assertThat(left.admits(open)).as("setup: the production end of the entry is admitted").isTrue();
        assertThat(named.admits(open)).as("the entry left AND its attempt is marked").isFalse();
    }

    //----- (iv) a marker removed without a replacing END
    /// A step may not drop a marker: not on its own, not while it appends an entry of another attempt of the same target, and not by naming another attempt; a later END of the
    /// same target does not replace it (G44), and an untouched marker is kept (control). P is hand-built: the marker is the field under test.
    @Test
    void iv_aStepRemovingAMarkerWithoutAReplacingEnd_isRefused() {
        var id = newId();
        var marked = DrainLedger.drainLedger(List.of(),
                                             List.of(),
                                             List.of(EndedAttempt.endedAttempt(C, id, 0L)));
        var appended = produce(Option.none(), acceptOf(C, TOKEN_C, newId())).queue();
        var dropped = DrainLedger.drainLedger(List.of(), List.of(), List.of());
        var droppedWhileAppending = DrainLedger.drainLedger(appended, List.of(), List.of());
        var replaced = DrainLedger.drainLedger(List.of(),
                                               List.of(),
                                               List.of(EndedAttempt.endedAttempt(C, newId(), 0L)));
        var keptWhileAppending = DrainLedger.drainLedger(appended, List.of(), marked.endedAttempts());

        assertThat(dropped.admits(marked)).as("the marker simply removed").isFalse();
        assertThat(droppedWhileAppending.admits(marked)).as("the marker removed while another attempt is appended")
                  .isFalse();
        assertThat(replaced.admits(marked)).as("a later END of the same target does not replace it (G44: the marker is a value that only grows)")
                  .isFalse();
        assertThat(keptWhileAppending.admits(marked)).as("control: kept while an entry of another attempt is appended")
                  .isTrue();
    }

    /// The production steps carry the marker: an ACCEPT of another attempt of the marked target, and of another target, never removes it.
    @Test
    void iv_everyProductionStep_carriesTheMarker_andTheFenceAdmitsIt() {
        var id = newId();
        var marked = DrainLedger.drainLedger(List.of(),
                                             List.of(),
                                             List.of(EndedAttempt.endedAttempt(C, id, 0L)));
        var sameTarget = produce(Option.option(marked), acceptOf(C, TOKEN_C, newId()));
        var otherTarget = produce(Option.option(marked), acceptOf(A, TOKEN_A, newId()));
        var started = produce(Option.option(otherTarget),
                              Input.Authorize.authorize(A, TOKEN_A, false, Option.none()));
        var settled = produce(Option.option(started), Input.Settled.settled(A, TOKEN_A, SettleOutcome.ALL_ACKED));

        assertThat(List.of(sameTarget, otherTarget, started, settled)).as("every step")
                  .allSatisfy(next -> assertThat(next.endedAttempts()).isEqualTo(marked.endedAttempts()));
        assertThat(step(Option.none(), Option.option(marked))).as("setup: the marked ledger commits").isTrue();
        assertThat(step(Option.option(marked),
                        Option.option(otherTarget))).as("an ACCEPT of another target commits")
                  .isTrue();
    }
}
