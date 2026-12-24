// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.BOOT;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.L1;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.L2;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.M;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.N;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.OTHER_BOOT;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.RING;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.TERM;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.ledBy;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.record;

/// The leader's join/departure step against the model's actions. Each invariant the step enforces has its failing input
/// here: A-2 (`admitStatic` on a FREED NodeId), DepartedNeverResurrects (`NodeReady(ep=5)` against `DEPARTED(ep=6)`, and
/// the input only the guard's epoch term refuses), NeverCommandDeadLife and the whole-set re-projection at failover.
class NodeLifecycleTest {
    // --- LeaderAdmitStatic -------------------------------------------------------------------------------------------

    @Test
    void admitStatic_freshNodeId_commitsAdmittedRecordAtEpochOneUnderLeaderTerm() {
        var result = NodeLifecycle.step(ledBy(Map.of()), Input.AdmitStatic.admitStatic(N, BOOT, RING));
        var admitted = NodeRecord.admitted(BOOT, RING, TERM);

        assertThat(result.state()
                         .recordOf(N)).isEqualTo(Option.some(admitted));
        assertThat(admitted.phase()).isEqualTo(NodePhase.ADMITTED);
        assertThat(admitted.ep()).isEqualTo(1);
        assertThat(result.effects()).containsExactly(Effect.RecordUpdate.recordUpdate(N, admitted));
    }

    /// A-2's failing input: the NodeId's record is FREED (a tombstone). The model's `LeaderRejoinFreed` is not coded, so
    /// nothing re-admits it.
    @Test
    void admitStatic_freedNodeId_isRefused() {
        var state = ledBy(N, record(NodePhase.FREED, 7, BOOT));

        var result = NodeLifecycle.step(state, Input.AdmitStatic.admitStatic(N, OTHER_BOOT, RING));

        assertThat(result).isEqualTo(Transition.unchanged(state));
    }

    @ParameterizedTest
    @EnumSource(NodePhase.class)
    void admitStatic_nodeIdWithRecordInAnyPhase_isRefused(NodePhase phase) {
        var state = ledBy(N, record(phase, 3, BOOT));

        assertThat(NodeLifecycle.step(state, Input.AdmitStatic.admitStatic(N, OTHER_BOOT, RING))).isEqualTo(Transition.unchanged(state));
    }

    @Test
    void admitStatic_leaderNotReady_isRefused() {
        var state = ledBy(L1, record(NodePhase.ADMITTED, 1, BOOT));

        assertThat(NodeLifecycle.step(state, Input.AdmitStatic.admitStatic(N, BOOT, RING))).isEqualTo(Transition.unchanged(state));
    }

    // --- LeaderHandleNodeReady ---------------------------------------------------------------------------------------

    @Test
    void handleNodeReady_currentAdmittedLife_activatesAndPublishesTheRingView() {
        var state = ledBy(N, record(NodePhase.ADMITTED, 1, BOOT));

        var result = NodeLifecycle.step(state, Input.NodeReady.nodeReady(N, BOOT, 1));
        var active = record(NodePhase.ADMITTED, 1, BOOT).activated(TERM);

        assertThat(active.phase()).isEqualTo(NodePhase.ACTIVE);
        assertThat(active.ep()).isEqualTo(2);
        assertThat(result.state()
                         .ringEpochOf(RING)).isEqualTo(1);
        assertThat(result.effects()).containsExactly(Effect.RecordUpdate.recordUpdate(N, active),
                                                     Effect.RingViewUpdate.ringViewUpdate(RING, 1, Set.of(L1, N), Set.of(L1, N)));
    }

    /// DepartedNeverResurrects's failing input: a `NodeReady` sent at epoch 5, before the record departed at epoch 6.
    @Test
    void handleNodeReady_reportOlderThanDepartedRecord_isRefused() {
        var state = ledBy(N, record(NodePhase.DEPARTED, 6, BOOT));

        assertThat(NodeLifecycle.step(state, Input.NodeReady.nodeReady(N, BOOT, 5))).isEqualTo(Transition.unchanged(state));
    }

