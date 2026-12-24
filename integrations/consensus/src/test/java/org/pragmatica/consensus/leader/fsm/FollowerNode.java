/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.leader.LeaderManager.FsmBackedLeaderManager;
import org.pragmatica.consensus.leader.LeaderManager.LeaderProposalHandler;
import org.pragmatica.consensus.net.NetworkServiceMessage.Send;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.statemachine.FsmTestHarness;

import static org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaderCommitted.leaderCommitted;

/// Node 2 of a three-node cluster with the real FSM, context and manager, started in the state `initial` picks (no
/// entry action runs for a directly started state). Every delay is 60 s, so a row drives each step itself. Shared by
/// [LeaderReconnectTripwireTest], [PeerObservationOrderTest] and [ViewApplicationTableTest]; each keeps its own script
/// that brings the node to the state it asserts on.
final class FollowerNode {
    static final NodeId N1 = new NodeId("node-1");
    static final NodeId N2 = new NodeId("node-2");
    static final NodeId N3 = new NodeId("node-3");
    static final List<NodeId> ALL = List.of(N1, N2, N3);

    private static final TimeSpan LONG = TimeSpan.timeSpan(60).seconds();

    final FsmTestHarness<LeaderElectionState, ClusterFsmEvent> harness;
    final LeaderElectionContext ctx;
    final FsmBackedLeaderManager manager;
    final AtomicInteger sends = new AtomicInteger();

    /// Cluster mode with the pre-vote on, as in production.
    FollowerNode(Function<LeaderElectionContext, LeaderElectionState> initial) {
        this(initial, true);
    }

    /// Cluster mode; `preVote = false`: a lost leader goes straight to `ReElecting`, so leaving `Led` is observable.
    FollowerNode(Function<LeaderElectionContext, LeaderElectionState> initial, boolean preVote) {
        this(initial, false, Option::none, LONG, preVote);
    }

    /// `local`: the absence of a proposal handler. `kvLeader` is the KV store's committed leader (sequence 1), if any.
    FollowerNode(Function<LeaderElectionContext, LeaderElectionState> initial,
                 boolean local,
                 Supplier<Option<NodeId>> kvLeader,
                 TimeSpan retryDelay,
                 boolean preVote) {
        var router = MessageRouter.mutable();
        var holder = new AtomicReference<LeaderElectionContext>();
        LeaderProposalHandler handler = (candidate, viewSequence) -> Promise.success(Unit.unit());
        var proposalHandler = local
                              ? Option.<LeaderProposalHandler>none()
                              : Option.some(handler);

        harness = FsmTestHarness.<LeaderElectionState, ClusterFsmEvent> harness("follower-node", fsm -> {
            var context = new LeaderElectionContext(fsm,
                                                    N2,
                                                    proposalHandler,
                                                    ALL,
                                                    router,
                                                    retryDelay,
                                                    LONG,
                                                    LONG,
                                                    LONG,
                                                    LeaderElectionDefaults.DEFAULT_STUCK_ELECTION_THRESHOLD,
                                                    LeaderElectionDefaults.DEFAULT_JITTER_SOURCE,
                                                    LeaderElectionDefaults.DEFAULT_RABIA_TERM_SUPPLIER,
                                                    () -> true,
                                                    () -> kvLeader.get()
                                                                  .map(leader -> leaderCommitted(leader, 1L)),
                                                    LONG,
                                                    LONG,
                                                    LONG,
                                                    _ -> true,
                                                    LONG);

            holder.set(context);
            return initial.apply(context);
        });
        ctx = holder.get();
        if (preVote) {
            ctx.enablePreVote(LONG);
        }
        router.addRoute(Send.class, (Consumer<Send>) _ -> sends.incrementAndGet());
        manager = LeaderInboundForTest.manager(ctx, local);
    }

    boolean followsTheLeader() {
        return harness.state() instanceof LeaderElectionState.Led led && led.leader().equals(N1);
    }

    boolean suspectsTheLeader() {
        return harness.state() instanceof LeaderElectionState.Led led && led.isLeaderSuspected();
    }

    String state() {
        return harness.state().getClass().getSimpleName();
    }

    /// The leader as `N<n>`, or `-` when there is none.
    String leader() {
        return ctx.currentLeader().map(NodeId::id).map(FollowerNode::shortName).or("-");
    }

    static String shortName(String id) {
        return "N" + id.substring(id.lastIndexOf('-') + 1);
    }
}
