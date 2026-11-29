// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.state.kvstore;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.pragmatica.cluster.state.kvstore.KVCommand.FencedWrite;
import org.pragmatica.cluster.state.kvstore.KVCommand.Put;
import org.pragmatica.cluster.state.kvstore.KVCommand.Refusal;
import org.pragmatica.cluster.state.kvstore.KVCommand.RefusalKind;
import org.pragmatica.cluster.state.kvstore.KVCommand.TransactionResult;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// #3885 M1: the [FencedWrite] command. One admit rule serves the plain `Put` and the fenced write (`putRefusal`), so a single-put fenced write
/// reaches the plain `Put`'s decision on EVERY arm (Fapply); a multi-put write judges every put against the storage BEFORE the command
/// (Fprior), is checked for a repeated key before any arm (Fdistinct), and a [FencedWriteOnly] key's bare `Put` is dropped and counted (Fbare).
///
/// The thirteen `staleWrite` arms and the four special-key drops are each run with one admitting and one refusing input. Two arms are shadowed on
/// the `Put` and `FencedWrite` path by a special-key drop that runs first: `dropsLeaderAuthorization` (a committed [LeaderAuthorized] value is
/// SPECIAL first) and `unadmittedRestoreAuthority` (a [RestoreAuthorityKey] key is SPECIAL first). They stay reachable only through a leader
/// transaction's mutation, which this lane does not change; their rows here pin the SPECIAL kind they are reported under.
class KVStoreFencedWriteTest {
    private record Key(String id) implements StructuredKey {}

    private record Plain(String tag) {}

    private record LeaderAuth(String tag) implements LeaderAuthorized {}

    private record Owned(long epoch, String owner) implements OwnerFenced<Long, String> {
        @Override public Long fenceEpoch() { return epoch; }
        @Override public String fenceOwner() { return owner; }
    }

    private record Epoch(long epoch) implements EpochBearing<Long> {
        @Override public Long fenceEpoch() { return epoch; }
    }

    private record Versioned(long version) implements VersionFenced {
        @Override public long fenceVersion() { return version; }
    }

    private record Mono(long watermark) implements MonotonicFenced {
        @Override public long fenceWatermark() { return watermark; }
    }

    private record Scope(long rewind, long owner) implements Comparable<Scope> {
        @Override
        public int compareTo(Scope other) {
            return rewind != other.rewind ? Long.compare(rewind, other.rewind) : Long.compare(owner, other.owner);
        }
    }

    private record Cursor(Scope scope, long watermark) implements ScopedMonotonic<Scope> {}

    private record GuardKey(String id) implements StructuredKey {}

    private record Authority(String token) implements AssignmentTokenBearing {
        @Override public Object guardToken() { return token; }
    }

    private record Guarded(String id) implements StructuredKey, AssignmentGuarded {
        @Override public Object guardKey() { return new GuardKey(id); }
    }

    private record Claim(String token) implements AssignmentTokenBearing {
        @Override public Object guardToken() { return token; }
    }

    private record Community(String community) implements CommunityFenced {
        @Override public String fenceCommunity() { return community; }
    }

    private record Life(long incarnation) implements IncarnationFenced {
        @Override public long fenceIncarnation() { return incarnation; }
    }

    private record Holder(String holder, boolean releases, long version) implements HolderFenced {
        @Override public String fenceHolder() { return holder; }
        @Override public boolean fenceReleases() { return releases; }
        @Override public long fenceVersion() { return version; }
    }

    private record Bound(String id) implements StructuredKey, HolderGuarded {
        @Override public Option<Object> holderKey() { return Option.some(new Key("holder")); }
    }

    private record Bind(String token) implements HolderBound {
        @Override public Option<String> boundHolder() { return Option.some(token); }
    }

    private record RestoreAuthorityCell(String id) implements StructuredKey, RestoreAuthorityKey {}

    private record Authorized() implements RestoreAuthority {
        @Override public boolean admitsUnits() { return true; }
        @Override public boolean admitsAfter(Option<RestoreAuthority> committed) { return true; }
    }

    private record Member(String id) implements StructuredKey, RetiredWithUnit {
        @Override public List<StructuredKey> unitMates() { return List.of(); }
    }

