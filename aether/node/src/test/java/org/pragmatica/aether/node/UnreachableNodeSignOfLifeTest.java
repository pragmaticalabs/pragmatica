// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.deployment.membership.fsm.MembershipTransitionRecord;
import org.pragmatica.aether.node.assembly.MembershipAssembly;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.swim.SwimManualNetwork;
import org.pragmatica.swim.SwimProtocol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.pragmatica.swim.SwimManualNetwork.stateOf;

/// #4804: an observer that lost only its own link to a healthy node must not remove it. Such a node is unreachable for the
/// observer, the observer goes on probing it, and a sign of life that comes through another node makes it a member again.
/// Real SWIM protocols on a manual clock and wire; the observer's observations reach a real [MembershipFsm] through the
/// production router. The link between the observer and the node stays cut to the end of every test.
///
/// At first neither sign of life can arrive: indirect probes of the node are lost, and the node is not told that it is
/// accused, so it does not raise its incarnation. Each test then lets exactly one of the two through.
class UnreachableNodeSignOfLifeTest {
    private static final NodeId OBSERVER = new NodeId("core-observer");
    private static final NodeId HEALTHY = new NodeId("core-healthy");
    private static final NodeId HELPER = new NodeId("core-helper");
    /// Addresses on the in-memory wire; no socket is opened.
    private static final int OBSERVER_WIRE = 1;
    private static final int HEALTHY_WIRE = 2;
    private static final int HELPER_WIRE = 3;
    private static final long INCARNATION = 100;
    private static final long SUSPECT_MS = 5_000;
    private static final long SETTLE_MS = 3_000;
    private static final long STATE_LIMIT_MS = 10_000;
    /// Five probe periods: with two peers the observer probes each of them at least twice.
    private static final long SILENCE_MS = 5 * SwimManualNetwork.PERIOD_MS;
    /// Shorter than the residency of a faulty SWIM entry (3 x SUSPECT_MS), so a return here does not come from the sweep.
    private static final long RETURN_LIMIT_MS = 6_000;

    private final SwimManualNetwork network = new SwimManualNetwork();
    private final MembershipFsm record = MembershipFsm.membershipFsm();
    private final List<String> transitions = new CopyOnWriteArrayList<>();
    private SwimProtocol observer;

    @BeforeEach
    void observerLosesItsLinkToAHealthyNode() {
        record.seed(Set.of(HEALTHY, HELPER));
        record.onTransition(this::noteTransition);
        observer = network.node(OBSERVER, OBSERVER_WIRE, INCARNATION, SUSPECT_MS, 0, Map.of(HEALTHY, HEALTHY_WIRE, HELPER, HELPER_WIRE));
        observer.addObservationListener(observation -> MembershipAssembly.routeSwimEdgeToMembershipFsm(observation, record));
        network.node(HEALTHY, HEALTHY_WIRE, INCARNATION, SUSPECT_MS, 50, Map.of(OBSERVER, OBSERVER_WIRE, HELPER, HELPER_WIRE));
        network.node(HELPER, HELPER_WIRE, INCARNATION, SUSPECT_MS, 100, Map.of(OBSERVER, OBSERVER_WIRE, HEALTHY, HEALTHY_WIRE));

        network.run(SETTLE_MS);
        assertThat(stateOf(observer, HEALTHY)).as("precondition: the observer holds the node alive").isEqualTo("ALIVE");
        assertThat(record.memberStates()).as("precondition: the node is a member").containsEntry(HEALTHY, "Member");

        transitions.clear();
        network.loseIndirectProbesOf(HEALTHY);
        network.hideAccusationsFrom(HEALTHY);
        network.cut(OBSERVER_WIRE, HEALTHY_WIRE);
        SwimManualNetwork.reportLinkLost(observer, HEALTHY);
    }

