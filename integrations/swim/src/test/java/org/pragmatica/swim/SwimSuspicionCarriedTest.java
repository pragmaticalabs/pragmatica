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
import static org.assertj.core.api.Assertions.tuple;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.swim.SwimConfig.swimConfig;

/// #4797: a ping, a relayed ping, an ack and a forwarded ack sent to a node the sender holds SUSPECT carry that suspicion beyond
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
    private static final long TOKEN_A = 0x3028AL;
    private static final int BUDGET = PiggybackBuffer.piggybackBudgetFor(SELF_ID);

    private RecordingTransport transport;
    private SwimProtocol protocol;

    @BeforeEach
    void setUp() {
        transport = new RecordingTransport();
        protocol = protocolOf(SELF_ID);
    }

    private SwimProtocol protocolOf(NodeId self) {
        return SwimTestProtocols.swimProtocol(swimConfig(timeSpan(2).hours(),
                                                           timeSpan(1).hours(),
                                                           3,
                                                           timeSpan(10).hours(),
                                                           MAX_PIGGYBACK,
                                                           timeSpan(2).hours()),
                                                transport,
                                                new RecordingListener(),
                                                self,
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

    /// The relayer is the only node this requester hears in the window: the forwarded ack is an answer too.
    @Test
    void forwardedAck_toASuspectRequester_carriesTheSuspicionBeyondAFullMessage() {
        hold(NODE_A, ADDR_A, MemberState.SUSPECT);
        hold(NODE_B, ADDR_B, MemberState.ALIVE);

        var fromTarget = Stream.concat(Stream.of(NODE_B),
                                       IntStream.range(1, MAX_PIGGYBACK).mapToObj(i -> new NodeId("filler-" + i)))
                               .map(SwimSuspicionCarriedTest::aliveOf)
                               .toList();
        var piggyback = forwardedAckToNodeA(NODE_B, fromTarget);

        assertThat(piggyback).hasSize(MAX_PIGGYBACK + 1).startsWith(fromTarget.toArray(MembershipUpdate[]::new));
        assertThat(piggyback.getLast()).matches(SwimSuspicionCarriedTest::isSuspicionOfA);
    }

    /// The forwarded ack names the target as its sender, so the budget is the target's: with a 300-character id the
    /// identity and the gossip (957 of 1004 bytes) leave no room for the suspicion, by the relayer's own budget they do.
    @Test
    void forwardedAck_overTheTargetsBudget_gossipGivesWay() {
        var target = longId('t', 300);

        hold(NODE_A, ADDR_A, MemberState.SUSPECT);
        hold(target, ADDR_B, MemberState.ALIVE);

        var piggyback = forwardedAckToNodeA(target, List.of(aliveOf(target), aliveOf(longId('x', 543))));

        assertThat(piggyback).extracting(MembershipUpdate::nodeId).containsExactly(target, NODE_A);
        assertThat(bytesOf(piggyback)).isLessThanOrEqualTo(PiggybackBuffer.piggybackBudgetFor(target));
    }

    /// Identity and suspicion alone exceed the budget of a 600-character id: both are sent all the same.
    @Test
    void forwardedAck_identityAndSuspicionOverBudget_theTargetsIdentityStays() {
        var target = longId('t', 600);

        hold(NODE_A, ADDR_A, MemberState.SUSPECT);
        hold(target, ADDR_B, MemberState.ALIVE);

        assertThat(forwardedAckToNodeA(target, List.of(aliveOf(target)))).extracting(MembershipUpdate::nodeId)
                                                                         .containsExactly(target, NODE_A);
    }

    /// The same for the ack of this node itself: a 600-character id, identity and suspicion alone exceed its budget.
    @Test
    void ack_identityAndSuspicionOverBudget_theOwnIdentityStays() {
        var self = longId('s', 600);

        protocol.stop();
        protocol = protocolOf(self);
        announce(self);
        hold(NODE_A, ADDR_A, MemberState.SUSPECT);

        assertThat(ackToNodeA(List.of())).extracting(MembershipUpdate::nodeId).containsExactly(self, NODE_A);
    }

    /// The older entry about this node is the first of the buffer, the refutation is behind a full message.
    @Test
    void ack_ofANodeJustTold_leadsWithItsCurrentIncarnation() {
        announce(SELF_ID);
        assertThat(ackToNodeA(List.of(suspicionOfSelf(1L))).getFirst()).as("control: first refutation")
                                                                       .matches(update -> isSelfAt(update, 2L));
        fillGossip();

        var piggyback = ackToNodeA(List.of(suspicionOfSelf(2L)));

        assertThat(piggyback.getFirst()).matches(update -> isSelfAt(update, 3L));
        assertThat(piggyback).filteredOn(update -> update.nodeId().equals(SELF_ID)).hasSize(1);
    }

    /// Two gossip entries of 627 estimated bytes fit a message, not beside a suspicion. The one left out was not sent,
    /// so it is the first of the next message; counted as sent it would be behind the other.
    @Test
    void gossipCutForTheSuspicion_isFirstInTheNextMessage() {
        gossip(aliveOf(longId('x', 570)), aliveOf(longId('y', 570)));
        hold(NODE_A, ADDR_A, MemberState.SUSPECT);

        assertThat(gossipIn(probeNodeA())).as("ping").containsExactly(longId('x', 570));
        assertThat(gossipIn(ackToNodeA(List.of()))).as("ack").containsExactly(longId('y', 570));
        assertThat(gossipIn(ackToNodeA(List.of()))).as("next ack").containsExactly(longId('x', 570));
    }

    /// The first entry of the buffer fits a message alone, not beside the suspicion: it waits as well. The ack to the
    /// gossiper has no room for both and takes the filler, so the long entry is the first here.
    @Test
    void onlyGossipEntryCutForTheSuspicion_isFirstInTheNextMessage() {
        gossip(aliveOf(new NodeId("filler")), aliveOf(longId('z', 1200)));
        hold(NODE_A, ADDR_A, MemberState.SUSPECT);

        assertThat(probeNodeA()).singleElement().matches(SwimSuspicionCarriedTest::isSuspicionOfA);

        hold(NODE_A, ADDR_A, MemberState.ALIVE);

        assertThat(ackToNodeA(List.of()).getFirst().nodeId()).isEqualTo(longId('z', 1200));
    }

    @Test
    void gossipCutForTheRequester_isFirstInTheNextMessage() {
        gossip(aliveOf(longId('x', 570)), aliveOf(longId('y', 570)));
        hold(NODE_A, ADDR_A, MemberState.ALIVE);
        hold(NODE_B, ADDR_B, MemberState.ALIVE);

        assertThat(gossipIn(relayToNodeA(NODE_B))).containsExactly(longId('x', 570));
        assertThat(gossipIn(relayToNodeA(NODE_B))).containsExactly(longId('y', 570));
    }

    @Test
    void gossipCutForTheOwnIdentity_isFirstInTheNextMessage() {
        gossip(aliveOf(longId('x', 570)), aliveOf(longId('y', 570)));
        announce(SELF_ID);
        hold(NODE_A, ADDR_A, MemberState.ALIVE);

        assertThat(gossipIn(ackToNodeA(List.of()))).containsExactly(longId('x', 570));
        assertThat(gossipIn(ackToNodeA(List.of()))).containsExactly(longId('y', 570));
    }

    /// Two gossip entries of half a budget each fill a message, so with a death notice of any size one has to wait. The
    /// one left out was not sent: it is the first of the next ack, not behind the entry that was sent.
    @Test
    void gossipCutForTheDeathNotice_isFirstInTheNextMessage() {
        var first = halfBudgetAlive('x');
        var second = halfBudgetAlive('y');
        var claim = MembershipUpdate.membershipUpdate(NODE_A, MemberState.ALIVE, 1L, ADDR_A, TOKEN_A);

        gossip(first, second);
        protocol.putDeathRecordForTest(NODE_A, 1L, TOKEN_A, 0L);

        assertThat(ackToNodeA(List.of())).as("control: both fit without a notice")
                                         .extracting(MembershipUpdate::nodeId)
                                         .containsExactly(first.nodeId(), second.nodeId());
        assertThat(ackToNodeA(List.of(claim))).as("ack with a notice")
                                              .extracting(MembershipUpdate::nodeId, MembershipUpdate::state)
                                              .containsExactly(tuple(first.nodeId(), MemberState.ALIVE),
                                                               tuple(NODE_A, MemberState.FAULTY));
        assertThat(ackToNodeA(List.of(claim))).as("next ack with a notice")
                                              .extracting(MembershipUpdate::nodeId, MembershipUpdate::state)
                                              .containsExactly(tuple(second.nodeId(), MemberState.ALIVE),
                                                               tuple(NODE_A, MemberState.FAULTY));
    }

    private void announce(NodeId self) {
        protocol.announceJoin(NodeInfo.nodeInfo(self, new NodeAddress("127.0.0.1", 9000)), "", 1L, 0x5E1FL, List.of());
    }

    /// Eight gossip entries, one full message.
    private void fillGossip() {
        gossip(IntStream.range(0, MAX_PIGGYBACK)
                        .mapToObj(i -> aliveOf(new NodeId("filler-" + i)))
                        .toArray(MembershipUpdate[]::new));
    }

    /// The sender is unknown here, so its ping adds the entries to the gossip buffer and nothing else. The ack to it
    /// takes its turn from the buffer: entries that do not all fit into that ack are in another order afterwards.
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

    /// NODE_A asks for `target`, which answers the relayed ping with `entries`.
    private List<MembershipUpdate> forwardedAckToNodeA(NodeId target, List<MembershipUpdate> entries) {
        protocol.onMessage(ADDR_A, new PingReq(NODE_A, target, 9L));
        protocol.onMessage(ADDR_B, Ack.ack(target, last(Ping.class).sequence(), entries));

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

    private static MembershipUpdate suspicionOfSelf(long incarnation) {
        return MembershipUpdate.membershipUpdate(SELF_ID, MemberState.SUSPECT, incarnation, SELF_ADDR, 0L);
    }

    private static boolean isSelfAt(MembershipUpdate update, long incarnation) {
        return update.nodeId().equals(SELF_ID) && update.state() == MemberState.ALIVE && update.incarnation() == incarnation;
    }

    /// The long-id entries: everything but this node, the receiver and the requester.
    private static List<NodeId> gossipIn(List<MembershipUpdate> piggyback) {
        return piggyback.stream()
                        .map(MembershipUpdate::nodeId)
                        .filter(id -> id.id().length() == 570)
                        .toList();
    }

    private static MembershipUpdate aliveOf(NodeId id) {
        return MembershipUpdate.membershipUpdate(id, MemberState.ALIVE, 1L, ADDR_B, 0L);
    }

    /// The id length follows from the estimate, so a new field in an entry does not change what fits.
    private static MembershipUpdate halfBudgetAlive(char fill) {
        int bytesBesideTheId = PiggybackBuffer.estimatedBytes(aliveOf(longId(fill, 1))) - 1;

        return aliveOf(longId(fill, BUDGET / 2 - bytesBesideTheId));
    }

    private static NodeId longId(char fill, int length) {
        return new NodeId(String.valueOf(fill).repeat(length));
    }

    private static int bytesOf(List<MembershipUpdate> updates) {
        return updates.stream().mapToInt(PiggybackBuffer::estimatedBytes).sum();
    }
}