    /// A key only a fenced write may write. In the `kvstore` package and tagged, so the plan witness lets its drops stand.
    private record Marked(String id) implements StructuredKey, FencedWriteOnly {}

    private static final LeaderValue LEADER = new LeaderValue(new NodeId("core"), 1);
    private static final Key K = new Key("k");
    private static final Key OTHER = new Key("other");

    /// A store with its notification log: the way a plain `Put` and a fenced write are compared.
    private static final class Rig {
        final List<Object> notified = new ArrayList<>();
        final KVStore<StructuredKey, Object> store;
        private long slot;
        private int settled;

        Rig() {
            var router = MessageRouter.mutable();

            store = new KVStore<>(router,
                                  RingFixtures.TEXT,
                                  RingFixtures.deserializerReturning(Map.of()),
                                  ReplicaKeyFilter.includeAll(),
                                  RingFixtures.SOURCE,
                                  CommitRing.DEFAULT_BUDGET_BYTES,
                                  ValueSizeTable.valueSizeTable(),
                                  Runnable::run);
            router.addRoute(ValuePut.class, (ValuePut<StructuredKey, Object> put) -> notified.add(put.cause()));
            commit(RingFixtures.putIncarnation(1, "A"));
            commit(new Put<>(LeaderKey.INSTANCE, LEADER));
            notified.clear();
            settled = store.replicaRing().entries().size();
        }

        @SuppressWarnings("unchecked")
        <R> R commit(KVCommand<StructuredKey> command) {
            List<R> results = store.processCommitted(store.createBatch(List.of(command)), slot + 1);

            store.onPhaseCompleted(slot + 1);
            slot++;

            return results.getFirst();
        }

        Rig committed(List<KVCommand<StructuredKey>> setup) {
            setup.forEach(this::commit);
            notified.clear();
            settled = store.replicaRing().entries().size();

            return this;
        }

        TransactionResult fenced(Put<StructuredKey, Object>... puts) {
            return commit(FencedWrite.fencedWrite(List.of(puts)));
        }

        Object value(StructuredKey key) {
            return store.get(key).or((Object) null);
        }

        /// The effects the ring recorded after setup: the commits under test, not the state they started from.
        List<KVCommand<?>> effects() {
            return store.replicaRing().entries().stream()
                        .skip(settled)
                        .flatMap(entry -> entry.effects().stream())
                        .toList();
        }
    }

    private static Put<StructuredKey, Object> put(StructuredKey key, Object value) {
        return new Put<>(key, value);
    }

    private static KVCommand<StructuredKey> leaderPut(StructuredKey key, Object value) {
        return new KVCommand.LeaderTransaction<>(key,
                                                 "setup-" + key,
                                                 LEADER,
                                                 List.of(),
                                                 List.of(new KVCommand.Mutation<StructuredKey, Object>(key, Option.none(), Option.some(value))));
    }

    /// One arm: what is committed first, the put the arm refuses and the kind it is reported under, and a put it admits.
    private record Row(String arm, List<KVCommand<StructuredKey>> setup, Put<StructuredKey, Object> refused, RefusalKind kind, Put<StructuredKey, Object> admitted) {
        static Row row(String arm,
                       List<KVCommand<StructuredKey>> setup,
                       Put<StructuredKey, Object> refused,
                       RefusalKind kind,
                       Put<StructuredKey, Object> admitted) {
            return new Row(arm, setup, refused, kind, admitted);
        }
    }

    private static List<KVCommand<StructuredKey>> committing(StructuredKey key, Object value) {
        return List.of(put(key, value));
    }

