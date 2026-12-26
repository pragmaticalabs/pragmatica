// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.HashSet;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.cluster.fsm2.TimerId.Kind;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureCause;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;


/// The hold (#3374): a slot held by a worker declared Dead, or found absent by the backstop (STALE), gets no new goal before the worker's
/// stop bound has passed. The verdict says only that the worker is not heard from; the worker itself runs its slices until its own fence stops it, at the latest
/// `Settings.workerStopBound` after it lost the core. A goal written earlier would run two instances of the slice side by side.
///
/// The one rule for the record (#4678), which every remover and every admission of a departed worker asks here ([#isHeld], [#mayAdmit]): while a
/// DEPARTED record of a worker that may still be running is committed, no core removes it or admits that worker until the worker's stop bound has
/// passed since the cores could first have gone silent towards it, unless the same process is back.
///
/// - A core falls silent once it has applied the record, so the bound counts from the commit this leader observed. Until then the cores still
///   contact the worker, and a departure that is taken and not committed is held without an end. At `Rebuild` a new leader cannot tell when a
///   record was committed, and waits the full bound.
/// - The clock starts once per departure, when the record turns into one that silences the cores. The same departure written again finds them
///   silent already and does not start it again, so repeated writes cannot keep a record.
/// - STALE is held like NODE_REMOVED (#4678). The backstop's own absence window does not replace the hold: a core may have pinged and
///   answered the worker all through that window, and it falls silent only once it has applied the departure record.
/// - It ends early only when the same process counts again. A join is therefore admitted during the hold only if it proves that process and the
///   worker still has its directive, without which it would be contacted again and never count. Any other join waits for the end of the hold.
/// - None for a worker that acknowledged a commanded drain (SELF_SHUTDOWN), and for a core. A worker cut off between the acknowledgement and the end of its drain may therefore still run beside its replacement,
///   until its own stop bound at the latest.
/// - A held slot counts as missing and never as active: placement, a drain's replacement and adoption leave it empty.
/// - While a node is held C17b does not run for it, so its rows, its record and its directive go after the hold, by that one remover. The
///   record keeps the cores silent to the worker until then, and the leader probes a worker for admission only once its directive is gone.
///
/// The bound holds for a worker process that runs. One paused for longer, and an instance whose goal was delivered but whose row was not
/// written before a leader change, are outside it.
///
/// The slots are held from the departure on, but placement counts only workers in the ready view, so a slot is free as soon as its worker leaves
/// that view. In the plain case this is safe: a worker stays in the ready view for `community_absence` after its last pong, which is longer
/// than the bound (`ConfigValidator`). A new governor term voids the previous governor's report at once. If a worker is cut off and its
/// community then gets a new governor that never heard it, its slot is refilled before any departure, and two instances can run side by side
/// until the worker's stop bound, for up to about 10 s at the defaults.
public sealed interface Holds {
    /// The slots of one departed worker. The entry outlives the bound until the departure is over: it is evidence that the id is a worker's.
    record Hold(long sinceMono, long token, Set<Artifact> artifacts) {
        static Hold hold(long sinceMono, long token, Set<Artifact> artifacts) {
            return new Hold(sinceMono, token, Set.copyOf(artifacts));
        }
    }

    /// The departure of `node` is taken with `cause`. Runs before its goals are dropped: they name its slots. A node that departs again adds
    /// the slots it is still held for, and waits the full bound.
    static ClusterModel take(ClusterModel m, Ctx ctx, NodeId node, Option<DepartureCause> cause) {
        return isDeclaredDead(m, node, cause)
               ? hold(m, ctx, node)
               : m;
    }

    /// A departure record committed over `previous`. The first one that silences the cores starts the clock, over the entry the decision took if
    /// there is one; a predecessor's, landing after `Rebuild`, has none. Runs while the departure is still `departing`: that keeps its entry held.
    static ClusterModel onRecord(ClusterModel m,
                                 Ctx ctx,
                                 NodeId node,
                                 Option<NodeDepartureValue> previous,
                                 NodeDepartureValue record) {
        if (m.departureHolds.containsKey(node) && (!silencesCores(record) || previous.map(Holds::silencesCores)
                                                                                     .or(false))) {
            return m;
        }

        return held(m, ctx, node).fold(() -> take(m, ctx, node, record.cause()),
                                       hold -> start(m, ctx, node, hold.token(), hold.artifacts()));
    }

    /// The records for which a core neither pings nor answers the worker (`DepartedWorkerGate` in `aether/node`).
    private static boolean silencesCores(NodeDepartureValue record) {
        return Departures.isDeparted(record) && record.cause()
                                                      .filter(DepartureCause.SELF_SHUTDOWN::equals)
                                                      .isEmpty();
    }

    /// The departures recorded before this leader's `Rebuild`: it cannot tell when they were taken, so it waits the full bound.
    static ClusterModel atRebuild(ClusterModel m, Ctx ctx) {
        m.departed.toList().stream().sorted().forEach(node -> inherit(m, ctx, node));

        return m;
    }

    private static ClusterModel inherit(ClusterModel m, Ctx ctx, NodeId node) {
        return m.records.get(node)
                        .map(record -> take(m,
                                            ctx,
                                            node,
                                            record.cause()))
                        .or(m);
    }

    private static ClusterModel hold(ClusterModel m, Ctx ctx, NodeId node) {
        return start(m, ctx, node, leavingToken(m, node), slots(m, ctx, node));
    }

