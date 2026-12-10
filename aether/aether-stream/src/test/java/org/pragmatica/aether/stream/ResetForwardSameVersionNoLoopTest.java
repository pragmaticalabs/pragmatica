// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.LongStream;

import org.pragmatica.aether.slice.ConsumerConfig;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherValue.EpochStart;
import org.pragmatica.aether.stream.segment.ConsumerCursorStore;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.testing.PollUntil;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.stream.StreamPartitionManager.streamPartitionManager;

/// r2c (s0 cursor-zero-epoch, round 4), the enumeration's pin: no SAME-version owner can loop a new consumer between an
/// expiry and a divergence. The loop of the mixed-version probe (v3950c F-C2) needs an owner that judges a consumer read
/// against epoch starts AND answers its expiry with ZERO; this version's owner answers an expiry under the epoch `admit` produced,
/// and `admit` produces ZERO only when there is no committed record, i.e. no starts to judge against. A scripted owner
/// (the real [EpochValidation#admit], the same no-record rule as `StreamPartitionManager#admitted`, ring tail 7, kept start
/// E1@3 when a record exists) is asked three ways; the consumer reaches 7..9 each time, and the reads show why:
///
/// - a record, from the first read: the expiry carries E1, the next read goes at 7 under E1 and is served;
/// - no record at all: the expiry carries ZERO, nothing is judged, so no divergence can answer it and the read at 7 is served;
/// - a record that appears after the first expiry: the read at 7 (UNKNOWN_LINEAGE) is judged and diverges to 3 under E1, the
///   read at 3 expires under E1, the read at 7 under E1 is served. One rewind, then a lineage; never a second pass.
///
/// The old-format owner (no epoch on an expiry) is not exercised: the project has no mixed-version support before GA.
class ResetForwardSameVersionNoLoopTest {
    private static final String STREAM = "orders";
    private static final Epoch E1 = Epoch.epoch(1L, 1L, 1L);
    private static final List<EpochStart> STARTS = List.of(EpochStart.epochStart(E1, 3L, Option.none()));
    private static final long RING_TAIL = 7L;
    private static final Epoch UNKNOWN = EpochValidation.UNKNOWN_LINEAGE;

    private final List<Long> delivered = new CopyOnWriteArrayList<>();
    private final List<Map.Entry<Long, Epoch>> reads = new CopyOnWriteArrayList<>();
    private final AtomicReference<Option<List<EpochStart>>> record = new AtomicReference<>(Option.none());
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

    @Test
    void aRecordFromTheFirstRead_theExpiryCarriesTheEpoch_andTheConsumerReachesTheTailInTwoReads() {
        record.set(Option.some(STARTS));
        consume(false);
        keepWaking(() -> delivered.containsAll(List.of(7L, 8L, 9L)));

        assertThat(firstReads(2)).containsExactly(Map.entry(0L, UNKNOWN), Map.entry(RING_TAIL, E1));
    }

    @Test
    void noRecordAtAll_theExpiryCarriesNoLineage_nothingIsJudged_andTheConsumerReachesTheTail() {
        consume(false);
        keepWaking(() -> delivered.containsAll(List.of(7L, 8L, 9L)));

        assertThat(firstReads(2)).containsExactly(Map.entry(0L, UNKNOWN), Map.entry(RING_TAIL, UNKNOWN));
        assertThat(reads).as("no read was ever sent below the tail again: nothing diverged").allMatch(read -> read.getKey() == 0L || read.getKey() >= RING_TAIL);
    }

    @Test
    void aRecordThatAppearsAfterTheFirstExpiry_costsOneRewind_thenTheConsumerHoldsALineage() {
        consume(true);
        keepWaking(() -> delivered.containsAll(List.of(7L, 8L, 9L)));

        assertThat(firstReads(4)).containsExactly(Map.entry(0L, UNKNOWN),
                                                  Map.entry(RING_TAIL, UNKNOWN),
                                                  Map.entry(3L, E1),
                                                  Map.entry(RING_TAIL, E1));
        assertThat(reads.stream().filter(read -> read.getKey() == 3L)).as("the rewind happened once, not on every pass").hasSize(1);
    }

    private List<Map.Entry<Long, Epoch>> firstReads(int count) {
        return List.copyOf(reads.subList(0, count));
    }

    /// The scripted owner: admission is the real [EpochValidation#admit] against the record, or ZERO with no record (as
    /// `StreamPartitionManager#admitted` does); a read below the ring tail expires at it, under the epoch admission produced.
    private Promise<StreamPartitionManager.EpochRead> owner(long from, Epoch sent) {
        return admitted(from, sent).fold(cause -> cause.<StreamPartitionManager.EpochRead> promise(),
                                         epoch -> served(from, epoch));
    }

    private Result<Epoch> admitted(long from, Epoch sent) {
        return record.get()
                     .fold(() -> Result.success(Epoch.ZERO),
                           starts -> EpochValidation.admit(STREAM, 0, E1, starts, sent, from));
    }

    private static Promise<StreamPartitionManager.EpochRead> served(long from, Epoch admitted) {
        if (from < RING_TAIL) {
            return new StreamError.CursorExpired(from, RING_TAIL).withOwnerEpoch(admitted).promise();
        }

        return Promise.success(new StreamPartitionManager.EpochRead(from <= 9L
                                                                    ? events(from, 9L)
                                                                    : List.of(),
                                                                    admitted));
    }

    private void consume(boolean recordAppearsAfterTheFirstRead) {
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
                var first = reads.isEmpty();

                if (reads.size() < 40) {
                    reads.add(Map.entry(from, consumerEpoch));
                }

                var answer = owner(from, consumerEpoch);

                if (first && recordAppearsAfterTheFirstRead) {
                    record.set(Option.some(STARTS));
                }

                return answer;
            }
        };

        runtime = StreamConsumerRuntime.streamConsumerRuntime(manager,
                                                              DeadLetterHandler.deadLetterHandler(),
                                                              emptyStore(),
                                                              reader);
        runtime.subscribe(STREAM,
                          0,
                          ConsumerConfig.consumerConfig("g-same-version"),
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
                 .assertMet("the consumer reached the tail; delivered=" + delivered + " reads=" + reads);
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
