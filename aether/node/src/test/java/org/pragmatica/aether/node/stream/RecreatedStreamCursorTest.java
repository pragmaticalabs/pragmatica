// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.stream;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.stream.LongStream;

import org.pragmatica.aether.node.assembly.StreamAssembly;
import org.pragmatica.aether.slice.ConsumerConfig;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.fence.OwnershipEpochHighWater;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ConsumerAssignmentKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamCursorCheckpointKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamPartitionOwnershipKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerAssignmentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamCursorCheckpointValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionOwnershipValue;
import org.pragmatica.aether.stream.CommittedEpochStarts;
import org.pragmatica.aether.stream.ConsumerFence;
import org.pragmatica.aether.stream.DeadLetterHandler;
import org.pragmatica.aether.stream.DurableSealedOffsetSource;
import org.pragmatica.aether.stream.EvictionListener;
import org.pragmatica.aether.stream.KvStreamOwnerEpochSource;
import org.pragmatica.aether.stream.LastSealedOffsetSource;
import org.pragmatica.aether.stream.OwnerActivation;
import org.pragmatica.aether.stream.OwnerLease;
import org.pragmatica.aether.stream.StreamConsumerRuntime;
import org.pragmatica.aether.stream.StreamPartitionManager;
import org.pragmatica.aether.stream.replication.ReplicaSetController;
import org.pragmatica.aether.stream.replication.ReplicationManager;
import org.pragmatica.aether.stream.segment.ConsumerCursorStore;
import org.pragmatica.aether.stream.segment.CursorStore;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.storage.AppendLog;
import org.pragmatica.storage.MemoryTier;
import org.pragmatica.storage.MetadataStore;
import org.pragmatica.storage.StorageInstance;
import org.pragmatica.testing.PollUntil;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;


/// A consumer group has consumed a stream to offset 500 when the stream is deleted and created again under the same name. The delete leaves the
/// group's cursor and the partition's ownership record in the cluster state, and the new log assigns the offsets from 0 again. Every record of the
/// new log is delivered to the group once, the ones below the old cursor included, and the group's cursor commits for the new log stand.
///
/// One node owns the partition and runs the consumer, and its process lives through the delete. The delete is the engine call of the delete route,
/// [StreamPartitionManager#destroyStream]; the config removal it submits comes back to the manager as a committed notification. The WAL, the
/// partition manager, the owner activation and its serve gate, the node's lineage commit, the KV applier, both cursor stores and the consumer
/// runtime are the real ones. Only the consensus round is replaced, by a direct apply.
class RecreatedStreamCursorTest {
    private static final String STREAM = "orders";
    private static final String GROUP = "group-1";
    private static final int PARTITION = 0;
    private static final NodeId SELF = new NodeId("node-1");
    private static final LeaderValue LEADER = new LeaderValue(SELF, 1L);
    private static final Epoch FIRST_LIFE = Epoch.epoch(1L, 1L, 1L);
    private static final Epoch ASSIGNMENT = Epoch.epoch(1L, 1L, 9L);
    private static final long CURSOR = 500L;
    /// The offset after the last record: the new log grows past the old cursor.
    private static final long HEAD = 510L;
    private static final long BUDGET_BYTES = 64L * 1024 * 1024;
    private static final Duration WAIT = Duration.ofSeconds(20);

    @TempDir
    Path dir;

    private KVStore<AetherKey, AetherValue> kv;
    private OwnershipEpochHighWater highWater;
    private StreamPartitionManager owner;
    private OwnerActivation activation;
    private StorageInstance cursorStorage;
    private StreamConsumerRuntime consumer;
    private final List<String> delivered = new CopyOnWriteArrayList<>();
    private final List<String> commits = new CopyOnWriteArrayList<>();
    private final List<String> heldAnswer = new CopyOnWriteArrayList<>();
    private final AtomicBoolean holdNextRead = new AtomicBoolean();
    private final CountDownLatch readHeld = new CountDownLatch(1);
    private final CountDownLatch readReleased = new CountDownLatch(1);
    private final ThreadLocal<Boolean> holding = ThreadLocal.withInitial(() -> false);

    /// The first life: 500 records, consumed by the group, which commits its own cursor.
    @BeforeEach
    void setUp() {
        startNode();
        createStream();
        publish("old-", 0L, CURSOR);
        startConsumer();
        awaitDelivered(CURSOR);
        awaitCommitted(CURSOR);
        assertThat(cursor().ownerEpoch()).as("control: the cursor belongs to the first life's epoch")
                  .isEqualTo(FIRST_LIFE);
        delivered.clear();
    }

