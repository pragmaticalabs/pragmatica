// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import org.pragmatica.aether.deployment.membership.committed.NodePhase;
import org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier.AppliedRecord;
import org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier.NodeSide;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingMonitor;
import org.pragmatica.aether.invoke.InvocationAdmission;
import org.pragmatica.aether.node.stream.StreamConsumerManager;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Unit;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.utility.warning.OperatorWarnings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// The node's reversible serving gate (#4271): an armed FSM2 core whose committed quorum heartbeat stops arriving refuses new
/// slice invocations and stream delivery, and serves again after the next majority heartbeat, once a consensus read shows its own record
/// ACTIVE or DRAINING while the node is a voter. Losing the quorum neither drains nor exits it. A closed gate does not reopen
/// unless the node is a voter then: a core that is out of the voters after the heal stays closed and raises a warning until it is
/// voted in again, which nothing ensures, and nothing stops it (known gap, #4502).
///
/// Refused: slice invocations, through the node's one shared admission ([#admission], used by both `InvocationAdmission.gated`
/// sites), and stream delivery ([#fence]: no consumer attaches or reads while the gate is closed).
/// Not gated: management, DHT (including repair) and stream forwards; stream replica apply is never gated. Some slice code
/// runs outside the shared admission and is not gated either: durable-entity mutators (forwarded commands and timers),
/// config-change notify, and an operator's projection rebuild (management).
///
/// Each node has exactly one fence. Before [#bind] (a worker, or an FSM2 core before its wiring exists) the gate is
/// open and not armed, and the quorum-loss chain drains as before. A bound monitor arms on the first step that leaves the
/// node serving; from then on the chain does not drain and this gate is the fence. An FSM2 core that never served keeps the
/// drain. Refusal before the first majority heartbeat is a known gap: an unarmed core is never refused.
public final class ServingGate {
    private static final Logger log = LoggerFactory.getLogger(ServingGate.class);

    private final NodeId self;

    private final AtomicReference<Option<QuorumServingMonitor>> monitor = new AtomicReference<>(Option.none());

    private final List<Runnable> closingActions = new CopyOnWriteArrayList<>();
    private final List<Runnable> reopeningActions = new CopyOnWriteArrayList<>();
    private volatile OperatorWarningSink warnings = OperatorWarningSink.logOnly();
    private volatile Supplier<Option<VoterConfiguration>> voterRoster = Option::none;
    /// When the gate last closed; none while it has not closed.
    private volatile Option<Instant> closedSince = Option.none();

    private ServingGate(NodeId self) {
        this.self = self;
    }

    /// An unbound gate for node `self`: open and not armed until [#bind].
    public static ServingGate servingGate(NodeId self) {
        return new ServingGate(self);
    }

    /// Binds the FSM2 core's quorum monitor, and the sink that carries the gate's warning and its resolved pair. Every closing
    /// edge of the armed gate raises one warning and runs the [#onClosing] actions; every reopening edge raises the resolved event
    /// and runs the [#onReopening] actions. `installedVoters` is the voter roster the node's consensus engine has installed: the
    /// gate reopens only while it contains the node. A blocked reopening raises its own warning pair, which names the node's place in it.
    public Unit bind(QuorumServingMonitor quorumMonitor,
                     Supplier<Option<VoterConfiguration>> installedVoters,
                     OperatorWarningSink sink) {
        warnings = sink;
        voterRoster = installedVoters;
        quorumMonitor.votesWhen(this::votes);
        monitor.set(Option.some(quorumMonitor));
        quorumMonitor.onReopenBlocked(this::onReopenBlocked);

        return quorumMonitor.onGateEdge(this::onEdge);
    }

    private boolean votes() {
        return voterRoster.get()
                          .map(roster -> roster.contains(self))
                          .or(false);
    }

    /// Whether the gate admits new work now: unbound, not armed, or serving ordinary requests.
    public boolean open() {
        return monitor.get()
                      .map(QuorumServingMonitor::gateOpen)
                      .or(true);
    }

    /// Whether the bound monitor has seen this node serving at least once. False before [#bind].
    public boolean armed() {
        return monitor.get()
                      .map(QuorumServingMonitor::armed)
                      .or(false);
    }

    /// The node's one shared admission over the drain tracker: refused with [InvocationAdmission.Error#QUORUM_UNAVAILABLE]
    /// while the gate is closed, with `DRAINING` while the projection is stale or the tracker is closed by a drain. The gate
    /// is read first and never reopens a tracker a drain closed.
    public InvocationAdmission admission(InvocationAdmission tracker, BooleanSupplier projectionFresh) {
        return InvocationAdmission.gated(InvocationAdmission.gated(tracker, projectionFresh),
                                         this::open,
                                         InvocationAdmission.Error.QUORUM_UNAVAILABLE);
    }

