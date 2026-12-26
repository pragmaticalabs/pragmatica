// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.KvPut;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.Snapshot;
import org.pragmatica.aether.deployment.membership.committed.Input;
import org.pragmatica.aether.deployment.membership.committed.NodePhase;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureCause;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.aether.slice.kvstore.SliceOwnership;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.aether.deployment.cluster.fsm2.TimerId.Kind;
import org.pragmatica.cluster.state.kvstore.LeaderValue;


/// The Active entry and the housekeeping that belongs to no single key family: `Rebuild` (C1), the leader mirror and the
/// witness exit (3.2, C23), the seam refresh (C11e) and the timers (C21).
public sealed interface Lifecycle {
    // -- Rebuild (C1) ----------------------------------------------------------------------------------------------
    /// Build every index from the committed mirror, once (R-3.3.1, R-7.3.1: the only full scan). `absentSince` and
    /// `announcementSeenAt` start **empty** (R-2.14c, R-2.15), `joined` starts **empty** (R-2.11, D-4 (ii): the seed never
    /// supersedes a committed DEPARTED) and then holds this node only, unless it is draining ([Liveness#joinSelf]), `inherited` is seeded from the snapshot's non-STALE DEPARTED records (H-1), and
    /// `incarnationStart` is taken from the monotonic clock. The `coreView` of the snapshot only starts the liveness clocks
    /// (R-2.11 (b)). Then schedule the two timers (NT-07) and the leader's quorum heartbeat (lane L7h) and queue the first reconcile; strays, intake re-drive and departed rows are
    /// handled by that reconcile. `inherit` seeds the family state from the committed rows (#3274, rule O); a family warning the rebuild
    /// raises after it is announced when the WARNINGS row recording it commits (`Warnings.accepted`), as a step's is.
    ///
    /// ```tla Fsm2Leader:Activate
    /// \* CI-1 Activate, then Rebuild(Snapshot) in the same dispatch: ClusterFsm.java; Lifecycle.java:65.
    /// \* The snapshot's leader value is the committed one (m.leader = snapshot.leader()), so a node elected before its
    /// \* LeaderKey commits activates suspended.
    /// \* code, pre3085: rows from the snapshot (Indexer), Warnings.inherit (Warnings.java:361) seeds the family
    /// \* sets with the open rows and marks dirty (#3274: inherit is rule O over the snapshot). The marker replay (`rp`) is a #3175
    /// \* leftover: no mode sets a marker, so it publishes nothing, and mutant "noreplay" changes no state a code-mode property
    /// \* reads (its row is removed). Mutant "noinherit": family sets start empty. pre2834: Lifecycle.rebuild has no inherit; family
    /// \* sets start empty.
    /// Activate(n) ==
    ///   /\ fsm[n] = "Dormant" /\ (elected = n \/ MUT = "twoleaders")   \* the mutant names the node itself as leader, whatever is committed
    ///   /\ LET w == IF Persists /\ MUT # "noinherit" THEN OpenOf(kv) ELSE {}
    ///          rp == MODE = "code" /\ MUT \notin {"noinherit", "noreplay"}
    ///      IN /\ fsm' = [fsm EXCEPT ![n] = "Active"]
    ///         /\ inc' = [inc EXCEPT ![n] = inc[n] + 1]
    ///         /\ view' = [view EXCEPT ![n] = IF MUT = "twoleaders" THEN <<n, term>> ELSE Current]
    ///         /\ warned' = [warned EXCEPT ![n] = w]
    ///         /\ rows' = [rows EXCEPT ![n] = IF Persists THEN kv ELSE NoRows]
    ///         /\ dirty' = [dirty EXCEPT ![n] = Persists]
    ///         /\ flushQ' = [flushQ EXCEPT ![n] = FALSE]
    ///         /\ wInfl' = [wInfl EXCEPT ![n] = FALSE]
    ///         /\ gInfl' = [gInfl EXCEPT ![n] = FALSE]
    ///         /\ gIntent' = [gIntent EXCEPT ![n] = FALSE]
    ///         /\ fired' = [fired EXCEPT ![n] = {}]
    ///         /\ held' = [held EXCEPT ![n] = <<>>]
    ///         /\ lnd' = [lnd EXCEPT ![n] = 0]
    ///         /\ redo' = [redo EXCEPT ![n] = {}]
    ///         /\ pend' = [pend EXCEPT ![n] = FALSE]   \* the snapshot is the committed set: no put is pending
    ///         /\ closedOff' = [closedOff EXCEPT ![n] = {}]
    ///         /\ shown' = IF rp THEN Pubd(shown, ReplaySeq(Subjects, kv)) ELSE shown
    ///   /\ UNCHANGED <<notes, ovars, trans, ncommit, kvW, term, kvLeader, elected, lkPend, kv, kvDesired, target, observed, cond, net, settles, condBudget,
    ///                  faultBudget>>
    /// ```
    static ClusterModel rebuild(Ctx ctx, long incarnation, Snapshot snapshot) {
        var m = new ClusterModel();

        m.incarnation = incarnation;
        m.incarnationStart = ctx.monoNs();
        m.leader = snapshot.leader();
        m.seams = snapshot.seams();
        snapshot.admissions().forEach((node, admission) -> m.admissions = m.admissions.put(node, admission));
        index(m, ctx, snapshot.entries());
        m.membership = m.membership.withLeader(snapshot.leader());
        Warnings.inherit(m, ctx);
        Blueprints.warnRefusedApplies(m, ctx);
        m.inherited = inheritedAtRebuild(m);
        Holds.atRebuild(m, ctx);
        m.announcementSeenAt = PMap.empty(m.scans);
        m.absentSince = PMap.empty(m.scans);
        Liveness.refresh(m, ctx);
        Liveness.joinSelf(m, ctx);
        logActivation(m, ctx);
        m.auditDue = true;
        schedule(m,
                 ctx,
                 TimerId.timerId(Kind.POST_ACTIVATION),
                 ctx.settings().timing().postActivation());
        schedule(m,
                 ctx,
                 TimerId.timerId(Kind.TICK),
                 ctx.settings().timing().tick());
        armJoinTimeouts(m, ctx);
        schedule(m,
                 ctx,
                 TimerId.timerId(Kind.HEARTBEAT),
                 ctx.settings().timing().heartbeatInterval());
        Schemas.resumeMigrations(m, ctx);
        Slices.activateLoadedAtRebuild(m, ctx);
        // C-W1-GENESIS (#4268): every activation attempts membership genesis (fairness, GenesisEventuallyCommits).
        MembershipSlice.attemptGenesis(m, ctx);
        Reconcile.request(m, ctx);

        return Warnings.clean(m, ctx);
    }

