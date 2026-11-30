/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.leader.LeaderManager.LeaderProposalHandler;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaderCommitted;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.statemachine.Fsm;
import org.pragmatica.statemachine.FsmObserver;


/// Factory for the leader-election FSM. Builds the Fsm with a constructor-driven initial-state
/// factory: the factory receives the partially-constructed Fsm, creates the shared
/// [`LeaderElectionContext`] (which in turn builds every per-FSM state singleton), captures the
/// context in an `AtomicReference` holder for the caller, and returns the `Dormant` initial state. Every factory returns
/// the [LeaderWiring] of the built election (#3846): the context and the one granted [LeaderInbound] stay in the package,
/// the owner reaches them only through `LeaderWiring#start`.
///
/// No dispatcher thread: `Fsm.dispatch` runs on the thread draining the node's serial executor (#3587,
/// [`LeaderInbound#serially`]), which every leader-election event of the node enters; a direct `Fsm.dispatch`
/// (tests only) runs on the caller's thread.
public final class LeaderElectionFsm {
    private LeaderElectionFsm() {}

    public static LeaderWiring leaderElectionFsm(NodeId self,
                                                 Option<LeaderProposalHandler> proposalHandler,
                                                 List<NodeId> expectedCluster,
                                                 MessageRouter router,
                                                 TimeSpan proposalRetryDelay,
                                                 TimeSpan baseElectionDelay,
                                                 TimeSpan perRankDelay) {
        return leaderElectionFsm(self,
                                 proposalHandler,
                                 expectedCluster,
                                 router,
                                 proposalRetryDelay,
                                 baseElectionDelay,
                                 perRankDelay,
                                 FsmObserver.noop(),
                                 LeaderElectionDefaults.DEFAULT_RABIA_TERM_SUPPLIER,
                                 LeaderElectionDefaults.DEFAULT_CONSENSUS_READY_SUPPLIER);
    }

    static LeaderWiring leaderElectionFsm(NodeId self,
                                          Option<LeaderProposalHandler> proposalHandler,
                                          List<NodeId> expectedCluster,
                                          MessageRouter router,
                                          TimeSpan proposalRetryDelay,
                                          TimeSpan baseElectionDelay,
                                          TimeSpan perRankDelay,
                                          FsmObserver<LeaderElectionState, ClusterFsmEvent> observer) {
        return leaderElectionFsm(self,
                                 proposalHandler,
                                 expectedCluster,
                                 router,
                                 proposalRetryDelay,
                                 baseElectionDelay,
                                 perRankDelay,
                                 observer,
                                 LeaderElectionDefaults.DEFAULT_RABIA_TERM_SUPPLIER,
                                 LeaderElectionDefaults.DEFAULT_CONSENSUS_READY_SUPPLIER);
    }

    static LeaderWiring leaderElectionFsm(NodeId self,
                                          Option<LeaderProposalHandler> proposalHandler,
                                          List<NodeId> expectedCluster,
                                          MessageRouter router,
                                          TimeSpan proposalRetryDelay,
                                          TimeSpan baseElectionDelay,
                                          TimeSpan perRankDelay,
                                          FsmObserver<LeaderElectionState, ClusterFsmEvent> observer,
                                          Supplier<Long> rabiaTermSupplier) {
        return leaderElectionFsm(self,
                                 proposalHandler,
                                 expectedCluster,
                                 router,
                                 proposalRetryDelay,
                                 baseElectionDelay,
                                 perRankDelay,
                                 observer,
                                 rabiaTermSupplier,
                                 LeaderElectionDefaults.DEFAULT_CONSENSUS_READY_SUPPLIER);
    }

