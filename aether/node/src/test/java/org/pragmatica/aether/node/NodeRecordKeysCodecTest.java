// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.HashMap;

import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.QuorumHeartbeatKey;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SystemTags;

import static org.assertj.core.api.Assertions.assertThat;

/// Membership Wave 1, lane L2: the node record key and the quorum heartbeat key cross consensus (the first inside a leader transaction, the
/// second once L9 writes it), so each needs a pinned tag (3145, 3146 of the membership block 3130..3169) and a lossless binary round trip
/// through the node codec.
class NodeRecordKeysCodecTest {
    private static final String RECORD_KEY = "org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey";
    private static final String HEARTBEAT_KEY = "org.pragmatica.aether.slice.kvstore.AetherKey.QuorumHeartbeatKey";
    private static final NodeId NODE = NodeId.nodeId("core-7").unwrap();

    @Test
    void keys_haveTheirAssignedSystemTags() {
        assertThat(SystemTags.tagFor(RECORD_KEY)).isEqualTo(3145);
        assertThat(SystemTags.tagFor(HEARTBEAT_KEY)).isEqualTo(3146);
    }

    @Test
    void keys_areRegisteredInTheNodeCodecUnderTheirPins() {
        var tagsByName = new HashMap<String, Integer>();

        NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs())
                  .registeredTypes()
                  .forEach((type, codec) -> tagsByName.put(type.getCanonicalName(), codec.tag()));

        assertThat(tagsByName.get(RECORD_KEY)).isEqualTo(3145);
        assertThat(tagsByName.get(HEARTBEAT_KEY)).isEqualTo(3146);
    }

    @Test
    void nodeRecordKey_roundTrips() {
        roundTrip(NodeRecordKey.nodeRecordKey(NODE));
    }

    @Test
    void quorumHeartbeatKey_roundTrips() {
        roundTrip(QuorumHeartbeatKey.INSTANCE);
    }

    private static void roundTrip(AetherKey key) {
        var codec = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());
        var first = Unpooled.buffer();

        codec.write(first, key);
        var encoded = ByteBufUtil.getBytes(first);
        AetherKey decoded = codec.read(first);
        var second = Unpooled.buffer();

        codec.write(second, decoded);

        assertThat(decoded).isEqualTo(key);
        assertThat(ByteBufUtil.getBytes(second)).isEqualTo(encoded);
        assertThat(first.readableBytes()).as("bytes left after decoding").isZero();
    }
}
