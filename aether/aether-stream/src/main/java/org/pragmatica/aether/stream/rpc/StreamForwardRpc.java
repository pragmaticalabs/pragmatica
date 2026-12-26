// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.rpc;

import java.util.Arrays;
import java.util.List;

import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.StreamType;
import org.pragmatica.serialization.Codec;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// The requests a node forwards to a partition's owner and the owner's replies. `correlationId` pairs a reply with its request.
@Codec
public sealed interface StreamForwardRpc extends ProtocolMessage {
    String correlationId();

    @Override
    default StreamType streamType() {
        return StreamType.FORWARD;
    }

    /// One record to append. `systemWriter` is set only by the sending node's own system publisher: the owner appends a
    /// forwarded write to a `system:` stream only when it is set.
    record ForwardAppend(NodeId sender,
                         String correlationId,
                         StreamUid streamUid,
                         int partition,
                         byte[] payload,
                         long timestamp,
                         boolean systemWriter) implements StreamForwardRpc {
        public ForwardAppend {
            payload = payload.clone();
        }

        public static ForwardAppend forwardAppend(NodeId sender,
                                                  String correlationId,
                                                  StreamUid streamUid,
                                                  int partition,
                                                  byte[] payload,
                                                  long timestamp,
                                                  boolean systemWriter) {
            return new ForwardAppend(sender, correlationId, streamUid, partition, payload, timestamp, systemWriter);
        }

        @Override
        public byte[] payload() {
            return payload.clone();
        }

        @Override
        public boolean equals(Object obj) {
            return obj instanceof ForwardAppend other
                   && partition == other.partition
                   && timestamp == other.timestamp
                   && systemWriter == other.systemWriter
                   && sender.equals(other.sender)
                   && correlationId.equals(other.correlationId)
                   && streamUid.equals(other.streamUid)
                   && Arrays.equals(payload, other.payload);
        }

        @Override
        public int hashCode() {
            int result = sender.hashCode();

            result = 31 * result + correlationId.hashCode();
            result = 31 * result + streamUid.hashCode();
            result = 31 * result + Integer.hashCode(partition);
            result = 31 * result + Arrays.hashCode(payload);
            result = 31 * result + Long.hashCode(timestamp);
            result = 31 * result + Boolean.hashCode(systemWriter);

            return result;
        }
    }

    /// The answer to [ForwardAppend]: the appended record's `offset`, or the `refusal`.
    record ForwardAppendReply(NodeId sender,
                              String correlationId,
                              Option<Long> offset,
                              Option<ForwardRefusal> refusal) implements StreamForwardRpc {
        public static ForwardAppendReply forwardAppendReply(NodeId sender, String correlationId, long offset) {
            return new ForwardAppendReply(sender, correlationId, some(offset), none());
        }

        public static ForwardAppendReply forwardAppendReply(NodeId sender,
                                                            String correlationId,
                                                            ForwardRefusal refusal) {
            return new ForwardAppendReply(sender, correlationId, none(), some(refusal));
        }
    }

    /// A read of at most `maxRecords` records and `maxBytes` bytes from `fromOffset`. `linearizable` marks a read the
    /// receiver may serve only as the proven owner.
    record ForwardRead(NodeId sender,
                       String correlationId,
                       StreamUid streamUid,
                       int partition,
                       long fromOffset,
                       int maxRecords,
                       int maxBytes,
                       boolean linearizable) implements StreamForwardRpc {
        public static ForwardRead forwardRead(NodeId sender,
                                              String correlationId,
                                              StreamUid streamUid,
                                              int partition,
                                              long fromOffset,
                                              int maxRecords,
                                              int maxBytes,
                                              boolean linearizable) {
            return new ForwardRead(sender,
                                   correlationId,
                                   streamUid,
                                   partition,
                                   fromOffset,
                                   maxRecords,
                                   maxBytes,
                                   linearizable);
        }
    }

    /// The answer to [ForwardRead]. `earliestOffset` and `highWatermark` bound what the serving node holds for readers,
    /// and `truncated` is true when more records remain. All of them are meaningless when `refusal` is present, except
    /// `earliestOffset` on a [ForwardRefusal.Kind#CURSOR_EXPIRED] refusal: it is the earliest retained offset, so that
    /// refusal is built with the factory that takes it.
    record ForwardReadReply(NodeId sender,
                            String correlationId,
                            List<WireRecord> records,
                            long earliestOffset,
                            long highWatermark,
                            boolean truncated,
                            Option<ForwardRefusal> refusal) implements StreamForwardRpc {
        public ForwardReadReply {
            records = List.copyOf(records);
        }

        public static ForwardReadReply forwardReadReply(NodeId sender,
                                                        String correlationId,
                                                        List<WireRecord> records,
                                                        long earliestOffset,
                                                        long highWatermark,
                                                        boolean truncated) {
            return new ForwardReadReply(sender, correlationId, records, earliestOffset, highWatermark, truncated, none());
        }

        public static ForwardReadReply forwardReadReply(NodeId sender, String correlationId, ForwardRefusal refusal) {
            return forwardReadReply(sender, correlationId, refusal, 0L);
        }

        public static ForwardReadReply forwardReadReply(NodeId sender,
                                                        String correlationId,
                                                        ForwardRefusal refusal,
                                                        long earliestOffset) {
            return new ForwardReadReply(sender, correlationId, List.of(), earliestOffset, 0L, false, some(refusal));
        }
    }
}
