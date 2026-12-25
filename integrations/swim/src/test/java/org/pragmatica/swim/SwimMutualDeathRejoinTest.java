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
 *
 */

package org.pragmatica.swim;

import java.net.InetSocketAddress;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.OwnerLifetime;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.swim.SwimMember.MemberState;
import org.pragmatica.swim.SwimClockStepTest.ManualTime;
import org.pragmatica.swim.SwimMessage.MembershipUpdate;
import org.pragmatica.swim.SwimMessage.Ping;
import org.pragmatica.swim.SwimProtocolTombstoneTest.RecordingListener;
import org.pragmatica.swim.SwimStopLifetimeTest.FakeScheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.swim.SwimConfig.swimConfig;


/// #4317: the end of an outage in which every core held every other one dead. A and B hold each other FAULTY, and both already exchange probes
/// with C, which knows both ALIVE at an incarnation above the one either verdict was reached at. Neither is latched self-isolated any more, so
/// the isolation ping ([SwimIsolationProbeTest]) does not run. The verdicts must clear by C's relay (#4643) or by the probe that the end of the
/// outage triggers (#4713: the link is up again, or the own isolation ends), not by the sweep of FAULTY members: the sweep comes three suspect
/// timeouts after the FAULTY edge, which is later than the suspicion hold that has to outlast a stale verdict. [SwimHealWithoutRelayTest] has the
/// cases without a relaying node.
///
/// Deterministic: the test fires each node's production tick by hand from the [FakeScheduler] [SwimProtocol#start] armed it on, and delivers each
/// datagram itself. The tick, not a bare probe round, because the self-ALIVE a Ping carries is put there by the tick; without it a probe of a
/// peer that holds the prober dead proves nothing. [ManualTime] stands still, so the sweep, which the tick also runs, never comes due.
class SwimMutualDeathRejoinTest {
    private static final NodeId NODE_A = new NodeId("node-a");
    private static final NodeId NODE_B = new NodeId("node-b");
    private static final NodeId NODE_C = new NodeId("node-c");
    private static final InetSocketAddress ADDR_A = new InetSocketAddress("127.0.0.1", 9001);
    private static final InetSocketAddress ADDR_B = new InetSocketAddress("127.0.0.1", 9002);
    private static final InetSocketAddress ADDR_C = new InetSocketAddress("127.0.0.1", 9003);
    private static final long DEATH_INCARNATION = 5L;
    private static final long REFUTED_INCARNATION = 10L;
    /// Each node probes each of its two peers four times in this many rounds.
    private static final int ROUNDS = 8;

    private final ManualTime time = new ManualTime();
    private final Map<SwimProtocol, FakeScheduler> schedulers = new IdentityHashMap<>();
    private final Queue<Runnable> wire = new ArrayDeque<>();
    private final Map<InetSocketAddress, SwimProtocol> net = new ConcurrentHashMap<>();
    private final List<SwimProtocol> nodes = new ArrayList<>();

    private SwimProtocol nodeA;
    private SwimProtocol nodeB;
    private SwimProtocol nodeC;

    @BeforeEach
    void setUp() {
        nodeA = node(NODE_A, ADDR_A);
        nodeB = node(NODE_B, ADDR_B);
        nodeC = node(NODE_C, ADDR_C);
        nodeA.putMemberForTest(NODE_C, ADDR_C, MemberState.ALIVE);
        nodeB.putMemberForTest(NODE_C, ADDR_C, MemberState.ALIVE);
        nodeC.putMemberForTest(NODE_A, ADDR_A, MemberState.ALIVE);
        nodeC.putMemberForTest(NODE_B, ADDR_B, MemberState.ALIVE);
    }

    @AfterEach
    void tearDown() {
        nodes.forEach(SwimProtocol::stop);
    }

    @Test
    void peersHoldingEachOtherDead_whileAThirdKnowsBothAlive_readmitEachOtherWhenTheirLinkIsUp() {
        holdDead(nodeA, NODE_B, ADDR_B);
        holdDead(nodeB, NODE_A, ADDR_A);
        assertThat(List.of(nodeA.selfIsolatedForTest(), nodeB.selfIsolatedForTest())).as("precondition: neither is latched self-isolated")
                                                                                     .containsOnly(false);

        linkUpAtBothEnds();
        runRounds();

        assertThirdKnowsBothRefuted();
        assertBothAliveToEachOther();
    }

    /// No link event: A and B hold everyone dead and are latched. C reaches them first, which ends their isolation while they still hold each
    /// other dead. Only C ticks, so the isolation ping of A and B takes no part.
    @Test
    void peersHoldingEachOtherDead_readmitEachOtherWhenTheirIsolationEnds() {
        List.of(nodeA, nodeB)
            .forEach(node -> node.putMemberForTest(NODE_C, ADDR_C, MemberState.FAULTY));
        holdDead(nodeA, NODE_B, ADDR_B);
        holdDead(nodeB, NODE_A, ADDR_A);
        List.of(nodeA, nodeB)
            .forEach(node -> node.latchSelfIsolationForTest(() -> true));
        assertThat(List.of(nodeA.selfIsolatedForTest(), nodeB.selfIsolatedForTest())).as("precondition: both are latched self-isolated")
                                                                                     .containsOnly(true);

        runRound(nodeC);
        runRound(nodeC);

        assertThat(List.of(nodeA.selfIsolatedForTest(), nodeB.selfIsolatedForTest())).as("the isolation of both has ended")
                                                                                     .containsOnly(false);
        assertBothAliveToEachOther();
    }

