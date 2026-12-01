/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */

package org.pragmatica.consensus.leader.fsm;

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.leader.LeaderManager.LeaderProposalHandler;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaderCommitted;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.statemachine.FsmTestHarness;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.pragmatica.consensus.fsm.Observations.seq;
import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaderCommitted.leaderCommitted;

/// R6 verification: `QuorumWaiting` is part of the always-listening KV poll path. On entry it
/// pulls the cluster KV-Store via `currentLeaderFromKvSupplier`; the periodic re-check ALSO
/// pulls KV in addition to consensus-readiness. A re-joining node whose snapshot included
/// `LeaderKey` short-circuits straight to `Led` without paying the consensus-readiness wait
/// or the AwaitingKvSync grace window.
class QuorumWaitingKvPollTest {
    private static final NodeId SELF = new NodeId("node-1");
    private static final NodeId PEER_A = new NodeId("node-2");
    private static final NodeId PEER_B = new NodeId("node-3");

    private static final TimeSpan PROPOSAL_RETRY_DELAY = TimeSpan.timeSpan(60).seconds();
    private static final TimeSpan BASE_ELECTION_DELAY = TimeSpan.timeSpan(60).seconds();
    private static final TimeSpan PER_RANK_DELAY = TimeSpan.timeSpan(60).seconds();
    private static final TimeSpan PROPOSAL_TIMEOUT = TimeSpan.timeSpan(60).seconds();
    private static final TimeSpan KV_SYNC_GRACE_DELAY = TimeSpan.timeSpan(60).seconds();
    private static final TimeSpan LONG_OBSERVATION_INTERVAL = TimeSpan.timeSpan(60).seconds();

    /// Cluster mode (a proposal handler is present): FIX 1 adopts a committed KV leader absent from the view only in
    /// cluster mode; #3092 I2 holds a LOCAL-mode leader to the applied view, so the local mode of this harness
    /// would drop PEER_A against the empty topology.
    private static final LeaderProposalHandler CLUSTER_HANDLER = (candidate, viewSequence) -> Promise.success(Unit.unit());

    private FsmTestHarness<LeaderElectionState, ClusterFsmEvent> buildHarness(
            AtomicBoolean consensusReady,
            AtomicReference<Option<NodeId>> kvLeader) {
        return buildHarness(consensusReady, kvLeader, Option.some(CLUSTER_HANDLER));
    }

    private FsmTestHarness<LeaderElectionState, ClusterFsmEvent> buildHarness(
            AtomicBoolean consensusReady,
            AtomicReference<Option<NodeId>> kvLeader,
            Option<LeaderProposalHandler> proposalHandler) {
        return FsmTestHarness.<LeaderElectionState, ClusterFsmEvent>harness(
                "quorum-waiting-kv-poll-test",
                fsm -> {
                    var ctx = new LeaderElectionContext(fsm,
                                                        SELF,
                                                        proposalHandler,
                                                        List.of(SELF, PEER_A, PEER_B),
                                                        MessageRouter.mutable(),
                                                        PROPOSAL_RETRY_DELAY,
                                                        BASE_ELECTION_DELAY,
                                                        PER_RANK_DELAY,
                                                        PROPOSAL_TIMEOUT,
                                                        LeaderElectionDefaults.DEFAULT_STUCK_ELECTION_THRESHOLD,
                                                        LeaderElectionDefaults.DEFAULT_JITTER_SOURCE,
                                                        LeaderElectionDefaults.DEFAULT_RABIA_TERM_SUPPLIER,
                                                        consensusReady::get,
                                                        () -> kvLeader.get().map(leader -> leaderCommitted(leader, 1L)),
                                                        KV_SYNC_GRACE_DELAY,
                                                        LONG_OBSERVATION_INTERVAL);
                    return ctx.dormant();
                });
    }

    /// Re-joining node: snapshot replay populated `LeaderKey` locally before the FSM saw
    /// `QuorumEstablished`. On entry to `QuorumWaiting` the synchronous KV pull synthesizes a
    /// `LeaderCommitted` and the FSM transitions straight to `Led(thatLeader)` — no wait for
    /// consensus-readiness, no AwaitingKvSync grace window paid.
    @Test
    void quorumWaiting_kvHasLeaderOnEntry_synchronousTransitionToLed() {
        var consensusReady = new AtomicBoolean(false);
        var kvLeader = new AtomicReference<>(Option.some(PEER_A));
        var h = buildHarness(consensusReady, kvLeader);

        // Seed topology so adoptLeaderIfInTopology accepts PEER_A.
        OnDrainer.dispatch(h, new ClusterFsmEvent.NodeAdded(PEER_A, List.of(SELF, PEER_A, PEER_B), seq()));
        OnDrainer.dispatch(h, new ClusterFsmEvent.QuorumEstablished());

        // Synchronous: Dormant → QuorumWaiting.onEntry → adoptLeaderFromKvIfPresent →
        // LeaderCommitted dispatched → handler arm transitions to Led(PEER_A).
        assertThat(h.state())
                .as("QuorumWaiting.onEntry pulled KV synchronously, advanced straight to Led")
                .isInstanceOf(LeaderElectionState.Led.class);
        assertThat(((LeaderElectionState.Led) h.state()).leader()).isEqualTo(PEER_A);

        OnDrainer.dispatch(h, new ClusterFsmEvent.Shutdown());
    }

