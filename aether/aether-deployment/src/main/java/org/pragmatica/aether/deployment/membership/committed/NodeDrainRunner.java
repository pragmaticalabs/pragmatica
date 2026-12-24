// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

import org.pragmatica.aether.deployment.membership.committed.NodeDrainGate.DrainEffect;
import org.pragmatica.aether.deployment.membership.committed.NodeDrainGate.DrainInput;
import org.pragmatica.aether.deployment.membership.committed.NodeDrainGate.DrainState;
import org.pragmatica.aether.deployment.membership.committed.NodeDrainGate.NodeView;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.DeparturePushReport;
import org.pragmatica.dht.DepartureWindow;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Unit.unit;


/// The node half of the drain (lane L6b), UNARMED: it drives [NodeDrainGate] with what this node receives and applied, and
/// performs the gate's effects. Nothing in the production node assembly constructs it until lane L7 arms the node-originated
/// drain (C-L5A-1, C-L5B-1 am.2); `MembershipStepUnarmedTripwireTest` pins that.
///
/// - A `DrainCommand` ([#onCommand]) enters the gate, which decides alone whether it starts a push: a command for another
///   record epoch or boot never starts one, and a command ahead of the applied GLOBAL view waits for it (M-1).
/// - Every input is stepped over the node's current view, whose ring epoch is READ from [AppliedGlobalEpoch] at that
///   moment ([#currentView]); [#onGlobalViewApplied] re-runs the gate when that view advances.
/// - A step that emits `PushReq`s starts ONE departure push for the drain and arms the local push lease
///   ([#startPush]): the push's window ends with the lease, and its halt reads the gate, so the push stops as soon as the
///   gate stops pushing this drain, by a report or by the lease (AtMostOnePusherPerRing, node half).
/// - The lease expiry is the gate's `FenceRequest` for this node's drain ([#onLeaseExpired]): [NodeDrainGate#expireDrainLease]
///   stops the push, fences the drain and tells the leader the window elapsed.
/// - The push resolves as the gate's `PushAck` only when nothing it was asked to hand off is still owed (every addressed
///   receiver acknowledged); anything else is the push timer, so the report is `AT_RISK`, never `SAFE_HALT`
///   ([#pushOutcome]).
/// - Every message the gate sends the leader (`DrainReport`, `LeaseWindowElapsed`) goes to `toLeader`.
///
/// Steps are serialized under one monitor; effects run after it is released.
public final class NodeDrainRunner {
    /// Arms a one-shot timer: `expiry` runs once, `delay` from now.
    @FunctionalInterface
    public interface LeaseTimer {
        Unit schedule(TimeSpan delay, Runnable expiry);
    }

    /// What this node applied, except the GLOBAL ring epoch, which [AppliedGlobalEpoch] supplies: its record (`appliedEp`,
    /// `phase`, `drainSeq`), its ring's write view and whether it holds a copy of the ring's data.
    public record LocalView(long appliedEp,
                            Option<NodePhase> phase,
                            long drainSeq,
                            Set<NodeId> writeView,
                            boolean hasCopy) {
        /// The view of a node that applied nothing yet.
        public static final LocalView NOTHING_APPLIED = localView(0L, none(), 0L, Set.of(), false);

        public LocalView {
            writeView = Set.copyOf(writeView);
        }

        public static LocalView localView(long appliedEp,
                                          Option<NodePhase> phase,
                                          long drainSeq,
                                          Set<NodeId> writeView,
                                          boolean hasCopy) {
            return new LocalView(appliedEp, phase, drainSeq, writeView, hasCopy);
        }
    }

    private final Object steps = new Object();
    private final AppliedGlobalEpoch globalEpoch;
    private final Function<DepartureWindow, Promise<DeparturePushReport>> departurePush;
    private final Consumer<Input> toLeader;
    private final LeaseTimer leaseTimer;
    private final TimeSpan pushLease;
    private final LongSupplier nanoClock;
    // Guarded by `steps`.
    private DrainState state;
    private LocalView local = LocalView.NOTHING_APPLIED;

    private NodeDrainRunner(NodeId self,
                            RingId ring,
                            long boot,
                            AppliedGlobalEpoch globalEpoch,
                            Function<DepartureWindow, Promise<DeparturePushReport>> departurePush,
                            Consumer<Input> toLeader,
                            LeaseTimer leaseTimer,
                            TimeSpan pushLease,
                            LongSupplier nanoClock) {
        this.globalEpoch = globalEpoch;
        this.departurePush = departurePush;
        this.toLeader = toLeader;
        this.leaseTimer = leaseTimer;
        this.pushLease = pushLease;
        this.nanoClock = nanoClock;
        this.state = DrainState.drainState(self, ring, boot, viewOf(local, 0L), false, 0L, Set.of(), Set.of());
    }

    /// The node half for process `boot` of node `self` in `ring`. `departurePush` runs one departure push inside the window
    /// it is given and resolves with what it left owed; `pushLease` is the local push-lease window.
    public static NodeDrainRunner nodeDrainRunner(NodeId self,
                                                  RingId ring,
                                                  long boot,
                                                  AppliedGlobalEpoch globalEpoch,
                                                  Function<DepartureWindow, Promise<DeparturePushReport>> departurePush,
                                                  Consumer<Input> toLeader,
                                                  LeaseTimer leaseTimer,
                                                  TimeSpan pushLease,
                                                  LongSupplier nanoClock) {
        return new NodeDrainRunner(self,
                                   ring,
                                   boot,
                                   globalEpoch,
                                   departurePush,
                                   toLeader,
                                   leaseTimer,
                                   pushLease,
                                   nanoClock);
    }

