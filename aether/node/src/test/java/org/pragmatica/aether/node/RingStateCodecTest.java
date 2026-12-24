// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.HashMap;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherKey.RingStateKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.RingStateValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.RingFence;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.CommunityId;
import org.pragmatica.dht.api.RingId;
import org.pragmatica.lang.Option;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SystemTags;

import static org.assertj.core.api.Assertions.assertThat;

/// Membership Wave 1, lane L5b1 (A-6): the per-ring state key, its value and the push-lease fence cross consensus inside a leader
/// transaction (lane L5b2 writes them), so each needs a pinned tag (3147..3149 of the membership block 3130..3169) and a lossless binary
/// round trip through the node codec. GLOBAL's `ringEpoch` is absent on the wire, never zero (C-L5B-3 am.1).
class RingStateCodecTest {
    private static final String KV = "org.pragmatica.aether.slice.kvstore.";
    private static final RingId GLOBAL = RingId.Global.global();
    private static final RingId COMMUNITY = RingId.Community.community(CommunityId.communityId("eu-west"));
    private static final RingFence FENCE = RingFence.ringFence(NodeId.nodeId("core-7").unwrap(), BootToken.bootToken(42L), 3L);

    @Test
    void everyType_hasItsAssignedSystemTag() {
        assertThat(SystemTags.tagFor(KV + "AetherKey.RingStateKey")).isEqualTo(3147);
        assertThat(SystemTags.tagFor(KV + "AetherValue.RingStateValue")).isEqualTo(3148);
        assertThat(SystemTags.tagFor(KV + "RingFence")).isEqualTo(3149);
    }

    @Test
    void everyType_isRegisteredInTheNodeCodecUnderItsPin() {
        var tagsByName = new HashMap<String, Integer>();

        NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs())
                  .registeredTypes()
                  .forEach((type, codec) -> tagsByName.put(type.getCanonicalName(), codec.tag()));

        assertThat(tagsByName).containsEntry(KV + "AetherKey.RingStateKey", 3147)
                              .containsEntry(KV + "AetherValue.RingStateValue", 3148)
                              .containsEntry(KV + "RingFence", 3149);
    }

    @Test
    void ringStateKey_roundTrips_forGlobalAndCommunityRings() {
        roundTrip(RingStateKey.ringStateKey(GLOBAL));
        roundTrip(RingStateKey.ringStateKey(COMMUNITY));
    }

    @Test
    void ringFence_roundTrips() {
        roundTrip(FENCE);
    }

    @Test
    void globalValue_withoutFence_roundTrips() {
        roundTrip(RingStateValue.ringStateValue(GLOBAL, Option.none(), 4L, Option.none()).unwrap());
    }

    @Test
    void globalValue_withFence_roundTrips() {
        roundTrip(RingStateValue.ringStateValue(GLOBAL, Option.none(), 4L, Option.some(FENCE)).unwrap());
    }

    /// The wire still carries an epoch-bearing value (Wave 4's governor-side ring state). The factory refuses every community ring in core
    /// KV (C-L5B-5), so these values are built with the canonical constructor: the codec layout is under test, not the writer.
    @Test
    void epochBearingValue_withoutFence_roundTrips() {
        roundTrip(new RingStateValue(Option.some(9L), 4L, Option.none()));
    }

    @Test
    void epochBearingValue_withFence_roundTrips() {
        roundTrip(new RingStateValue(Option.some(9L), 4L, Option.some(FENCE)));
    }

    @Test
    void globalValue_absentRingEpoch_isShorterOnTheWireThanAnyPresentOne() {
        var absent = encode(RingStateValue.ringStateValue(GLOBAL, Option.none(), 4L, Option.none()).unwrap());
        var zero = encode(new RingStateValue(Option.some(0L), 4L, Option.none()));

        assertThat(absent).as("absent is not zero on the wire").isNotEqualTo(zero);
        assertThat(absent.length).isLessThan(zero.length);
    }

    private static byte[] encode(Object value) {
        var codec = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());
        var buffer = Unpooled.buffer();

        codec.write(buffer, value);

        return ByteBufUtil.getBytes(buffer);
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