    /// The blueprints come last: whether one may own its slices is read from the targets, the applies and the outcomes. All their records are
    /// indexed before the first is admitted, and they are admitted in the order they were published, so the answer is that of the live publish
    /// and not of the order they are read in.
    private static ClusterModel index(ClusterModel m, Ctx ctx, List<KvPut> entries) {
        entries.stream()
               .filter(entry -> !(entry.key() instanceof AppBlueprintKey))
               .forEach(entry -> Indexer.indexPut(m,
                                                  ctx,
                                                  entry.key(),
                                                  entry.value()));
        var blueprints = entries.stream()
                                .map(KvPut::value)
                                .filter(AppBlueprintValue.class::isInstance)
                                .map(AppBlueprintValue.class::cast)
                                .sorted(SliceOwnership.PUBLISH_ORDER)
                                .toList();

        blueprints.forEach(value -> Indexer.indexRefused(m,
                                                         value.blueprint().id(),
                                                         value));
        blueprints.forEach(value -> Blueprints.admit(m,
                                                     value.blueprint().id(),
                                                     value));

        return m;
    }

    /// #4509: the views an activation starts from, one line per `Rebuild`: a core that is counted but departed waits for its join.
    @Contract
    private static void logActivation(ClusterModel m, Ctx ctx) {
        ctx.emit(new ClusterEffect.Log("cluster FSM activated, incarnation " + m.incarnation
                                      + ": counted cores " + ids(m.seams.countedCores())
                                      + ", ready " + m.seams.ready().map(Lifecycle::ids).or("unknown")
                                      + ", departed " + ids(m.departed.toList())
                                      + ", joined " + ids(m.joined.toList())));
    }

    private static String ids(Collection<NodeId> nodes) {
        return nodes.stream()
                    .map(NodeId::id)
                    .sorted()
                    .toList()
                    .toString();
    }

