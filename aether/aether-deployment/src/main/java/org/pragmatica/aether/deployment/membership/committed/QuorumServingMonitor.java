// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier.NodeSide;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingRule.DeliveredHeartbeat;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingRule.QuorumTimeout;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingRule.RequestClass;
import org.pragmatica.aether.slice.kvstore.AetherValue.QuorumHeartbeatValue;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;


/// The node side of the quorum monitor (lane L9): it holds this node's [NodeSide] and drives the pure
/// [QuorumServingRule] with what the node applies and with its timer. The core's deployment wiring constructs it over the
/// node's one [NodeSideHolder] and feeds it the committed heartbeat and the node's quorum tick (lane L7h). It drives a
/// reversible serving gate, never a halt: the node reads [#gateOpen] and is told each edge of it ([#onGateEdge]).
///
/// - **Armed** ([#armed]) is a one-way latch: set the first time a step leaves this node serving. An unarmed monitor keeps the
///   gate open, so a core that never had a committed serving record is not refused for ever; such a core keeps the node's
///   quorum-loss drain instead. The latch mirrors `QuorumLossDetector`'s arm-after-first-quorum.
/// - **Gate open** ([#gateOpen]) is `not armed OR (serves(ORDINARY) AND not reopening)`, read live from the held side.
/// - **Reopening** starts when the rule stops serving, and ends only on an ordered read of this node's own record
///   ([OwnRecordRead]) submitted after that closing, answered ACTIVE or DRAINING while the rule serves again, and only if this
///   node is a voter of its installed roster at that answer ([#votesWhen]): a closed gate does not reopen unless it is a voter
///   then. A majority heartbeat alone does not reopen the gate: a node that catches up can apply an old one before the record
///   that removed it. The record alone does not either: a removal leaves the roster before the record departs.
///   Not covered: leaving the roster does not close an open gate. A node that never lost the majority, or whose removal
///   applies after it reopened, serves until its DEPARTED record applies or its heartbeats stop for the quorum timeout; its
///   slices may run elsewhere meanwhile.
/// - **One read per closing** is in flight. The heartbeat that makes the rule serve again starts it; a read that did not open
///   the gate is repeated by a later tick while the rule serves. Each closing has its own generation, and the answer to a read
///   of an older generation is dropped.
/// - **Edges** are found around each heartbeat or tick step and at each answer, under this monitor's lock, so two steps never
///   report one edge twice or out of order. A record apply that clears serving between steps is reported by the next step (at
///   most one quorum tick later); [#gateOpen] reads it at once.
///
/// - A delivered [QuorumHeartbeatValue] ([#onDelivered]) is the model's delivered `Heartbeat`: its slot, its committed
///   voters and the ballots it CARRIES. Ballots are read from the value, never from its voters, so a heartbeat counts as a
///   majority only when the value says a voter majority decided it (NoServingWithoutQuorum).
/// - One entry covers both ways a committed heartbeat reaches the node: an applied commit and a snapshot install, which
///   the KV store replays as the same value notification. A replayed or reinstalled value whose slot is at or below the
///   last observed slot changes nothing ([QuorumServingRule#onHeartbeat]), so only a heartbeat that advances the slot
///   counts as progress (C-L9-2).
/// - A timer tick ([#onTick]) is `NodeQuorumTick`: `QuorumTimeout` ticks without a majority heartbeat halt the node
///   (MinorityEventuallyHalts); a later majority heartbeat with a higher slot lets the rule serve again.
///
/// Steps are pure functions of the held side, applied atomically to the node's one copy in its [NodeSideHolder]
/// (OneNodeSidePerNode): the record apply that reaches the same holder is seen by the next heartbeat and tick, so a
/// node whose record turns DEPARTED stops serving.
public final class QuorumServingMonitor {
    private static final Cause NOT_A_VOTER = Causes.cause("this node is not in the voter roster its consensus engine has installed");

    private static final Cause NO_RECORD = Causes.cause("no record of this node is committed, although this node applied one");

