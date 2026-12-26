/*
 *  Copyright (c) 2020-2026 Sergiy Yevtushenko.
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
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.swim.SwimMember.MemberState;
import org.pragmatica.swim.SwimMessage.Ack;
import org.pragmatica.swim.SwimMessage.MembershipUpdate;
import org.pragmatica.swim.SwimMessage.Ping;
import org.pragmatica.swim.SwimMessage.PingReq;
import org.pragmatica.swim.SwimProtocolTombstoneTest.RecordingListener;
import org.pragmatica.swim.SwimProtocolTombstoneTest.RecordingTransport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.swim.SwimConfig.swimConfig;

/// #4797: a ping, a relayed ping and an ack sent to a node the sender holds SUSPECT carry that suspicion beyond
/// `maxPiggyback` and inside the byte budget, where another entry gives way. The suspicion is put into the member map
/// only, never into the gossip buffer, as at a holder that learned it by gossip. The protocol is not started,
/// and its probe timeout is an hour: a probe that timed out inside a test would make the target a suspect by itself.
class SwimSuspicionCarriedTest {
    private static final int MAX_PIGGYBACK = 8;
    private static final NodeId SELF_ID = new NodeId("node-self");
    private static final NodeId NODE_A = new NodeId("node-a");
    private static final NodeId NODE_B = new NodeId("node-b");
    private static final InetSocketAddress SELF_ADDR = new InetSocketAddress("127.0.0.1", 9000);
    private static final InetSocketAddress ADDR_A = new InetSocketAddress("127.0.0.1", 9001);
    private static final InetSocketAddress ADDR_B = new InetSocketAddress("127.0.0.1", 9002);
    private static final int BUDGET = PiggybackBuffer.piggybackBudgetFor(SELF_ID);

    private RecordingTransport transport;
    private SwimProtocol protocol;

    @BeforeEach
    void setUp() {
        transport = new RecordingTransport();
        protocol = SwimTestProtocols.swimProtocol(swimConfig(timeSpan(2).hours(),
                                                             timeSpan(1).hours(),
                                                             3,
                                                             timeSpan(10).hours(),
                                                             MAX_PIGGYBACK,
                                                             timeSpan(2).hours()),
                                                  transport,
                                                  new RecordingListener(),
                                                  SELF_ID,
                                                  SELF_ADDR,
                                                  () -> false)
                                    .unwrap();
    }

    @AfterEach
    void tearDown() {
        protocol.stop();
    }

    @Test
    void ping_toASuspect_carriesTheSuspicionBeyondAFullMessage() {
        fillGossip();
        hold(NODE_A, ADDR_A, MemberState.SUSPECT);

        var piggyback = probeNodeA();

        assertThat(piggyback).hasSize(MAX_PIGGYBACK + 1);
        assertThat(piggyback.getLast()).matches(SwimSuspicionCarriedTest::isSuspicionOfA);
    }

    @Test
    void ack_toASuspect_carriesTheSuspicionBeyondAFullMessage() {
        fillGossip();
        hold(NODE_A, ADDR_A, MemberState.SUSPECT);

        var piggyback = ackToNodeA(List.of());

        assertThat(piggyback).hasSize(MAX_PIGGYBACK + 1);
        assertThat(piggyback.getLast()).matches(SwimSuspicionCarriedTest::isSuspicionOfA);
    }

    @Test
    void relayedPing_toASuspect_carriesTheRequesterAndTheSuspicionBeyondAFullMessage() {
        fillGossip();
        hold(NODE_A, ADDR_A, MemberState.SUSPECT);
        hold(NODE_B, ADDR_B, MemberState.ALIVE);

        var piggyback = relayToNodeA(NODE_B);

        assertThat(piggyback).hasSize(MAX_PIGGYBACK + 2);
        assertThat(piggyback).anyMatch(update -> update.nodeId().equals(NODE_B));
        assertThat(piggyback.getLast()).matches(SwimSuspicionCarriedTest::isSuspicionOfA);
    }

    /// The suspicion of another node is not extra payload either: only the receiver's own state counts.
    @Test
    void messages_toANodeNotSuspected_carryNothingExtra() {
        fillGossip();
        hold(NODE_A, ADDR_A, MemberState.ALIVE);

        assertThat(probeNodeA()).hasSize(MAX_PIGGYBACK).noneMatch(update -> update.nodeId().equals(NODE_A));

        hold(NODE_B, ADDR_B, MemberState.SUSPECT);

        assertThat(ackToNodeA(List.of())).hasSize(MAX_PIGGYBACK)
                                         .noneMatch(update -> update.state() == MemberState.SUSPECT);
    }

    @Test
    void ack_afterTheSuspectRefuted_carriesTheSuspicionNoMore() {
        hold(NODE_A, ADDR_A, MemberState.SUSPECT);

        assertThat(ackToNodeA(List.of())).as("control: told while suspected")
                                         .anyMatch(SwimSuspicionCarriedTest::isSuspicionOfA);

        var refutation = MembershipUpdate.membershipUpdate(NODE_A, MemberState.ALIVE, 1L, ADDR_A, 0L);

        assertThat(ackToNodeA(List.of(refutation))).noneMatch(update -> update.state() == MemberState.SUSPECT);
        assertThat(probeNodeA()).noneMatch(update -> update.state() == MemberState.SUSPECT);
    }

    /// The identity and two gossip entries of 600 estimated bytes fill the budget; the suspicion does not fit beside them.
    @Test
    void ack_overBudget_gossipGivesWay_neverTheIdentityOrTheSuspicion() {
        protocol.announceJoin(NodeInfo.nodeInfo(SELF_ID, new NodeAddress("127.0.0.1", 9000)), "", 1L, 0x5E1FL, List.of());
        gossip(aliveOf(longId('x', 543)), aliveOf(longId('y', 543)));
        hold(NODE_A, ADDR_A, MemberState.ALIVE);

        assertThat(ackToNodeA(List.of())).as("control: all three fit").hasSize(3);

        hold(NODE_A, ADDR_A, MemberState.SUSPECT);

        var piggyback = ackToNodeA(List.of());

        assertThat(piggyback).hasSize(3);
        assertThat(piggyback.getFirst().nodeId()).isEqualTo(SELF_ID);
        assertThat(piggyback.getLast()).matches(SwimSuspicionCarriedTest::isSuspicionOfA);
        assertThat(bytesOf(piggyback)).isLessThanOrEqualTo(BUDGET);
    }

    /// The gossip entry fits beside the requester, not beside the requester and the suspicion: the gossip goes first.
    @Test
    void relayedPing_overBudget_gossipGivesWayBeforeTheRequester() {
        gossip(aliveOf(longId('z', 1143)));
        hold(NODE_B, ADDR_B, MemberState.ALIVE);
        hold(NODE_A, ADDR_A, MemberState.ALIVE);

        assertThat(relayToNodeA(NODE_B)).as("control: gossip and requester fit").hasSize(2);

        hold(NODE_A, ADDR_A, MemberState.SUSPECT);

        var piggyback = relayToNodeA(NODE_B);

        assertThat(piggyback).extracting(MembershipUpdate::nodeId).containsExactly(NODE_B, NODE_A);
        assertThat(bytesOf(piggyback)).isLessThanOrEqualTo(BUDGET);
    }

    @Test
    void relayedPing_requesterAndSuspicionOverBudget_theRequesterGivesWay() {
        var requester = longId('r', 1200);

        hold(requester, ADDR_B, MemberState.ALIVE);
        hold(NODE_A, ADDR_A, MemberState.SUSPECT);

        assertThat(relayToNodeA(requester)).singleElement().matches(SwimSuspicionCarriedTest::isSuspicionOfA);
    }

    /// Eight gossip entries, one full message.
    private void fillGossip() {
        gossip(IntStream.range(0, MAX_PIGGYBACK)
                        .mapToObj(i -> aliveOf(new NodeId("filler-" + i)))
                        .toArray(MembershipUpdate[]::new));
    }

    /// The sender is unknown here, so its ping adds the entries to the gossip buffer and nothing else.
    private void gossip(MembershipUpdate... updates) {
        protocol.onMessage(ADDR_B, new Ping(new NodeId("gossiper"), 1L, List.of(updates)));
        Stream.of(updates).map(MembershipUpdate::nodeId).forEach(protocol::removeMemberForTest);
        transport.sentMessages.clear();
    }

    private void hold(NodeId id, InetSocketAddress address, MemberState state) {
        protocol.putMemberForTest(id, address, state);
    }

    /// The other members are taken out first, so the probe goes to NODE_A.
    private List<MembershipUpdate> probeNodeA() {
        protocol.removeMemberForTest(NODE_B);
        protocol.probeOnceForTest();

        return last(Ping.class).piggyback();
    }

    private List<MembershipUpdate> relayToNodeA(NodeId requester) {
        protocol.onMessage(ADDR_B, new PingReq(requester, NODE_A, 9L));

        return last(Ping.class).piggyback();
    }

    private List<MembershipUpdate> ackToNodeA(List<MembershipUpdate> claims) {
        protocol.onMessage(ADDR_A, new Ping(NODE_A, 7L, claims));

        return last(Ack.class).piggyback();
    }

    private <T> T last(Class<T> type) {
        return transport.sentMessages.stream()
                                     .filter(type::isInstance)
                                     .map(type::cast)
                                     .reduce((_, latest) -> latest)
                                     .orElseThrow();
    }

    private static boolean isSuspicionOfA(MembershipUpdate update) {
        return update.nodeId().equals(NODE_A) && update.state() == MemberState.SUSPECT && update.incarnation() == 0L;
    }

    private static MembershipUpdate aliveOf(NodeId id) {
        return MembershipUpdate.membershipUpdate(id, MemberState.ALIVE, 1L, ADDR_B, 0L);
    }

    private static NodeId longId(char fill, int length) {
        return new NodeId(String.valueOf(fill).repeat(length));
    }

    private static int bytesOf(List<MembershipUpdate> updates) {
        return updates.stream().mapToInt(PiggybackBuffer::estimatedBytes).sum();
    }
}
