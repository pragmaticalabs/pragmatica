// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.stream.LongStream;

import org.pragmatica.aether.slice.ConsumerConfig;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionOwnershipValue;
import org.pragmatica.aether.stream.segment.ConsumerCursorStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.stream.StreamPartitionManager.streamPartitionManager;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// r2a 3b (s0 cursor-zero-epoch, round 2): a NEW group with no cursor whose start is the ring tail. Offsets 0..19 were reclaimed
/// (the ring holds 20..29), so its first read from 0 is answered `CursorExpired(20)` and the group starts at 20. Its stored
/// epoch is still ZERO, so its next read carries [EpochValidation#UNKNOWN_LINEAGE], whose bound is the LOWEST kept start (0):
/// judged, 20 is above it. That bound exists to re-read what the group may have processed under an unknown lineage; this group
/// has processed nothing, so the divergence must not move it below the position it started at.
class NewGroupAtTailUnknownLineageTest {
    private static final String STREAM = "orders";
    private static final int PARTITION = 0;
    private static final String GROUP = "group-tail";
    private static final NodeId SELF = NodeId.randomNodeId();
    private static final Epoch E1 = Epoch.epoch(1L, 1L, 1L);
    private static final long RING_TAIL = 20L;

    private final List<Long> delivered = new CopyOnWriteArrayList<>();
    private final List<Long> readOffsets = new CopyOnWriteArrayList<>();
    private final List<Epoch> sentEpochs = new CopyOnWriteArrayList<>();
    private final List<OperatorWarning> warnings = new CopyOnWriteArrayList<>();
    private StreamPartitionManager manager;
    private StreamConsumerRuntime consumer;

    @BeforeEach
    void setUp() {
        manager = streamPartitionManager();
        manager.createStream(config()).onFailure(cause -> fail(cause.message()));
        manager.ownerLease(OwnerLease.TEST_VALID);
        var committed = StreamPartitionOwnershipValue.streamPartitionOwnershipValue(SELF,
                                                                                    E1,
                                                                                    1L,
                                                                                    HlcTimestamp.ZERO,
                                                                                    List.of(SELF),
                                                                                    1L)
                                                     .withEpochStart(0L);

        manager.ownershipRecords((_, _) -> Option.some(committed));
        for (var i = 0; i < 30; i++) {
            manager.publishLocal(STREAM,
                                 PARTITION,
                                 new byte[]{(byte) i},
                                 1_000L + i)
                   .onFailure(cause -> fail(cause.message()));
        }

        assertThat(manager.partitionBuffer(STREAM, PARTITION).map(OffHeapRingBuffer::tailOffset).or(-1L)).as("control: ring tail")
                  .isEqualTo(RING_TAIL);
    }

    @AfterEach
    void tearDown() {
        Option.option(consumer).onPresent(StreamConsumerRuntime::close);
        manager.close();
    }

    @Test
    void newGroupAtTheTail_readsUnderUnknownLineage_andIsNeverRewoundBelowItsStart() {
        consume();
        awaitUntil(() -> delivered.contains(29L), "delivered the whole ring");
        manager.publishLocal(STREAM, PARTITION, new byte[]{30}, 2_000L).onFailure(cause -> fail(cause.message()));
        awaitUntil(() -> delivered.contains(30L), "delivered an offset published after the first reads");
        var firstAtTail = readOffsets.indexOf(RING_TAIL);

        assertThat(firstAtTail).as("the group reached its start, the ring tail; reads=" + readOffsets)
                  .isGreaterThanOrEqualTo(0);
        var readsSnapshot = List.copyOf(readOffsets);
        assertThat(readsSnapshot.subList(firstAtTail, readsSnapshot.size())).as("no read below the start the group began at; reads=" + readOffsets)
                  .allMatch(offset -> offset >= RING_TAIL);
        assertThat(delivered).as("from its start, each offset once, in order")
                  .containsExactlyElementsOf(LongStream.rangeClosed(RING_TAIL, 30L).boxed().toList());
        assertThat(sentEpochs).as("a consumer read never carries ZERO").isNotEmpty().doesNotContain(Epoch.ZERO);
        assertThat(warnings.stream()
                           .filter(warning -> warning.code() == OperatorWarningCode.STREAM_CONSUMER_CURSOR_EXPIRED)
                           .count()).as("the reclaimed range is reported once, not again by a rewind below the start")
                  .isEqualTo(1L);
    }

    private void consume() {
        var router = StreamReadRouter.localOnly(manager);

        consumer = StreamConsumerRuntime.streamConsumerRuntime(manager,
                                                               DeadLetterHandler.deadLetterHandler(),
                                                               new EmptyCursorStore(),
                                                               StreamConsumerRuntime.validatingReader((_, _, _, _) -> Promise.success(List.of()),
                                                                                                      (stream, partition, from, max, epoch) -> recorded(router,
                                                                                                                                                        stream,
                                                                                                                                                        partition,
                                                                                                                                                        from,
                                                                                                                                                        max,
                                                                                                                                                        epoch)));
        consumer.operatorWarnings(OperatorWarningSink.handingOffTo(warnings::add));
        consumer.subscribe(STREAM,
                           PARTITION,
                           ConsumerConfig.consumerConfig(GROUP),
                           (offset, _, _) -> {
                               delivered.add(offset);

                               return Promise.unitPromise();
                           });
    }

    private Promise<StreamPartitionManager.EpochRead> recorded(StreamReadRouter router,
                                                               String stream,
                                                               int partition,
                                                               long from,
                                                               int max,
                                                               Epoch epoch) {
        readOffsets.add(from);
        sentEpochs.add(epoch);

        return router.readValidated(stream, partition, from, max, epoch);
    }

    private void awaitUntil(BooleanSupplier done, String what) {
        var deadline = System.currentTimeMillis() + 10_000L;

        while (!done.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.onSpinWait();
        }

        assertThat(done.getAsBoolean()).as("%s within 10 s (delivered %s, reads %s)",
                                           what,
                                           delivered,
                                           readOffsets)
                  .isTrue();
    }

    private static StreamConfig config() {
        return HotWindowFixture.declaredHot(StreamConfig.streamConfig(STREAM,
                                                                      1,
                                                                      RetentionPolicy.retentionPolicy(10,
                                                                                                      1_048_576L,
                                                                                                      600_000L),
                                                                      "earliest",
                                                                      256 * 1024L),
                                            10,
                                            1_048_576L);
    }

    /// A store with no cursor for the group: a brand-new group.
    private static final class EmptyCursorStore implements ConsumerCursorStore {
        @Override
        public Promise<CommitOutcome> commit(String group, String stream, int partition, long committedOffset) {
            return Promise.success(CommitOutcome.persisted());
        }

        @Override
        public Promise<Option<Long>> fetch(String group, String stream, int partition) {
            return Promise.success(Option.none());
        }

        @Override
        public Promise<Option<Cursor>> fetchCursor(String group, String stream, int partition, Epoch assignmentEpoch) {
            return Promise.success(Option.none());
        }
    }
}