    /// The input only the guard's epoch term refuses: phase ADMITTED and boot token right, epoch stale. The mutant guard
    /// (the epoch term removed) admits it; the real one refuses it.
    @Test
    void isCurrentAdmittedLife_staleEpoch_isRefusedOnlyByTheEpochTerm() {
        var admitted = record(NodePhase.ADMITTED, 6, BOOT);
        var stale = Input.NodeReady.nodeReady(N, BOOT, 5);

        assertThat(withoutEpochTerm(admitted, stale)).as("control: the mutant guard admits the stale report").isTrue();
        assertThat(NodeLifecycle.isCurrentAdmittedLife(admitted, stale)).isFalse();
        assertThat(NodeLifecycle.step(ledBy(N, admitted), stale)).isEqualTo(Transition.unchanged(ledBy(N, admitted)));
    }

    @Test
    void handleNodeReady_otherBootToken_isRefused() {
        var state = ledBy(N, record(NodePhase.ADMITTED, 1, BOOT));

        assertThat(NodeLifecycle.step(state, Input.NodeReady.nodeReady(N, OTHER_BOOT, 1))).isEqualTo(Transition.unchanged(state));
    }

    @Test
    void handleNodeReady_unknownNodeId_isRefused() {
        var state = ledBy(Map.of());

        assertThat(NodeLifecycle.step(state, Input.NodeReady.nodeReady(N, BOOT, 1))).isEqualTo(Transition.unchanged(state));
    }

    /// DepartedNeverResurrects over every coded input: whatever arrives for a DEPARTED NodeId, its record stays DEPARTED
    /// at the same epoch.
    @Test
    void step_departedRecord_neverLeavesDepartedUnderAnyInput() {
        var departed = record(NodePhase.DEPARTED, 6, BOOT);
        var state = ledBy(N, departed);

        inputsFor(N).forEach(input -> assertThat(NodeLifecycle.step(state, input)
                                                              .state()
                                                              .recordOf(N)).as(input.toString())
                                                                           .isEqualTo(Option.some(departed)));
    }

    /// Every other conjunct holds (the record is the ADMITTED life the report names); only `LeaderReady` refuses.
    @Test
    void handleNodeReady_leaderNotReady_isRefused() {
        var state = ledBy(Map.of(L1, record(NodePhase.DEPARTED, 3, BOOT), N, record(NodePhase.ADMITTED, 1, BOOT)));

        assertThat(state.leaderReady()).as("control: the leader is not ready").isFalse();
        assertThat(NodeLifecycle.step(state, Input.NodeReady.nodeReady(N, BOOT, 1))).isEqualTo(Transition.unchanged(state));
    }

    // --- LeaderAdmittedJoinTimeout -----------------------------------------------------------------------------------

    @Test
    void admittedJoinTimeout_admittedRecord_departsNeverJoinedAndClearsLeaseAndEffects() {
        var state = ledBy(N, record(NodePhase.ADMITTED, 1, BOOT));

        var result = NodeLifecycle.step(state, Input.JoinTimeout.joinTimeout(N));
        var departed = record(NodePhase.ADMITTED, 1, BOOT).neverJoined(TERM);

        assertThat(departed.phase()).isEqualTo(NodePhase.DEPARTED);
        assertThat(departed.drainOutcome()).isEqualTo(DrainOutcome.NONE_NEVER_JOINED);
        assertThat(departed.ep()).isEqualTo(2);
        assertThat(result.state()
                         .deadLives()).containsExactly(Life.life(N, BOOT));
        assertThat(result.state()
                         .ringEpochOf(RING)).as("a never-joined node was in no view").isZero();
        assertThat(result.effects()).containsExactly(Effect.RecordUpdate.recordUpdate(N, departed),
                                                     Effect.RemoveNodeLease.removeNodeLease(N),
                                                     Effect.ClearOwnedEffects.clearOwnedEffects(N));
    }

    @Test
    void admittedJoinTimeout_activeRecord_isRefused() {
        var state = ledBy(N, record(NodePhase.ACTIVE, 2, BOOT));

        assertThat(NodeLifecycle.step(state, Input.JoinTimeout.joinTimeout(N))).isEqualTo(Transition.unchanged(state));
    }

    @Test
    void admittedJoinTimeout_leaderNotReady_isRefused() {
        var state = ledBy(Map.of(L1, record(NodePhase.DEPARTED, 3, BOOT), N, record(NodePhase.ADMITTED, 1, BOOT)));

        assertThat(state.leaderReady()).as("control: the leader is not ready").isFalse();
        assertThat(NodeLifecycle.step(state, Input.JoinTimeout.joinTimeout(N))).isEqualTo(Transition.unchanged(state));
    }

