// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.stream;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Delayed;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.IntStream;

import org.pragmatica.aether.node.stream.PartitionMetaPlan.Reason;
import org.pragmatica.aether.node.stream.StorageView.Eligibility;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterIncarnationKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.PartitionMetaKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.StreamDefKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterIncarnationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.FenceTarget;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionEpochStart;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionMetaValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamDefValue;
import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.aether.slice.kvstore.StreamCatalog;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.PresentTerm;
import org.pragmatica.aether.slice.stream.StreamAddress;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderNotification;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.testlogging.LogCapture;

import io.netty.buffer.ByteBuf;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.node.stream.StorageView.Eligibility.ELIGIBLE;
import static org.pragmatica.aether.node.stream.StorageView.Eligibility.NOT_ELIGIBLE;
import static org.pragmatica.aether.node.stream.StorageView.Eligibility.UNKNOWN;


/// The leader's writes of partition metadata against a real [KVStore] applier.
///
/// Invariants: a follower writes nothing; a step is applied only to the rows it was decided from, and is decided again when they changed; an
/// unknown verdict changes nothing. The applier refuses some wrong writes as well, so the tests about what must not be written look at what was
/// SUBMITTED, not only at the stored rows.
class PartitionMetaWriterTest {
    private static final NodeId SELF = NodeId.nodeId("node-1").unwrap();
    private static final NodeId OTHER = NodeId.nodeId("node-2").unwrap();
    private static final StreamUid UID = StreamUid.streamUid(9L, 9L);
    private static final PartitionMetaKey FIRST = PartitionMetaKey.partitionMetaKey(UID, 0).unwrap();
    private static final StorageId A = storage(1);
    private static final StorageId B = storage(2);
    private static final StorageId C = storage(3);
    private static final ClusterIncarnationValue GENESIS = ClusterIncarnationValue.genesis("lineage", "incarnation-1");
    private static final ClusterIncarnationValue SECOND = ClusterIncarnationValue.clusterIncarnationValue("lineage", 2L, "incarnation-2");

    private static final String STALL_WARNING = "Stream partition metadata is not written after repeated attempts; the leader keeps retrying at its longest interval";
    /// The retries after which the next delay is [PartitionMetaWriter#MAX_BACKOFF]: the delay doubles from 500 ms up to 30 s.
    private static final int RETRIES_TO_MAX_BACKOFF = 6;

    private final List<KVCommand<AetherKey>> submitted = new ArrayList<>();
    private final List<Runnable> scheduled = new ArrayList<>();
    private final Map<StorageId, Eligibility> verdicts = new HashMap<>(Map.of(A, ELIGIBLE, B, ELIGIBLE, C, ELIGIBLE));
    private KVStore<AetherKey, AetherValue> kvStore;
    private long view;
    private int sequence;
    /// Runs inside the next pass, after it read the rows.
    private Runnable duringThePass = () -> {};

    @BeforeEach
    void setUp() {
        kvStore = emptyStore();
        commitLeader(SELF);
        process(new KVCommand.Put<>(ClusterIncarnationKey.clusterIncarnationKey(), GENESIS));
    }

    @Test
    void everyPartitionWithoutARow_getsOne_whenALeaderIsElected() {
        var partitions = PartitionMetaWriter.MAX_STEPS + 3;

        commitDefinition(partitions);
        lead(writer());

        assertThat(IntStream.range(0, partitions).mapToObj(PartitionMetaWriterTest::partition)).allSatisfy(key -> assertThat(row(key).owner()).isEqualTo(A));
        assertThat(row(FIRST).epoch()).isEqualTo(epoch(GENESIS, 1L));
        assertThat(submitted).as("one transaction per partition").hasSize(partitions);
        assertThat(scheduled).as("nothing left to retry").isEmpty();
    }

    @Test
    void settledRows_areNotWrittenAgain() {
        var writer = writerOverAWrittenPartition();

        writer.onInputChange();
        assertThat(submitted).isEmpty();
        assertThat(writer.blocked()).isEmpty();
    }

    @Test
    void tombstonedStream_getsNoRow() {
        var definition = commitDefinition(1);

        commit(new KVCommand.Mutation<>(StreamDefKey.streamDefKey(UID), Option.some(definition), Option.some(StreamCatalog.tombstoned(definition))));
        lead(writer());
        assertThat(submitted).isEmpty();
    }

