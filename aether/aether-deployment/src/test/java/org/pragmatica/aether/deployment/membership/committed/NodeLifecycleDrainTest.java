// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.HashMap;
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
import static org.pragmatica.aether.deployment.membership.committed.Fixture.OTHER_RING;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.RING;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.TERM;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.ledBy;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.node;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.record;

/// The leader's drain steps against the model's nine drain actions. Each invariant a step enforces has its failing input
/// here, named by the enforcer method it exercises. A, B and C are a ring-0 DRAINING queue of drainSeq 1, 2 and 3; `W` is
/// an ACTIVE member that has not been asked to drain; `L1` is the ready leader.
class NodeLifecycleDrainTest {
    private static final NodeId A = node("a");
    private static final NodeId B = node("b");
    private static final NodeId C = node("c");
    private static final NodeId W = node("w");
    private static final Life A_LIFE = Life.life(A, BOOT);
    private static final Life B_LIFE = Life.life(B, BOOT);
    private static final long QUEUED_EP = 3;

    // --- DepartedDrainOutcomeImmutable -------------------------------------------------------------------------------

    /// Enforcer `NodeLifecycle.isCurrentHeadReport` (phase conjunct): `DrainReport(SAFE_HALT, ep=k)` after
    /// `DEPARTED(AT_RISK, ep=k+1)` changes nothing.
    @Test
    void handleDrainReport_afterDepartedAtRisk_cannotRewriteTheOutcome() {
        var departed = NodeRecord.nodeRecord(NodePhase.DEPARTED, 5, TERM, BOOT, RING, 0, DrainOutcome.AT_RISK, Option.none(), Set.of(BOOT));
        var state = ledBy(A, departed);

        var result = NodeLifecycle.step(state, Input.DrainReport.drainReport(A, BOOT, 4, 1, DrainOutcome.SAFE_HALT));

        assertThat(result).isEqualTo(Transition.unchanged(state));
        assertThat(result.state()
                         .recordOf(A)
                         .map(NodeRecord::drainOutcome)).isEqualTo(Option.some(DrainOutcome.AT_RISK));
    }

    // --- AtMostOneCommandedPerRing / NeverCommandDeadLife / #3980 D1 -------------------------------------------------

    /// Enforcers `NodeLifecycle.drainQueued` and `NodeLifecycle.drainReported` (`withProjectedPins` over the records): a
    /// three-node queue commands only the min-drainSeq head, at admission and again at promotion.
    @Test
    void drainQueue_threeNodes_commandsOnlyTheMinDrainSeqHead() {
        var queued = withNextDrainSeq(queue(Map.of(W, record(NodePhase.ACTIVE, QUEUED_EP, BOOT))), 4);

        var admitted = NodeLifecycle.step(queued, Input.RequestDrain.requestDrain(W));
        var reported = NodeLifecycle.step(admitted.state(), Input.DrainReport.drainReport(A, BOOT, QUEUED_EP, 1, DrainOutcome.SAFE_HALT));

        assertThat(admitted.state()
                           .recordOf(W)
                           .map(NodeRecord::drainSeq)).isEqualTo(Option.some(4L));
        assertThat(admitted.state()
                           .commanded()).isEqualTo(Map.of(RING, Set.of(A_LIFE)));
        assertThat(drainCommands(admitted)).isEmpty();
        assertThat(reported.state()
                           .commanded()).isEqualTo(Map.of(RING, Set.of(B_LIFE)));
        assertThat(drainCommands(reported)).containsExactly(Effect.DrainCommand.drainCommand(B,
                                                                                             BOOT,
                                                                                             QUEUED_EP + 1,
                                                                                             2,
                                                                                             reported.state()
                                                                                                     .ringEpochOf(RING)));
    }

