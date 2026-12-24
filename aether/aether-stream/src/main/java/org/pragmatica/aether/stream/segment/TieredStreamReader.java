// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.segment;

import java.util.List;

import org.pragmatica.aether.slice.stream.RemovalCause;
import org.pragmatica.aether.stream.OffHeapRingBuffer.RawEvent;
import org.pragmatica.aether.stream.StreamError;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.storage.BlockEncryptor;
import org.pragmatica.storage.StorageInstance;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.none;


public sealed interface TieredStreamReader {
    Promise<List<RawEvent>> read(String streamName, int partition, long fromOffset, int maxEvents);
    Promise<Unit> prefetch(String streamName, int partition, long fromOffset);

    static TieredStreamReader tieredStreamReader(SegmentIndex index, StorageInstance storage) {
        return new TieredReader(index, storage, none());
    }

    static TieredStreamReader tieredStreamReader(SegmentIndex index,
                                                 StorageInstance storage,
                                                 Option<BlockEncryptor> encryptor) {
        return new TieredReader(index, storage, encryptor);
    }
}

final class TieredReader implements TieredStreamReader {
    private static final Logger log = LoggerFactory.getLogger(TieredReader.class);
    private static final double PREFETCH_THRESHOLD = 0.8;
    /// How many times one read may decide again from a fresh snapshot after the segment read came back empty. See [#startingAt].
    private static final int REDECIDES = 1;

    private final SegmentIndex index;
    private final SegmentReader reader;
    private final StorageInstance storage;

    TieredReader(SegmentIndex index, StorageInstance storage, Option<BlockEncryptor> encryptor) {
        this.index = index;
        this.reader = SegmentReader.segmentReader(storage, index, encryptor);
        this.storage = storage;
    }

    /// Reads resolve through the index, which records only what was sealed — so an unsealed range is
    /// invisible to it and must be detected, not read around (#1234). The read never crosses a hole: it
    /// stops at the end of the contiguous run holding `fromOffset` (the next read then starts inside the
    /// hole), and a read starting inside a hole fails with [SegmentError.SealedRangeMissing]. An unheld
    /// offset at or below the contiguous sealed watermark was sealed and then reclaimed by retention, so it
    /// fails as `CursorExpired` naming the next sealed offset instead. Only when nothing is sealed at or
    /// above `fromOffset` does it answer empty, leaving the range to the ring (and an in-flight seal to the
    /// caller, which asks the sealer — see `SealedTierFallback`). Every one of these decisions is taken from ONE
    /// [SegmentIndex.ReadSnapshot] (#4107, ruling C-4107-1): separate lookups around a concurrent seal could pair a hole
    /// seen before the seal with the watermark it raised, answering a held offset as reclaimed.
    @Override
    public Promise<List<RawEvent>> read(String streamName, int partition, long fromOffset, int maxEvents) {
        return decide(streamName, partition, fromOffset, maxEvents, REDECIDES);
    }

    private Promise<List<RawEvent>> decide(String streamName,
                                           int partition,
                                           long fromOffset,
                                           int maxEvents,
                                           int redecides) {
        return readFrom(streamName,
                        partition,
                        fromOffset,
                        maxEvents,
                        redecides,
                        index.readSnapshot(streamName, partition, fromOffset));
    }

    private Promise<List<RawEvent>> readFrom(String streamName,
                                             int partition,
                                             long fromOffset,
                                             int maxEvents,
                                             int redecides,
                                             SegmentIndex.ReadSnapshot snapshot) {
        return snapshot.heldEnd()
                       .map(end -> readContiguous(streamName,
                                                  partition,
                                                  fromOffset,
                                                  boundedCount(fromOffset, end, maxEvents),
                                                  redecides))
                       .or(() -> holeOrNothingSealed(streamName, partition, fromOffset, snapshot));
    }

    private Promise<List<RawEvent>> readContiguous(String streamName,
                                                   int partition,
                                                   long fromOffset,
                                                   int maxEvents,
                                                   int redecides) {
        return reader.readEvents(streamName, partition, fromOffset, maxEvents)
                     .flatMap(events -> startingAt(streamName, partition, fromOffset, maxEvents, redecides, events))
                     .onSuccess(events -> triggerPrefetchIfNearEnd(streamName, partition, fromOffset, maxEvents, events));
    }

    /// #2224 (I-32): the index answered `contiguousSealedEnd` and `segmentRange` in two calls, and retention may remove segments
    /// between them. The answer is events starting at `fromOffset`, or the expiry:
    ///   - nothing came back: the cursor's segment was removed under the read (or `maxEvents` is not positive, so nothing was
    ///     asked for), so the read is decided again from a fresh snapshot, ONCE ([#REDECIDES]), where it is answered like any
    ///     unheld offset ([#holeOrNothingSealed]: `CursorExpired` naming the next sealed offset). Not from the first snapshot:
    ///     that one held the offset, and a held offset is never answered `CursorExpired`. The second pass reads segments again
    ///     only if a segment holding `fromOffset` was put back in between; if that read is empty too, the answer is `[]`, the
    ///     tier's "nothing here" (what an unsealed range answers), which the caller settles from the ring. The bound holds for
    ///     every input: a writer that keeps removing and re-putting the segment, or `maxEvents <= 0`, costs one extra pass, not an
    ///     unbounded recursion, and the answer is still never `CursorExpired` for an offset a snapshot held;
    ///   - the first event is above `fromOffset`: the cursor's segment was removed and the range started at the next one, so
    ///     `CursorExpired(fromOffset, firstOffset)`;
    ///   - otherwise the events [SegmentReader] returned, which stop at the first gap between segments (a segment removed
    ///     from the middle): that prefix starts at `fromOffset`, and the next read starts inside the gap and is answered as the
    ///     expiry it is. Events missing INSIDE one segment are passed through as read: only the entity-log fold refuses them
    ///     (`SealedHistoryRecoveryTest`); a plain stream consumer (`ConsumerRuntimeState`) has no contiguity check and skips them
    ///     silently (#2497, rc6).
    private Promise<List<RawEvent>> startingAt(String streamName,
                                               int partition,
                                               long fromOffset,
                                               int maxEvents,
                                               int redecides,
                                               List<RawEvent> events) {
        return events.isEmpty()
               ? redecide(streamName, partition, fromOffset, maxEvents, redecides)
               : startingAtFirst(fromOffset, events);
    }