    /// Factory accepting rabia-term + consensus-readiness suppliers; defaults the KV-leader
    /// supplier to `Option.none()`. Existing callers (and tests) that don't need the pull-from-KV
    /// path stay on this overload.
    static LeaderWiring leaderElectionFsm(NodeId self,
                                          Option<LeaderProposalHandler> proposalHandler,
                                          List<NodeId> expectedCluster,
                                          MessageRouter router,
                                          TimeSpan proposalRetryDelay,
                                          TimeSpan baseElectionDelay,
                                          TimeSpan perRankDelay,
                                          FsmObserver<LeaderElectionState, ClusterFsmEvent> observer,
                                          Supplier<Long> rabiaTermSupplier,
                                          Supplier<Boolean> consensusReadySupplier) {
        return leaderElectionFsm(self,
                                 proposalHandler,
                                 expectedCluster,
                                 router,
                                 proposalRetryDelay,
                                 baseElectionDelay,
                                 perRankDelay,
                                 observer,
                                 rabiaTermSupplier,
                                 consensusReadySupplier,
                                 LeaderElectionDefaults.DEFAULT_CURRENT_LEADER_FROM_KV_SUPPLIER);
    }

    /// Full-arity factory accepting all injectable suppliers including the cluster KV-Store
    /// leader accessor. Production wiring (Aether's `RabiaNode`) plumbs:
    ///   - `RabiaEngine::isActive` as `consensusReadySupplier` (push-side: ready-state poll)
    ///   - `LeaderKey` read as the committed `LeaderCommitted(leader, viewSequence)` as `currentLeaderFromKvSupplier`
    ///     (pull-side: cluster's source-of-truth leader read)
    /// Together they make the FSM pull-and-push on every `Electing`/`ReElecting` entry + tick:
    /// the FSM never gets stuck waiting for a notification that already fired (or never will).
    static LeaderWiring leaderElectionFsm(NodeId self,
                                          Option<LeaderProposalHandler> proposalHandler,
                                          List<NodeId> expectedCluster,
                                          MessageRouter router,
                                          TimeSpan proposalRetryDelay,
                                          TimeSpan baseElectionDelay,
                                          TimeSpan perRankDelay,
                                          FsmObserver<LeaderElectionState, ClusterFsmEvent> observer,
                                          Supplier<Long> rabiaTermSupplier,
                                          Supplier<Boolean> consensusReadySupplier,
                                          Supplier<Option<LeaderCommitted>> currentLeaderFromKvSupplier) {
        return leaderElectionFsm(self,
                                 proposalHandler,
                                 expectedCluster,
                                 router,
                                 proposalRetryDelay,
                                 baseElectionDelay,
                                 perRankDelay,
                                 observer,
                                 rabiaTermSupplier,
                                 consensusReadySupplier,
                                 currentLeaderFromKvSupplier,
                                 LeaderElectionDefaults.DEFAULT_LEADER_PING_FRESH_FN);
    }

    /// Full-arity factory adding the leader-acting lease predicate consulted by
    /// [`LeaderElectionState.Led`]. Production wiring backs it with the follower's observed
    /// leader-ping freshness (`ClusterSyncCollector::hasAuthoritativeReadiness`); callers that
    /// don't wire a freshness signal stay on the prior overload (lease-neutral default).
    static LeaderWiring leaderElectionFsm(NodeId self,
                                          Option<LeaderProposalHandler> proposalHandler,
                                          List<NodeId> expectedCluster,
                                          MessageRouter router,
                                          TimeSpan proposalRetryDelay,
                                          TimeSpan baseElectionDelay,
                                          TimeSpan perRankDelay,
                                          FsmObserver<LeaderElectionState, ClusterFsmEvent> observer,
                                          Supplier<Long> rabiaTermSupplier,
                                          Supplier<Boolean> consensusReadySupplier,
                                          Supplier<Option<LeaderCommitted>> currentLeaderFromKvSupplier,
                                          Predicate<NodeId> leaderPingFreshFn) {
        var ctx = context(self,
                          proposalHandler,
                          expectedCluster,
                          router,
                          proposalRetryDelay,
                          baseElectionDelay,
                          perRankDelay,
                          observer,
                          rabiaTermSupplier,
                          consensusReadySupplier,
                          currentLeaderFromKvSupplier,
                          leaderPingFreshFn);

        return LeaderWiring.leaderWiring(ctx, LeaderInbound.leaderInbound(ctx));
    }