    /// Enforcer `NodeLifecycle.failover` (`withProjectedPins`): the L1 -> L2 -> L1 leader change replaces stale pins (a
    /// non-head life) by the head alone.
    @Test
    void failover_leaderChangeWithStalePins_recomputesTheHeadAlone() {
        var stale = withCommanded(queue(Map.of(L2, record(NodePhase.ACTIVE, 2, BOOT))), Map.of(RING, Set.of(B_LIFE)));

        var atL2 = NodeLifecycle.step(stale, Input.Failover.failover(L2));
        var backAtL1 = NodeLifecycle.step(atL2.state(), Input.Failover.failover(L1));

        assertThat(atL2.state()
                       .commanded()).isEqualTo(Map.of(RING, Set.of(A_LIFE)));
        assertThat(backAtL1.state()
                           .commanded()).isEqualTo(Map.of(RING, Set.of(A_LIFE)));
        assertThat(backAtL1.state()
                           .leaderTerm()).isEqualTo(TERM + 2);
    }

    /// Enforcer `NodeLifecycle.handlePeerDead` (`withProjectedPins`): a dead head is not commanded, and nothing else is
    /// commanded in its place.
    @Test
    void handlePeerDead_deadHead_isNotCommanded() {
        var state = withCommanded(queue(Map.of()), Map.of(RING, Set.of(A_LIFE)));

        var result = NodeLifecycle.step(state, Input.PeerDead.peerDead(A, BOOT));

        assertThat(result.state()
                         .commanded()).isEmpty();
    }

    /// Enforcer `NodeLifecycle.commandIfCommanded` (the `\in newPins[r]` check of RequestDrain): the queue's first
    /// admission is the head and is commanded at its new epoch.
    @Test
    void requestDrain_emptyQueue_commandsTheNewHead() {
        var state = ledBy(Map.of(N, record(NodePhase.ACTIVE, QUEUED_EP, BOOT)));

        var result = NodeLifecycle.step(state, Input.RequestDrain.requestDrain(N));

        assertThat(drainCommands(result)).containsExactly(Effect.DrainCommand.drainCommand(N, BOOT, QUEUED_EP + 1, 1, 1));
        assertThat(result.state()
                         .nextDrainSeqOf(RING)).isEqualTo(2);
    }

    /// Enforcer `NodeLifecycle.commandIfCommanded`: the new head whose life is dead is not commanded.
    @Test
    void requestDrain_headWithDeadLife_isNotCommanded() {
        var state = withDeadLives(ledBy(Map.of(N, record(NodePhase.ACTIVE, QUEUED_EP, BOOT))), Set.of(Life.life(N, BOOT)));

        var result = NodeLifecycle.step(state, Input.RequestDrain.requestDrain(N));

        assertThat(result.state()
                         .recordOf(N)
                         .map(NodeRecord::phase)).isEqualTo(Option.some(NodePhase.DRAINING));
        assertThat(drainCommands(result)).isEmpty();
    }

    /// Enforcer `NodeLifecycle.commandIfCommanded`: the new head of a ring whose push-lease fence is armed is not
    /// commanded.
    @Test
    void requestDrain_headOfFencedRing_isNotCommanded() {
        var fenced = withFence(ledBy(Map.of(N, record(NodePhase.ACTIVE, QUEUED_EP, BOOT))), FenceRecord.fenceRecord(M, BOOT, 1));

        var result = NodeLifecycle.step(fenced, Input.RequestDrain.requestDrain(N));

        assertThat(drainCommands(result)).isEmpty();
        assertThat(result.state()
                         .commanded()).isEmpty();
    }

    // --- AtMostOnePusherPerRing (leader half) ------------------------------------------------------------------------

    /// Enforcer `NodeLifecycle.headTimedOut` (`withFence`): the head timeout arms the fence, requests it, and promotes
    /// nobody: the next head is not commanded while the fence is armed.
    @Test
    void drainHeadTimeout_armsTheFenceAndPromotesNobody() {
        var state = queue(Map.of());

        var result = NodeLifecycle.step(state, Input.DrainHeadTimeout.drainHeadTimeout(A));

        assertThat(result.state()
                         .fenceOf(RING)).isEqualTo(Option.some(FenceRecord.fenceRecord(A, BOOT, 1)));
        assertThat(result.effects()).contains(Effect.FenceRequest.fenceRequest(RING, A, BOOT, 1));
        assertThat(result.state()
                         .commanded()).isEmpty();
        assertThat(drainCommands(result)).isEmpty();
        assertThat(result.state()
                         .recordOf(B)).isEqualTo(state.recordOf(B));
    }