    // --- LeaderCommitUnplannedDepart ---------------------------------------------------------------------------------

    @Test
    void commitUnplannedDepart_activeRecord_departsAtRiskAndPublishesTheShrunkView() {
        var state = ledBy(N, record(NodePhase.ACTIVE, 2, BOOT));

        var result = NodeLifecycle.step(state, Input.UnplannedDepart.unplannedDepart(N));
        var departed = record(NodePhase.ACTIVE, 2, BOOT).departedUnplanned(TERM);

        assertThat(departed.phase()).isEqualTo(NodePhase.DEPARTED);
        assertThat(departed.ep()).isEqualTo(3);
        assertThat(departed.drainOutcome()).isEqualTo(DrainOutcome.NONE_UNPLANNED_FAILURE);
        assertThat(departed.atRiskLives()).containsExactly(BOOT);
        assertThat(result.state()
                         .deadLives()).containsExactly(Life.life(N, BOOT));
        assertThat(result.effects()).containsExactly(Effect.RecordUpdate.recordUpdate(N, departed),
                                                     Effect.RingViewUpdate.ringViewUpdate(RING, 1, Set.of(L1), Set.of(L1)),
                                                     Effect.RemoveNodeLease.removeNodeLease(N),
                                                     Effect.ClearOwnedEffects.clearOwnedEffects(N));
    }

    @Test
    void commitUnplannedDepart_admittedRecord_isRefused() {
        var state = ledBy(N, record(NodePhase.ADMITTED, 1, BOOT));

        assertThat(NodeLifecycle.step(state, Input.UnplannedDepart.unplannedDepart(N))).isEqualTo(Transition.unchanged(state));
    }

    @Test
    void commitUnplannedDepart_leaderNotReady_isRefused() {
        var state = ledBy(Map.of(L1, record(NodePhase.DEPARTED, 3, BOOT), N, record(NodePhase.ACTIVE, 2, BOOT)));

        assertThat(state.leaderReady()).as("control: the leader is not ready").isFalse();
        assertThat(NodeLifecycle.step(state, Input.UnplannedDepart.unplannedDepart(N))).isEqualTo(Transition.unchanged(state));
    }

    // --- LeaderHandlePeerDead ----------------------------------------------------------------------------------------

    /// NeverCommandDeadLife (INV-P F2): the commanded drain head dies, its command is gone in the same step, and the
    /// next queued member is not promoted by it.
    @Test
    void handlePeerDead_commandedDrainHead_clearsItsCommand() {
        var state = ledBy(Map.of(N,
                                 record(NodePhase.DRAINING, 3, BOOT, RING, 1),
                                 M,
                                 record(NodePhase.DRAINING, 3, OTHER_BOOT, RING, 2))).withProjectedPins();

        assertThat(state.commanded()).containsExactly(Map.entry(RING, Set.of(Life.life(N, BOOT))));

        var result = NodeLifecycle.step(state, Input.PeerDead.peerDead(N, BOOT));

        assertThat(result.state()
                         .commanded()).isEmpty();
        assertThat(result.state()
                         .deadLives()).containsExactly(Life.life(N, BOOT));
        assertThat(result.effects()).isEmpty();
    }

    @Test
    void handlePeerDead_leaderNotReady_isRefused() {
        var state = ledBy(L1, record(NodePhase.DEPARTED, 3, BOOT));

        assertThat(NodeLifecycle.step(state, Input.PeerDead.peerDead(N, BOOT))).isEqualTo(Transition.unchanged(state));
    }

    // --- LeaderFailover ----------------------------------------------------------------------------------------------

