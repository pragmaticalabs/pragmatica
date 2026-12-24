// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.stream.LongStream;

import org.pragmatica.aether.slice.ConsumerConfig;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.stream.forward.ReadRefusal;
import org.pragmatica.aether.stream.segment.ConsumerCursorStore;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.testing.PollUntil;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.pragmatica.aether.stream.StreamPartitionManager.streamPartitionManager;
import static org.assertj.core.api.Assertions.assertThat;


/// r2b (s0 cursor-zero-epoch, round 3): a consumer's position and the lineage it belongs to are produced together by the
/// owner answer that moved the position. A rewind goes back to the lowest start of an epoch strictly after the position's
/// lineage, and a position with no recorded lineage reads as [EpochValidation#UNKNOWN_LINEAGE], which may go back to the
/// lowest kept start: re-read, never skip. The owner is scripted, as in [ConsumerEpochRewindTest].
///
/// The three orders here are the ones the retired start floor got wrong: it was never lowered once the lineage became
/// known, and it clamped a re-read of an expiry that carried no lineage.
class ResetForwardLineageTest {
    private static final String STREAM = "orders";
    private static final Epoch E1 = Epoch.epoch(1L, 1L, 1L);
    private static final Epoch E2 = Epoch.epoch(1L, 1L, 2L);
    private static final long NO_LOSS = StreamError.EpochDiverged.NO_PROVEN_LOSS;

    /// What a script answers for one read: its offset and the epoch the consumer sent.
    @FunctionalInterface
    private interface Script {
        Promise<StreamPartitionManager.EpochRead> answer(long from, Epoch sent);
    }

    private final List<Long> delivered = new CopyOnWriteArrayList<>();
    private final List<String> reads = new CopyOnWriteArrayList<>();
    private final AtomicLong tick = new AtomicLong();
    private StreamPartitionManager manager;
    private StreamConsumerRuntime runtime;

    @BeforeEach
    void setUp() {
        manager = streamPartitionManager();
        manager.createStream(StreamConfig.streamConfig(STREAM,
                                                       1,
                                                       RetentionPolicy.retentionPolicy(10_000, 1024 * 1024, 60_000),
                                                       "earliest"));
    }

    @AfterEach
    void tearDown() {
        Option.option(runtime).onPresent(StreamConsumerRuntime::close);
        manager.close();
    }

    /// s0g's StartFloorLifetimeProbeTest order: reset 0 -> 7, read 7..9 under E1 (the lineage is now KNOWN), then a failover
    /// begins E2 at 5. E2's new records at 5 and 6 were never delivered: the re-read must start at 5, not at the reset point.
    @Test
    void laterFailoverBelowTheResetPoint_afterTheLineageIsKnown_reReadsTheNewRecords() {
        var servedSeven = new AtomicBoolean();

        consume((from, sent) -> {
            if (from == 0L) {
                return new StreamError.CursorExpired(0L, 7L).promise();
            }

            if (from == 7L && servedSeven.compareAndSet(false, true)) {
                return read(events(7, 9), E1);
            }

            if (from == 10L && sent.equals(E1)) {
                return new StreamError.EpochDiverged(E2, 5L, NO_LOSS).promise();
            }

            return from == 5L && sent.equals(E2)
                   ? read(events(5, 6), E2)
                   : read(List.of(), sent);
        });
        keepWaking(() -> delivered.containsAll(List.of(5L, 6L)));
        assertThat(delivered).as("premise: 7..9 delivered under E1 (reads %s)", reads).contains(7L, 8L, 9L);
        assertThat(delivered).as("E2's new records at 5 and 6 are re-read, not skipped (reads %s)",
                                 reads)
                  .contains(5L, 6L);
    }

    /// An expiry answered with NO ownership record carries no lineage (ZERO): the group's position belongs to an unknown
    /// lineage. The owner, now holding a record, judges it as UNKNOWN_LINEAGE and names the lowest kept start (3), below the
    /// reset point (7): the group re-reads from 3 (re-read, never skip).
    @Test
    void expiryWithNoOwnershipRecord_leavesTheLineageUnknown_andMayReReadFromTheLowestKeptStart() {
        consume(this::unknownLineageScript);
        keepWaking(() -> delivered.contains(3L));
        assertThat(delivered).as("re-read from the lowest kept start (reads %s)", reads).contains(3L, 4L);
    }