    private Promise<List<RawEvent>> redecide(String streamName,
                                             int partition,
                                             long fromOffset,
                                             int maxEvents,
                                             int redecides) {
        return redecides > 0
               ? decide(streamName, partition, fromOffset, maxEvents, redecides - 1)
               : Promise.success(List.of());
    }

    private static Promise<List<RawEvent>> startingAtFirst(long fromOffset, List<RawEvent> events) {
        var first = events.getFirst().offset();

        return first == fromOffset
               ? Promise.success(events)
               : new StreamError.CursorExpired(fromOffset, first, RemovalCause.RETENTION).promise();
    }

    private static int boundedCount(long fromOffset, long contiguousEnd, int maxEvents) {
        return (int) Math.min(maxEvents, contiguousEnd - fromOffset + 1);
    }

    private static Promise<List<RawEvent>> holeOrNothingSealed(String streamName,
                                                               int partition,
                                                               long fromOffset,
                                                               SegmentIndex.ReadSnapshot snapshot) {
        return snapshot.nextSealed()
                       .map(next -> unheld(streamName,
                                           partition,
                                           fromOffset,
                                           next,
                                           snapshot.sealedThrough()))
                       .or(() -> Promise.success(List.of()));
    }

    /// The watermark is monotonic and never passes a hole, so an unheld offset at or below it was sealed and
    /// since reclaimed; above it, nothing ever sealed it. After a restart the watermark is anchored at the
    /// persisted reclaimed-through floor (#1278), so a reclaimed prefix still reads as reclaimed there, even
    /// with every ref of the partition reclaimed.
    ///
    /// `sealedThrough` is the watermark of the same snapshot that found `fromOffset` unheld, never a later read.
    private static Promise<List<RawEvent>> unheld(String streamName,
                                                  int partition,
                                                  long fromOffset,
                                                  long nextSealed,
                                                  long sealedThrough) {
        return fromOffset <= sealedThrough
               ? new StreamError.CursorExpired(fromOffset, nextSealed, RemovalCause.RETENTION).promise()
               : new SegmentError.SealedRangeMissing(streamName, partition, fromOffset, nextSealed).promise();
    }

    @Override
    public Promise<Unit> prefetch(String streamName, int partition, long fromOffset) {
        return index.findSegment(streamName, partition, fromOffset)
                    .map(ref -> warmSegment(streamName, partition, ref))
                    .or(Promise.unitPromise());
    }

    private void triggerPrefetchIfNearEnd(String streamName,
                                          int partition,
                                          long fromOffset,
                                          int maxEvents,
                                          List<RawEvent> events) {
        if (events.isEmpty()) {
            return;
        }

        var lastReadOffset = events.getLast().offset();

        index.findSegment(streamName, partition, lastReadOffset)
             .filter(ref -> isNearSegmentEnd(lastReadOffset, ref))
             .onPresent(ref -> prefetchNextSegment(streamName, partition, ref));
    }

    private static boolean isNearSegmentEnd(long currentOffset, SegmentIndex.SegmentRef ref) {
        var segmentSize = ref.endOffset() - ref.startOffset() + 1;
        var positionInSegment = currentOffset - ref.startOffset();

        return positionInSegment >= segmentSize * PREFETCH_THRESHOLD;
    }

    private void prefetchNextSegment(String streamName, int partition, SegmentIndex.SegmentRef currentRef) {
        var nextOffset = currentRef.endOffset() + 1;

        index.findSegment(streamName, partition, nextOffset)
             .onPresent(nextRef -> firePrefetch(streamName, partition, nextRef));
    }

    private void firePrefetch(String streamName, int partition, SegmentIndex.SegmentRef ref) {
        log.debug("Prefetching segment {}/{}:[{}-{}]", streamName, partition, ref.startOffset(), ref.endOffset());
        warmSegment(streamName, partition, ref).onFailure(cause -> log.debug("Prefetch failed for {}/{}:[{}-{}]: {}",
                                                                             streamName,
                                                                             partition,
                                                                             ref.startOffset(),
                                                                             ref.endOffset(),
                                                                             cause.message()));
    }

    private Promise<Unit> warmSegment(String streamName, int partition, SegmentIndex.SegmentRef ref) {
        var refName = index.refNameOf(streamName, partition, ref);

        return storage.resolveRef(refName)
                      .map(blockId -> storage.get(blockId)
                                             .mapToUnit())
                      .or(Promise.unitPromise());
    }
}