    /// Enforcer `NodeLifecycle.drainHeadTimeout` (`ringFenceHolder[r] = NoFence`): a second head timeout while the fence
    /// is armed changes nothing.
    @Test
    void drainHeadTimeout_whileFenceArmed_isRefused() {
        var fenced = NodeLifecycle.step(queue(Map.of()), Input.DrainHeadTimeout.drainHeadTimeout(A))
                                  .state();

        assertThat(NodeLifecycle.step(fenced, Input.DrainHeadTimeout.drainHeadTimeout(B))).isEqualTo(Transition.unchanged(fenced));
    }

    /// Enforcer `NodeLifecycle.drainHeadTimeout` (`n = RingDrainHead`): a queued, non-head node cannot time out.
    @Test
    void drainHeadTimeout_queuedNonHead_isRefused() {
        var state = queue(Map.of());

        assertThat(NodeLifecycle.step(state, Input.DrainHeadTimeout.drainHeadTimeout(B))).isEqualTo(Transition.unchanged(state));
    }

    /// Enforcer `NodeLifecycle.promoteAfterLeaseExpiry` (fence present): `LeaseWindowElapsed` with no fence armed is
    /// refused, so nothing is promoted before the head timeout armed one.
    @Test
    void promoteAfterLeaseExpiry_noFenceArmed_isRefused() {
        var state = queue(Map.of());

        assertThat(NodeLifecycle.step(state, Input.LeaseWindowElapsed.leaseWindowElapsed(RING, A, BOOT, 1))).isEqualTo(Transition.unchanged(state));
    }

    /// Enforcer `NodeLifecycle.isFencedLife`: a `LeaseWindowElapsed` whose node differs from the fence is refused.
    @Test
    void promoteAfterLeaseExpiry_differentNode_isRefused() {
        var fenced = fencedQueue();

        assertThat(NodeLifecycle.step(fenced, Input.LeaseWindowElapsed.leaseWindowElapsed(RING, B, BOOT, 1))).isEqualTo(Transition.unchanged(fenced));
    }

    /// Enforcer `NodeLifecycle.isFencedLife`: a `LeaseWindowElapsed` whose boot differs from the fence is refused.
    @Test
    void promoteAfterLeaseExpiry_differentBoot_isRefused() {
        var fenced = fencedQueue();

        assertThat(NodeLifecycle.step(fenced, Input.LeaseWindowElapsed.leaseWindowElapsed(RING, A, OTHER_BOOT, 1))).isEqualTo(Transition.unchanged(fenced));
    }

    /// Enforcer `NodeLifecycle.isFencedLife`: a `LeaseWindowElapsed` whose drainSeq differs from the fence is refused.
    @Test
    void promoteAfterLeaseExpiry_differentDrainSeq_isRefused() {
        var fenced = fencedQueue();

        assertThat(NodeLifecycle.step(fenced, Input.LeaseWindowElapsed.leaseWindowElapsed(RING, A, BOOT, 2))).isEqualTo(Transition.unchanged(fenced));
    }