    /// INV-P F1 (`StalePinLeaderChange`): L1 -> L2 -> L1. Each activation recomputes the commanded set whole; a set the
    /// leader held before (here a stale command for a life that is no longer the head) is never inherited.
    @Test
    void failover_l1ToL2ToL1_raisesTheTermAndRecomputesTheCommandedSetWhole() {
        var stale = Map.of(RING, Set.of(Life.life(M, OTHER_BOOT)));
        var state = MembershipState.membershipState(Map.of(L1,
                                                           record(NodePhase.ACTIVE, 2, BOOT),
                                                           L2,
                                                           record(NodePhase.ACTIVE, 2, BOOT),
                                                           N,
                                                           record(NodePhase.DRAINING, 3, BOOT, RING, 1)),
                                                    Set.of(),
                                                    Option.some(L1),
                                                    TERM,
                                                    stale,
                                                    Map.of(),
                                                    Map.of(),
                                                    0,
                                                    Map.of(),
                                                    Set.of());

        var toL2 = NodeLifecycle.step(state, Input.Failover.failover(L2));
        var backToL1 = NodeLifecycle.step(toL2.state(), Input.Failover.failover(L1));

        assertThat(toL2.state()
                       .leader()).isEqualTo(Option.some(L2));
        assertThat(toL2.state()
                       .leaderTerm()).isEqualTo(2);
        assertThat(backToL1.state()
                           .leaderTerm()).isEqualTo(3);
        assertThat(toL2.state()
                       .commanded()).containsExactly(Map.entry(RING, Set.of(Life.life(N, BOOT))));
        assertThat(backToL1.state()
                           .commanded()).isEqualTo(toL2.state()
                                                       .commanded());
        assertThat(backToL1.effects()).isEmpty();
    }

    @Test
    void failover_toTheCurrentLeaderOrANonVoter_isRefused() {
        var state = ledBy(N, record(NodePhase.ADMITTED, 1, BOOT));

        assertThat(NodeLifecycle.step(state, Input.Failover.failover(L1))).isEqualTo(Transition.unchanged(state));
        assertThat(NodeLifecycle.step(state, Input.Failover.failover(N))).isEqualTo(Transition.unchanged(state));
    }

    /// The target is another committed voter (ACTIVE), so only `LeaderReady` refuses.
    @Test
    void failover_leaderNotReady_isRefused() {
        var state = ledBy(Map.of(L1, record(NodePhase.DEPARTED, 3, BOOT), L2, record(NodePhase.ACTIVE, 2, BOOT)));

        assertThat(state.leaderReady()).as("control: the leader is not ready").isFalse();
        assertThat(NodeLifecycle.step(state, Input.Failover.failover(L2))).isEqualTo(Transition.unchanged(state));
    }

    // --- LeaderBroadcastHeartbeat ------------------------------------------------------------------------------------

    @Test
    void broadcastHeartbeat_leaderReady_commitsTheNextSlotWithTheVoters() {
        var state = ledBy(Map.of(N, record(NodePhase.DRAINING, 3, BOOT), M, record(NodePhase.ADMITTED, 1, BOOT)));

        var result = NodeLifecycle.step(state, Input.HeartbeatTick.heartbeatTick());

        assertThat(result.state()
                         .committedSlot()).isEqualTo(1);
        assertThat(result.effects()).containsExactly(Effect.Heartbeat.heartbeat(1, Set.of(L1, N)));
    }

    @Test
    void broadcastHeartbeat_leaderNotReady_isRefused() {
        var state = ledBy(L1, record(NodePhase.DEPARTED, 3, BOOT));

        assertThat(NodeLifecycle.step(state, Input.HeartbeatTick.heartbeatTick())).isEqualTo(Transition.unchanged(state));
    }

    // --- helpers ------------------------------------------------------------------------------------------------------

    /// The mutant of [NodeLifecycle#isCurrentAdmittedLife]: the same guard with its epoch term removed.
    private static boolean withoutEpochTerm(NodeRecord record, Input.NodeReady ready) {
        return record.phase() == NodePhase.ADMITTED && record.boot() == ready.boot();
    }

    private static List<Input> inputsFor(NodeId node) {
        return List.of(Input.NodeReady.nodeReady(node, BOOT, 5),
                       Input.NodeReady.nodeReady(node, BOOT, 6),
                       Input.NodeReady.nodeReady(node, OTHER_BOOT, 6),
                       Input.AdmitStatic.admitStatic(node, OTHER_BOOT, RING),
                       Input.JoinTimeout.joinTimeout(node),
                       Input.UnplannedDepart.unplannedDepart(node),
                       Input.PeerDead.peerDead(node, BOOT),
                       Input.Failover.failover(node),
                       Input.HeartbeatTick.heartbeatTick());
    }
}