    /// Observer-free twin of the overload taking rabia-term supplier (#3846 S7): the same election with no
    /// Fsm observer, so a caller outside the package never names `FsmObserver`. The observer forms are package-private.
    public static LeaderWiring leaderElectionFsm(NodeId self,
                                                 Option<LeaderProposalHandler> proposalHandler,
                                                 List<NodeId> expectedCluster,
                                                 MessageRouter router,
                                                 TimeSpan proposalRetryDelay,
                                                 TimeSpan baseElectionDelay,
                                                 TimeSpan perRankDelay,
                                                 Supplier<Long> rabiaTermSupplier) {
        return leaderElectionFsm(self,
                                 proposalHandler,
                                 expectedCluster,
                                 router,
                                 proposalRetryDelay,
                                 baseElectionDelay,
                                 perRankDelay,
                                 FsmObserver.noop(),
                                 rabiaTermSupplier);
    }

    /// Observer-free twin of the overload taking rabia-term and consensus-readiness suppliers (#3846 S7): the same election with no
    /// Fsm observer, so a caller outside the package never names `FsmObserver`. The observer forms are package-private.
    public static LeaderWiring leaderElectionFsm(NodeId self,
                                                 Option<LeaderProposalHandler> proposalHandler,
                                                 List<NodeId> expectedCluster,
                                                 MessageRouter router,
                                                 TimeSpan proposalRetryDelay,
                                                 TimeSpan baseElectionDelay,
                                                 TimeSpan perRankDelay,
                                                 Supplier<Long> rabiaTermSupplier,
                                                 Supplier<Boolean> consensusReadySupplier) {
        return leaderElectionFsm(self,
                                 proposalHandler,
                                 expectedCluster,
                                 router,
                                 proposalRetryDelay,
                                 baseElectionDelay,
                                 perRankDelay,
                                 FsmObserver.noop(),
                                 rabiaTermSupplier,
                                 consensusReadySupplier);
    }

    /// Observer-free twin of the overload taking rabia-term, consensus-readiness and KV-leader suppliers (#3846 S7): the same election with no
    /// Fsm observer, so a caller outside the package never names `FsmObserver`. The observer forms are package-private.
    public static LeaderWiring leaderElectionFsm(NodeId self,
                                                 Option<LeaderProposalHandler> proposalHandler,
                                                 List<NodeId> expectedCluster,
                                                 MessageRouter router,
                                                 TimeSpan proposalRetryDelay,
                                                 TimeSpan baseElectionDelay,
                                                 TimeSpan perRankDelay,
                                                 Supplier<Long> rabiaTermSupplier,
                                                 Supplier<Boolean> consensusReadySupplier,
                                                 Supplier<Option<LeaderCommitted>> currentLeaderFromKvSupplier) {
        return leaderElectionFsm(self,
                                 proposalHandler,
                                 expectedCluster,
                                 router,
                                 proposalRetryDelay,
                                 baseElectionDelay,
                                 perRankDelay,
                                 FsmObserver.noop(),
                                 rabiaTermSupplier,
                                 consensusReadySupplier,
                                 currentLeaderFromKvSupplier);
    }

    /// Observer-free twin of the overload taking all injectable suppliers and the leader-ping freshness predicate (#3846 S7): the same election with no
    /// Fsm observer, so a caller outside the package never names `FsmObserver`. The observer forms are package-private.
    public static LeaderWiring leaderElectionFsm(NodeId self,
                                                 Option<LeaderProposalHandler> proposalHandler,
                                                 List<NodeId> expectedCluster,
                                                 MessageRouter router,
                                                 TimeSpan proposalRetryDelay,
                                                 TimeSpan baseElectionDelay,
                                                 TimeSpan perRankDelay,
                                                 Supplier<Long> rabiaTermSupplier,
                                                 Supplier<Boolean> consensusReadySupplier,
                                                 Supplier<Option<LeaderCommitted>> currentLeaderFromKvSupplier,
                                                 Predicate<NodeId> leaderPingFreshFn) {
        return leaderElectionFsm(self,
                                 proposalHandler,
                                 expectedCluster,
                                 router,
                                 proposalRetryDelay,
                                 baseElectionDelay,
                                 perRankDelay,
                                 FsmObserver.noop(),
                                 rabiaTermSupplier,
                                 consensusReadySupplier,
                                 currentLeaderFromKvSupplier,
                                 leaderPingFreshFn);
    }

