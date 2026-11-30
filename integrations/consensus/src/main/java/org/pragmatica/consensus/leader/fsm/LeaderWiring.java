/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import org.pragmatica.consensus.topology.TransportView;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.utility.react.ReactExecutor;


/// #3846 S4: the builder of the leader election: it carries the wiring members that were public mutators of
/// [LeaderElectionContext] (`installReactExecutor`, `installReplaySource`, `installTransportView`,
/// `installKvSyncPending`, `enablePreVote`), and [#start] hands the finished election to its owner as a [LeaderRuntime].
/// It holds the context in a PRIVATE field and has no accessor for it.
public final class LeaderWiring {
    private final LeaderElectionContext ctx;
    private final LeaderInbound inbound;

    private LeaderWiring(LeaderElectionContext ctx, LeaderInbound inbound) {
        this.ctx = ctx;
        this.inbound = inbound;
    }

    static LeaderWiring leaderWiring(LeaderElectionContext ctx, LeaderInbound inbound) {
        return new LeaderWiring(ctx, inbound);
    }

    /// The executor the election's episode timers and follow-ups run on.
    public Unit installReactExecutor(ReactExecutor executor) {
        return ctx.installReactExecutor(executor);
    }

    /// The source of the node's replay bit.
    public Unit installReplaySource(BooleanSupplier replaying) {
        return ctx.installReplaySource(replaying);
    }

    /// The transport's current view and the period of the view re-assertion.
    @Contract
    public void installTransportView(Supplier<Option<TransportView>> view, TimeSpan period) {
        ctx.installTransportView(view, period);
    }

    /// The source of "a KV sync is pending".
    @Contract
    public void installKvSyncPending(Supplier<Boolean> pending) {
        ctx.installKvSyncPending(pending);
    }

    /// Turns the leader pre-vote on with its default round timeout.
    @Contract
    public void enablePreVote() {
        ctx.enablePreVote();
    }

    /// Turns the leader pre-vote on with `roundTimeout` as its round timeout.
    @Contract
    public void enablePreVote(TimeSpan roundTimeout) {
        ctx.enablePreVote(roundTimeout);
    }

    /// Ends the wiring: the read-only view and the one granted inbound of the built election.
    public LeaderRuntime start() {
        return LeaderRuntime.leaderRuntime(LeaderView.leaderView(ctx), inbound);
    }
}
