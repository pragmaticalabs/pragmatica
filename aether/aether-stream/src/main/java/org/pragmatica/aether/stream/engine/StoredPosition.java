// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;

import java.util.List;

import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionEpochStart;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.lang.Option;

import static org.pragmatica.aether.stream.engine.PositionVerdict.NotJudged.notJudged;
import static org.pragmatica.aether.stream.engine.PositionVerdict.Valid.valid;


/// A position in a partition's log that is kept in committed state (a checkpoint, a cursor), with the owner epoch of the last record it covers. The
/// state can outlive the log: a stream keeps its uid when its log is lost, and the new log assigns the same offsets again. The epoch tells the two
/// apart.
///
/// The position covers every record below `nextOffset`. A [PartitionEpochStart#startOffset] is the FIRST offset of its epoch, so a position whose
/// next offset equals a later start covers no replaced record and is valid. What a caller stores decides the factory: [#storedPosition] for the
/// next offset (a cursor), [#throughOffset] for the last covered one (a checkpoint). Passed to the wrong one, a checkpoint that ends exactly on the
/// first replaced record would be valid.
///
/// The rule is the one the model's `AgreedPrefixLen` cuts a log by (see the package description). It reads no record. It judges against the starts it
/// is given: a caller whose view of the metadata can lag must check that separately.
public record StoredPosition(OwnerEpoch epoch, long nextOffset) {
    public static StoredPosition storedPosition(OwnerEpoch epoch, long nextOffset) {
        return new StoredPosition(epoch, nextOffset);
    }

    /// The position that covers the record at `throughOffset` and every one before it; -1 covers none.
    public static StoredPosition throughOffset(OwnerEpoch epoch, long throughOffset) {
        return storedPosition(epoch, throughOffset + 1);
    }

    /// Whether the committed `epochStarts` still contain what this position covers. Not judged until they hold a start of `presentTerm`: metadata
    /// brought back from a backup lacks the starts committed after the backup was taken.
    public PositionVerdict judge(List<PartitionEpochStart> epochStarts, long presentTerm) {
        return holdsStartOf(epochStarts, presentTerm)
               ? judged(epochStarts)
               : notJudged();
    }

    private PositionVerdict judged(List<PartitionEpochStart> epochStarts) {
        return lowestLaterStart(epochStarts).filter(start -> start < nextOffset)
                               .<PositionVerdict> map(PositionVerdict.Invalid::invalid)
                               .or(valid(nextOffset));
    }

    private Option<Long> lowestLaterStart(List<PartitionEpochStart> epochStarts) {
        return Option.from(epochStarts.stream()
                                      .filter(start -> start.epoch()
                                                            .compareTo(epoch) > 0)
                                      .map(PartitionEpochStart::startOffset)
                                      .min(Long::compare));
    }

    private static boolean holdsStartOf(List<PartitionEpochStart> epochStarts, long term) {
        return epochStarts.stream()
                          .anyMatch(start -> start.epoch()
                                                  .term() == term);
    }
}
