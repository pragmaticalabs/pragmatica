/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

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

import static org.pragmatica.consensus.fsm.Observations.seq;
import static org.assertj.core.api.Assertions.assertThat;

/// Shared node for the #3846 edit-round pins (#3855): a three-node cluster-mode election whose every timer is long (60 s),
/// so a row drives each step itself and nothing fires behind it. The lease interval and warm-up are long for the same reason:
/// a lease check is dispatched by the row, never by the clock.
final class PinNode {
    static final NodeId SELF = new NodeId("node-1");
    static final NodeId PEER_A = new NodeId("node-2");
    static final NodeId PEER_B = new NodeId("node-3");
    static final NodeId OUTSIDER = new NodeId("node-9");
    static final List<NodeId> ALL = List.of(SELF, PEER_A, PEER_B);
    static final TimeSpan LONG = TimeSpan.timeSpan(60).seconds();

    private static final LeaderProposalHandler CLUSTER_HANDLER = (candidate, viewSequence) -> Promise.success(Unit.unit());

    private PinNode() {}

    /// A dormant node; `consensusReady` decides whether quorum leads to `AwaitingKvSync` (ready) or `QuorumWaiting`.
    static FsmTestHarness<LeaderElectionState, ClusterFsmEvent> dormant(MessageRouter router,
                                                                       Predicate<NodeId> pingFresh,
                                                                       BooleanSupplier consensusReady) {
        return dormant(router, pingFresh, consensusReady, Option::none, LONG, LONG);
    }

    /// A dormant node with the KV read, the KV-sync grace and the proposal retry delay (which is also the pre-vote's
    /// back-off between two rounds) of the caller's choosing.
    static FsmTestHarness<LeaderElectionState, ClusterFsmEvent> dormant(MessageRouter router,
                                                                       Predicate<NodeId> pingFresh,
                                                                       BooleanSupplier consensusReady,
                                                                       Supplier<Option<LeaderCommitted>> kv,
                                                                       TimeSpan grace,
                                                                       TimeSpan retryDelay) {
        return FsmTestHarness.<LeaderElectionState, ClusterFsmEvent> harness("pin-node",
                                                                            fsm -> new LeaderElectionContext(fsm,
                                                                                                             SELF,
                                                                                                             Option.some(CLUSTER_HANDLER),
                                                                                                             ALL,
                                                                                                             router,
                                                                                                             retryDelay,
                                                                                                             LONG,
                                                                                                             LONG,
                                                                                                             LONG,
                                                                                                             LeaderElectionDefaults.DEFAULT_STUCK_ELECTION_THRESHOLD,
                                                                                                             LeaderElectionDefaults.DEFAULT_JITTER_SOURCE,
                                                                                                             LeaderElectionDefaults.DEFAULT_RABIA_TERM_SUPPLIER,
                                                                                                             consensusReady::getAsBoolean,
                                                                                                             kv,
                                                                                                             grace,
                                                                                                             LONG,
                                                                                                             LONG,
                                                                                                             pingFresh,
                                                                                                             LONG).dormant());
    }

    /// Quorum, the view and consensus readiness: the node waits in `AwaitingKvSync` (no KV leader, long grace).
    static FsmTestHarness<LeaderElectionState, ClusterFsmEvent> awaitingKvSync(MessageRouter router,
                                                                              Predicate<NodeId> pingFresh) {
        return awaitingKvSync(router, pingFresh, LONG);
    }

    /// As above, with the proposal retry delay of the caller's choosing.
    static FsmTestHarness<LeaderElectionState, ClusterFsmEvent> awaitingKvSync(MessageRouter router,
                                                                              Predicate<NodeId> pingFresh,
                                                                              TimeSpan retryDelay) {
        var h = dormant(router, pingFresh, () -> true, Option::none, LONG, retryDelay);

        OnDrainer.dispatch(h, new ClusterFsmEvent.NodeAdded(PEER_A, ALL, seq()));
        OnDrainer.dispatch(h, new ClusterFsmEvent.QuorumEstablished());
        assertThat(h.state()).as("instrument: ready consensus and no KV leader wait in AwaitingKvSync")
                  .isInstanceOf(LeaderElectionState.AwaitingKvSync.class);

        return h;
    }

    /// `Led(PEER_A)` the way production reaches it: the view, quorum, then the leader commit on the drainer.
    static FsmTestHarness<LeaderElectionState, ClusterFsmEvent> ledUnderPeerA(MessageRouter router,
                                                                             Predicate<NodeId> pingFresh) {
        return ledUnderPeerA(router, pingFresh, LONG);
    }

    /// As above, with the proposal retry delay of the caller's choosing.
    static FsmTestHarness<LeaderElectionState, ClusterFsmEvent> ledUnderPeerA(MessageRouter router,
                                                                             Predicate<NodeId> pingFresh,
                                                                             TimeSpan retryDelay) {
        var h = awaitingKvSync(router, pingFresh, retryDelay);

        LeaderCommits.commitLeaderOnDrainer(h, PEER_A, 1L);
        assertThat(h.state()).as("instrument: the commit moved the node to Led(PEER_A)")
                  .isInstanceOf(LeaderElectionState.Led.class);

        return h;
    }

    static void shutdown(FsmTestHarness<LeaderElectionState, ClusterFsmEvent> h) {
        OnDrainer.dispatch(h, new ClusterFsmEvent.Shutdown());
    }

    static LeaderElectionContext ctxOf(FsmTestHarness<LeaderElectionState, ClusterFsmEvent> h) {
        return h.state()
                .ctx();
    }

    /// The handle of the entry the harness's Fsm holds: what the `Led` state hands the pre-vote when it suspects.
    static LeaderElectionContext.EpisodeHandle ledHandle(FsmTestHarness<LeaderElectionState, ClusterFsmEvent> h) {
        return ctxOf(h).entryEpisode(h.fsm().entered().lifetime());
    }
}
