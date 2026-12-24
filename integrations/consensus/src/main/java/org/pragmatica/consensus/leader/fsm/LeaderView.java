/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import java.util.List;
import java.util.function.Supplier;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;


/// #3846 S2: the read-only view of the leader election that code outside the package holds. A `public final` class
/// holding the context in a PRIVATE field, not an interface the context implements: as an interface it would be a type
/// foreign code can test a value against (W2, memo r6.4 §D). It offers reads only; every write enters through
/// [LeaderInbound] or [LeaderWiring].
public final class LeaderView {
    /// The phase the election is in: one constant per state of [LeaderElectionState], so a reader never names the state
    /// types.
    public enum LeaderPhase {
        DORMANT,
        QUORUM_WAITING,
        AWAITING_KV_SYNC,
        ELECTING,
        LED,
        RE_ELECTING,
        QUORUM_LOST,
        STOPPED,
        PASSIVE;
        static LeaderPhase leaderPhase(LeaderElectionState state) {
            return switch (state) {
                case LeaderElectionState.Dormant _ -> DORMANT;
                case LeaderElectionState.QuorumWaiting _ -> QUORUM_WAITING;
                case LeaderElectionState.AwaitingKvSync _ -> AWAITING_KV_SYNC;
                case LeaderElectionState.Electing _ -> ELECTING;
                case LeaderElectionState.Led _ -> LED;
                case LeaderElectionState.ReElecting _ -> RE_ELECTING;
                case LeaderElectionState.QuorumLost _ -> QUORUM_LOST;
                case LeaderElectionState.Stopped _ -> STOPPED;
                case LeaderElectionState.Passive _ -> PASSIVE;
            };
        }
    }

    private final LeaderElectionContext ctx;

    private LeaderView(LeaderElectionContext ctx) {
        this.ctx = ctx;
    }

    static LeaderView leaderView(LeaderElectionContext ctx) {
        return new LeaderView(ctx);
    }

    /// The phase the election is in now.
    public LeaderPhase phase() {
        return LeaderPhase.leaderPhase(ctx.current());
    }

    /// The leader this node currently believes in, if any.
    public Option<NodeId> currentLeader() {
        return ctx.currentLeader();
    }

    /// Whether this node is the leader it believes in.
    public boolean isLeader() {
        return ctx.isLeader();
    }

    /// The count of changes of the stored leader (see [LeaderElectionContext#leadershipGeneration]): moves with [#isLeader], not after it.
    public long leadershipGeneration() {
        return ctx.leadershipGeneration();
    }

    /// Whether `node` may be elected: it is in the electorate.
    public boolean isEligible(NodeId node) {
        return ctx.isEligible(node);
    }

    /// The members of the stored view.
    public List<NodeId> currentTopology() {
        return ctx.currentTopology();
    }

    /// The candidate a local-election node elects, if it runs in local mode.
    public Option<NodeId> localLeaderCandidate() {
        return ctx.localLeaderCandidate();
    }

    /// This node.
    public NodeId self() {
        return ctx.self();
    }

    /// Whether the node is replaying the committed log.
    public boolean replaying() {
        return ctx.replaying();
    }

    /// The source of the leader epoch (the cluster-side leader-term counter).
    public Supplier<Long> rabiaTermSupplier() {
        return ctx.rabiaTermSupplier();
    }

    /// The view sequence the next leader proposal carries: one above the highest committed sequence this node has observed.
    /// Not a per-attempt counter, and it changes no state (the H4 fence).
    public long nextViewSequence() {
        return ctx.nextViewSequence();
    }
}
