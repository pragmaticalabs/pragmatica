// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import java.util.List;

import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherValue.EpochStart;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionOwnershipValue;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;


/// The epoch-validated fetch (#1730 phase 2 / #1873, Kafka's KIP-320): whether a consumer that last read under
/// epoch `Ec` may keep reading a partition from `cursor` now that its owner is at epoch `E`.
///
/// An epoch begins at the offset its owner started writing at; offsets handed out in an earlier epoch above that start
/// were never kept (a restart without a WAL loses its unsealed tail, a failover keeps only what the new owner held), and
/// the new epoch assigns them again. A consumer whose cursor is past the start of the epoch that FOLLOWED its own has read
/// records of a lineage that is gone, and reading on from its cursor would skip the new records at those offsets. It is
/// told, as a typed refusal, where the new lineage began and re-reads from there.
///
/// Pure: the committed epoch and its recorded starts in, the verdict out. The single check site is
/// `StreamPartitionManager#readServing`, which serves both the forwarded and the colocated read.
public final class EpochValidation {
    /// The read epoch of a consumer whose stored owner epoch is [Epoch#ZERO] ("lineage unknown": a cursor that recorded none, or
    /// no read answered under an owner epoch yet). Not ZERO, so [#admit] judges it instead of admitting it unchecked, and below every epoch an owner can hold:
    /// incarnation `NO_INCARNATION` is never minted (`Epoch#mintable`), so no ownership record or start carries it. [#resumeBound]
    /// therefore answers the lowest kept start, exactly as for ZERO. Only a read carries it, never a cursor: the stored meaning
    /// stays one, [Epoch#ZERO].
    public static final Epoch UNKNOWN_LINEAGE = Epoch.epoch(Epoch.NO_INCARNATION, 0L, 1L);

    private EpochValidation() {}

    /// The epoch the consumer adopts when admitted, or the typed reason it may not read.
    ///
    /// A [Epoch#ZERO] consumer epoch is "the reader makes no lineage claim", admitted at any cursor and answered with the owner's
    /// epoch: a plain forwarded read and the DLQ inspection send it at any offset and have no lineage to be judged. A CONSUMER never
    /// sends it: its read epoch is [#UNKNOWN_LINEAGE] while its stored epoch is ZERO (`ConsumerState#readEpoch`, the one place a
    /// consumer's read epoch is produced), which is judged here.
    public static Result<Epoch> admit(String stream,
                                      int partition,
                                      Epoch ownerEpoch,
                                      List<EpochStart> starts,
                                      Epoch consumerEpoch,
                                      long cursor) {
        if (!startedFor(ownerEpoch, starts)) {
            return new StreamError.OwnerNotActivated(stream, partition).result();
        }

        if (consumerEpoch.equals(Epoch.ZERO)) {
            return Result.success(ownerEpoch);
        }

        if (consumerEpoch.isStrictlyAfter(ownerEpoch)) {
            return new StreamError.StaleEpochRead(stream, partition, consumerEpoch, ownerEpoch).result();
        }

        return judged(ownerEpoch, starts, consumerEpoch, cursor);
    }

    /// The record form of [#admit].
    public static Result<Epoch> admit(String stream,
                                      int partition,
                                      StreamPartitionOwnershipValue record,
                                      Epoch consumerEpoch,
                                      long cursor) {
        return admit(stream, partition, record.ownerEpoch(), record.epochStarts(), consumerEpoch, cursor);
    }

    /// The owner commits the start of its epoch before it serves, so a record whose newest start is another epoch belongs
    /// to an owner that is not yet activated for this one.
    private static boolean startedFor(Epoch ownerEpoch, List<EpochStart> starts) {
        return ! starts.isEmpty() && starts.getLast()
                                           .epoch()
                                           .equals(ownerEpoch);
    }

    private static Result<Epoch> judged(Epoch ownerEpoch, List<EpochStart> starts, Epoch consumerEpoch, long cursor) {
        return resumeBound(starts, consumerEpoch).filter(bound -> cursor > bound)
                          .<Result<Epoch>> map(bound -> new StreamError.EpochDiverged(ownerEpoch,
                                                                                      bound,
                                                                                      provenLossFrom(starts,
                                                                                                     consumerEpoch,
                                                                                                     cursor)).result())
                          .or(() -> Result.success(ownerEpoch));
    }

    /// The offset at or below every offset an epoch after `epoch` may have re-assigned ([#resumeBound]), or none when no start
    /// after it is recorded (or none at all). #1971 (I-24): a non-owner copy whose records go no further than `epoch`'s lineage
    /// is doubted from here, by the same rule a consumer of that epoch resumes by; [Epoch#ZERO] stands for "older than every
    /// kept start" and answers the lowest kept start.
    public static Option<Long> reassignedFrom(List<EpochStart> starts, Epoch epoch) {
        return resumeBound(starts, epoch);
    }

    /// The offset at or below every offset an epoch after the consumer's may have re-assigned: the LOWEST start of an epoch after
    /// the consumer's, for a consumer older than every kept start the lowest kept start, whose offset the record keeps as the
    /// lowest of those it folded (`StreamPartitionOwnershipValue#capped`). The lowest, not the first after the consumer's epoch
    /// (v2858a A2): nothing makes a later epoch start above an earlier one (`withEpochStart` appends unchecked), and a later
    /// epoch that starts lower re-assigned the offsets from its own start. A cursor at or below it is admitted; above it the
    /// consumer re-reads from it, so it may redeliver and never skips.
    private static Option<Long> resumeBound(List<EpochStart> starts, Epoch consumerEpoch) {
        return Option.from(starts.stream()
                                 .filter(start -> start.epoch()
                                                       .compareTo(consumerEpoch) > 0)
                                 .map(EpochStart::startOffset)
                                 .min(Long::compare));
    }

    /// Where the loss is PROVEN to begin, or -1: the first start that is exactly known to be of an epoch after the consumer's
    /// and lies below its cursor. The new owner began assigning there, so the offsets the consumer read from it on are not in the
    /// new lineage. Judged on the start that supersedes the consumer's epoch, not on the oldest one: a folded oldest start proves
    /// nothing for a consumer that began after the epoch it folded from, while a later exact start still does. Offsets increase
    /// along the list, so the first match is the lowest. An [#UNKNOWN_LINEAGE] consumer proves nothing: the group may re-read
    /// records that were never lost.
    private static long provenLossFrom(List<EpochStart> starts, Epoch consumerEpoch, long cursor) {
        return consumerEpoch.equals(UNKNOWN_LINEAGE)
               ? StreamError.EpochDiverged.NO_PROVEN_LOSS
               : provenLossAfter(starts, consumerEpoch, cursor);
    }

    /// The scan of [#provenLossFrom] for a consumer whose epoch is known.
    private static long provenLossAfter(List<EpochStart> starts, Epoch consumerEpoch, long cursor) {
        return starts.stream()
                     .filter(start -> start.provesAfter(consumerEpoch) && start.startOffset() < cursor)
                     .findFirst()
                     .map(EpochStart::startOffset)
                     .orElse(StreamError.EpochDiverged.NO_PROVEN_LOSS);
    }
}
