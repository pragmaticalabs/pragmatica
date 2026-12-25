// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// See LICENSE in the repository root for full terms.
package org.pragmatica.cluster.state.kvstore;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.utility.ULID;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.serialization.FrameworkCodecs.frameworkCodecs;

/// The applier's submission-stamp rule (#4334): a Put or Remove whose stamp is below the key's stamp, its marker, or (for a key with
/// neither) the floor of the evicted markers is refused, and one refusal refuses the whole submission. A command its own fence refuses is
/// not judged: it returns its ordinary refusal. Each submission here has the number
/// of its stamp, so a LOWER number applied LATER is a late submission. T-numbers are the rows of the ticket's test table.
class KVStoreSubmissionStampTest {
    private static final int MARKER_LIMIT = 65_536;

    private record Key(String id) implements StructuredKey {}

    private record Version(long fenceVersion) implements VersionFenced {}

    private record Names(Set<String> values) implements GrowOnlyMergeable<Names> {
        static Names names(String... names) {
            return new Names(new TreeSet<>(Set.of(names)));
        }

        @Override
        public Names mergeInto(Names committed) {
            var merged = new TreeSet<>(committed.values());

            merged.addAll(values);

            return new Names(merged);
        }
    }

    private record Epoch(long epoch) implements EpochBearing<Long> {
        @Override
        public Long fenceEpoch() {
            return epoch;
        }
    }

    private record Authorized(String text) implements LeaderAuthorized {}

    private record FencedOnly(String id) implements StructuredKey, FencedWriteOnly {}

    /// The shape of the encryption marker: write-once, and written by a fenced write only.
    private record Marker(String id) implements StructuredKey, WriteOnceKey, FencedWriteOnly {}

    private record WriteOnce(String id) implements StructuredKey, WriteOnceKey {}

    private record Token(String guardToken) implements AssignmentTokenBearing {}

    private record Assigned(String id) implements StructuredKey, AssignmentGuarded {
        @Override
        public Object guardKey() {
            return GUARD;
        }
    }

    private record Hold(String fenceHolder, long fenceVersion) implements HolderFenced {
        @Override
        public boolean fenceReleases() {
            return false;
        }
    }

    private record Held(String id) implements StructuredKey, HolderGuarded {
        @Override
        public Option<Object> holderKey() {
            return Option.some(GUARD);
        }
    }

    private record Bound(String token) implements HolderBound {
        @Override
        public Option<String> boundHolder() {
            return Option.some(token);
        }
    }

    private static final Serializer NO_BYTES = new Serializer() {
        @Override public <T> void write(ByteBuf buffer, T value) {}
    };
    private static final Deserializer NO_VALUE = new Deserializer() {
        @Override public <T> T read(ByteBuf buffer) { return null; }
    };

    private static final Key KEY = new Key("key");
    private static final Key OTHER = new Key("other");
    private static final Key NEVER_WRITTEN = new Key("never-written");
    private static final Key GUARD = new Key("guard");
    private static final LeaderValue LEADER = new LeaderValue(new NodeId("core"), 5);

    private static final Cause NOT_REFUSED = Causes.cause("the transaction was not refused");

    private final KVStore<StructuredKey, Object> store = new KVStore<>(MessageRouter.mutable(), NO_BYTES, NO_VALUE);
    private long slot;

    // --- T1: a newer write is never undone by a late one ---

    @Test
    void latePut_afterNewerPut_isRefused() {
        applied(3, put(KEY, "new"));

        assertRefusedHere(submit(1, put(KEY, "late")), KEY, 3);
        assertThat(store.get(KEY)).isEqualTo(Option.some("new"));
    }

    @Test
    void lateRemove_afterNewerPut_isRefused() {
        applied(3, put(KEY, "new"));

        assertRefusedHere(submit(2, remove(KEY)), KEY, 3);
        assertThat(store.get(KEY)).isEqualTo(Option.some("new"));
    }

    // --- T2, T3: a removed or never-present key keeps the stamp of its Remove ---

    @Test
    void latePut_afterRemove_isRefused() {
        applied(1, put(KEY, "old"));
        applied(3, remove(KEY));

        assertRefusedHere(submit(2, put(KEY, "late")), KEY, 3);
        assertThat(store.get(KEY)).isEqualTo(Option.none());
    }

    @Test
    void latePut_afterRemoveOfAbsentKey_isRefused() {
        applied(3, remove(KEY));

        assertRefusedHere(submit(2, put(KEY, "late")), KEY, 3);
        assertThat(store.get(KEY)).isEqualTo(Option.none());
    }

    // --- T4: a Put that changed nothing still moves the key's stamp ---

    @Test
    void putBetweenTwoEqualPuts_isRefused() {
        applied(1, put(KEY, "same"));
        applied(3, put(KEY, "same"));

        assertRefusedHere(submit(2, put(KEY, "between")), KEY, 3);
        assertThat(store.get(KEY)).isEqualTo(Option.some("same"));
    }

    // --- B, C, B over a list of keys: the late C changes none of them ---

