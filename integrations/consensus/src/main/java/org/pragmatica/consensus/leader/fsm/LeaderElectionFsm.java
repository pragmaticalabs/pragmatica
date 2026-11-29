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
/// context in an `AtomicReference` holder for the caller, and returns the `Dormant` initial state.
///
/// No dispatcher thread: `Fsm.dispatch` runs on the thread draining the node's serial executor (#3587,
/// [`LeaderElectionContext.Inbound#serially`]), which every leader-election event of the node enters; a direct `Fsm.dispatch`
/// (tests only) runs on the caller's thread.
public final class LeaderElectionFsm {
    /// The built context and its one claimed Inbound. Returned together so the factory caller (the
    /// `LeaderManager` builder) can wire both into the `LeaderManager`. The Fsm is not part of it (#3846).
    public record FsmWithContext(LeaderElectionContext context, LeaderElectionContext.Inbound inbound) {}

    /// The Fsm, its context and its one claimed Inbound: what [#machine] builds. Package-private (#3846).
    record Machine(Fsm<LeaderElectionState, ClusterFsmEvent> fsm,
                   LeaderElectionContext context,
                   LeaderElectionContext.Inbound inbound) {}

    /// The Fsm and its context before any Inbound is claimed: [#machine] and [#wiring] each claim the one receiver they
    /// hand out. Package-private (#3846).
    record Unclaimed(Fsm<LeaderElectionState, ClusterFsmEvent> fsm, LeaderElectionContext context) {}

    private LeaderElectionFsm() {}

    public static FsmWithContext leaderElectionFsm(NodeId self,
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

    public static FsmWithContext leaderElectionFsm(NodeId self,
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

    public static FsmWithContext leaderElectionFsm(NodeId self,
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
    public static FsmWithContext leaderElectionFsm(NodeId self,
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
    public static FsmWithContext leaderElectionFsm(NodeId self,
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
    public static FsmWithContext leaderElectionFsm(NodeId self,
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
        return withoutFsm(machine(self,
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
                                  leaderPingFreshFn));
    }

    /// Observer-free twin of the overload taking rabia-term supplier (#3846 S7): the same election with no
    /// Fsm observer, so a caller outside the package never names `FsmObserver`. The observer forms go package-private
    /// at L4b.
    public static FsmWithContext leaderElectionFsm(NodeId self,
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
    /// Fsm observer, so a caller outside the package never names `FsmObserver`. The observer forms go package-private
    /// at L4b.
    public static FsmWithContext leaderElectionFsm(NodeId self,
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
    /// Fsm observer, so a caller outside the package never names `FsmObserver`. The observer forms go package-private
    /// at L4b.
    public static FsmWithContext leaderElectionFsm(NodeId self,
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
    /// Fsm observer, so a caller outside the package never names `FsmObserver`. The observer forms go package-private
    /// at L4b.
    public static FsmWithContext leaderElectionFsm(NodeId self,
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

    private static FsmWithContext withoutFsm(Machine machine) {
        return new FsmWithContext(machine.context(), machine.inbound());
    }

    /// The built Fsm with its context and its one claimed Inbound. Package-private: the Fsm leaves the builder's hands
    /// only to a test of this package that builds a machine of its own (#3846).
    static Machine machine(NodeId self,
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
        var built = unclaimed(self,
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

        return new Machine(built.fsm(),
                           built.context(),
                           built.context().claimInbound());
    }

    /// The built election as the new surface (#3846 S4): its [LeaderWiring], whose `start()` hands out the read-only
    /// [LeaderView] and the one granted [LeaderInbound]. It claims the [LeaderInbound], so a [#machine] built from the
    /// same context could not be granted (the claim flag is one). Package-private until the factories return it (L4b).
    static LeaderWiring wiring(NodeId self,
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
        var built = unclaimed(self,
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

        return LeaderWiring.leaderWiring(built.context(),
                                         LeaderInbound.leaderInbound(built.context()));
    }

    private static Unclaimed unclaimed(NodeId self,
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
        var fsm = Fsm.fsm("leader-election", self.id(), initialStateFactory, observer);

        return new Unclaimed(fsm, ctxHolder.get());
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
