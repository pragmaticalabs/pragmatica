// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;

import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionEpochStart;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.lang.Option;


/// The log of a copy as its state machine knows it. **Offsets are inclusive**, as in [PartitionState.Owner]: `highOffset` is the last record held,
/// `durableOffset` the last one durable here, each `lowOffset - 1` while the log holds none. `promisedOffset` is the highest record this copy
/// ever acknowledged that no later epoch replaced, -1 for none; it survives a discard of the log, and `history` is kept with it. Without the
/// history nothing tells whether a later epoch replaced the promised records, and the copy counts them as lost.
///
/// `history` holds the epoch starts the log was last aligned to. Every record held belongs to the last epoch of `history` that starts at or
/// below it, so the epoch of a record is read from here and not stored per record. A record below the first start has no known epoch.
///
/// The factory is total: the offsets are what the storage reports, and nothing here can judge them.
public record LocalLog(long lowOffset,
                       long highOffset,
                       long durableOffset,
                       long promisedOffset,
                       List<PartitionEpochStart> history) {
    public LocalLog {
        history = List.copyOf(history);
    }

    public static LocalLog localLog(long lowOffset,
                                    long highOffset,
                                    long durableOffset,
                                    long promisedOffset,
                                    List<PartitionEpochStart> history) {
        return new LocalLog(lowOffset, highOffset, durableOffset, promisedOffset, history);
    }

    /// The epoch that wrote the record at `offset`; none before the first start.
    Option<OwnerEpoch> epochAt(long offset) {
        return Option.from(history.reversed().stream().filter(start -> start.startOffset() <= offset).findFirst()).map(PartitionEpochStart::epoch);
    }

    boolean isSynced() {
        return highOffset == durableOffset;
    }

    /// Whether the log ends below what this copy acknowledged.
    boolean isBelowPromise() {
        return durableOffset < promisedOffset;
    }

    /// The log cut to the part it shares with `committed`. A record is cut if an epoch later than its own starts at or below it. The records not
    /// yet durable go too: a sync of an earlier epoch is not counted any more, so nothing would ever report them durable.
    ///
    /// A log that begins with a record of unknown epoch is cut to nothing. The promise is not lowered for it: whether those records were replaced
    /// is not known, so a member reports itself lost, which is the safe side.
    ///
    /// The low offset is kept. That needs a log that does not begin above the start of a later epoch it has not seen, which holds while no copy
    /// reclaims records above its own high watermark.
    LocalLog alignedTo(List<PartitionEpochStart> committed) {
        var sharedEnd = foreignOffsets(committed).min().orElse(Long.MAX_VALUE) - 1;
        var knownEnd = epochAt(lowOffset).isEmpty()
                       ? lowOffset - 1
                       : sharedEnd;
        var end = Math.min(durableOffset, knownEnd);

        return localLog(lowOffset, end, end, Math.min(promisedOffset, sharedEnd), committed);
    }

    LocalLog appended(long newHighOffset) {
        return localLog(lowOffset, newHighOffset, durableOffset, promisedOffset, history);
    }

    /// A report above the high offset is cut to it, and a late one never moves the offset back.
    LocalLog synced(long offset) {
        return localLog(lowOffset,
                        highOffset,
                        Math.max(durableOffset, Math.min(offset, highOffset)),
                        promisedOffset,
                        history);
    }

    LocalLog promised() {
        return localLog(lowOffset, highOffset, durableOffset, Math.max(promisedOffset, durableOffset), history);
    }

    /// An empty log whose next record is `offset`.
    LocalLog restartedAt(long offset) {
        return localLog(offset, offset - 1, offset - 1, promisedOffset, history);
    }

    /// For each run of records of one epoch, the first offset each later epoch of `committed` takes from it.
    private LongStream foreignOffsets(List<PartitionEpochStart> committed) {
        return IntStream.range(0,
                               history.size())
                        .boxed()
                        .flatMapToLong(run -> foreignIn(run, committed));
    }

    private LongStream foreignIn(int run, List<PartitionEpochStart> committed) {
        var written = history.get(run);
        var first = Math.max(written.startOffset(), lowOffset);
        var last = lastOf(run);

        return committed.stream()
                        .filter(start -> start.epoch()
                                              .compareTo(written.epoch()) > 0)
                        .mapToLong(start -> Math.max(start.startOffset(),
                                                     first))
                        .filter(offset -> offset <= last);
    }

    /// The last record of the run, held or only promised: a log that lost records may end below the promise, and a later epoch may have replaced
    /// just those.
    private long lastOf(int run) {
        var last = Math.max(highOffset, promisedOffset);

        return run + 1 < history.size()
               ? Math.min(last,
                          history.get(run + 1).startOffset() - 1)
               : last;
    }
}
