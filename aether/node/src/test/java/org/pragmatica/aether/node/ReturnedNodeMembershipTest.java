// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.node.assembly.MembershipAssembly;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.swim.SwimManualNetwork;
import org.pragmatica.swim.SwimMember.MemberState;
import org.pragmatica.swim.SwimMessage.Ack;
import org.pragmatica.swim.SwimMessage.MembershipUpdate;
import org.pragmatica.swim.SwimMessage.Ping;
import org.pragmatica.swim.SwimProtocol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.swim.SwimManualNetwork.addressOf;
import static org.pragmatica.swim.SwimManualNetwork.stateOf;

/// #4643: a node that is connected and answers again after a cut must not stay dead in the leader's member record. Real
/// SWIM protocols on a manual clock and wire; the leader's observations reach a real [MembershipFsm] through the
/// production router. Every precondition has its own assertion, so a failure of the last one is the defect.
class ReturnedNodeMembershipTest {
    private static final NodeId LEADER = new NodeId("core-leader");
    private static final NodeId RETURNED = new NodeId("core-returned");
    private static final NodeId HELPER = new NodeId("core-helper");
    /// Addresses on the in-memory wire; no socket is opened.
    private static final int LEADER_WIRE = 1;
    private static final int RETURNED_WIRE = 2;
    private static final int HELPER_WIRE = 3;
    private static final long INCARNATION = 100;
    private static final long SUSPECT_MS = 5_000;
    private static final long SETTLE_MS = 3_000;
    private static final long CUT_LIMIT_MS = 10_000;
    /// Shorter than the residency of a dead SWIM entry (3 x SUSPECT_MS), so a reopening here does not come from the sweep.
    private static final long WITHIN_RESIDENCY_MS = 12_000;
    private static final String MEMBER = "Member";
    private static final String DEAD = "Dead";

    private final SwimManualNetwork network = new SwimManualNetwork();
    private final MembershipFsm record = MembershipFsm.membershipFsm();

    /// The suspected order after a death SWIM itself declared: the answer to a probe sent before the verdict, then newer
    /// gossip.
    @Test
    void lateAckThenNewerGossip_reopensTheRecord_afterSwimDeclaredTheDeath() {
        var leader = leaderWithScriptedPeers();
        var probe = network.lastPingTo(RETURNED_WIRE).unwrap();

        // A connected link would contradict the gossiped verdict and hold the node SUSPECT.
        network.cut(LEADER_WIRE, RETURNED_WIRE);
        gossipAboutReturned(leader, MemberState.FAULTY, INCARNATION);
        assertThat(stateOf(leader, RETURNED)).as("precondition: SWIM holds the node dead").isEqualTo("FAULTY");
        assertThat(recordOf(RETURNED)).as("precondition: so does the record").isEqualTo(DEAD);

        ackThenNewerGossip(leader, probe);
    }

    /// The suspected step on its own: the record is dead while SWIM only suspects the node. The departure is handed to the
    /// record directly; that production reaches this state is not shown here.
    @Test
    void lateAckThenNewerGossip_reopensTheRecord_whenSwimOnlySuspectedTheNode() {
        var leader = leaderWithScriptedPeers();
        var probe = network.lastPingTo(RETURNED_WIRE).unwrap();

        gossipAboutReturned(leader, MemberState.SUSPECT, INCARNATION);
        record.onSwimDeparted(RETURNED, INCARNATION);
        assertThat(stateOf(leader, RETURNED)).as("precondition: SWIM only suspects the node").isEqualTo("SUSPECT");
        assertThat(recordOf(RETURNED)).as("precondition: the record is dead").isEqualTo(DEAD);

        ackThenNewerGossip(leader, probe);
    }

    /// The leader and the returned node declare each other dead during the cut; the helper only suspects both, so after
    /// the heal it probes both and they probe it. All three links are up again, and the record must reopen while the
    /// leader's SWIM entry is still resident, i.e. before the sweep. What the helper hears first depends on when the three
    /// nodes tick, so every row fixes the ticks of two nodes relative to the leader's.
    @ParameterizedTest(name = "returned ticks {0} ms and helper {1} ms after the leader, both ends lost the helper too: {2}")
    @MethodSource("tickPhases")
    void mutualDeathVerdict_reopensTheRecordBeforeTheSweep_whenTheHelperOnlySuspectedBoth(long returnedPhase, long helperPhase, boolean helperLost) {
        var leader = leader();
        var returned = network.node(RETURNED, RETURNED_WIRE, INCARNATION, SUSPECT_MS, returnedPhase, Map.of(LEADER, LEADER_WIRE, HELPER, HELPER_WIRE));
        var helper = network.node(HELPER, HELPER_WIRE, INCARNATION, SUSPECT_MS, helperPhase, Map.of(LEADER, LEADER_WIRE, RETURNED, RETURNED_WIRE));

        network.run(SETTLE_MS);
        assertThat(List.of(stateOf(leader, RETURNED), stateOf(leader, HELPER), stateOf(returned, LEADER), stateOf(helper, LEADER), stateOf(helper, RETURNED)))
                  .as("precondition: every node holds every other alive").containsOnly("ALIVE");
        assertThat(recordOf(RETURNED)).as("precondition: the node starts as a member").isEqualTo(MEMBER);

        cutAllLinks();
        SwimManualNetwork.reportLinkLost(leader, RETURNED);
        SwimManualNetwork.reportLinkLost(returned, LEADER);
        if (helperLost) {
            SwimManualNetwork.reportLinkLost(leader, HELPER);
            SwimManualNetwork.reportLinkLost(returned, HELPER);
        }
        runUntilMutualDeath(leader, returned);
        assertThat(stateOf(leader, RETURNED)).as("precondition: the leader declared the node dead").isEqualTo("FAULTY");
        assertThat(stateOf(returned, LEADER)).as("precondition: the node declared the leader dead").isEqualTo("FAULTY");
        assertThat(recordOf(RETURNED)).as("precondition: the record is dead").isEqualTo(DEAD);
        assertThat(List.of(stateOf(helper, LEADER), stateOf(helper, RETURNED))).as("precondition: the helper only suspects both")
                  .containsOnly("SUSPECT");

        var healedAt = network.passedMs();
        network.healAll();
        SwimManualNetwork.reportReconnected(leader, RETURNED, RETURNED_WIRE);
        SwimManualNetwork.reportReconnected(returned, LEADER, LEADER_WIRE);
        if (helperLost) {
            SwimManualNetwork.reportReconnected(leader, HELPER, HELPER_WIRE);
            SwimManualNetwork.reportReconnected(returned, HELPER, HELPER_WIRE);
        }
        network.run(WITHIN_RESIDENCY_MS);
        assertThat(List.of(stateOf(helper, LEADER), stateOf(helper, RETURNED), stateOf(leader, HELPER), stateOf(returned, HELPER)))
                  .as("control: the links carry again, both nodes and the helper hold each other alive").containsOnly("ALIVE");
        assertThat(stateOf(leader, RETURNED)).as("control: the leader's entry was not swept yet").isNotEqualTo("ABSENT");
        assertThat(recordOf(RETURNED)).as("the node is connected and answers: its record must reopen; the leader holds it %s, it holds the leader %s; since the heal:\n%s",
                                          stateOf(leader, RETURNED),
                                          stateOf(returned, LEADER),
                                          network.historyOf(RETURNED, healedAt))
                  .isNotEqualTo(DEAD);
    }

