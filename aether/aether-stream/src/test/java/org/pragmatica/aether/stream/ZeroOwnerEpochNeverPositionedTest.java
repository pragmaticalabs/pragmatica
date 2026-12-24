// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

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
import org.pragmatica.lang.Unit;
import org.pragmatica.testing.PollUntil;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.aether.stream.StreamPartitionManager.streamPartitionManager;

/// F-A1 (v3950a2, round 2 of the s0 fix): a consumer never positioned from a cursor reads r-0..r-4 while the serving copy has NO
/// committed ownership record (served under ZERO, SPM admitted and answered ZERO). Then the record appears: E1 began at 0, the
/// restarted owner's epoch at 3. Invariant: a ZERO owner epoch never becomes the read epoch of ANY consumer, positioned from a
/// cursor or not, so the first read under the record is judged and E2's offsets 3 and 4, assigned below the cursor 5, are delivered
/// (again). Control: the same consumer positioned from a ZERO cursor at 0 re-reads them.
///
/// Also pins the other side of the same enforcer: a brand-new group at offset 0 with no ownership record reads (no refusal, no
/// rewind below 0), and what a fenced commit records is the stored epoch (ZERO stays ZERO), never the read-side sentinel.
class ZeroOwnerEpochNeverPositionedTest {
    private static final String STREAM = "orders";
    private static final int PARTITION = 0;
    private static final NodeId SELF = NodeId.randomNodeId();
    private static final Epoch E1 = Epoch.epoch(1L, 1L, 1L);
    private static final RewindEpoch REWIND = RewindEpoch.rewindEpoch(1L, 1L, 1L);
    private static final StreamPartitionOwnershipValue RECORD = StreamPartitionOwnershipValue.streamPartitionOwnershipValue(SELF,
                                                                                                                            E1,
                                                                                                                            1L,
                                                                                                                            HlcTimestamp.ZERO,
                                                                                                                            List.of(SELF),
                                                                                                                            1L)
                                                                                             .withEpochStart(0L)
                                                                                             .restarted(3L, HlcTimestamp.ZERO);

    private final AtomicReference<Option<StreamPartitionOwnershipValue>> record = new AtomicReference<>(Option.some(RECORD));
    private final List<String> delivered = new CopyOnWriteArrayList<>();
    private final List<Epoch> sentEpochs = new CopyOnWriteArrayList<>();
    private final AtomicLong tick = new AtomicLong();
    private final List<Epoch> committedOwnerEpochs = new CopyOnWriteArrayList<>();
    private final AtomicBoolean recordAppearsAfterAdmission = new AtomicBoolean();
    private final AtomicReference<Promise<Unit>> readGate = new AtomicReference<>(Promise.unitPromise());
    /// #4497 failure text only: how each consumer read went, and which one consumed the armed flag.
    private static final int NOT_CONSUMED = 0;
    private static final int CONSUMED_OUTSIDE_A_READ = -1;
    private final AtomicInteger readsSent = new AtomicInteger();
    private final Map<Integer, String> readEndings = new ConcurrentHashMap<>();
    private final ThreadLocal<Integer> servingRead = new ThreadLocal<>();
    private final AtomicInteger armedRead = new AtomicInteger(NOT_CONSUMED);
    private final AtomicReference<String> armedOutsideRead = new AtomicReference<>("");
    private int readsSentBeforeArming;
    private List<Epoch> phaseOneEpochs = List.of();
    private List<String> phaseOneDelivered = List.of();
    private StreamPartitionManager owner;
    private StreamPartitionManager wakeChannel;
    private StreamConsumerRuntime consumer;

    @BeforeEach
    void setUp() {
        wakeChannel = streamPartitionManager();
        wakeChannel.createStream(config()).onFailure(cause -> fail(cause.message()));
        owner = streamPartitionManager();
        owner.createStream(config()).onFailure(cause -> fail(cause.message()));
        owner.ownerLease(OwnerLease.TEST_VALID);
        owner.ownershipRecords((_, _) -> admissionSees());
        publish(0, 5);
        record.set(Option.none());
    }

    @AfterEach
    void tearDown() {
        Option.option(consumer).onPresent(StreamConsumerRuntime::close);
        owner.close();
        wakeChannel.close();
    }

    @Test
    void neverPositioned_readUnderNoRecord_thenLineageReplacedBelowCursor_deliversE2Offsets() {
        run(Option.none());

        assertThat(offsetThreeDeliveries())
            .as("E2's offset 3, assigned below the cursor 5, is delivered after the record appears; delivered=" + delivered)
            .isEqualTo(2L);
    }

