// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;

import org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier.NodeSide;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingRule.DeliveredHeartbeat;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingRule.QuorumTimeout;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.A;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.B;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.BOOT;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.N;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.TIMEOUT;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.VOTERS;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.X;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.Y;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.applied;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.majority;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.minority;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.node;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.record;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.servesOnlyWithObservedMajority;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.serving;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.ticks;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.update;
import static org.assertj.core.api.Assertions.assertThat;


/// The node's quorum monitor against the model's `NodeReceiveHeartbeat` and `NodeQuorumTick`. Failing inputs:
/// NoServingWithoutQuorum, a minority ballot (one of three voters, two of four, ballots from non-voters) and a majority
/// ballot outside the serve phases; MinorityEventuallyHalts, `QuorumTimeout` ticks without progress on a serving node,
/// first and again after a majority heartbeat let it serve once more. A bounded exhaustive run checks both properties
/// over every input sequence of length 5.
class QuorumServingRuleTest {
    // --- NodeReceiveHeartbeat ----------------------------------------------------------------------------------------
    @Test
    void onHeartbeat_majorityWhileActive_servesAndRecordsTheBallots() {
        var node = serving();

        assertThat(node.quorum().serving()).isTrue();
        assertThat(node.quorum().lastBallotSlot()).isEqualTo(1);
        assertThat(node.quorum().observedVoters()).isEqualTo(VOTERS);
        assertThat(node.quorum().observedBallots()).containsExactlyInAnyOrder(N, A);
        assertThat(servesOnlyWithObservedMajority(node)).isTrue();
    }

    /// NoServingWithoutQuorum's failing input: the ballot of one voter out of three.
    @Test
    void onHeartbeat_minorityBallot_neverServes() {
        var node = QuorumServingRule.onHeartbeat(applied(NodePhase.ACTIVE, 2), minority(1));

        assertThat(node.quorum().serving()).isFalse();
        assertThat(node.quorum().lastBallotSlot()).isEqualTo(1);
    }

    /// Half of the voters is not a majority: two ballots of four voters.
    @Test
    void onHeartbeat_ballotsOfHalfTheVoters_neverServes() {
        var heartbeat = DeliveredHeartbeat.deliveredHeartbeat(1, Set.of(N, A, B, node("c")), Set.of(N, A));
        var node = QuorumServingRule.onHeartbeat(applied(NodePhase.ACTIVE, 2), heartbeat);

        assertThat(node.quorum().serving()).isFalse();
    }

    /// Ballots count only from the voters: two foreign ballots against three voters are not a majority.
    @Test
    void onHeartbeat_ballotsFromNonVoters_neverServes() {
        var heartbeat = DeliveredHeartbeat.deliveredHeartbeat(1, VOTERS, Set.of(X, Y));
        var node = QuorumServingRule.onHeartbeat(applied(NodePhase.ACTIVE, 2), heartbeat);

        assertThat(node.quorum().serving()).isFalse();
    }

    /// A serving node halts at once on a minority heartbeat; it does not wait for the timeout.
    @Test
    void onHeartbeat_minorityWhileServing_haltsAtOnce() {
        var node = QuorumServingRule.onHeartbeat(serving(), minority(2));

        assertThat(node.quorum().serving()).isFalse();
    }

    @Test
    void onHeartbeat_majorityWhileAdmitted_neverServes() {
        var node = QuorumServingRule.onHeartbeat(applied(NodePhase.ADMITTED, 1), majority(1));

        assertThat(node.quorum().serving()).isFalse();
    }

    @Test
    void onHeartbeat_slotNotNewerThanObserved_isIgnored() {
        var halted = QuorumServingRule.onHeartbeat(serving(), minority(2));
        var node = QuorumServingRule.onHeartbeat(halted, majority(2));

        assertThat(node).isEqualTo(halted);
    }

    @Test
    void onHeartbeat_nodeNotRunning_isIgnored() {
        var departed = NodeRecordApplier.applyRecord(applied(NodePhase.ACTIVE, 2),
                                                     update(record(NodePhase.DEPARTED, 3, BOOT)));
        var node = QuorumServingRule.onHeartbeat(departed, majority(1));

        assertThat(node).isEqualTo(departed);
    }

    // --- NodeQuorumTick ----------------------------------------------------------------------------------------------
    /// MinorityEventuallyHalts' failing input: `QuorumTimeout` ticks pass with no majority heartbeat. The node serves
    /// through the ticks before the last and halts on the tick that reaches the timeout.
    @Test
    void tick_quorumTimeoutTicksWithoutProgress_halts() {
        var beforeTimeout = ticks(serving(), TIMEOUT.ticks() - 1);
        var atTimeout = ticks(serving(), TIMEOUT.ticks());

        assertThat(beforeTimeout.quorum().serving()).isTrue();
        assertThat(atTimeout.quorum().serving()).isFalse();
        assertThat(atTimeout.quorum().noProgressTicks()).isEqualTo(TIMEOUT.ticks());
    }

