// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.pragmatica.aether.slice.ConsumerConfig;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.generation.RewindEpoch;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionOwnershipValue;
import org.pragmatica.aether.stream.segment.ConsumerCursorStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;

import org.pragmatica.testing.PollUntil;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.aether.stream.StreamPartitionManager.streamPartitionManager;

/// Lane A of the s0 cursor-zero-epoch fix (owner ruling Q2 (a)): a ZERO owner epoch must never become a consumer's read epoch.
/// A-06 (1b-sca-r3): [ConsumerRuntimeState] `resumeAt` adopts the fetched cursor's owner epoch unconditionally, ZERO included,
/// and [EpochValidation#admit] answers success for a ZERO consumer epoch before it consults any start, so a ZERO cursor skips
/// the records the owner's later lineage assigned below the cursor.
///
/// Fixture: the owner's ring holds r-0..r-7 and its committed record says E1 began at 0 and E2 (the restarted owner) at 3, so
/// offsets 3.. are E2's. The group's cursor is at 5. Under E1 the owner answers the divergence and the group re-reads from 3
/// (the control). Under ZERO the group is admitted and reads from 5: offsets 3 and 4 of E2 are never delivered.
///
/// Each scenario has an ENABLED tripwire asserting today's behaviour and a `@Disabled` assertion of the invariant for lane B.
class ZeroOwnerEpochResumeSkipTest {
    private static final String STREAM = "orders";
    private static final int PARTITION = 0;
    private static final NodeId SELF = NodeId.randomNodeId();
    private static final Epoch E1 = Epoch.epoch(1L, 1L, 1L);
    private static final RewindEpoch REWIND = RewindEpoch.rewindEpoch(1L, 1L, 1L);
    private static final long CURSOR = 5L;
    private static final String ENABLE = " -- lane B: the fix makes the @Disabled sibling pass; enable it, delete this tripwire";

    private StreamPartitionManager owner;
    private StreamPartitionManager wakeChannel;
    private StreamConsumerRuntime consumer;
    private final List<String> delivered = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        wakeChannel = streamPartitionManager();
        wakeChannel.createStream(config()).onFailure(cause -> fail(cause.message()));
        owner = streamPartitionManager();
        owner.createStream(config()).onFailure(cause -> fail(cause.message()));
        owner.ownerLease(OwnerLease.TEST_VALID);

        var committed = StreamPartitionOwnershipValue.streamPartitionOwnershipValue(SELF, E1, 1L, HlcTimestamp.ZERO, List.of(SELF), 1L)
                                                     .withEpochStart(0L)
                                                     .restarted(3L, HlcTimestamp.ZERO);

        owner.ownershipRecords((_, _) -> Option.some(committed));
        for (var i = 0; i < 8; i++) {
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
    void control_cursorUnderE1_isToldWhereE2Began_andReadsFromThere() {
        consume(fenced(Option.some(ConsumerCursorStore.Cursor.cursor(CURSOR, REWIND, E1))), true);

        assertThat(delivered.subList(0, 5)).as("control: a cursor that names its lineage re-reads E2's records from the start of E2")
                                           .containsExactly("3:r-3", "4:r-4", "5:r-5", "6:r-6", "7:r-7");
    }

    // ---- T2: the rewind cursor (offset, rewind epoch, owner epoch ZERO) -- A-06 steps 3-5 at the runtime level

    @Test
    void tripwire_zeroOwnerEpochCursor_skipsTheOffsetsE2Assigned() {
        consume(fenced(Option.some(ConsumerCursorStore.Cursor.cursor(CURSOR, REWIND, Epoch.ZERO))), false);

        assertThat(delivered.getFirst()).as("A-06 today: the ZERO cursor is admitted and reads from its offset, offsets 3 and 4 are skipped" + ENABLE)
                                        .isEqualTo("5:r-5");
    }

    @Disabled("lane B: a ZERO owner epoch must never be a consumer's read epoch (A-06, owner ruling Q2 (a)); enable with the fix")
    @Test
    void zeroOwnerEpochCursor_doesNotSkipTheOffsetsE2Assigned() {
        consume(fenced(Option.some(ConsumerCursorStore.Cursor.cursor(CURSOR, REWIND, Epoch.ZERO))), true);

        assertThat(delivered).as("no skip: offsets 3 and 4, assigned by E2 below the cursor, are delivered")
                             .contains("3:r-3", "4:r-4");
    }

    // ---- T3: the unfenced resume (Cursor::unrewound, owner epoch ZERO by construction, CRS:772-774)

    @Test
    void tripwire_unfencedResume_skipsTheOffsetsE2Assigned() {
        consume(unfenced(CURSOR), false);

        assertThat(delivered.getFirst()).as("A-06 today: an unfenced consumer always resumes with a ZERO owner epoch and skips offsets 3 and 4" + ENABLE)
                                        .isEqualTo("5:r-5");
    }

    @Disabled("lane B: a ZERO owner epoch must never be a consumer's read epoch (A-06, owner ruling Q2 (a)); enable with the fix")
    @Test
    void unfencedResume_doesNotSkipTheOffsetsE2Assigned() {
        consume(unfenced(CURSOR), true);

        assertThat(delivered).as("no skip: offsets 3 and 4, assigned by E2 below the cursor, are delivered")
                             .contains("3:r-3", "4:r-4");
    }

    private void consume(Consumption consumption, boolean expectFromE2Start) {
        consumer = StreamConsumerRuntime.streamConsumerRuntime(wakeChannel,
                                                               DeadLetterHandler.deadLetterHandler(),
                                                               consumption.store(),
                                                               ownerReader());
        var callback = (StreamConsumerRuntime.ConsumerCallback) (offset, payload, ts) -> {
            delivered.add(offset + ":" + new String(payload, UTF_8));

            return Promise.unitPromise();
        };
        var config = ConsumerConfig.consumerConfig("group-1");
        var result = consumption.fence()
                                .fold(() -> consumer.subscribe(STREAM, PARTITION, config, callback),
                                      fence -> consumer.subscribe(STREAM, PARTITION, config, callback, StreamConsumerRuntime.IdlePolicy.REAP_WHEN_IDLE, fence));

        result.onFailure(cause -> fail(cause.message()));
        keepWaking(size -> size >= (expectFromE2Start ? 5 : 3));
    }

    record Consumption(ConsumerCursorStore store, Option<ConsumerFence> fence) {}

    private static Consumption fenced(Option<ConsumerCursorStore.Cursor> cursor) {
        return new Consumption(new FixedCursorStore(cursor, Option.none()), Option.some(FENCE));
    }

    private static Consumption unfenced(long offset) {
        return new Consumption(new FixedCursorStore(Option.none(), Option.some(offset)), Option.none());
    }

    private record FixedCursorStore(Option<ConsumerCursorStore.Cursor> cursor, Option<Long> offset) implements ConsumerCursorStore {
        @Override
        public Promise<CommitOutcome> commit(String group, String stream, int partition, long committedOffset) {
            return Promise.success(CommitOutcome.persisted());
        }

        @Override
        public Promise<Option<Long>> fetch(String group, String stream, int partition) {
            return Promise.success(offset);
        }

        @Override
        public Promise<Option<Cursor>> fetchCursor(String group, String stream, int partition, Epoch assignmentEpoch) {
            return Promise.success(cursor);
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
            return Epoch.epoch(1L, 1L, 9L);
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