    /// Enforcer `NodeLifecycle.leaseExpired`: the matching `LeaseWindowElapsed` clears the fence, promotes the next head
    /// (epoch + 1) and commands it, without bumping the ring epoch.
    @Test
    void promoteAfterLeaseExpiry_matchingFence_promotesAndCommandsTheNextHead() {
        var fenced = fencedQueue();

        var result = NodeLifecycle.step(fenced, Input.LeaseWindowElapsed.leaseWindowElapsed(RING, A, BOOT, 1));
        var promoted = fenced.recordOf(B)
                             .map(record -> record.promoted(TERM))
                             .unwrap();

        assertThat(result.state()
                         .fenceOf(RING)).isEqualTo(Option.none());
        assertThat(result.state()
                         .recordOf(B)).isEqualTo(Option.some(promoted));
        assertThat(result.state()
                         .commanded()).isEqualTo(Map.of(RING, Set.of(B_LIFE)));
        assertThat(result.state()
                         .ringEpochOf(RING)).isEqualTo(fenced.ringEpochOf(RING));
        assertThat(drainCommands(result)).containsExactly(Effect.DrainCommand.drainCommand(B,
                                                                                           BOOT,
                                                                                           QUEUED_EP + 1,
                                                                                           2,
                                                                                           fenced.ringEpochOf(RING)));
    }

    // --- NoLastCopyLoss (leader half) / #3980 D2 ---------------------------------------------------------------------

    /// Enforcer `NodeLifecycle.headTimedOut` (`drainEnded` with AT_RISK): the head timeout writes DEPARTED with outcome
    /// AT_RISK and the life in atRiskLives, never SAFE_HALT.
    @Test
    void drainHeadTimeout_recordsAnAtRiskEnd_neverSafeHalt() {
        var result = NodeLifecycle.step(queue(Map.of()), Input.DrainHeadTimeout.drainHeadTimeout(A));
        var departed = result.state()
                             .recordOf(A)
                             .unwrap();

        assertThat(departed.phase()).isEqualTo(NodePhase.DEPARTED);
        assertThat(departed.drainOutcome()).isEqualTo(DrainOutcome.AT_RISK);
        assertThat(departed.atRiskLives()).containsExactly(BOOT);
        assertThat(departed.drainSeq()).isZero();
        assertThat(result.state()
                         .deadLives()).contains(A_LIFE);
    }

    /// Enforcer `NodeLifecycle.queuedDrainFail`: a queued node's confirmed failure writes NONE_UNPLANNED_FAILURE and the
    /// life in atRiskLives.
    @Test
    void queuedDrainFail_recordsUnplannedFailureWithTheLifeAtRisk() {
        var result = NodeLifecycle.step(queue(Map.of()), Input.QueuedDrainFail.queuedDrainFail(B));
        var departed = result.state()
                             .recordOf(B)
                             .unwrap();

        assertThat(departed.phase()).isEqualTo(NodePhase.DEPARTED);
        assertThat(departed.drainOutcome()).isEqualTo(DrainOutcome.NONE_UNPLANNED_FAILURE);
        assertThat(departed.atRiskLives()).containsExactly(BOOT);
        assertThat(result.state()
                         .deadLives()).contains(B_LIFE);
    }

    /// Enforcer `NodeLifecycle.queuedDrainFail` (`n # RingDrainHead`): the head's failure is not a queued failure.
    @Test
    void queuedDrainFail_head_isRefused() {
        var state = queue(Map.of());

        assertThat(NodeLifecycle.step(state, Input.QueuedDrainFail.queuedDrainFail(A))).isEqualTo(Transition.unchanged(state));
    }

    // --- CTO must-fail, model half: stale and rebuilt state ----------------------------------------------------------

    /// Enforcer `NodeLifecycle.isCurrentHeadReport` (drainSeq conjunct): a `DrainReport` carrying a drainSeq lower than
    /// the record's is refused, with no change and no effect.
    @Test
    void handleDrainReport_lowerDrainSeq_isRefused() {
        var state = ledBy(A, record(NodePhase.DRAINING, QUEUED_EP, BOOT, RING, 5));

        var result = NodeLifecycle.step(state, Input.DrainReport.drainReport(A, BOOT, QUEUED_EP, 4, DrainOutcome.SAFE_HALT));

        assertThat(result).isEqualTo(Transition.unchanged(state));
        assertThat(result.effects()).isEmpty();
    }