    @Test
    void lateListBetweenTwoEqualLists_isRefusedWhole() {
        applied(1, put(KEY, "b"), put(OTHER, "b"));
        applied(3, put(KEY, "b"), put(OTHER, "b"));

        assertRefusedHere(submit(2, put(NEVER_WRITTEN, "c"), put(KEY, "c"), put(OTHER, "c")), KEY, 3);
        assertThat(store.get(KEY)).isEqualTo(Option.some("b"));
        assertThat(store.get(OTHER)).isEqualTo(Option.some("b"));
        assertThat(store.get(NEVER_WRITTEN)).isEqualTo(Option.none());
    }

    // --- T5: the expected value is back, the submission is still old ---

    @Test
    void lateLeaderTransaction_whoseExpectedValueIsBack_isRefused() {
        applied(1, put(LeaderKey.INSTANCE, LEADER), put(KEY, "a"));
        applied(3, put(KEY, "b"));
        applied(4, put(KEY, "a"));

        assertRefusedHere(submit(2, transaction(replace(KEY, "a", "c"))), KEY, 4);
        assertThat(store.get(KEY)).isEqualTo(Option.some("a"));
    }

    // --- T6: a version advance does not override the stamp ---

    @Test
    void lateSuccessorOfAnEarlierLife_isRefused() {
        applied(1, put(KEY, new Version(1)));
        applied(3, remove(KEY));
        applied(4, put(KEY, new Version(1)));

        assertRefusedHere(submit(2, put(KEY, new Version(2))), KEY, 4);
        assertThat(store.get(KEY)).isEqualTo(Option.some(new Version(1)));
    }

    // --- T7: the arms still decide what the stamp admits ---

    @Test
    void newerStampWithLowerEpoch_isRefusedByTheArm_andDoesNotMoveTheKeyStamp() {
        applied(1, put(LeaderKey.INSTANCE, LEADER));
        applied(5, put(LeaderKey.INSTANCE, new LeaderValue(new NodeId("deposed"), 4)));

        assertThat(store.get(LeaderKey.INSTANCE)).isEqualTo(Option.some(LEADER));

        var successor = new LeaderValue(new NodeId("next"), 6);

        applied(3, put(LeaderKey.INSTANCE, successor));
        assertThat(store.get(LeaderKey.INSTANCE)).isEqualTo(Option.some(successor));
    }

    // --- T8: one submission may touch a key twice, and an equal stamp is admitted ---

    @Test
    void removeAndPutOfOneKeyInOneSubmission_areBothApplied_andItsOwnStampIsAdmittedAgain() {
        applied(1, put(KEY, "old"));
        applied(2, remove(KEY), put(KEY, "replaced"));
        assertThat(store.get(KEY)).isEqualTo(Option.some("replaced"));

        applied(2, remove(KEY), put(KEY, "again"));
        assertThat(store.get(KEY)).isEqualTo(Option.some("again"));
    }

    // --- T9, T10, T11: the merge exception ---

    @Test
    void lateMerge_overItsOwnClass_isAdmitted_andKeepsTheHigherStamp() {
        applied(5, put(KEY, Names.names("a")));
        applied(2, put(KEY, Names.names("b")));
        assertThat(store.get(KEY)).isEqualTo(Option.some(Names.names("a", "b")));

        assertRefusedHere(submit(3, remove(KEY)), KEY, 5);
        assertThat(store.get(KEY)).isEqualTo(Option.some(Names.names("a", "b")));
    }

    @Test
    void lateMerge_againstAMarker_isRefused() {
        applied(1, put(KEY, Names.names("a")));
        applied(5, remove(KEY));

        assertRefusedHere(submit(2, put(KEY, Names.names("b"))), KEY, 5);
        assertThat(store.get(KEY)).isEqualTo(Option.none());
    }

    @Test
    void lateRemove_ofAMergeValue_isRefused() {
        applied(5, put(KEY, Names.names("a")));

        assertRefusedHere(submit(2, remove(KEY)), KEY, 5);
        assertThat(store.get(KEY)).isEqualTo(Option.some(Names.names("a")));
    }

    @Test
    void latePutOfAnotherClass_overAMergeValue_isRefused() {
        applied(5, put(KEY, Names.names("a")));

        assertRefusedHere(submit(2, put(KEY, "plain")), KEY, 5);
        assertThat(store.get(KEY)).isEqualTo(Option.some(Names.names("a")));
    }

    /// A leader transaction stores its replacement as written and never merges, so the merge exception does not cover it.
    @Test
    void lateLeaderTransactionReplacement_overAMergeValue_isRefused() {
        applied(1, put(LeaderKey.INSTANCE, LEADER));
        applied(5, put(KEY, Names.names("a")));

        assertRefusedHere(submit(2, transaction(replace(KEY, Names.names("a"), Names.names("b")))), KEY, 5);
        assertThat(store.get(KEY)).isEqualTo(Option.some(Names.names("a")));
    }

    // --- T12: judged as a whole, before the first mutation ---

