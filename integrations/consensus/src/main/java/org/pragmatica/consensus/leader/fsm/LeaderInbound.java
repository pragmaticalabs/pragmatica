/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import java.util.List;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.net.NetworkMessage.LeaderPreVoteRequest;
import org.pragmatica.consensus.net.NetworkMessage.LeaderPreVoteResponse;
import org.pragmatica.lang.Contract;


/// #3846 S3: the node's inbound boundary (`LeaderManager`): the entry of work that no episode started into the node's
/// one total order. It is [`LeaderElectionContext.Inbound`] moved to a top-level type, because a public nested class
/// of a package-private class cannot be reached from another package (JLS 6.6.1), which the Ctx becomes at L4b.
///
/// A RECEIVER, like `EpisodeHandle`: the one grant is the first [#leaderInbound] on a context, and the context keeps no
/// accessor for it, so FSM code cannot reach `serially`, `submit` or `stop`. The grant flag is the context's own
/// `inboundClaimed`, shared with the nested receiver it replaces, so the two can never both be granted. An instance that
/// was not granted refuses every call and counts it.
///
/// Besides the three entries of the nested receiver, it carries the serial tasks that keep the Ctx's mutators out of the
/// foreign package: [#votersChanged], [#viewChanged], [#peerRemoved], [#preVoteRequest] and [#preVoteResponse]. Each one
/// is exactly the body `LeaderManager` runs inside `serially` today, made one named call.
public final class LeaderInbound {
    private final LeaderElectionContext ctx;
    private final boolean granted;

    private LeaderInbound(LeaderElectionContext ctx, boolean granted) {
        this.ctx = ctx;
        this.granted = granted;
    }

    /// The one [LeaderInbound] of `ctx`: the first claim is granted, every later one is not (the flag is shared with
    /// [`LeaderElectionContext#claimInbound`]). The builder of the context claims it before any FSM code runs, so FSM
    /// code can only ever hold a refused one.
    static LeaderInbound leaderInbound(LeaderElectionContext ctx) {
        return new LeaderInbound(ctx, ctx.inboundClaimed.compareAndSet(false, true));
    }

    /// #3587: run `task` in the node's one total order ([SerialExecutor#execute]). Foreign code can run any code in the
    /// serial order through it; that code reaches only the public surface (INV-S).
    @Contract
    public void serially(Runnable task) {
        admitted("serially", () -> ctx.serial.execute(task));
    }

    /// #3587: deliver `event` to the FSM in the node's one total order. Inside a task (a handler following up, a
    /// callback already serialized) it is dispatched at once, as part of that task; from any other thread it is
    /// queued.
    ///
    /// Every leader event, a pushed commit and every view write alike, is delivered through here, so Passive's
    /// admission check and its write are one task, atomic against every view write. Without it ("serial" dropped from
    /// `Fixed`) the model splits the admission into `P_Check` and `P_Write` (`LeaderElectionState`), and the configs
    /// `interleave`, `interleavelearns` and `interleavemono` fail; the Fixed twin `interleavefixed` passes with the
    /// same constants.
    ///
    /// ```tla LeaderAdmission:P_Push
    /// \* Passive's one admission for a pushed commit (#3581), one atomic step with the fix "serial" (#3587, #3605).
    /// \* (#3846 round 2: entered through the Inbound receiver, which the context hands out once; the step itself is
    /// \* unchanged.)
    /// P_Push(r) == /\ Fix("serial")
    ///              /\ st = "passive"
    ///              /\ PushStep(r)
    ///              /\ IF Admits(r, "push", view)
    ///                 THEN AdoptP(r) /\ suspect' = IF r[2] > adSeq THEN None ELSE suspect
    ///                 ELSE UNCHANGED <<leader, adSeq, lastAd, suspect, taken>>
    ///              /\ UNCHANGED <<st, view, vseq, kv, base, adm, env, hi, removed, cluster>>
    /// ```
    @Contract
    public void submit(ClusterFsmEvent event) {
        admitted("submit", () -> ctx.submitInOrder(event));
    }

    /// #3587: stop in order. GUARANTEE: no event reaches the FSM after the `Shutdown` task: every event submitted
    /// before the stop is handled first, then `Shutdown`, then the executor rejects every later task
    /// ([SerialExecutor#close]). It does NOT guarantee that `Shutdown` ran when this returns: called while another
    /// thread drains, it queues the `Shutdown` task and returns before that task (and every event queued ahead of it)
    /// has run ([SerialExecutor#execute] never waits). A caller that stops a collaborator right after this call may
    /// still see election steps from the events queued ahead of `Shutdown`.
    @Contract
    public void stop() {
        admitted("stop", () -> ctx.serial.execute(ctx::shutdownInOrder));
    }

    /// The voter set of the cluster changed: install it as the electorate, in order. Replaces `LeaderManager`'s
    /// `installVoters` call inside `serially`.
    @Contract
    public void votersChanged(List<NodeId> members) {
        admitted("votersChanged",
                 () -> ctx.serial.execute(() -> ctx.installVoters(members)));
    }

    /// A sequenced view change reached this node: apply it to the stored view, in order. Replaces `LeaderManager`'s
    /// `applyTopology` call.
    @Contract
    public void viewChanged(ClusterFsmEvent.TopologyChange event) {
        admitted("viewChanged",
                 () -> ctx.serial.execute(() -> ctx.applyTopology(event)));
    }

    /// The observer saw `node` fail, with no sequenced view: remove exactly that node from the stored view, in order.
    /// Replaces `LeaderManager`'s `removeFromView` call.
    @Contract
    public void peerRemoved(NodeId node) {
        admitted("peerRemoved",
                 () -> ctx.serial.execute(() -> ctx.removeFromView(node)));
    }

    /// A leader pre-vote request arrived: answer it from the pre-vote, in order (a no-op while the pre-vote is off).
    @Contract
    public void preVoteRequest(LeaderPreVoteRequest request) {
        admitted("preVoteRequest",
                 () -> ctx.serial.execute(() -> ctx.preVote()
                                                   .onPresent(preVote -> preVote.onRequest(request))));
    }

    /// A leader pre-vote response arrived: count it in the pre-vote, in order (a no-op while the pre-vote is off).
    @Contract
    public void preVoteResponse(LeaderPreVoteResponse response) {
        admitted("preVoteResponse",
                 () -> ctx.serial.execute(() -> ctx.preVote()
                                                   .onPresent(preVote -> preVote.onResponse(response))));
    }

    private void admitted(String operation, Runnable action) {
        if (granted) {
            action.run();
        } else {
            ctx.refuseInbound(operation);
        }
    }
}
