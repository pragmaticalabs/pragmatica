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

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.swim.SwimMember.MemberState;
import org.pragmatica.swim.SwimMessage.MembershipUpdate;
import org.pragmatica.swim.SwimMessage.Ping;

import static org.assertj.core.api.Assertions.assertThat;

/// #4798: the hint "link lost" has two uses. A sign of life ends its use as the reason for the short window, until the
/// link is lost again; its use as this node's own evidence lasts as long as the link is down. One real node, whose link
/// to the peer is down while their datagrams arrive; the peer answers pings until it hangs.
class SwimAnsweredLinkLossTest {
    private static final long PERIOD = SwimManualNetwork.PERIOD_MS;
    private static final long SUSPECT_MS = 10 * PERIOD;
    /// Longer than the short window of 3 s, much shorter than the normal one.
    private static final long PAUSE_MS = 4 * PERIOD;
    private static final long PAST_THE_NORMAL_WINDOW_MS = 40 * PERIOD;
    private static final long PAST_THE_SWEEP_MS = 90 * PERIOD;
    private static final long MINUTES_MS = 300 * PERIOD;
    private static final NodeId SELF = new NodeId("n000");
    private static final NodeId PEER = new NodeId("n001");
    private static final NodeId RELAY = new NodeId("n002");
    private static final NodeId WITNESS = new NodeId("n003");
    private static final NodeId OTHER = new NodeId("n004");
    private static final int SELF_WIRE = 1;
    private static final int PEER_WIRE = 2;
    private static final int RELAY_WIRE = 3;
    private static final Map<NodeId, Integer> BOTH = Map.of(PEER, PEER_WIRE, RELAY, RELAY_WIRE);

    private SwimManualNetwork network;
    private SwimProtocol node;

    @Test
    void answeredPeer_pausesWhileTwoAccuse_isNotDeclaredDead() {
        startWithAnsweredLinkLoss(BOTH);

        network.hang(PEER_WIRE);
        twoAccuse();
        network.run(PAUSE_MS);
        assertThat(held()).isEqualTo("SUSPECT");

        network.resume(PEER_WIRE);
        network.run(5 * PERIOD);
        assertThat(held()).isEqualTo("ALIVE");
        assertThat(toldStates()).doesNotContain(MemberState.FAULTY);
    }

    @Test
    void answeredPeer_diesWhileTwoAccuse_isDeclaredDeadAfterTheNormalWindow() {
        startWithAnsweredLinkLoss(BOTH);

        network.hang(PEER_WIRE);
        twoAccuse();
        network.run(SUSPECT_MS - PERIOD);
        assertThat(held()).isEqualTo("SUSPECT");

        network.run(7 * PERIOD);
        assertThat(held()).isEqualTo("FAULTY");
    }

    /// Nobody else is there to accuse: the link down and no answer for the whole window are enough for one observer.
    @Test
    void answeredPeer_diesWithOneObserver_isDeclaredDeadAfterTheNormalWindow() {
        startWithAnsweredLinkLoss(Map.of(PEER, PEER_WIRE));

        network.hang(PEER_WIRE);
        network.run(SUSPECT_MS - PERIOD);
        assertThat(held()).isEqualTo("SUSPECT");

        network.run(PAST_THE_NORMAL_WINDOW_MS);
        assertThat(toldStates()).contains(MemberState.FAULTY);
    }

    @Test
    void linkBackAndLostAgain_shortensTheWindowAgain() {
        startWithAnsweredLinkLoss(BOTH);

        network.openLink(SELF_WIRE, PEER_WIRE);
        SwimManualNetwork.reportReconnected(node, PEER, PEER_WIRE);
        network.run(10 * PERIOD);

        network.hang(PEER_WIRE);
        loseLink();
        twoAccuse();
        network.run(PAUSE_MS);
        assertThat(held()).isEqualTo("FAULTY");
    }

    /// The transport reports the new loss before this node has seen the link up in between.
    @Test
    void linkLostAgain_withoutReconnectReport_shortensTheWindowAgain() {
        startWithAnsweredLinkLoss(BOTH);

        network.hang(PEER_WIRE);
        SwimManualNetwork.reportLinkLost(node, PEER);
        twoAccuse();
        network.run(PAUSE_MS);
        assertThat(held()).isEqualTo("FAULTY");
    }

    /// Missed pongs shorten the window for themselves; taken back, they leave the older, answered link loss as it was.
    @Test
    void missedPongsTakenBack_doNotRenewTheAnsweredLinkLoss() {
        startWithAnsweredLinkLoss(BOTH);

        network.hang(PEER_WIRE);
        SwimManualNetwork.reportUnresponsive(node, PEER);
        node.recordTransportHint(PEER, new TransportObservation.PeerResponsive(PEER));
        twoAccuse();
        network.run(PAUSE_MS);
        assertThat(held()).isEqualTo("SUSPECT");
    }

    @Test
    void missedPongsOfAnAnsweredPeer_shortenTheWindow() {
        startWithAnsweredLinkLoss(BOTH);

        network.hang(PEER_WIRE);
        SwimManualNetwork.reportUnresponsive(node, PEER);
        twoAccuse();
        network.run(PAUSE_MS);
        assertThat(held()).isEqualTo("FAULTY");
    }