    @Test
    void batchWithTheStaleKeyLast_appliesNothing() {
        applied(3, put(KEY, "new"));

        assertRefusedHere(submit(2, put(OTHER, "fresh"), put(KEY, "late")), KEY, 3);
        assertThat(store.get(OTHER)).isEqualTo(Option.none());
        assertThat(store.get(KEY)).isEqualTo(Option.some("new"));
    }

    @Test
    void fencedWriteWithTheStaleKeyLast_appliesNothing() {
        applied(3, put(KEY, "new"));

        assertRefusedHere(submit(2, new KVCommand.FencedWrite<>("write", List.of(put(OTHER, "fresh"), put(KEY, "late")))), KEY, 3);
        assertThat(store.get(OTHER)).isEqualTo(Option.none());
    }

    @Test
    void refusal_namesTheFirstRefusedKey_andTheHighestWinningStamp() {
        applied(4, put(KEY, "new"));
        applied(7, put(OTHER, "newer"));

        assertRefusedHere(submit(2, put(KEY, "late"), put(OTHER, "late")), KEY, 7);
        assertRefusedHere(submit(2, put(OTHER, "late"), put(KEY, "late")), OTHER, 7);
    }

    // --- T13, T14, T15: evicted markers ---

    @Test
    void latePut_afterItsMarkerWasEvicted_isRefusedByTheFloor() {
        applied(3, remove(KEY));
        applied(4, fillers(MARKER_LIMIT));

        assertRefusedHere(submit(2, put(KEY, "late")), KEY, 3);
        assertThat(store.get(KEY)).isEqualTo(Option.none());
    }

    @Test
    void presentKey_isNotJudgedByTheFloor() {
        applied(2, put(KEY, "old"));
        applied(5, remove(OTHER));
        applied(6, fillers(MARKER_LIMIT));

        applied(3, put(KEY, "admitted"));
        assertThat(store.get(KEY)).isEqualTo(Option.some("admitted"));
        assertRefusedHere(submit(4, put(OTHER, "late")), OTHER, 5);
    }

    @Test
    void refreshedMarker_movesToTheTail_soTheFloorIsTheSecondOldestStamp() {
        applied(10, remove(KEY));
        applied(20, remove(OTHER));
        applied(30, fillers(MARKER_LIMIT - 2));
        applied(40, remove(KEY));
        applied(50, remove(new Key("one-more")));

        assertRefusedHere(submit(19, put(new Key("unknown"), "late")), new Key("unknown"), 20);
        applied(20, put(new Key("unknown"), "admitted"));
        assertRefusedHere(submit(39, put(KEY, "late")), KEY, 40);
    }

    /// Submissions may apply out of stamp order, so a later eviction may carry a lower stamp.
    @Test
    void laterEvictionOfALowerStamp_doesNotLowerTheFloor() {
        applied(50, remove(KEY));
        applied(10, remove(OTHER));
        applied(60, fillers(MARKER_LIMIT - 1));
        applied(61, remove(new Key("one-more")));

        assertRefusedHere(submit(49, put(new Key("unknown"), "late")), new Key("unknown"), 50);
    }

    /// A plain-map install leaves present keys without a stamp; the floor still judges absent keys only.
    @Test
    void presentKeyWithoutAStamp_isNotJudgedByTheFloor() {
        var codec = codec();
        var target = codecStore(codec);

        assertThat(target.restoreSnapshot(codec.canonical().encode(Map.of(KEY, "installed"))).isSuccess()).isTrue();
        assertThat(submitTo(target, codec, 5, remove(OTHER)).isSuccess()).isTrue();
        assertThat(submitTo(target, codec, 6, fillers(MARKER_LIMIT)).isSuccess()).isTrue();

        assertRefused(submitTo(target, codec, 4, put(OTHER, "late")), OTHER, 5, 4);
        assertThat(submitTo(target, codec, 3, put(KEY, "next")).isSuccess()).isTrue();
        assertThat(target.get(KEY)).isEqualTo(Option.some("next"));
    }

    // --- Where the rule does not apply ---

    /// The refused batch's own slot counts, not the revision before it: slots without a batch may lie between the two.
    @Test
    void refusal_carriesTheRevisionAfterItsOwnSlot() {
        applied(3, put(KEY, "new"));
        store.onPhaseCompleted(6);

        assertRefused(store.applyCommitted(batch(1, put(KEY, "late")), 9), KEY, 3, 9);
    }

    @Test
    void joinedRefusals_keepTheFirstKey_theHigherStamp_andTheHigherRevision() {
        var first = StaleSubmission.staleSubmission(KEY, stamp(7), 4);
        var later = StaleSubmission.staleSubmission(OTHER, stamp(5), 9);

        assertThat(first.joined(later)).isEqualTo(StaleSubmission.staleSubmission(KEY, stamp(7), 9));
        assertThat(later.joined(first)).isEqualTo(StaleSubmission.staleSubmission(OTHER, stamp(7), 9));
    }

