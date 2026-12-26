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

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.swim.SwimMember.MemberState;
import org.pragmatica.swim.SwimMessage.MembershipUpdate;
import org.pragmatica.swim.SwimMessage.Ping;

import static org.assertj.core.api.Assertions.assertThat;

/// #4798: who counts as a witness is the node a gossiped suspicion names, not the one that sends it. One real node; the
/// suspect was healthy once and answers nothing, its link stays connected, so this node alone may not call it dead.
class SwimAccuserTest {
    private static final long PERIOD = SwimManualNetwork.PERIOD_MS;
    private static final long PAST_EVERY_WINDOW_MS = 200 * PERIOD;
    private static final NodeId SELF = new NodeId("n000");
    private static final NodeId SUSPECT = new NodeId("n001");
    private static final NodeId RELAY = new NodeId("n002");
    private static final NodeId WITNESS = new NodeId("n003");
    private static final int SELF_WIRE = 1;
    private static final int SUSPECT_WIRE = 2;
    private static final int RELAY_WIRE = 3;

    private SwimManualNetwork network;
    private SwimProtocol node;

    @BeforeEach
    void startNode() {
        network = new SwimManualNetwork();
        node = network.node(SELF, SELF_WIRE, 1, 10 * PERIOD, 0, Map.of(SUSPECT, SUSPECT_WIRE, RELAY, RELAY_WIRE));
        gossip(MemberState.ALIVE, Option.none());
    }

    @Test
    void ownAccusationRelayedBack_isNoSecondWitness() {
        awaitOwnAccusation();
        gossip(MemberState.SUSPECT, Option.some(SELF));
        network.run(PAST_EVERY_WINDOW_MS);

        assertThat(held()).isEqualTo("SUSPECT");
    }

    @Test
    void suspicionWithoutAccuser_isNoSecondWitness() {
        awaitOwnAccusation();
        gossip(MemberState.SUSPECT, Option.none());
        network.run(PAST_EVERY_WINDOW_MS);

        assertThat(held()).isEqualTo("SUSPECT");
    }

    /// The control of the two above: the same datagram from the same sender, naming another node.
    @Test
    void accusationOfAnotherNode_relayed_isTheSecondWitness() {
        awaitOwnAccusation();
        gossip(MemberState.SUSPECT, Option.some(WITNESS));
        network.run(PAST_EVERY_WINDOW_MS);

        assertThat(toldStates()).contains(MemberState.FAULTY);
    }

    @Test
    void relayedSuspicion_keepsItsAccuser() {
        gossip(MemberState.SUSPECT, Option.some(WITNESS));
        network.run(PERIOD);

        assertThat(network.toldBy(SELF_WIRE, SUSPECT)).filteredOn(SwimAccuserTest::isSuspicion)
                  .isNotEmpty()
                  .allMatch(update -> update.accuser().equals(Option.some(WITNESS)));
    }

    @Test
    void ownFailedProbe_isGossipedUnderOwnName() {
        awaitOwnAccusation();
        network.run(5 * PERIOD);

        assertThat(network.toldBy(SELF_WIRE, SUSPECT)).filteredOn(SwimAccuserTest::isSuspicion)
                  .isNotEmpty()
                  .allMatch(update -> update.accuser().equals(Option.some(SELF)));
    }

    @Test
    void heldVerdict_nothingFaultyIsGossiped() {
        awaitOwnAccusation();
        network.run(PAST_EVERY_WINDOW_MS);

        assertThat(held()).isEqualTo("SUSPECT");
        assertThat(toldStates()).contains(MemberState.SUSPECT).doesNotContain(MemberState.FAULTY);
    }

    /// The link is up, so a gossiped FAULTY is taken as an accusation only. It is gossiped again and again: each arrival
    /// must not start the suspicion anew, or this node never reaches its own verdict.
    @Test
    void contradictedFaulty_repeated_doesNotRestartTheSuspicion() {
        awaitOwnAccusation();

        for (int i = 0; i < 100; i++) {
            gossip(MemberState.FAULTY, Option.some(WITNESS));
            network.run(PERIOD);
        }

        assertThat(toldStates()).contains(MemberState.FAULTY);
    }

    private void awaitOwnAccusation() {
        for (int i = 0; i < 30 && !held().equals("SUSPECT"); i++) {
            network.run(PERIOD);
        }

        assertThat(held()).as("instrument: this node suspects the silent one by its own probe").isEqualTo("SUSPECT");
    }

    private void gossip(MemberState state, Option<NodeId> accuser) {
        var update = MembershipUpdate.membershipUpdate(SUSPECT,
                                                       state,
                                                       1,
                                                       SwimManualNetwork.addressOf(SUSPECT_WIRE),
                                                       0L,
                                                       Map.of(),
                                                       accuser);

        node.onMessage(SwimManualNetwork.addressOf(RELAY_WIRE), new Ping(RELAY, 1L, List.of(update)));
    }

    private String held() {
        return SwimManualNetwork.stateOf(node, SUSPECT);
    }

    private List<MemberState> toldStates() {
        return network.toldBy(SELF_WIRE, SUSPECT)
                      .stream()
                      .map(MembershipUpdate::state)
                      .toList();
    }

    private static boolean isSuspicion(MembershipUpdate update) {
        return update.state() == MemberState.SUSPECT;
    }
}
