// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.HashMap;
import java.util.List;
import java.util.Set;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.CommunityId;
import org.pragmatica.dht.api.DelSeq;
import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.dht.api.RingId;
import org.pragmatica.dht.api.RingVersion;
import org.pragmatica.dht.api.RingView;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SystemTags;

import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// DHT Wave 1 D1: integrations/dht-api's ring types cross the wire, so each needs its assigned tag (3240..3246, the dht-w1
/// reservation) and a lossless binary round trip through the node codec.
class DhtApiCodecTest {
    private static final String DHT = "org.pragmatica.dht.api.";
    private static final NodeId FIRST = NodeId.nodeId("member-1").unwrap();
    private static final NodeId SECOND = NodeId.nodeId("member-2").unwrap();

    private static final List<Object> EVERY_PART = List.of(RingId.Global.global(),
                                                           RingId.Community.community(CommunityId.communityId("community-1")),
                                                           CommunityId.communityId(""),
                                                           GcStamp.gcStamp(Long.MIN_VALUE, Long.MAX_VALUE),
                                                           DelSeq.delSeq(0L, 1L),
                                                           RingVersion.ringVersion(3L, Long.MAX_VALUE),
                                                           RingView.ringView(RingId.Global.global(),
                                                                             2L,
                                                                             7L,
                                                                             1L,
                                                                             3,
                                                                             2,
                                                                             Set.of(FIRST),
                                                                             Set.of()),
                                                           RingView.ringView(RingId.Community.community(CommunityId.communityId("c-9")),
                                                                             Long.MAX_VALUE,
                                                                             0L,
                                                                             Long.MIN_VALUE,
                                                                             Integer.MAX_VALUE,
                                                                             Integer.MIN_VALUE,
                                                                             Set.of(),
                                                                             Set.of(SECOND)));

    @Test
    void everyType_hasItsAssignedSystemTag() {
        assertThat(SystemTags.tagFor(DHT + "RingId.Global")).isEqualTo(3240);
        assertThat(SystemTags.tagFor(DHT + "RingId.Community")).isEqualTo(3241);
        assertThat(SystemTags.tagFor(DHT + "CommunityId")).isEqualTo(3242);
        assertThat(SystemTags.tagFor(DHT + "GcStamp")).isEqualTo(3243);
        assertThat(SystemTags.tagFor(DHT + "DelSeq")).isEqualTo(3244);
        assertThat(SystemTags.tagFor(DHT + "RingVersion")).isEqualTo(3245);
        assertThat(SystemTags.tagFor(DHT + "RingView")).isEqualTo(3246);
    }

    @Test
    void everyType_isRegisteredInTheNodeCodecUnderItsPin() {
        var tagsByName = new HashMap<String, Integer>();

        NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs())
                  .registeredTypes()
                  .forEach((type, codec) -> tagsByName.put(type.getCanonicalName(),
                                                           codec.tag()));
        assertThat(tagsByName).containsEntry(DHT + "RingId.Global", 3240)
                  .containsEntry(DHT + "RingId.Community", 3241)
                  .containsEntry(DHT + "CommunityId", 3242)
                  .containsEntry(DHT + "GcStamp", 3243)
                  .containsEntry(DHT + "DelSeq", 3244)
                  .containsEntry(DHT + "RingVersion", 3245)
                  .containsEntry(DHT + "RingView", 3246);
    }

    @Test
    void everyPart_roundTripsLosslessly() {
        EVERY_PART.forEach(DhtApiCodecTest::roundTrip);
    }

    /// A set's encoding follows its iteration order, which is not stable across two equal sets, so a view with several
    /// members is held to value equality only; the single-member views above pin the bytes.
    @Test
    void ringView_withSeveralMembers_decodesToAnEqualView() {
        var view = RingView.ringView(RingId.Global.global(),
                                     1L,
                                     1L,
                                     0L,
                                     3,
                                     2,
                                     Set.of(FIRST, SECOND),
                                     Set.of(FIRST, SECOND));
        var codec = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());
        var buffer = Unpooled.buffer();

        codec.write(buffer, view);
        Object decoded = codec.read(buffer);

        assertThat(decoded).isEqualTo(view);
        assertThat(buffer.readableBytes()).as("bytes left after decoding").isZero();
    }

    private static void roundTrip(Object value) {
        var codec = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());
        var first = Unpooled.buffer();

        codec.write(first, value);
        var encoded = ByteBufUtil.getBytes(first);
        Object decoded = codec.read(first);
        var second = Unpooled.buffer();

        codec.write(second, decoded);
        assertThat(decoded).isEqualTo(value);
        assertThat(ByteBufUtil.getBytes(second)).isEqualTo(encoded);
        assertThat(first.readableBytes()).as("bytes left after decoding").isZero();
    }
}