    @Test
    void batchWithAGeneratedSubmissionId_isJudgedByThatId() {
        Batch<KVCommand<StructuredKey>> older = Batch.create(NO_BYTES, List.of(put(KEY, "older")));
        Batch<KVCommand<StructuredKey>> newer = Batch.create(NO_BYTES, List.of(put(KEY, "newer")));

        assertThat(store.applyCommitted(newer, ++slot).isSuccess()).as("a generated id carries a stamp").isTrue();
        store.applyCommitted(older, ++slot)
             .onSuccess(results -> assertThat(results).as("the older submission must be refused").isNull())
             .onFailure(cause -> assertThat(cause).isInstanceOf(StaleSubmission.class));
        assertThat(store.get(KEY)).isEqualTo(Option.some("newer"));
    }

    @Test
    void batchWithCommandsAndNoStamp_isRefused_andTheEmptyBatchIsNot() {
        var unstamped = new Batch<KVCommand<StructuredKey>>(Batch.Id.id("batch-without-a-stamp").unwrap(),
                                                            List.of(CorrelationId.emptyCorrelationId()),
                                                            0,
                                                            List.of(put(KEY, "value")));

        assertThat(store.applyCommitted(unstamped, ++slot).isFailure()).isTrue();
        assertThat(store.get(KEY)).isEqualTo(Option.none());
        assertThat(store.applyCommitted(Batch.emptyBatch(), ++slot).isSuccess()).isTrue();
    }

    @Test
    void refusedBatch_neverReportsAnAcceptedTransaction_andStillConsumesItsSlot() {
        applied(3, put(LeaderKey.INSTANCE, LEADER), put(KEY, "new"));

        List<Object> results = store.processCommitted(batch(2, transaction(replace(KEY, "new", "late")), put(KEY, "late")), 9);

        assertThat(((KVCommand.TransactionResult) results.getFirst()).accepted()).isFalse();
        assertThat(results.getLast()).isEqualTo(Option.some("new"));
        assertThat(store.get(KEY)).isEqualTo(Option.some("new"));
        assertThat(store.committedRevision()).isEqualTo(9);
    }

    @Test
    void uncommittedProcess_isJudgedByTheSameRule() {
        store.process(batch(3, put(KEY, "new")));
        store.process(batch(2, put(KEY, "late")));

        assertThat(store.get(KEY)).isEqualTo(Option.some("new"));
    }

    @Test
    void reset_forgetsStampsMarkersAndFloor() {
        applied(9, put(KEY, "old"), remove(OTHER));
        store.reset();

        applied(2, put(KEY, "first"), put(OTHER, "first"));
        assertThat(store.get(KEY)).isEqualTo(Option.some("first"));
        assertThat(store.get(OTHER)).isEqualTo(Option.some("first"));
    }

    // --- T16: the core-to-core snapshot carries the state of the rule ---

    @Test
    void joinedCore_decidesAndSnapshotsLikeItsSource_alsoAfterEvictionsPastTheJoin() {
        var codec = codec();
        var source = codecStore(codec);
        var joined = codecStore(codec);

        // "z-oldest" and "y-second" sort AFTER every filler, so eviction order and key order differ.
        submitTo(source, codec, 10, put(new Key("present"), "value"));
        submitTo(source, codec, 20, remove(new Key("z-oldest")));
        submitTo(source, codec, 25, remove(new Key("y-second")));
        submitTo(source, codec, 30, fillers(MARKER_LIMIT - 1));
        assertThat(joined.restoreSnapshot(source.makeSnapshot().unwrap()).isSuccess()).isTrue();

        // key stamp, marker, floor; then an eviction past the join and a stamp only the right eviction order admits
        assertSameRefusal(source, joined, codec, 5, put(new Key("present"), "late"), 10);
        assertSameRefusal(source, joined, codec, 22, put(new Key("y-second"), "late"), 25);
        assertSameRefusal(source, joined, codec, 15, put(new Key("unknown"), "late"), 20);
        assertSameAdmission(source, joined, codec, 40, remove(new Key("one-more")));
        assertSameRefusal(source, joined, codec, 24, put(new Key("unknown"), "late"), 25);
        assertSameAdmission(source, joined, codec, 27, put(new Key("unknown"), "admitted"));

        assertThat(Arrays.equals(source.makeSnapshot().unwrap(), joined.makeSnapshot().unwrap())).isTrue();
    }

    /// The replica image and the worker projection are plain maps: they install as before and leave no stamp, marker or floor behind.
    @Test
    void plainMapInstall_isStillDecoded_andReplacesTheStateOfTheRule() {
        var codec = codec();
        var target = codecStore(codec);

        submitTo(target, codec, 9, put(new Key("a"), "old"), remove(new Key("b")));
        assertThat(target.restoreSnapshot(codec.canonical().encode(Map.of(new Key("a"), "installed"))).isSuccess()).isTrue();

        assertThat(target.get(new Key("a"))).isEqualTo(Option.some("installed"));
        assertThat(submitTo(target, codec, 2, put(new Key("a"), "next"), put(new Key("b"), "next")).isSuccess()).isTrue();
    }

    @Test
    void bytesThatAreNeitherImage_areRefused_andChangeNothing() {
        var codec = codec();
        var target = codecStore(codec);

        submitTo(target, codec, 1, put(new Key("a"), "kept"));

        assertThat(target.restoreSnapshot(codec.canonical().encode(List.of("not", "an", "image"))).isFailure()).isTrue();
        assertThat(target.get(new Key("a"))).isEqualTo(Option.some("kept"));
    }