    private static final List<Row> ROWS = List.of(
            Row.row("special: an incoming LeaderAuthorized value", List.of(), put(K, new LeaderAuth("x")), RefusalKind.SPECIAL, put(K, new Plain("x"))),
            Row.row("special: a committed LeaderAuthorized value (also arm dropsLeaderAuthorization, shadowed)",
                    List.of(leaderPut(K, new LeaderAuth("a"))), put(K, new Plain("x")), RefusalKind.SPECIAL, put(OTHER, new Plain("x"))),
            Row.row("special: a RestoreAuthorityKey key (also arm unadmittedRestoreAuthority, shadowed)",
                    List.of(), put(new RestoreAuthorityCell("r"), new Authorized()), RefusalKind.SPECIAL, put(K, new Plain("x"))),
            Row.row("special: a RetiredWithUnit key", List.of(), put(new Member("m"), new Plain("x")), RefusalKind.SPECIAL, put(K, new Plain("x"))),
            Row.row("arm dropsOwnerFence", committing(K, new Owned(1, "a")), put(K, new Plain("x")), RefusalKind.ARM, put(K, new Owned(2, "a"))),
            Row.row("arm staleEpochWrite", committing(K, new Epoch(5)), put(K, new Epoch(3)), RefusalKind.EPOCH, put(K, new Epoch(6))),
            Row.row("arm staleSuccessorWrite", committing(K, new Versioned(1)), put(K, new Versioned(3)), RefusalKind.ARM, put(K, new Versioned(2))),
            Row.row("arm regressiveWatermarkWrite", committing(K, new Mono(10)), put(K, new Mono(5)), RefusalKind.ARM, put(K, new Mono(11))),
            Row.row("arm regressiveScopedWrite", committing(K, new Cursor(new Scope(1, 2), 10)), put(K, new Cursor(new Scope(1, 2), 5)), RefusalKind.SCOPE,
                    put(K, new Cursor(new Scope(1, 2), 11))),
            Row.row("arm unassignedWrite", committing(new GuardKey("g"), new Authority("T")), put(new Guarded("g"), new Claim("T2")), RefusalKind.GUARD,
                    put(new Guarded("g"), new Claim("T"))),
            Row.row("arm reassignsCommunity", committing(K, new Community("a")), put(K, new Community("b")), RefusalKind.ARM, put(K, new Community("a"))),
            Row.row("arm reincarnates", committing(K, new Life(1)), put(K, new Life(2)), RefusalKind.ARM, put(K, new Life(1))),
            Row.row("arm releasesUnheld", committing(K, new Holder("h1", false, 1)), put(K, new Holder("h2", true, 2)), RefusalKind.ARM,
                    put(K, new Holder("h1", true, 2))),
            Row.row("arm writesUnheld", committing(new Key("holder"), new Holder("h1", false, 1)), put(new Bound("b"), new Bind("h2")), RefusalKind.ARM,
                    put(new Bound("b"), new Bind("h1"))),
            Row.row("arm homelessRestoreAuthority", List.of(), put(K, new Authorized()), RefusalKind.ARM, put(K, new Plain("x"))));

    /// Fapply: for every arm, a refusing and an admitting put reach the same decision, the same ValuePut set and the same stored value through a
    /// single-put fenced write as through the plain `Put`; a refusal names the arm's kind and the key; the ring holds only `Put` effects.
    @TestFactory
    Stream<DynamicTest> aSinglePutFencedWrite_decidesLikeThePlainPut_onEveryArm() {
        return ROWS.stream()
                   .map(row -> DynamicTest.dynamicTest(row.arm(), () -> assertSameDecision(row)));
    }

    private static void assertSameDecision(Row row) {
        var plain = new Rig().committed(row.setup());
        var fenced = new Rig().committed(row.setup());
        var before = fenced.value(row.refused().key());

        plain.commit(row.refused());
        var refusal = fenced.fenced(row.refused());

        assertThat(refusal.accepted()).as(row.arm() + ": the arm refuses the fenced write").isFalse();
        assertThat(refusal.refusal()).as(row.arm() + ": the refusal names the arm's kind and the key")
                                     .isEqualTo(Option.some(Refusal.refusal(row.kind(), Option.some(row.refused().key()))));
        assertThat(fenced.value(row.refused().key())).as(row.arm() + ": a refused fenced write changed nothing").isEqualTo(before);
        assertThat(plain.value(row.refused().key())).as(row.arm() + ": the plain Put left the same value").isEqualTo(before);
        assertThat(fenced.notified).as(row.arm() + ": no ValuePut, as for the plain Put").isEqualTo(plain.notified).isEmpty();

        var plainAdmit = new Rig().committed(row.setup());
        var fencedAdmit = new Rig().committed(row.setup());

        plainAdmit.commit(row.admitted());
        var accepted = fencedAdmit.fenced(row.admitted());

        assertThat(accepted.accepted()).as(row.arm() + ": the admitting put is accepted").isTrue();
        assertThat(accepted.refusal()).isEqualTo(Option.none());
        assertThat(fencedAdmit.value(row.admitted().key())).as(row.arm() + ": the same stored value").isEqualTo(plainAdmit.value(row.admitted().key()))
                                                                                                    .isEqualTo(row.admitted().value());
        assertThat(fencedAdmit.notified).as(row.arm() + ": the same ValuePut set").isEqualTo(plainAdmit.notified).hasSize(1);
        assertThat(fencedAdmit.effects()).as(row.arm() + ": the ring holds the Put the plain path recorded, and only Put effects")
                                         .isEqualTo(plainAdmit.effects())
                                         .allMatch(effect -> effect instanceof Put<?, ?>);
    }

