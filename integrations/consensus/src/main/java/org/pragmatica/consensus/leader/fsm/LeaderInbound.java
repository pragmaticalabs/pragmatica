/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import java.util.List;
import java.util.function.BooleanSupplier;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.net.NetworkMessage.LeaderPreVoteRequest;
import org.pragmatica.consensus.net.NetworkMessage.LeaderPreVoteResponse;
import org.pragmatica.lang.Contract;


/// #3846 S3: the node's inbound boundary (`LeaderManager`): the entry of work that no episode started into the node's
/// one total order. It replaced the public nested class of [LeaderElectionContext], which a package-private context
/// cannot hand to another package (JLS 6.6.1).
///
/// A RECEIVER, like `EpisodeHandle`: the one grant is the first [#leaderInbound] on a context, and the context keeps no
/// accessor for it, so FSM code cannot reach `serially`, `submit` or `stop`. An instance that was not granted refuses
/// every call and counts it.
///
/// Besides the three entries, it carries the calls that keep the context's mutators out of the foreign package:
/// [#votersChanged], [#viewChanged], [#peerRemoved], [#viewSequenceObserved], [#preVoteRequest] and [#preVoteResponse]. Each
/// is exactly the call `LeaderManager` makes inside its [#serially] task, made one named call: it acts AT ONCE, on the
/// draining thread, because a call queued behind the running task would reorder that task's body (the executor queues a
/// task submitted from inside a task, [SerialExecutor#execute]). Called outside a task of the node's order it is refused
/// and counted, like a call on a receiver that was not granted.
public final class LeaderInbound {
    private final LeaderElectionContext ctx;
    private final boolean granted;

    private LeaderInbound(LeaderElectionContext ctx, boolean granted) {
        this.ctx = ctx;
        this.granted = granted;
    }

    /// The one [LeaderInbound] of `ctx`: the first claim is granted, every later one is not (the claim flag is the
    /// context's `inboundClaimed`). The builder of the context claims it before any FSM code runs, so FSM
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

    /// The voter set of the cluster changed: install it as the electorate. Only inside a [#serially] task. Replaces
    /// `LeaderManager`'s `installVoters` call.
    @Contract
    public void votersChanged(List<NodeId> members) {
        inTask("votersChanged", () -> ctx.installVoters(members));
    }

    /// A sequenced view change reached this node: apply it to the stored view. Answers whether the view changed (a stale
    /// view changes nothing). Only inside a [#serially] task, refused (`false`) outside one. Replaces `LeaderManager`'s
    /// `applyTopology` call.
    public boolean viewChanged(ClusterFsmEvent.TopologyChange event) {
        return inTaskAnswer("viewChanged", () -> ctx.applyTopology(event));
    }

    /// The observer saw `node` fail, with no sequenced view: remove exactly that node from the stored view. Answers
    /// whether the view changed. Only inside a [#serially] task, refused (`false`) outside one. Replaces
    /// `LeaderManager`'s `removeFromView` call.
    public boolean peerRemoved(NodeId node) {
        return inTaskAnswer("peerRemoved", () -> ctx.removeFromView(node));
    }

    /// A pushed commit carried `viewSequence`: max-merge it into the observed view sequence. Only inside a [#serially]
    /// task. Replaces `LeaderManager`'s `observeViewSequence` call, which stays for the two states without a
    /// `LeaderCommitted` arm (Dormant, Stopped): the push boundary has always advanced their baseline.
    @Contract
    public void viewSequenceObserved(long viewSequence) {
        inTask("viewSequenceObserved", () -> ctx.observeViewSequence(viewSequence));
    }

    /// A leader pre-vote request arrived: answer it from the pre-vote (a no-op while the pre-vote is off). Only inside a
    /// [#serially] task.
    @Contract
    public void preVoteRequest(LeaderPreVoteRequest request) {
        inTask("preVoteRequest",
               () -> ctx.preVote()
                        .onPresent(preVote -> preVote.onRequest(request)));
    }

    /// A leader pre-vote response arrived: count it in the pre-vote (a no-op while the pre-vote is off). Only inside a
    /// [#serially] task.
    @Contract
    public void preVoteResponse(LeaderPreVoteResponse response) {
        inTask("preVoteResponse",
               () -> ctx.preVote()
                        .onPresent(preVote -> preVote.onResponse(response)));
    }

    private void inTask(String operation, Runnable action) {
        if (granted && ctx.serial.isConfined()) {
            action.run();
        } else {
            ctx.refuseInbound(operation);
        }
    }

    private boolean inTaskAnswer(String operation, BooleanSupplier action) {
        if (granted && ctx.serial.isConfined()) {
            return action.getAsBoolean();
        }

        ctx.refuseInbound(operation);

        return false;
    }

    private void admitted(String operation, Runnable action) {
        if (granted) {
            action.run();
        } else {
            ctx.refuseInbound(operation);
        }
    }
}
