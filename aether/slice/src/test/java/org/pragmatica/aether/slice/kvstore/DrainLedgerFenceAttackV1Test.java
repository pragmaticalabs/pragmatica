// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;
import java.util.UUID;

import org.pragmatica.aether.slice.kvstore.AetherKey.DrainLedgerKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DrainEnd;
import org.pragmatica.consensus.drain.EndCause;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Verifier v3413p5c1 attacks on the TransitionFenced arm (G10/G32), every commit through the real KVStore. The `attack*` tests assert the
/// ruling's behaviour (refused); the `control*` tests are green on any correct arm.
class DrainLedgerFenceAttackV1Test {
    private static final NodeId NODE = NodeId.nodeId("core-7").unwrap();
    private static final NodeId HEAD = NodeId.nodeId("core-3").unwrap();
    private static final LeaderValue LEADER = new LeaderValue(NODE, 5L);
    private static final AcceptId HEAD_ACCEPT = AcceptId.acceptId(UUID.randomUUID());
    private static final AcceptId NEW_ACCEPT = AcceptId.acceptId(UUID.randomUUID());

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

    private static OpenDrain entry(AcceptId acceptId, boolean started) {
        return OpenDrain.openDrain(HEAD, acceptId, 7L, Origin.OPERATOR, started, Option.none(), 0L);
    }

    private static DrainEnd end(AcceptId acceptId, EndCause cause, boolean authorized) {
        return DrainEnd.drainEnd(HEAD, acceptId, 7L, cause, authorized, 0L);
    }

    private static DrainLedger ledger(List<OpenDrain> queue, List<DrainEnd> ends) {
        return DrainLedger.drainLedger(queue, ends);
    }

    private static KVCommand<StructuredKey> tx(Option<Object> expected, Option<Object> replacement) {
        var mutation = new KVCommand.Mutation<StructuredKey, Object>(DrainLedgerKey.INSTANCE, expected, replacement);

        return new KVCommand.LeaderTransaction<StructuredKey, Object>(DrainLedgerKey.INSTANCE, "tx", LEADER, List.of(), List.of(mutation));
    }

    private boolean step(Option<Object> expected, Option<Object> replacement) {
        return ((KVCommand.TransactionResult) store.process(store.createBatch(List.of(tx(expected, replacement)))).getFirst()).accepted();
    }

    private boolean replace(DrainLedger committed, DrainLedger next) {
        return step(Option.option(committed), Option.option(next));
    }

    private DrainLedger commitInitial(DrainLedger initial) {
        assertThat(step(Option.none(), Option.option(initial))).as("setup: the ledger commits").isTrue();

        return initial;
    }

    private Object stored() {
        return store.get(DrainLedgerKey.INSTANCE).or((Object) null);
    }

    /// G10 failure input 1 in one commit: the started entry HEAD_ACCEPT leaves `queue` (a new accept of the same target takes its place) with no end.
    @Test
    void attack1_startedHead_replacedInPlaceByANewAcceptOfTheSameTarget_withNoEnd_isRefused() {
        var committed = commitInitial(ledger(List.of(entry(HEAD_ACCEPT, true)), List.of()));

        assertThat(replace(committed, ledger(List.of(entry(NEW_ACCEPT, false)), List.of())))
                .as("started entry HEAD_ACCEPT left the queue with no end (same target, new acceptId)")
                .isFalse();
    }

    /// G32 failure input "a started entry dequeued with SUPERSEDED", reached in two commits: un-start in place, then end as unstarted.
    @Test
    void attack2_startedHead_unstartedInPlace_thenEndedSuperseded_isRefused() {
        var committed = commitInitial(ledger(List.of(entry(HEAD_ACCEPT, true)), List.of()));
        var unstarted = ledger(List.of(entry(HEAD_ACCEPT, false)), List.of());
        var first = replace(committed, unstarted);
        var second = first && replace(unstarted, ledger(List.of(), List.of(end(HEAD_ACCEPT, EndCause.SUPERSEDED, false))));

        assertThat(List.of(first, second)).as("[un-start accepted, SUPERSEDED end of the once-started entry accepted]")
                                          .contains(false);
    }

    /// G32 invariant on the committed ledger: a started entry ended legally, then its end rewritten to UNKNOWN by the next commit.
    @Test
    void attack3_legalEnd_rewrittenToUnknownInTheNextCommit_isRefused() {
        var committed = commitInitial(ledger(List.of(entry(HEAD_ACCEPT, true)), List.of()));
        var ended = ledger(List.of(), List.of(end(HEAD_ACCEPT, EndCause.COMPLETED, true)));

        assertThat(replace(committed, ended)).as("control: the legal COMPLETED end commits").isTrue();
        assertThat(replace(ended, ledger(List.of(), List.of(end(HEAD_ACCEPT, EndCause.UNKNOWN, true)))))
                .as("an end rewritten to UNKNOWN")
                .isFalse();
    }

    /// Brief attack 4: a first write (no committed value) that already carries an end outside the table.
    @Test
    void attack4_firstWrite_carryingAnUnknownEnd_isRefused() {
        assertThat(step(Option.none(), Option.option(ledger(List.of(), List.of(end(HEAD_ACCEPT, EndCause.UNKNOWN, false))))))
                .as("first write carrying an UNKNOWN end")
                .isFalse();
    }

    /// Control: the writer's own supersede (ACCEPT over an unstarted entry of the same target, DrainLedgerTransitions.appended) commits.
    @Test
    void control_unstartedHead_supersededInPlace_withItsEnd_commits() {
        var committed = commitInitial(ledger(List.of(entry(HEAD_ACCEPT, false)), List.of()));

        assertThat(replace(committed, ledger(List.of(entry(NEW_ACCEPT, false)), List.of(end(HEAD_ACCEPT, EndCause.SUPERSEDED, false)))))
                .isTrue();
    }

    /// Control, attack 3 of the brief: an append and a removal of the same ledger in ONE batch apply in order; the removal, read against the
    /// committed ledger the append left, fails EXPECTED, so the open entry survives on every replica.
    @Test
    void control_appendThenRemoval_inOneBatch_leavesTheAppendedLedger() {
        var empty = commitInitial(ledger(List.of(), List.of()));
        var appended = ledger(List.of(entry(HEAD_ACCEPT, false)), List.of());
        var results = store.process(store.createBatch(List.of(tx(Option.option(empty), Option.option(appended)),
                                                              tx(Option.option(empty), Option.none()))));

        assertThat(results.stream().map(r -> ((KVCommand.TransactionResult) r).accepted()).toList()).containsExactly(true, false);
        assertThat(stored()).isEqualTo(appended);
    }

    /// Control: removal admitted only on an empty queue, then removal of the absent key is no-op-refused or no-op; the ledger stays absent.
    @Test
    void control_removalOfAbsentLedger_leavesItAbsent() {
        step(Option.none(), Option.none());

        assertThat(stored()).isNull();
    }
}
