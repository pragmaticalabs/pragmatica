// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.Set;

import org.pragmatica.aether.deployment.membership.committed.NodeDrainGate.DrainEffect;
import org.pragmatica.aether.deployment.membership.committed.NodeDrainGate.DrainInput;
import org.pragmatica.aether.deployment.membership.committed.NodeDrainGate.DrainState;
import org.pragmatica.aether.deployment.membership.committed.NodeDrainGate.DrainStep;
import org.pragmatica.aether.deployment.membership.committed.NodeDrainGate.NodeView;
import org.pragmatica.consensus.NodeId;

import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;


/// The node's drain gate against the model's node-side drain actions. Each enforcer has its failing input here:
/// NoLastCopyLoss (`safeReport` with the copy held and the addressed PushAck missing: none arrived, one addressed to
/// another node, one for an older drain) and the start guard of membership.md:283 (a command for `ep - 1`, one from an
/// older boot, one ahead of the applied ring epoch).
class NodeDrainGateTest {
    // Own fixture (lane w1l4a): node N drains, M and P are the other writers of its ring.
    private static final NodeId N = node("n");
    private static final NodeId M = node("m");
    private static final NodeId P = node("p");
    private static final RingId RING = RingId.ringId(0);
    private static final long BOOT = 0xB1L;
    private static final long EP = 4;
    private static final long SEQ = 3;
    private static final long RING_EP = 2;

    // --- NodeStartDrainPush ------------------------------------------------------------------------------------------
    @Test
    void startDrainPush_currentCommandWithCopy_pushesToEveryOtherWriterAndWaitsForAck() {
        var result = NodeDrainGate.step(draining(true), current());

        assertThat(result.effects()).containsExactlyInAnyOrder(pushReq(M), pushReq(P));
        assertThat(result.state().pushing()).isTrue();
        assertThat(result.state().waiting()).isEmpty();
    }

    @Test
    void startDrainPush_currentCommandWithoutCopy_pushesNothingAndReportsSafeHalt() {
        var result = NodeDrainGate.step(draining(false), current());

        assertThat(result.effects()).containsExactly(report(DrainOutcome.SAFE_HALT));
        assertThat(result.state().pushing()).isFalse();
        assertThat(result.state().expiredSeq()).isEqualTo(SEQ);
    }

    /// Failing input of `cmd.ep = procAppliedEp[n]`: a command for the record epoch before the applied one. The node is
    /// still DRAINING, so the command is not stale either: it waits and never starts.
    @Test
    void startDrainPush_commandForPreviousEpoch_neverStarts() {
        var command = command(BOOT, EP - 1, RING_EP);
        var result = NodeDrainGate.step(draining(true), command);

        assertThat(result.effects()).isEmpty();
        assertThat(result.state().pushing()).isFalse();
        assertThat(result.state().waiting()).containsExactly(command);
    }

    /// Failing input of `cmd.boot = procBoot[n]`: a command sent to an older boot of the node is dropped, never started.
    @Test
    void startDrainPush_commandFromOlderBoot_isDroppedNotStarted() {
        var result = NodeDrainGate.step(draining(true), command(BOOT - 1, EP, RING_EP));

        assertThat(result.effects()).isEmpty();
        assertThat(result.state().pushing()).isFalse();
        assertThat(result.state().waiting()).isEmpty();
    }

    /// Failing input of M-1(i) `procRingEpoch[n] >= cmd.ringEp`: a command ahead of the applied ring view waits, and
    /// starts once the node applies that view.
    @Test
    void startDrainPush_commandAheadOfAppliedRingEpoch_waitsForTheRingView() {
        var command = command(BOOT, EP, RING_EP + 1);
        var waiting = NodeDrainGate.step(draining(true), command);

        assertThat(waiting.effects()).isEmpty();
        assertThat(waiting.state().pushing()).isFalse();
        assertThat(waiting.state().waiting()).containsExactly(command);
        var applied = NodeDrainGate.step(waiting.state(), DrainInput.ViewApplied.viewApplied(view(RING_EP + 1, true)));

        assertThat(applied.effects()).containsExactlyInAnyOrder(pushReq(M, RING_EP + 1), pushReq(P, RING_EP + 1));
        assertThat(applied.state().pushing()).isTrue();
    }

    /// Failing input of `cmd.drainSeq = procDrainSeq[n]`: a command for a drain other than the node's current one waits
    /// and never starts (it is neither fenced nor from an older boot, so it is not stale either).
    @Test
    void startDrainPush_commandForAnotherDrainSeq_neverStarts() {
        var command = DrainInput.DrainCommand.drainCommand(N, BOOT, EP, SEQ + 1, RING_EP);
        var result = NodeDrainGate.step(draining(true), command);

        assertThat(result.effects()).isEmpty();
        assertThat(result.state().pushing()).isFalse();
        assertThat(result.state().waiting()).containsExactly(command);
    }

    /// Failing input of `procPhase[n] = "DRAINING"` alone: every other conjunct holds (current boot, epoch, drain and
    /// ring view), the node is ACTIVE, so the command waits and never starts.
    @Test
    void startDrainPush_nodeNotDraining_neverStarts() {
        var result = NodeDrainGate.step(notDraining(false), current());

        assertThat(result.effects()).isEmpty();
        assertThat(result.state().pushing()).isFalse();
        assertThat(result.state().waiting()).containsExactly(current());
    }