    /// An expiry refusal whose epoch slots are both ZERO (what a node that predates the carried epoch sends) decodes to an expiry
    /// with no lineage, and nothing else is claimed: pre-GA there is no mixed-version support for this wire change, so no test
    /// here says what a consumer does against such an owner.
    @Test
    void oldFormatForwardedExpiry_decodesAsAnExpiryWithNoLineage() {
        var oldFormat = new ReadRefusal(ReadRefusal.Kind.CURSOR_EXPIRED,
                                        "",
                                        0,
                                        0L,
                                        7L,
                                        false,
                                        "",
                                        "",
                                        "",
                                        Epoch.ZERO,
                                        Epoch.ZERO);

        assertThat(oldFormat.toCause("")).isInstanceOfSatisfying(StreamError.CursorExpired.class,
                                                                 expired -> {
                                                                     assertThat(expired.requestedOffset()).isEqualTo(0L);
                                                                     assertThat(expired.tailOffset()).isEqualTo(7L);
                                                                     assertThat(expired.ownerEpoch()).isEqualTo(Epoch.ZERO);
                                                                 });
    }

    private Promise<StreamPartitionManager.EpochRead> unknownLineageScript(long from, Epoch sent) {
        if (from == 0L) {
            return new StreamError.CursorExpired(0L, 7L).promise();
        }

        if (from == 7L && sent.equals(EpochValidation.UNKNOWN_LINEAGE)) {
            return new StreamError.EpochDiverged(E1, 3L, NO_LOSS).promise();
        }

        return from == 3L && sent.equals(E1)
               ? read(events(3, 4), E1)
               : read(List.of(), sent);
    }

    private static Promise<StreamPartitionManager.EpochRead> read(List<OffHeapRingBuffer.RawEvent> events,
                                                                  Epoch epoch) {
        return Promise.success(new StreamPartitionManager.EpochRead(events, epoch));
    }

    private void consume(Script script) {
        var reader = new StreamConsumerRuntime.PartitionReader() {
            @Override
            public Promise<List<OffHeapRingBuffer.RawEvent>> read(String stream, int partition, long from, int max) {
                throw new AssertionError("a consumer reads through readFrom");
            }

            @Override
            public Promise<StreamPartitionManager.EpochRead> readFrom(String stream,
                                                                      int partition,
                                                                      long from,
                                                                      int max,
                                                                      Epoch consumerEpoch) {
                reads.add("from=" + from + ",epoch=" + consumerEpoch.localCounter());

                return script.answer(from, consumerEpoch);
            }
        };

        runtime = StreamConsumerRuntime.streamConsumerRuntime(manager,
                                                              DeadLetterHandler.deadLetterHandler(),
                                                              emptyStore(),
                                                              reader);
        runtime.subscribe(STREAM,
                          0,
                          ConsumerConfig.consumerConfig("g-lineage"),
                          (offset, _, _) -> {
                              delivered.add(offset);

                              return Promise.unitPromise();
                          });
    }

    private void keepWaking(BooleanSupplier done) {
        PollUntil.pollUntil(() -> {
                                manager.publishLocal(STREAM,
                                                     0,
                                                     ("wake-" + tick.incrementAndGet()).getBytes(UTF_8),
                                                     tick.get());

                                return done.getAsBoolean();
                            },
                            Boolean::booleanValue,
                            Duration.ofSeconds(10))
                 .assertMet("the scenario completed; delivered=" + delivered + " reads=" + reads);
    }

    private static ConsumerCursorStore emptyStore() {
        return new ConsumerCursorStore() {
            @Override
            public Promise<CommitOutcome> commit(String group, String stream, int partition, long offset) {
                return Promise.success(CommitOutcome.persisted());
            }

            @Override
            public Promise<Option<Long>> fetch(String group, String stream, int partition) {
                return Promise.success(Option.none());
            }
        };
    }

    private static List<OffHeapRingBuffer.RawEvent> events(long from, long to) {
        return LongStream.rangeClosed(from, to)
                         .mapToObj(offset -> new OffHeapRingBuffer.RawEvent(offset,
                                                                            ("e" + offset).getBytes(UTF_8),
                                                                            offset))
                         .toList();
    }
}
