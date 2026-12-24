/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import java.util.function.Supplier;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.topology.TransportView;
import org.pragmatica.lang.Option;


/// Leader-election domain events layered on top of [`ClusterFsmEvent`]. The FSM's event type is
/// `ClusterFsmEvent` (not a separate sealed interface), so domain events implement that marker
/// directly and flow through the same `Fsm.dispatch` path as cluster-lifecycle events.
public final class LeaderElectionEvents {
    private LeaderElectionEvents() {}

    /// A leader has been committed to the KV-store. Typically triggered by
    /// `KVStoreNotification.ValuePut<LeaderKey>` on every node. `viewSequence` is the committed
    /// leader-election sequence (H4 fence) — STRICTLY POSITIVE for a real consensus commit, and a
    /// non-positive sentinel ([`#NO_SEQUENCE`]) for the sequence-less synthesis paths (local-election
    /// mode, a re-adoption of the leader already held) that carry no sequence; a KV pull carries the
    /// record's own (#3588 F1). The `Led` swap fence treats a sentinel sequence as "always adoptable"
    /// so those paths keep their prior unfenced behaviour.
    public record LeaderCommitted(NodeId leader, long viewSequence) implements ClusterFsmEvent {
        /// Sentinel sequence for commits synthesized without a real consensus viewSequence
        /// (local-election mode, a re-adoption of the leader already held). Bypasses the `Led` swap
        /// fence.
        public static final long NO_SEQUENCE = 0L;

        /// Sequence-less convenience constructor — synthesizes a commit carrying [`#NO_SEQUENCE`].
        /// Used by local-election mode and the re-adoption of a held leader, neither of which
        /// carries a real committed sequence.
        public LeaderCommitted(NodeId leader) {
            this(leader, NO_SEQUENCE);
        }

        /// The committed record as the KV-Store holds it: the leader and its own `viewSequence`.
        public static LeaderCommitted leaderCommitted(NodeId leader, long viewSequence) {
            return new LeaderCommitted(leader, viewSequence);
        }
    }

    /// Verified current core directory on an immutable passive worker. It grants routing only.
    public record PassiveDirectory(java.util.List<NodeId> members) implements ClusterFsmEvent {
        public PassiveDirectory {
            members = java.util.List.copyOf(members);
        }
    }

    /// A verified electorate includes this former observer again. Consensus readiness remains
    /// a separate gate; installing membership alone never authorizes an election.
    public record VoterReadmitted() implements ClusterFsmEvent {}

    /// Consensus sync has completed and the node is ready to propose a leader. Sent by
    /// `AetherNode.startClusterAsync` after `clusterNode.start()` succeeds.
    public record ConsensusReady() implements ClusterFsmEvent {}

    /// Periodic tick driving leader-proposal submission while in an election state.
    record ElectionTick() implements ClusterFsmEvent {}

    /// The waiting poll of `QuorumWaiting` (A10, #3846): the step its periodic timer makes. The arm runs the poll's
    /// body (KV pull and consensus-readiness check) only while the entry that armed the timer is current.
    record PollDue() implements ClusterFsmEvent {}

    /// The peer-observation timer of `Electing` / `ReElecting` (A10, #3846): the step its periodic timer makes. The arm
    /// pulls the committed record the election admits only while the entry that armed the timer is current.
    record ObservationDue() implements ClusterFsmEvent {}

    /// The leader-acting lease check of a follower `Led` tenure (A10, #3846): the step its periodic timer makes. The arm
    /// runs the lease check only while the tenure that armed the timer is current.
    record LeaseCheckDue() implements ClusterFsmEvent {}

    /// The view re-assertion of the node's own lifetime (A11, #3846): the step its one-shot timer makes, bound to no
    /// entry (origin none: no state owns this source). It carries the supplier the removal that armed it read, never the
    /// view: the step reads the transport's CURRENT view when it runs, not the view at arm time.
    record ViewReassertDue(Supplier<Option<TransportView>> view) implements ClusterFsmEvent {}