    @Test
    void tooFewEligibleStorages_areNamed_andTheRowFollowsOnARetry() {
        verdicts.put(C, UNKNOWN);
        commitDefinition(1);
        var writer = writer();

        lead(writer);
        assertThat(submitted).isEmpty();
        assertThat(writer.blocked()).isEqualTo(Map.of(FIRST, Reason.TOO_FEW_ELIGIBLE_STORAGES));

        verdicts.put(C, ELIGIBLE);
        scheduled.getLast().run();
        assertThat(row(FIRST).replicas()).containsExactlyInAnyOrder(A, B, C);
        assertThat(writer.blocked()).isEmpty();
    }

    @Test
    void ownerNoLongerEligible_isReplacedByAnIsrMember_once() {
        var writer = writerOverAWrittenPartition();
        var before = row(FIRST);

        verdicts.put(A, NOT_ELIGIBLE);
        writer.onInputChange();
        assertThat(row(FIRST).owner()).isEqualTo(B);
        assertThat(row(FIRST).epoch()).isEqualTo(epoch(GENESIS, 2L));
        assertThat(row(FIRST).pendingFence()).isEqualTo(Option.some(FenceTarget.fenceTarget(A)));
        assertThat(row(FIRST).isr()).isEqualTo(before.isr());
        assertThat(submitted).hasSize(1);
    }

    @Test
    void noIsrMemberEligible_writesNothing_andNamesTheReason() {
        var writer = writerOverAWrittenPartition();
        var before = row(FIRST);

        verdicts.putAll(Map.of(A, NOT_ELIGIBLE, B, NOT_ELIGIBLE, C, UNKNOWN));
        writer.onInputChange();
        assertThat(row(FIRST)).isEqualTo(before);
        assertThat(submitted).isEmpty();
        assertThat(writer.blocked()).isEqualTo(Map.of(FIRST, Reason.NO_ELIGIBLE_ISR_MEMBER));
    }

    @Test
    void ownerUnknownAndBack_withNoCommitBetween_changesNothing() {
        var writer = writerOverAWrittenPartition();
        var before = row(FIRST);

        verdicts.put(A, UNKNOWN);
        writer.onInputChange();
        assertThat(writer.blocked()).isEqualTo(Map.of(FIRST, Reason.OWNER_UNKNOWN));
        verdicts.put(A, ELIGIBLE);
        writer.onInputChange();
        assertThat(submitted).isEmpty();
        assertThat(row(FIRST)).isEqualTo(before);
        assertThat(writer.blocked()).isEmpty();
    }

    @Test
    void newTerm_bumpsTheEpochOfAnEligibleOwner_once_withAndWithoutAStart() {
        commitDefinition(2);
        var writer = writer();

        lead(writer);
        start(FIRST);
        submitted.clear();
        process(new KVCommand.Put<>(ClusterIncarnationKey.clusterIncarnationKey(), SECOND));
        writer.onInputChange();
        writer.onInputChange();

        assertThat(List.of(FIRST, partition(1))).allSatisfy(key -> assertBumped(row(key)));
        assertThat(row(FIRST).epochStarts()).as("the history is kept").hasSize(1);
        assertThat(submitted).hasSize(2);
    }

    /// The owner started its epoch between the decision and the write. The move built on the older row is refused, and the next one keeps the start.
    @Test
    void rowChangedBeforeTheWrite_isDecidedAgain() {
        writerOverAWrittenPartition();
        verdicts.put(A, NOT_ELIGIBLE);
        lead(writer(beforeTheFirstWrite(() -> start(FIRST))));

        assertThat(submitted).as("the refused step and the new one").hasSize(2);
        assertThat(row(FIRST).owner()).isEqualTo(B);
        assertThat(row(FIRST).epochStarts()).hasSize(1);
        assertThat(row(FIRST).revision()).isEqualTo(3L);
    }

    /// The stream was deleted between the decision and the write: the move of its owner must not bring the row back.
    @Test
    void rowRemovedBeforeTheWrite_staysRemoved() {
        writerOverAWrittenPartition();
        verdicts.put(A, NOT_ELIGIBLE);
        lead(writer(beforeTheFirstWrite(this::deleteStream)));

        assertThat(submitted).hasSize(1);
        assertThat(kvStore.get(FIRST)).isEqualTo(Option.none());
    }

