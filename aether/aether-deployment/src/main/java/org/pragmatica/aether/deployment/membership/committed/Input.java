// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.Map;
import java.util.Set;

import org.pragmatica.consensus.NodeId;


/// What the leader's membership step reacts to: the model message a leader action consumes, the timer that fires it, or
/// the leader activation that runs it. One record per leader action coded in [NodeLifecycle].
public sealed interface Input {
    /// `LeaderAdmitStatic(n)`: a static seed offers its boot token (`AdmitBootOffer`, §7.2.1 row `∅ -> ADMITTED`). The
    /// model draws the token from `nextBoot[n]`; the code takes the one the process offers, fresh for the NodeId because
    /// a NodeId with any record is refused (A-2).
    record AdmitStatic(NodeId node, long boot, RingId ring) implements Input {
        public static AdmitStatic admitStatic(NodeId node, long boot, RingId ring) {
            return new AdmitStatic(node, boot, ring);
        }
    }

    /// The `NodeReady` message `[from |-> n, boot |-> procBoot[n], ep |-> procAppliedEp[n]]`.
    record NodeReady(NodeId from, long boot, long ep) implements Input {
        public static NodeReady nodeReady(NodeId from, long boot, long ep) {
            return new NodeReady(from, boot, ep);
        }
    }

    /// `LeaderAdmittedJoinTimeout(n)`: `join_timeout` elapsed with no valid `NodeReady`.
    record JoinTimeout(NodeId node) implements Input {
        public static JoinTimeout joinTimeout(NodeId node) {
            return new JoinTimeout(node);
        }
    }

    /// `LeaderCommitUnplannedDepart(n)`: `ConfirmedFailure(n)` or `OperatorForceEvict(n)` of an ACTIVE node.
    record UnplannedDepart(NodeId node) implements Input {
        public static UnplannedDepart unplannedDepart(NodeId node) {
            return new UnplannedDepart(node);
        }
    }

    /// The `PeerDeadNotice` message `[node |-> n, boot |-> procBoot[n]]`.
    record PeerDead(NodeId node, long boot) implements Input {
        public static PeerDead peerDead(NodeId node, long boot) {
            return new PeerDead(node, boot);
        }
    }

    /// `LeaderFailover(newL)`: leadership moves to `newLeader`.
    record Failover(NodeId newLeader) implements Input {
        public static Failover failover(NodeId newLeader) {
            return new Failover(newLeader);
        }
    }

    /// `LeaderBroadcastHeartbeat`: the heartbeat timer fired.
    record HeartbeatTick() implements Input {
        public static HeartbeatTick heartbeatTick() {
            return new HeartbeatTick();
        }
    }

    /// `LeaderRequestDrain(n)`: a COMMANDED or MOVEMENT drain of an ACTIVE node is requested (membership.md row
    /// `RequestDrain`, cause other than REPLACE).
    record RequestDrain(NodeId node) implements Input {
        public static RequestDrain requestDrain(NodeId node) {
            return new RequestDrain(node);
        }
    }

    /// `LeaderStartReplacementDrain(n)`: the REPLACE drain of an ACTIVE node whose replacement is recorded in
    /// `replacedBy`.
    record StartReplacementDrain(NodeId node) implements Input {
        public static StartReplacementDrain startReplacementDrain(NodeId node) {
            return new StartReplacementDrain(node);
        }
    }

    /// `LeaderCancelQueuedDrain(n)`: cancel a queued drain (membership.md row `CancelDrain`).
    record CancelQueuedDrain(NodeId node) implements Input {
        public static CancelQueuedDrain cancelQueuedDrain(NodeId node) {
            return new CancelQueuedDrain(node);
        }
    }

    /// The `DrainReport` message `[from |-> n, boot |-> procBoot[n], ep |-> procAppliedEp[n], drainSeq |->
    /// procDrainSeq[n], outcome |-> o]`.
    record DrainReport(NodeId from, long boot, long ep, long drainSeq, DrainOutcome outcome) implements Input {
        public static DrainReport drainReport(NodeId from, long boot, long ep, long drainSeq, DrainOutcome outcome) {
            return new DrainReport(from, boot, ep, drainSeq, outcome);
        }
    }

    /// `LeaderDrainHeadTimeout(n)`: the ring head's `drain_timeout` elapsed, or its failure was confirmed.
    record DrainHeadTimeout(NodeId node) implements Input {
        public static DrainHeadTimeout drainHeadTimeout(NodeId node) {
            return new DrainHeadTimeout(node);
        }
    }

    /// The `LeaseWindowElapsed` message `[ring |-> r, node |-> n, boot |-> b, drainSeq |-> s]`: the push-lease window
    /// of the fenced, deposed head has expired.
    record LeaseWindowElapsed(RingId ring, NodeId node, long boot, long drainSeq) implements Input {
        public static LeaseWindowElapsed leaseWindowElapsed(RingId ring, NodeId node, long boot, long drainSeq) {
            return new LeaseWindowElapsed(ring, node, boot, drainSeq);
        }
    }

    /// `LeaderQueuedDrainFail(n)`: `ConfirmedFailure(n)` of a queued (non-head) DRAINING node.
    record QueuedDrainFail(NodeId node) implements Input {
        public static QueuedDrainFail queuedDrainFail(NodeId node) {
            return new QueuedDrainFail(node);
        }
    }

    /// The `ReplicaReadyReport` message `[from |-> n, boot |-> procBoot[n]]`: a replacement holds its copies.
    record ReplicaReadyReport(NodeId from, long boot) implements Input {
        public static ReplicaReadyReport replicaReadyReport(NodeId from, long boot) {
            return new ReplicaReadyReport(from, boot);
        }
    }

    /// `LeaderElectReplacement(newL)`: the leader is no longer a committed voter and `newLeader` takes over.
    record ElectReplacement(NodeId newLeader) implements Input {
        public static ElectReplacement electReplacement(NodeId newLeader) {
            return new ElectReplacement(newLeader);
        }
    }

    /// `LeaderGenesisAttempt(agreeSet)` in `GenesisMode = "full"` (C-W1-GENESIS, #4268): the leader's attempt to commit the
    /// first voter records. `roster` is the `agreeSet`, the Rabia epoch-0 voter roster read from the consensus layer's
    /// installed configuration, and `rabiaEpoch` that configuration's epoch; membership never computes a roster of its own.
    /// `bootTokens` holds the live boot token the attempting node `self` knows for each node, absent while unknown. The
    /// model's `NodeVoteGenesis` is Rabia's own epoch-0 install: no message, no KV write, so it has no input here.
    record GenesisAttempt(NodeId self,
                          long rabiaEpoch,
                          Set<NodeId> roster,
                          Map<NodeId, Long> bootTokens,
                          RingId ring) implements Input {
        public GenesisAttempt {
            roster = Set.copyOf(roster);
            bootTokens = Map.copyOf(bootTokens);
        }

        public static GenesisAttempt genesisAttempt(NodeId self,
                                                    long rabiaEpoch,
                                                    Set<NodeId> roster,
                                                    Map<NodeId, Long> bootTokens,
                                                    RingId ring) {
            return new GenesisAttempt(self, rabiaEpoch, roster, bootTokens, ring);
        }
    }
}
