/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.pragmatica.swim;

import java.net.InetSocketAddress;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.swim.SwimMember.MemberState;
import org.pragmatica.swim.SwimMessage.Ack;
import org.pragmatica.swim.SwimMessage.MembershipUpdate;
import org.pragmatica.swim.SwimMessage.Ping;
import org.pragmatica.swim.SwimProtocolTombstoneTest.RecordingListener;
import org.pragmatica.swim.SwimProtocolTombstoneTest.RecordingTransport;
import org.pragmatica.testing.ControlledTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.swim.SwimConfig.swimConfig;

/// #4643: a node that learns by gossip that a known member is ALIVE at a higher incarnation passes that on, once per
/// rise. A member first learned by gossip is passed on as well, so every expected list starts with `ALIVE@0`. The gossip
/// buffer keeps one entry per queued update and an Ack carries the buffer, so an entry queued twice is seen twice.
class SwimIncarnationRelayTest {
    private static final NodeId SELF_ID = new NodeId("node-self");
    private static final NodeId NODE_A = new NodeId("node-a");
    private static final NodeId NODE_B = new NodeId("node-b");
    private static final InetSocketAddress SELF_ADDR = new InetSocketAddress("127.0.0.1", 9000);
    private static final InetSocketAddress ADDR_A = new InetSocketAddress("127.0.0.1", 9001);
    private static final InetSocketAddress ADDR_B = new InetSocketAddress("127.0.0.1", 9002);
    private static final long TOKEN_A = 0x4643AL;
    private static final long PROBE_SEQUENCE = 1_000L;

    @RegisterExtension
    final ControlledTime time = ControlledTime.controlledTime();

    private RecordingTransport transport;
    private SwimProtocol protocol;
    private long sequence;

    private static SwimConfig config() {
        return swimConfig(timeSpan(20).millis(),
                          timeSpan(20).millis(),
                          3,
                          timeSpan(100).millis(),
                          8,
                          timeSpan(20).millis()).withJoinGrace(timeSpan(0).millis());
    }

    @BeforeEach
    void setUp() {
        transport = new RecordingTransport();
        protocol = SwimTestProtocols.swimProtocol(config(),
                                             transport,
                                             new RecordingListener(),
                                             SELF_ID,
                                             SELF_ADDR,
                                             () -> false)
                               .unwrap();
        protocol.setBootTokens(BootTokens.bootTokens(0x5E1FL));
    }

    @AfterEach
    void tearDown() {
        protocol.stop();
    }

    private void gossip(MemberState state, long incarnation) {
        protocol.onMessage(ADDR_B,
                           new Ping(NODE_B,
                                    ++sequence,
                                    List.of(MembershipUpdate.membershipUpdate(NODE_A, state, incarnation, ADDR_A, TOKEN_A))));
    }

    /// What this node tells others about NODE_A now: the entries of the Ack to a Ping that carries nothing itself.
    private List<String> relayedAboutA() {
        var probe = PROBE_SEQUENCE + ++sequence;

        protocol.onMessage(ADDR_B, new Ping(NODE_B, probe, List.of()));

        return transport.sentMessages.stream()
                                     .filter(Ack.class::isInstance)
                                     .map(Ack.class::cast)
                                     .filter(ack -> ack.sequence() == probe)
                                     .flatMap(ack -> ack.piggyback().stream())
                                     .filter(update -> update.nodeId().equals(NODE_A))
                                     .map(update -> update.state() + "@" + update.incarnation())
                                     .toList();
    }

    private String heldAboutA() {
        var member = protocol.members().get(NODE_A);

        return member.state() + "@" + member.incarnation();
    }

    @Test
    void aliveAtAHigherIncarnation_isRelayed_whenTheMemberWasSuspected() {
        gossip(MemberState.ALIVE, 0);
        gossip(MemberState.SUSPECT, 0);
        assertThat(heldAboutA()).as("precondition").isEqualTo("SUSPECT@0");

        gossip(MemberState.ALIVE, 1);

        assertThat(relayedAboutA()).containsExactlyInAnyOrder("ALIVE@0", "ALIVE@1");
    }