    /// #4189: the record appears between the owner's admission and its read of the events, so r-5..r-7 are served and delivered
    /// under no record. At that point offset 3 has been delivered once; its redelivery comes only with the next read, which is
    /// held here. A wait that ends at r-7 ends in this state.
    @Test
    void neverPositioned_recordAppearsBetweenAdmissionAndRead_deliversR7BeforeTheRedeliveredOffset3() {
        runUntilPhaseOneDelivered(Option.none());
        readsSentBeforeArming = readsSent.get();
        recordAppearsAfterAdmission.set(true);
        keepWaking("race: r-7 delivered under the read admitted before the record appeared", () -> delivered.contains("7:r-7"));

        assertThat(offsetThreeDeliveries()).as("r-7 is delivered while offset 3 is still delivered once; delivered=" + delivered)
                                           .isEqualTo(1L);

        readGate.get().succeed(Unit.unit());
        keepWaking("released: E2's offset 3 redelivered", () -> offsetThreeDeliveries() == 2L);

        assertThat(delivered.lastIndexOf("3:r-3")).as("the redelivery follows r-7; delivered=" + delivered)
                                                  .isGreaterThan(delivered.indexOf("7:r-7"));
    }

    /// A brand-new group at offset 0 with no ownership record still reads: no refusal, no rewind below 0, each offset once.
    @Test
    void brandNewGroup_atZeroWithNoRecord_reads_everyOffsetOnce_andNeverPutsZeroOnTheWire() {
        run(Option.none());

        assertThat(phaseOneDelivered).as("phase 1: read from the start under no record, no refusal, no rewind")
                                     .containsExactly("0:r-0", "1:r-1", "2:r-2", "3:r-3", "4:r-4");
        assertThat(phaseOneEpochs).as("phase 1: a read never carries ZERO, the stored meaning of an unknown lineage")
                                  .isNotEmpty()
                                  .doesNotContain(Epoch.ZERO);
    }

    @Test
    void control_positionedFromZeroCursor_rereadsE2Offsets() {
        run(Option.some(ConsumerCursorStore.Cursor.cursor(0L, REWIND, Epoch.ZERO)));

        assertThat(offsetThreeDeliveries())
            .as("control: UNKNOWN_LINEAGE is judged and re-reads from the lowest start; delivered=" + delivered)
            .isEqualTo(2L);
    }

    /// The fenced commit arm records the STORED epoch: a consumer that read under no record has none to claim, so the checkpoint
    /// keeps ZERO (the one stored meaning of "lineage unknown"), never the read-side sentinel.
    @Test
    void fencedCommit_underNoRecord_recordsZero_neverTheSentinel() {
        runUntilPhaseOneDelivered(Option.none());
        consumer.close();

        assertThat(committedOwnerEpochs).as("the final commit of a fenced consumer reached the store").isNotEmpty();
        assertThat(committedOwnerEpochs).as("what a checkpoint records is the stored epoch").containsOnly(Epoch.ZERO);
    }

    /// Once the owner has answered, the checkpoint records the owner's epoch the group now reads under.
    @Test
    void fencedCommit_afterTheOwnerAnswered_recordsTheOwnersEpoch() {
        run(Option.none());
        consumer.close();

        assertThat(committedOwnerEpochs).as("the final commit of a fenced consumer reached the store").isNotEmpty();
        assertThat(committedOwnerEpochs.getLast()).as("adopted from the owner's answer").isEqualTo(RECORD.ownerEpoch());
    }

    /// The owner reads the record (admission) and then the events (`StreamPartitionManager#readServing`): a read admitted under no
    /// record can still serve offsets published after the record appeared. The consumer then delivers r-7 first, and the redelivery
    /// of E2's offset 3 comes on its next poll (at most MAX_POLL_MS later), so phase 2 waits for what the tests assert: r-7 AND the
    /// redelivered offset 3 (#4189).
    private void run(Option<ConsumerCursorStore.Cursor> cursor) {
        runUntilPhaseOneDelivered(cursor);
        record.set(Option.some(RECORD));
        publish(5, 8);
        keepWaking("phase 2: r-7 and the redelivered offset 3 delivered after the record appeared",
                   () -> delivered.contains("7:r-7") && offsetThreeDeliveries() == 2L);
    }

    private long offsetThreeDeliveries() {
        return delivered.stream()
                        .filter("3:r-3"::equals)
                        .count();
    }

    /// What the owner's admission reads. Armed, it answers "no record" once and then, before the events are read, makes the record
    /// appear and publishes r-5..r-7: the one interleaving of the production read where r-7 is served before the lineage check.
    /// Later reads are held at the reader until released, so the state right after r-7 stays observable.
    private Option<StreamPartitionOwnershipValue> admissionSees() {
        var seen = record.get();

        if (recordAppearsAfterAdmission.compareAndSet(true, false)) {
            noteArmedConsumer();
            readGate.set(Promise.promise());
            record.set(Option.some(RECORD));
            publish(5, 8);
        }

        return seen;
    }

    private void noteArmedConsumer() {
        var read = servingRead.get();

        if (read == null) {
            armedRead.set(CONSUMED_OUTSIDE_A_READ);
            armedOutsideRead.set(Thread.currentThread().getName() + " " + List.of(Thread.currentThread().getStackTrace()));
        } else {
            armedRead.set(read);
        }
    }