    /// Where the read of the current closing stands: to be started by the next step, unanswered, or answered without opening the
    /// gate and to be repeated by a tick.
    private enum ReadState {
        DUE,
        IN_FLIGHT,
        RETRY
    }

    private final NodeSideHolder side;
    private final OwnRecordRead ownRecord;
    private final Executor submitter;
    private final List<Consumer<Boolean>> gateEdgeListeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<Option<Cause>>> reopenBlockedListeners = new CopyOnWriteArrayList<>();
    /// Whether this node is a voter now; until [#votesWhen] binds the check, nothing says that it is.
    private volatile BooleanSupplier installedVoter = () -> false;
    /// Written under this monitor's lock, read by any thread.
    private volatile boolean armed;
    /// Whether the gate waits for an ordered read; written under this monitor's lock, read by any thread.
    private volatile boolean reopening;
    // Everything below is guarded by this monitor's lock.
    /// The gate state the last step reported.
    private boolean reportedOpen = true;
    /// Whether the rule served when last observed: its change to false is a closing.
    private boolean ruleServed;
    /// Counts the closings.
    private long generation;
    private ReadState readState = ReadState.DUE;
    /// Why the last answered read did not let the gate reopen; none after a reopening or an answer that says this node departed.
    private Option<Cause> refusal = Option.none();
    /// Serving ticks since the first refusal.
    private int refusedTicks;
    /// Whether [#onReopenBlocked] listeners were told of a refusal and not yet of its end.
    private boolean blockedReported;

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
        // A record applied since the last step may have ended serving: that closing is counted before this heartbeat is.
        observeGate();
        side.step(node -> QuorumServingRule.onHeartbeat(node, heartbeat));
        observeGate();

