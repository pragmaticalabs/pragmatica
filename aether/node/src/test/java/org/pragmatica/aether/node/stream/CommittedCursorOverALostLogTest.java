// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.stream;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.LongStream;

import org.pragmatica.aether.node.assembly.StreamAssembly;
import org.pragmatica.aether.slice.ConsumerConfig;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.generation.RewindEpoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ConsumerAssignmentKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamCursorCheckpointKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamPartitionOwnershipKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerAssignmentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamCursorCheckpointValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionOwnershipValue;
import org.pragmatica.aether.stream.ConsumerFence;
import org.pragmatica.aether.stream.DeadLetterHandler;
import org.pragmatica.aether.stream.OffHeapRingBuffer;
import org.pragmatica.aether.stream.OwnerActivation;
import org.pragmatica.aether.stream.OwnerLease;
import org.pragmatica.aether.stream.StreamConsumerRuntime;
import org.pragmatica.aether.stream.StreamPartitionManager;
import org.pragmatica.aether.stream.replication.ReplicaSetController;
import org.pragmatica.aether.stream.segment.ConsumerCursorStore;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.testing.PollUntil;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

/// A consumer group's committed cursor is 500 and the partition's log is lost: the log starts again at offset 0 and grows past 500 before the
/// group reads. The new records below 500 are delivered, not skipped: the restarted owner commits a new epoch that begins at its own head, and a
/// cursor of an earlier epoch above that start is told to re-read from it.
///
/// The WAL, the partition manager, the owner activation, the node's lineage commit, the KV applier, the cluster cursor store and the consumer
/// runtime are the real ones. Only the consensus round is replaced, by a direct apply.
class CommittedCursorOverALostLogTest {
    private static final String STREAM = "orders";
    private static final String GROUP = "group-1";
    private static final int PARTITION = 0;
    private static final NodeId SELF = new NodeId("node-1");
    private static final LeaderValue LEADER = new LeaderValue(SELF, 1L);
    private static final Epoch FIRST_LIFE = Epoch.epoch(1L, 1L, 1L);
    /// The ownership a cluster formed again from a backup mints: a higher incarnation, and no recorded start yet.
    private static final Epoch RESTORED_CLUSTER = Epoch.epoch(2L, 1L, 1L);
    private static final Epoch ASSIGNMENT = Epoch.epoch(1L, 1L, 9L);
    private static final long CURSOR = 500L;
    /// The offset after the last record: the log is past the cursor before the group reads.
    private static final long HEAD = 510L;
    private static final long BUDGET_BYTES = 64L * 1024 * 1024;

    @TempDir
    Path dir;

    private KVStore<AetherKey, AetherValue> kv;
    private StreamPartitionManager owner;
    private StreamPartitionManager wakeChannel;
    private StreamConsumerRuntime consumer;
    private final List<String> delivered = new CopyOnWriteArrayList<>();

    /// The first life: 500 records, all consumed, the cursor committed under the owner epoch they were read in.
    @BeforeEach
    void setUp() {
        wakeChannel = StreamPartitionManager.streamPartitionManager();
        wakeChannel.createStream(config()).unwrap();
        kv = clusterState(FIRST_LIFE);
        startOwner(dir.resolve("first"));
        publish("old-", 0L, CURSOR);
        assertThat(ownership().ownerEpoch()).as("control: the first life runs under its own epoch").isEqualTo(FIRST_LIFE);
        assertThat(cursorStore().commit(GROUP, STREAM, PARTITION, CURSOR, ASSIGNMENT, RewindEpoch.NONE, FIRST_LIFE).await().isSuccess()).isTrue();
        assertThat(cursor().committedOffset()).as("control: the committed cursor").isEqualTo(CURSOR);
    }

    @AfterEach
    void tearDown() {
        Option.option(consumer).onPresent(StreamConsumerRuntime::close);
        owner.close();
        wakeChannel.close();
    }

