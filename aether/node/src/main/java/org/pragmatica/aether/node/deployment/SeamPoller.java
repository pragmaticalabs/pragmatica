// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.deployment;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

import org.pragmatica.aether.deployment.cluster.fsm2.Seams;
import org.pragmatica.aether.deployment.wiring.FsmTimers.TimerService;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Unit;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;


/// Samples the read seams of the cluster FSM and hands the interpreter what changed (phase-3 design 5.3.1, CI-15, CI-15b, CI-15c).
///
/// | When | What |
/// |---|---|
/// | every `interval` (5 s) | one sample |
/// | when a core answers whose join is open ([#coreAnswered]) | one sample, carried by the answer |
/// | right after a membership input was enqueued ([#afterMembershipInput]) | one sample, so a sample that already lacks a node is appended **behind** that node's removal (review M1) |
///
/// A sample is delivered as `SeamsRefreshed` only when it, or the active incarnation of the FSM ([Sink#activeIncarnation]), differs from the
/// delivery before (W-14: no enqueue without a change, one enqueue per change), through the interpreter's *drop the older, append the newer*
/// coalescing. A token that a sample sees go from 0 to `t` is
/// delivered once as `ProcessKnown(node, t)`; the registry only ever moves that way (`BootTokens`).
///
/// **Every activation receives a sample** (#4509), by the first poll that sees it active, so within one `interval` while the cadence runs. The
/// incarnation is part of what is compared because the view alone does not tell what the FSM holds: a Dormant FSM drops the sample it is handed,
/// and a `Rebuild` starts from [#sample], which records no delivery. The incarnation is read before the enqueue, so a sample that an activation
/// overtakes is recorded under the older incarnation and the next poll delivers again. The end of an activation is a change too: it costs one
/// sample, which the Dormant FSM drops.
///
/// **Atomic sample and enqueue.** [#poll] samples and enqueues under one monitor. The 5 s timer and a membership input's own sample run on
/// different threads, and a sample taken before a removal but enqueued after the sample that follows it would put a stale view behind the
/// newer one.
///
/// **Unwired values** stay `none` (`ready`, `coreView`, `localAlive`) or empty (the rest), as in `Seams.UNWIRED`: the caller passes the suppliers it
/// has. `coreView` is `MembershipFsm.coreMembers()` (H-2 ruled): it feeds the core liveness evidence (R-2.11 (b)) and the deferral of C17b for
/// a liveness-pending core (G-4); `none` would make both no-ops.
public final class SeamPoller {
    public static final long INTERVAL_MS = 5_000L;

    /// Where the seams come from. Each supplier is read on the sampling thread and must be cheap and thread-safe. `rabiaVoters` is the
    /// consensus layer's installed voter configuration, the roster membership genesis reads (C-W1-GENESIS, #4268); a caller without
    /// one uses the shorter constructor, which reads none.
    public record Sources(Supplier<Set<NodeId>> countedCores,
                          Supplier<Option<Set<NodeId>>> ready,
                          Supplier<Set<NodeId>> draining,
                          Supplier<Option<Set<NodeId>>> coreView,
                          Supplier<Option<Set<NodeId>>> localAlive,
                          Supplier<Set<NodeId>> superseded,
                          Supplier<Map<NodeId, String>> memberSource,
                          Supplier<Set<NodeId>> coreRoleMembers,
                          Supplier<Set<NodeId>> members,
                          ToLongFunction<NodeId> tokenOf,
                          Supplier<Option<VoterConfiguration>> rabiaVoters) {
        public Sources(Supplier<Set<NodeId>> countedCores,
                       Supplier<Option<Set<NodeId>>> ready,
                       Supplier<Set<NodeId>> draining,
                       Supplier<Option<Set<NodeId>>> coreView,
                       Supplier<Option<Set<NodeId>>> localAlive,
                       Supplier<Set<NodeId>> superseded,
                       Supplier<Map<NodeId, String>> memberSource,
                       Supplier<Set<NodeId>> coreRoleMembers,
                       Supplier<Set<NodeId>> members,
                       ToLongFunction<NodeId> tokenOf) {
            this(countedCores,
                 ready,
                 draining,
                 coreView,
                 localAlive,
                 superseded,
                 memberSource,
                 coreRoleMembers,
                 members,
                 tokenOf,
                 Option::none);
        }
    }

    /// What the poller delivers to: the cluster interpreter.
    public interface Sink {
        boolean seamsRefreshed(Seams seams);
        boolean processKnown(NodeId node, long token);
        /// Whether the active FSM still waits for the answer of `node`: the join of that core is open.
        boolean awaitsAnswer(NodeId node);
        /// The answer of `node` with the sample taken at it; false when the FSM no longer waits for it and took neither.
        boolean coreAnswered(NodeId node, long token, Seams seams);
        /// The incarnation of the FSM that is Active now, 0 while none is.
        long activeIncarnation();
    }

