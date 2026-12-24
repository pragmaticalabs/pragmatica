// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.rpc;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import org.pragmatica.aether.slice.kvstore.KvstoreCodecsSlice;
import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamCodecsSlice;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.consensus.ConsensusCodecs;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.serialization.SystemTags;

import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;


/// The generated codecs are positional, so a component written but not read, or two same-typed components swapped,
/// desynchronises the message. Each round trip is whole-record equality with a distinct value in every component, and
/// every optional component is exercised both present and absent.
class StreamRpcCodecTest {
    private static final SliceCodec CODEC = SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(), codecs());

    private static final NodeId SENDER = new NodeId("node-1");
    private static final StreamUid UID = StreamUid.streamUid(11L, 12L);
    private static final OwnerEpoch EPOCH = OwnerEpoch.ownerEpoch(3L, 4L).unwrap();
    private static final OwnerEpoch PREVIOUS_EPOCH = OwnerEpoch.ownerEpoch(2L, 7L).unwrap();
    private static final StorageId VOLUME = StorageId.storageId("0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b").unwrap();

    private static final WireRecord FIRST = WireRecord.wireRecord(41L, PREVIOUS_EPOCH, 1_000L, new byte[]{1, 2});

    private static final WireRecord SECOND = WireRecord.wireRecord(42L, EPOCH, 1_001L, new byte[]{});

    private static final ForwardRefusal NOT_OWNER = ForwardRefusal.forwardRefusal(ForwardRefusal.Kind.NOT_OWNER,
                                                                                  "moved",
                                                                                  some(VOLUME));

    private static final ForwardRefusal NO_HINT = ForwardRefusal.forwardRefusal(ForwardRefusal.Kind.RETRYABLE,
                                                                                "not yet",
                                                                                none());

    private static List<SliceCodec.TypeCodec<?>> codecs() {
        var codecs = new ArrayList<SliceCodec.TypeCodec<?>>(RpcCodecsStream.CODECS);

        codecs.addAll(StreamCodecsSlice.CODECS);
        codecs.addAll(KvstoreCodecsSlice.CODECS);
        codecs.addAll(ConsensusCodecs.CODECS);

        return codecs;
    }

    @Test
    void replicateAppend_roundTrips_withRecordsAndWithout() {
        assertRoundTrip(StreamRpc.ReplicateAppend.replicateAppend(SENDER,
                                                                  UID,
                                                                  5,
                                                                  EPOCH,
                                                                  40L,
                                                                  PREVIOUS_EPOCH,
                                                                  39L,
                                                                  List.of(FIRST, SECOND)));
        assertRoundTrip(StreamRpc.ReplicateAppend.replicateAppend(SENDER, UID, 5, EPOCH, 0L, EPOCH, 0L, List.of()));
    }

    @Test
    void replicateAck_roundTrips_inEveryMismatchState() {
        assertRoundTrip(replicateAck(none()));
        assertRoundTrip(replicateAck(some(MismatchHint.mismatchHint(17L, some(PREVIOUS_EPOCH)))));
        assertRoundTrip(replicateAck(some(MismatchHint.mismatchHint(0L, none()))));
    }

    @Test
    void fetchRange_roundTrips() {
        assertRoundTrip(StreamRpc.FetchRange.fetchRange(SENDER, UID, 5, EPOCH, 43L, 65_536));
    }

    @Test
    void fetchRangeResponse_roundTrips_inBothTruncationStates() {
        assertRoundTrip(StreamRpc.FetchRangeResponse.fetchRangeResponse(SENDER,
                                                                        UID,
                                                                        5,
                                                                        EPOCH,
                                                                        List.of(FIRST, SECOND),
                                                                        42L,
                                                                        true));
        assertRoundTrip(StreamRpc.FetchRangeResponse.fetchRangeResponse(SENDER, UID, 5, EPOCH, List.of(), 42L, false));
    }

    @Test
    void fenceProbe_roundTrips_andItsOwnerEpochIsTheTarget() {
        var probe = StreamRpc.FenceProbe.fenceProbe(SENDER, UID, 5, EPOCH, true);

        assertRoundTrip(probe);
        assertRoundTrip(StreamRpc.FenceProbe.fenceProbe(SENDER, UID, 5, EPOCH, false));
        assertThat(probe.ownerEpoch()).isEqualTo(EPOCH);
    }

    @Test
    void fenceProbeResponse_roundTrips_inBothLastEpochStates() {
        assertRoundTrip(fenceProbeResponse(some(PREVIOUS_EPOCH), true));
        assertRoundTrip(fenceProbeResponse(none(), false));
        assertThat(fenceProbeResponse(none(), false).ownerEpoch()).isEqualTo(EPOCH);
    }

    @Test
    void forwardAppend_roundTrips_inBothWriterStates() {
        assertRoundTrip(StreamForwardRpc.ForwardAppend.forwardAppend(SENDER,
                                                                     "c-1",
                                                                     UID,
                                                                     5,
                                                                     new byte[]{9, 8},
                                                                     1_000L,
                                                                     true));
        assertRoundTrip(StreamForwardRpc.ForwardAppend.forwardAppend(SENDER, "c-2", UID, 5, new byte[]{}, 1_000L, false));
    }

    @Test
    void forwardAppendReply_roundTrips_appendedAndRefused() {
        assertRoundTrip(StreamForwardRpc.ForwardAppendReply.forwardAppendReply(SENDER, "c-1", 44L));
        assertRoundTrip(StreamForwardRpc.ForwardAppendReply.forwardAppendReply(SENDER, "c-2", NOT_OWNER));
        assertRoundTrip(StreamForwardRpc.ForwardAppendReply.forwardAppendReply(SENDER, "c-3", NO_HINT));
    }

    @Test
    void forwardRead_roundTrips_inBothConsistencyStates() {
        assertRoundTrip(StreamForwardRpc.ForwardRead.forwardRead(SENDER, "c-4", UID, 5, 43L, 100, 65_536, true));
        assertRoundTrip(StreamForwardRpc.ForwardRead.forwardRead(SENDER, "c-5", UID, 5, 43L, 100, 65_536, false));
    }

    @Test
    void forwardReadReply_roundTrips_servedAndRefused() {
        assertRoundTrip(StreamForwardRpc.ForwardReadReply.forwardReadReply(SENDER,
                                                                           "c-4",
                                                                           List.of(FIRST, SECOND),
                                                                           7L,
                                                                           42L,
                                                                           true));
        assertRoundTrip(StreamForwardRpc.ForwardReadReply.forwardReadReply(SENDER, "c-5", List.of(), 7L, 42L, false));
        assertRoundTrip(StreamForwardRpc.ForwardReadReply.forwardReadReply(SENDER, "c-6", NOT_OWNER));
    }

    @Test
    void forwardRefusal_roundTrips_forEveryKind() {
        Arrays.stream(ForwardRefusal.Kind.values())
              .map(kind -> ForwardRefusal.forwardRefusal(kind,
                                                         kind.name(),
                                                         none()))
              .forEach(StreamRpcCodecTest::assertRefusalRoundTrips);
    }

    @Test
    void forwardReadReply_carriesTheEarliestRetainedOffset_whenTheCursorExpired() {
        var expired = ForwardRefusal.forwardRefusal(ForwardRefusal.Kind.CURSOR_EXPIRED, "trimmed", none());
        var reply = StreamForwardRpc.ForwardReadReply.forwardReadReply(SENDER, "c-8", expired, 17L);

        assertThat(reply.earliestOffset()).isEqualTo(17L);
        assertRoundTrip(reply);
    }

    @Test
    void everyWireType_isPinnedInsideTheStreamsReservation() {
        Stream.concat(Stream.of(StreamRpc.class.getPermittedSubclasses()),
                      Stream.concat(Stream.of(StreamForwardRpc.class.getPermittedSubclasses()),
                                    Stream.of(WireRecord.class,
                                              MismatchHint.class,
                                              ForwardRefusal.class,
                                              ForwardRefusal.Kind.class)))
              .forEach(StreamRpcCodecTest::assertPinned);
    }

    private static void assertPinned(Class<?> type) {
        assertThat(SystemTags.TAGS).containsKey(type.getCanonicalName());
        assertThat(SystemTags.TAGS.get(type.getCanonicalName())).isBetween(3170, 3239);
    }

    private static void assertRefusalRoundTrips(ForwardRefusal refusal) {
        var read = StreamForwardRpc.ForwardReadReply.forwardReadReply(SENDER, "c-9", refusal, 23L);

        assertThat(read.earliestOffset()).isEqualTo(23L);
        assertRoundTrip(read);
        assertRoundTrip(StreamForwardRpc.ForwardAppendReply.forwardAppendReply(SENDER, "c-7", refusal));
    }

    private static StreamRpc.ReplicateAck replicateAck(Option<MismatchHint> mismatch) {
        return StreamRpc.ReplicateAck.replicateAck(SENDER, UID, 5, EPOCH, VOLUME, 40L, mismatch);
    }

    private static StreamRpc.FenceProbeResponse fenceProbeResponse(Option<OwnerEpoch> lastEpoch, boolean fenced) {
        return StreamRpc.FenceProbeResponse.fenceProbeResponse(SENDER, UID, 5, EPOCH, VOLUME, 40L, lastEpoch, fenced);
    }

    private static <T> void assertRoundTrip(T original) {
        var buffer = Unpooled.buffer();

        CODEC.write(buffer, original);
        T decoded = CODEC.read(buffer);

        assertThat(decoded).isEqualTo(original);
        assertThat(buffer.readableBytes()).isZero();
    }
}