    /// A `DrainCommand` addressed to this node arrived.
    public Unit onCommand(DrainInput.DrainCommand command) {
        return run(command);
    }

    /// This node applied a newer record, ring write view or copy state.
    public Unit onLocalView(LocalView view) {
        synchronized (steps) {
            local = view;
        }

        return onGlobalViewApplied();
    }

    /// This node applied a newer GLOBAL ring view: a command waiting for it may start now.
    public Unit onGlobalViewApplied() {
        return run(DrainInput.ViewApplied.viewApplied(currentView()));
    }

    /// The gate's state now (tests and diagnostics).
    public DrainState state() {
        synchronized (steps) {
            return state;
        }
    }

    private Unit run(DrainInput input) {
        return performed(stepped(_ -> true, input));
    }

    /// Steps `input` over the current view while `applies` holds of the state, else takes no step.
    private List<DrainEffect> stepped(Predicate<DrainState> applies, DrainInput input) {
        synchronized (steps) {
            if (!applies.test(state)) {
                return List.of();
            }

            var step = NodeDrainGate.step(state.withView(currentView()), input);

            state = step.state();

            return step.effects();
        }
    }

    /// The gate's view of this node: the local view with the GLOBAL epoch read NOW from the authority's applied view.
    private NodeView currentView() {
        synchronized (steps) {
            return viewOf(local, globalEpoch.appliedGlobalEpoch());
        }
    }

    private static NodeView viewOf(LocalView view, long ringEpoch) {
        return NodeView.nodeView(view.appliedEp(),
                                 view.phase(),
                                 view.drainSeq(),
                                 ringEpoch,
                                 view.writeView(),
                                 view.hasCopy());
    }

    private Unit performed(List<DrainEffect> effects) {
        effects.stream()
               .filter(DrainEffect.ToLeader.class::isInstance)
               .map(DrainEffect.ToLeader.class::cast)
               .map(DrainEffect.ToLeader::message)
               .forEach(toLeader);

        return pushedDrain(effects).map(this::startPush)
                          .or(unit());
    }

    /// The drain a step started pushing: the `drainSeq` of its `PushReq`s (one drain per step).
    private static Option<Long> pushedDrain(List<DrainEffect> effects) {
        return Option.from(effects.stream()
                                  .filter(DrainEffect.PushReq.class::isInstance)
                                  .map(DrainEffect.PushReq.class::cast)
                                  .map(DrainEffect.PushReq::drainSeq)
                                  .findFirst());
    }

    /// Arms the local push lease and starts the departure push of drain `drainSeq`. The push's window ends with the lease
    /// and its halt is the gate no longer pushing this drain.
    private Unit startPush(long drainSeq) {
        leaseTimer.schedule(pushLease, () -> onLeaseExpired(drainSeq));
        departurePush.apply(DepartureWindow.departureWindow(nanoClock.getAsLong() + pushLease.nanos(),
                                                            () -> !isPushing(state(),
                                                                             drainSeq)))
                     .onResult(result -> onPushResolved(drainSeq, result));

        return unit();
    }

    /// The local push lease of drain `drainSeq` expired: the gate's `FenceRequest` for it, while the gate still pushes it.
    private Unit onLeaseExpired(long drainSeq) {
        return performed(stepped(current -> isPushing(current, drainSeq), fenceRequest(drainSeq)));
    }

    private DrainInput.FenceRequest fenceRequest(long drainSeq) {
        var current = state();

        return DrainInput.FenceRequest.fenceRequest(current.node(), current.ring(), current.boot(), drainSeq);
    }

    /// The push of drain `drainSeq` resolved. It reaches the gate only while the gate still pushes that drain: a push the
    /// lease or a report already ended has nothing left to decide.
    private Unit onPushResolved(long drainSeq, Result<DeparturePushReport> result) {
        return performed(stepped(current -> isPushing(current, drainSeq), pushOutcome(drainSeq, result)));
    }

    /// `PushAck` only when the push left nothing owed: every receiver it addressed acknowledged what it was handed. A push
    /// that left keys owed, could not list its inventory, or failed is the push timer, so the gate reports `AT_RISK`.
    /// FER (degrade forward): a failed push is absorbed as `AT_RISK`, never read as a clean hand-off; the guarantee is that
    /// `SAFE_HALT` rests only on a push that resolved with nothing owed.
    private DrainInput pushOutcome(long drainSeq, Result<DeparturePushReport> result) {
        return result.map(NodeDrainRunner::handedOffAll)
                     .or(false)
               ? DrainInput.PushAck.pushAck(state().node(), drainSeq)
               : DrainInput.PushTimeout.pushTimeout();
    }

    private static boolean handedOffAll(DeparturePushReport report) {
        return report.enumerated() && report.owed() == 0;
    }

    private static boolean isPushing(DrainState current, long drainSeq) {
        return current.pushing() && current.drainSeq() == drainSeq;
    }
}
