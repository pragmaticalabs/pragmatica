/* Licensed under the Apache License, Version 2.0. */
package org.pragmatica.swim;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.swim.SwimMember.MemberState;
import org.pragmatica.swim.SwimMessage.Ack;
import org.pragmatica.swim.SwimMessage.MembershipUpdate;
import org.pragmatica.swim.SwimMessage.Ping;
import static org.assertj.core.api.Assertions.assertThat;

class SwimMembershipScopeTest {
    @Test
    void foreignGossipIsNotRetainedButPingStillReceivesAck() {
        var transport = new SwimProtocolTest.RecordingTransport();
        var listener = new SwimProtocolTest.RecordingListener();
        var self = new NodeId("self");
        var peer = new NodeId("community-peer");
        var sender = new NodeId("other-community");
        var address = new InetSocketAddress("127.0.0.1", 9000);
        var protocol = SwimTestProtocols.swimProtocol(SwimConfig.swimConfig(), transport, listener, self, address).unwrap();
        protocol.setMembershipEligibility(Set.of(peer)::contains);
        for (int index = 0; index < 10_000; index++) {
            var update = MembershipUpdate.membershipUpdate(new NodeId("foreign-" + index), MemberState.ALIVE, 1, address);
            protocol.onMessage(address, Ping.ping(sender, index, List.of(update)));
        }
        assertThat(protocol.members()).isEmpty();
        assertThat(transport.sentMessages).hasSize(10_000);
        protocol.addSeedMember(peer, address);
        assertThat(protocol.members().get(peer).state()).isEqualTo(MemberState.OBSERVED);
        protocol.setMembershipEligibility(_ -> false);
        assertThat(protocol.members()).isEmpty();
        assertThat(listener.left).isEmpty();
        assertThat(listener.faulty).isEmpty();
        protocol.setMembershipEligibility(Set.of(peer)::contains);
        protocol.addSeedMember(peer, address);
        assertThat(protocol.members().get(peer).state()).isEqualTo(MemberState.OBSERVED);
        assertThat(protocol.everSeenHealthyForTest(peer)).isFalse();
    }

    /// #4760: the health edge survives a scope change. Nothing is recorded for a peer outside the scope, so its first answer
    /// inside is an edge again, however often it was heard, or was healthy, before.
    @Test
    void peerHeardOutsideTheScope_isReportedHealthyAtItsFirstAnswerInside() {
        var transport = new SwimProtocolTest.RecordingTransport();
        var peer = new NodeId("governor");
        var address = new InetSocketAddress("127.0.0.1", 9000);
        var healthy = new CopyOnWriteArrayList<NodeId>();
        var protocol = SwimTestProtocols.swimProtocol(SwimConfig.swimConfig(), transport, new SwimProtocolTest.RecordingListener(),
                                                      new NodeId("self"), new InetSocketAddress("127.0.0.1", 9001)).unwrap();
        protocol.addObservationListener(observation -> recordHealthy(healthy, observation));

        protocol.setMembershipEligibility(_ -> false);
        protocol.onMessage(address, Ping.ping(peer, 1, List.of()));
        assertThat(healthy).isEmpty();

        protocol.setMembershipEligibility(Set.of(peer)::contains);
        answerProbe(protocol, transport, peer, address);
        assertThat(healthy).containsExactly(peer);

        protocol.setMembershipEligibility(_ -> false);
        protocol.setMembershipEligibility(Set.of(peer)::contains);
        answerProbe(protocol, transport, peer, address);
        assertThat(healthy).containsExactly(peer, peer);
    }

    private static void answerProbe(SwimProtocol protocol,
                                    SwimProtocolTest.RecordingTransport transport,
                                    NodeId peer,
                                    InetSocketAddress address) {
        transport.sentMessages.clear();
        protocol.addSeedMember(peer, address);
        protocol.probeRoundForTest();
        var sequence = transport.sentMessages.stream()
                                             .map(SwimProtocolTest.SentMessage::message)
                                             .filter(Ping.class::isInstance)
                                             .map(Ping.class::cast)
                                             .findFirst()
                                             .orElseThrow()
                                             .sequence();
        protocol.onMessage(address, Ack.ack(peer, sequence, List.of()));
    }

    private static void recordHealthy(List<NodeId> healthy, SwimObservation observation) {
        if (observation instanceof SwimObservation.HealthyObserved observed) {
            healthy.add(observed.peer());
        }
    }
}
