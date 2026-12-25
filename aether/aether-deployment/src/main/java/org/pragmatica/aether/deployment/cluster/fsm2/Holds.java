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
/// - It starts when this leader takes the departure, and at `Rebuild` for the departures it finds recorded: a new leader waits the full bound.
/// - STALE is held like NODE_REMOVED (#4678). The backstop's own absence window does not replace the hold: a core may have pinged and
///   answered the worker all through that window, and it falls silent only once it has applied the departure record.
/// - It ends early only when the same process counts again.
/// - None for a worker that acknowledged a commanded drain (SELF_SHUTDOWN), and for a core. A worker cut off between the acknowledgement and the end of its drain may therefore still run beside its replacement,
///   until its own stop bound at the latest.
/// - A held slot counts as missing and never as active: placement, a drain's replacement and adoption leave it empty.
/// - While a node is held C17b does not run for it, so its rows, its record and its directive go after the hold, by that one remover. The
///   record keeps the cores silent to the worker until then, and the leader probes a worker for admission only once its directive is gone.
///
/// The bound holds for a worker process that runs. One paused for longer, and an instance whose goal was delivered but whose row was not
/// written before a leader change, are outside it.
///
/// The hold starts at the departure, but placement counts only workers in the ready view, so a slot is free as soon as its worker leaves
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

    /// A committed departure record this leader did not write (its predecessor's, landing after `Rebuild`) starts the hold; for its own the
    /// entry is there since the decision, and a late commit does not start it again.
    static ClusterModel onRecord(ClusterModel m, Ctx ctx, NodeId node, NodeDepartureValue record) {
        return m.departureHolds.containsKey(node)
               ? m
               : take(m, ctx, node, record.cause());
    }

    /// The departures recorded before this leader's `Rebuild`: it cannot tell when they were taken, so it waits the full bound.
    static ClusterModel atRebuild(ClusterModel m, Ctx ctx) {
        m.departed.toList().stream().sorted().forEach(node -> inherit(m, ctx, node));

        return m;
    }

    private static ClusterModel inherit(ClusterModel m, Ctx ctx, NodeId node) {
        return m.records.get(node)
                        .map(record -> onRecord(m, ctx, node, record))
                        .or(m);
    }

    private static ClusterModel hold(ClusterModel m, Ctx ctx, NodeId node) {
        var bound = ctx.settings().workerStopBound();

        m.departureHolds = m.departureHolds.put(node,
                                                Hold.hold(ctx.monoNs(), tokenOf(m, node), slots(m, ctx, node)));

        return Lifecycle.schedule(m,
                                  ctx,
                                  TimerId.timerId(Kind.RECONCILE, "departure-hold:" + node.id()),
                                  bound.millis() + 1);
    }

    private static boolean isDeclaredDead(ClusterModel m, NodeId node, Option<DepartureCause> cause) {
        return switch (cause.or(DepartureCause.NODE_REMOVED)) {
            case SELF_SHUTDOWN -> false;
            case WORKER_LEAVE -> true;
            case NODE_REMOVED, STALE, UNKNOWN -> DepartureFlow.isWorkerByRole(m, node);
        };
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

    /// Before the bound, unless the same process is back: a worker that counts again with the token it left with runs its own slots.
    private static boolean isRunning(ClusterModel m, Ctx ctx, NodeId node, Hold hold) {
        return ctx.monoNs() - hold.sinceMono() < ctx.settings()
                                                    .workerStopBound()
                                                    .nanos() && !isSameProcessBack(m, node, hold);
    }

    private static boolean isSameProcessBack(ClusterModel m, NodeId node, Hold hold) {
        return hold.token() != 0L
               && hold.token() == tokenOf(m, node)
               && Rows.counts(m, node);
    }

    static boolean isHeld(ClusterModel m, Ctx ctx, NodeId node) {
        return held(m, ctx, node).isPresent();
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

    /// Drops the entries that no longer say anything: the bound has passed and the node is neither departed nor departing.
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