    // --- a late command its own fence refuses returns its ordinary refusal: the stamp judges only what would write ---

    @Test
    void latePut_refusedByItsValueFence_returnsTheStoredValue() {
        applied(3, put(KEY, new Version(3)));

        assertThat(submit(2, put(KEY, new Version(2)))).isEqualTo(Result.success(List.of(Option.some(new Version(3)))));
        assertThat(store.get(KEY)).isEqualTo(Option.some(new Version(3)));
    }

    @Test
    void latePut_refusedByTheEpochFence_isCountedOnce() {
        applied(3, put(KEY, new Epoch(5)));

        assertThat(submit(2, put(KEY, new Epoch(4)))).isEqualTo(Result.success(List.of(Option.some(new Epoch(5)))));
        assertThat(store.staleEpochRefusals()).isEqualTo(1);
    }

    @Test
    void latePut_refusedByASpecialKey_returnsTheStoredValue() {
        applied(1, put(LeaderKey.INSTANCE, LEADER));
        applied(3, transaction(new KVCommand.Mutation<>(KEY, Option.none(), Option.some(new Authorized("a")))));

        assertThat(submit(2, put(KEY, "late"))).isEqualTo(Result.success(List.of(Option.some(new Authorized("a")))));
    }

    @Test
    @Tag("fenced-write-only-drop")
    void latePut_ofAFencedWriteOnlyKey_isDroppedAndCountedOnce() {
        var key = new FencedOnly("fenced");

        applied(3, fencedWrite(put(key, "a")));

        assertThat(submit(2, put(key, "late"))).isEqualTo(Result.success(List.of(Option.some("a"))));
        assertThat(store.fencedWriteOnlyDrops()).isEqualTo(1);
    }

    @Test
    void lateFencedWrite_refusedByItsFence_returnsThatRefusal_andWritesNothing() {
        applied(3, put(KEY, new Version(3)));

        assertTransactionRefused(submit(2, fencedWrite(put(OTHER, "late"), put(KEY, new Version(2)))), KVCommand.RefusalKind.ARM, Option.some(KEY));
        assertThat(store.get(OTHER)).isEqualTo(Option.none());
    }

    @Test
    void lateLeaderTransaction_ofAnotherLeader_returnsTheLeaderRefusal() {
        applied(3, put(LeaderKey.INSTANCE, new LeaderValue(new NodeId("next"), 6)), put(KEY, "a"));

        assertTransactionRefused(submit(2, transaction(replace(KEY, "a", "late"))), KVCommand.RefusalKind.LEADER, Option.none());
    }

    @Test
    void lateLeaderTransaction_whoseWitnessMoved_returnsTheWitnessRefusal() {
        applied(1, put(LeaderKey.INSTANCE, LEADER));
        applied(3, put(KEY, "a"), put(OTHER, "moved"));

        assertTransactionRefused(submit(2, witnessing(LEADER, OTHER, Option.some("read"), replace(KEY, "a", "late"))),
                                 KVCommand.RefusalKind.WITNESS,
                                 Option.some(OTHER));
    }

    @Test
    void lateLeaderTransaction_whoseExpectedValueMoved_returnsTheExpectedRefusal() {
        applied(1, put(LeaderKey.INSTANCE, LEADER));
        applied(3, put(KEY, "moved"));

        assertTransactionRefused(submit(2, transaction(replace(KEY, "read", "late"))), KVCommand.RefusalKind.EXPECTED, Option.some(KEY));
        assertThat(store.get(KEY)).isEqualTo(Option.some("moved"));
    }

    @Test
    void lateRemove_refusedByItsOwnFence_isStillJudgedByTheStamp() {
        applied(3, put(LeaderKey.INSTANCE, LEADER));

        assertRefusedHere(submit(2, remove(LeaderKey.INSTANCE)), LeaderKey.INSTANCE, 3);
    }

    // --- all guards hold, the stamp is older: refused as a late submission ---

    @Test
    void lateFencedWrite_whoseValueMovedAwayAndBack_isRefused() {
        applied(1, put(KEY, new Version(1)));
        applied(3, put(KEY, new Version(2)));
        applied(4, remove(KEY));
        applied(5, put(KEY, new Version(1)));

        assertRefusedHere(submit(2, fencedWrite(put(KEY, new Version(2)))), KEY, 5);
        assertThat(store.get(KEY)).isEqualTo(Option.some(new Version(1)));
    }

    @Test
    void latePutAndTransaction_whoseKeyIsAbsentAgainAfterARemoval_areRefused() {
        applied(1, put(LeaderKey.INSTANCE, LEADER), put(KEY, new Version(1)));
        applied(3, remove(KEY));

        assertRefusedHere(submit(2, put(KEY, new Version(1))), KEY, 3);
        assertRefusedHere(submit(2, transaction(new KVCommand.Mutation<>(KEY, Option.none(), Option.some("late")))), KEY, 3);
        assertThat(store.get(KEY)).isEqualTo(Option.none());
    }