    /// C17r (#2937): one synthesised removal input per id in local membership's current DEAD set, `NodeRemoved` for a core and
    /// `WorkerLeave` for a worker, in id order (a deterministic `Rebuild`). The FSM applies them right after `Rebuild`, before
    /// the inputs held while rebuilding, so each counts as a removal input processed after `Rebuild` (W4, R-2.11). They run C17
    /// unchanged: its guard (n not in `departed` or `departing`) refuses a node already recorded, and the R-4.3.0 fence refuses
    /// a re-admission that commits first. A verdict this node never reached is left to C9-C11. Draft 8.1a guard (NT-169): only
    /// an id with residue in the rebuilt model is synthesised, because membership keeps DEAD ids forever while R-4.3.3 removes
    /// the DEPARTED record with the last residue; a ghost id would otherwise get a fresh DEPARTED on every `Rebuild`.
    /// A node whose committed membership record says it departed is removed the same way, under the same residue guard.
    static List<ClusterInput> removalsAtRebuild(ClusterModel m, Snapshot snapshot) {
        return Stream.of(synthesised(m,
                                     snapshot.dead().cores(),
                                     ClusterInput.NodeRemoved::new),
                         synthesised(m,
                                     snapshot.dead().workers(),
                                     ClusterInput.WorkerLeave::new),
                         synthesised(m,
                                     m.membership.departedNodes(),
                                     ClusterInput.NodeRemoved::new))
                     .flatMap(Function.identity())
                     .toList();
    }

    private static Stream<ClusterInput> synthesised(ClusterModel m,
                                                    Set<NodeId> nodes,
                                                    Function<NodeId, ClusterInput> removal) {
        return nodes.stream()
                    .filter(node -> hasResidue(m, node))
                    .sorted(Comparator.comparing(NodeId::id))
                    .map(removal);
    }

    /// C17r residue (draft 8.1a): a committed `NodeDepartureKey(n)` record, a directive, a directive receipt (#3828, G3: a worker whose
    /// directive was removed and whose rows are gone is still owed a DEPARTED record, which C17b retires with the receipt), or desired or
    /// observed rows.
    static boolean hasResidue(ClusterModel m, NodeId node) {
        return m.records.containsKey(node) || m.directives.containsKey(node) || m.desiredByNode.containsKey(node) || m.observedByNode.containsKey(node) || m.receipts.containsKey(node);
    }

    /// H-1: C11f's non-STALE extension applies to the DEPARTED records that were already committed when this leader rebuilt.
    private static PSet<NodeId> inheritedAtRebuild(ClusterModel m) {
        var inherited = PSet.<NodeId> empty(m.scans);

        for (var entry : m.records.entries()) {
            if (Departures.isDeparted(entry.getValue()) && !isStale(entry.getValue())) {
                inherited = inherited.add(entry.getKey());
            }
        }

        return inherited;
    }

    private static boolean isStale(NodeDepartureValue record) {
        return record.cause()
                     .map(DepartureCause.STALE::equals)
                     .or(false);
    }

    // -- the leader mirror and the witness (3.2, R-5.7.1 (a), C23) ---------------------------------------------------
    /// CI-16. Naming this node after a stretch of not naming it: resume, re-deriving the intents that were dropped.
    /// Naming another node: stay suspended (the CI-1 `Deactivate` follows). While suspended nothing is submitted.
    ///
    /// ```tla Fsm2Leader:SeeLeader
    /// \* CI-16 LeaderChange input: Lifecycle.java:164 onLeader (a resume requests a reconcile; Tick models
    /// \* it). The step ends in Apply; nothing is held in any mode, so a resume publishes nothing (#3274: no publish step).
    /// \* Log order: the node has taken the notification of every row committed before the LeaderKey (rows = kv).
    /// SeeLeader(n) ==
    ///   /\ fsm[n] = "Active" /\ view[n] # Current
    ///   /\ rows[n] = kv
    ///   /\ view' = [view EXCEPT ![n] = Current]
    ///   /\ Apply(n, warned[n], rows[n], dirty[n], wInfl[n], gInfl[n], gIntent[n], FALSE, flushQ[n], shown, held[n], lnd[n],
    ///            Current)
    ///   /\ UNCHANGED <<nvars, term, kvLeader, elected, lkPend, kv, kvDesired, target, observed, cond, fsm, inc, fired, net,
    ///                  settles, condBudget, faultBudget, redo>>
    /// ```
    static ClusterModel onLeader(ClusterModel m, Ctx ctx, LeaderValue value) {
        var wasSuspended = isSuspended(m, ctx);

        m.leader = Option.some(value);
        m.membership = m.membership.withLeader(m.leader);
        // C-W1-GENESIS (#4268): a leader change is an activation of the membership step; genesis is attempted again.
        MembershipSlice.attemptGenesis(m, ctx);
        if (wasSuspended && !isSuspended(m, ctx)) {
            Schemas.resetStalledMigrations(m, ctx);
            Schemas.announceWithheld(m, ctx);
            Deadlines.rearm(m);
            m.joinWarningsDue = true;
            Reconcile.request(m, ctx);
        }

        return m;
    }