    @Test
    void streamTombstonedBeforeTheFirstRow_getsNone() {
        var definition = commitDefinition(1);

        lead(writer(beforeTheFirstWrite(() -> commit(new KVCommand.Mutation<>(StreamDefKey.streamDefKey(UID),
                                                                             Option.some(definition),
                                                                             Option.some(StreamCatalog.tombstoned(definition)))))));
        assertThat(submitted).hasSize(1);
        assertThat(kvStore.get(FIRST)).isEqualTo(Option.none());
    }

    @Test
    void incarnationChangedBeforeTheFirstRow_givesTheRowTheNewTerm() {
        commitDefinition(1);
        lead(writer(beforeTheFirstWrite(() -> process(new KVCommand.Put<>(ClusterIncarnationKey.clusterIncarnationKey(), SECOND)))));

        assertThat(row(FIRST).epoch()).isEqualTo(epoch(SECOND, 1L));
        assertThat(row(FIRST).revision()).as("a first row, not a bump of one in the old term").isEqualTo(1L);
    }

    @Test
    void follower_writesNothing() {
        commitDefinition(1);
        var writer = writer();

        writer.onInputChange();
        follow(writer);
        writer.onInputChange();
        assertThat(submitted).isEmpty();
        assertThat(writer.blocked()).isEmpty();
    }

    /// The notice of the lost leadership is late: the committed record names another node already.
    @Test
    void nodeThatIsNotTheCommittedLeader_submitsNothing() {
        commitDefinition(1);
        commitLeader(OTHER);
        lead(writer());
        assertThat(submitted).isEmpty();
        assertThat(kvStore.get(FIRST)).isEqualTo(Option.none());
    }

    @Test
    void leadershipLostBeforeTheWrite_writesNothing() {
        commitDefinition(1);
        lead(writer(beforeTheFirstWrite(() -> commitLeader(OTHER))));
        assertThat(kvStore.get(FIRST)).isEqualTo(Option.none());
    }

    @Test
    void lostLeadership_orAStop_endsTheRetries() {
        verdicts.put(C, UNKNOWN);
        commitDefinition(1);
        var follower = writer();
        var stopped = writer();

        lead(follower);
        follow(follower);
        lead(stopped);
        stopped.stop();
        lead(stopped);
        verdicts.put(C, ELIGIBLE);
        List.copyOf(scheduled).forEach(Runnable::run);
        assertThat(submitted).isEmpty();
    }

    /// The rows are read, then the term changes and its notice arrives, all inside one pass that finds nothing to do.
    @Test
    void noticeDuringAPassThatSettles_isNotLost() {
        var writer = writerOverAWrittenPartition();

        duringThePass = () -> {
            process(new KVCommand.Put<>(ClusterIncarnationKey.clusterIncarnationKey(), SECOND));
            writer.onInputChange();
        };
        writer.onInputChange();

        assertThat(row(FIRST).epoch()).as("the notice got a pass of its own").isEqualTo(epoch(SECOND, 1L));
    }

    @Test
    void failedPass_isRunAgainOnARetry() {
        commitDefinition(1);
        commitLeader(OTHER);
        lead(writer());
        assertThat(submitted).as("precondition: the pass failed").isEmpty();
        assertThat(scheduled).as("a retry is armed").hasSize(1);
        commitLeader(SELF);
        scheduled.getFirst().run();

        assertThat(row(FIRST).owner()).isEqualTo(A);
    }

    /// Bounded: the applier gives in at the sixth submission, so a writer that repeats at once ends.
    @Test
    void refusedStepOverUnchangedRows_waitsForTheBackoff() {
        commitDefinition(1);
        lead(writer(commands -> {
            if (submitted.size() >= 5) {
                return applyToStore(commands);
            }
            submitted.addAll(commands);

            return Promise.success(List.of());
        }));

        assertThat(submitted).as("no repeat without a wait").hasSize(1);
        assertThat(scheduled).as("a retry is armed").hasSize(1);
    }

    /// Only the row goes away; the definition stays. The refused bump must leave the key absent; the next pass may write a first row.
    @Test
    void rowAloneRemovedBeforeTheBump_isNotBroughtBackByTheBump() {
        writerOverAWrittenPartition();
        process(new KVCommand.Put<>(ClusterIncarnationKey.clusterIncarnationKey(), SECOND));
        var after = new ArrayList<Option<AetherValue>>();

        lead(writer(commands -> {
            if (submitted.isEmpty()) {
                commit(new KVCommand.Mutation<>(FIRST, Option.some(row(FIRST)), Option.none()));
            }
            var result = applyToStore(commands);

            after.add(kvStore.get(FIRST));

            return result;
        }));

        assertThat(after.getFirst()).as("right after the refused bump").isEqualTo(Option.none());
    }