    private static ClusterModel start(ClusterModel m, Ctx ctx, NodeId node, long token, Set<Artifact> artifacts) {
        m.departureHolds = m.departureHolds.put(node,
                                                Hold.hold(ctx.monoNs(), token, artifacts));

        return Lifecycle.schedule(m,
                                  ctx,
                                  TimerId.timerId(Kind.RECONCILE, "departure-hold:" + node.id()),
                                  ctx.settings().workerStopBound().millis() + 1);
    }

    private static boolean isDeclaredDead(ClusterModel m, NodeId node, Option<DepartureCause> cause) {
        return switch (cause.or(DepartureCause.NODE_REMOVED)) {
            case SELF_SHUTDOWN -> false;
            case WORKER_LEAVE -> true;
            case NODE_REMOVED, STALE, UNKNOWN -> DepartureFlow.isWorkerByRole(m, node);
        };
    }

    /// The token of the process that leaves: its record's when known, else the admission's. A new leader may know the token from the record only.
    private static long leavingToken(ClusterModel m, NodeId node) {
        return m.records.get(node)
                        .map(record -> record.process()
                                             .bootToken())
                        .filter(token -> token != 0L)
                        .or(() -> tokenOf(m, node));
    }

    private static long tokenOf(ClusterModel m, NodeId node) {
        return m.admissions.get(node)
                           .map(Admission::token)
                           .or(0L);
    }

    private static Set<Artifact> slots(ClusterModel m, Ctx ctx, NodeId node) {
        var slots = Stream.of(m.desiredByNode, m.pendingByNode, m.observedByNode)
                          .flatMap(index -> Idx.members(index, node)
                                               .toList()
                                               .stream())
                          .filter(artifact -> isSlot(m,
                                                     SlicePair.slicePair(node, artifact)))
                          .collect(Collectors.toCollection(HashSet::new));

        held(m, ctx, node).onPresent(previous -> slots.addAll(previous.artifacts()));

        return slots;
    }

    /// The pair wants an instance, or it has a live row and no goal. One whose goal is UNLOADED was given up before the departure.
    private static boolean isSlot(ClusterModel m, SlicePair pair) {
        return Rows.wantsInstance(m, pair) || (m.effectiveGoal(pair)
                                                .isEmpty() && Rows.current(m, pair)
                                                                  .map(row -> Rows.isLive(row.state()))
                                                                  .or(false));
    }

    private static Option<Hold> held(ClusterModel m, Ctx ctx, NodeId node) {
        return m.departureHolds.get(node)
                               .filter(hold -> isRunning(m, ctx, node, hold));
    }

    /// Until the departure is committed and the bound has passed since, unless the same process is back: a worker that counts again with the token
    /// it left with runs its own slots.
    private static boolean isRunning(ClusterModel m, Ctx ctx, NodeId node, Hold hold) {
        return (m.departing.containsKey(node) || isBeforeTheBound(ctx, hold)) && !isSameProcessBack(m, node, hold);
    }

    private static boolean isBeforeTheBound(Ctx ctx, Hold hold) {
        return ctx.monoNs() - hold.sinceMono() < ctx.settings()
                                                    .workerStopBound()
                                                    .nanos();
    }

    private static boolean isSameProcessBack(ClusterModel m, NodeId node, Hold hold) {
        return hold.token() != 0L
               && hold.token() == tokenOf(m, node)
               && Rows.counts(m, node);
    }

    static boolean isHeld(ClusterModel m, Ctx ctx, NodeId node) {
        return held(m, ctx, node).isPresent();
    }

    /// Whether a worker's join as `admission` may be admitted now: not during the hold, unless it is the process that left and can count again.
    static boolean mayAdmit(ClusterModel m, Ctx ctx, NodeId node, Admission admission) {
        return held(m, ctx, node).map(hold -> isReturning(m, node, hold, admission))
                   .or(true);
    }

    private static boolean isReturning(ClusterModel m, NodeId node, Hold hold, Admission admission) {
        return hold.token() != 0L
               && hold.token() == admission.token()
               && Rows.recordedWorker(m, node);
    }

    /// How many slots of `artifact` no goal may fill now.
    static int heldSlots(ClusterModel m, Ctx ctx, Artifact artifact) {
        return (int) m.departureHolds.keys()
                                     .stream()
                                     .filter(node -> holds(m, ctx, node, artifact))
                                     .count();
    }

    /// Whether the slot of `artifact` on `node` is one of them.
    static boolean holds(ClusterModel m, Ctx ctx, NodeId node, Artifact artifact) {
        return held(m, ctx, node).filter(hold -> hold.artifacts()
                                                     .contains(artifact))
                   .isPresent();
    }

    /// Drops the entries that no longer say anything: the hold is over and the node is neither departed nor departing.
    static ClusterModel prune(ClusterModel m, Ctx ctx) {
        m.departureHolds.keys()
                        .stream()
                        .filter(node -> isOver(m, ctx, node))
                        .toList()
                        .forEach(node -> m.departureHolds = m.departureHolds.remove(node));

        return m;
    }

    private static boolean isOver(ClusterModel m, Ctx ctx, NodeId node) {
        return ! m.departed.contains(node)
               && !m.departing.containsKey(node)
               && !isHeld(m, ctx, node);
    }

    record unused() implements Holds {}
}
