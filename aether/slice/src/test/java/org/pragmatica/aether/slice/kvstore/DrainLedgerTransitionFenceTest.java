// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import org.pragmatica.aether.slice.kvstore.AetherKey.DrainLedgerKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Budget;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.EndKind;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Floor;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Input;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.TargetRole;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Transition;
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


/// #3413 P5c lane A, rulings G10 (R3-F7) and G32: step legality of the drain ledger is an APPLIER arm (`TransitionFenced`), so every commit is
/// driven through the real `KVStore` and never through `DrainLedger.apply`. G32 restates the allowed set from the r5 section 2.1 table: every
/// entry that leaves `queue` appears in `ends` with a (started, kind, authorized) triple of that table, and `authorized == started`. A started
/// entry ends COMPLETED (E1), TERMINATED (E4), ATTESTED (E5) or CANCELLED authorized (E3); an unstarted one COMPLETED, TERMINATED, ATTESTED,
/// SUPERSEDED (E2) or CANCELLED unauthorized; UNKNOWN is never allowed. A removal of a ledger with any open entry is refused; an empty queue is
/// admitted. The arm cannot check E1's evidence (a pong is not committed) nor that a started CANCELLED entry is a worker, unless the entry carries it.
///
/// Reds (fail until the arm exists): the `*_isRefused` tests. Controls (green now and after): the `*_commits` tests, which prove each legal end
/// commits and a non-ledger value is untouched, and the `*_isClosed` tests, which pin that the bare and fenced paths cannot commit a ledger at all
/// (so they need no arm). Every ledger commit here, including the setup, is a leader transaction: the only path `armAdmits` sees.
///
/// Marked guesses: (1) `UNKNOWN` (the wire sentinel, never minted) is refused on any entry, started or not; (2) a started CANCELLED end is tested
/// only as authorized (the arm cannot tell E3's worker role, G32 stated limit) in the named tests; (3) the named tests cover the G32 failure
/// inputs and one control per row family, and `everyStartedKindAuthorizedTriple_commitsIffItIsInTheTable` drives ALL cells (2 started x 7 kinds
/// x 2 authorized = 28; the brief said 18) against a table spelled out independently of the production one.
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
        return OpenDrain.openDrain(target, acceptId, 7L, Origin.OPERATOR, started, Option.none(), 0L);
    }

    private static OpenDrain head(boolean started) {
        return entry(HEAD, HEAD_ACCEPT, started);
    }

    private static OpenDrain other() {
        return entry(OTHER, OTHER_ACCEPT, false);
    }

    private static DrainEnd endOfHead(EndCause cause, boolean authorized) {
        return DrainEnd.drainEnd(HEAD, HEAD_ACCEPT, 7L, cause, authorized, 0L);
    }

    private static DrainLedger ledger(List<OpenDrain> queue, List<DrainEnd> ends) {
        return DrainLedger.drainLedger(queue, ends);
    }

    /// A first ledger by the production step (G36: a first write is the step from EMPTY and carries no ends).
    private static DrainLedger productionAccept() {
        var accept = Input.Accept.accept(HEAD,
                                         7L,
                                         Origin.OPERATOR,
                                         HEAD_ACCEPT,
                                         TargetRole.WORKER,
                                         Budget.budget(Set.of(), Set.of()),
                                         Floor.none(),
                                         0L);

        return ((Transition.Next) DrainLedgerTransitions.apply(Option.none(),
                                                               accept)
                                                        .unwrap()).next();
    }

    /// The production END of the unstarted entry of `from`: an empty queue and one end. DEAD is a fact kind (it ends an entry of any origin; P11a G35 E1
    /// scopes the CLEARED withdrawal to the MANAGER's entry, and this fixture accepts as the OPERATOR).
    private static DrainLedger productionEnd(DrainLedger from) {
        var end = Input.End.end(HEAD, EndKind.DEAD);

        return ((Transition.Next) DrainLedgerTransitions.apply(Option.option(from),
                                                               end)
                                                        .unwrap()).next();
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
        return store.get(DrainLedgerKey.INSTANCE)
                    .or((Object) null);
    }

    //----- reds: the arm refuses
    /// G10 failure input 1, the put path: a started head leaves `queue` and `ends` is empty.
    @Test
    void leaderTransaction_replacement_droppingAStartedHeadWithNoEnd_isRefused() {
        var committed = commitInitial(ledger(List.of(head(true), other()), List.of()));

        assertThat(replace(committed,
                           ledger(List.of(other()),
                                  List.of()))).as("a started head left the queue with no end")
                  .isFalse();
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
        var strangersEnd = DrainEnd.drainEnd(OTHER, OTHER_ACCEPT, 7L, EndCause.COMPLETED, false, 0L);

        assertThat(replace(committed,
                           ledger(List.of(),
                                  List.of(strangersEnd)))).as("the started head and the other entry both left, only the other has an end")
                  .isFalse();
    }

    /// An end that names the departed head's target but another accept: it is no end of that entry, so the started head still has none.
    @Test
    void leaderTransaction_replacement_withAnEndOfAnotherAccept_isRefused() {
        var committed = commitInitial(ledger(List.of(head(true)), List.of()));
        var otherAccept = DrainEnd.drainEnd(HEAD, OTHER_ACCEPT, 7L, EndCause.COMPLETED, true, 0L);

        assertThat(replace(committed,
                           ledger(List.of(),
                                  List.of(otherAccept)))).as("the end is of another accept")
                  .isFalse();
        assertThat(stored()).isSameAs(committed);
    }

    /// An end that carries the departed head's accept and a legal triple but names ANOTHER target: identity is (target, acceptId), so it closes nothing.
    @Test
    void leaderTransaction_replacement_withAnEndOfTheHeadsAcceptNamingAnotherTarget_isRefused() {
        var committed = commitInitial(ledger(List.of(head(true)), List.of()));
        var otherTarget = DrainEnd.drainEnd(OTHER, HEAD_ACCEPT, 7L, EndCause.COMPLETED, true, 0L);

        assertThat(replace(committed,
                           ledger(List.of(),
                                  List.of(otherTarget)))).as("the end names another target")
                  .isFalse();
        assertThat(stored()).isSameAs(committed);
    }

    /// G10 failure input 2 on a started head: the end carries the wire sentinel, a cause no step allows.
    @Test
    void leaderTransaction_startedHeadEnded_withACauseOutsideTheAllowedSet_isRefused() {
        var committed = commitInitial(ledger(List.of(head(true)), List.of()));

        assertThat(replace(committed,
                           ledger(List.of(),
                                  List.of(endOfHead(EndCause.UNKNOWN, true))))).as("UNKNOWN is no step's cause")
                  .isFalse();
        assertThat(stored()).isSameAs(committed);
    }

    /// G10 failure input 2 on an unstarted entry (marked guess 3): the cause set binds every end, not only a started head's.
    @Test
    void leaderTransaction_unstartedEntryEnded_withACauseOutsideTheAllowedSet_isRefused() {
        var committed = commitInitial(ledger(List.of(head(false)), List.of()));

        assertThat(replace(committed,
                           ledger(List.of(),
                                  List.of(endOfHead(EndCause.UNKNOWN, false))))).as("UNKNOWN is no step's cause, started or not")
                  .isFalse();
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

    /// G32: a removal of a ledger holding ANY open entry is refused, started or not, because every open entry would leave without an end.
    @Test
    void leaderTransaction_removalOfTheLedger_withOnlyUnstartedEntries_isRefused() {
        var committed = commitInitial(ledger(List.of(head(false), other()), List.of()));

        assertThat(remove(committed)).as("every open entry would leave without an end").isFalse();
        assertThat(stored()).as("a refused removal leaves the committed ledger").isSameAs(committed);
    }

    /// G32 control: a ledger with an empty queue (only ends) is admitted for removal.
    @Test
    void leaderTransaction_removalOfTheLedger_withAnEmptyQueue_commits() {
        var open = commitInitial(productionAccept());
        var ended = productionEnd(open);

        assertThat(ended.queue()).as("setup: the production END emptied the queue").isEmpty();
        assertThat(ended.ends()).as("setup: and recorded the end").hasSize(1);
        assertThat(replace(open, ended)).as("setup: the production end commits").isTrue();
        assertThat(remove(ended)).as("no open entry leaves").isTrue();
        assertThat(stored()).isNull();
    }

    /// G32 control, E4: the provider's TERMINATED ends a started head, authorized=true (r5:198; G10's list had dropped it).
    @Test
    void leaderTransaction_startedHeadEndedTerminated_commits() {
        var committed = commitInitial(ledger(List.of(head(true)), List.of()));
        var next = ledger(List.of(), List.of(endOfHead(EndCause.TERMINATED, true)));

        assertThat(replace(committed, next)).as("E4 TERMINATED").isTrue();
        assertThat(stored()).isSameAs(next);
    }

    /// G32 controls: an unstarted entry may end TERMINATED or CANCELLED, authorized=false (authorized == started).
    @Test
    void leaderTransaction_unstartedEntryEndedTerminatedOrCancelled_commits() {
        var terminated = commitInitial(ledger(List.of(head(false)), List.of()));
        var afterTerminated = ledger(List.of(), List.of(endOfHead(EndCause.TERMINATED, false)));

        assertThat(replace(terminated, afterTerminated)).as("unstarted TERMINATED, authorized=false").isTrue();
        assertThat(mutate(Option.option(afterTerminated),
                          Option.none())).as("empty queue, cleared for the next case")
                  .isTrue();
        var cancelled = commitInitial(ledger(List.of(head(false)), List.of()));
        var afterCancelled = ledger(List.of(), List.of(endOfHead(EndCause.CANCELLED, false)));

        assertThat(replace(cancelled, afterCancelled)).as("unstarted CANCELLED, authorized=false").isTrue();
    }

    /// G32 failure input: a started entry dequeued with SUPERSEDED (E2 is for an unstarted entry), authorized=true as the entry was started.
    @Test
    void leaderTransaction_startedHeadEndedSuperseded_isRefused() {
        var committed = commitInitial(ledger(List.of(head(true)), List.of()));

        assertThat(replace(committed,
                           ledger(List.of(),
                                  List.of(endOfHead(EndCause.SUPERSEDED, true))))).as("SUPERSEDED is no started entry's end")
                  .isFalse();
        assertThat(stored()).isSameAs(committed);
    }

    /// G32 failure input: a started entry dequeued with CANCELLED authorized=false (E3 is authorized).
    @Test
    void leaderTransaction_startedHeadEndedCancelledUnauthorized_isRefused() {
        var committed = commitInitial(ledger(List.of(head(true)), List.of()));

        assertThat(replace(committed,
                           ledger(List.of(),
                                  List.of(endOfHead(EndCause.CANCELLED, false))))).as("authorized != started")
                  .isFalse();
        assertThat(stored()).isSameAs(committed);
    }

    /// G32 failure input: authorized != started, started side: a legal cause (COMPLETED) with authorized=false on a started head.
    @Test
    void leaderTransaction_startedHeadEndedCompletedUnauthorized_isRefused() {
        var committed = commitInitial(ledger(List.of(head(true)), List.of()));

        assertThat(replace(committed,
                           ledger(List.of(),
                                  List.of(endOfHead(EndCause.COMPLETED, false))))).as("authorized != started")
                  .isFalse();
        assertThat(stored()).isSameAs(committed);
    }

    /// G32 failure input: authorized != started, unstarted side: a legal cause (SUPERSEDED) with authorized=true on an unstarted entry.
    @Test
    void leaderTransaction_unstartedEntryEndedSupersededAuthorized_isRefused() {
        var committed = commitInitial(ledger(List.of(head(false)), List.of()));

        assertThat(replace(committed,
                           ledger(List.of(),
                                  List.of(endOfHead(EndCause.SUPERSEDED, true))))).as("authorized != started")
                  .isFalse();
        assertThat(stored()).isSameAs(committed);
    }

    /// G32, the table as the spec: the (started, kind, authorized) triples the ruling admits, spelled out here and not read from production.
    private record Triple(boolean started, EndCause kind, boolean authorized) {}

    private static final Set<Triple> TABLE = Set.of(new Triple(true, EndCause.COMPLETED, true),
                                                    new Triple(true, EndCause.COMPLETED_WITH_DATA_AT_RISK, true),
                                                    new Triple(true, EndCause.TERMINATED, true),
                                                    new Triple(true, EndCause.ATTESTED, true),
                                                    new Triple(true, EndCause.CANCELLED, true),
                                                    new Triple(false, EndCause.COMPLETED, false),
                                                    new Triple(false, EndCause.COMPLETED_WITH_DATA_AT_RISK, false),
                                                    new Triple(false, EndCause.TERMINATED, false),
                                                    new Triple(false, EndCause.ATTESTED, false),
                                                    new Triple(false, EndCause.SUPERSEDED, false),
                                                    new Triple(false, EndCause.CANCELLED, false));

    /// Every cell of started x kind x authorized, driven through the KVStore on a fresh store: the commit is accepted iff the triple is in
    /// [#TABLE]. A wrong cell in the production table, in either direction, is reported by name.
    @Test
    void everyStartedKindAuthorizedTriple_commitsIffItIsInTheTable() {
        var wrong = new ArrayList<Triple>();

        for (var started : List.of(true, false)) {
            for (var kind : EndCause.values()) {
                for (var authorized : List.of(true, false)) {
                    var triple = new Triple(started, kind, authorized);

                    if (commitsLeavingWith(triple) != TABLE.contains(triple)) {
                        wrong.add(triple);
                    }
                }
            }
        }

        assertThat(wrong).as("triples whose admission differs from the G32 table").isEmpty();
    }

    private boolean commitsLeavingWith(Triple triple) {
        setUp();
        var committed = commitInitial(ledger(List.of(head(triple.started())),
                                             List.of()));

        return replace(committed,
                       ledger(List.of(),
                              List.of(endOfHead(triple.kind(), triple.authorized()))));
    }

    /// Outside the `AetherKey` family, so the write rule table states no value type for it.
    private record PlainKey() implements StructuredKey {}

    /// A non-`DrainLedger` value is unaffected: a leader transaction replaces then removes a plain key's value.
    @Test
    void leaderTransaction_overANonLedgerValue_isUnaffected() {
        var plainKey = new PlainKey();
        var first = mutateKey(plainKey, Option.none(), Option.option("one"));
        var second = mutateKey(plainKey, Option.option("one"), Option.option("two"));
        var third = mutateKey(plainKey, Option.option("two"), Option.none());

        assertThat(List.of(first, second, third)).as("put, replace and remove of a plain value all commit")
                  .containsOnly(true);
        assertThat(store.get(plainKey).or((Object) null)).isNull();
    }

    private boolean mutateKey(StructuredKey key, Option<Object> expected, Option<Object> replacement) {
        var mutation = new KVCommand.Mutation<StructuredKey, Object>(key, expected, replacement);
        var command = new KVCommand.LeaderTransaction<StructuredKey, Object>(key,
                                                                             "tx",
                                                                             LEADER,
                                                                             List.of(),
                                                                             List.of(mutation));

        return ((KVCommand.TransactionResult) store.process(store.createBatch(List.of(command)))
                                                   .getFirst()).accepted();
    }

    //----- controls: the other paths cannot commit a ledger, so they need no arm
    /// A fenced write of a ledger is refused at row 1 of `putRefusal` (SPECIAL, `LeaderAuthorized`), before any arm runs: the path never commits.
    @Test
    void fencedWrite_ofALedger_isClosed_soTheArmNeverSeesIt() {
        var committed = commitInitial(ledger(List.of(head(true), other()), List.of()));
        var write = KVCommand.FencedWrite.<StructuredKey, Object> fencedWrite(List.of(new KVCommand.Put<>(DrainLedgerKey.INSTANCE,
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
        apply(new KVCommand.Put<>(DrainLedgerKey.INSTANCE,
                                  ledger(List.of(), List.of(endOfHead(EndCause.COMPLETED, true)))));
        assertThat(stored()).as("the bare put was dropped").isSameAs(committed);
        assertThat(published).as("and published nothing").isEmpty();
    }
}
