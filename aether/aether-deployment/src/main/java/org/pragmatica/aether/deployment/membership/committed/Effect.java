// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.Set;

import org.pragmatica.consensus.NodeId;


/// What a membership step asks of the outside world: the model's writes to `msgs` and to the leader-side KV variables
/// `nodeLease` and `kvOwned`. Effects are data; the slice that runs the step (lane L5a) commits the effects of one step
/// in one `LeaderTransaction`, so they are applied together or not at all.
public sealed interface Effect {
    /// `PutRecordUpdate(msgs, n, r)`: commit `NodeRecordKey(node)` = `record`. The KV watch delivers the latest record
    /// per node only (the model's compaction).
    record RecordUpdate(NodeId node, NodeRecord record) implements Effect {
        public static RecordUpdate recordUpdate(NodeId node, NodeRecord record) {
            return new RecordUpdate(node, record);
        }
    }

    /// `PutRingViewUpdate(msgs, r, rEp, wView, rView)`: the ring's committed write and read views at ring epoch `ringEpoch`.
    record RingViewUpdate(RingId ring, long ringEpoch, Set<NodeId> writeView, Set<NodeId> readView) implements Effect {
        public RingViewUpdate {
            writeView = Set.copyOf(writeView);
            readView = Set.copyOf(readView);
        }

        public static RingViewUpdate ringViewUpdate(RingId ring,
                                                    long ringEpoch,
                                                    Set<NodeId> writeView,
                                                    Set<NodeId> readView) {
            return new RingViewUpdate(ring, ringEpoch, writeView, readView);
        }
    }

    /// `nodeLease' = [nodeLease EXCEPT ![n] = FALSE]`: `Remove(NodeLeaseKey(node))`, atomic with the record commit.
    record RemoveNodeLease(NodeId node) implements Effect {
        public static RemoveNodeLease removeNodeLease(NodeId node) {
            return new RemoveNodeLease(node);
        }
    }

    /// `kvOwned' = [kvOwned EXCEPT ![n] = FALSE]`: clear the KV effects `node` owns, atomic with the record commit.
    record ClearOwnedEffects(NodeId node) implements Effect {
        public static ClearOwnedEffects clearOwnedEffects(NodeId node) {
            return new ClearOwnedEffects(node);
        }
    }

    /// `PutHeartbeat(msgs, slot, voters, voters, FALSE)`: a heartbeat for `slot` whose ballots are all of `voters`
    /// (a commit the voter majority decided; A-3 makes it a `QuorumHeartbeatKey` commit).
    record Heartbeat(long slot, Set<NodeId> voters) implements Effect {
        public Heartbeat {
            voters = Set.copyOf(voters);
        }

        public static Heartbeat heartbeat(long slot, Set<NodeId> voters) {
            return new Heartbeat(slot, voters);
        }
    }

    /// `PutDrainCommand(msgs, n, rVal, rEp)`: command `node` (the life `boot`) to push its drain, at record epoch `ep`,
    /// drain sequence `drainSeq` and ring epoch `ringEpoch`.
    record DrainCommand(NodeId node, long boot, long ep, long drainSeq, long ringEpoch) implements Effect {
        public static DrainCommand drainCommand(NodeId node, long boot, long ep, long drainSeq, long ringEpoch) {
            return new DrainCommand(node, boot, ep, drainSeq, ringEpoch);
        }
    }

    /// The `FenceRequest` message `[ring |-> r, node |-> n, boot |-> b, drainSeq |-> s]`: start the push-lease window of
    /// the deposed head `node`; its end arrives as [Input.LeaseWindowElapsed].
    record FenceRequest(RingId ring, NodeId node, long boot, long drainSeq) implements Effect {
        public static FenceRequest fenceRequest(RingId ring, NodeId node, long boot, long drainSeq) {
            return new FenceRequest(ring, node, boot, drainSeq);
        }
    }
}