    @AfterEach
    void tearDown() {
        consumer.close();
        owner.close();
        cursorStorage.shutdown();
    }

    @Test
    void theCursorOfAStreamThatWasNotDeleted_resumesWhereItWasCommitted() {
        consumer.close();
        publish("late-", CURSOR, HEAD);
        startConsumer();
        awaitDelivered(HEAD - CURSOR);
        awaitCommitted(HEAD);
        assertThat(delivered).as("delivered from the cursor").containsExactlyElementsOf(records("late-", CURSOR, HEAD));
    }

    /// The group is not running while the stream is replaced, and the new log is past the old cursor before the group reads.
    @Test
    void everyRecordOfARecreatedStream_isDeliveredOnce_andItsCursorIsCommitted() {
        consumer.close();
        deleteAndCreateAgain();
        publish("new-", 0L, HEAD);
        startConsumer();
        awaitDelivered(HEAD);
        awaitCommitted(HEAD);
        assertNewLogConsumedOnce();
    }

    /// The group stays subscribed through the delete and the create.
    @Test
    void everyRecordOfARecreatedStream_isDeliveredOnce_toAGroupThatStayedSubscribed() {
        deleteAndCreateAgain();
        publish("new-", 0L, HEAD);
        awaitDelivered(HEAD);
        awaitCommitted(HEAD);
        assertNewLogConsumedOnce();
    }

    /// The group commits below the old cursor first: a restart resumes from the new, lower one.
    @Test
    void aCursorOfTheNewLogBelowTheOldOne_isCommitted_andResumedFrom() {
        consumer.close();
        deleteAndCreateAgain();
        publish("new-", 0L, 100L);
        startConsumer();
        awaitDelivered(100L);
        awaitCommitted(100L);
        consumer.close();
        publish("new-", 100L, HEAD);
        startConsumer();
        awaitDelivered(HEAD);
        awaitCommitted(HEAD);
        assertNewLogConsumedOnce();
    }

    /// The group's read at its old position is admitted under the first life's ownership record, and the stream is replaced before that read
    /// reaches the log. Its answer must not carry records of the new log: the group has read none of them yet.
    @Test
    void aReadAdmittedBeforeTheDelete_doesNotAnswerFromTheRecreatedStreamsLog() {
        consumer.close();
        holdNextRead.set(true);
        startConsumer();
        awaitLatch("the group's read at " + CURSOR + " is admitted and held", readHeld);
        deleteAndCreateAgain();
        publish("new-", 0L, HEAD);
        readReleased.countDown();
        await("the held read is answered", () -> !heldAnswer.isEmpty());
        PollUntil.pollUntil(this::cursorStandsAtTheHeadOfTheNewLog, met -> met, WAIT);
        var trace = "held read answered " + heldAnswer + "; delivered " + delivered.size() + " records starting "
                    + delivered.stream().limit(12).toList() + "; cursor commits " + commits;

        assertThat(heldAnswer).as("answer of the read admitted before the delete: " + trace)
                  .noneMatch(answer -> answer.contains("new-"));
        assertThat(delivered).as("every record of the new log, from its start, once: " + trace)
                  .containsExactlyElementsOf(records("new-", 0L, HEAD));
    }

    private boolean cursorStandsAtTheHeadOfTheNewLog() {
        return cursor().committedOffset() == HEAD && cursor().ownerEpoch().equals(ownership().ownerEpoch());
    }

    private static void awaitLatch(String description, CountDownLatch latch) {
        await(description, () -> latch.getCount() == 0);
    }

    /// The consumer's validated read. The first one issued at the old cursor after the hold is armed is marked, so that its admission is held.
    private Promise<StreamPartitionManager.EpochRead> consumerRead(String stream,
                                                                   int partition,
                                                                   long fromOffset,
                                                                   int maxEvents,
                                                                   Epoch epoch) {
        if (fromOffset != CURSOR || !holdNextRead.compareAndSet(true, false)) {
            return owner.readServingTiered(stream, partition, fromOffset, maxEvents, epoch);
        }

        holding.set(true);

        return owner.readServingTiered(stream, partition, fromOffset, maxEvents, epoch)
                    .onSuccess(read -> heldAnswer.add("from " + fromOffset + " under " + epoch + ": " + describe(read)))
                    .onFailure(cause -> heldAnswer.add("from " + fromOffset + " under " + epoch + ": refused " + cause.message()));
    }

