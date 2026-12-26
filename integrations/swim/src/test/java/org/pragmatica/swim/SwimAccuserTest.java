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

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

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
    private static final NodeId OTHER = new NodeId("n004");
    private static final int SELF_WIRE = 1;
    private static final int SUSPECT_WIRE = 2;
    private static final int RELAY_WIRE = 3;
    /// So many living peers that 40 s pass between two probes of the suspect: this node adds no accusation of its own.
    private static final int CROWD = 38;
    private static final long CROWD_ROUND_MS = (CROWD + 2) * PERIOD;
    private static final long CROWD_WINDOW_MS = 15 * PERIOD;

    private SwimManualNetwork network;
    private SwimProtocol node;

    @BeforeEach
    void startNode() {
        startNode(SELF);
    }

    private void startNode(NodeId id) {
        network = new SwimManualNetwork();
        node = network.node(id, SELF_WIRE, 1, 10 * PERIOD, 0, Map.of(SUSPECT, SUSPECT_WIRE, RELAY, RELAY_WIRE));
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

    /// The entry a holder adds to its ack to the suspect (#4797), when its gossip buffer has the suspicion no more. Heard
    /// by the accuser it is no second witness; heard by another node that accuses the suspect itself, it is.
    @Test
    void suspicionToldToTheSuspect_namesItsAccuser_andCountsAsThatOneWitness() {
        gossip(MemberState.SUSPECT, Option.some(WITNESS));
        sendOutAllGossip();
        var toldBefore = network.toldBy(SELF_WIRE, SUSPECT).size();

        pingFrom(RELAY, RELAY_WIRE, List.of());
        assertThat(network.toldBy(SELF_WIRE, SUSPECT)).as("control: the gossip buffer has it no more").hasSize(toldBefore);

        pingFrom(SUSPECT, SUSPECT_WIRE, List.of());
        assertThat(network.toldBy(SELF_WIRE, SUSPECT)).hasSize(toldBefore + 1);
        var told = network.toldBy(SELF_WIRE, SUSPECT).getLast();

        assertThat(told.state()).isEqualTo(MemberState.SUSPECT);
        assertThat(told.accuser()).isEqualTo(Option.some(WITNESS));

        startNode(WITNESS);
        pingFrom(RELAY, RELAY_WIRE, List.of(told));
        pingFrom(SUSPECT, SUSPECT_WIRE, List.of());
        assertThat(network.toldBy(SELF_WIRE, SUSPECT).getLast().state()).isEqualTo(MemberState.SUSPECT);
        assertThat(network.toldBy(SELF_WIRE, SUSPECT).getLast().accuser()).as("its own name coming back is no failed probe of its own")
                  .isEqualTo(Option.none());

        accuseAndHear(WITNESS, told);
        assertThat(held()).isEqualTo("SUSPECT");
        assertThat(toldStates()).doesNotContain(MemberState.FAULTY);

        accuseAndHear(OTHER, told);
        assertThat(toldStates()).contains(MemberState.FAULTY);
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

    /// The suspect refuted the first accusation by a newer incarnation and this node missed that. The first accuser says
    /// nothing about the newer incarnation, so the one who accuses that is alone.
    @Test
    void accuserOfAnOlderIncarnation_isNoWitnessForTheNewerOne() {
        startNodeInCrowd();
        gossip(MemberState.SUSPECT, 1, Option.some(WITNESS));
        network.run(PERIOD);
        gossip(MemberState.SUSPECT, 2, Option.some(OTHER));
        network.run(CROWD_WINDOW_MS + 5 * PERIOD);

        assertNoOwnAccusation();
        assertThat(held()).isEqualTo("SUSPECT");
        assertThat(toldStates()).doesNotContain(MemberState.FAULTY);

        gossip(MemberState.SUSPECT, 2, Option.some(WITNESS));
        network.run(2 * PERIOD);

        assertNoOwnAccusation();
        assertThat(toldStates()).as("control: the second witness of the same incarnation decides").contains(MemberState.FAULTY);
    }

    /// An old echo of this node's own accusation: its probe has not failed in this suspicion, so its name counts for nothing.
    @Test
    void ownNameInGossip_withoutAFailedProbe_isNoWitness() {
        startNodeInCrowd();
        gossip(MemberState.SUSPECT, Option.some(WITNESS));
        gossip(MemberState.SUSPECT, Option.some(SELF));
        network.run(CROWD_WINDOW_MS + 5 * PERIOD);

        assertNoOwnAccusation();
        assertThat(held()).isEqualTo("SUSPECT");
        assertThat(toldStates()).doesNotContain(MemberState.FAULTY);

        gossip(MemberState.SUSPECT, Option.some(OTHER));
        network.run(2 * PERIOD);

        assertNoOwnAccusation();
        assertThat(toldStates()).as("control: the name of another node decides").contains(MemberState.FAULTY);
    }

    @Test
    void suspicionOfANewerIncarnation_runsItsWholeWindow() {
        startNodeInCrowd();
        gossip(MemberState.SUSPECT, 1, Option.some(WITNESS));
        network.run(10 * PERIOD);
        gossip(MemberState.SUSPECT, 2, Option.some(OTHER));
        gossip(MemberState.SUSPECT, 2, Option.some(WITNESS));
        network.run(10 * PERIOD);

        assertNoOwnAccusation();
        assertThat(held()).isEqualTo("SUSPECT");
        assertThat(toldStates()).doesNotContain(MemberState.FAULTY);

        network.run(7 * PERIOD);

        assertNoOwnAccusation();
        assertThat(toldStates()).as("control: the window counts from the newer accusation").contains(MemberState.FAULTY);
    }

    @Test
    void ownAccusation_isNotPassedOnUnderANewerIncarnation() {
        awaitOwnAccusation();
        gossip(MemberState.SUSPECT, 2, Option.some(OTHER));
        pingFrom(SUSPECT, SUSPECT_WIRE, List.of());

        assertThat(accusersToldAt(2)).isNotEmpty().containsOnly(Option.some(OTHER));

        network.run(10 * PERIOD);

        assertThat(accusersToldAt(2)).as("control: its next failed probe accuses the newer incarnation").contains(Option.some(SELF));
    }

    /// This node among living peers that answer it. The suspect has just answered as well and falls silent now.
    private void startNodeInCrowd() {
        var peers = new HashMap<>(Map.of(SUSPECT, SUSPECT_WIRE, RELAY, RELAY_WIRE));

        IntStream.range(0, CROWD).forEach(i -> peers.put(new NodeId("p%03d".formatted(i)), 100 + i));
        network = new SwimManualNetwork();
        peers.forEach(network::answerPings);
        node = network.node(SELF, SELF_WIRE, 1, 5 * PERIOD, 0, peers);
        network.run(CROWD_ROUND_MS + PERIOD + PERIOD / 2);
        network.hang(SUSPECT_WIRE);
        gossip(MemberState.ALIVE, Option.none());
        assertThat(held()).as("instrument: the suspect answered so far").isEqualTo("ALIVE");
    }

    private void assertNoOwnAccusation() {
        assertThat(network.toldBy(SELF_WIRE, SUSPECT)).as("instrument: this node's own probe is no witness here")
                  .noneMatch(update -> update.accuser().equals(Option.some(SELF)));
    }

    private List<Option<NodeId>> accusersToldAt(long incarnation) {
        return network.toldBy(SELF_WIRE, SUSPECT)
                      .stream()
                      .filter(update -> isSuspicion(update) && update.incarnation() == incarnation)
                      .map(MembershipUpdate::accuser)
                      .toList();
    }

    /// No time passes, so this node's own probe does not fail meanwhile.
    private void sendOutAllGossip() {
        for (int i = 0; i < 100; i++) {
            pingFrom(RELAY, RELAY_WIRE, List.of());
        }
    }

    /// A new node `observer`, whose own probe of the suspect fails and which then hears `update`.
    private void accuseAndHear(NodeId observer, MembershipUpdate update) {
        startNode(observer);
        awaitOwnAccusation();
        pingFrom(RELAY, RELAY_WIRE, List.of(update));
        network.run(PAST_EVERY_WINDOW_MS);
    }

    private void awaitOwnAccusation() {
        for (int i = 0; i < 30 && !held().equals("SUSPECT"); i++) {
            network.run(PERIOD);
        }

        assertThat(held()).as("instrument: this node suspects the silent one by its own probe").isEqualTo("SUSPECT");
    }

    private void gossip(MemberState state, Option<NodeId> accuser) {
        gossip(state, 1, accuser);
    }

    private void gossip(MemberState state, long incarnation, Option<NodeId> accuser) {
        var update = MembershipUpdate.membershipUpdate(SUSPECT,
                                                       state,
                                                       incarnation,
                                                       SwimManualNetwork.addressOf(SUSPECT_WIRE),
                                                       0L,
                                                       Map.of(),
                                                       accuser);

        pingFrom(RELAY, RELAY_WIRE, List.of(update));
    }

    private void pingFrom(NodeId sender, int wire, List<MembershipUpdate> updates) {
        node.onMessage(SwimManualNetwork.addressOf(wire), new Ping(sender, 1L, updates));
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
