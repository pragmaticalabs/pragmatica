// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.fsm;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.statemachine.FsmObserver;
import org.pragmatica.testing.ControlledTime;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static org.assertj.core.api.Assertions.assertThat;


/// #4804: a member that SWIM reports faulty is Unreachable. Nothing final happens to it and it gets no new work; a sign of life makes it a
/// Member again and nothing needs repair. Only the end of the window makes it Dead. A merely suspected member keeps its work.
class UnreachableMemberTest {
    private static final NodeId A = new NodeId("node-a");
    private static final NodeId B = new NodeId("node-b");
    private static final TimeSpan WINDOW = TimeSpan.timeSpan(15).seconds();
    private static final TimeSpan INSIDE_WINDOW = TimeSpan.timeSpan(14).seconds();
    private static final TimeSpan REST_OF_WINDOW = TimeSpan.timeSpan(2).seconds();

    /// The test owns the clock of the window.
    @RegisterExtension
    final ControlledTime time = ControlledTime.controlledTime();

    private final MembershipFsm manager = MembershipFsm.membershipFsm(FsmObserver.noop(), System::currentTimeMillis, Long.MAX_VALUE, WINDOW);

    @Nested
    class State {
        @Test
        void faultyMember_isUnreachable() {
            twoCoreMembers();

            manager.onSwimFaulty(A, 2L);

            assertThat(manager.memberStates()).containsEntry(A, "Unreachable").containsEntry(B, "Member");
        }

        /// Control: suspicion alone is not unreachable.
        @Test
        void suspectedMember_isSuspect() {
            twoCoreMembers();

            manager.onSwimSuspect(A, 2L);

            assertThat(manager.memberStates()).containsEntry(A, "Suspect");
        }

        @Test
        void faultyThenHealthy_isOneTransitionOutAndOneBack() {
            twoCoreMembers();
            var transitions = transitionsOfA();

            manager.onSwimFaulty(A, 2L);
            manager.onSwimHealthy(A, 3L);

            assertThat(transitions).containsExactly("Member>Unreachable", "Unreachable>Member");
        }

        /// Control: the listener sees one transition out and one back for a suspicion.
        @Test
        void suspectThenHealthy_isOneTransitionOutAndOneBack() {
            twoCoreMembers();
            var transitions = transitionsOfA();

            manager.onSwimSuspect(A, 2L);
            manager.onSwimHealthy(A, 3L);

            assertThat(transitions).containsExactly("Member>Suspect", "Suspect>Member");
        }
    }

    @Nested
    class Window {
        /// The link is never reported lost: the faulty report alone starts the window.
        @Test
        void faultyMemberWithItsLinkUp_isDeadWhenTheWindowEnds() {
            twoCoreMembers();

            manager.onSwimFaulty(A, 2L);
            time.advance(INSIDE_WINDOW);
            assertThat(manager.memberStates()).as("inside the window").doesNotContainEntry(A, "Dead");
            time.advance(REST_OF_WINDOW);

            assertThat(manager.memberStates()).as("the window ended").containsEntry(A, "Dead");
        }

        /// Control: the same clock ends the window of a member that lost its link too.
        @Test
        void faultyMemberWithItsLinkLost_isDeadWhenTheWindowEnds() {
            twoCoreMembers();

            manager.onSwimFaulty(A, 2L);
            manager.onLivenessGone(A);
            time.advance(INSIDE_WINDOW);
            assertThat(manager.memberStates()).as("inside the window").doesNotContainEntry(A, "Dead");
            time.advance(REST_OF_WINDOW);

            assertThat(manager.memberStates()).as("the window ended").containsEntry(A, "Dead");
        }

        /// Control: a sign of life inside the window ends it.
        @Test
        void faultyMemberSeenAgainInsideTheWindow_staysAMember() {
            twoCoreMembers();

            manager.onSwimFaulty(A, 2L);
            time.advance(INSIDE_WINDOW);
            manager.onSwimHealthy(A, 3L);
            time.advance(WINDOW);

            assertThat(manager.memberStates()).containsEntry(A, "Member");
        }
    }

    @Nested
    class NewWork {
        @Test
        void faultyMember_isNotForwardable_untilItIsSeenAgain() {
            twoCoreMembers();

            manager.onSwimFaulty(A, 2L);
            assertThat(manager.forwardableMembers(List.of(A, B))).as("no new request goes to it").containsExactly(B);
            manager.onSwimHealthy(A, 3L);

            assertThat(manager.forwardableMembers(List.of(A, B))).containsExactly(A, B);
        }

        @Test
        void faultyMember_isNotDhtRoutable_untilItIsSeenAgain() {
            twoCoreMembers();

            manager.onSwimFaulty(A, 2L);
            assertThat(manager.dhtRoutableMembers()).as("no new replica operation goes to it").containsExactly(B);
            manager.onSwimHealthy(A, 3L);

            assertThat(manager.dhtRoutableMembers()).containsExactlyInAnyOrder(A, B);
        }

        /// Control: a suspected member keeps its work.
        @Test
        void suspectedMember_isForwardableAndDhtRoutable() {
            twoCoreMembers();

            manager.onSwimSuspect(A, 2L);

            assertThat(manager.forwardableMembers(List.of(A, B))).containsExactly(A, B);
            assertThat(manager.dhtRoutableMembers()).containsExactlyInAnyOrder(A, B);
        }
    }

    /// Guards, green before the state exists: they fail if the new state leaves the counted set, the dial set or the departure listener wrong.
    @Nested
    class NothingFinal {
        @Test
        void faultyMember_isStillDialed() {
            twoCoreMembers();

            manager.onSwimFaulty(A, 2L);

            assertThat(manager.desiredConnections()).extracting(PeerTarget::id).containsExactlyInAnyOrder(A, B);
        }

        @Test
        void faultyMember_isCountedAndNotDeparted_insideTheWindow() {
            twoCoreMembers();
            var departed = new ArrayList<NodeId>();
            var deltas = new ArrayList<MembershipDeltaEdge>();
            manager.onConfirmedDeparture(departed::add);
            manager.onMembershipDelta(deltas::add);

            manager.onSwimFaulty(A, 2L);
            time.advance(INSIDE_WINDOW);

            assertThat(manager.countedMembers()).containsExactlyInAnyOrder(A, B);
            assertThat(departed).isEmpty();
            assertThat(deltas).isEmpty();
        }
    }

    private void twoCoreMembers() {
        List.of(A, B).forEach(this::coreMember);
        assertThat(manager.memberStates()).as("precondition").containsEntry(A, "Member").containsEntry(B, "Member");
    }

    private void coreMember(NodeId id) {
        manager.onMemberDescriptor(NodeInfo.nodeInfo(id, new NodeAddress(id.id(), 6000), Map.of(NodeInfo.LABEL_ROLE, "core")));
        manager.onSwimHealthy(id, 1L);
    }

    private List<String> transitionsOfA() {
        var transitions = new ArrayList<String>();

        manager.onTransition(transition -> recordTransitionOfA(transitions, transition));

        return transitions;
    }

    private static void recordTransitionOfA(List<String> transitions, MembershipTransitionRecord transition) {
        if (transition.nodeId().equals(A)) {
            transitions.add(transition.fromState() + ">" + transition.toState());
        }
    }
}
