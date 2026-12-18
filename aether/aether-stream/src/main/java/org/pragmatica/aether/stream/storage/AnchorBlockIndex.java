// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import static org.pragmatica.aether.stream.storage.PartitionStorageError.IndexGap.indexGap;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.IndexOutOfOrder.indexOutOfOrder;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.IndexOverlap.indexOverlap;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Result.success;


/// The ordered list of a partition's sealed blocks: the content of its durable anchor and, held in memory, the
/// structure a reader binary-searches (streams spec 4.2). Immutable: [#append] answers the extended index.
///
/// **Invariant 1.** The entries are ordered, contiguous and non-overlapping: each entry's base offset is the previous
/// entry's end offset plus 1. The first entry may begin anywhere, because retention drops the front. [#append] and
/// [#anchorBlockIndex] (the one a decode builds through) enforce it with the same check, and refuse a gap, an overlap
/// and a decreasing base each with its own typed cause. That an entry ends at or after its base is [BlockIndexEntry]'s
/// own check, made when the entry is built, so an entry cannot reach an index without it.
public record AnchorBlockIndex(List<BlockIndexEntry> entries) {
    private static final AnchorBlockIndex EMPTY = new AnchorBlockIndex(List.of());

    public static AnchorBlockIndex empty() {
        return EMPTY;
    }

    /// The index of `entries`, in order, or the first break of invariant 1.
    public static Result<AnchorBlockIndex> anchorBlockIndex(List<BlockIndexEntry> entries) {
        return Result.firstFailureOf(neighbourChecks(entries)).map(() -> new AnchorBlockIndex(List.copyOf(entries)));
    }

    /// This index with `entry` as its last, or the break of invariant 1 the entry would make. Copies the list: an
    /// append is one per seal, and the partition's list holds thousands of entries at most.
    public Result<AnchorBlockIndex> append(BlockIndexEntry entry) {
        return last().fold(() -> success(entry),
                           previous -> follows(previous, entry))
                   .map(this::withLast);
    }

    /// The entry whose range holds `offset`; none below the first base, above the last end and in an empty index.
    public Option<BlockIndexEntry> blockFor(long offset) {
        var position = firstEndingAtOrAfter(offset);

        return position < entries.size() && entries.get(position)
                                                   .baseOffset() <= offset
               ? some(entries.get(position))
               : none();
    }

    /// The lowest base offset whose suffix of entries holds at most `maxBytes` of `blockBytes` together: the floor a
    /// size retention of `maxBytes` leaves, computed from the index alone (C-STR-P1-1). A suffix that is exactly
    /// `maxBytes` fits. None when not even the last block fits, and for an empty index.
    public Option<Long> lowestBaseWithin(long maxBytes) {
        var start = suffixStart(maxBytes);

        return start < entries.size()
               ? some(entries.get(start).baseOffset())
               : none();
    }

    private Option<BlockIndexEntry> last() {
        return entries.isEmpty()
               ? none()
               : some(entries.getLast());
    }

    private AnchorBlockIndex withLast(BlockIndexEntry entry) {
        var extended = new ArrayList<>(entries);

        extended.add(entry);

        return new AnchorBlockIndex(List.copyOf(extended));
    }

    /// The position of the first entry whose end is at or above `offset`, or the entry count when there is none.
    private int firstEndingAtOrAfter(long offset) {
        var low = 0;
        var high = entries.size();

        while (low < high) {
            var middle = (low + high) >>> 1;

            if (entries.get(middle).endOffset() < offset) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }

        return low;
    }

    /// The position of the first entry of the longest suffix of at most `maxBytes`, or the entry count when none fits.
    private int suffixStart(long maxBytes) {
        var start = entries.size();
        var total = 0L;

        while (start > 0 && total + entries.get(start - 1).blockBytes() <= maxBytes) {
            start--;
            total += entries.get(start).blockBytes();
        }

        return start;
    }

    private static List<Result<BlockIndexEntry>> neighbourChecks(List<BlockIndexEntry> entries) {
        return IntStream.range(1,
                               entries.size())
                        .mapToObj(position -> follows(entries.get(position - 1),
                                                      entries.get(position)))
                        .toList();
    }

    /// The enforcer of invariant 1 for one pair: `next` continues `previous` with no offset between and none shared.
    private static Result<BlockIndexEntry> follows(BlockIndexEntry previous, BlockIndexEntry next) {
        return next.baseOffset() < previous.baseOffset()
               ? indexOutOfOrder(previous.baseOffset(), next.baseOffset()).result()
               : notOverlapping(previous, next);
    }

    private static Result<BlockIndexEntry> notOverlapping(BlockIndexEntry previous, BlockIndexEntry next) {
        return next.baseOffset() <= previous.endOffset()
               ? indexOverlap(previous.endOffset(), next.baseOffset()).result()
               : withoutGap(previous, next);
    }

    private static Result<BlockIndexEntry> withoutGap(BlockIndexEntry previous, BlockIndexEntry next) {
        return next.baseOffset() - 1 > previous.endOffset()
               ? indexGap(previous.endOffset() + 1, next.baseOffset()).result()
               : success(next);
    }
}