    /// Periodic re-check ALSO pulls KV. consensus stays not-ready, but a peer commits a leader
    /// while the FSM is sitting in QuorumWaiting. The 1Hz poll observes the new KV value via
    /// `adoptLeaderFromKvIfPresent` and the FSM transitions to `Led` — without waiting for
    /// consensus-readiness to flip.
    @Test
    void quorumWaiting_kvLeaderAppearsDuringPoll_transitionsToLed() throws InterruptedException {
        var consensusReady = new AtomicBoolean(false);
        var kvLeader = new AtomicReference<>(Option.<NodeId>none());
        var h = buildHarness(consensusReady, kvLeader);

        h.dispatch(new ClusterFsmEvent.NodeAdded(PEER_A, List.of(SELF, PEER_A, PEER_B), seq()));
        h.dispatch(new ClusterFsmEvent.QuorumEstablished());
        assertThat(h.state())
                .as("FSM in QuorumWaiting because consensus is not ready and KV is empty")
                .isInstanceOf(LeaderElectionState.QuorumWaiting.class);

        // Mid-window, a peer commits a leader. The 1Hz poll picks it up.
        kvLeader.set(Option.some(PEER_A));

        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline
               && !(h.state() instanceof LeaderElectionState.Led)) {
            Thread.sleep(50);
        }

        assertThat(h.state())
                .as("QuorumWaiting periodic poll pulled KV and advanced to Led without "
                    + "waiting for consensus-readiness flip")
                .isInstanceOf(LeaderElectionState.Led.class);
        assertThat(((LeaderElectionState.Led) h.state()).leader()).isEqualTo(PEER_A);

        h.dispatch(new ClusterFsmEvent.Shutdown());
    }

    /// FIX 1 (B5-facet-2): a committed KV leader NOT yet in the transport topology is adopted
    /// UNCONDITIONALLY — the consensus decision overrides observed transport state (WARN logged).
    /// This OVERTURNS the prior contract (which kept the FSM in QuorumWaiting until topology
    /// caught up); that gate was the second root of the 600s never-READY wedge.
    @Test
    void quorumWaiting_kvLeaderNotInTopology_adoptsUnconditionally() {
        var consensusReady = new AtomicBoolean(false);
        // KV reports PEER_A but topology is still empty (haven't received NodeAdded yet).
        var kvLeader = new AtomicReference<>(Option.some(PEER_A));
        var h = buildHarness(consensusReady, kvLeader);

        OnDrainer.dispatch(h, new ClusterFsmEvent.QuorumEstablished());

        assertThat(h.state())
                .as("committed KV leader adopted despite empty topology — consensus overrides transport (FIX 1)")
                .isInstanceOf(LeaderElectionState.Led.class);
        assertThat(((LeaderElectionState.Led) h.state()).leader()).isEqualTo(PEER_A);

        OnDrainer.dispatch(h, new ClusterFsmEvent.Shutdown());
    }

    /// #3092 I2, LOCAL mode (no proposal handler): the counterpart of the cluster-mode test above. A KV leader absent
    /// from the applied view is dropped on the QuorumWaiting entry pull, not adopted: no `Led`, no leader published.
    @Test
    void local_quorumWaiting_kvLeaderNotInTopology_isDropped() {
        var consensusReady = new AtomicBoolean(false);
        var kvLeader = new AtomicReference<>(Option.some(PEER_A));
        var h = buildHarness(consensusReady, kvLeader, Option.none());

        h.dispatch(new ClusterFsmEvent.QuorumEstablished());

        assertThat(h.state().ctx().isLocalMode()).as("control: local mode").isTrue();
        assertThat(h.state())
                .as("I2 local: no Led for a KV leader absent from the view")
                .isNotInstanceOf(LeaderElectionState.Led.class);
        assertThat(h.state().ctx().currentLeader()).as("no leader published").isEqualTo(Option.none());

        h.dispatch(new ClusterFsmEvent.Shutdown());
    }
}
