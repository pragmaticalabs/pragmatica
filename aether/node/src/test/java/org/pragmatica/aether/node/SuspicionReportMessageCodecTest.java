// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.HashMap;
import java.util.Set;

import io.netty.buffer.Unpooled;
import io.netty.handler.codec.quic.QuicChannel;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.membership.committed.Input;
import org.pragmatica.aether.deployment.membership.committed.NodeReadyMessage;
import org.pragmatica.aether.deployment.membership.committed.SuspicionReportMessage;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.InboundMessageAuthority;
import org.pragmatica.consensus.net.quic.PeerState;
import org.pragmatica.consensus.net.quic.PeerState.OfferOutcome;
import org.pragmatica.consensus.net.quic.QuicPeerConnection;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SystemTags;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// A voter's suspicion report crosses the cluster network as a direct message, so it needs the pinned tag 3153 of the membership
/// block 3130..3169, registration in the node codec under that pin, and a lossless binary round trip. It is refused from a peer
/// that is not its sender, and it is never held for a peer without a live connection.
class SuspicionReportMessageCodecTest {
    private static final String FQCN = "org.pragmatica.aether.deployment.membership.committed.SuspicionReportMessage";
    private static final NodeId VOTER = NodeId.nodeId("core-1").unwrap();
    private static final NodeId PEER = NodeId.nodeId("core-2").unwrap();
    private static final Set<NodeId> SUSPECTED = Set.of(NodeId.nodeId("core-3").unwrap(), NodeId.nodeId("core-4").unwrap());
    private static final SuspicionReportMessage MESSAGE = SuspicionReportMessage.suspicionReportMessage(VOTER, 7L, SUSPECTED);

    @Test
    void suspicionReportMessage_hasItsAssignedSystemTag() {
        assertThat(SystemTags.tagFor(FQCN)).isEqualTo(3153);
    }

    @Test
    void suspicionReportMessage_isRegisteredInTheNodeCodecUnderItsPin() {
        var tagsByName = new HashMap<String, Integer>();

        NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs())
                  .registeredTypes()
                  .forEach((type, codec) -> tagsByName.put(type.getCanonicalName(), codec.tag()));

        assertThat(tagsByName).containsEntry(FQCN, 3153);
    }

    @Test
    void suspicionReportMessage_roundTrips_namingNodesAndNamingNobody() {
        assertThat(roundTrip(MESSAGE)).isEqualTo(MESSAGE);

        var empty = SuspicionReportMessage.suspicionReportMessage(VOTER, 8L, Set.of());

        assertThat(roundTrip(empty)).isEqualTo(empty);
    }

    /// Must-fail: one node cannot report for another, so it holds one vote in the leader's count and no more.
    @Test
    void suspicionReportMessage_claimingAnotherNode_isRefusedAtTheTransport() {
        assertThat(InboundMessageAuthority.isBound(PEER, MESSAGE, _ -> false)).as("a peer reporting for another node").isFalse();
        assertThat(InboundMessageAuthority.isBound(VOTER, MESSAGE, _ -> false)).as("the node reporting for itself").isTrue();
    }

    /// Failing input: a report offered while the peer's link is evicted. Held, it would be delivered on reattach and count from
    /// then. Control: an ordinary membership message is held in the same phase.
    @Test
    void report_isNotBufferedForAnEvictedPeer() {
        var channel = mock(QuicChannel.class);
        when(channel.isActive()).thenReturn(true);
        var peer = PeerState.peerState(PEER, 0L);

        peer.attach(QuicPeerConnection.quicPeerConnection(PEER, channel), 1L);
        peer.evict(2L);

        assertThat(peer.phase()).isEqualTo(PeerState.Phase.EVICTED);
        assertThat(peer.offerOutbound(MESSAGE)).isInstanceOf(OfferOutcome.NotBuffered.class);
        assertThat(peer.offerOutbound(NodeReadyMessage.nodeReadyMessage(Input.NodeReady.nodeReady(VOTER, 1L, 1L)))).as("control")
                  .isInstanceOf(OfferOutcome.Queued.class);
    }

    private static Object roundTrip(SuspicionReportMessage message) {
        var codec = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());
        var buffer = Unpooled.buffer();

        codec.write(buffer, message);
        Object decoded = codec.read(buffer);

        assertThat(buffer.readableBytes()).as("bytes left after decoding").isZero();

        return decoded;
    }
}