    /// A majority heartbeat resets the count: a node that serves again after a halt halts again after `QuorumTimeout`
    /// further ticks (without the reset, the count stays at the timeout, the tick is never enabled again, and the node
    /// serves forever).
    @Test
    void tick_afterMajorityHeartbeatLetsAHaltedNodeServeAgain_haltsAgainAtTheTimeout() {
        var halted = ticks(serving(), TIMEOUT.ticks());
        var servingAgain = QuorumServingRule.onHeartbeat(halted, majority(2));
        var node = ticks(servingAgain, TIMEOUT.ticks());

        assertThat(servingAgain.quorum().serving()).isTrue();
        assertThat(servingAgain.quorum().noProgressTicks()).isZero();
        assertThat(node.quorum().serving()).isFalse();
    }

    @Test
    void tick_atTheTimeout_isNotEnabled() {
        var halted = ticks(serving(), TIMEOUT.ticks());

        assertThat(QuorumServingRule.tick(halted, TIMEOUT)).isEqualTo(halted);
    }

    @Test
    void tick_minorityHeartbeat_doesNotResetTheCount() {
        var ticked = ticks(serving(), 2);
        var node = QuorumServingRule.onHeartbeat(ticked, minority(2));

        assertThat(node.quorum().noProgressTicks()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void quorumTimeout_belowOneTick_isRefused(int ticks) {
        assertThat(QuorumTimeout.quorumTimeout(ticks).isFailure()).isTrue();
    }

    // --- serves (S4) -------------------------------------------------------------------------------------------------
    /// S4's failing input: a halted node refuses a verified immutable global DHT get. No write can have changed that
    /// value, so the halted node answers it.
    @Test
    void serves_haltedNode_answersAVerifiedImmutableGlobalGet() {
        var halted = ticks(serving(), TIMEOUT.ticks());

        assertThat(QuorumServingRule.serves(halted, QuorumServingRule.RequestClass.VERIFIED_IMMUTABLE_GLOBAL_GET)).isTrue();
    }

    @ParameterizedTest
    @EnumSource(value = QuorumServingRule.RequestClass.class, names = "VERIFIED_IMMUTABLE_GLOBAL_GET", mode = EnumSource.Mode.EXCLUDE)
    void serves_haltedNode_refusesEveryOtherClass(QuorumServingRule.RequestClass requestClass) {
        var halted = ticks(serving(), TIMEOUT.ticks());

        assertThat(QuorumServingRule.serves(halted, requestClass)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(QuorumServingRule.RequestClass.class)
    void serves_servingNode_answersEveryClass(QuorumServingRule.RequestClass requestClass) {
        assertThat(QuorumServingRule.serves(serving(), requestClass)).isTrue();
    }

    // --- Bounded exhaustive check ------------------------------------------------------------------------------------
    /// Every sequence of 5 node inputs (record applies through the lifecycle, majority and minority heartbeats, ticks),
    /// from a fresh node: NoServingWithoutQuorum's node conjuncts hold after every step, and `QuorumTimeout` ticks from
    /// any reached state leave the node halted (MinorityEventuallyHalts with the link cut for good).
    @Test
    void everyInputSequence_keepsNoServingWithoutQuorum_andHaltsAfterTheTimeout() {
        var visited = new ArrayList<NodeSide>();

        explore(NodeSideFixture.fresh(), 0, 5, visited);
        assertThat(visited).hasSizeGreaterThan(1000)
                  .allMatch(NodeSideFixture::servesOnlyWithObservedMajority)
                  .allMatch(node -> !ticks(node,
                                           TIMEOUT.ticks()).quorum()
                                          .serving());
        assertThat(visited).anyMatch(node -> node.quorum()
                                                 .serving());
    }

    private static final List<BiFunction<NodeSide, Integer, NodeSide>> INPUTS = List.of((node, step) -> apply(node,
                                                                                                              NodePhase.ADMITTED,
                                                                                                              step),
                                                                                        (node, step) -> apply(node,
                                                                                                              NodePhase.ACTIVE,
                                                                                                              step),
                                                                                        (node, step) -> apply(node,
                                                                                                              NodePhase.DRAINING,
                                                                                                              step),
                                                                                        (node, step) -> apply(node,
                                                                                                              NodePhase.DEPARTED,
                                                                                                              step),
                                                                                        (node, step) -> QuorumServingRule.onHeartbeat(node,
                                                                                                                                      majority(step)),
                                                                                        (node, step) -> QuorumServingRule.onHeartbeat(node,
                                                                                                                                      minority(step)),
                                                                                        (node, _) -> QuorumServingRule.tick(node,
                                                                                                                            TIMEOUT));

    private static NodeSide apply(NodeSide node, NodePhase phase, int step) {
        return NodeRecordApplier.applyRecord(node, update(record(phase, step, BOOT)));
    }

    private static void explore(NodeSide node, int step, int depth, List<NodeSide> visited) {
        visited.add(node);
        if (step == depth) {
            return;
        }

        for (var input : INPUTS) {
            explore(input.apply(node, step + 1), step + 1, depth, visited);
        }
    }
}
