// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.projection;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.aether.node.stream.ClusterCursorStore;
import org.pragmatica.aether.node.stream.ConsumerAssignmentWriter.CommittedAssignments;
import org.pragmatica.aether.resource.projection.ProjectionStore.PartitionRange;
import org.pragmatica.aether.resource.projection.ProjectionStore.ReplayRange;
import org.pragmatica.aether.resource.projection.ProjectionStore.RewindToken;
import org.pragmatica.aether.slice.ConsumerConfig;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.generation.RewindEpoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerAssignmentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamCursorCheckpointValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionOwnershipValue;
import org.pragmatica.aether.stream.ConsumerFence;
import org.pragmatica.aether.stream.DeadLetterHandler;
import org.pragmatica.aether.stream.OffHeapRingBuffer;
import org.pragmatica.aether.stream.OwnerLease;
import org.pragmatica.aether.stream.StreamConsumerRuntime;
import org.pragmatica.aether.stream.StreamPartitionManager;
import org.pragmatica.aether.stream.segment.ConsumerCursorStore;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import org.pragmatica.testing.PollUntil;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;
import static org.pragmatica.aether.stream.StreamPartitionManager.streamPartitionManager;

/// Lane A of the s0 cursor-zero-epoch fix, A-06 end to end on the REAL node wiring (owner ruling Q2 (a): a ZERO owner epoch never
/// becomes a consumer's read epoch): a projection rebuild's [NodeReplayCursor] puts `StreamCursorCheckpointValue.rewindRecord`
/// (owner epoch hard-coded ZERO), [ClusterCursorStore] resumes the group at that record (it outranks the local cursor by rewind
/// epoch), and the real [StreamConsumerRuntime] reads the real owner [StreamPartitionManager], whose committed record says E2
/// began at offset 3.
///
/// The group had read r-0..r-7 under E1 (local cursor 8). The owner then restarted: E2 re-assigned offsets 3.. (r-3..r-9 are E2's).
/// The rebuild rewinds the group to offset 5. Under E1 the owner would answer the divergence and the group would re-read from 3;
/// under ZERO it is admitted and reads from 5, so E2's offsets 3 and 4 are never delivered.
class ZeroOwnerEpochRewindSkipTest {
    private static final String STREAM = "orders";
    private static final String GROUP = "group-1";
    private static final int PARTITION = 0;
    private static final NodeId SELF = NodeId.nodeId("node-1").unwrap();
    private static final Epoch ASSIGNMENT_EPOCH = Epoch.epoch(0L, 1L, 1L);
    private static final Epoch E1 = Epoch.epoch(1L, 1L, 1L);
    private static final RewindToken TOKEN = new RewindToken(1L, 1L, 1L);
    private static final String ENABLE = " -- lane B: the fix makes the @Disabled sibling pass; enable it, delete this tripwire";

    private StreamPartitionManager owner;
    private StreamPartitionManager wakeChannel;
    private StreamConsumerRuntime consumer;
    private final AtomicReference<Option<StreamCursorCheckpointValue>> committed = new AtomicReference<>(Option.none());
    private Option<StreamCursorCheckpointValue> rewindRecord = Option.none();
    private final List<String> delivered = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        wakeChannel = streamPartitionManager();
        wakeChannel.createStream(config()).onFailure(cause -> fail(cause.message()));
        owner = streamPartitionManager();
        owner.createStream(config()).onFailure(cause -> fail(cause.message()));
        owner.ownerLease(OwnerLease.TEST_VALID);

        var record = StreamPartitionOwnershipValue.streamPartitionOwnershipValue(SELF, E1, 1L, HlcTimestamp.ZERO, List.of(SELF), 1L)
                                                  .withEpochStart(0L)
                                                  .restarted(3L, HlcTimestamp.ZERO);

