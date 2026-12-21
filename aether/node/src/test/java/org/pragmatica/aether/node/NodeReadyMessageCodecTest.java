// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.HashMap;

import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.membership.committed.Input;
import org.pragmatica.aether.deployment.membership.committed.NodeReadyMessage;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.InboundMessageAuthority;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SystemTags;

import static org.assertj.core.api.Assertions.assertThat;

/// Membership Wave 1, lane L7c (C-L5A-1): a node's NodeReady crosses the cluster network as a direct message, so it needs the
/// pinned tag 3152 of the membership block 3130..3169, registration in the node codec under that pin, and a lossless binary
/// round trip that keeps the core message it carries.
class NodeReadyMessageCodecTest {
    private static final String FQCN = "org.pragmatica.aether.deployment.membership.committed.NodeReadyMessage";
    private static final Input.NodeReady READY = Input.NodeReady.nodeReady(NodeId.nodeId("core-4").unwrap(), 0xB1L, 7L);
    private static final NodeReadyMessage MESSAGE = NodeReadyMessage.nodeReadyMessage(READY);

    @Test
    void nodeReadyMessage_hasItsAssignedSystemTag() {
        assertThat(SystemTags.tagFor(FQCN)).isEqualTo(3152);
    }

    @Test
    void nodeReadyMessage_isRegisteredInTheNodeCodecUnderItsPin() {
        var tagsByName = new HashMap<String, Integer>();

        NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs())
                  .registeredTypes()
                  .forEach((type, codec) -> tagsByName.put(type.getCanonicalName(), codec.tag()));

        assertThat(tagsByName).containsEntry(FQCN, 3152);
    }

    @Test
    void nodeReadyMessage_roundTrips_andCarriesTheCoreMessage() {
        var codec = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());
        var first = Unpooled.buffer();

        codec.write(first, MESSAGE);
        var encoded = ByteBufUtil.getBytes(first);
        Object decoded = codec.read(first);
        var second = Unpooled.buffer();

        codec.write(second, decoded);

        assertThat(decoded).isEqualTo(MESSAGE);
        assertThat(((NodeReadyMessage) decoded).nodeReady()).isEqualTo(READY);
        assertThat(((NodeReadyMessage) decoded).sender()).as("the reporting node is the authenticated sender")
                                                       .isEqualTo(READY.from());
        assertThat(ByteBufUtil.getBytes(second)).isEqualTo(encoded);
        assertThat(first.readableBytes()).as("bytes left after decoding").isZero();
    }

    /// Lane L7c, must-fail (Q2): a `NodeReady` whose `from` is not the node on the other end of the connection is refused at the
    /// transport (`QuicClusterNetwork.routeWired` drops what `InboundMessageAuthority.isBound` refuses), so one node cannot report
    /// another's life. The leader's step then reads the record of `from` only (`NodeLifecycle.handleNodeReady`).
    @Test
    void nodeReadyMessage_claimingAnotherNode_isRefusedAtTheTransport() {
        var otherPeer = NodeId.nodeId("core-5").unwrap();

        assertThat(InboundMessageAuthority.isBound(otherPeer, MESSAGE, _ -> false)).as("a peer reporting another node's life")
                                                                                 .isFalse();
        assertThat(InboundMessageAuthority.isBound(READY.from(), MESSAGE, _ -> false)).as("the node reporting its own life")
                                                                                    .isTrue();
    }
}
