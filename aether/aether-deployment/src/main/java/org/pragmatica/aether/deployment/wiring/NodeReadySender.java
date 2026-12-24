// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.pragmatica.aether.deployment.membership.committed.NodeReadyMessage;
import org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier;
import org.pragmatica.aether.deployment.membership.committed.NodeSideHolder;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Unit;

import static org.pragmatica.lang.Unit.unit;


/// Lane L7c (C-L5A-1): the node half of `NodeReady` (`NodeSendNodeReady`). Every `resendInterval` ms it reads this node's
/// committed record from its [NodeSideHolder] and, while the record it applied is `ADMITTED` on a running process
/// ([NodeRecordApplier#nodeReady]), hands a [NodeReadyMessage] for that life to `transport`. Once the record moves on, it
/// sends nothing.
///
/// It sends again on every interval while the record stays `ADMITTED`. The model sends once and keeps the message in
/// `msgs` until the leader consumes it. The code's transport loses a message whenever no leader FSM is active to take it
/// (between activations, or before the first one), and the resend stands in for that retention. A duplicate is harmless:
/// the leader consumes it as invalid once the record has moved on (`isCurrentAdmittedLife`). The interval is `Timing.nodeReadyResend`,
/// a marked guess (the spec gives none) that lets about 24 sends fit inside the 2 min `join_timeout` (`Timing.joinTimeout`). A lost send is
/// absorbed forward (FER): the next interval repeats it, so a report reaches a leader FSM within one interval of that FSM being
/// active and reachable, for as long as the record stays `ADMITTED` (pinned by `NodeReadySenderTest` and by the rig twin,
/// whose record commits before any leader FSM is active).
///
/// [#start()] arms the first send one interval out, and [#stop()] ends the cadence. A body that is already running when
/// stop is called sends at most once more and does not re-arm.
public final class NodeReadySender {
    private final NodeSideHolder holder;
    private final Consumer<NodeReadyMessage> transport;
    private final FsmTimers.TimerService clock;
    private final long resendInterval;
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final AtomicReference<Option<Runnable>> armed = new AtomicReference<>(Option.none());

    private NodeReadySender(NodeSideHolder holder,
                            Consumer<NodeReadyMessage> transport,
                            FsmTimers.TimerService clock,
                            long resendInterval) {
        this.holder = holder;
        this.transport = transport;
        this.clock = clock;
        this.resendInterval = resendInterval;
    }

    public static NodeReadySender nodeReadySender(NodeSideHolder holder,
                                                  Consumer<NodeReadyMessage> transport,
                                                  FsmTimers.TimerService clock,
                                                  long resendInterval) {
        return new NodeReadySender(holder, transport, clock, resendInterval);
    }

    /// Starts the cadence: the first send is one interval out.
    @Contract
    public void start() {
        rearm();
    }

    /// Ends the cadence. Idempotent.
    @Contract
    public void stop() {
        stopped.set(true);
        armed.get().onPresent(Runnable::run);
    }

    /// One `NodeSendNodeReady`: this node's `NodeReady` if its applied record is `ADMITTED` on a running process, nothing
    /// otherwise.
    public Unit sendIfAdmitted() {
        return NodeRecordApplier.nodeReady(holder.nodeSide())
                                .map(NodeReadyMessage::nodeReadyMessage)
                                .map(this::sent)
                                .or(unit());
    }

    private Unit sent(NodeReadyMessage message) {
        transport.accept(message);

        return unit();
    }

    @Contract
    private void tick() {
        if (!stopped.get()) {
            sendIfAdmitted();
            rearm();
        }
    }

    @Contract
    private void rearm() {
        if (!stopped.get()) {
            armed.set(Option.some(clock.schedule(this::tick, resendInterval)));
        }
    }
}