    /// A value that fails every arm at once, to pin the order the reported kind follows: GUARD, then EPOCH, then SCOPE, then ARM (mutant M9).
    private record Rich(long epoch, Scope scope, long watermark, long version, String token)
            implements EpochBearing<Long>, ScopedMonotonic<Scope>, VersionFenced, AssignmentTokenBearing {
        @Override public Long fenceEpoch() { return epoch; }
        @Override public Scope scope() { return scope; }
        @Override public long fenceVersion() { return version; }
        @Override public Object guardToken() { return token; }
    }

    private record RichKey(String id) implements StructuredKey, AssignmentGuarded {
        @Override public Object guardKey() { return new GuardKey(id); }
    }

    private static final RichKey RICH = new RichKey("r");
    private static final Rich COMMITTED = new Rich(5, new Scope(1, 2), 10, 1, "T");

    private static Rig richRig() {
        return new Rig().committed(List.of(put(new GuardKey("r"), new Authority("T")), put(RICH, COMMITTED)));
    }

    @Test
    void aWriteTheGuardAndTheEpochBothRefuse_isReportedAsGuard() {
        var result = richRig().fenced(put(RICH, new Rich(3, new Scope(1, 2), 11, 2, "T2")));

        assertThat(result.refusal()).isEqualTo(Option.some(Refusal.refusal(RefusalKind.GUARD, Option.some(RICH))));
    }

    @Test
    void aWriteTheEpochAndTheScopeBothRefuse_isReportedAsEpoch() {
        var result = richRig().fenced(put(RICH, new Rich(3, new Scope(1, 1), 11, 2, "T")));

        assertThat(result.refusal()).isEqualTo(Option.some(Refusal.refusal(RefusalKind.EPOCH, Option.some(RICH))));
    }

    @Test
    void aWriteTheScopeAndAnArmBothRefuse_isReportedAsScope() {
        var result = richRig().fenced(put(RICH, new Rich(6, new Scope(1, 1), 11, 5, "T")));

        assertThat(result.refusal()).isEqualTo(Option.some(Refusal.refusal(RefusalKind.SCOPE, Option.some(RICH))));
    }

    /// Fprior (mutant M10): a put is judged against the storage BEFORE the command, never against the puts ahead of it, so a cursor put that
    /// names the assignment this same command writes is still refused. Two sequential plain `Put`s would admit both.
    @Test
    void aPut_isJudgedAgainstTheStorageBeforeTheCommand_notAgainstThePutsAheadOfIt() {
        var rig = new Rig().committed(committing(new GuardKey("g"), new Authority("T")));
        var cursor = new Guarded("g");

        var result = rig.fenced(put(new GuardKey("g"), new Authority("T2")), put(cursor, new Claim("T2")));

        assertThat(result.refusal()).isEqualTo(Option.some(Refusal.refusal(RefusalKind.GUARD, Option.some(cursor))));
        assertThat(rig.value(new GuardKey("g"))).as("all or nothing: the assignment put did not apply").isEqualTo(new Authority("T"));
        assertThat(rig.value(cursor)).isNull();
        assertThat(rig.notified).isEmpty();
    }

    /// Fdistinct (mutant M13): a repeated key is reported as DISTINCT before any arm, even when one of the puts is refused by a fence.
    @Test
    void aRepeatedKey_isRefusedAsDistinct_beforeAnyArm() {
        var rig = new Rig().committed(committing(K, new Epoch(5)));

        var result = rig.fenced(put(OTHER, new Plain("a")), put(K, new Epoch(3)), put(OTHER, new Plain("b")));

        assertThat(result.refusal()).isEqualTo(Option.some(Refusal.refusal(RefusalKind.DISTINCT, Option.some(OTHER))));
        assertThat(rig.value(OTHER)).isNull();
    }