    /// The interpreter's self-check found the committed leader does not name this node (R-5.7.1 (a)).
    static ClusterModel onWitnessStale(ClusterModel m) {
        m.leader = Option.none();

        return m;
    }

    /// R-5.7.1 (a): the FSM submits only while the committed leader value names this node.
    static boolean isSuspended(ClusterModel m, Ctx ctx) {
        return ! m.leader.map(value -> value.leader()
                                            .equals(ctx.self()))
                         .or(false);
    }

    // -- seams (CI-15, CI-15c, C11e) -------------------------------------------------------------------------------
    /// A fresh sample of the read seams. The counting set may have changed, and so may every absence judgment.
    static ClusterModel onSeams(ClusterModel m, Ctx ctx, Seams seams) {
        var before = m.seams;

        m.seams = seams;
        m.sampledAfterRebuild = true;
        // C-W1-GENESIS (#4268): a refreshed sample may carry the installed Rabia roster or the last boot token genesis waits for.
        MembershipSlice.attemptGenesis(m, ctx);
        Liveness.refresh(m, ctx);
        Absence.refreshAll(m, ctx);
        if (!before.countedCores().equals(seams.countedCores()) || !before.ready().equals(seams.ready()) || !before.draining()
                                                                                                                   .equals(seams.draining())) {
            Reconcile.request(m, ctx);
        }

        return m;
    }

    // -- timers (C21) ----------------------------------------------------------------------------------------------
    /// Arm a timer of this incarnation (the interpreter's injected scheduler fires it back).
    static ClusterModel schedule(ClusterModel m, Ctx ctx, TimerId timer, long delayMs) {
        m.timers = m.timers.add(timer);
        ctx.emit(new ClusterEffect.Schedule(timer, m.incarnation, delayMs));

        return m;
    }

    static ClusterModel cancel(ClusterModel m, Ctx ctx, TimerId timer) {
        if (m.timers.contains(timer)) {
            m.timers = m.timers.remove(timer);
            ctx.emit(new ClusterEffect.Cancel(timer));
        }

        return m;
    }

    static ClusterModel onTimer(ClusterModel m, Ctx ctx, TimerId timer) {
        m.timers = m.timers.remove(timer);

        return switch (timer.kind()) {
            case TICK -> tick(m, ctx);
            case POST_ACTIVATION -> Reconcile.request(m, ctx);
            case RECONCILE -> Reconcile.request(Failures.dropElapsedDelays(m, ctx), ctx);
            case DEPARTING_REREAD -> DepartureFlow.reread(m, ctx, timer.subject());
            case DRAIN_STEP -> Drains.step(m, ctx, timer.subject());
            case JOIN_TIMEOUT -> joinTimedOut(m, ctx, timer.subject());
            case HEARTBEAT -> heartbeat(m, ctx);
        };
    }

    /// Lane L7c (C-L5A-1): arms `node`'s `join_timeout` while its committed record is `ADMITTED`, due at the record's
    /// `phaseEnteredAtMs + join_timeout` (membership spec 7.2.1, row `ADMITTED -> DEPARTED`); a deadline already past fires at
    /// once. Called on every committed put of the record; at `Rebuild` every committed record is armed the same way, but no
    /// sooner than 2 x `nodeReadyResend` ([#armJoinTimeouts]): a new leader inherits no timer, so it re-arms each admitted record
    /// from what the KV holds. Arming replaces the node's live timer
    /// (`FsmTimers.schedule`), so a newer admitted life is timed from its own `phaseEnteredAtMs`. A record in any other phase
    /// arms nothing; a timer it left armed fires into the step, which departs only an `ADMITTED` record.
    static ClusterModel armJoinTimeout(ClusterModel m, Ctx ctx, NodeId node) {
        return armJoinTimeoutAtLeast(m, ctx, node, 0L);
    }

    /// `Rebuild`'s arming: every committed record, in id order (a deterministic `Rebuild`), each at least 2 x `nodeReadyResend` out.
    /// Ruling C-4275-REBUILD-FLOOR option (b): "At Rebuild only, arm JOIN_TIMEOUT at max(deadline - now, 2 x nodeReadyResend). The
    /// first arm at ADMITTED is unchanged, and the model is unchanged (the floor refines within it)." Why: the deadline was stamped
    /// by the committing leader's wall clock, so a new leader whose clock runs ahead would otherwise depart a joiner at once, before
    /// its next `NodeReady` can arrive (v4275a F1), and in W1 that departure is permanent for the NodeId (v4275a F2).
    private static ClusterModel armJoinTimeouts(ClusterModel m, Ctx ctx) {
        var floor = 2 * ctx.settings().timing().nodeReadyResend();

        m.membership.committed()
                    .keySet()
                    .stream()
                    .sorted(Comparator.comparing(NodeId::id))
                    .forEach(node -> armJoinTimeoutAtLeast(m, ctx, node, floor));

        return m;
    }

