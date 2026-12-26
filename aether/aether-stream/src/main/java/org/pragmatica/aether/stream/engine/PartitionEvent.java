// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;

import java.util.List;

import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionMetaValue;
import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.aether.stream.storage.RawRecord;
import org.pragmatica.aether.stream.storage.StoredRecord;
import org.pragmatica.lang.Option;


/// Everything that can happen to a partition replica (streams spec 5.1). Each event carries `nowMs`, because a pure step reads no clock.
/// `nowMs` is read when the step runs, never when the event is queued, and it never goes back: a time stamped at
/// enqueue would let an owner publish past its lease for as long as the event waits.
///
/// There is deliberately no event for "the node of this replica is unknown": see the storage identity rule on [PartitionState].
public sealed interface PartitionEvent {
    long nowMs();

    /// The partition's committed metadata was applied here. The only event that can change the owner, the epoch or the in-sync set: an
    /// owner reads an ISR change or its own demotion from it, a candidate the commit of its epoch start.
    record MetaCommitted(PartitionMetaValue meta, long nowMs) implements PartitionEvent {
        public static MetaCommitted metaCommitted(PartitionMetaValue meta, long nowMs) {
            return new MetaCommitted(meta, nowMs);
        }
    }

    /// The stream's tombstone was committed.
    record StreamTombstoned(long nowMs) implements PartitionEvent {
        public static StreamTombstoned streamTombstoned(long nowMs) {
            return new StreamTombstoned(nowMs);
        }
    }

    /// A client append. `requestId` ties the reply to the request; `deadlineMs` is when the client stops waiting.
    record AppendRequested(long requestId, List<RawRecord> records, long deadlineMs, long nowMs) implements PartitionEvent {
        public AppendRequested {
            records = List.copyOf(records);
        }

        public static AppendRequested appendRequested(long requestId,
                                                      List<RawRecord> records,
                                                      long deadlineMs,
                                                      long nowMs) {
            return new AppendRequested(requestId, records, deadlineMs, nowMs);
        }
    }

    /// The local log is durable up to and including the record at `durableOffset`; -1 while it holds none. The storage's bound is exclusive (the
    /// first offset not known durable), so the event carries that bound minus one (see [PartitionState.Owner]).
    ///
    /// `epoch` is the one of the effect that stored the records. A sync that ends after the epoch changed names records that may have been cut
    /// since, so only the state of that epoch counts it.
    record LocalSyncDone(OwnerEpoch epoch, long durableOffset, long nowMs) implements PartitionEvent {
        public static LocalSyncDone localSyncDone(OwnerEpoch epoch, long durableOffset, long nowMs) {
            return new LocalSyncDone(epoch, durableOffset, nowMs);
        }
    }

    /// The owner's batch, to be placed after `prevOffset`. `prevEpoch` is none when `prevOffset` is the start of the log.
    record ReplicateAppend(StreamUid uid,
                           OwnerEpoch epoch,
                           StorageId from,
                           long prevOffset,
                           Option<OwnerEpoch> prevEpoch,
                           List<StoredRecord> batch,
                           long leaderHighWatermark,
                           long nowMs) implements PartitionEvent {
        public ReplicateAppend {
            batch = List.copyOf(batch);
        }

        public static ReplicateAppend replicateAppend(StreamUid uid,
                                                      OwnerEpoch epoch,
                                                      StorageId from,
                                                      long prevOffset,
                                                      Option<OwnerEpoch> prevEpoch,
                                                      List<StoredRecord> batch,
                                                      long leaderHighWatermark,
                                                      long nowMs) {
            return new ReplicateAppend(uid, epoch, from, prevOffset, prevEpoch, batch, leaderHighWatermark, nowMs);
        }
    }

    /// Replica `from` holds every record of the owner's log up to and including `durableOffset` durably, under `epoch`; -1 when it holds none. The
    /// offset is the aligned one [AckTracker#acked] defines, never the replica's bare log length: the owner cannot tell the two apart.
    record ReplicaAck(StreamUid uid, OwnerEpoch epoch, StorageId from, long durableOffset, long nowMs) implements PartitionEvent {
        public static ReplicaAck replicaAck(StreamUid uid,
                                            OwnerEpoch epoch,
                                            StorageId from,
                                            long durableOffset,
                                            long nowMs) {
            return new ReplicaAck(uid, epoch, from, durableOffset, nowMs);
        }
    }

    /// The answer to the fetch that asked for the records from `fromOffset` on. The first of `records` lies above it if the owner no longer
    /// holds the records between; `records` is empty if the owner holds none from there on. The transport takes `fromOffset` from the request it
    /// answers, so that an answer to an earlier request is told apart.
    record RangeFetched(StreamUid uid,
                        OwnerEpoch epoch,
                        StorageId from,
                        long fromOffset,
                        List<StoredRecord> records,
                        long leaderHighWatermark,
                        long nowMs) implements PartitionEvent {
        public RangeFetched {
            records = List.copyOf(records);
        }

        public static RangeFetched rangeFetched(StreamUid uid,
                                                OwnerEpoch epoch,
                                                StorageId from,
                                                long fromOffset,
                                                List<StoredRecord> records,
                                                long leaderHighWatermark,
                                                long nowMs) {
            return new RangeFetched(uid, epoch, from, fromOffset, records, leaderHighWatermark, nowMs);
        }
    }

    /// Candidate `from` asks this replica to refuse every epoch below `targetEpoch`.
    record FenceProbed(StreamUid uid, OwnerEpoch targetEpoch, StorageId from, long nowMs) implements PartitionEvent {
        public static FenceProbed fenceProbed(StreamUid uid, OwnerEpoch targetEpoch, StorageId from, long nowMs) {
            return new FenceProbed(uid, targetEpoch, from, nowMs);
        }
    }

    /// Replica `from` recorded the fence of `targetEpoch` and reported its log. Silence produces no event.
    record ProbeReplied(StreamUid uid, OwnerEpoch targetEpoch, StorageId from, ProbeReply reply, long nowMs) implements PartitionEvent {
        public static ProbeReplied probeReplied(StreamUid uid,
                                                OwnerEpoch targetEpoch,
                                                StorageId from,
                                                ProbeReply reply,
                                                long nowMs) {
            return new ProbeReplied(uid, targetEpoch, from, reply, nowMs);
        }
    }

    /// This node's lease now runs to `leaseExpiresAtMs`. Delivered only after every metadata value committed before the renewal was applied here:
    /// an owner appointed while the lease had lapsed must be known before the lease counts again. The step cannot check this.
    record LeaseRenewed(long leaseExpiresAtMs, long nowMs) implements PartitionEvent {
        public static LeaseRenewed leaseRenewed(long leaseExpiresAtMs, long nowMs) {
            return new LeaseRenewed(leaseExpiresAtMs, nowMs);
        }
    }

    /// This node's lease ran out by the holder's clock. It ends admission, not ownership.
    record LeaseExpired(long nowMs) implements PartitionEvent {
        public static LeaseExpired leaseExpired(long nowMs) {
            return new LeaseExpired(nowMs);
        }
    }

    /// The local log ends below what this copy promised: the copy is lost and must be rebuilt.
    record LogDamaged(long nowMs) implements PartitionEvent {
        public static LogDamaged logDamaged(long nowMs) {
            return new LogDamaged(nowMs);
        }
    }

    /// Time passed: parked appends may have reached their deadline, a replica its lag timeout.
    record Ticked(long nowMs) implements PartitionEvent {
        public static Ticked ticked(long nowMs) {
            return new Ticked(nowMs);
        }
    }
}