    private void runUntilPhaseOneDelivered(Option<ConsumerCursorStore.Cursor> cursor) {
        consumer = StreamConsumerRuntime.streamConsumerRuntime(wakeChannel,
                                                               DeadLetterHandler.deadLetterHandler(),
                                                               new RecordingCursorStore(cursor, committedOwnerEpochs),
                                                               ownerReader());
        consumer.subscribe(STREAM,
                           PARTITION,
                           ConsumerConfig.consumerConfig("group-1"),
                           (offset, payload, ts) -> {
                               delivered.add(offset + ":" + new String(payload, UTF_8));
                               return Promise.unitPromise();
                           },
                           StreamConsumerRuntime.IdlePolicy.REAP_WHEN_IDLE,
                           FENCE)
                .onFailure(cause -> fail(cause.message()));
        keepWaking("phase 1: r-4 delivered with no committed record", () -> delivered.contains("4:r-4"));
        phaseOneEpochs = List.copyOf(sentEpochs);
        phaseOneDelivered = List.copyOf(delivered);
    }

    private void publish(int from, int to) {
        for (var i = from; i < to; i++) {
            owner.publishLocal(STREAM, PARTITION, ("r-" + i).getBytes(UTF_8), 1000L + i).onFailure(cause -> fail(cause.message()));
        }
    }

    private void keepWaking(String what, BooleanSupplier done) {
        PollUntil.pollUntil(() -> {
            wakeChannel.publishLocal(STREAM, PARTITION, ("wake-" + tick.incrementAndGet()).getBytes(UTF_8), tick.get());
            return done.getAsBoolean();
        }, Boolean::booleanValue, Duration.ofSeconds(10)).assertMet(what + " delivered=" + delivered + readReport());
    }

    /// Whether the armed flag was consumed, how many reads the consumer sent, how the armed read ended, and how the reads from
    /// the last one before arming onwards ended. A read with no ending is still waiting at the gate.
    private String readReport() {
        var armed = armedRead.get();
        var sent = readsSent.get();
        var flag = switch (armed) {
            case NOT_CONSUMED -> recordAppearsAfterAdmission.get() ? "NOT consumed" : "never armed";
            case CONSUMED_OUTSIDE_A_READ -> "consumed OUTSIDE a consumer read, by " + armedOutsideRead.get();
            default -> "consumed by read #" + armed + ", which ended: " + endingOf(armed);
        };
        var reads = IntStream.rangeClosed(Math.max(1, readsSentBeforeArming), Math.min(sent, readsSentBeforeArming + 8))
                             .mapToObj(number -> "#" + number + " " + endingOf(number))
                             .collect(Collectors.joining("; "));

        return " | armed flag " + flag + " | reads sent=" + sent + ", before arming=" + readsSentBeforeArming + " | reads: " + reads
               + " | consumer=" + consumer.subscriptions();
    }

    private String endingOf(int number) {
        return readEndings.getOrDefault(number, "still pending at the gate");
    }

    /// The owner's answer to read `number`, recorded where it is produced: no promise continuation is added to the read.
    private Promise<StreamPartitionManager.EpochRead> serveRecorded(int number,
                                                                    String stream,
                                                                    int partition,
                                                                    long from,
                                                                    int max,
                                                                    Epoch consumerEpoch) {
        var request = "from " + from + " under " + consumerEpoch + ": ";

        servingRead.set(number);
        readEndings.put(number, request + "still pending inside the owner");
        try {
            var answer = owner.readServing(stream, partition, from, max, consumerEpoch);
            readEndings.put(number,
                            request + answer.fold(cause -> "failed with " + cause.getClass().getSimpleName() + " " + cause.message(),
                                                  read -> "served offsets "
                                                          + read.events().stream().map(OffHeapRingBuffer.RawEvent::offset).toList()
                                                          + " under " + read.ownerEpoch()));

            return answer.async();
        } catch (Throwable thrown) {
            readEndings.put(number, request + "threw " + thrown);

            throw thrown;
        } finally {
            servingRead.remove();
        }
    }

    private record RecordingCursorStore(Option<ConsumerCursorStore.Cursor> cursor, List<Epoch> committedOwnerEpochs) implements ConsumerCursorStore {
        @Override
        public Promise<CommitOutcome> commit(String group, String stream, int partition, long committedOffset) {
            return Promise.success(CommitOutcome.persisted());
        }

        @Override
        public Promise<CommitOutcome> commit(String group,
                                             String stream,
                                             int partition,
                                             long committedOffset,
                                             Epoch assignmentEpoch,
                                             RewindEpoch rewindEpoch,
                                             Epoch ownerEpoch) {
            committedOwnerEpochs.add(ownerEpoch);

            return Promise.success(CommitOutcome.persisted());
        }

        @Override
        public Promise<Option<Long>> fetch(String group, String stream, int partition) {
            return Promise.success(Option.none());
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
                sentEpochs.add(consumerEpoch);
                var number = readsSent.incrementAndGet();
                return readGate.get()
                               .flatMap(() -> serveRecorded(number, stream, partition, from, max, consumerEpoch));
            }
        };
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