    /// Enforcer `NodeLifecycle.isCurrentHeadReport`: a `DrainReport` of a non-head queued node is refused.
    @Test
    void handleDrainReport_queuedNonHead_isRefused() {
        var state = queue(Map.of());

        assertThat(NodeLifecycle.step(state, Input.DrainReport.drainReport(B, BOOT, QUEUED_EP, 2, DrainOutcome.SAFE_HALT))).isEqualTo(Transition.unchanged(state));
    }

    /// Enforcer `NodeLifecycle.isCurrentHeadReport` (outcome conjunct): a report that is not an end is refused.
    @ParameterizedTest
    @EnumSource(value = DrainOutcome.class, names = {"NONE", "NONE_NEVER_JOINED", "NONE_UNPLANNED_FAILURE"})
    void handleDrainReport_outcomeThatIsNotADrainEnd_isRefused(DrainOutcome outcome) {
        var state = queue(Map.of());

        assertThat(NodeLifecycle.step(state, Input.DrainReport.drainReport(A, BOOT, QUEUED_EP, 1, outcome))).isEqualTo(Transition.unchanged(state));
    }

    /// Enforcer `NodeLifecycle.failover` (`withProjectedPins`): after Failover the head and the commanded set come from
    /// the records' drainSeq alone: a state carrying noise in every leader-only variable gives the same pins as one
    /// rebuilt from records, deadLives and fence.
    @Test
    void failover_pinsComeFromRecordsAlone() {
        var rebuilt = queue(Map.of(L2, record(NodePhase.ACTIVE, 2, BOOT)));
        var noisy = noisyCopy(rebuilt);

        var fromRebuilt = NodeLifecycle.step(rebuilt, Input.Failover.failover(L2))
                                       .state();
        var fromNoisy = NodeLifecycle.step(noisy, Input.Failover.failover(L2))
                                     .state();

        assertThat(fromRebuilt.commanded()).isEqualTo(Map.of(RING, Set.of(A_LIFE)));
        assertThat(fromNoisy.commanded()).isEqualTo(fromRebuilt.commanded());
        assertThat(fromNoisy.drainHead(RING)).isEqualTo(fromRebuilt.drainHead(RING));
    }

    /// Enforcer `NodeLifecycle.electReplacement` (`withProjectedPins`): same as failover, for the replacement leader
    /// elected when the leader is no longer a committed voter.
    @Test
    void electReplacement_pinsComeFromRecordsAlone() {
        var leaderless = queue(Map.of(L1, record(NodePhase.DEPARTED, 5, BOOT), L2, record(NodePhase.ACTIVE, 2, BOOT)));
        var noisy = noisyCopy(leaderless);

        var fromRebuilt = NodeLifecycle.step(leaderless, Input.ElectReplacement.electReplacement(L2))
                                       .state();
        var fromNoisy = NodeLifecycle.step(noisy, Input.ElectReplacement.electReplacement(L2))
                                     .state();

        assertThat(fromRebuilt.leader()).isEqualTo(Option.some(L2));
        assertThat(fromRebuilt.leaderTerm()).isEqualTo(TERM + 1);
        assertThat(fromRebuilt.commanded()).isEqualTo(Map.of(RING, Set.of(A_LIFE)));
        assertThat(fromNoisy.commanded()).isEqualTo(fromRebuilt.commanded());
    }

    /// Enforcer `NodeLifecycle.electReplacement` (`~LeaderReady`): a ready leader is not replaced.
    @Test
    void electReplacement_leaderStillReady_isRefused() {
        var state = ledBy(Map.of(L2, record(NodePhase.ACTIVE, 2, BOOT)));

        assertThat(NodeLifecycle.step(state, Input.ElectReplacement.electReplacement(L2))).isEqualTo(Transition.unchanged(state));
    }

    // --- SafeDrainEventuallySafeHalt guard ---------------------------------------------------------------------------

    /// Enforcer `NodeLifecycle.keepsAnActiveMember` (the admission guard): `RequestDrain` on the ring's last ACTIVE node
    /// is refused.
    @Test
    void requestDrain_lastActiveNodeOfTheRing_isRefused() {
        var state = ledBy(N, record(NodePhase.DRAINING, QUEUED_EP, BOOT, RING, 1));

        assertThat(NodeLifecycle.step(state, Input.RequestDrain.requestDrain(L1))).isEqualTo(Transition.unchanged(state));
    }