    /// The same restart with the log intact: the cursor holds, nothing is read again.
    @Test
    void theCursorOfAnIntactLog_resumesWhereItWasCommitted() {
        owner.close();
        startOwner(dir.resolve("first"));
        publish("late-", CURSOR, HEAD);
        consumeUntil(HEAD - CURSOR);

        assertThat(delivered).as("delivered from the cursor").containsExactlyElementsOf(records("late-", CURSOR, HEAD));
    }

    /// The log is lost while the cluster state lives on: the cursor and the ownership record are the ones of the lost log.
    @Test
    void newRecordsBelowTheCursor_areDelivered_whenTheLogIsLostAndTheClusterStateIsKept() {
        owner.close();
        startOwner(dir.resolve("replaced"));
        publish("new-", 0L, HEAD);
        consumeUntil(HEAD);

        assertThat(delivered).as("every record of the new log, from its start").containsExactlyElementsOf(records("new-", 0L, HEAD));
    }

    /// The whole cluster is lost and formed again with the cursor put back. Ownership is runtime state that no backup holds, so the new cluster
    /// mints its own.
    @Test
    void newRecordsBelowTheCursor_areDelivered_whenTheLogIsLostAndTheCursorIsRestored() {
        var restored = cursor();

        owner.close();
        kv = clusterState(RESTORED_CLUSTER);
        apply(kv, List.of(new KVCommand.Put<>(cursorKey(), restored)));
        assertThat(cursor().committedOffset()).as("control: the restored cursor is committed").isEqualTo(CURSOR);
        startOwner(dir.resolve("restored"));
        publish("new-", 0L, HEAD);
        consumeUntil(HEAD);

        assertThat(delivered).as("every record of the new log, from its start").containsExactlyElementsOf(records("new-", 0L, HEAD));
    }

    /// The cluster state of a formed cluster: a leader, the partition owned by this node under `epoch` with no recorded start, and the group's assignment.
    private static KVStore<AetherKey, AetherValue> clusterState(Epoch epoch) {
        var store = new KVStore<AetherKey, AetherValue>(MessageRouter.mutable(), noopSerializer(), noopDeserializer());

        apply(store, List.of(new KVCommand.Put<>(LeaderKey.INSTANCE, LEADER)));
        apply(store, List.of(new KVCommand.Put<>(ownershipKey(),
                                                 StreamPartitionOwnershipValue.streamPartitionOwnershipValue(SELF, epoch, 1L, HlcTimestamp.ZERO, List.of(SELF), 1L))));
        apply(store, List.of(new KVCommand.Put<>(assignmentKey(), ConsumerAssignmentValue.consumerAssignmentValue(SELF, ASSIGNMENT, 1L, HlcTimestamp.ZERO))));

        return store;
    }

