// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

import org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier.NodeSide;
import org.pragmatica.lang.Unit;

import static org.pragmatica.lang.Unit.unit;


/// The one mutable [NodeSide] of a core node (lane L7a, OneNodeSidePerNode): every node-side step, the record apply here
/// and the quorum monitor's heartbeat and tick ([QuorumServingMonitor] over this holder), updates this one copy
/// atomically, so a step never reads a side another step has already replaced. It is the only class that holds an
/// `AtomicReference<NodeSide>` (pinned by `NodeSideHolderTripwireTest`).
///
/// UNARMED: the core's deployment wiring constructs one and feeds it this node's committed `NodeRecordKey` puts, and
/// nothing in production reads its side yet (the NodeReady sender and the quorum monitor read it from L7c/L7h).
public final class NodeSideHolder {
    private final AtomicReference<NodeSide> side;

    private NodeSideHolder(NodeSide side) {
        this.side = new AtomicReference<>(side);
    }

    /// The holder of `side`, the node's state before its first applied message.
    public static NodeSideHolder nodeSideHolder(NodeSide side) {
        return new NodeSideHolder(side);
    }

    /// This node's committed record was delivered: `NodeApplyRecord` ([NodeRecordApplier#applyRecord]). Latest-only, so
    /// a stale record delivered after a newer one leaves the side unchanged. A snapshot install replays the committed
    /// record as the same delivery, so the first delivery after an install applies like any other.
    public Unit onRecord(Effect.RecordUpdate update) {
        return step(node -> NodeRecordApplier.applyRecord(node, update));
    }

    /// The node side now (tests and diagnostics).
    public NodeSide nodeSide() {
        return side.get();
    }

    /// One node-side step, applied atomically to the one copy.
    Unit step(UnaryOperator<NodeSide> step) {
        side.updateAndGet(step);

        return unit();
    }
}
