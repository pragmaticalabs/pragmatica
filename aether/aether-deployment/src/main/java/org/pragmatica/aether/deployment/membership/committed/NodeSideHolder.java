// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.concurrent.atomic.AtomicBoolean;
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
/// The core's deployment wiring constructs one and feeds it this node's committed `NodeRecordKey` puts. Its one production
/// reader is the NodeReady sender (lane L7c); the quorum monitor reads it from L7h. It also reports, once, that this node's
/// own applied record left the cluster ([#onRecord]).
public final class NodeSideHolder {
    private final AtomicReference<NodeSide> side;
    private final Runnable onDeparted;
    private final AtomicBoolean departedReported = new AtomicBoolean();

    private NodeSideHolder(NodeSide side, Runnable onDeparted) {
        this.side = new AtomicReference<>(side);
        this.onDeparted = onDeparted;
    }

    /// The holder of `side`, the node's state before its first applied message, with nobody told of a departure.
    public static NodeSideHolder nodeSideHolder(NodeSide side) {
        return nodeSideHolder(side,
                              () -> {});
    }

    /// The holder of `side`, the node's state before its first applied message; `onDeparted` runs when this node's applied
    /// record first says the node has departed ([#onRecord]).
    public static NodeSideHolder nodeSideHolder(NodeSide side, Runnable onDeparted) {
        return new NodeSideHolder(side, onDeparted);
    }

    /// This node's committed record was delivered: `NodeApplyRecord` ([NodeRecordApplier#applyRecord]). Latest-only, so
    /// a stale record delivered after a newer one leaves the side unchanged. A snapshot install replays the committed
    /// record as the same delivery, so the first delivery after an install applies like any other.
    ///
    /// The first apply that leaves the applied phase `DEPARTED`, `TERMINATED` or `FREED` runs `onDeparted` on its own thread, at
    /// most once per holder: the delivering thread is the store's, and an `onDeparted` that stops the node closes that store.
    public Unit onRecord(Effect.RecordUpdate update) {
        step(node -> NodeRecordApplier.applyRecord(node, update));

        return reportDeparted();
    }

    /// The node side now (tests and diagnostics).
    public NodeSide nodeSide() {
        return side.get();
    }

    private Unit reportDeparted() {
        if (departed() && departedReported.compareAndSet(false, true)) {
            Thread.ofVirtual().name("own-record-departed").start(onDeparted);
        }

        return unit();
    }

    /// Whether this node's applied record says it left the cluster.
    boolean departed() {
        return side.get()
                   .applied()
                   .phase()
                   .filter(NodeRecordApplier::isDeparted)
                   .isPresent();
    }

    /// One node-side step, applied atomically to the one copy.
    Unit step(UnaryOperator<NodeSide> step) {
        side.updateAndGet(step);

        return unit();
    }
}