    private static Stream<Arguments> tickPhases() {
        return Stream.of(false, true)
                     .flatMap(helperLost -> phases().flatMap(returned -> phases().map(helper -> Arguments.of(returned, helper, helperLost))));
    }

    private static Stream<Long> phases() {
        return LongStream.of(0, 50, 100, 150).boxed();
    }

    private void cutAllLinks() {
        network.cut(LEADER_WIRE, RETURNED_WIRE);
        network.cut(LEADER_WIRE, HELPER_WIRE);
        network.cut(RETURNED_WIRE, HELPER_WIRE);
    }

    private void runUntilMutualDeath(SwimProtocol leader, SwimProtocol returned) {
        for (long passed = 0; passed < CUT_LIMIT_MS && !isMutualDeath(leader, returned); passed += SwimManualNetwork.PERIOD_MS) {
            network.run(SwimManualNetwork.PERIOD_MS);
        }
    }

    private static boolean isMutualDeath(SwimProtocol leader, SwimProtocol returned) {
        return stateOf(leader, RETURNED).equals("FAULTY") && stateOf(returned, LEADER).equals("FAULTY");
    }

    private void ackThenNewerGossip(SwimProtocol leader, long probe) {
        leader.onMessage(addressOf(RETURNED_WIRE), Ack.ack(RETURNED, probe, List.of()));
        assertThat(recordOf(RETURNED)).as("precondition: an answer at the old incarnation does not reopen the record").isEqualTo(DEAD);

        gossipAboutReturned(leader, MemberState.ALIVE, INCARNATION + 1);
        assertThat(stateOf(leader, RETURNED)).as("precondition: SWIM holds the node alive again").isEqualTo("ALIVE");
        assertThat(recordOf(RETURNED)).as("the node lives at a newer incarnation: its record must reopen").isNotEqualTo(DEAD);
    }

    /// The leader, with the two peers played by the test: both were heard alive, and one probe to the returned node is open.
    private SwimProtocol leaderWithScriptedPeers() {
        var leader = leader();

        leader.onMessage(addressOf(HELPER_WIRE), pingFromHelper(HELPER, MemberState.ALIVE, INCARNATION, HELPER_WIRE));
        gossipAboutReturned(leader, MemberState.ALIVE, INCARNATION);
        assertThat(recordOf(RETURNED)).as("precondition: the node starts as a member").isEqualTo(MEMBER);
        // Two rounds, one per peer; the younger probe is still inside its timeout.
        network.run(2 * SwimManualNetwork.PERIOD_MS);
        assertThat(network.lastPingTo(RETURNED_WIRE).isPresent()).as("precondition: the node was probed").isTrue();

        return leader;
    }

    private SwimProtocol leader() {
        record.seed(Set.of(RETURNED, HELPER));
        var leader = network.node(LEADER, LEADER_WIRE, INCARNATION, SUSPECT_MS, 0, Map.of(RETURNED, RETURNED_WIRE, HELPER, HELPER_WIRE));

        leader.addObservationListener(observation -> MembershipAssembly.routeSwimEdgeToMembershipFsm(observation, record));

        return leader;
    }

    private static void gossipAboutReturned(SwimProtocol leader, MemberState state, long incarnation) {
        leader.onMessage(addressOf(HELPER_WIRE), pingFromHelper(RETURNED, state, incarnation, RETURNED_WIRE));
    }

    private static Ping pingFromHelper(NodeId subject, MemberState state, long incarnation, int port) {
        return new Ping(HELPER, 1L, List.of(MembershipUpdate.membershipUpdate(subject, state, incarnation, addressOf(port))));
    }

    private String recordOf(NodeId node) {
        return record.memberStates().get(node);
    }
}