    /// Enforcer `NodeLifecycle.keepsAnActiveMember`: another ring's ACTIVE member is not a retained member.
    @Test
    void requestDrain_otherRingsActiveNode_doesNotKeepTheRing() {
        var state = ledBy(Map.of(N, record(NodePhase.ACTIVE, QUEUED_EP, BOOT, OTHER_RING, 0)));

        assertThat(NodeLifecycle.step(state, Input.RequestDrain.requestDrain(L1))).isEqualTo(Transition.unchanged(state));
    }

    /// Enforcer `NodeLifecycle.requestDrain` (`replacedBy = 0`): a node with a replacement drains through
    /// `StartReplacementDrain` only.
    @Test
    void requestDrain_nodeWithReplacement_isRefused() {
        var state = replacedPair();

        assertThat(NodeLifecycle.step(state, Input.RequestDrain.requestDrain(N))).isEqualTo(Transition.unchanged(state));
    }

    @ParameterizedTest
    @EnumSource(value = NodePhase.class, names = {"ADMITTED", "DRAINING", "DEPARTED"})
    void requestDrain_nodeNotActive_isRefused(NodePhase phase) {
        var state = ledBy(Map.of(N, record(phase, QUEUED_EP, BOOT), W, record(NodePhase.ACTIVE, QUEUED_EP, BOOT)));

        assertThat(NodeLifecycle.step(state, Input.RequestDrain.requestDrain(N))).isEqualTo(Transition.unchanged(state));
    }

    // --- ReplacementHasCopyBeforeDrain -------------------------------------------------------------------------------

    /// Enforcer `NodeLifecycle.hasReadyReplacement` (`replicaReported[repN]`): `StartReplacementDrain` with no
    /// `ReplicaReadyReport` is refused.
    @Test
    void startReplacementDrain_noReplicaReport_isRefused() {
        var state = replacedPair();

        assertThat(NodeLifecycle.step(state, Input.StartReplacementDrain.startReplacementDrain(N))).isEqualTo(Transition.unchanged(state));
    }

    /// Enforcer `NodeLifecycle.handleReplicaReady` (`boot` match): a report from the wrong boot records nothing, so the
    /// replacement drain stays refused.
    @Test
    void startReplacementDrain_reportFromWrongBoot_isRefused() {
        var state = replacedPair();

        var reported = NodeLifecycle.step(state, Input.ReplicaReadyReport.replicaReadyReport(M, OTHER_BOOT));

        assertThat(reported).isEqualTo(Transition.unchanged(state));
        assertThat(NodeLifecycle.step(reported.state(), Input.StartReplacementDrain.startReplacementDrain(N))).isEqualTo(Transition.unchanged(state));
    }

    /// Enforcer `NodeLifecycle.handleReplicaReady` (phase conjunct): a replacement that is not ACTIVE records nothing.
    @Test
    void handleReplicaReady_replacementNotActive_isRefused() {
        var state = ledBy(Map.of(N, replaced(M), M, record(NodePhase.ADMITTED, 1, BOOT), W, record(NodePhase.ACTIVE, QUEUED_EP, BOOT)));

        assertThat(NodeLifecycle.step(state, Input.ReplicaReadyReport.replicaReadyReport(M, BOOT))).isEqualTo(Transition.unchanged(state));
    }

    /// Enforcer `NodeLifecycle.hasReadyReplacement` (positive control): with a report from the current boot the
    /// replacement drain commits DRAINING and commands the new head.
    @Test
    void startReplacementDrain_reportFromCurrentBoot_commitsTheDrain() {
        var reported = NodeLifecycle.step(replacedPair(), Input.ReplicaReadyReport.replicaReadyReport(M, BOOT))
                                    .state();

        var result = NodeLifecycle.step(reported, Input.StartReplacementDrain.startReplacementDrain(N));

        assertThat(reported.replicaReported()).containsExactly(M);
        assertThat(result.state()
                         .recordOf(N)
                         .map(NodeRecord::phase)).isEqualTo(Option.some(NodePhase.DRAINING));
        assertThat(drainCommands(result)).hasSize(1);
    }