    @Test
    void startDrainPush_commandForAnotherNode_isRefused() {
        var state = draining(true);
        var result = NodeDrainGate.step(state, DrainInput.DrainCommand.drainCommand(M, BOOT, EP, SEQ, RING_EP));

        assertThat(result).isEqualTo(DrainStep.unchanged(state));
    }

    @Test
    void startDrainPush_whilePushing_startsNoSecondPush() {
        var result = NodeDrainGate.step(pushing(true), current());

        assertThat(result.effects()).isEmpty();
        assertThat(result.state().waiting()).containsExactly(current());
    }

    // --- NodeDropStaleDrainCommand -----------------------------------------------------------------------------------
    @Test
    void dropStaleDrainCommand_drainFencedByLeaseExpiry_isDropped() {
        var state = DrainState.drainState(N, RING, BOOT, view(RING_EP, true), false, SEQ, Set.of(), Set.of());
        var result = NodeDrainGate.step(state, current());

        assertThat(result).isEqualTo(DrainStep.unchanged(state));
    }

    @Test
    void dropStaleDrainCommand_previousEpochOfNodeNoLongerDraining_isDropped() {
        var waiting = NodeDrainGate.step(draining(true), command(BOOT, EP - 1, RING_EP));
        var active = NodeView.nodeView(EP + 1, some(NodePhase.ACTIVE), SEQ, RING_EP, writers(), true);
        var result = NodeDrainGate.step(waiting.state(), DrainInput.ViewApplied.viewApplied(active));

        assertThat(result.effects()).isEmpty();
        assertThat(result.state().waiting()).isEmpty();
    }

    /// Failing input of the third disjunct's `cmd.ep < procAppliedEp[n]`: a command for the applied epoch of a node that
    /// is not DRAINING is not stale, it waits.
    @Test
    void dropStaleDrainCommand_appliedEpochCommandOfNodeNotDraining_isKept() {
        var result = NodeDrainGate.step(notDraining(false), current());

        assertThat(result.state().waiting()).containsExactly(current());
    }

    // --- NodeSendDrainReportSafe -------------------------------------------------------------------------------------
    @Test
    void safeReport_addressedAckForCurrentDrain_reportsSafeHaltAndConsumesTheAck() {
        var result = NodeDrainGate.step(pushing(true), DrainInput.PushAck.pushAck(N, SEQ));

        assertThat(result.effects()).containsExactly(report(DrainOutcome.SAFE_HALT));
        assertThat(result.state().pushing()).isFalse();
        assertThat(result.state().expiredSeq()).isEqualTo(SEQ);
        assertThat(result.state().acks()).isEmpty();
    }

    /// NoLastCopyLoss's failing input: the node holds a copy and the addressed PushAck is missing.
    @Test
    void safeReport_copyHeldAndAddressedAckMissing_isRefused() {
        var state = pushing(true);

        assertThat(NodeDrainGate.safeReport(state)).isEqualTo(DrainStep.unchanged(state));
    }

    @Test
    void safeReport_ackAddressedToAnotherNode_reportsNothing() {
        var state = pushing(true);
        var result = NodeDrainGate.step(state, DrainInput.PushAck.pushAck(M, SEQ));

        assertThat(result).isEqualTo(DrainStep.unchanged(state));
    }

    @Test
    void safeReport_ackForOlderDrain_reportsNothingAndDropsTheAck() {
        var result = NodeDrainGate.step(pushing(true), DrainInput.PushAck.pushAck(N, SEQ - 1));

        assertThat(result.effects()).isEmpty();
        assertThat(result.state().pushing()).isTrue();
        assertThat(result.state().acks()).isEmpty();
    }

    /// Failing input of `procPhase[n] = "DRAINING"` for the SAFE report: pushing, an addressed current ack arrived, the
    /// node is no longer DRAINING.
    @Test
    void safeReport_pushingNodeNotDraining_isRefused() {
        var state = notDrainingPushing(true, Set.of(currentAck()));

        assertThat(NodeDrainGate.safeReport(state)).isEqualTo(DrainStep.unchanged(state));
    }

    // --- NodeSendDrainReportAtRisk -----------------------------------------------------------------------------------
    @Test
    void atRiskReport_pushTimeoutWithoutAck_reportsAtRisk() {
        var result = NodeDrainGate.step(pushing(true), DrainInput.PushTimeout.pushTimeout());

        assertThat(result.effects()).containsExactly(report(DrainOutcome.AT_RISK));
        assertThat(result.state().pushing()).isFalse();
        assertThat(result.state().expiredSeq()).isEqualTo(SEQ);
    }

    @Test
    void atRiskReport_pushTimeoutWhileNotPushing_isRefused() {
        var state = draining(true);
        var result = NodeDrainGate.step(state, DrainInput.PushTimeout.pushTimeout());

        assertThat(result).isEqualTo(DrainStep.unchanged(state));
    }