    /// This node is cut off. An answer still under way arrives after the links were lost.
    @Test
    void allLinksLost_lateAnswer_peerBecomesUnreachableForThisNode() {
        startWithAnsweredLinkLoss(BOTH);
        network.closeLink(SELF_WIRE, RELAY_WIRE);
        SwimManualNetwork.reportLinkLost(node, RELAY);
        network.hang(RELAY_WIRE);
        network.hang(PEER_WIRE);

        assertThat(unreachableWithin(PAST_THE_NORMAL_WINDOW_MS)).containsExactlyInAnyOrder(PEER, RELAY);
    }

    /// Every 20 s the peer misses the probes of 3 s.
    @Test
    void linkDownForMinutes_peerAnswers_isNeverFaultyNorUnreachable() {
        startWithAnsweredLinkLoss(BOTH);

        for (long passed = 0; passed < MINUTES_MS; passed += 20 * PERIOD) {
            network.hang(PEER_WIRE);
            assertThat(unreachableWithin(3 * PERIOD)).isEmpty();
            network.resume(PEER_WIRE);
            assertThat(unreachableWithin(5 * PERIOD)).isEmpty();
            assertThat(held()).isEqualTo("ALIVE");
            assertThat(unreachableWithin(12 * PERIOD)).isEmpty();
        }

        assertThat(toldStates()).doesNotContain(MemberState.FAULTY);
    }

    /// The transport reports a loss only for a link that was up: without one, this node's own word stays alone.
    @Test
    void linkThatNeverExisted_isNoEvidence() {
        start(BOTH);
        network.closeLink(SELF_WIRE, PEER_WIRE);
        network.run(10 * PERIOD);
        assertThat(held()).isEqualTo("ALIVE");

        network.hang(PEER_WIRE);

        assertThat(unreachableWithin(PAST_THE_NORMAL_WINDOW_MS)).isEmpty();
        assertThat(held()).isEqualTo("SUSPECT");
        assertThat(toldStates()).doesNotContain(MemberState.FAULTY);
    }

    /// The old process died with its link; the new one was reached over UDP only.
    @Test
    void newProcessUnderTheSameId_startsWithoutTheOldLinkLoss() {
        startWithAnsweredLinkLoss(BOTH);
        network.hang(PEER_WIRE);
        SwimManualNetwork.reportLinkLost(node, PEER);
        twoAccuse();
        network.run(PAST_THE_SWEEP_MS);
        assertThat(held()).as("instrument: the old process is removed").isEqualTo("ABSENT");

        network.resume(PEER_WIRE);
        gossip(MemberState.ALIVE, 5, Option.none());
        network.run(10 * PERIOD);
        assertThat(held()).isEqualTo("ALIVE");
        var toldBefore = toldStates().size();

        network.hang(PEER_WIRE);

        assertThat(unreachableWithin(PAST_THE_NORMAL_WINDOW_MS)).isEmpty();
        assertThat(held()).isEqualTo("SUSPECT");
        assertThat(toldStates().subList(toldBefore, toldStates().size())).doesNotContain(MemberState.FAULTY);
    }

    private void start(Map<NodeId, Integer> peers) {
        network = new SwimManualNetwork();
        peers.forEach(network::answerPings);
        node = network.node(SELF, SELF_WIRE, 1, SUSPECT_MS, 0, peers);
        network.run(10 * PERIOD);
        assertThat(held()).as("instrument: the peer answered").isEqualTo("ALIVE");
    }

    /// The link to the peer has been down for a minute, and the peer has answered since.
    private void startWithAnsweredLinkLoss(Map<NodeId, Integer> peers) {
        start(peers);
        loseLink();
        assertThat(held()).as("instrument: the loss was reported").isEqualTo("SUSPECT");
        network.run(60 * PERIOD);
        assertThat(held()).as("instrument: the peer answered since").isEqualTo("ALIVE");
    }

    private void loseLink() {
        network.closeLink(SELF_WIRE, PEER_WIRE);
        SwimManualNetwork.reportLinkLost(node, PEER);
    }

    private void twoAccuse() {
        gossip(MemberState.SUSPECT, 1, Option.some(WITNESS));
        gossip(MemberState.SUSPECT, 1, Option.some(OTHER));
    }

    private Set<NodeId> unreachableWithin(long millis) {
        var seen = new HashSet<NodeId>();

        for (long passed = 0; passed < millis; passed += PERIOD) {
            network.run(PERIOD);
            BOTH.keySet().stream().filter(node::isUnreachableForMe).forEach(seen::add);
        }

        return seen;
    }

    private void gossip(MemberState state, long incarnation, Option<NodeId> accuser) {
        var update = MembershipUpdate.membershipUpdate(PEER,
                                                       state,
                                                       incarnation,
                                                       SwimManualNetwork.addressOf(PEER_WIRE),
                                                       0L,
                                                       Map.of(),
                                                       accuser);

        node.onMessage(SwimManualNetwork.addressOf(RELAY_WIRE), new Ping(RELAY, 1L, List.of(update)));
    }

    private String held() {
        return SwimManualNetwork.stateOf(node, PEER);
    }

    private List<MemberState> toldStates() {
        return network.toldBy(SELF_WIRE, PEER)
                      .stream()
                      .map(MembershipUpdate::state)
                      .toList();
    }
}