    // --- batches: a guard an earlier command of the batch can make true does not excuse a late write ---

    @Test
    void lateWrite_whoseAssignmentAnEarlierCommandWrites_isRefusedWhole() {
        var cursor = new Assigned("cursor");

        applied(1, put(GUARD, new Token("first")));
        applied(4, put(cursor, new Token("first")));

        assertRefusedHere(submit(3, put(GUARD, new Token("second")), put(cursor, new Token("second"))), cursor, 4);
        assertThat(store.get(GUARD)).isEqualTo(Option.some(new Token("first")));
        assertThat(store.get(cursor)).isEqualTo(Option.some(new Token("first")));
    }

    @Test
    void lateFencedWrite_whoseHolderAnEarlierCommandWrites_isRefusedWhole() {
        var row = new Held("row");

        applied(1, put(GUARD, new Hold("first", 1)));
        applied(4, put(row, new Bound("first")));

        assertRefusedHere(submit(3, fencedWrite(put(GUARD, new Hold("second", 2))), fencedWrite(put(row, new Bound("second")))), row, 4);
        assertThat(store.get(GUARD)).isEqualTo(Option.some(new Hold("first", 1)));
        assertThat(store.get(row)).isEqualTo(Option.some(new Bound("first")));
    }

    @Test
    void lateLeaderTransaction_whoseLeaderAnEarlierCommandWrites_isRefusedWhole() {
        var next = new LeaderValue(new NodeId("next"), 6);

        applied(1, put(LeaderKey.INSTANCE, LEADER));
        applied(4, put(KEY, "a"));

        assertRefusedHere(submit(3, put(LeaderKey.INSTANCE, next), transactionOf(next, replace(KEY, "a", "late"))), KEY, 4);
        assertThat(store.get(LeaderKey.INSTANCE)).isEqualTo(Option.some(LEADER));
        assertThat(store.get(KEY)).isEqualTo(Option.some("a"));
    }

    @Test
    void lateLeaderTransaction_whoseWitnessAnEarlierTransactionWrites_isRefusedWhole() {
        applied(1, put(LeaderKey.INSTANCE, LEADER), put(OTHER, "x"));
        applied(4, put(KEY, "a"));

        assertRefusedHere(submit(3,
                                 transaction(replace(OTHER, "x", "y")),
                                 witnessing(LEADER, OTHER, Option.some("y"), replace(KEY, "a", "late"))),
                          KEY,
                          4);
        assertThat(store.get(OTHER)).isEqualTo(Option.some("x"));
        assertThat(store.get(KEY)).isEqualTo(Option.some("a"));
    }

    @Test
    void lateLeaderTransaction_whoseWitnessAnEarlierCommandRemoves_isRefusedWhole() {
        applied(1, put(LeaderKey.INSTANCE, LEADER), put(OTHER, "x"));
        applied(4, put(KEY, "a"));

        assertRefusedHere(submit(3, remove(OTHER), witnessing(LEADER, OTHER, Option.none(), replace(KEY, "a", "late"))), KEY, 4);
        assertThat(store.get(OTHER)).isEqualTo(Option.some("x"));
    }

    @Test
    void lateLeaderTransaction_whoseExpectedValueAnEarlierMergeWrites_isRefusedWhole() {
        applied(1, put(LeaderKey.INSTANCE, LEADER));
        applied(4, put(KEY, Names.names("a")));

        assertRefusedHere(submit(3, put(KEY, Names.names("b")), transaction(replace(KEY, Names.names("a", "b"), "late"))), KEY, 4);
        assertThat(store.get(KEY)).isEqualTo(Option.some(Names.names("a")));
    }

    @Test
    void lateWrite_whoseAssignmentALaterCommandWrites_isRefusedByItsFence_andTheLaterCommandApplies() {
        var cursor = new Assigned("cursor");

        applied(1, put(GUARD, new Token("first")));
        applied(4, put(cursor, new Token("first")));

        assertThat(submit(3, put(cursor, new Token("second")), put(GUARD, new Token("second")))).isEqualTo(Result.success(List.of(Option.some(new Token("first")),
                                                                                                                                  Option.some(new Token("first")))));
        assertThat(store.get(cursor)).isEqualTo(Option.some(new Token("first")));
        assertThat(store.get(GUARD)).isEqualTo(Option.some(new Token("second")));
    }

    @Test
    void mixedBatch_appliesTheOtherCommands_whenTheLateOneIsRefusedByItsFence() {
        applied(1, put(OTHER, "old"));
        applied(3, put(KEY, new Version(3)));

        applied(2, put(OTHER, "new"), put(KEY, new Version(2)), put(NEVER_WRITTEN, "first"));

        assertThat(store.get(OTHER)).isEqualTo(Option.some("new"));
        assertThat(store.get(KEY)).isEqualTo(Option.some(new Version(3)));
        assertThat(store.get(NEVER_WRITTEN)).isEqualTo(Option.some("first"));
    }

    // --- a late re-put of the committed value of a write-once key changes nothing and succeeds ---

