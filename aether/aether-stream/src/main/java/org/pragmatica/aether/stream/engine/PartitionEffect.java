// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;

import java.util.List;
import java.util.Set;

import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionMetaValue;
import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.stream.storage.RawRecord;
import org.pragmatica.aether.stream.storage.StoredRecord;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;


/// What a step asks its executor to do (streams spec 5.1). The executor resolves each [StorageId] to a node when it sends; when there is
/// none it sends nothing, and reports nothing back that could be read as a removal (see [PartitionState]).
///
/// **Order.** The effects of a step run in the order given, each finished before the next one starts and before the next step of the partition
/// runs. An effect on the storage that fails stops the partition: a later step would build on a log that does not exist.
public sealed interface PartitionEffect {
    /// Append the admitted request `requestId` to the local log from `firstOffset` under `epoch`, then sync it.
    record AppendLocal(long requestId, OwnerEpoch epoch, long firstOffset, List<RawRecord> records) implements PartitionEffect {
        public AppendLocal {
            records = List.copyOf(records);
        }

        public static AppendLocal appendLocal(long requestId,
                                              OwnerEpoch epoch,
                                              long firstOffset,
                                              List<RawRecord> records) {
            return new AppendLocal(requestId, epoch, firstOffset, records);
        }
    }

    /// Write the owner's `records`, with the offsets and epochs they carry, at the end of the local log, then sync it. The sync is reported under
    /// `epoch`, the one this copy follows, which is not always the one that wrote the records.
    record StoreCopy(OwnerEpoch epoch, List<StoredRecord> records) implements PartitionEffect {
        public StoreCopy {
            records = List.copyOf(records);
        }

        public static StoreCopy storeCopy(OwnerEpoch epoch, List<StoredRecord> records) {
            return new StoreCopy(epoch, records);
        }
    }

    /// Drop every local record and continue the log at `lowOffset`. `lastEpoch` is the epoch of the record before it, none when there is none.
    record RestartLocal(long lowOffset, Option<OwnerEpoch> lastEpoch) implements PartitionEffect {
        public static RestartLocal restartLocal(long lowOffset, Option<OwnerEpoch> lastEpoch) {
            return new RestartLocal(lowOffset, lastEpoch);
        }
    }

    /// Cut the local log from `fromOffset` (inclusive) up.
    record TruncateLocal(long fromOffset) implements PartitionEffect {
        public static TruncateLocal truncateLocal(long fromOffset) {
            return new TruncateLocal(fromOffset);
        }
    }

    /// Send a batch to every replica in `targets`, to be placed after `prevOffset`.
    record EmitReplicateBatch(OwnerEpoch epoch,
                              Set<StorageId> targets,
                              long prevOffset,
                              Option<OwnerEpoch> prevEpoch,
                              List<StoredRecord> batch,
                              long highWatermark) implements PartitionEffect {
        public EmitReplicateBatch {
            targets = Set.copyOf(targets);
            batch = List.copyOf(batch);
        }

        public static EmitReplicateBatch emitReplicateBatch(OwnerEpoch epoch,
                                                            Set<StorageId> targets,
                                                            long prevOffset,
                                                            Option<OwnerEpoch> prevEpoch,
                                                            List<StoredRecord> batch,
                                                            long highWatermark) {
            return new EmitReplicateBatch(epoch, targets, prevOffset, prevEpoch, batch, highWatermark);
        }
    }

    /// Tell owner `to` that this copy is durable up to `durableOffset`.
    /// Before it sends, the executor makes `promisedOffset` durable together with `epoch` and the history of the log, in one write; after a
    /// restart the log is built with that history. A log that then ends below the promise is how the copy knows that it lost records; with
    /// a history taken from the surviving records, the promise would be cut to their end without a report.
    ///
    /// The executor stores the promise as given, never the maximum of it and the stored one: an alignment lowers it rightly. It is above
    /// `durableOffset` when the copy was refilled and is not yet back at what it once acknowledged.
    record SendReplicaAck(OwnerEpoch epoch, StorageId to, long durableOffset, long promisedOffset) implements PartitionEffect {
        public static SendReplicaAck sendReplicaAck(OwnerEpoch epoch,
                                                    StorageId to,
                                                    long durableOffset,
                                                    long promisedOffset) {
            return new SendReplicaAck(epoch, to, durableOffset, promisedOffset);
        }
    }

    /// Fetch records from `fromOffset` on from replica `donor`.
    record FetchRange(OwnerEpoch epoch, StorageId donor, long fromOffset) implements PartitionEffect {
        public static FetchRange fetchRange(OwnerEpoch epoch, StorageId donor, long fromOffset) {
            return new FetchRange(epoch, donor, fromOffset);
        }
    }

    /// Ask every replica in `targets` to fence below `targetEpoch` and report its log.
    record SendFenceProbe(OwnerEpoch targetEpoch, Set<StorageId> targets) implements PartitionEffect {
        public SendFenceProbe {
            targets = Set.copyOf(targets);
        }

        public static SendFenceProbe sendFenceProbe(OwnerEpoch targetEpoch, Set<StorageId> targets) {
            return new SendFenceProbe(targetEpoch, targets);
        }
    }

    /// Answer candidate `to`: the fence is recorded, and this is the local log.
    record SendProbeReply(OwnerEpoch targetEpoch, StorageId to, ProbeReply reply) implements PartitionEffect {
        public static SendProbeReply sendProbeReply(OwnerEpoch targetEpoch, StorageId to, ProbeReply reply) {
            return new SendProbeReply(targetEpoch, to, reply);
        }
    }

    /// Propose `proposed` as the partition's next committed metadata (an epoch start, an ISR shrink or expand). Whether it is a legal step
    /// is decided where it is applied: the applier's successor fence requires the committed revision + 1 while the key exists, and
    /// `PartitionMetaValue.admitsFrom` judges the other components; it does not judge the revision.
    record ProposeMeta(PartitionMetaValue proposed) implements PartitionEffect {
        public static ProposeMeta proposeMeta(PartitionMetaValue proposed) {
            return new ProposeMeta(proposed);
        }
    }

    /// Answer the parked appends that ended.
    record CompleteAppends(List<AckResolution> resolutions) implements PartitionEffect {
        public CompleteAppends {
            resolutions = List.copyOf(resolutions);
        }

        public static CompleteAppends completeAppends(List<AckResolution> resolutions) {
            return new CompleteAppends(resolutions);
        }
    }

    /// Answer request `requestId`, which was not admitted and left no record in the log.
    record RefuseAppend(long requestId, Cause reason) implements PartitionEffect {
        public static RefuseAppend refuseAppend(long requestId, Cause reason) {
            return new RefuseAppend(requestId, reason);
        }
    }

    /// Report the local copy as lost, so that its removal from the in-sync set can be committed.
    record ReportCopyLost(StorageId self) implements PartitionEffect {
        public static ReportCopyLost reportCopyLost(StorageId self) {
            return new ReportCopyLost(self);
        }
    }

    /// Discard the local log of a lost copy, once its removal from the in-sync set was applied here.
    /// The promise of the copy stays, and the epoch history of its log with it: an expand may still commit on the strength of an ack sent before,
    /// and only the history tells whether a later epoch replaced the promised records. No step emits this effect yet.
    record DiscardLocal() implements PartitionEffect {
        public static DiscardLocal discardLocal() {
            return new DiscardLocal();
        }
    }

    /// Close the storage and drop the partition from the registry.
    record ClosePartition() implements PartitionEffect {
        public static ClosePartition closePartition() {
            return new ClosePartition();
        }
    }
}