    /// A node process over the log under `home`: recovery, then the owner activation, which commits where this owner's epoch begins.
    private void startOwner(Path home) {
        owner = StreamPartitionManager.streamPartitionManager(BUDGET_BYTES, Option.some(home));
        owner.placementRoleSupplier((_, _) -> ReplicaSetController.Role.OWNER);
        owner.ownerLease(OwnerLease.TEST_VALID);
        owner.ownershipRecords((_, _) -> Option.some(ownership()));
        owner.createStream(config()).unwrap();

        assertThat(activation().activate(STREAM, PARTITION).await().isSuccess()).as("control: the owner activated").isTrue();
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
                                               (stream, partition) -> owner.ringIncarnation(stream, partition).or(-1L),
                                               StreamAssembly.streamLineageCommit(() -> Option.some(LEADER),
                                                                                  commands -> Promise.success(apply(kv, commands)),
                                                                                  HlcClock.hlcClock(SELF)));
    }

    /// Records at the offsets `from` (inclusive) to `to` (exclusive), each naming the offset it is written at.
    private void publish(String prefix, long from, long to) {
        LongStream.range(from, to)
                  .forEach(offset -> assertThat(owner.publishLocal(STREAM, PARTITION, (prefix + offset).getBytes(UTF_8), System.currentTimeMillis()).unwrap()).as("control: the offset written").isEqualTo(offset));
    }

    private void consumeUntil(long count) {
        consumer = StreamConsumerRuntime.streamConsumerRuntime(wakeChannel, DeadLetterHandler.deadLetterHandler(), cursorStore(), ownerReader());
        consumer.subscribe(STREAM,
                           PARTITION,
                           ConsumerConfig.consumerConfig(GROUP),
                           (offset, payload, _) -> deliver(offset, payload),
                           StreamConsumerRuntime.IdlePolicy.REAP_WHEN_IDLE,
                           ADMITTED)
                .unwrap();

        var tick = new AtomicLong();

        PollUntil.pollUntil(() -> wake(tick.incrementAndGet()), size -> size >= count, Duration.ofSeconds(20))
                 .assertMet("deliveries expected: " + count + ", first and count so far: " + delivered.stream().findFirst() + ", " + delivered.size());
    }

    private Promise<Unit> deliver(long offset, byte[] payload) {
        delivered.add(offset + ":" + new String(payload, UTF_8));

        return Promise.unitPromise();
    }

    /// An append to the consumer's local ring wakes it; the owner is read through the reader.
    private int wake(long tick) {
        wakeChannel.publishLocal(STREAM, PARTITION, ("wake-" + tick).getBytes(UTF_8), System.currentTimeMillis()).unwrap();

        return delivered.size();
    }

    /// The owner's side of a consumer read, as the node's read router calls it.
    private StreamConsumerRuntime.PartitionReader ownerReader() {
        return new StreamConsumerRuntime.PartitionReader() {
            @Override
            public Promise<List<OffHeapRingBuffer.RawEvent>> read(String stream, int partition, long from, int max) {
                throw new AssertionError("a consumer reads through readFrom");
            }

            @Override
            public Promise<StreamPartitionManager.EpochRead> readFrom(String stream, int partition, long from, int max, Epoch consumerEpoch) {
                return owner.readServingTiered(stream, partition, from, max, consumerEpoch);
            }
        };
    }

    /// The restarted node's own cursor file is lost with the log, so the cluster's cursor is the only one.
    private ConsumerCursorStore cursorStore() {
        return ClusterCursorStore.clusterCursorStore(new NoLocalCursor(),
                                                     SELF,
                                                     key -> kv.getTyped(key, StreamCursorCheckpointValue.class),
                                                     (_, _, _) -> kv.getTyped(assignmentKey(), ConsumerAssignmentValue.class),
                                                     commands -> Promise.success(apply(kv, commands)).mapToUnit(),
                                                     () -> false);
    }

    private record NoLocalCursor() implements ConsumerCursorStore {
        @Override
        public Promise<CommitOutcome> commit(String group, String stream, int partition, long offset) {
            return Promise.success(CommitOutcome.persisted());
        }

        @Override
        public Promise<Option<Long>> fetch(String group, String stream, int partition) {
            return Promise.success(Option.none());
        }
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

    private StreamPartitionOwnershipValue ownership() {
        return kv.getTyped(ownershipKey(), StreamPartitionOwnershipValue.class).unwrap();
    }

    private StreamCursorCheckpointValue cursor() {
        return kv.getTyped(cursorKey(), StreamCursorCheckpointValue.class).unwrap();
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static List<Object> apply(KVStore<AetherKey, AetherValue> store, List<? extends KVCommand<?>> commands) {
        return store.process(store.createBatch((List) commands));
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
        return StreamConfig.streamConfig(STREAM, 1, RetentionPolicy.retentionPolicy(10_000, 1024 * 1024, 3_600_000), "earliest");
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
                return null;
            }
        };
    }
}