    @Test
    void refusedStep_isWarnedOfOncePerStall_fromTheLongestBackoffOn() {
        var refusing = new AtomicBoolean(true);

        commitDefinition(1);
        try (var log = LogCapture.capture(PartitionMetaWriter.class, Level.WARN, false)) {
            var writer = writer(commands -> refusing.get()
                                            ? Promise.success(List.of())
                                            : applyToStore(commands));

            lead(writer);
            retry(RETRIES_TO_MAX_BACKOFF - 1);
            assertThat(log.messages()).as("the backoff is still growing").isEmpty();
            retry(3);
            assertThat(log.messages()).containsExactly(STALL_WARNING);

            refusing.set(false);
            retry(1);
            refusing.set(true);
            verdicts.put(A, NOT_ELIGIBLE);
            writer.onInputChange();
            retry(RETRIES_TO_MAX_BACKOFF);
            assertThat(log.messages()).as("a settled pass ends the stall, the next one is told again")
                                      .containsExactly(STALL_WARNING, STALL_WARNING);
        }
    }

    @Test
    void failedPass_isWarnedOfOnce() {
        commitDefinition(1);
        commitLeader(OTHER);
        try (var log = LogCapture.capture(PartitionMetaWriter.class, Level.WARN, false)) {
            lead(writer());
            retry(RETRIES_TO_MAX_BACKOFF + 3);

            assertThat(log.messages()).containsExactly(STALL_WARNING);
        }
    }

    @Test
    void blockedPartition_isNotReportedAsAStalledWrite() {
        verdicts.put(C, UNKNOWN);
        commitDefinition(1);
        try (var log = LogCapture.capture(PartitionMetaWriter.class, Level.INFO, false)) {
            lead(writer());
            retry(RETRIES_TO_MAX_BACKOFF + 3);
            assertThat(log.messages(Level.WARN)).as("the blocked set only").hasSize(1).noneMatch(STALL_WARNING::equals);

            verdicts.put(C, ELIGIBLE);
            retry(1);
            assertThat(log.messages(Level.WARN)).as("clearing the last blocked partition is no warning").hasSize(1);
            assertThat(log.messages(Level.INFO)).hasSize(1);
        }
    }

    /// Fires the newest retry timer, `times` times over.
    private void retry(int times) {
        IntStream.range(0, times).forEach(_ -> scheduled.getLast().run());
    }

    private PartitionMetaWriter writerOverAWrittenPartition() {
        commitDefinition(1);
        var writer = writer();

        lead(writer);
        assertThat(row(FIRST).owner()).as("precondition: the first row is written").isEqualTo(A);
        submitted.clear();

        return writer;
    }

    private PartitionMetaWriter writer() {
        return writer(this::applyToStore);
    }

    private PartitionMetaWriter writer(Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier) {
        return PartitionMetaWriter.partitionMetaWriter(SELF, kvStore, applier, this::storages, this::capture);
    }

    private StorageView storages() {
        var hook = duringThePass;

        duringThePass = () -> {};
        hook.run();
        var now = Map.copyOf(verdicts);

        return new StorageView() {
            @Override
            public Eligibility eligibility(StorageId storage) {
                return now.getOrDefault(storage, UNKNOWN);
            }

            @Override
            public List<StorageId> candidates(PartitionMetaKey partition) {
                return List.of(A, B, C);
            }
        };
    }

    private static void lead(PartitionMetaWriter writer) {
        writer.onLeaderChange(LeaderNotification.leaderChange(Option.some(SELF), true));
    }

    private static void follow(PartitionMetaWriter writer) {
        writer.onLeaderChange(LeaderNotification.leaderChange(Option.some(OTHER), false));
    }

    private Promise<List<Object>> applyToStore(List<KVCommand<AetherKey>> commands) {
        submitted.addAll(commands);

        return Promise.success(kvStore.process(kvStore.createBatch(commands)));
    }

    private Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> beforeTheFirstWrite(Runnable change) {
        return commands -> {
            if (submitted.isEmpty()) {
                change.run();
            }

            return applyToStore(commands);
        };
    }

    private ScheduledFuture<?> capture(Runnable runnable, TimeSpan delay) {
        scheduled.add(runnable);

        return new NeverFires();
    }