    /// Arms `node`'s `join_timeout` at its deadline, or `floorMs` from now when the deadline is nearer: 0 on a put, the
    /// C-4275-REBUILD-FLOOR floor at `Rebuild`.
    private static ClusterModel armJoinTimeoutAtLeast(ClusterModel m, Ctx ctx, NodeId node, long floorMs) {
        return joinDeadline(m, ctx, node).map(deadline -> schedule(m,
                                                                   ctx,
                                                                   TimerId.timerId(Kind.JOIN_TIMEOUT,
                                                                                   node.id()),
                                                                   Math.max(floorMs,
                                                                            deadline - ctx.nowMs())))
                           .or(m);
    }

    /// `phaseEnteredAtMs + join_timeout` of `node`'s committed record when its projection is `ADMITTED`; none otherwise (no
    /// record, an unprojectable one, or another phase).
    private static Option<Long> joinDeadline(ClusterModel m, Ctx ctx, NodeId node) {
        return m.membership.state()
                           .recordOf(node)
                           .filter(record -> record.phase() == NodePhase.ADMITTED)
                           .flatMap(_ -> m.membership.committed(node))
                           .map(value -> value.phaseEnteredAtMs() + ctx.settings()
                                                                       .timing()
                                                                       .joinTimeout());
    }

    /// Lane L7h (ruling C-L9-1): the leader's quorum heartbeat interval elapsed. The membership step commits the next
    /// `QuorumHeartbeatKey` slot over the committed voters when the leader is ready, and nothing otherwise; the timer is
    /// armed again either way, so the heartbeat runs for the whole activation (membership N-3, A-3).
    private static ClusterModel heartbeat(ClusterModel m, Ctx ctx) {
        schedule(m,
                 ctx,
                 TimerId.timerId(Kind.HEARTBEAT),
                 ctx.settings().timing().heartbeatInterval());

        return MembershipSlice.onInput(m, ctx, Input.HeartbeatTick.heartbeatTick());
    }

    /// Lane L5a: `join_timeout` fired for the node the timer names; the membership step decides (`ADMITTED` only). Lane L7c
    /// arms the timer ([#armJoinTimeout]).
    // Design-out: the timer's subject is written from a `NodeId`'s own id, so the parse cannot fail; an unparsable subject names no
    // node, and a timeout for no node changes nothing. Mechanism: `TimerId.timerId(JOIN_TIMEOUT, node.id())` is the only naming.
    private static ClusterModel joinTimedOut(ClusterModel m, Ctx ctx, String subject) {
        return NodeId.nodeId(subject).fold(_ -> m,
                                           node -> MembershipSlice.onInput(m, ctx, Input.JoinTimeout.joinTimeout(node)));
    }

    /// The 30 s tick: sample-driven work (completion repair, record GC, pending joins) rides the reconcile it queues; the
    /// commanded drains are sent again ([DrainCommands]); membership genesis is attempted again.
    private static ClusterModel tick(ClusterModel m, Ctx ctx) {
        m.tickCount = m.tickCount + 1;
        m.joinWarningsDue = true;
        Liveness.refresh(m, ctx);
        m.auditDue = m.auditDue || m.tickCount % Orphans.AUDIT_EVERY_TICKS == 0;
        schedule(m,
                 ctx,
                 TimerId.timerId(Kind.TICK),
                 ctx.settings().timing().tick());
        // C-W1-GENESIS (#4268): the tick re-attempts membership genesis (fairness, GenesisEventuallyCommits; the leader heartbeat timer of
        // lane L7h is not wired yet, so this 30 s tick is the leader's periodic attempt).
        // STAND-IN for the L7h heartbeat timer (PR #4271): whichever of #4271 and #4272 lands second moves this retry onto that tick.
        MembershipSlice.attemptGenesis(m, ctx);
        // Lane L6b (C-L6B-1): the tick is the DrainCommand retry interval; a dropped send is repeated here.
        return Reconcile.request(DrainCommands.send(m, ctx), ctx);
    }

    record unused() implements Lifecycle {}
}
