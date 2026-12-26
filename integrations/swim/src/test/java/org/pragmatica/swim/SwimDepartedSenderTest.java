/* Licensed under the Apache License, Version 2.0. */
package org.pragmatica.swim;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.swim.SwimMember.MemberState;
import org.pragmatica.swim.SwimMessage.Announce;
import org.pragmatica.swim.SwimMessage.IdentityRefused;
import org.pragmatica.swim.SwimMessage.Ping;

import static org.assertj.core.api.Assertions.assertThat;

/// #4757: a core that drops a message because its sender is out of scope tells the sender it was removed, if and only if the sender's
/// committed record is departed. The answer makes the sender exit, so every other sender out of scope must get none.
class SwimDepartedSenderTest {
    private static final NodeId SELF = new NodeId("self");
    private static final NodeId PEER = new NodeId("peer");
    private static final NodeId DEPARTED = new NodeId("departed");
    private static final NodeId UNRECORDED = new NodeId("unrecorded");
    private static final InetSocketAddress ADDRESS = new InetSocketAddress("127.0.0.1", 9000);
    private static final InetSocketAddress SOURCE = new InetSocketAddress("127.0.0.1", 9001);

    private final SwimProtocolTest.RecordingTransport transport = new SwimProtocolTest.RecordingTransport();
    private SwimProtocol protocol;

    @BeforeEach
    void setUp() {
        protocol = SwimTestProtocols.swimProtocol(SwimConfig.swimConfig(),
                                                  transport,
                                                  new SwimProtocolTest.RecordingListener(),
                                                  SELF,
                                                  ADDRESS)
                                    .unwrap();
        protocol.setMembershipEligibility(Set.of(PEER)::contains);
        protocol.setDepartedRecords(Set.of(DEPARTED)::contains);
    }

    @Test
    void ping_fromASenderWithADepartedRecord_isAnsweredWithIdentityRefused() {
        protocol.onMessage(SOURCE, Ping.ping(DEPARTED, 1, List.of()));

        assertRefusedOnce(DEPARTED);
    }

    @Test
    void announce_fromASenderWithADepartedRecord_isAnsweredWithIdentityRefused() {
        protocol.onMessage(SOURCE, announce(DEPARTED));

        assertRefusedOnce(DEPARTED);
        assertThat(protocol.members()).as("the refused announcer is not admitted").isEmpty();
    }

    /// A worker of another community and a core this node merely lost sight of look the same here: out of scope, no departed record.
    @Test
    void senderOutOfScope_withoutADepartedRecord_getsNoRefusal() {
        protocol.onMessage(SOURCE, Ping.ping(UNRECORDED, 1, List.of()));
        protocol.onMessage(SOURCE, announce(UNRECORDED));

        assertThat(refusals()).isEmpty();
        assertThat(transport.sentMessages).as("control: the ping was handled and got its ack").hasSize(1);
    }

    @Test
    void senderDeadInTheView_withoutADepartedRecord_getsNoRefusal() {
        protocol.setMembershipEligibility(Set.of(PEER, UNRECORDED)::contains);
        protocol.addSeedMember(UNRECORDED, SOURCE);
        protocol.onMessage(ADDRESS,
                           Ping.ping(PEER,
                                     1,
                                     List.of(SwimMessage.MembershipUpdate.membershipUpdate(UNRECORDED,
                                                                                           MemberState.FAULTY,
                                                                                           1,
                                                                                           SOURCE))));
        protocol.setMembershipEligibility(Set.of(PEER)::contains);

        protocol.onMessage(SOURCE, Ping.ping(UNRECORDED, 2, List.of()));
        protocol.onMessage(SOURCE, announce(UNRECORDED));

        assertThat(refusals()).isEmpty();
    }

    /// The record alone is not a reason: the answer belongs to the drop, and a peer in scope is not dropped.
    @Test
    void senderInScope_getsNoRefusal() {
        protocol.setDepartedRecords(Set.of(PEER)::contains);

        protocol.onMessage(SOURCE, Ping.ping(PEER, 1, List.of()));

        assertThat(refusals()).isEmpty();
    }

    /// The default of a protocol whose node keeps no member records (a worker): nobody is told.
    @Test
    void withoutBoundRecords_nobodyIsRefused() {
        var unbound = SwimTestProtocols.swimProtocol(SwimConfig.swimConfig(),
                                                     transport,
                                                     new SwimProtocolTest.RecordingListener(),
                                                     SELF,
                                                     ADDRESS)
                                       .unwrap();

        unbound.setMembershipEligibility(Set.of(PEER)::contains);
        unbound.onMessage(SOURCE, Ping.ping(DEPARTED, 1, List.of()));
        unbound.onMessage(SOURCE, announce(DEPARTED));

        assertThat(refusals()).isEmpty();
    }

    private void assertRefusedOnce(NodeId refused) {
        assertThat(transport.sentMessages).filteredOn(sent -> sent.message() instanceof IdentityRefused)
                                          .singleElement()
                                          .satisfies(sent -> assertThat(sent.target()).isEqualTo(SOURCE));
        assertThat(refusals()).extracting(IdentityRefused::refused)
                              .containsExactly(refused);
    }

    private List<IdentityRefused> refusals() {
        return transport.sentMessages.stream()
                                     .map(SwimProtocolTest.SentMessage::message)
                                     .filter(IdentityRefused.class::isInstance)
                                     .map(IdentityRefused.class::cast)
                                     .toList();
    }

    private static Announce announce(NodeId id) {
        return Announce.announce(NodeInfo.nodeInfo(id, new NodeAddress("127.0.0.1", 9001)), "", 1L, 0x1111L);
    }
}
