// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.Map;


/// The reconcile pass (spec C19, R-3.3.8): the level-triggered half of the FSM. Event handlers record facts and queue a
/// reconcile; the pass re-derives everything that should be true from the model. A pass runs only while the committed
/// leader names this node (R-5.7.1 (a)).
///
/// Order: (1) awaited targets, (2) intake re-drive, (2a) declared-route re-drive (#3389), (2b) strays, (2c) the activation re-derive (CF-4), (2d) the schema stall check (#2773), (3) placement, (4) drain loops, (5) community states,
/// (6) orphans, (6b) orphan targets (CF-8), (7) the departure backstop, (8) divergence, (9) completion repair, (10) garbage collection.
public sealed interface Reconcile {
    /// R-3.1.5: at most one reconcile is queued; the flag is cleared when it is handled.
    /// #3884: called while a pass runs it is refused, because a pass reading an unchanged model must not cause another pass; the one legal
    /// request from inside a pass is the one made through the [Edge] the pass took ([Edge#request(ClusterModel, Ctx)]); no overload of this method
    /// accepts an Edge, so a licensed request cannot be written with a null one.
    /// The throw is the CTO-ruled enforcer of the invariant (a violated programming contract, never a business outcome), narrowly suppressed
    /// as `SchemaPolicy` does for its own invariant: no intent annotation covers a throw.
    @SuppressWarnings("JBCT-EX-01")
    static ClusterModel request(ClusterModel m, Ctx ctx) {
        if (m.inPass) {
            throw new IllegalStateException("Reconcile.request inside Reconcile.run without an Edge: a pass must not request its own successor (#3884)");
        }

        return enqueue(m, ctx);
    }

    /// The queueing step shared by [#request(ClusterModel, Ctx)] (after its guard) and [Edge#request(ClusterModel, Ctx)] (the licence): call it from nowhere else.
    static ClusterModel enqueue(ClusterModel m, Ctx ctx) {
        if (!m.reconcileQueued) {
            m.reconcileQueued = true;
            ctx.emit(new ClusterEffect.Enqueue(new ClusterInput.Reconcile()));
        }

        return m;
    }

    /// ```tla Fsm2Leader:Tick
    /// \* Reconcile pass (Timer TICK -> Reconcile.java run): level-triggered raises (once per episode, the family set
    /// \* gates them), level-triggered closes of subjects in the family set (Failures.java closeSettled; Strays.java),
    /// \* Warnings.reconcile marks dirty (Warnings.reconcile, Reconcile.run), and the desired/observed
    /// \* reconcile derives a goal intent when the desired row is off target. Routes.sweep (Reconcile.run, #3389, #3836) re-drives the
    /// \* declared-route rows and the goal transactions that witness them (the target row, the owner's blueprint, the rows): the model
    /// \* carries them in the one goal intent gi and the one in-flight goal gInfl[n] and has no route rows, so a refused witness is a
    /// \* refused goal write, which gi re-derives. Not while suspended (Lifecycle.isSuspended).
    /// Tick(n) ==
    ///   /\ fsm[n] = "Active" /\ ~Suspended(n)   \* Reconcile.run returns at once while suspended
    ///   /\ LET raises == IF WarnOK(n) THEN {l \in LevelFam : l \in cond /\ l \notin warned[n]} ELSE {}
    ///          closes == IF WarnOK(n) THEN {s \in warned[n] : s \notin cond} ELSE {}
    ///          w == IF MUT = "noremove" THEN warned[n] \cup raises ELSE (warned[n] \cup raises) \ closes
    ///          gi == gIntent[n] \/ (GOALS /\ kvDesired # target /\ ~gInfl[n])
    ///      IN /\ Apply(n, w, rows[n], Persists \/ dirty[n], wInfl[n], gInfl[n], gi, raises \cup closes # {}, flushQ[n],
    ///                    Pub(raises, closes), Hold(n, raises, closes), lnd[n], view[n])
    ///   /\ UNCHANGED <<nvars, term, kvLeader, elected, lkPend, kv, kvDesired, target, observed, cond, fsm, inc, view, fired, net,
    ///                  settles, condBudget, faultBudget, redo>>
    /// ```
    static ClusterModel run(ClusterModel m, Ctx ctx) {
        m.reconcileQueued = false;
        m.inPass = true;
        pass(m, ctx);
        m.inPass = false;

        return m;
    }

    private static ClusterModel pass(ClusterModel m, Ctx ctx) {
        if (Lifecycle.isSuspended(m, ctx)) {
            return m;
        }

        Outbox.expire(m, ctx);
        Warnings.reconcile(m);
        Outbox.replayAwaiting(m);
        Blueprints.sweepAwaited(m, ctx);
        Blueprints.redrive(m, ctx);
        Routes.sweep(m, ctx);
        Strays.sweep(m, ctx);
        Failures.sweep(m, ctx);
        Slices.reactivate(m, ctx);
        Schemas.sweepStalls(m, ctx);
        Placement.run(m, ctx);
        Drains.resume(m, ctx);
        Communities.run(m, ctx);
        Orphans.run(m, ctx);
        Orphans.runTargets(m);
        Backstop.run(m, ctx);
        Divergence.run(m, ctx);
        Outcomes.sweep(m, ctx);
        collect(m, ctx);
        ctx.metric("aether_deployment_fsm_reconcile_passes_total", Map.of("fsm", "cluster"));

        return m;
    }

    /// Step 10: the desired keys of finished unloads, the rows of departed nodes, the ADMITTED rewrite, the stale topic rows (#1337), the
    /// stale instance rows (#3771), the pending joins.
    /// No record is removed here except a departed worker's, with its directive in its C17b (#3193; R-4.3.5 narrowed by MQ-4).
    private static ClusterModel collect(ClusterModel m, Ctx ctx) {
        m.unloadedDesired.toList()
                         .stream()
                         .sorted(Rows.PAIR_ORDER)
                         .filter(pair -> !m.observed.containsKey(pair))
                         .filter(pair -> !m.pendingGoals.containsKey(pair))
                         .forEach(pair -> Gc.removeDesired(m, pair));
        DepartureFlow.sweep(m, ctx);
        DepartureFlow.sweepStaleTopicRows(m);
        DepartureFlow.sweepStaleInstanceRows(m);
        DepartureFlow.rereadOverdue(m, ctx);

        return Joins.retryPending(m, ctx);
    }

    record unused() implements Reconcile {}
}