    private static String describe(StreamPartitionManager.EpochRead read) {
        return "owner epoch " + read.ownerEpoch() + ", records " + read.events()
                                                                       .stream()
                                                                       .map(event -> event.offset() + ":" + new String(event.data(), UTF_8))
                                                                       .toList();
    }

    /// The committed record an admission judges by. A marked read takes the record as committed now and waits: what runs after this is the
    /// pure epoch judgement and then the read of the log, so the wait stands between the admission and the log read.
    private Option<StreamPartitionOwnershipValue> recordForAdmission() {
        var record = Option.some(ownership());

        if (holding.get() && calledByAdmission()) {
            holding.set(false);
            readHeld.countDown();
            blockUntilReleased();
        }

        return record;
    }

    /// The owner gate reads the record too; only the admission's read is the one to hold.
    private static boolean calledByAdmission() {
        return StackWalker.getInstance()
                          .walk(frames -> frames.anyMatch(frame -> "admitted".equals(frame.getMethodName())));
    }

    private void blockUntilReleased() {
        try {
            assertThat(readReleased.await(WAIT.toSeconds() * 3, TimeUnit.SECONDS)).as("control: the held read is released")
                      .isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail("interrupted while the read was held");
        }
    }

    private void assertNewLogConsumedOnce() {
        assertThat(delivered).as("every record of the new log, from its start, once")
                  .containsExactlyElementsOf(records("new-", 0L, HEAD));
        assertThat(cursor().ownerEpoch()).as("the cursor belongs to the epoch the new log began under")
                  .isEqualTo(ownership().ownerEpoch());
    }

    /// The delete removes the config; the cursor, the ownership record and the assignment stay, which is what makes a skip possible.
    private void deleteAndCreateAgain() {
        var firstLife = committedConfig().unwrap().incarnation();
        var ownedBefore = ownership();

        owner.destroyStream(STREAM).unwrap();
        assertThat(committedConfig().isEmpty()).as("control: the delete is committed").isTrue();
        assertThat(cursor().committedOffset()).as("control: the delete leaves the cursor").isEqualTo(CURSOR);
        assertThat(ownership()).as("control: the delete leaves the ownership record").isEqualTo(ownedBefore);
        assertThat(kv.getTyped(assignmentKey(),
                               ConsumerAssignmentValue.class).isPresent()).as("control: the delete leaves the assignment")
                  .isTrue();
        createStream();
        assertThat(committedConfig().unwrap().incarnation()).as("control: another life of the name")
                  .isNotEqualTo(firstLife);
    }

    /// The create of the stream, and the owner gate its first action passes.
    private void createStream() {
        owner.createStream(config()).unwrap();
        await("the owner is activated for the created log",
              () -> activation.admit(STREAM, PARTITION)
                              .isSuccess());
    }

    private void startNode() {
        var router = MessageRouter.mutable();

        router.addRoute(ValuePut.class, this::deliverPut);
        router.addRoute(ValueRemove.class, this::deliverRemove);
        kv = new KVStore<>(router, noopSerializer(), noopDeserializer());
        highWater = OwnershipEpochHighWater.ownershipEpochHighWater(kv);
        cursorStorage = StorageInstance.storageInstance("cursors",
                                                        List.of(MemoryTier.memoryTier(BUDGET_BYTES)),
                                                        MetadataStore.inMemoryMetadataStore("cursors"));
        owner = StreamPartitionManager.streamPartitionManager(BUDGET_BYTES,
                                                              EvictionListener.NOOP,
                                                              ReplicationManager.NONE,
                                                              new ApplyingClusterNode(),
                                                              highWater,
                                                              KvStreamOwnerEpochSource.kvStreamOwnerEpochSource(kv),
                                                              CommittedEpochStarts.committedEpochStarts(kv),
                                                              Option.some(AppendLog.Opener.directory(dir)),
                                                              LastSealedOffsetSource.none(),
                                                              DurableSealedOffsetSource.none());
        activation = activation();
        owner.committedConfigSource(_ -> committedConfig());
        owner.placementRoleSupplier((_, _) -> ReplicaSetController.Role.OWNER);
        owner.ownerLease(OwnerLease.TEST_VALID);
        owner.ownershipRecords((_, _) -> recordForAdmission());
        owner.ownerServeGate(activation::admit);
        owner.ownerActivated(activation::isActivated);
        activation.activationListener(owner::onOwnerActivated);
        formCluster();
    }

