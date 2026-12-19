// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier.NodeSide;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingRule.DeliveredHeartbeat;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingRule.QuorumTimeout;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingRule.RequestClass;
import org.pragmatica.aether.slice.kvstore.AetherValue.QuorumHeartbeatValue;
import org.pragmatica.lang.Unit;

import static org.pragmatica.lang.Unit.unit;


/// The node side of the quorum monitor (lane L9), UNARMED: it holds this node's [NodeSide] and drives the pure
/// [QuorumServingRule] with what the node applies and with its timer. Nothing in the production node assembly constructs
/// it, and it reaches no serving halt: `QuorumLossDetector` stays the only production halt authority until lane L7 makes
/// the switch (C-L9-1).
///
/// - A delivered [QuorumHeartbeatValue] ([#onDelivered]) is the model's delivered `Heartbeat`: its slot, its committed
///   voters and the ballots it CARRIES. Ballots are read from the value, never from its voters, so a heartbeat counts as a
///   majority only when the value says a voter majority decided it (NoServingWithoutQuorum).
/// - One entry covers both ways a committed heartbeat reaches the node: an applied commit and a snapshot install, which
///   the KV store replays as the same value notification. A replayed or reinstalled value whose slot is at or below the
///   last observed slot changes nothing ([QuorumServingRule#onHeartbeat]), so only a heartbeat that advances the slot
///   counts as progress (C-L9-2).
/// - A timer tick ([#onTick]) is `NodeQuorumTick`: `QuorumTimeout` ticks without a majority heartbeat halt the node
///   (MinorityEventuallyHalts); a later majority heartbeat with a higher slot lets it serve again.
///
/// Steps are pure functions of the held side, applied atomically.
public final class QuorumServingMonitor {
    private final AtomicReference<NodeSide> side;

    private QuorumServingMonitor(NodeSide side) {
        this.side = new AtomicReference<>(side);
    }

    /// The monitor for `side`, the node's record-applied state and its quorum-monitor variables.
    public static QuorumServingMonitor quorumServingMonitor(NodeSide side) {
        return new QuorumServingMonitor(side);
    }

    /// A committed quorum heartbeat was delivered to this node: applied from a commit or replayed from a snapshot.
    public Unit onDelivered(QuorumHeartbeatValue value) {
        var heartbeat = deliveredHeartbeat(value);

        side.updateAndGet(node -> QuorumServingRule.onHeartbeat(node, heartbeat));

        return unit();
    }

    /// The node's quorum timer fired once.
    public Unit onTick(QuorumTimeout timeout) {
        side.updateAndGet(node -> QuorumServingRule.tick(node, timeout));

        return unit();
    }

    /// Whether this node serves a request of `requestClass` now.
    public boolean serves(RequestClass requestClass) {
        return QuorumServingRule.serves(side.get(), requestClass);
    }

    /// The node side now (tests and diagnostics).
    public NodeSide nodeSide() {
        return side.get();
    }

    private static DeliveredHeartbeat deliveredHeartbeat(QuorumHeartbeatValue value) {
        return DeliveredHeartbeat.deliveredHeartbeat(value.slot(), value.voters(), value.ballots());
    }
}