        owner.ownershipRecords((_, _) -> Option.some(record));
        for (var i = 0; i < 10; i++) {
            owner.publishLocal(STREAM, PARTITION, ("r-" + i).getBytes(UTF_8), 1000L + i).onFailure(cause -> fail(cause.message()));
        }
    }

    @AfterEach
    void tearDown() {
        Option.option(consumer).onPresent(StreamConsumerRuntime::close);
        owner.close();
        wakeChannel.close();
    }

    @Test
    void tripwire_rebuildRewind_resumesWithAZeroOwnerEpoch_andSkipsTheOffsetsE2Assigned() {
        rewindThenResume(false);

        assertThat(rewindRecord.map(StreamCursorCheckpointValue::ownerEpoch).or(E1))
            .as("control: the rewind record the rebuild committed carries the owner epoch ZERO (AetherValue.rewindRecord)" + ENABLE)
            .isEqualTo(Epoch.ZERO);
        assertThat(delivered.getFirst()).as("A-06 today: the group resumes at the rewind offset and offsets 3 and 4 are skipped" + ENABLE)
                                        .isEqualTo("5:r-5");
    }

    @Disabled("lane B: a ZERO owner epoch must never be a consumer's read epoch (A-06, owner ruling Q2 (a)); enable with the fix")
    @Test
    void rebuildRewind_doesNotSkipTheOffsetsE2Assigned() {
        rewindThenResume(true);

        assertThat(delivered).as("no skip: offsets 3 and 4, assigned by E2 below the rewind offset, are delivered")
                             .contains("3:r-3", "4:r-4");
    }

    private void rewindThenResume(boolean expectFromE2Start) {
        var assignment = ConsumerAssignmentValue.consumerAssignmentValue(SELF, ASSIGNMENT_EPOCH, 1L, HlcTimestamp.ZERO);
        CommittedAssignments assignments = (_, _, _) -> Option.some(assignment);
        var witness = acceptedWitness();
        var rewind = new NodeReplayCursor(STREAM,
                                          () -> Result.success(GROUP),
                                          () -> Option.some(1),
                                          mock(PartitionBounds.class),
                                          this::apply,
                                          _ -> Promise.success(committed.get()),
                                          assignments,
                                          () -> 1L,
                                          witness);

        rewind.rewind(new ReplayRange(Map.of(PARTITION, new PartitionRange(5L, 9L))), TOKEN)
              .await()
              .onFailure(cause -> fail("rewind: " + cause.message()));
        rewindRecord = committed.get();

        var store = ClusterCursorStore.clusterCursorStore(new LocalAtEight(),
                                                          SELF,
                                                          _ -> committed.get(),
                                                          assignments,
                                                          this::apply,
                                                          () -> false);

        consumer = StreamConsumerRuntime.streamConsumerRuntime(wakeChannel, DeadLetterHandler.deadLetterHandler(), store, ownerReader());
        consumer.subscribe(STREAM,
                           PARTITION,
                           ConsumerConfig.consumerConfig(GROUP),
                           (offset, payload, ts) -> {
                               delivered.add(offset + ":" + new String(payload, UTF_8));

                               return Promise.unitPromise();
                           },
                           StreamConsumerRuntime.IdlePolicy.REAP_WHEN_IDLE,
                           FENCE)
                .onFailure(cause -> fail(cause.message()));
        keepWaking(size -> size >= (expectFromE2Start ? 7 : 5));
    }

    /// An accepting applier: a put's value becomes the committed one (the guard's refusals are pinned in other tests).
    private Promise<Unit> apply(List<KVCommand<AetherKey>> commands) {
        if (commands.getFirst() instanceof KVCommand.Put<?, ?> put && put.value() instanceof StreamCursorCheckpointValue value) {
            committed.set(Option.some(value));
        }

        return Promise.success(Unit.unit());
    }

    private static CommitWitness acceptedWitness() {
        return new CommitWitness() {
            @Override
            public Watch watch(AetherKey.StreamCursorCheckpointKey key, StreamCursorCheckpointValue record) {
                return new Watch() {
                    @Override
                    public boolean seen() {
                        return true;
                    }

                    @Override
                    public void close() {}
                };
            }

            @Override
            public void onPut(org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut<?, ?> put) {}
        };
    }

    /// The node's local cursor half: the group had read through offset 7 under E1 and committed 8, no rewind.
    private static final class LocalAtEight implements ConsumerCursorStore {
        @Override
        public Promise<CommitOutcome> commit(String group, String stream, int partition, long offset) {
            return Promise.success(CommitOutcome.persisted());
        }

        @Override
        public Promise<Option<Long>> fetch(String group, String stream, int partition) {
            return Promise.success(Option.some(8L));
        }

        @Override
        public Promise<Option<Cursor>> fetchCursor(String group, String stream, int partition, Epoch assignmentEpoch) {
            return Promise.success(Option.some(Cursor.cursor(8L, RewindEpoch.NONE, E1)));
        }
    }

    private StreamConsumerRuntime.PartitionReader ownerReader() {
        return new StreamConsumerRuntime.PartitionReader() {
            @Override
            public Promise<List<OffHeapRingBuffer.RawEvent>> read(String stream, int partition, long from, int max) {
                throw new AssertionError("a consumer reads through readFrom");
            }

            @Override
            public Promise<StreamPartitionManager.EpochRead> readFrom(String stream, int partition, long from, int max, Epoch consumerEpoch) {
                return owner.readServing(stream, partition, from, max, consumerEpoch).async();
            }
        };
    }

    /// Each poll publishes one wake-up to the consumer's local ring (the owner is read through the reader), then reports the count.
    private void keepWaking(java.util.function.IntPredicate done) {
        var tick = new java.util.concurrent.atomic.AtomicLong();

        PollUntil.pollUntil(() -> {
            wakeChannel.publishLocal(STREAM, PARTITION, ("wake-" + tick.incrementAndGet()).getBytes(UTF_8), tick.get());

            return delivered.size();
        }, done::test, java.time.Duration.ofSeconds(4));
    }

    private static final ConsumerFence FENCE = new ConsumerFence() {
        @Override
        public Epoch epoch() {
            return ASSIGNMENT_EPOCH;
        }

        @Override
        public boolean admitted() {
            return true;
        }
    };

    private static StreamConfig config() {
        return StreamConfig.streamConfig(STREAM, 1, RetentionPolicy.retentionPolicy(1_000, 1024 * 1024, 60_000), "earliest");
    }
}
