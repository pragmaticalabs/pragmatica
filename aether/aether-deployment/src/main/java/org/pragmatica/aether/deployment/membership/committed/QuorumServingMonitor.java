// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

import org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier.NodeSide;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingRule.DeliveredHeartbeat;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingRule.QuorumTimeout;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingRule.RequestClass;
import org.pragmatica.aether.slice.kvstore.AetherValue.QuorumHeartbeatValue;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Unit;


/// The node side of the quorum monitor (lane L9): it holds this node's [NodeSide] and drives the pure
/// [QuorumServingRule] with what the node applies and with its timer. The core's deployment wiring constructs it over the
/// node's one [NodeSideHolder] and feeds it the committed heartbeat and the node's quorum tick (lane L7h). It drives a
/// reversible serving gate, never a halt: the node reads [#gateOpen] and is told each edge of it ([#onGateEdge]).
///
/// - **Armed** ([#armed]) is a one-way latch: set the first time a step leaves this node serving. An unarmed monitor keeps the
///   gate open, so a core that never had a committed serving record is not refused for ever; such a core keeps the node's
///   quorum-loss drain instead. The latch mirrors `QuorumLossDetector`'s arm-after-first-quorum.
/// - **Gate open** ([#gateOpen]) is `not armed OR serves(ORDINARY)`, read live from the held side.
/// - **Edges** are found after each heartbeat or tick step, under this monitor's lock, so two steps never report one edge
///   twice or out of order. A record apply that clears serving between steps is reported by the next step (at most one
///   quorum tick later); [#gateOpen] reads it at once.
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
/// Steps are pure functions of the held side, applied atomically to the node's one copy in its [NodeSideHolder]
/// (OneNodeSidePerNode): the record apply that reaches the same holder is seen by the next heartbeat and tick, so a
/// node whose record turns DEPARTED stops serving.
public final class QuorumServingMonitor {
    private final NodeSideHolder side;
    private final OwnRecordRead ownRecord;
    private final Executor submitter;
    private final List<Consumer<Boolean>> gateEdgeListeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<Option<Cause>>> reopenBlockedListeners = new CopyOnWriteArrayList<>();
    /// Written under this monitor's lock, read by any thread.
    private volatile boolean armed;
    /// The gate state the last step reported; guarded by this monitor's lock.
    private boolean reportedOpen = true;

    private QuorumServingMonitor(NodeSideHolder side, OwnRecordRead ownRecord, Executor submitter) {
        this.side = side;
        this.ownRecord = ownRecord;
        this.submitter = submitter;
    }

    /// The monitor over the node's one [NodeSideHolder], shared with the record apply. `ownRecord` is the ordered read a closed
    /// gate waits for before it reopens; each one is submitted on a virtual thread of its own.
    public static QuorumServingMonitor quorumServingMonitor(NodeSideHolder side, OwnRecordRead ownRecord) {
        return quorumServingMonitor(side,
                                    ownRecord,
                                    read -> Thread.ofVirtual()
                                                  .name("own-record-read")
                                                  .start(read));
    }

    /// The monitor whose reads are submitted by `submitter`, which is called under this monitor's lock.
    public static QuorumServingMonitor quorumServingMonitor(NodeSideHolder side,
                                                            OwnRecordRead ownRecord,
                                                            Executor submitter) {
        return new QuorumServingMonitor(side, ownRecord, submitter);
    }

    /// A committed quorum heartbeat was delivered to this node: applied from a commit or replayed from a snapshot.
    public synchronized Unit onDelivered(QuorumHeartbeatValue value) {
        var heartbeat = deliveredHeartbeat(value);

        side.step(node -> QuorumServingRule.onHeartbeat(node, heartbeat));

        return observeGate();
    }

    /// The node's quorum timer fired once.
    public synchronized Unit onTick(QuorumTimeout timeout) {
        side.step(node -> QuorumServingRule.tick(node, timeout));

        return observeGate();
    }

    /// Whether this monitor has seen this node serving at least once: the one-way latch.
    public boolean armed() {
        return armed;
    }

    /// Whether the serving gate is open now: not armed, or serving ordinary requests.
    public boolean gateOpen() {
        return ! armed || serves(RequestClass.ORDINARY);
    }

    /// `listener` receives `false` on each open -> closed edge of the gate and `true` on each closed -> open edge. It runs on
    /// the stepping thread (the quorum tick or the heartbeat apply) under this monitor's lock, so it must not block.
    public Unit onGateEdge(Consumer<Boolean> listener) {
        gateEdgeListeners.add(listener);

        return Unit.unit();
    }

    /// `listener` receives `some(reason)` once when the gate stays closed although majority heartbeats arrive, because the read of
    /// this node's own record gives no answer that lets it reopen, and `none()` once when that ends: the gate opened, or the
    /// record says this node departed. It runs under this monitor's lock, so it must not block.
    public Unit onReopenBlocked(Consumer<Option<Cause>> listener) {
        reopenBlockedListeners.add(listener);

        return Unit.unit();
    }

    /// Whether this node serves a request of `requestClass` now.
    public boolean serves(RequestClass requestClass) {
        return QuorumServingRule.serves(side.nodeSide(), requestClass);
    }

    /// The node side now (tests and diagnostics).
    public NodeSide nodeSide() {
        return side.nodeSide();
    }

    private Unit observeGate() {
        armed = armed || serves(RequestClass.ORDINARY);
        var open = gateOpen();

        if (open != reportedOpen) {
            reportedOpen = open;
            gateEdgeListeners.forEach(listener -> listener.accept(open));
        }

        return Unit.unit();
    }

    private static DeliveredHeartbeat deliveredHeartbeat(QuorumHeartbeatValue value) {
        return DeliveredHeartbeat.deliveredHeartbeat(value.slot(), value.voters(), value.ballots());
    }
}