    @Test
    void unreachableNode_answersAnIndirectProbe_isAMemberAgain() {
        runUntilTheObserverHoldsTheNode("FAULTY");
        var probes = probesDuringTheSilence();

        network.passIndirectProbesOf(HEALTHY);
        runUntilTheNodeIsAMember();

        assertThat(incarnationAtTheObserver()).as("instrument: no higher incarnation reached the observer").isEqualTo(INCARNATION);
        assertProbedAndReturnedFrom("Unreachable", probes);
    }

    /// Control: the same answer ends a suspicion.
    @Test
    void suspectedNode_answersAnIndirectProbe_isAMemberAgain() {
        runUntilTheObserverHoldsTheNode("SUSPECT");
        var probes = probesDuringTheSilence();

        network.passIndirectProbesOf(HEALTHY);
        runUntilTheNodeIsAMember();

        assertThat(incarnationAtTheObserver()).as("instrument: no higher incarnation reached the observer").isEqualTo(INCARNATION);
        assertProbedAndReturnedFrom("Suspect", probes);
    }

    @Test
    void unreachableNode_higherIncarnationHeardFromAnotherNode_isAMemberAgain() {
        runUntilTheObserverHoldsTheNode("FAULTY");
        var probes = probesDuringTheSilence();

        network.showAccusationsTo(HEALTHY);
        runUntilTheNodeIsAMember();

        assertThat(incarnationAtTheObserver()).as("instrument: a higher incarnation reached the observer").isGreaterThan(INCARNATION);
        assertProbedAndReturnedFrom("Unreachable", probes);
    }

    /// Control: the same gossip ends a suspicion.
    @Test
    void suspectedNode_higherIncarnationHeardFromAnotherNode_isAMemberAgain() {
        runUntilTheObserverHoldsTheNode("SUSPECT");
        var probes = probesDuringTheSilence();

        network.showAccusationsTo(HEALTHY);
        runUntilTheNodeIsAMember();

        assertThat(incarnationAtTheObserver()).as("instrument: a higher incarnation reached the observer").isGreaterThan(INCARNATION);
        assertProbedAndReturnedFrom("Suspect", probes);
    }

    /// The last transition is the return, so a node that was given up in between and joined anew does not pass.
    private void assertProbedAndReturnedFrom(String state, long probes) {
        assertAll(() -> assertThat(probes).as("the observer goes on probing the node while it is %s", state).isPositive(),
                  () -> assertThat(transitions).as("the node returns from %s; the observer's SWIM holds it %s:\n%s",
                                                   state,
                                                   stateOf(observer, HEALTHY),
                                                   network.historyOf(HEALTHY, SETTLE_MS))
                                               .endsWith(state + ">Member"));
    }

    private void runUntilTheObserverHoldsTheNode(String state) {
        for (long passed = 0; passed < STATE_LIMIT_MS && !stateOf(observer, HEALTHY).equals(state); passed += SwimManualNetwork.PERIOD_MS) {
            network.run(SwimManualNetwork.PERIOD_MS);
        }

        assertThat(stateOf(observer, HEALTHY)).as("precondition: what the observer holds about the node").isEqualTo(state);
    }

    /// Stops at the return: the direct link stays cut, so a node that only gossip vouches for is suspected again later.
    private void runUntilTheNodeIsAMember() {
        for (long passed = 0; passed < RETURN_LIMIT_MS && !record.memberStates().get(HEALTHY).equals("Member"); passed += SwimManualNetwork.PERIOD_MS) {
            network.run(SwimManualNetwork.PERIOD_MS);
        }
    }

    private long probesDuringTheSilence() {
        var before = network.probesSent(OBSERVER, HEALTHY);

        network.run(SILENCE_MS);

        return network.probesSent(OBSERVER, HEALTHY) - before;
    }

    private long incarnationAtTheObserver() {
        return observer.members().get(HEALTHY).incarnation();
    }

    private void noteTransition(MembershipTransitionRecord transition) {
        if (transition.nodeId().equals(HEALTHY)) {
            transitions.add(transition.fromState() + ">" + transition.toState());
        }
    }
}