    /// Failing input of `procPhase[n] = "DRAINING"` for the AT_RISK report: pushing with a copy and no ack, the node is
    /// no longer DRAINING.
    @Test
    void atRiskReport_pushingNodeNotDraining_isRefused() {
        var state = notDrainingPushing(true, Set.of());

        assertThat(NodeDrainGate.atRiskReport(state)).isEqualTo(DrainStep.unchanged(state));
    }

    /// Failing input of `procHasCopy[n]` for the AT_RISK report: nothing at risk when the node holds no copy.
    @Test
    void atRiskReport_pushingWithoutCopy_isRefused() {
        var state = pushing(false);

        assertThat(NodeDrainGate.atRiskReport(state)).isEqualTo(DrainStep.unchanged(state));
    }

    /// Failing input of `acks = {}` for the AT_RISK report: an addressed current ack arrived, so the push succeeded.
    @Test
    void atRiskReport_pushingWithCurrentAck_isRefused() {
        var state = pushing(true).withAck(currentAck());

        assertThat(NodeDrainGate.atRiskReport(state)).isEqualTo(DrainStep.unchanged(state));
    }

    // --- NodeDropStalePushAck ----------------------------------------------------------------------------------------
    @Test
    void dropStalePushAck_ackWhileNotPushing_isDropped() {
        var state = draining(true);
        var result = NodeDrainGate.step(state, DrainInput.PushAck.pushAck(N, SEQ));

        assertThat(result).isEqualTo(DrainStep.unchanged(state));
    }

    // --- NodeExpireDrainLease ----------------------------------------------------------------------------------------
    @Test
    void expireDrainLease_fenceRequestForThisNode_stopsPushFencesDrainAndReportsElapsed() {
        var result = NodeDrainGate.step(pushing(true), DrainInput.FenceRequest.fenceRequest(N, RING, BOOT, SEQ));

        assertThat(result.effects()).containsExactly(DrainEffect.ToLeader.toLeader(Input.LeaseWindowElapsed.leaseWindowElapsed(RING,
                                                                                                                               N,
                                                                                                                               BOOT,
                                                                                                                               SEQ)));
        assertThat(result.state().pushing()).isFalse();
        assertThat(result.state().expiredSeq()).isEqualTo(SEQ);
        var resent = NodeDrainGate.step(result.state(), current());

        assertThat(resent).isEqualTo(DrainStep.unchanged(result.state()));
    }

    @Test
    void expireDrainLease_fenceRequestForAnotherNode_isRefused() {
        var state = pushing(true);
        var result = NodeDrainGate.step(state, DrainInput.FenceRequest.fenceRequest(M, RING, BOOT, SEQ));

        assertThat(result).isEqualTo(DrainStep.unchanged(state));
    }

    // --- fixture -----------------------------------------------------------------------------------------------------
    private static NodeId node(String id) {
        return NodeId.nodeId(id).unwrap();
    }

    private static Set<NodeId> writers() {
        return Set.of(N, M, P);
    }

    private static NodeView view(long ringEpoch, boolean hasCopy) {
        return NodeView.nodeView(EP, some(NodePhase.DRAINING), SEQ, ringEpoch, writers(), hasCopy);
    }

    private static DrainState draining(boolean hasCopy) {
        return DrainState.drainState(N, RING, BOOT, view(RING_EP, hasCopy), false, 0, Set.of(), Set.of());
    }

    private static DrainState pushing(boolean hasCopy) {
        return DrainState.drainState(N, RING, BOOT, view(RING_EP, hasCopy), true, 0, Set.of(), Set.of());
    }

    private static DrainState notDraining(boolean hasCopy) {
        return notDrainingState(hasCopy, false, Set.of());
    }

    private static DrainState notDrainingPushing(boolean hasCopy, Set<DrainInput.PushAck> acks) {
        return notDrainingState(hasCopy, true, acks);
    }

    private static DrainState notDrainingState(boolean hasCopy, boolean pushing, Set<DrainInput.PushAck> acks) {
        var view = NodeView.nodeView(EP, some(NodePhase.ACTIVE), SEQ, RING_EP, writers(), hasCopy);

        return DrainState.drainState(N, RING, BOOT, view, pushing, 0, Set.of(), acks);
    }

    private static DrainInput.PushAck currentAck() {
        return DrainInput.PushAck.pushAck(N, SEQ);
    }

    private static DrainInput.DrainCommand command(long boot, long ep, long ringEp) {
        return DrainInput.DrainCommand.drainCommand(N, boot, ep, SEQ, ringEp);
    }

    private static DrainInput.DrainCommand current() {
        return command(BOOT, EP, RING_EP);
    }

    private static DrainEffect pushReq(NodeId target) {
        return pushReq(target, RING_EP);
    }

    private static DrainEffect pushReq(NodeId target, long ringEpoch) {
        return DrainEffect.PushReq.pushReq(N, target, RING, BOOT, SEQ, ringEpoch);
    }

    private static DrainEffect report(DrainOutcome outcome) {
        return DrainEffect.ToLeader.toLeader(Input.DrainReport.drainReport(N, BOOT, EP, SEQ, outcome));
    }
}
