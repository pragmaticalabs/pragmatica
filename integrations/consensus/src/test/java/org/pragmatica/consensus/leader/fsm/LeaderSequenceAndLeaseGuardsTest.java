/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import java.util.concurrent.atomic.AtomicBoolean;

import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaseCheckDue;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.PassiveDirectory;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.statemachine.FsmTestHarness;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaderCommitted.leaderCommitted;
import static org.pragmatica.consensus.leader.fsm.PinNode.ALL;
import static org.pragmatica.consensus.leader.fsm.PinNode.OUTSIDER;
import static org.pragmatica.consensus.leader.fsm.PinNode.PEER_A;
import static org.assertj.core.api.Assertions.assertThat;

/// #3855 edit round: where the node records the sequence a commit carries, and the lease's two counters. The sequence rows
/// enter a `LeaderCommitted` straight into the FSM (no observation before it, unlike [LeaderCommits]) so the state's own
/// observation is the only writer of [LeaderElectionContext#committedViewSequence]; the lease rows dispatch
/// `LeaseCheckDue` themselves, with the ping predicate under the row's control, so no clock is involved.
@Timeout(60)
class LeaderSequenceAndLeaseGuardsTest {
    private static final long COMMITTED = 77L;

    /// A commit pushed in `QuorumLost` is rejected, but the sequence it carries is still recorded (the committed baseline
    /// never lags a commit the cluster made).
    @Test
    void quorumLost_stalePushedCommit_recordsItsSequence() {
        var h = quorumLost();

        try {
            var ctx = PinNode.ctxOf(h);

            OnDrainer.dispatch(h, leaderCommitted(PEER_A, COMMITTED));
            assertThat(ctx.committedViewSequence()).as("the rejected commit's sequence is observed").isEqualTo(COMMITTED);
            assertThat(h.state()).as("the commit itself is rejected").isInstanceOf(LeaderElectionState.QuorumLost.class);
        } finally {
            PinNode.shutdown(h);
        }
    }

    /// The observation is for an eligible leader only: a commit naming a node outside the electorate moves nothing.
    @Test
    void quorumLost_commitOfAnIneligibleLeader_recordsNothing() {
        var h = quorumLost();

        try {
            var ctx = PinNode.ctxOf(h);

            assertThat(ctx.isEligible(OUTSIDER)).as("instrument: the outsider is not in the electorate").isFalse();
            OnDrainer.dispatch(h, leaderCommitted(OUTSIDER, COMMITTED));
            assertThat(ctx.committedViewSequence()).as("an ineligible leader's sequence is not observed").isZero();
        } finally {
            PinNode.shutdown(h);
        }
    }

    /// A leader pushed while the node waits for its KV sync is adopted, and the sequence it carries is recorded.
    @Test
    void awaitingKvSync_pushedLeader_isAdoptedAndRecordsItsSequence() {
        var h = PinNode.awaitingKvSync(MessageRouter.mutable(), _ -> true);

        try {
            var ctx = PinNode.ctxOf(h);

            OnDrainer.dispatch(h, leaderCommitted(PEER_A, COMMITTED));
            assertThat(h.state()).as("the pushed leader is adopted").isInstanceOf(LeaderElectionState.Led.class);
            assertThat(ctx.committedViewSequence()).as("the adopted commit's sequence is observed").isEqualTo(COMMITTED);
        } finally {
            PinNode.shutdown(h);
        }
    }

    /// A passive node does not adopt a pushed leader into a tenure but still records the sequence the push carries.
    @Test
    void passive_pushedCommit_recordsItsSequence() {
        var h = PinNode.dormant(MessageRouter.mutable(), _ -> true, () -> true);

        try {
            var ctx = PinNode.ctxOf(h);

            OnDrainer.dispatch(h, new PassiveDirectory(ALL));
            assertThat(h.state()).as("instrument: the directory made the node passive").isInstanceOf(LeaderElectionState.Passive.class);
            OnDrainer.dispatch(h, leaderCommitted(PEER_A, COMMITTED));
            assertThat(ctx.committedViewSequence()).as("the pushed commit's sequence is observed").isEqualTo(COMMITTED);
        } finally {
            PinNode.shutdown(h);
        }
    }

    /// The lease trips on the 4th consecutive silent check, not the 5th: three silent checks keep the leader, the fourth ends it.
    @Test
    void lease_tripsOnTheThresholdCheck_notOneLater() {
        var h = PinNode.ledUnderPeerA(MessageRouter.mutable(), _ -> false);

        try {
            var checks = LeaderElectionDefaults.LEADER_SILENCE_THRESHOLD_INTERVALS;

            for (var i = 1; i < checks; i++) {
                OnDrainer.dispatch(h, new LeaseCheckDue());
                assertThat(h.state()).as("silent check %s of %s: the lease holds", i, checks).isInstanceOf(LeaderElectionState.Led.class);
            }
            OnDrainer.dispatch(h, new LeaseCheckDue());
            assertThat(h.state()).as("silent check %s: the lease expired and the node re-elects", checks)
                      .isInstanceOf(LeaderElectionState.ReElecting.class);
        } finally {
            PinNode.shutdown(h);
        }
    }

    /// One fresh ping resets the count: the silence must be CONSECUTIVE. Three silent checks, a fresh one, three silent
    /// checks again never reach the threshold of four.
    @Test
    void lease_aFreshPingResetsTheSilentCount() {
        var fresh = new AtomicBoolean(false);
        var h = PinNode.ledUnderPeerA(MessageRouter.mutable(), _ -> fresh.get());

        try {
            var below = LeaderElectionDefaults.LEADER_SILENCE_THRESHOLD_INTERVALS - 1;

            checks(h, below);
            fresh.set(true);
            checks(h, 1);
            fresh.set(false);
            checks(h, below);
            assertThat(h.state()).as("%s silent, one fresh, %s silent: never %s in a row", below, below, below + 1)
                      .isInstanceOf(LeaderElectionState.Led.class);
        } finally {
            PinNode.shutdown(h);
        }
    }

    private static void checks(FsmTestHarness<LeaderElectionState, ClusterFsmEvent> h, int count) {
        for (var i = 0; i < count; i++) {
            OnDrainer.dispatch(h, new LeaseCheckDue());
        }
    }

    private static FsmTestHarness<LeaderElectionState, ClusterFsmEvent> quorumLost() {
        var h = PinNode.awaitingKvSync(MessageRouter.mutable(), _ -> true);

        OnDrainer.dispatch(h, new ClusterFsmEvent.QuorumDisappeared());
        assertThat(h.state()).as("instrument: the quorum loss moved the node to QuorumLost").isInstanceOf(LeaderElectionState.QuorumLost.class);

        return h;
    }
}