    /// All or nothing: one refused put keeps the admitted ones out, in list order the first refusing put names the refusal.
    @Test
    void aWriteWithOneRefusedPut_appliesNone_andNamesTheFirstRefusingPutInListOrder() {
        var rig = new Rig().committed(committing(K, new Epoch(5)));

        var result = rig.fenced(put(OTHER, new Plain("a")), put(K, new Epoch(3)), put(new Member("m"), new Plain("b")));

        assertThat(result.refusal()).isEqualTo(Option.some(Refusal.refusal(RefusalKind.EPOCH, Option.some(K))));
        assertThat(rig.value(OTHER)).isNull();
        assertThat(rig.notified).isEmpty();
        assertThat(rig.effects()).as("a refused write records no effect").isEmpty();
    }

    @Test
    void anAcceptedMultiPutWrite_appliesEveryPutInListOrder_andPublishesOneValuePutEach() {
        var rig = new Rig();

        var result = rig.fenced(put(K, new Plain("1")), put(OTHER, new Plain("2")));

        assertThat(result.accepted()).isTrue();
        assertThat(rig.notified).containsExactly(put(K, new Plain("1")), put(OTHER, new Plain("2")));
        assertThat(rig.effects()).containsExactly(put(K, new Plain("1")), put(OTHER, new Plain("2")));
    }

    @Test
    void theResultCarriesTheWritesOwnId() {
        var rig = new Rig();
        var write = FencedWrite.fencedWrite(List.of(put(K, new Plain("1"))));

        TransactionResult result = rig.commit(write);

        assertThat(result.transactionId()).isEqualTo(write.transactionId());
        assertThat(FencedWrite.fencedWrite(List.of(put(K, new Plain("1")))).transactionId()).as("the factory mints a fresh id").isNotEqualTo(write.transactionId());
    }

    @Test
    void aFencedWriteWithNoPut_cannotBeBuilt() {
        assertThatThrownBy(() -> new FencedWrite<StructuredKey, Object>("id", List.of()))
                                       .isInstanceOf(IllegalArgumentException.class);
    }

    /// Fscope (mutant M18): a stale tenure's write (same rewind epoch, older owner epoch) is refused at EVERY offset, a newer offset included;
    /// at the same scope only a lower watermark is refused.
    @Test
    void anOlderScope_isRefusedAtEveryOffset_andTheSameScopeOnlyBelowTheWatermark() {
        var rig = new Rig().committed(committing(K, new Cursor(new Scope(7, 2), 10)));
        var scope = RefusalKind.SCOPE;

        for (var offset : new long[]{5, 10, 1000}) {
            assertThat(rig.fenced(put(K, new Cursor(new Scope(7, 1), offset))).refusal())
                    .as("older owner epoch at offset " + offset)
                    .isEqualTo(Option.some(Refusal.refusal(scope, Option.some(K))));
        }

        assertThat(rig.fenced(put(K, new Cursor(new Scope(7, 2), 11))).accepted()).as("same scope, higher offset").isTrue();
        assertThat(rig.fenced(put(K, new Cursor(new Scope(7, 2), 9))).refusal()).as("same scope, lower offset")
                                                                                .isEqualTo(Option.some(Refusal.refusal(scope, Option.some(K))));
    }

    /// Fscope, F8 (mutant M18, the scope compared after the watermark): a strictly newer scope is admitted at a LOWER watermark, in either
    /// component. Without it a mutant that checks the watermark first leaves this test green and only the in-module
    /// `KVStoreScopedMonotonicFenceTest` red.
    @Test
    void aNewerScope_isAdmittedAtALowerWatermark() {
        var newerOwner = new Rig().committed(committing(K, new Cursor(new Scope(7, 2), 10)));
        var newerRewind = new Rig().committed(committing(K, new Cursor(new Scope(7, 2), 10)));

        assertThat(newerOwner.fenced(put(K, new Cursor(new Scope(7, 3), 4))).accepted()).as("newer owner epoch, lower offset").isTrue();
        assertThat(newerRewind.fenced(put(K, new Cursor(new Scope(8, 1), 0))).accepted()).as("newer rewind epoch, lower offset").isTrue();
    }