    @Test
    void aliveAtAHigherIncarnation_isRelayedOnce_andNotAgainOnARepeat() {
        gossip(MemberState.ALIVE, 0);
        gossip(MemberState.ALIVE, 5);
        gossip(MemberState.ALIVE, 5);
        gossip(MemberState.ALIVE, 5);
        assertThat(relayedAboutA()).as("one entry for the rise to 5").containsExactlyInAnyOrder("ALIVE@0", "ALIVE@5");

        gossip(MemberState.ALIVE, 6);

        assertThat(relayedAboutA()).as("the next rise is relayed too").containsExactlyInAnyOrder("ALIVE@0", "ALIVE@5", "ALIVE@6");
    }

    @Test
    void suspectAtAHigherIncarnation_isAdopted_butNotRelayed() {
        gossip(MemberState.ALIVE, 0);
        gossip(MemberState.SUSPECT, 5);

        assertThat(heldAboutA()).as("control: the update was merged").isEqualTo("SUSPECT@5");
        assertThat(relayedAboutA()).containsExactly("ALIVE@0");
    }

    @Test
    void faultyAtAHigherIncarnation_isAdopted_butNotRelayed() {
        gossip(MemberState.ALIVE, 0);
        gossip(MemberState.FAULTY, 5);

        assertThat(heldAboutA()).as("control: the update was merged").isEqualTo("FAULTY@5");
        assertThat(relayedAboutA()).containsExactly("ALIVE@0");
    }

    @Test
    void staleAlive_isRefused_andNotRelayed() {
        gossip(MemberState.ALIVE, 0);
        gossip(MemberState.ALIVE, 5);
        gossip(MemberState.ALIVE, 3);

        assertThat(heldAboutA()).as("control: the update was refused").isEqualTo("ALIVE@5");
        assertThat(relayedAboutA()).containsExactlyInAnyOrder("ALIVE@0", "ALIVE@5");
    }

    @Test
    void undecodableStateAtAHigherIncarnation_isRefused_andNotRelayed() {
        gossip(MemberState.ALIVE, 0);
        gossip(MemberState.UNKNOWN, 5);

        assertThat(heldAboutA()).as("control: the update was refused").isEqualTo("ALIVE@0");
        assertThat(relayedAboutA()).containsExactly("ALIVE@0");
    }

    /// The one refused ALIVE that is a rise over the held entry: NODE_A died at incarnation 1, was swept, and a channel
    /// re-seed holds it OBSERVED at 0; the death record still refuses the old life.
    @Test
    void aliveOfADeadLife_isRefusedByTheDeathRecord_andNotRelayed() {
        gossip(MemberState.ALIVE, 0);
        protocol.recordTransportHint(NODE_A,
                                     new TransportObservation.PeerUnreachable(NODE_A,
                                                                              Causes.cause("test peer down"),
                                                                              TransportObservation.HintOrigin.LINK_LOST));
        gossip(MemberState.FAULTY, 1);
        protocol.start();
        time.until(() -> !protocol.members().containsKey(NODE_A) && !protocol.tombstonedForTest(NODE_A), timeSpan(4).seconds());
        protocol.addSeedMember(NODE_A, ADDR_A);
        assertThat(heldAboutA()).as("precondition: re-seeded").isEqualTo("OBSERVED@0");

        gossip(MemberState.ALIVE, 1);
        assertThat(heldAboutA()).as("control: the update was refused").isEqualTo("OBSERVED@0");
        assertThat(relayedAboutA()).doesNotContain("ALIVE@1");

        gossip(MemberState.ALIVE, 2);
        assertThat(relayedAboutA()).as("control: a refutation above the death is relayed").contains("ALIVE@2").doesNotContain("ALIVE@1");
    }
}
