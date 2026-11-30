// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.slice.kvstore.AetherKey.DrainLedgerKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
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


/// #3413 P5c lane A, ruling G10 (R3-F7): step legality of the drain ledger is an APPLIER arm (`TransitionFenced`), so every commit is driven
/// through the real `KVStore` and never through `DrainLedger.apply`. The arm refuses a commit in which a started head leaves the queue without
/// reappearing in `ends` with a cause allowed for the step (E1 COMPLETED, E2 SUPERSEDED, E3 CANCELLED, E5 ATTESTED), and refuses an end whose
/// cause is outside that set. It cannot check E1's evidence (a pong is not committed): a wrong cause is refused, a false claim is not.
///
/// Reds (fail until the arm exists): the `*_isRefused` tests. Controls (green now and after): the `*_commits` tests, which prove each legal end
/// commits and a non-ledger value is untouched, and the `*_isClosed` tests, which pin that the bare and fenced paths cannot commit a ledger at all
/// (so they need no arm). Every ledger commit here, including the setup, is a leader transaction: the only path `armAdmits` sees.
///
/// Marked guesses, to be settled by the CTO: (1) E4 TERMINATED is a legal started dequeue (r5:198) though G10's text lists only E1-E3 and E5, so
/// no test pins TERMINATED either way; (2) SUPERSEDED on a STARTED head (E2 is for an unstarted entry only) is unpinned for the same reason;
/// (3) an `UNKNOWN` cause (the wire sentinel, never minted) is taken as outside the allowed set on any entry, started or not.
class DrainLedgerTransitionFenceTest {
    private static final NodeId NODE = NodeId.nodeId("core-7").unwrap();
    private static final NodeId HEAD = NodeId.nodeId("core-3").unwrap();
    private static final NodeId OTHER = NodeId.nodeId("core-4").unwrap();
    private static final LeaderValue LEADER = new LeaderValue(NODE, 5L);
    private static final AcceptId HEAD_ACCEPT = AcceptId.acceptId(UUID.randomUUID());
    private static final AcceptId OTHER_ACCEPT = AcceptId.acceptId(UUID.randomUUID());

    private final List<Object> published = new ArrayList<>();
    private KVStore<StructuredKey, Object> store;