        return awaitsRead() && readState == ReadState.DUE
               ? startRead()
               : Unit.unit();
    }

    /// The node's quorum timer fired once.
    public synchronized Unit onTick(QuorumTimeout timeout) {
        observeGate();
        side.step(node -> QuorumServingRule.tick(node, timeout));
        observeGate();

        return awaitsRead()
               ? retryRead(timeout)
               : Unit.unit();
    }

    /// Whether this monitor has seen this node serving at least once: the one-way latch.
    public boolean armed() {
        return armed;
    }

    /// Whether the serving gate is open now: not armed, or serving ordinary requests and not waiting for an ordered read.
    public boolean gateOpen() {
        return ! armed || !reopening && serves(RequestClass.ORDINARY);
    }

    /// `listener` receives `false` on each open -> closed edge of the gate and `true` on each closed -> open edge. It runs on
    /// the stepping thread (the quorum tick, the heartbeat apply or the read's answer) under this monitor's lock, so it must not block.
    public Unit onGateEdge(Consumer<Boolean> listener) {
        gateEdgeListeners.add(listener);

        return Unit.unit();
    }

    /// `check` tells whether this node is in the voter roster its consensus engine has installed; no installed roster means no. It
    /// is asked at each answer that would reopen the gate, under this monitor's lock, so it must not block.
    public Unit votesWhen(BooleanSupplier check) {
        installedVoter = check;

        return Unit.unit();
    }

    /// `listener` receives `some(reason)` once when the gate stays closed although majority heartbeats arrive, because the read of
    /// this node's own record gives no answer that lets it reopen or this node is not a voter, and `none()` once when that ends: the gate opened, or the
    /// record says this node departed. It runs under this monitor's lock, so it must not block.
    public Unit onReopenBlocked(Consumer<Option<Cause>> listener) {
        reopenBlockedListeners.add(listener);

        return Unit.unit();
    }

    /// Whether the quorum rule serves a request of `requestClass` now. The gate can still be closed ([#gateOpen]).
    public boolean serves(RequestClass requestClass) {
        return QuorumServingRule.serves(side.nodeSide(), requestClass);
    }

    /// The node side now (tests and diagnostics).
    public NodeSide nodeSide() {
        return side.nodeSide();
    }

    private Unit observeGate() {
        var serving = serves(RequestClass.ORDINARY);

        if (ruleServed && !serving) {
            closing();
        }

        ruleServed = serving;
        armed = armed || serving;
        if (side.departed()) {
            clearRefusal();
        }

        return reportEdge();
    }

    private Unit closing() {
        generation++;
        reopening = true;
        readState = ReadState.DUE;

        return Unit.unit();
    }

    private Unit reportEdge() {
        var open = gateOpen();

        if (open != reportedOpen) {
            reportedOpen = open;
            gateEdgeListeners.forEach(listener -> listener.accept(open));
        }

        return Unit.unit();
    }

    private boolean awaitsRead() {
        return reopening && serves(RequestClass.ORDINARY);
    }

    private Unit retryRead(QuorumTimeout timeout) {
        countRefusedTick(timeout);

        return readState == ReadState.IN_FLIGHT
               ? Unit.unit()
               : startRead();
    }

    /// One more serving tick with the last read refused. The tick that reaches the quorum timeout reports it (marked guess: the
    /// bound that closes the gate is also how long a refused reopening may last before an operator hears of it).
    private Unit countRefusedTick(QuorumTimeout timeout) {
        if (refusal.isPresent()) {
            refusedTicks++;
        }

        return refusedTicks >= timeout.ticks()
               ? reportBlocked()
               : Unit.unit();
    }

    /// Hands the read to the submitter, which must not run it on this thread in production: the engine's submit is synchronized,
    /// and this monitor's lock is held here.
    private Unit startRead() {
        var closing = generation;

        readState = ReadState.IN_FLIGHT;
        submitter.execute(() -> submitRead(closing));

        return Unit.unit();
    }

    private Promise<Option<NodePhase>> submitRead(long closing) {
        return ownRecord.read()
                        .onResult(answer -> onAnswer(closing, answer));
    }

    /// The answer to the read of closing `closing`. A record applied since the last step is observed first, so an answer that
    /// raced it belongs to an older closing and is dropped.
    private synchronized Unit onAnswer(long closing, Result<Option<NodePhase>> answer) {
        observeGate();

        return closing == generation
               ? currentAnswer(answer)
               : Unit.unit();
    }

    private Unit currentAnswer(Result<Option<NodePhase>> answer) {
        readState = ReadState.RETRY;

        return answer.fold(this::refused, phase -> phase.fold(this::absent, this::found));
    }

    private Unit found(NodePhase phase) {
        if (phase.isVoter()) {
            return reopen();
        }

        return NodeRecordApplier.isDeparted(phase)
               ? clearRefusal()
               : refused(Causes.cause("the committed record of this node is " + phase + ", which does not serve"));
    }

    /// The one place that ends `reopening`: a closed gate does not reopen unless this node is a voter then. A refusal is asked
    /// again by a later tick's read.
    private Unit reopen() {
        if (!installedVoter.getAsBoolean()) {
            return refused(NOT_A_VOTER);
        }

        reopening = false;
        clearRefusal();

        return observeGate();
    }

    /// Armed means this node applied a record, and records are never deleted: reported at once.
    private Unit absent() {
        refused(NO_RECORD);

        return reportBlocked();
    }

    private Unit refused(Cause cause) {
        refusal = Option.some(cause);

        return Unit.unit();
    }

    private Unit reportBlocked() {
        if (!blockedReported) {
            blockedReported = true;
            reopenBlockedListeners.forEach(listener -> listener.accept(refusal));
        }

        return Unit.unit();
    }

    private Unit clearRefusal() {
        refusal = Option.none();
        refusedTicks = 0;
        if (blockedReported) {
            blockedReported = false;
            reopenBlockedListeners.forEach(listener -> listener.accept(Option.none()));
        }

        return Unit.unit();
    }

    private static DeliveredHeartbeat deliveredHeartbeat(QuorumHeartbeatValue value) {
        return DeliveredHeartbeat.deliveredHeartbeat(value.slot(), value.voters(), value.ballots());
    }
}
