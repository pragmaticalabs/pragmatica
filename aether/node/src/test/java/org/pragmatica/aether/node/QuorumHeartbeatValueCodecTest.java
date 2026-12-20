// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.HashMap;
import java.util.Set;

import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.QuorumHeartbeatValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SystemTags;

import static org.assertj.core.api.Assertions.assertThat;

/// Membership Wave 1, lane L9: the quorum heartbeat value crosses consensus inside the leader's membership transaction, so it
/// needs a pinned tag (3151 of the membership block 3130..3169) and a lossless binary round trip through the node codec,
/// ballots kept apart from voters (a minority heartbeat must decode as a minority).
class QuorumHeartbeatValueCodecTest {
    private static final String HEARTBEAT_VALUE = "org.pragmatica.aether.slice.kvstore.AetherValue.QuorumHeartbeatValue";
    private static final NodeId A = NodeId.nodeId("core-1").unwrap();
    private static final NodeId B = NodeId.nodeId("core-2").unwrap();
    private static final NodeId C = NodeId.nodeId("core-3").unwrap();

    @Test
    void value_hasItsAssignedSystemTag_andIsRegisteredInTheNodeCodecUnderIt() {
        var tagsByName = new HashMap<String, Integer>();

        NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs())
                  .registeredTypes()
                  .forEach((type, codec) -> tagsByName.put(type.getCanonicalName(), codec.tag()));

        assertThat(SystemTags.tagFor(HEARTBEAT_VALUE)).isEqualTo(3151);
        assertThat(tagsByName.get(HEARTBEAT_VALUE)).isEqualTo(3151);
    }

    @Test
    void majorityHeartbeat_roundTrips() {
        roundTrip(QuorumHeartbeatValue.quorumHeartbeatValue(7L, Set.of(A, B, C), Set.of(A, B, C)));
    }

    @Test
    void minorityHeartbeat_roundTrips_withItsBallotsApartFromItsVoters() {
        roundTrip(QuorumHeartbeatValue.quorumHeartbeatValue(8L, Set.of(A, B, C), Set.of(A)));
    }

    private static void roundTrip(QuorumHeartbeatValue value) {
        var codec = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());
        var first = Unpooled.buffer();

        codec.write(first, value);
        AetherValue decoded = codec.read(first);

        // Equality, not byte identity: a Set's encoding follows its iteration order, which a decoded copy need not share.
        // The CAS that reads the committed value compares by equality.
        assertThat(decoded).isEqualTo(value);
        assertThat(first.readableBytes()).as("bytes left after decoding").isZero();
    }
}
