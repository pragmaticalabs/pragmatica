// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.stream.segment;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.LongStream;

import org.pragmatica.aether.stream.OffHeapRingBuffer.RawEvent;
import org.pragmatica.aether.stream.StreamError;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.storage.MemoryTier;
import org.pragmatica.storage.StorageInstance;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.stream.segment.SealedSegment.sealedSegment;
import static org.pragmatica.aether.stream.segment.StorageSegmentSink.storageSegmentSink;
import static org.pragmatica.aether.stream.segment.TieredStreamReader.tieredStreamReader;

/// #4107: a tier read at the first offset of a hole (sealed 0..4 and 10..19, 5..9 unsealed) while 5..9 is sealed under it.
/// `TieredReader.read` decided from three index lookups made one after another (`contiguousSealedEnd`, `nextSealedOffset`,
/// `lastSealedOffset`), and `SegmentIndex.addSegment` publishes a segment and then the watermark: a seal landing between the
/// lookups left the offset held in the index yet answered as `CursorExpired` ("sealed and since reclaimed"), and the
/// consumer reset its cursor forward past 5..9, which nothing ever reclaimed. The invariant: an offset the index holds is
/// never answered `CursorExpired`; the read answers events or a retryable non-expiry, and the next read delivers 5..9.
/// The read now takes one `SegmentIndex.readSnapshot`, whose internal reads are those same three lookups (watermark first).
/// Each test seals 5..9 once, inside one of them and INSIDE the snapshot, after the lookup has computed its answer: the fill
/// lands between the snapshot's internal reads, and `fired()` is true only when it did.
class TieredReaderHoleFillRaceTest {
    private static final String STREAM = "hole-fill-race";
    private static final int PARTITION = 0;
    private static final long ONE_GB = 1024 * 1024 * 1024L;

    private enum Window {
        AFTER_WATERMARK_LOOKUP,
        AFTER_END_LOOKUP,
        AFTER_NEXT_SEALED_LOOKUP
    }

    /// An index that fills the hole inside the chosen lookup, once, after that lookup computed its answer, and only while a
    /// `readSnapshot` is being taken.
    private final class FillingIndex extends SegmentIndex {
        private final AtomicBoolean armed = new AtomicBoolean(false);
        private final AtomicBoolean fired = new AtomicBoolean(false);
        private final AtomicBoolean inSnapshot = new AtomicBoolean(false);
        private Window window;

        void fillHoleAfter(Window target) {
            window = target;
            armed.set(true);
        }

        boolean fired() {
            return fired.get();
        }

        @Override
        public ReadSnapshot readSnapshot(String streamName, int partition, long fromOffset) {
            inSnapshot.set(true);
            var snapshot = super.readSnapshot(streamName, partition, fromOffset);

            inSnapshot.set(false);
            return snapshot;
        }

        @Override
        public long lastSealedOffset(String streamName, int partition) {
            var watermark = super.lastSealedOffset(streamName, partition);

            fillIfArmedAt(Window.AFTER_WATERMARK_LOOKUP);
            return watermark;
        }

        @Override
        public Option<Long> contiguousSealedEnd(String streamName, int partition, long fromOffset) {
            var end = super.contiguousSealedEnd(streamName, partition, fromOffset);

            fillIfArmedAt(Window.AFTER_END_LOOKUP);
            return end;
        }

        @Override
        public Option<Long> nextSealedOffset(String streamName, int partition, long fromOffset) {
            var next = super.nextSealedOffset(streamName, partition, fromOffset);

            fillIfArmedAt(Window.AFTER_NEXT_SEALED_LOOKUP);
            return next;
        }

        private void fillIfArmedAt(Window current) {
            if (window == current && inSnapshot.get() && armed.compareAndSet(true, false)) {
                fired.set(true);
                seal(5, 9);
            }
        }
    }

    private FillingIndex index;
    private StorageSegmentSink sink;
    private TieredStreamReader reader;

    @BeforeEach
    void setUp() {
        var storage = StorageInstance.storageInstance("test", List.of(MemoryTier.memoryTier(ONE_GB)));

        index = new FillingIndex();
        sink = storageSegmentSink(storage, index);
        reader = tieredStreamReader(index, storage);
        seal(0, 4);
        seal(10, 19);
    }

    @Test
    void read_holeFilledAfterTheWatermarkLookup_isNeverAnsweredCursorExpired() {
        index.fillHoleAfter(Window.AFTER_WATERMARK_LOOKUP);

        assertNotExpiredAndNextReadDeliversTheHole();
    }

    @Test
    void read_holeFilledAfterTheEndLookup_isNeverAnsweredCursorExpired() {
        index.fillHoleAfter(Window.AFTER_END_LOOKUP);

        assertNotExpiredAndNextReadDeliversTheHole();
    }

    @Test
    void read_holeFilledAfterTheNextSealedLookup_isNeverAnsweredCursorExpired() {
        index.fillHoleAfter(Window.AFTER_NEXT_SEALED_LOOKUP);

        assertNotExpiredAndNextReadDeliversTheHole();
    }

    /// Control: with no seal racing the read, the hole is a retryable `SealedRangeMissing`, and once filled it is delivered.
    @Test
    void read_noRace_holeIsMissingThenDelivered() {
        var missing = reader.read(STREAM, PARTITION, 5, 1).await();

        assertThat(missing.isFailure()).isTrue();
        missing.onFailure(cause -> assertThat(cause).isInstanceOf(SegmentError.SealedRangeMissing.class));
        seal(5, 9);
        assertThat(offsetsOf(reader.read(STREAM, PARTITION, 5, 5).await())).containsExactly(5L, 6L, 7L, 8L, 9L);
    }

    private void assertNotExpiredAndNextReadDeliversTheHole() {
        var raced = reader.read(STREAM, PARTITION, 5, 5).await();

        assertThat(index.fired()).as("the seal landed inside the snapshot's lookup, so the race was driven").isTrue();
        raced.onFailure(cause -> assertThat(cause).as("5..9 was sealed, never reclaimed").isNotInstanceOf(StreamError.CursorExpired.class));
        assertThat(offsetsOf(reader.read(STREAM, PARTITION, 5, 5).await())).containsExactly(5L, 6L, 7L, 8L, 9L);
    }

    private static List<Long> offsetsOf(Result<List<RawEvent>> result) {
        return result.fold(cause -> List.of(-1L), events -> events.stream().map(RawEvent::offset).toList());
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