    @BeforeEach
    void setUp() {
        var router = MessageRouter.mutable();

        router.addRoute(ValuePut.class, (Consumer<ValuePut>) published::add);
        store = new KVStore<>(router,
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
        apply(new KVCommand.Put<>(LeaderKey.INSTANCE, LEADER));
    }

    private void apply(KVCommand<StructuredKey> command) {
        store.process(store.createBatch(List.of(command)));
    }

    private static OpenDrain entry(NodeId target, AcceptId acceptId, boolean started) {
        return OpenDrain.openDrain(target, acceptId, 7L, Origin.OPERATOR, started, Option.none());
    }

    private static OpenDrain head(boolean started) {
        return entry(HEAD, HEAD_ACCEPT, started);
    }

    private static OpenDrain other() {
        return entry(OTHER, OTHER_ACCEPT, false);
    }

    private static DrainEnd endOfHead(EndCause cause, boolean authorized) {
        return DrainEnd.drainEnd(HEAD, HEAD_ACCEPT, 7L, cause, authorized);
    }

    private static DrainLedger ledger(List<OpenDrain> queue, List<DrainEnd> ends) {
        return DrainLedger.drainLedger(queue, ends);
    }

    private DrainLedger commitInitial(DrainLedger initial) {
        assertThat(mutate(Option.none(), Option.option(initial))).as("setup: the ledger commits").isTrue();

        return initial;
    }

    private boolean mutate(Option<Object> expected, Option<Object> replacement) {
        var mutation = new KVCommand.Mutation<StructuredKey, Object>(DrainLedgerKey.INSTANCE, expected, replacement);
        var command = new KVCommand.LeaderTransaction<StructuredKey, Object>(DrainLedgerKey.INSTANCE,
                                                                             "tx",
                                                                             LEADER,
                                                                             List.of(),
                                                                             List.of(mutation));

        return ((KVCommand.TransactionResult) store.process(store.createBatch(List.of(command)))
                                                   .getFirst()).accepted();
    }

    private boolean replace(DrainLedger committed, DrainLedger next) {
        return mutate(Option.option(committed), Option.option(next));
    }

    private boolean remove(DrainLedger committed) {
        return mutate(Option.option(committed), Option.none());
    }

    private Object stored() {
        return store.get(DrainLedgerKey.INSTANCE).or((Object) null);
    }

    //----- reds: the arm refuses

    /// G10 failure input 1, the put path: a started head leaves `queue` and `ends` is empty.
    @Test
    void leaderTransaction_replacement_droppingAStartedHeadWithNoEnd_isRefused() {
        var committed = commitInitial(ledger(List.of(head(true), other()), List.of()));

        assertThat(replace(committed, ledger(List.of(other()), List.of())))
            .as("a started head left the queue with no end").isFalse();
        assertThat(stored()).as("a refused commit leaves the committed ledger").isSameAs(committed);
    }

    /// G10 failure input 1, the removal path: `leaderMayRemove` admits any `LeaderAuthorized` removal today, so a put-only check misses it.
    @Test
    void leaderTransaction_removalOfTheLedger_whileAHeadIsStarted_isRefused() {
        var committed = commitInitial(ledger(List.of(head(true)), List.of()));

        assertThat(remove(committed)).as("the whole ledger removed, started head with no end").isFalse();
        assertThat(stored()).as("a refused removal leaves the committed ledger").isSameAs(committed);
    }

    /// The end names a different target than the one that left: the departed started head still has no end of its own.
    @Test
    void leaderTransaction_replacement_withAnEndForAnotherTarget_isRefused() {
        var committed = commitInitial(ledger(List.of(head(true), other()), List.of()));
        var strangersEnd = DrainEnd.drainEnd(OTHER, OTHER_ACCEPT, 7L, EndCause.COMPLETED, true);

        assertThat(replace(committed, ledger(List.of(), List.of(strangersEnd))))
            .as("the started head and the other entry both left, only the other has an end").isFalse();
    }

    /// G10 failure input 2 on a started head: the end carries the wire sentinel, a cause no step allows.
    @Test
    void leaderTransaction_startedHeadEnded_withACauseOutsideTheAllowedSet_isRefused() {
        var committed = commitInitial(ledger(List.of(head(true)), List.of()));

        assertThat(replace(committed, ledger(List.of(), List.of(endOfHead(EndCause.UNKNOWN, true)))))
            .as("UNKNOWN is no step's cause").isFalse();
        assertThat(stored()).isSameAs(committed);
    }

    /// G10 failure input 2 on an unstarted entry (marked guess 3): the cause set binds every end, not only a started head's.
    @Test
    void leaderTransaction_unstartedEntryEnded_withACauseOutsideTheAllowedSet_isRefused() {
        var committed = commitInitial(ledger(List.of(head(false)), List.of()));

        assertThat(replace(committed, ledger(List.of(), List.of(endOfHead(EndCause.UNKNOWN, false)))))
            .as("UNKNOWN is no step's cause, started or not").isFalse();
        assertThat(stored()).isSameAs(committed);
    }

    //----- controls: a legal end commits

    /// E1: the target's own SETTLED report ends a started head as COMPLETED.
    @Test
    void leaderTransaction_startedHeadEndedCompleted_commits() {
        var committed = commitInitial(ledger(List.of(head(true), other()), List.of()));
        var next = ledger(List.of(other()), List.of(endOfHead(EndCause.COMPLETED, true)));

        assertThat(replace(committed, next)).as("E1 COMPLETED").isTrue();
        assertThat(stored()).isSameAs(next);
    }

    /// E2: an unstarted entry replaced by a newer one ends SUPERSEDED, authorized=false.
    @Test
    void leaderTransaction_unstartedEntryEndedSuperseded_commits() {
        var committed = commitInitial(ledger(List.of(head(false)), List.of()));
        var next = ledger(List.of(), List.of(endOfHead(EndCause.SUPERSEDED, false)));

        assertThat(replace(committed, next)).as("E2 SUPERSEDED").isTrue();
        assertThat(stored()).isSameAs(next);
    }

    /// E3: a worker's identity removal ends a started head as CANCELLED, authorized=true.
    @Test
    void leaderTransaction_startedHeadEndedCancelled_commits() {
        var committed = commitInitial(ledger(List.of(head(true)), List.of()));
        var next = ledger(List.of(), List.of(endOfHead(EndCause.CANCELLED, true)));

        assertThat(replace(committed, next)).as("E3 CANCELLED").isTrue();
        assertThat(stored()).isSameAs(next);
    }

    /// E5: an operator attestation ends a started head as ATTESTED.
    @Test
    void leaderTransaction_startedHeadEndedAttested_commits() {
        var committed = commitInitial(ledger(List.of(head(true)), List.of()));
        var next = ledger(List.of(), List.of(endOfHead(EndCause.ATTESTED, true)));

        assertThat(replace(committed, next)).as("E5 ATTESTED").isTrue();
        assertThat(stored()).isSameAs(next);
    }

    /// No departure at all: the started head stays and another entry is appended. A refusal rule keyed on "started" alone would fail this.
    @Test
    void leaderTransaction_replacement_keepingTheStartedHead_commits() {
        var committed = commitInitial(ledger(List.of(head(true)), List.of()));
        var next = ledger(List.of(head(true), other()), List.of());

        assertThat(replace(committed, next)).as("the head did not leave").isTrue();
        assertThat(stored()).isSameAs(next);
    }

    /// An unstarted head may leave and a started head is absent: nothing for the arm to police. Removal of an unstarted-only ledger commits.
    @Test
    void leaderTransaction_removalOfTheLedger_withNoStartedHead_commits() {
        var committed = commitInitial(ledger(List.of(head(false)), List.of()));

        assertThat(remove(committed)).as("no started head leaves").isTrue();
        assertThat(stored()).isNull();
    }

    /// A non-`DrainLedger` value is unaffected: a leader transaction replaces then removes a plain key's value.
    @Test
    void leaderTransaction_overANonLedgerValue_isUnaffected() {
        var plainKey = SliceTargetKey.sliceTargetKey(ArtifactBase.artifactBase("com.example:svc").unwrap());
        var first = mutateKey(plainKey, Option.none(), Option.option("one"));
        var second = mutateKey(plainKey, Option.option("one"), Option.option("two"));
        var third = mutateKey(plainKey, Option.option("two"), Option.none());

        assertThat(List.of(first, second, third)).as("put, replace and remove of a plain value all commit")
                                                 .containsOnly(true);
        assertThat(store.get(plainKey).or((Object) null)).isNull();
    }

    private boolean mutateKey(StructuredKey key, Option<Object> expected, Option<Object> replacement) {
        var mutation = new KVCommand.Mutation<StructuredKey, Object>(key, expected, replacement);
        var command = new KVCommand.LeaderTransaction<StructuredKey, Object>(key, "tx", LEADER, List.of(), List.of(mutation));

        return ((KVCommand.TransactionResult) store.process(store.createBatch(List.of(command)))
                                                   .getFirst()).accepted();
    }

    //----- controls: the other paths cannot commit a ledger, so they need no arm

    /// A fenced write of a ledger is refused at row 1 of `putRefusal` (SPECIAL, `LeaderAuthorized`), before any arm runs: the path never commits.
    @Test
    void fencedWrite_ofALedger_isClosed_soTheArmNeverSeesIt() {
        var committed = commitInitial(ledger(List.of(head(true), other()), List.of()));
        var write = KVCommand.FencedWrite.<StructuredKey, Object>fencedWrite(List.of(new KVCommand.Put<>(DrainLedgerKey.INSTANCE,
                                                                                                           ledger(List.of(other()),
                                                                                                                  List.of()))));
        var result = (KVCommand.TransactionResult) store.process(store.createBatch(List.of(write))).getFirst();

        assertThat(result.accepted()).as("a fenced write of a ledger").isFalse();
        assertThat(stored()).isSameAs(committed);
    }

    /// A bare `Remove` of the ledger is refused by `staleRemove` (`LeaderAuthorized`), with a witness or without: the path never commits.
    @Test
    void bareRemove_ofALedger_isClosed_soTheArmNeverSeesIt() {
        var committed = commitInitial(ledger(List.of(head(true)), List.of()));

        apply(new KVCommand.Remove<>(DrainLedgerKey.INSTANCE));
        apply(new KVCommand.Remove<>(DrainLedgerKey.INSTANCE, Option.option(committed)));
        assertThat(stored()).as("both bare removals left the ledger").isSameAs(committed);
    }

    /// A bare `Put` over a committed ledger is dropped by the key marker (see `DrainLedgerPutFenceTest`); here with the started head leaving.
    @Test
    void barePut_dropsAStartedHead_isClosed_soTheArmNeverSeesIt() {
        var committed = commitInitial(ledger(List.of(head(true)), List.of()));

        published.clear();
        apply(new KVCommand.Put<>(DrainLedgerKey.INSTANCE, ledger(List.of(), List.of(endOfHead(EndCause.COMPLETED, true)))));
        assertThat(stored()).as("the bare put was dropped").isSameAs(committed);
        assertThat(published).as("and published nothing").isEmpty();
    }
}