    /// The cluster state of a formed cluster: a leader, the partition owned by this node with no recorded start, and the group's assignment.
    private void formCluster() {
        apply(List.of(new KVCommand.Put<>(LeaderKey.INSTANCE, LEADER)));
        apply(List.of(new KVCommand.Put<>(ownershipKey(),
                                          StreamPartitionOwnershipValue.streamPartitionOwnershipValue(SELF,
                                                                                                      FIRST_LIFE,
                                                                                                      1L,
                                                                                                      HlcTimestamp.ZERO,
                                                                                                      List.of(SELF),
                                                                                                      1L))));
        apply(List.of(new KVCommand.Put<>(assignmentKey(),
                                          ConsumerAssignmentValue.consumerAssignmentValue(SELF,
                                                                                          ASSIGNMENT,
                                                                                          1L,
                                                                                          HlcTimestamp.ZERO))));
    }

    private OwnerActivation activation() {
        return OwnerActivation.ownerActivation(SELF,
                                               (_, _) -> Option.some(ownership()),
                                               (_, _) -> true,
                                               Option.none(),
                                               () -> List.of(SELF),
                                               (_, _, _) -> Promise.success(-1L),
                                               (stream, partition) -> owner.appendedHead(stream, partition),
                                               (_, _, _, _) -> Promise.success(0L),
                                               () -> true,
                                               (_, _, _, _, _) -> Promise.success(List.of()),
                                               _ -> Unit.unit(),
                                               TimeSpan.timeSpan(1).hours(),
                                               (stream, partition) -> owner.ringIncarnation(stream, partition)
                                                                           .or(-1L),
                                               StreamAssembly.streamLineageCommit(() -> Option.some(LEADER),
                                                                                  commands -> Promise.success(apply(commands)),
                                                                                  HlcClock.hlcClock(SELF)));
    }

    /// Records at the offsets `from` (inclusive) to `to` (exclusive), each naming the offset it is written at.
    private void publish(String prefix, long from, long to) {
        LongStream.range(from, to).forEach(offset -> assertThat(owner.publishLocal(STREAM,
                                                                                   PARTITION,
                                                                                   (prefix + offset).getBytes(UTF_8),
                                                                                   System.currentTimeMillis())
                                                                     .unwrap()).as("control: the offset written")
                                                               .isEqualTo(offset));
    }

    private void startConsumer() {
        consumer = StreamConsumerRuntime.streamConsumerRuntime(owner,
                                                               DeadLetterHandler.deadLetterHandler(),
                                                               cursorStore(),
                                                               StreamConsumerRuntime.validatingReader((_, _, _, _) -> unvalidatedRead(),
                                                                                                      this::consumerRead));
        consumer.subscribe(STREAM,
                           PARTITION,
                           ConsumerConfig.consumerConfig(GROUP),
                           (offset, payload, _) -> deliver(offset, payload),
                           StreamConsumerRuntime.IdlePolicy.REAP_WHEN_IDLE,
                           ADMITTED)
                .unwrap();
    }

    private static <T> T unvalidatedRead() {
        return fail("a consumer reads through the validated read");
    }

    private Promise<Unit> deliver(long offset, byte[] payload) {
        delivered.add(offset + ":" + new String(payload, UTF_8));

        return Promise.unitPromise();
    }

    private void awaitDelivered(long count) {
        PollUntil.pollUntil(delivered::size, size -> size >= count, WAIT).assertMet("deliveries expected: " + count
                                                                                   + ", first and count so far: " + delivered.stream()
                                                                                                                             .findFirst()
                                                                                   + ", " + delivered.size());
    }

    private void awaitCommitted(long offset) {
        await("the group's cursor is committed at " + offset,
              () -> kv.getTyped(cursorKey(),
                                StreamCursorCheckpointValue.class)
                      .filter(value -> value.committedOffset() == offset)
                      .isPresent());
    }

    private static void await(String description, BooleanSupplier condition) {
        PollUntil.pollUntil(condition::getAsBoolean, met -> met, WAIT).assertMet(description);
    }

    /// The node's own cursor file and the cluster's cursor, as a node wires them: both live through the delete.
    private ConsumerCursorStore cursorStore() {
        return ClusterCursorStore.clusterCursorStore(CursorStore.cursorStore(cursorStorage),
                                                     SELF,
                                                     key -> kv.getTyped(key, StreamCursorCheckpointValue.class),
                                                     (_, _, _) -> kv.getTyped(assignmentKey(),
                                                                              ConsumerAssignmentValue.class),
                                                     commands -> Promise.success(apply(commands)).mapToUnit(),
                                                     () -> false);
    }