    /// Fbare (mutants M11, M15): a bare `Put` of a [FencedWriteOnly] key is dropped like the other special keys, counted on the store and in
    /// the process, and a fenced write of the same put is admitted and leaves both counts unchanged. Tagged: the plan witness lets a drop in this
    /// package stand when its test carries the tag, and fails the module otherwise.
    @Test
    @Tag("fenced-write-only-drop")
    void aBarePutOfAMarkedKey_isDroppedAndCounted_whileAFencedWriteOfItIsAdmitted() {
        var rig = new Rig();
        var marked = new Marked("m");
        var processBefore = KVStore.processFencedWriteOnlyDrops();

        var dropped = rig.store.process(rig.store.createBatch(List.<KVCommand<StructuredKey>>of(put(marked, new Plain("bare")))));

        assertThat(dropped).hasSize(1);
        assertThat(rig.value(marked)).as("the stored value is unchanged").isNull();
        assertThat(rig.notified).as("no ValuePut is published").isEmpty();
        assertThat(rig.store.fencedWriteOnlyDrops()).isEqualTo(1);
        assertThat(KVStore.processFencedWriteOnlyDrops() - processBefore).isEqualTo(1);

        var accepted = rig.fenced(put(marked, new Plain("fenced")));

        assertThat(accepted.accepted()).isTrue();
        assertThat(rig.value(marked)).isEqualTo(new Plain("fenced"));
        assertThat(rig.store.fencedWriteOnlyDrops()).as("a fenced write is not a drop").isEqualTo(1);
        assertThat(KVStore.processFencedWriteOnlyDrops() - processBefore).isEqualTo(1);
    }

    /// F6 (mutant cmd-key-is-last-put): `key()` is the FIRST put's key, the key the command is routed and classified by.
    @Test
    void aFencedWritesKey_isTheFirstPutsKey() {
        var write = FencedWrite.fencedWrite(List.of(put(K, new Plain("a")), put(OTHER, new Plain("b"))));

        assertThat(write.key()).isEqualTo(K);
    }

    /// F6 (mutant cmd-puts-not-copied): the command owns its puts; changing the caller's list afterwards does not change it.
    @Test
    void aFencedWrite_isNotChangedByItsCallersListAfterwards() {
        var puts = new ArrayList<Put<StructuredKey, Object>>(List.of(put(K, new Plain("a"))));
        var write = FencedWrite.fencedWrite(puts);

        puts.add(put(OTHER, new Plain("b")));
        puts.set(0, put(OTHER, new Plain("c")));

        assertThat(write.puts()).containsExactly(put(K, new Plain("a")));
        assertThat(write.key()).isEqualTo(K);
    }

    /// F5 (mutant kv-drop-returns-none-not-stored): the dropped bare `Put` answers with the value the key holds, as the [FencedWriteOnly] doc
    /// says. Stored through a fenced write first, so the answer is not the `none` an empty key also gives.
    @Test
    @Tag("fenced-write-only-drop")
    void aBarePutOfAMarkedKey_returnsTheValueTheKeyHolds() {
        var rig = new Rig();
        var marked = new Marked("m");

        rig.fenced(put(marked, new Plain("stored")));
        var dropped = rig.store.process(rig.store.createBatch(List.<KVCommand<StructuredKey>>of(put(marked, new Plain("bare")))));

        assertThat(dropped).containsExactly(Option.some(new Plain("stored")));
        assertThat(rig.value(marked)).as("the drop changed nothing").isEqualTo(new Plain("stored"));
    }

    /// The RetiredWithUnit doc names FencedWrite as a path that refuses such a key.
    @Test
    void aFencedWriteOfARetiredWithUnitKey_isRefusedAsSpecial() {
        var rig = new Rig();
        var member = new Member("m");

        var result = rig.fenced(put(member, new Plain("x")));

        assertThat(result.refusal()).isEqualTo(Option.some(Refusal.refusal(RefusalKind.SPECIAL, Option.some(member))));
    }
}
