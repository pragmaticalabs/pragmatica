/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 */

package org.pragmatica.consensus.leader.fsm;


import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.ConsensusReady;
import org.pragmatica.consensus.topology.TransportObservation.ObservationSource;
import org.pragmatica.consensus.topology.TransportObservation.PeerDisconnected;
import org.pragmatica.consensus.topology.TransportObservation.PeerReconnected;
import org.pragmatica.lang.io.TimeSpan;

import java.util.List;

import static org.pragmatica.consensus.leader.fsm.LeaderCommits.commitLeader;
import static org.pragmatica.consensus.fsm.Observations.seq;
import static org.assertj.core.api.Assertions.assertThat;

/// A-03 (cluster T assessment, rc4 `7c786db0d3`): a follower's link to its leader flaps. The transport emits
/// `PeerDisconnected` (view without the leader) and, on re-attach, `PeerReconnected` (view with it, see
/// `QuicReconnectObservationControlTest` for the producer side). The leader FSM stores its topology by replacement
/// from the last event, so `LeaderManager.peerReconnected` must dispatch `NodeAdded` like `peerJoined`; when it did
/// nothing the follower kept a live, reconnected leader out of its view and kept "suspecting" it until some unrelated
/// topology event replaced the view (second review: deposing needs a majority of the electorate to doubt; the effect
/// was a stale follower plus a standing pre-vote retry loop, not a lone deposition).
///
/// Level: the real FSM, context and pre-vote of one follower (the construction of `LeaderPreVoteTest`), fed the two
/// transport events. Nothing is mocked; the consumer is the unit under test. The real transport producing the
/// events is in `LeaderReconnectTransportTest` (NT-A10).
@Timeout(30)
class LeaderReconnectTripwireTest {
    private static final NodeId N1 = new NodeId("node-1");
    private static final NodeId N2 = new NodeId("node-2");
    private static final NodeId N3 = new NodeId("node-3");
    private static final List<NodeId> ALL = List.of(N1, N2, N3);
    private static final TimeSpan LONG = TimeSpan.timeSpan(60).seconds();

    private FollowerNode follower;

    @AfterEach
    void tearDown() {
        if (follower != null) {
            follower.manager.stop();
        }
    }

    /// Node 2 following node 1 (`led`) or electing after the KV-sync grace, pre-vote on (as in production), nobody to
    /// answer its questions.
    private static FollowerNode follower(boolean led) {
        var node = new FollowerNode(LeaderElectionContext::dormant);

        node.harness.dispatch(new ClusterFsmEvent.QuorumEstablished());
        node.harness.dispatch(new ClusterFsmEvent.NodeAdded(N2, ALL, seq()));
        node.harness.dispatch(new ConsensusReady());
        if (led) {
            commitLeader(node.harness, N1, 1L);
        } else {
            node.harness.dispatch(new LeaderElectionEvents.KvSyncGraceTimeout());
        }

        return node;
    }

    /// The follower after its leader link flapped: disconnected (view without the leader), then reconnected.
    private FollowerNode afterTheLeaderLinkFlapped() {
        follower = follower(true);
        follower.manager.peerDisconnected(new PeerDisconnected(N1, List.of(N2, N3), ObservationSource.QUIC, seq()));
        follower.manager.peerReconnected(new PeerReconnected(N1, ALL, ObservationSource.QUIC, seq()));

        return follower;
    }

    @Test
    void leaderManager_asksNoPreVoteQuestion_whenAPeerReconnects() {
        follower = follower(true);

        follower.manager.peerReconnected(new PeerReconnected(N1, ALL, ObservationSource.QUIC, seq()));

        assertThat(follower.sends.get()).as("a reconnect is a join, not a loss of the leader: no pre-vote round").isZero();
        assertThat(follower.followsTheLeader()).isTrue();
    }

    @Test
    void leaderManager_storesOnlyEligibleNodes_whenAReconnectRestoresTheView() {
        follower = follower(true);
        follower.ctx.installVoters(List.of(N1, N2));
        follower.manager.peerDisconnected(new PeerDisconnected(N1, List.of(N2, N3), ObservationSource.QUIC, seq()));

        follower.manager.peerReconnected(new PeerReconnected(N1, ALL, ObservationSource.QUIC, seq()));
        follower.ctx.installVoters(ALL);

        assertThat(follower.ctx.currentTopology()).as("node-3 was not a voter when the view was stored").containsExactlyInAnyOrder(N1, N2);
    }

    @Test
    void leaderManager_leavesAnElectingNodesTickAlone_whenAReconnectChangesNothing() {
        var electing = anElectingRankTwoNode();
        var tickBefore = electing.tickFuture().get();

        follower.manager.peerReconnected(new PeerReconnected(N1, ALL, ObservationSource.QUIC, seq()));

        assertThat(electing.tickFuture().get() == tickBefore).as("the rank staircase tick is not rescheduled by an unchanged-view reconnect").isTrue();
    }

    @Test
    void leaderManager_dispatchesNothing_whenAnIneligiblePeerReconnectsAndTheEligibleViewIsUnchanged() {
        var electing = anElectingRankTwoNode();

        follower.ctx.installVoters(List.of(N1, N2));
        var tickBefore = electing.tickFuture().get();
        follower.manager.peerReconnected(new PeerReconnected(N3, ALL, ObservationSource.QUIC, seq()));

        assertThat(electing.tickFuture().get() == tickBefore).as("a non-voter coming back changes no eligible view, so no event").isTrue();
    }

    @Test
    void leaderManager_restoresTheView_whenAnElectingNodeReconnectsAPeerItLacked() {
        var electing = anElectingRankTwoNode();
        var tickBefore = electing.tickFuture().get();

        follower.manager.peerDisconnected(new PeerDisconnected(N3, List.of(N1, N2), ObservationSource.QUIC, seq()));
        var tickAfterDisconnect = electing.tickFuture().get();
        follower.manager.peerReconnected(new PeerReconnected(N3, ALL, ObservationSource.QUIC, seq()));

        assertThat(tickAfterDisconnect == tickBefore).as("control: a changed view does reschedule").isFalse();
        assertThat(follower.ctx.currentTopology()).as("the reconnected peer is back in the view").contains(N3);
    }

    @Test
    void leaderManager_refreshesTheView_whenAReconnectedPeerIsStillStoredButTheViewChanged() {
        follower = follower(true);
        follower.manager.peerDisconnected(new PeerDisconnected(N3, List.of(N1, N2), ObservationSource.QUIC, seq()));

        follower.manager.peerReconnected(new PeerReconnected(N1, ALL, ObservationSource.QUIC, seq()));

        assertThat(follower.ctx.currentTopology()).as("node-1 was already stored, but the view gained node-3").contains(N3);
    }

    /// Node 2, rank 1 of three, driven into `Electing` with a proposal that never settles.
    private LeaderElectionState.Electing anElectingRankTwoNode() {
        follower = follower(false);

        return (LeaderElectionState.Electing) follower.harness.state();
    }

    @Test
    void leaderManager_restoresTheLeaderToTheView_afterItReconnects() {
        var flapped = afterTheLeaderLinkFlapped();

        assertThat(flapped.followsTheLeader()).as("control: the follower still follows node 1 (pre-vote holds it in Led)").isTrue();
        assertThat(flapped.ctx.currentTopology()).as("view after the leader reconnected").contains(N1);
        assertThat(flapped.suspectsTheLeader()).as("follower suspects a connected leader").isFalse();
    }
}
