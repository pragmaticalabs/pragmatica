// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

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
}
