// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.rpc;

import java.util.List;

import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.StreamType;
import org.pragmatica.serialization.Codec;


/// The replication messages of one stream partition. Every message names the stream, the partition and the owner epoch
/// it belongs to, so the receiver can drop a message of another stream life or of a stale epoch before acting on it.
@Codec
public sealed interface StreamRpc extends ProtocolMessage {
    StreamUid streamUid();
    int partition();
    OwnerEpoch ownerEpoch();

    @Override
    default StreamType streamType() {
        return StreamType.FORWARD;
    }

    /// The owner appends `batch` after the record at `prevOffset`, which was written under `prevEpoch`.
    record ReplicateAppend(NodeId sender,
                           StreamUid streamUid,
                           int partition,
                           OwnerEpoch ownerEpoch,
                           long prevOffset,
                           OwnerEpoch prevEpoch,
                           long leaderHighWatermark,
                           List<WireRecord> batch) implements StreamRpc {
        public ReplicateAppend {
            batch = List.copyOf(batch);
        }

        public static ReplicateAppend replicateAppend(NodeId sender,
                                                      StreamUid streamUid,
                                                      int partition,
                                                      OwnerEpoch ownerEpoch,
                                                      long prevOffset,
                                                      OwnerEpoch prevEpoch,
                                                      long leaderHighWatermark,
                                                      List<WireRecord> batch) {
            return new ReplicateAppend(sender,
                                       streamUid,
                                       partition,
                                       ownerEpoch,
                                       prevOffset,
                                       prevEpoch,
                                       leaderHighWatermark,
                                       batch);
        }
    }

    /// The replica on volume `from` reports the aligned durable offset acked in the current epoch after alignment. `mismatch` is present when
    /// it refused the append because its log does not continue from the append's previous record.
    record ReplicateAck(NodeId sender,
                        StreamUid streamUid,
                        int partition,
                        OwnerEpoch ownerEpoch,
                        StorageId from,
                        long durableOffset,
                        Option<MismatchHint> mismatch) implements StreamRpc {
        public static ReplicateAck replicateAck(NodeId sender,
                                                StreamUid streamUid,
                                                int partition,
                                                OwnerEpoch ownerEpoch,
                                                StorageId from,
                                                long durableOffset,
                                                Option<MismatchHint> mismatch) {
            return new ReplicateAck(sender, streamUid, partition, ownerEpoch, from, durableOffset, mismatch);
        }
    }

    /// Asks for the records starting at `fromOffset`, at most `maxBytes` of them.
    record FetchRange(NodeId sender,
                      StreamUid streamUid,
                      int partition,
                      OwnerEpoch ownerEpoch,
                      long fromOffset,
                      int maxBytes) implements StreamRpc {
        public static FetchRange fetchRange(NodeId sender,
                                            StreamUid streamUid,
                                            int partition,
                                            OwnerEpoch ownerEpoch,
                                            long fromOffset,
                                            int maxBytes) {
            return new FetchRange(sender, streamUid, partition, ownerEpoch, fromOffset, maxBytes);
        }
    }

    /// The answer to [FetchRange]. `truncated` is true when more records remain after `batch`.
    record FetchRangeResponse(NodeId sender,
                              StreamUid streamUid,
                              int partition,
                              OwnerEpoch ownerEpoch,
                              List<WireRecord> batch,
                              long leaderHighWatermark,
                              boolean truncated) implements StreamRpc {
        public FetchRangeResponse {
            batch = List.copyOf(batch);
        }

        public static FetchRangeResponse fetchRangeResponse(NodeId sender,
                                                            StreamUid streamUid,
                                                            int partition,
                                                            OwnerEpoch ownerEpoch,
                                                            List<WireRecord> batch,
                                                            long leaderHighWatermark,
                                                            boolean truncated) {
            return new FetchRangeResponse(sender,
                                          streamUid,
                                          partition,
                                          ownerEpoch,
                                          batch,
                                          leaderHighWatermark,
                                          truncated);
        }
    }

    /// Asks a replica for its log position under `targetEpoch`. With `fenceOnly` the sender needs the fence, not the position.
    record FenceProbe(NodeId sender, StreamUid streamUid, int partition, OwnerEpoch targetEpoch, boolean fenceOnly) implements StreamRpc {
        public static FenceProbe fenceProbe(NodeId sender,
                                            StreamUid streamUid,
                                            int partition,
                                            OwnerEpoch targetEpoch,
                                            boolean fenceOnly) {
            return new FenceProbe(sender, streamUid, partition, targetEpoch, fenceOnly);
        }

        @Override
        public OwnerEpoch ownerEpoch() {
            return targetEpoch;
        }
    }

    /// The answer to [FenceProbe]. `lastEpoch` is empty when the replica's log holds no record.
    record FenceProbeResponse(NodeId sender,
                              StreamUid streamUid,
                              int partition,
                              OwnerEpoch targetEpoch,
                              StorageId from,
                              long durableOffset,
                              Option<OwnerEpoch> lastEpoch,
                              boolean fenced) implements StreamRpc {
        public static FenceProbeResponse fenceProbeResponse(NodeId sender,
                                                            StreamUid streamUid,
                                                            int partition,
                                                            OwnerEpoch targetEpoch,
                                                            StorageId from,
                                                            long durableOffset,
                                                            Option<OwnerEpoch> lastEpoch,
                                                            boolean fenced) {
            return new FenceProbeResponse(sender,
                                          streamUid,
                                          partition,
                                          targetEpoch,
                                          from,
                                          durableOffset,
                                          lastEpoch,
                                          fenced);
        }

        @Override
        public OwnerEpoch ownerEpoch() {
            return targetEpoch;
        }
    }
}