    /// Enforcer `NodeLifecycle.hasReadyReplacement` (`rec[repN].phase = ACTIVE`): a recorded report does not help while
    /// the replacement is not ACTIVE.
    @Test
    void startReplacementDrain_replacementNotActive_isRefused() {
        var state = ledBy(Map.of(N, replaced(M), M, record(NodePhase.ADMITTED, 1, BOOT)));
        var reported = withReplicaReported(state, Set.of(M));

        assertThat(NodeLifecycle.step(reported, Input.StartReplacementDrain.startReplacementDrain(N))).isEqualTo(Transition.unchanged(reported));
    }

    // --- CancelQueuedDrain -------------------------------------------------------------------------------------------

    /// Enforcer `NodeLifecycle.cancelQueuedDrain` (`n # RingDrainHead`): cancelling the active head is refused.
    @Test
    void cancelQueuedDrain_activeHead_isRefused() {
        var state = queue(Map.of());

        assertThat(NodeLifecycle.step(state, Input.CancelQueuedDrain.cancelQueuedDrain(A))).isEqualTo(Transition.unchanged(state));
    }

    /// Enforcer `NodeLifecycle.drainCancelled`: cancelling a queued non-head commits ACTIVE with drainSeq 0.
    @Test
    void cancelQueuedDrain_queuedNonHead_commitsActiveWithDrainSeqZero() {
        var state = queue(Map.of());

        var result = NodeLifecycle.step(state, Input.CancelQueuedDrain.cancelQueuedDrain(B));
        var active = result.state()
                           .recordOf(B)
                           .unwrap();

        assertThat(active.phase()).isEqualTo(NodePhase.ACTIVE);
        assertThat(active.drainSeq()).isZero();
        assertThat(active.ep()).isEqualTo(QUEUED_EP + 1);
        assertThat(result.state()
                         .commanded()).isEqualTo(Map.of(RING, Set.of(A_LIFE)));
        assertThat(drainCommands(result)).isEmpty();
    }

    /// Enforcer `NodeLifecycle.cancelQueuedDrain` (phase conjunct): an ACTIVE node has no queued drain to cancel.
    @Test
    void cancelQueuedDrain_activeNode_isRefused() {
        var state = ledBy(Map.of(N, record(NodePhase.ACTIVE, QUEUED_EP, BOOT)));

        assertThat(NodeLifecycle.step(state, Input.CancelQueuedDrain.cancelQueuedDrain(N))).isEqualTo(Transition.unchanged(state));
    }

    // --- Leader readiness ---------------------------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(value = NodePhase.class, names = {"DEPARTED", "FREED"})
    void drainInputs_leaderNotReady_areRefused(NodePhase leaderPhase) {
        var state = queue(Map.of(L1, record(leaderPhase, 5, BOOT)));
        var inputs = List.<Input>of(Input.CancelQueuedDrain.cancelQueuedDrain(B),
                                    Input.DrainHeadTimeout.drainHeadTimeout(A),
                                    Input.QueuedDrainFail.queuedDrainFail(B),
                                    Input.DrainReport.drainReport(A, BOOT, QUEUED_EP, 1, DrainOutcome.SAFE_HALT),
                                    Input.LeaseWindowElapsed.leaseWindowElapsed(RING, A, BOOT, 1));

        assertThat(inputs).allSatisfy(input -> assertThat(NodeLifecycle.step(state, input)).isEqualTo(Transition.unchanged(state)));
    }

    // --- fixtures ----------------------------------------------------------------------------------------------------

