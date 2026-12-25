// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.fsm;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.messaging.Message;


/// The non-core leave channel (#731), symmetric to [WorkerJoinDecision] (#728).
///
/// A worker's REMOVED edge never reaches `MembershipDecision` — [MembershipDeltaProjector]
/// keeps the core-delta invariant (workers never enter `announced`), so `processRemoved` used to
/// discard a departed worker's edge entirely after pruning its own `announcedWorkers` guard.
/// Nothing told the deployment FSM the worker was gone: its entry in the in-memory `workerNodes`
/// allocation-pool set, its `SliceNodeKey`/`NodeArtifactKey`/`NodeRoutesKey` KV footprint (under FSM2
/// the `SliceDesiredKey`/`SliceObservedKey` pair in place of `NodeArtifactKey`, spec 1.6.1), all
/// lingered forever, and the reconciler never saw a shortfall to fill.
///
/// Deliberately does not carry `role` — a leave has nothing to differentiate by, unlike a join.
/// `Message.Local`, not `Message.Wired`: projected independently per-node from that node's own
/// FSM edges, same as [WorkerJoinDecision].
///
/// `commanded` (#3374): the worker was declared Dead in a commanded drain it had acknowledged, so its slots are refilled at once. The
/// acknowledgement does not say that the drain ended: a worker cut off after it may still run until its own stop bound. Otherwise the
/// worker was not draining on command, and the leader holds its slots until that bound.
public record WorkerLeaveDecision(NodeId nodeId, HlcTimestamp stampedAt, boolean commanded) implements Message.Local {
    /// A worker declared Dead.
    public static WorkerLeaveDecision workerLeaveDecision(NodeId nodeId, HlcTimestamp stampedAt) {
        return workerLeaveDecision(nodeId, stampedAt, false);
    }

    public static WorkerLeaveDecision workerLeaveDecision(NodeId nodeId, HlcTimestamp stampedAt, boolean commanded) {
        return new WorkerLeaveDecision(nodeId, stampedAt, commanded);
    }
}