    private void assertBumped(PartitionMetaValue row) {
        assertThat(row.owner()).isEqualTo(A);
        assertThat(row.epoch()).isEqualTo(epoch(SECOND, 1L));
        assertThat(row.pendingFence()).isEqualTo(Option.none());
    }

    private PartitionMetaValue row(PartitionMetaKey key) {
        return kvStore.getTyped(key, PartitionMetaValue.class).unwrap();
    }

    private static PartitionMetaKey partition(int index) {
        return PartitionMetaKey.partitionMetaKey(UID, index).unwrap();
    }

    private static OwnerEpoch epoch(ClusterIncarnationValue incarnation, long seq) {
        return OwnerEpoch.ownerEpoch(PresentTerm.termOf(incarnation).unwrap(), seq).unwrap();
    }

    private static StorageId storage(int number) {
        return StorageId.storageId("00000000-0000-0000-0000-00000000000" + number).unwrap();
    }

    /// `rf` 3 and `cf` 2, so every replica of a new partition is in its ISR.
    private StreamDefValue commitDefinition(int partitions) {
        var address = StreamAddress.streamAddress("shop:orders:1.0.0").unwrap();
        var base = StreamCatalog.activeDefinition(address, StreamConfig.streamConfig("shop:orders:1.0.0").withIncarnation(11L), "streams", 77L);
        var definition = StreamDefValue.streamDefValue(address, partitions, 3, 2, base.storageInstance(), base.retention(), base.state(), 77L, 11L, base.settings());

        commit(new KVCommand.Mutation<>(StreamDefKey.streamDefKey(UID), Option.none(), Option.some(definition)));

        return definition;
    }

    private void start(PartitionMetaKey key) {
        var row = row(key);

        commit(new KVCommand.Mutation<>(key,
                                        Option.some(row),
                                        Option.some(PartitionMetaValue.partitionMetaValue(row.owner(),
                                                                                          row.owner(),
                                                                                          row.epoch(),
                                                                                          row.isr(),
                                                                                          row.replicas(),
                                                                                          List.of(PartitionEpochStart.partitionEpochStart(row.epoch(), 0L)),
                                                                                          row.pendingFence(),
                                                                                          row.cf(),
                                                                                          row.revision() + 1))));
    }

    private void deleteStream() {
        var definition = kvStore.getTyped(StreamDefKey.streamDefKey(UID), StreamDefValue.class).unwrap();

        commit(new KVCommand.Mutation<>(FIRST, Option.some(row(FIRST)), Option.none()),
               new KVCommand.Mutation<>(StreamDefKey.streamDefKey(UID), Option.some(definition), Option.some(StreamCatalog.tombstoned(definition))));
    }

    /// A write of another proposer, not counted as submitted by the node under test.
    @SafeVarargs
    private void commit(KVCommand.Mutation<AetherKey, AetherValue>... mutations) {
        process(new KVCommand.LeaderTransaction<>(mutations[0].key(),
                                                  "tx-of-another-" + sequence++,
                                                  kvStore.getTyped(LeaderKey.INSTANCE, LeaderValue.class).unwrap(),
                                                  List.of(),
                                                  List.of(mutations)));
        assertThat(Set.of(mutations)).as("precondition: the rows commit")
                  .allSatisfy(mutation -> assertThat(kvStore.get(mutation.key())).isEqualTo(mutation.replacement()));
    }

    private void process(KVCommand<AetherKey> command) {
        kvStore.process(kvStore.createBatch(List.of(command)));
    }

    /// A `LeaderKey` is not an `AetherKey`, so the batch is raw. Every leader has a later view than the one before.
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void commitLeader(NodeId node) {
        var raw = (KVStore) kvStore;

        raw.process(raw.createBatch(List.of(new KVCommand.Put(LeaderKey.INSTANCE, LeaderValue.leaderValue(node, ++view)))));
        assertThat(kvStore.getTyped(LeaderKey.INSTANCE, LeaderValue.class).map(LeaderValue::leader)).as("precondition: the leader commits")
                  .isEqualTo(Option.some(node));
    }

    private static KVStore<AetherKey, AetherValue> emptyStore() {
        return new KVStore<>(MessageRouter.mutable(),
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
    }

    private static final class NeverFires extends FutureTask<Object> implements ScheduledFuture<Object> {
        private NeverFires() {
            super(() -> {}, "never");
        }

        @Override
        public long getDelay(TimeUnit unit) {
            return 0;
        }

        @Override
        public int compareTo(Delayed other) {
            return 0;
        }
    }
}
