// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import org.pragmatica.consensus.NodeId;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;

/// #3884 F1, the enforcer (ruling-3884-reconcile-self-request): `Reconcile.request` called while a pass runs throws. The one request a pass may
/// make is `Edge#request`, a method of the Edge, so no call site can pass a null licence (the overload that took an Edge is gone). FsmHarness
/// runs every FSM test through it, so every other test of this package is also a check that no pass requests without one.
///
/// Why the throw is driven directly: the one production request that a pass made with no edge (Directory#assignCore) is gone, so no
/// production input reaches the throw any more; the guard is pinned on the model flag `Reconcile#run` sets, and a real pass that reads an unchanged
/// model is pinned to queue no successor.
class ReconcileSelfRequestEnforcerTest {
    private static final long TOKEN = 0x4444L;

    static long successorsQueued(MbWorld w) {
        return w.h.effects(ClusterEffect.Enqueue.class)
                  .stream()
                  .filter(enqueue -> enqueue.input() instanceof ClusterInput.Reconcile)
                  .count();
    }

    /// Drains the mailbox and returns the reconcile requests that the PASSES in it made: the successors of a pass, apart from the requests of
    /// the inputs that queued it. A loop (a pass that requests its own successor) trips the same bound as `FsmHarness#drain`.
    static long successorsOfThePassesRun(MbWorld w) {
        var successors = 0L;
        var steps = 0;

        while (!w.h.mailbox.isEmpty()) {
            if (++steps > 20_000) {
                throw new AssertionError("the mailbox did not drain: the FSM keeps queueing work for itself");
            }

            var input = w.h.mailbox.pollFirst();
            var before = successorsQueued(w);

            w.h.step(input);
            successors += input instanceof ClusterInput.Reconcile
                          ? successorsQueued(w) - before
                          : 0;
        }

        return successors;
    }

    private static Ctx ctxOf(MbWorld w) {
        return new Ctx(w.h.settings, w.h.wallMs, w.h.monoNs);
    }

    /// The seed core's join is pending behind its receipt and the pass that NodeJoined queued has not run yet.
    private static MbWorld joinedOutsideAPass(NodeId core) {
        var w = ReconcileSelfRequestLoopTest.seedCoreAfterDirectiveRemoval(core);

        w.h.step(new ClusterInput.NodeJoined(core, w.admit(core, TOKEN)));

        return w;
    }

    // Red when: the guard is removed from Reconcile.request.
    @Test
    void aRequestInsideAPassWithoutAnEdge_throws() {
        var w = MbWorld.world(CORE_1, CORE_2, CORE_3).activate();
        var m = w.h.model();
        var ctx = ctxOf(w);

        m.reconcileQueued = false;
        m.inPass = true;

        assertThatThrownBy(() -> Reconcile.request(m, ctx)).as("a pass that requests with no Edge is refused")
                                                           .isInstanceOf(IllegalStateException.class);
        assertThat(m.reconcileQueued).as("and queues nothing").isFalse();
    }

    // Red when: the request through an Edge is refused too, or queues nothing.
    @Test
    void aRequestInsideAPassWithAnEdge_isQueued() {
        var w = MbWorld.world(CORE_1, CORE_2, CORE_3).activate();
        var m = w.h.model();
        var ctx = ctxOf(w);
        var before = PSet.<NodeId> empty(m.scans).add(CORE_1);
        var edge = Edge.left(before, PSet.<NodeId> empty(m.scans), CORE_1).unwrap();

        m.reconcileQueued = false;
        m.inPass = true;

        assertThatCode(() -> edge.request(m, ctx)).doesNotThrowAnyException();
        assertThat(m.reconcileQueued).as("the edge's request is queued").isTrue();
    }

    // Red when: run leaves the flag set (a later input's request, outside a pass, would then throw), or never sets it.
    @Test
    void aRunningPassIsInAPass_andLeavesIt() {
        var w = MbWorld.world(CORE_1, CORE_2, CORE_3).activate();

        w.h.step(new ClusterInput.Reconcile());

        assertThat(w.h.model().inPass).as("the pass is over").isFalse();
        assertThatCode(() -> Reconcile.request(w.h.model(), ctxOf(w))).as("a request outside a pass is legal").doesNotThrowAnyException();
    }

    // Red when: a pass requests its own successor (Directory.assignCore, a non-assignable id held behind its receipt).
    @Test
    void aPassThatReadsAnUnchangedModel_queuesNoSuccessor() {
        var w = joinedOutsideAPass(node("seed-core-20"));
        var before = successorsQueued(w);

        assertThatCode(() -> w.h.step(new ClusterInput.Reconcile())).as("the pass is not refused").doesNotThrowAnyException();
        assertThat(successorsQueued(w) - before).as("the pass queued no successor of its own").isZero();
    }

    // Red when: a NodeJoined input queues no pass (the request that Directory#assignCore made for a core's join now sits at the input).
    @Test
    void aSeedCoreJoinInput_queuesAPass() {
        var core = node("seed-core-22");
        var w = ReconcileSelfRequestLoopTest.seedCoreAfterDirectiveRemoval(core);
        var before = successorsQueued(w);

        w.h.step(new ClusterInput.NodeJoined(core, w.admit(core, TOKEN)));

        assertThat(successorsQueued(w) - before).as("the join input is an edge: it queues the one pass that re-derives the world").isEqualTo(1);
    }
}