    private static LeaderElectionContext context(NodeId self,
                                                 Option<LeaderProposalHandler> proposalHandler,
                                                 List<NodeId> expectedCluster,
                                                 MessageRouter router,
                                                 TimeSpan proposalRetryDelay,
                                                 TimeSpan baseElectionDelay,
                                                 TimeSpan perRankDelay,
                                                 FsmObserver<LeaderElectionState, ClusterFsmEvent> observer,
                                                 Supplier<Long> rabiaTermSupplier,
                                                 Supplier<Boolean> consensusReadySupplier,
                                                 Supplier<Option<LeaderCommitted>> currentLeaderFromKvSupplier,
                                                 Predicate<NodeId> leaderPingFreshFn) {
        var ctxHolder = new AtomicReference<LeaderElectionContext>();
        var timeout = LeaderElectionContext.proposalTimeoutFor(proposalRetryDelay);
        Function<Fsm<LeaderElectionState, ClusterFsmEvent>, LeaderElectionState> initialStateFactory = f -> buildContextAndInitialState(ctxHolder,
                                                                                                                                        f,
                                                                                                                                        self,
                                                                                                                                        proposalHandler,
                                                                                                                                        expectedCluster,
                                                                                                                                        router,
                                                                                                                                        proposalRetryDelay,
                                                                                                                                        baseElectionDelay,
                                                                                                                                        perRankDelay,
                                                                                                                                        timeout,
                                                                                                                                        rabiaTermSupplier,
                                                                                                                                        consensusReadySupplier,
                                                                                                                                        currentLeaderFromKvSupplier,
                                                                                                                                        leaderPingFreshFn);
        // Building the Fsm runs the initial-state factory, which creates the context into the holder.
        Fsm.fsm("leader-election", self.id(), initialStateFactory, observer);

        return ctxHolder.get();
    }

    private static LeaderElectionState buildContextAndInitialState(AtomicReference<LeaderElectionContext> ctxHolder,
                                                                   Fsm<LeaderElectionState, ClusterFsmEvent> fsm,
                                                                   NodeId self,
                                                                   Option<LeaderProposalHandler> proposalHandler,
                                                                   List<NodeId> expectedCluster,
                                                                   MessageRouter router,
                                                                   TimeSpan proposalRetryDelay,
                                                                   TimeSpan baseElectionDelay,
                                                                   TimeSpan perRankDelay,
                                                                   TimeSpan proposalTimeout,
                                                                   Supplier<Long> rabiaTermSupplier,
                                                                   Supplier<Boolean> consensusReadySupplier,
                                                                   Supplier<Option<LeaderCommitted>> currentLeaderFromKvSupplier,
                                                                   Predicate<NodeId> leaderPingFreshFn) {
        var ctx = new LeaderElectionContext(fsm,
                                            self,
                                            proposalHandler,
                                            expectedCluster,
                                            router,
                                            proposalRetryDelay,
                                            baseElectionDelay,
                                            perRankDelay,
                                            proposalTimeout,
                                            LeaderElectionDefaults.DEFAULT_STUCK_ELECTION_THRESHOLD,
                                            LeaderElectionDefaults.DEFAULT_JITTER_SOURCE,
                                            rabiaTermSupplier,
                                            consensusReadySupplier,
                                            currentLeaderFromKvSupplier,
                                            LeaderElectionDefaults.DEFAULT_KV_SYNC_GRACE_DELAY,
                                            LeaderElectionDefaults.DEFAULT_PEER_OBSERVATION_INTERVAL,
                                            LeaderElectionDefaults.DEFAULT_LEADER_LEASE_CHECK_INTERVAL,
                                            leaderPingFreshFn);

        ctxHolder.set(ctx);

        return ctx.dormant();
    }
}