    /// `L1` ready, plus `A`, `B`, `C` DRAINING in ring 0 at drainSeq 1, 2, 3, plus `others`.
    private static MembershipState queue(Map<NodeId, NodeRecord> others) {
        var records = new HashMap<>(others);

        records.put(A, record(NodePhase.DRAINING, QUEUED_EP, BOOT, RING, 1));
        records.put(B, record(NodePhase.DRAINING, QUEUED_EP, BOOT, RING, 2));
        records.put(C, record(NodePhase.DRAINING, QUEUED_EP, BOOT, RING, 3));

        return ledBy(records);
    }

    /// The queue after `A`'s head timeout: the fence is armed for `A`'s life.
    private static MembershipState fencedQueue() {
        return NodeLifecycle.step(queue(Map.of()), Input.DrainHeadTimeout.drainHeadTimeout(A))
                            .state();
    }

    /// `N` ACTIVE and replaced by the ACTIVE `M`, with `W` keeping the ring.
    private static MembershipState replacedPair() {
        return ledBy(Map.of(N, replaced(M), M, record(NodePhase.ACTIVE, QUEUED_EP, BOOT), W, record(NodePhase.ACTIVE, QUEUED_EP, BOOT)));
    }

    private static NodeRecord replaced(NodeId replacement) {
        return NodeRecord.nodeRecord(NodePhase.ACTIVE, QUEUED_EP, TERM, BOOT, RING, 0, DrainOutcome.NONE, Option.some(replacement), Set.of());
    }

    /// `state` with a stale `commanded`, a nonzero `nextDrainSeq`, a ring epoch and a replica report: every leader-only
    /// variable the records do not determine.
    private static MembershipState noisyCopy(MembershipState state) {
        return MembershipState.membershipState(state.records(),
                                               state.deadLives(),
                                               state.leader(),
                                               state.leaderTerm(),
                                               Map.of(RING, Set.of(B_LIFE)),
                                               state.ringFenceHolder(),
                                               Map.of(RING, 9L),
                                               state.committedSlot() + 7,
                                               Map.of(RING, 12L),
                                               Set.of(M));
    }

    private static List<Effect> drainCommands(Transition transition) {
        return transition.effects()
                         .stream()
                         .filter(Effect.DrainCommand.class::isInstance)
                         .toList();
    }

    private static MembershipState withCommanded(MembershipState state, Map<RingId, Set<Life>> commanded) {
        return MembershipState.membershipState(state.records(),
                                               state.deadLives(),
                                               state.leader(),
                                               state.leaderTerm(),
                                               commanded,
                                               state.ringFenceHolder(),
                                               state.ringEpoch(),
                                               state.committedSlot(),
                                               state.nextDrainSeq(),
                                               state.replicaReported());
    }

    private static MembershipState withNextDrainSeq(MembershipState state, long seq) {
        return MembershipState.membershipState(state.records(),
                                               state.deadLives(),
                                               state.leader(),
                                               state.leaderTerm(),
                                               state.commanded(),
                                               state.ringFenceHolder(),
                                               state.ringEpoch(),
                                               state.committedSlot(),
                                               Map.of(RING, seq),
                                               state.replicaReported());
    }

    private static MembershipState withDeadLives(MembershipState state, Set<Life> dead) {
        return MembershipState.membershipState(state.records(),
                                               dead,
                                               state.leader(),
                                               state.leaderTerm(),
                                               state.commanded(),
                                               state.ringFenceHolder(),
                                               state.ringEpoch(),
                                               state.committedSlot(),
                                               state.nextDrainSeq(),
                                               state.replicaReported());
    }

    private static MembershipState withFence(MembershipState state, FenceRecord fence) {
        return state.withFence(RING, fence);
    }

    private static MembershipState withReplicaReported(MembershipState state, Set<NodeId> reported) {
        return MembershipState.membershipState(state.records(),
                                               state.deadLives(),
                                               state.leader(),
                                               state.leaderTerm(),
                                               state.commanded(),
                                               state.ringFenceHolder(),
                                               state.ringEpoch(),
                                               state.committedSlot(),
                                               state.nextDrainSeq(),
                                               reported);
    }
}