    @Test
    void lateIdenticalPut_ofAWriteOnceKey_succeeds_andKeepsTheHigherStamp() {
        var marker = new Marker("marker");

        applied(3, fencedWrite(put(marker, "mode")));

        var results = submit(2, fencedWrite(put(marker, "mode"))).unwrap();

        assertThat(((KVCommand.TransactionResult) results.getFirst()).accepted()).isTrue();
        assertThat(store.get(marker)).isEqualTo(Option.some("mode"));
        assertRefusedHere(submit(2, remove(marker)), marker, 3);
    }

    @Test
    void lateIdenticalBarePut_ofAWriteOnceKey_returnsTheStoredValue() {
        var key = new WriteOnce("once");

        applied(3, put(key, "mode"));

        assertThat(submit(2, put(key, "mode"))).isEqualTo(Result.success(List.of(Option.some("mode"))));
    }

    @Test
    void lateIdenticalPut_ofAWriteOnceKey_doesNotExcuseTheOtherKeysOfItsFencedWrite() {
        var marker = new Marker("marker");

        applied(3, fencedWrite(put(marker, "mode"), put(KEY, "new")));

        assertRefusedHere(submit(2, fencedWrite(put(marker, "mode"), put(KEY, "late"))), KEY, 3);
        assertThat(store.get(KEY)).isEqualTo(Option.some("new"));
    }

    @Test
    void latePutOfAnotherValue_ofAWriteOnceKey_isNeverStored() {
        var marker = new Marker("marker");
        var absent = new Marker("absent");

        applied(3, fencedWrite(put(marker, "mode")), remove(absent));

        assertTransactionRefused(submit(2, fencedWrite(put(marker, "other"))), KVCommand.RefusalKind.ARM, Option.some(marker));
        assertRefusedHere(submit(2, fencedWrite(put(absent, "mode"))), absent, 3);
        assertThat(store.get(marker)).isEqualTo(Option.some("mode"));
        assertThat(store.get(absent)).isEqualTo(Option.none());
    }

    @Test
    void lateIdenticalPut_ofAnOrdinaryKey_isRefused() {
        applied(3, put(KEY, "same"));

        assertRefusedHere(submit(2, put(KEY, "same")), KEY, 3);
    }

    // --- the decision reads only the storage, the stamps and the batch: two cores decide alike, one of them joined by snapshot ---

    @Test
    void twoCores_decideFencedAndLateCommandsAlike_andEndEqual() {
        var codec = codec();
        var source = codecStore(codec);
        var joined = codecStore(codec);

        submitTo(source, codec, 10, put(LeaderKey.INSTANCE, LEADER), put(KEY, "a"), put(OTHER, "x"));
        submitTo(source, codec, 30, put(KEY, "b"));
        assertThat(joined.restoreSnapshot(source.makeSnapshot().unwrap()).isSuccess()).isTrue();

        assertSameOutcome(source, joined, codec, 20, transaction(replace(KEY, "a", "late")));
        assertSameOutcome(source, joined, codec, 20, transaction(replace(KEY, "b", "late")));
        assertSameOutcome(source, joined, codec, 20, put(OTHER, "y"), witnessing(LEADER, OTHER, Option.some("y"), replace(KEY, "b", "late")));
        assertSameOutcome(source, joined, codec, 21, put(OTHER, "z"), put(LeaderKey.INSTANCE, new LeaderValue(new NodeId("deposed"), 4)));
        assertSameOutcome(source, joined, codec, 22, put(LeaderKey.INSTANCE, new LeaderValue(new NodeId("next"), 6)));

        assertThat(source.get(KEY)).isEqualTo(Option.some("b"));
        assertThat(source.get(OTHER)).isEqualTo(Option.some("z"));
        assertThat(Arrays.equals(source.makeSnapshot().unwrap(), joined.makeSnapshot().unwrap())).isTrue();
    }

    // --- helpers ---

    private static ULID stamp(long number) {
        return ULID.fromBytes(ByteBuffer.allocate(ULID.BYTE_LENGTH).putLong(0).putLong(number).array()).unwrap();
    }

    @SafeVarargs
    private static Batch<KVCommand<StructuredKey>> batch(long number, KVCommand<StructuredKey>... commands) {
        return batch(NO_BYTES, number, List.of(commands));
    }

    private static Batch<KVCommand<StructuredKey>> batch(Serializer serializer, long number, List<KVCommand<StructuredKey>> commands) {
        return Batch.create(serializer, CorrelationId.correlationId("xref-" + stamp(number).encoded()).unwrap(), commands);
    }

    @SafeVarargs
    private Result<List<Object>> submit(long number, KVCommand<StructuredKey>... commands) {
        return store.applyCommitted(batch(number, commands), ++slot);
    }

    @SafeVarargs
    private void applied(long number, KVCommand<StructuredKey>... commands) {
        assertThat(submit(number, commands).isSuccess()).as("submission %d is admitted", number).isTrue();
    }

    @SafeVarargs
    private Result<List<Object>> submitTo(KVStore<StructuredKey, Object> target,
                                          SliceCodec codec,
                                          long number,
                                          KVCommand<StructuredKey>... commands) {
        return target.applyCommitted(batch(codec, number, List.of(commands)), number);
    }