    /// Control: with the verdict on one side only, the other side still probes, and the same rounds clear it.
    @Test
    void peerHeldDeadByOneSideOnly_isReadmittedByTheSameRounds() {
        holdDead(nodeA, NODE_B, ADDR_B);
        nodeB.putMemberForTest(NODE_A, ADDR_A, MemberState.ALIVE);

        runRounds();

        assertThirdKnowsBothRefuted();
        assertThat(stateAt(nodeA, NODE_B)).as("A's view of B after %d probe rounds", ROUNDS)
                                          .isEqualTo(MemberState.ALIVE);
    }

    /// Each verdict was reached at the peer's current incarnation, so C knows nothing above it to relay, and the two Pings of the healed link
    /// cross. Each is answered with a death notice, and each end refutes.
    @Test
    void peersHeldDeadAtTheirCurrentIncarnation_readmitEachOtherWhenTheirLinkIsUp() {
        holdDead(nodeA, NODE_B, ADDR_B, REFUTED_INCARNATION);
        holdDead(nodeB, NODE_A, ADDR_A, REFUTED_INCARNATION);

        linkUpAtBothEnds();
        runRounds();

        assertBothAliveToEachOther();
        assertThat(List.of(nodeA.selfIncarnation(), nodeB.selfIncarnation())).as("one refutation each")
                                                                             .containsOnly(REFUTED_INCARNATION + 1);
    }

    private void linkUpAtBothEnds() {
        nodeA.recordTransportHint(NODE_B, new TransportObservation.PeerReachable(NODE_B));
        nodeB.recordTransportHint(NODE_A, new TransportObservation.PeerReachable(NODE_A));
        deliverAll();
    }

    private void assertBothAliveToEachOther() {
        assertThat(stateAt(nodeA, NODE_B)).as("A's view of B")
                                          .isEqualTo(MemberState.ALIVE);
        assertThat(stateAt(nodeB, NODE_A)).as("B's view of A")
                                          .isEqualTo(MemberState.ALIVE);
    }

    private void assertThirdKnowsBothRefuted() {
        assertThat(List.of(NODE_A, NODE_B)).as("precondition: C holds both ALIVE above the incarnation of the verdicts")
                                           .allSatisfy(this::assertRefutedAtThird);
    }

    private void assertRefutedAtThird(NodeId peer) {
        assertThat(stateAt(nodeC, peer)).isEqualTo(MemberState.ALIVE);
        assertThat(nodeC.members().get(peer).incarnation()).isGreaterThan(DEATH_INCARNATION);
    }

    private static MemberState stateAt(SwimProtocol observer, NodeId peer) {
        return observer.members().get(peer).state();
    }

    /// The verdict arrives by gossip, so the member gets the residency stamp of a real FAULTY edge; a FAULTY member without one is swept by the
    /// next tick.
    private void holdDead(SwimProtocol observer, NodeId peer, InetSocketAddress address) {
        holdDead(observer, peer, address, DEATH_INCARNATION);
    }

    private void holdDead(SwimProtocol observer, NodeId peer, InetSocketAddress address, long incarnation) {
        observer.onMessage(ADDR_C,
                           new Ping(NODE_C,
                                    1L,
                                    List.of(MembershipUpdate.membershipUpdate(peer, MemberState.FAULTY, incarnation, address))));
        deliverAll();
        observer.putDeathRecordForTest(peer, incarnation, tokenOf(address), 0L);
        assertThat(stateAt(observer, peer)).as("precondition: the peer is held dead").isEqualTo(MemberState.FAULTY);
    }

    private void runRounds() {
        IntStream.range(0, ROUNDS)
                 .forEach(_ -> nodes.forEach(this::runRound));
    }

    private void runRound(SwimProtocol node) {
        schedulers.get(node).periodic().wrapper().run();
        deliverAll();
    }

    private void deliverAll() {
        while (!wire.isEmpty()) {
            wire.poll().run();
        }
    }

    private static long tokenOf(InetSocketAddress address) {
        return 0x4317L + address.getPort();
    }

    private SwimProtocol node(NodeId id, InetSocketAddress address) {
        var scheduler = new FakeScheduler();
        var protocol = SwimTestProtocols.swimProtocolOnTimeSource(config(),
                                                                  new QueuedTransport(address),
                                                                  new RecordingListener(),
                                                                  id,
                                                                  address,
                                                                  () -> OwnerLifetime.ownerLifetime(scheduler),
                                                                  time)
                                        .flatMap(SwimProtocol::start)
                                        .unwrap();

        protocol.announceJoin(NodeInfo.nodeInfo(id, new NodeAddress("127.0.0.1", address.getPort())),
                              "c",
                              REFUTED_INCARNATION,
                              tokenOf(address),
                              List.of());
        protocol.joinAcknowledgedForTest();
        net.put(address, protocol);
        nodes.add(protocol);
        schedulers.put(protocol, scheduler);

        return protocol;
    }

    /// The probe timeout is far beyond the test, so no timer takes part.
    private static SwimConfig config() {
        return swimConfig(timeSpan(60).seconds(),
                          timeSpan(60).seconds(),
                          3,
                          timeSpan(600).seconds(),
                          8,
                          timeSpan(60).seconds()).withJoinGrace(timeSpan(0).millis());
    }

    private final class QueuedTransport implements SwimTransport {
        private final InetSocketAddress self;

        private QueuedTransport(InetSocketAddress self) {
            this.self = self;
        }

        @Override
        public Promise<Unit> send(InetSocketAddress target, SwimMessage message) {
            wire.add(() -> net.get(target).onMessage(self, message));

            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<Unit> start(int port, SwimMessageHandler handler) {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<Unit> stop() {
            return Promise.success(Unit.unit());
        }
    }
}