    /// Outcome of a submitted proposal. `success=true` means the proposal Promise resolved
    /// (submitted to consensus, not yet necessarily committed); `success=false` means it failed
    /// or timed out.
    record ProposalSettled(NodeId candidate, boolean success, String detail) implements ClusterFsmEvent {}

    /// Fired by [`LeaderElectionState.AwaitingKvSync`] when its grace timer elapses without
    /// observing a committed leader via the KV-sync push notification path. Triggers the
    /// fall-through transition into `Electing` / `ReElecting` so a genuinely fresh cluster
    /// (no leader committed anywhere) can elect one.
    record KvSyncGraceTimeout() implements ClusterFsmEvent {}

    /// Fired by [`LeaderElectionState.Led`]'s lease timer when the believed leader's
    /// leader-stamped `ClusterSync` ping has been silent for
    /// [`LeaderElectionDefaults#LEADER_SILENCE_THRESHOLD_INTERVALS`] consecutive lease-check
    /// intervals. Drives `Led → ReElecting` (through the leader pre-vote when it is enabled, #1748: a
    /// follower whose own ping view is the only one that went silent keeps the leader), providing the recovery edge that was previously
    /// absent when a believed leader stays SWIM-alive but never re-commits its leadership (the
    /// crossed-pointer zero-leader wedge: every node in `Led(other)`, nobody believes self, so
    /// re-election never fires off `NodeGone`). `silentLeader` is the leader the lease tracked —
    /// carried so a stale `LeaderSilent` from a prior tenure (leader already swapped) is
    /// discarded rather than triggering a spurious re-election.
    record LeaderSilent(NodeId silentLeader) implements ClusterFsmEvent {}

    /// Fired by [`LeaderPreVote`] when a majority of the electorate (the asker included) affirmatively doubts
    /// the leader a follower lost its own view of (#1748). Only then does [`LeaderElectionState.Led`] go to
    /// `ReElecting`. Carries the leader the round was about, so a verdict that outlives its tenure (leader
    /// swapped, follower left `Led`) is discarded rather than deposing the new leader.
    record LeaderDoubtConfirmed(NodeId leader) implements ClusterFsmEvent {}

    /// The round timer of the pre-vote (A13, #3846): the step the timer of a round makes. The arm refrains only while the
    /// `Led` entry that armed the timer is current (the Fsm start check) and the round it names is still the one asking.
    record PreVoteRoundDue(NodeId leader, long round) implements ClusterFsmEvent {}

    /// The retry timer of the pre-vote (A13, #3846): the step the back-off timer makes. The arm opens the next round only
    /// while the `Led` entry that armed the timer is current and the episode it names is still backing off.
    record PreVoteRetryDue(NodeId leader, long round) implements ClusterFsmEvent {}

    /// A view-free removal of one peer from the stored topology (#3044): the observer saw `node` fail but carries no
    /// sequenced view, so it removes exactly that node and never adds one. It is not fenced and never stale; the
    /// storage keeps the view when the node is absent, is this node itself, or is the last node left (see
    /// `LeaderElectionContext#removeFromView`). A removal of the held leader loses it whatever the storage kept
    /// (`LeaderElectionState#holdLeaderToView`). Placed here rather than in `ClusterFsmEvent` so the cluster-lifecycle
    /// vocabulary is unchanged.
    public record PeerRemovedFromView(NodeId node) implements ClusterFsmEvent {}

    /// Dispatched by the one #3092 I2 site (`LeaderElectionState#holdLeaderToView`) when the leader the current state
    /// holds is outside its membership (the applied voter roster in cluster mode, the stored view in local mode), or is the
    /// node a view-free removal named failed: `Led` loses it,
    /// `Passive` drops the observed leader, every other state holds none and ignores it. Carries the leader the site
    /// checked, so a check that outlives its tenure (leader swapped meanwhile) is discarded rather than deposing the
    /// new leader.
    record LeaderOutOfView(NodeId leader) implements ClusterFsmEvent {}
}