    /// Fences `manager`'s stream delivery with this gate. While the gate is closed no consumer attaches, and the consumer fence
    /// covers the time between the close and the abandon. Each closing edge abandons the batch in flight and its retries
    /// without moving the cursor, so an event refused at the edge is redelivered from the committed cursor instead of reaching
    /// the error strategy.
    ///
    /// Resume needs a pass: a consumer drains on its own only when it attaches, otherwise on the next append. So each
    /// reopening edge reconciles, and every consumer it attaches starts from its committed cursor. The closing edge
    /// reconciles too, after the abandon: the two edges run on unordered threads, and a closing action that runs after the
    /// reopening one re-attaches what it abandoned.
    public Unit fence(StreamConsumerManager manager) {
        manager.setServingGate(this::open);
        onClosing(() -> abandonThenReconcile(manager));

        return onReopening(manager::reconcile);
    }

    private static Unit abandonThenReconcile(StreamConsumerManager manager) {
        manager.abandonAll();
        manager.reconcile();

        return Unit.unit();
    }

    /// Runs `action` on each closing edge, on its own virtual thread: never on the stepping thread (the quorum tick or the
    /// heartbeat apply), since an action such as the consumer abandon waits for a reconcile pass in flight.
    public Unit onClosing(Runnable action) {
        closingActions.add(action);

        return Unit.unit();
    }

    /// Runs `action` on each reopening edge, on its own virtual thread, for the same reason as [#onClosing]. Nothing orders it
    /// against the closing actions of the edge before it.
    public Unit onReopening(Runnable action) {
        reopeningActions.add(action);

        return Unit.unit();
    }

    private Unit onEdge(boolean open) {
        return open
               ? reopened()
               : closed();
    }

    private Unit closed() {
        closedSince = Option.some(Instant.now());
        OperatorWarnings.raise(log,
                               warnings,
                               OperatorWarningCode.QUORUM_SERVING_GATE_CLOSED,
                               self.id(),
                               "Node {} saw no majority quorum heartbeat within the quorum timeout and refuses slice execution and stream delivery. It resumes after the next majority heartbeat, once a consensus read of its own record answers ACTIVE or DRAINING while it is a voter. A core that is no longer a voter stays closed and raises quorum-serving-gate-reopen-blocked",
                               self.id());

        return runAll(closingActions, "serving-gate-closed-");
    }

    private Unit reopened() {
        OperatorWarnings.raise(log,
                               warnings,
                               OperatorWarningCode.QUORUM_SERVING_GATE_REOPENED,
                               self.id(),
                               "Node {} received a majority quorum heartbeat, read its own record as ACTIVE or DRAINING and is a voter: it executes slices and delivers streams again",
                               self.id());

        return runAll(reopeningActions, "serving-gate-reopened-");
    }

    private Unit onReopenBlocked(Option<Cause> reason) {
        return reason.fold(this::reopenUnblocked, this::reopenBlocked);
    }

    private Unit reopenBlocked(Cause reason) {
        return OperatorWarnings.raise(log,
                                      warnings,
                                      OperatorWarningCode.QUORUM_SERVING_GATE_REOPEN_BLOCKED,
                                      self.id(),
                                      "Node {} receives majority quorum heartbeats but has refused slice execution and stream delivery since {}: before it reopens, a consensus read of its own record must answer ACTIVE or DRAINING while the node is a voter ({}). The node is {}; its applied record is {}. The read is repeated on every quorum tick. If the node stays out of the voters, stop it and start a replacement under a fresh NodeId: a restart under this NodeId is refused with exit code 78",
                                      self.id(),
                                      closedSince.map(Instant::toString).or("an unknown time"),
                                      reason,
                                      voterStanding(),
                                      appliedPhase());
    }

    private String voterStanding() {
        return voterRoster.get()
                          .map(this::standingIn)
                          .or("without an installed voter roster");
    }

    private String standingIn(VoterConfiguration roster) {
        var place = roster.contains(self)
                    ? "in"
                    : "out of";

        return place + " the installed voter roster (epoch " + roster.epoch() + ")";
    }

    private String appliedPhase() {
        return monitor.get()
                      .map(QuorumServingMonitor::nodeSide)
                      .map(NodeSide::applied)
                      .flatMap(AppliedRecord::phase)
                      .map(NodePhase::name)
                      .or("absent");
    }

    private Unit reopenUnblocked() {
        return OperatorWarnings.raise(log,
                                      warnings,
                                      OperatorWarningCode.QUORUM_SERVING_GATE_REOPEN_UNBLOCKED,
                                      self.id(),
                                      "Node {} is no longer blocked from reopening its serving gate: the gate reopened, or its record says it left the cluster",
                                      self.id());
    }

    private Unit runAll(List<Runnable> actions, String threadPrefix) {
        actions.forEach(action -> Thread.ofVirtual()
                                        .name(threadPrefix + self.id())
                                        .start(action));

        return Unit.unit();
    }
}