    private static final ConsumerFence ADMITTED = new ConsumerFence() {
        @Override
        public Epoch epoch() {
            return ASSIGNMENT;
        }

        @Override
        public boolean admitted() {
            return true;
        }
    };

    private static List<String> records(String prefix, long from, long to) {
        return LongStream.range(from, to)
                         .mapToObj(offset -> offset + ":" + prefix + offset)
                         .toList();
    }

    private Option<StreamConfig> committedConfig() {
        return kv.getTyped(StreamConfigKey.streamConfigKey(STREAM),
                           StreamConfigValue.class)
                 .map(StreamConfigValue::config);
    }

    private StreamPartitionOwnershipValue ownership() {
        return kv.getTyped(ownershipKey(),
                           StreamPartitionOwnershipValue.class)
                 .unwrap();
    }

    private StreamCursorCheckpointValue cursor() {
        return kv.getTyped(cursorKey(),
                           StreamCursorCheckpointValue.class)
                 .unwrap();
    }

    /// One batch at a time, as the applier of a node runs them.
    @SuppressWarnings({"rawtypes", "unchecked"})
    private synchronized List<Object> apply(List<? extends KVCommand<?>> commands) {
        return kv.process(kv.createBatch((List) commands));
    }

    /// The store tells the manager and the epoch high-water of what was applied, as the router of a node does.
    @SuppressWarnings({"rawtypes", "unchecked"})
    private void deliverPut(ValuePut put) {
        if (put.cause().key() instanceof StreamConfigKey) {
            owner.onStreamConfigPut((ValuePut<StreamConfigKey, StreamConfigValue>) put);
        }

        if (put.cause().value() instanceof StreamCursorCheckpointValue cursor) {
            commits.add(cursor.committedOffset() + " under " + cursor.ownerEpoch());
        }

        if (put.cause().key() instanceof StreamPartitionOwnershipKey) {
            highWater.onStreamPartitionOwnershipPut((ValuePut<StreamPartitionOwnershipKey, StreamPartitionOwnershipValue>) put);
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void deliverRemove(ValueRemove remove) {
        if (remove.cause().key() instanceof StreamConfigKey) {
            owner.onStreamConfigRemove((ValueRemove<StreamConfigKey, StreamConfigValue>) remove);
        }
    }

    private static StreamPartitionOwnershipKey ownershipKey() {
        return StreamPartitionOwnershipKey.streamPartitionOwnershipKey(STREAM, PARTITION);
    }

    private static ConsumerAssignmentKey assignmentKey() {
        return ConsumerAssignmentKey.consumerAssignmentKey(STREAM, PARTITION, GROUP);
    }

    private static StreamCursorCheckpointKey cursorKey() {
        return StreamCursorCheckpointKey.streamCursorCheckpointKey(STREAM, PARTITION, GROUP);
    }

    private static StreamConfig config() {
        return StreamConfig.streamConfig(STREAM,
                                         1,
                                         RetentionPolicy.retentionPolicy(10_000, 1024 * 1024, 3_600_000),
                                         "earliest");
    }

    /// Applies each batch to the shared store before it answers, as the consensus applier of this node does.
    private final class ApplyingClusterNode implements ClusterNode<KVCommand<AetherKey>> {
        @Override
        public NodeId self() {
            return SELF;
        }

        @Override
        public TopologyManager topologyManager() {
            return fail("no part of this test asks for the topology");
        }

        @Override
        public Promise<Unit> start() {
            return Promise.unitPromise();
        }

        @Override
        public Promise<Unit> stop() {
            return Promise.unitPromise();
        }

        @Override
        @SuppressWarnings("unchecked")
        public <R> Promise<List<R>> apply(List<KVCommand<AetherKey>> commands) {
            return Promise.success((List<R>) RecreatedStreamCursorTest.this.apply(commands));
        }
    }

    private static Serializer noopSerializer() {
        return new Serializer() {
            @Override
            public <T> void write(ByteBuf buffer, T value) {}
        };
    }

    private static Deserializer noopDeserializer() {
        return new Deserializer() {
            @Override
            public <T> T read(ByteBuf buffer) {
                return fail("no part of this test reads a snapshot");
            }
        };
    }
}
