// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.stream.segment;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;

import org.pragmatica.aether.stream.OffHeapRingBuffer.RawEvent;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.storage.MemoryTier;
import org.pragmatica.storage.StorageInstance;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.aether.stream.segment.SealedSegment.sealedSegment;
import static org.pragmatica.aether.stream.segment.StorageSegmentSink.storageSegmentSink;
import static org.pragmatica.aether.stream.segment.TieredStreamReader.tieredStreamReader;

/// #4107 round 2 (v4133a): the tier read decides again from a fresh snapshot when the segment read comes back empty, and that
/// re-decide must run a bounded number of times for EVERY input. Two inputs used to make it unbounded: `maxEvents <= 0`
/// (every pass reads zero events) and a writer that keeps removing and re-putting the cursor's segment (every pass finds it
/// gone). The bound is one re-decide, and a re-decided read that is still empty answers `[]`, which the caller treats as
/// "nothing sealed here" and settles from the ring: never `CursorExpired` for an offset the snapshot held.
class TieredReaderRedecideBoundTest {
    private static final String STREAM = "redecide-bound";
    private static final int PARTITION = 0;
    private static final long ONE_GB = 1024 * 1024 * 1024L;
    private static final int RUNAWAY_PASSES = 50;
    private static final int REDECIDE_BOUND = 2;

    /// An index that models a retention/writer pair flapping on the cursor's segment: every snapshot first re-puts the segment
    /// (so the snapshot holds the offset) and then retention removes it again before the segment read starts. Flapping stops
    /// after [#RUNAWAY_PASSES] snapshots so a reader that never stops fails the pass count instead of hanging.
    private static final class FlappingIndex extends SegmentIndex {
        private final AtomicInteger snapshots = new AtomicInteger();
        private List<SegmentRef> flapped = List.of();

        void flapSegmentsOf(String streamName, int partition) {
            flapped = listSegments(streamName, partition);
        }

        int snapshots() {
            return snapshots.get();
        }

        @Override
        public ReadSnapshot readSnapshot(String streamName, int partition, long fromOffset) {
            var flapping = snapshots.incrementAndGet() <= RUNAWAY_PASSES;

            if (flapping) {
                flapped.forEach(ref -> putBack(streamName, partition, ref));
            }

            var snapshot = super.readSnapshot(streamName, partition, fromOffset);

            if (flapping) {
                flapped.forEach(ref -> removeSegment(streamName, partition, ref.startOffset()));
            }

            return snapshot;
        }

        private void putBack(String streamName, int partition, SegmentRef ref) {
            addSegment(streamName,
                       partition,
                       ref.startOffset(),
                       ref.endOffset(),
                       ref.maxTimestamp(),
                       ref.compressionOrdinal(),
                       ref.encrypted(),
                       ref.originalSize(),
                       ref.identity());
        }
    }

    private FlappingIndex index;
    private StorageSegmentSink sink;
    private TieredStreamReader reader;

    @BeforeEach
    void setUp() {
        var storage = StorageInstance.storageInstance("test", List.of(MemoryTier.memoryTier(ONE_GB)));

        index = new FlappingIndex();
        sink = storageSegmentSink(storage, index);
        reader = tieredStreamReader(index, storage);
        seal(0, 9);
    }

    @Test
    void read_zeroMaxEvents_atSegmentStart_answersEmpty() {
        assertSettledEmpty(read(0, 0));
    }

    @Test
    void read_zeroMaxEvents_insideSegment_answersEmpty() {
        assertSettledEmpty(read(5, 0));
    }

    @Test
    void read_negativeMaxEvents_answersEmpty() {
        assertSettledEmpty(read(0, -1));
    }

    @Test
    void read_segmentKeepsFlapping_redecidesAtMostOnce() {
        index.flapSegmentsOf(STREAM, PARTITION);

        var outcome = read(2, 5);

        assertThat(index.snapshots()).as("snapshots taken by one read").isLessThanOrEqualTo(REDECIDE_BOUND);
        assertSettledEmpty(outcome);
    }

    private static void assertSettledEmpty(Result<List<RawEvent>> outcome) {
        outcome.onFailure(cause -> fail("expected an empty answer, got " + cause.message()))
               .onSuccess(events -> assertThat(events).isEmpty());
    }

    private Result<List<RawEvent>> read(long fromOffset, int maxEvents) {
        return assertTimeoutPreemptively(Duration.ofSeconds(20),
                                         () -> reader.read(STREAM, PARTITION, fromOffset, maxEvents)
                                                     .await(TimeSpan.timeSpan(10).seconds()));
    }

    private void seal(long startOffset, long endOffset) {
        var events = LongStream.rangeClosed(startOffset, endOffset)
                               .mapToObj(offset -> RawEvent.rawEvent(offset, ("evt-" + offset).getBytes(), 100L + offset))
                               .toList();
        var count = (int) (endOffset - startOffset + 1);

        sink.seal(sealedSegment(STREAM, PARTITION, startOffset, endOffset, count, 100L, 1000L, serialize(events))).await();
    }

    private static byte[] serialize(List<RawEvent> events) {
        var totalSize = events.stream().mapToInt(e -> Long.BYTES + Long.BYTES + Integer.BYTES + e.data().length).sum();
        var buffer = ByteBuffer.allocate(totalSize).order(ByteOrder.BIG_ENDIAN);

        for (var event : events) {
            buffer.putLong(event.offset());
            buffer.putLong(event.timestamp());
            buffer.putInt(event.data().length);
            buffer.put(event.data());
        }

        return buffer.array();
    }
}