    /// What was handed to the sink last, and the incarnation that was active just before.
    private record Delivery(long incarnation, Seams seams) {
        static Delivery delivery(long incarnation, Seams seams) {
            return new Delivery(incarnation, seams);
        }
    }

    private final Sources sources;
    private final Sink sink;
    private final TimerService clock;
    private final long intervalMs;
    private final Map<NodeId, Long> tokens = new HashMap<>();
    private Option<Delivery> delivered = none();

    private Runnable cancellation = () -> {};

    private boolean stopped;
    /// Set by [#stop] and never cleared: a node stopped before its start chain reached `start()` (stop before formation) must not re-arm (P1).
    private boolean closed;

    private SeamPoller(Sources sources, Sink sink, TimerService clock, long intervalMs) {
        this.sources = sources;
        this.sink = sink;
        this.clock = clock;
        this.intervalMs = intervalMs;
    }

    public static SeamPoller seamPoller(Sources sources, Sink sink, TimerService clock) {
        return new SeamPoller(sources, sink, clock, INTERVAL_MS);
    }

    public static SeamPoller seamPoller(Sources sources, Sink sink, TimerService clock, long intervalMs) {
        return new SeamPoller(sources, sink, clock, intervalMs);
    }

    /// A fresh sample, for the snapshot a `Rebuild` is stepped from: the interpreter reads it on its consumer before the first reconcile (W-33).
    public Seams sample() {
        return Seams.seams(sources.countedCores().get(),
                           sources.ready().get(),
                           sources.draining().get(),
                           sources.coreView().get(),
                           sources.localAlive().get(),
                           sources.superseded().get(),
                           sources.memberSource().get(),
                           sources.coreRoleMembers().get())
                    .withRabiaVoters(sources.rabiaVoters().get());
    }

    /// #3172: the membership `source` label of one node, read from the same supplier [#sample] reads, so an overlay built from it and a later
    /// snapshot cannot disagree. Absent when the descriptor has none yet.
    public Option<String> memberSource(NodeId node) {
        return Option.option(sources.memberSource().get().get(node));
    }

    /// Starts the 5 s cadence. The first sample is taken at once so the FSM does not wait a full interval for its first view. A poller already
    /// stopped samples nothing and arms nothing: the stop is terminal.
    @Contract
    public synchronized void start() {
        if (!closed) {
            stopped = false;
            poll();
            arm();
        }
    }

    /// Stops the cadence for good; a sample already running finishes, and a later [#start] does nothing.
    @Contract
    public synchronized void stop() {
        closed = true;
        stopped = true;
        cancellation.run();
    }

    /// A membership input was just enqueued: sample now, behind it.
    @Contract
    public void afterMembershipInput() {
        poll();
    }

    /// #4509: a core answered this node's ping. The answer joins the core at once, so it carries a sample taken here: the views the join is stepped
    /// under include what the pong reported (its readiness is recorded before this call). The sample is part of the answer and is not enqueued on its
    /// own, because the coalescing would let a later sample take its place behind the answer. Nothing is sampled for an answer the FSM does not wait
    /// for.
    @Contract
    public void coreAnswered(NodeId node, long token) {
        if (sink.awaitsAnswer(node)) {
            answerWithSample(node, token);
        }
    }

    /// The sample of an answer the sink took is a delivery like any other, so the next poll compares with it. One it refused is not.
    @Contract
    private synchronized void answerWithSample(NodeId node, long token) {
        var next = Delivery.delivery(sink.activeIncarnation(), sample());

        if (sink.coreAnswered(node, token, next.seams())) {
            delivered = some(next);
        }
    }

    /// One sample and, if it or the active incarnation changed, its delivery.
    @Contract
    public synchronized void poll() {
        var next = Delivery.delivery(sink.activeIncarnation(), sample());

        deliverProcessKnown();
        deliverIfChanged(next);
    }

    private void deliverIfChanged(Delivery next) {
        if (!delivered.equals(some(next))) {
            delivered = some(next);
            sink.seamsRefreshed(next.seams());
        }
    }

    private void deliverProcessKnown() {
        sources.members().get().forEach(this::observeToken);
    }

    /// 0 to `t` is reported once; a node first seen with `t` already known was known at its first sample, not learned later (CI-15b).
    private void observeToken(NodeId node) {
        var token = sources.tokenOf().applyAsLong(node);
        var before = option(tokens.put(node, token));

        before.filter(known -> known == 0L && token != 0L).onPresent(_ -> sink.processKnown(node, token));
    }

    private synchronized Unit tick() {
        if (!stopped) {
            poll();
            arm();
        }

        return Unit.unit();
    }

    private void arm() {
        cancellation = clock.schedule(this::tick, intervalMs);
    }
}