    private void assertSameRefusal(KVStore<StructuredKey, Object> source,
                                   KVStore<StructuredKey, Object> joined,
                                   SliceCodec codec,
                                   long number,
                                   KVCommand.Put<StructuredKey, Object> put,
                                   long refusing) {
        assertRefused(submitTo(source, codec, number, put), put.key(), refusing, number);
        assertRefused(submitTo(joined, codec, number, put), put.key(), refusing, number);
    }

    private void assertSameAdmission(KVStore<StructuredKey, Object> source,
                                     KVStore<StructuredKey, Object> joined,
                                     SliceCodec codec,
                                     long number,
                                     KVCommand<StructuredKey> command) {
        assertThat(submitTo(source, codec, number, command).isSuccess()).as("source admits %d", number).isTrue();
        assertThat(submitTo(joined, codec, number, command).isSuccess()).as("joined core admits %d", number).isTrue();
    }

    /// The refusal of the batch submitted last: it carries the revision after that batch's slot.
    private void assertRefusedHere(Result<List<Object>> outcome, StructuredKey key, long refusing) {
        assertRefused(outcome, key, refusing, slot);
    }

    private static void assertRefused(Result<List<Object>> outcome, StructuredKey key, long refusing, long revision) {
        outcome.onSuccess(results -> assertThat(results).as("the submission must be refused").isNull())
               .onFailure(cause -> assertThat(cause).isEqualTo(StaleSubmission.staleSubmission(key, stamp(refusing), revision)));
    }

    private static KVCommand.Put<StructuredKey, Object> put(StructuredKey key, Object value) {
        return new KVCommand.Put<>(key, value);
    }

    private static KVCommand.Remove<StructuredKey> remove(StructuredKey key) {
        return new KVCommand.Remove<>(key);
    }

    /// Removes of `count` absent keys, each of which leaves a marker.
    @SuppressWarnings("unchecked")
    private static KVCommand<StructuredKey>[] fillers(int count) {
        return IntStream.range(0, count)
                        .mapToObj(index -> remove(new Key("filler-" + index)))
                        .toArray(KVCommand[]::new);
    }

    private static KVCommand.Mutation<StructuredKey, Object> replace(StructuredKey key, Object expected, Object replacement) {
        return new KVCommand.Mutation<>(key, Option.some(expected), Option.some(replacement));
    }

    private static KVCommand<StructuredKey> transaction(KVCommand.Mutation<StructuredKey, Object> mutation) {
        return transactionOf(LEADER, mutation);
    }

    private static KVCommand<StructuredKey> transactionOf(LeaderValue leader, KVCommand.Mutation<StructuredKey, Object> mutation) {
        return new KVCommand.LeaderTransaction<>(mutation.key(), "transaction", leader, List.of(), List.of(mutation));
    }

    private static KVCommand<StructuredKey> witnessing(LeaderValue leader,
                                                       StructuredKey witness,
                                                       Option<Object> read,
                                                       KVCommand.Mutation<StructuredKey, Object> mutation) {
        return new KVCommand.LeaderTransaction<>(mutation.key(),
                                                 "transaction",
                                                 leader,
                                                 List.of(new KVCommand.ReadWitness<>(witness, read)),
                                                 List.of(mutation));
    }

    @SafeVarargs
    private static KVCommand<StructuredKey> fencedWrite(KVCommand.Put<StructuredKey, Object>... puts) {
        return new KVCommand.FencedWrite<>("write", List.of(puts));
    }

    private static void assertTransactionRefused(Result<List<Object>> outcome, KVCommand.RefusalKind kind, Option<Object> key) {
        assertThat(outcome.map(List::getLast)
                          .map(KVCommand.TransactionResult.class::cast)
                          .flatMap(result -> result.refusal().toResult(NOT_REFUSED))).isEqualTo(Result.success(KVCommand.Refusal.refusal(kind, key)));
    }

    @SafeVarargs
    private void assertSameOutcome(KVStore<StructuredKey, Object> source,
                                   KVStore<StructuredKey, Object> joined,
                                   SliceCodec codec,
                                   long number,
                                   KVCommand<StructuredKey>... commands) {
        assertThat(submitTo(joined, codec, number, commands)).isEqualTo(submitTo(source, codec, number, commands));
    }

    private static KVStore<StructuredKey, Object> codecStore(SliceCodec codec) {
        return new KVStore<>(MessageRouter.mutable(), codec, codec);
    }

    private static SliceCodec codec() {
        var codecs = new ArrayList<SliceCodec.TypeCodec<?>>(KvstoreCodecs.CODECS);

        codecs.add(new SliceCodec.TypeCodec<>(Key.class,
                                              SliceCodec.deterministicTag(Key.class.getName()),
                                              (codec, buffer, key) -> codec.write(buffer, key.id()),
                                              (codec, buffer) -> new Key((String) codec.read(buffer))));

        return SliceCodec.sliceCodec(frameworkCodecs(), codecs);
    }
}
