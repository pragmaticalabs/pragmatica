// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.Comparator;
import java.util.List;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.PlacementPolicy;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.GoalMode;
import org.pragmatica.aether.deployment.cluster.fsm2.TimerId.Kind;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;


/// Drain evictions (C18, reconcile step 4, B-060, B-072): a draining node's instances are replaced elsewhere, one at a time.
///
/// For the first instance on the node, a replacement is placed on the least-loaded eligible node that does not hold the
/// artifact; the original gets goal UNLOADED (NT-41) once the ACTIVE instances elsewhere reach the desired count (for the old version of a
/// rollout: the count it has, `heldOld`), or the number of eligible nodes, ready or not, when that is smaller. Once the loop has run for
/// `drainTimeout`, one ACTIVE instance elsewhere is enough, so a node that never becomes ready does not hold the drain. The loop steps every
/// `drainStep` (2 s) until the node holds nothing, and is abandoned when the node is no longer draining. A drain report
/// that repeats while the loop runs starts nothing new (the loop is a set member).
public sealed interface Drains {
    static ClusterModel onDraining(ClusterModel m, Ctx ctx, NodeId node) {
        return start(m, ctx, node);
    }

    /// Step 4: abandon loops of nodes that stopped draining; start (or resume) one for every draining node without a loop.
    static ClusterModel resume(ClusterModel m, Ctx ctx) {
        m.drainLoops.toList()
                    .stream()
                    .filter(node -> !m.seams.draining()
                                            .contains(node))
                    .forEach(node -> abandon(m, ctx, node));
        m.seams.draining().stream().sorted().forEach(node -> start(m, ctx, node));

        return m;
    }

    private static ClusterModel start(ClusterModel m, Ctx ctx, NodeId node) {
        if (m.drainLoops.contains(node) || !m.seams.draining().contains(node)) {
            return m;
        }

        m.drainLoops = m.drainLoops.add(node);
        m.drainStarted = m.drainStarted.put(node, ctx.nowMs());

        return advance(m, ctx, node);
    }

    private static ClusterModel abandon(ClusterModel m, Ctx ctx, NodeId node) {
        return Lifecycle.cancel(endLoop(m, node), ctx, timer(node));
    }

    private static ClusterModel endLoop(ClusterModel m, NodeId node) {
        m.drainLoops = m.drainLoops.remove(node);
        m.drainStarted = m.drainStarted.remove(node);
        m.drainReplacements.keys()
                           .stream()
                           .filter(original -> original.node()
                                                       .equals(node))
                           .forEach(original -> m.drainReplacements = m.drainReplacements.remove(original));

        return m;
    }

    private static TimerId timer(NodeId node) {
        return TimerId.timerId(Kind.DRAIN_STEP, node.id());
    }

    static ClusterModel step(ClusterModel m, Ctx ctx, String subject) {
        var node = new NodeId(subject);

        return m.drainLoops.contains(node)
               ? advance(m, ctx, node)
               : m;
    }

    /// One step of the loop for `node`.
    private static ClusterModel advance(ClusterModel m, Ctx ctx, NodeId node) {
        if (!m.seams.draining().contains(node)) {
            return abandon(m, ctx, node);
        }

        var held = heldBy(m, node);

        if (held.isEmpty()) {
            ctx.emit(new ClusterEffect.Log("Drain complete for node " + node.id()));

            return endLoop(m, node);
        }

        evict(m, ctx, held.getFirst());

        return Lifecycle.schedule(m,
                                  ctx,
                                  timer(node),
                                  ctx.settings().timing().drainStep());
    }

    private static List<SlicePair> heldBy(ClusterModel m, NodeId node) {
        return Idx.members(m.desiredByNode, node)
                  .toList()
                  .stream()
                  .map(artifact -> SlicePair.slicePair(node, artifact))
                  .filter(pair -> Rows.wantsInstance(m, pair))
                  .sorted(Rows.PAIR_ORDER)
                  .toList();
    }

    /// C18: the original is unloaded once the ACTIVE instances on counted, non-draining nodes reach `required`; until then a replacement is
    /// placed whenever fewer than that are placed, one per step. As in placement (`Placement.reconcileTarget`), an artifact marked
    /// permanently failed is not placed again: the original stays until a new attempt clears the mark (#4049).
    private static ClusterModel evict(ClusterModel m, Ctx ctx, SlicePair original) {
        var artifact = original.artifact();
        var policy = policy(m.targets.get(artifact.base()));
        var elsewhere = instancesElsewhere(m, artifact);
        var desired = desired(m, artifact, elsewhere.size());
        var full = required(desired, Placement.eligibleCount(m, policy));
        var required = overdue(m, ctx, original.node())
                       ? Math.min(full, 1)
                       : full;

        if (activeAmong(m, elsewhere) >= required) {
            Outbox.goal(m, original, SliceGoal.UNLOADED, GoalMode.FRESH, Option.none(), "drain");

            return m;
        }

        if (elsewhere.size() < required && elsewhere.size() + heldSlots(m, ctx, artifact) < desired && !Slices.permanentlyFailed(m,
                                                                                                                                 artifact)) {
            replacementNode(m, ctx, artifact, Placement.audience(m, policy)).onPresent(node -> deployReplacement(m,
                                                                                                                 original,
                                                                                                                 node));
        }

        return m;
    }

    /// The slots of dead workers a replacement may not fill (#3374): they stay missing, so the original waits for them, but only the drained
    /// instance is replaced before the hold is over. None for the old version of a rollout, whose count (`heldOld`) leaves crashed instances out.
    private static int heldSlots(ClusterModel m, Ctx ctx, Artifact artifact) {
        return routedOld(m, artifact)
               ? 0
               : Holds.heldSlots(m, ctx, artifact);
    }

    /// C-4049-DRAIN am1: the loop of `node` has run for `drainTimeout`. A leader change
    /// starts the clock again. The last ACTIVE instance still stays, however long the drain takes.
    private static boolean overdue(ClusterModel m, Ctx ctx, NodeId node) {
        return m.drainStarted.get(node)
                             .map(started -> ctx.nowMs() - started >= ctx.settings()
                                                                         .timing()
                                                                         .drainTimeout())
                             .or(false);
    }

    /// The count to hold: the committed target's when it names this exact version; for the old version of a rollout, whose target names the
    /// new version, its own (`heldOld`); else one.
    private static int desired(ClusterModel m, Artifact artifact, int elsewhere) {
        return m.targets.get(artifact.base())
                        .filter(target -> target.currentVersion()
                                                .equals(artifact.version()))
                        .map(SliceTargetValue::targetInstances)
                        .orElse(() -> heldOld(m, artifact, elsewhere))
                        .or(1);
    }

    /// C-4049-DRAIN am1 (D2): the old version of a rollout, while its routing names it, is held at the instances it has now: those elsewhere
    /// plus the originals on draining nodes that have no replacement yet, so a replacement never raises the count. An instance lost by a
    /// crash is not replaced. After a leader change, a replacement placed before it counts as one more instance: too many, never too few.
    private static Option<Integer> heldOld(ClusterModel m, Artifact artifact, int elsewhere) {
        return routedOld(m, artifact)
               ? Option.some(elsewhere + unreplaced(m, artifact).size())
               : Option.none();
    }

    /// The version is the old one of a rollout whose routing is still there, at any weight, 0 included.
    static boolean routedOld(ClusterModel m, Artifact artifact) {
        return m.routings.get(artifact.base())
                         .filter(routing -> routing.oldVersion()
                                                   .equals(artifact.version()))
                         .isPresent();
    }

    /// The instances on draining nodes for which no replacement is placed (a replacement that is no longer wanted is none).
    private static List<SlicePair> unreplaced(ClusterModel m, Artifact artifact) {
        return Rows.allInstances(m, artifact)
                   .stream()
                   .filter(pair -> m.seams.draining()
                                          .contains(pair.node()))
                   .filter(pair -> !m.drainReplacements.get(pair)
                                                       .map(replacement -> Rows.wantsInstance(m, replacement))
                                                       .or(false))
                   .toList();
    }

    /// The target's placement; the cores without a target or when it does not parse (FER: the drain goes on; the reconcile reports the
    /// unparsable placement, `Placement.reconcileTarget`).
    private static PlacementPolicy policy(Option<SliceTargetValue> target) {
        return target.flatMap(Drains::policyOf)
                     .or(PlacementPolicy.CORE_ONLY);
    }

    private static Option<PlacementPolicy> policyOf(SliceTargetValue target) {
        return Result.lift(() -> PlacementPolicy.valueOf(target.effectivePlacement())).option();
    }

    /// The desired count, capped by the eligible nodes, ready or not (`Placement.eligibleCount`): without the cap a slice on every node would
    /// hold the drain for ever. At least one while any is desired, so with no eligible node the last ACTIVE instance stays.
    private static int required(int desired, int eligible) {
        return Math.min(desired, Math.max(1, eligible));
    }

    private static List<SlicePair> instancesElsewhere(ClusterModel m, Artifact artifact) {
        return Rows.allInstances(m, artifact)
                   .stream()
                   .filter(pair -> !m.seams.draining()
                                           .contains(pair.node()) && Rows.counts(m,
                                                                                 pair.node()))
                   .toList();
    }

    private static long activeAmong(ClusterModel m, List<SlicePair> instances) {
        return instances.stream()
                        .filter(pair -> Rows.current(m, pair)
                                            .map(row -> row.state() == SliceObservedState.ACTIVE)
                                            .or(false))
                        .count();
    }

    private static Option<NodeId> replacementNode(ClusterModel m, Ctx ctx, Artifact artifact, List<NodeId> eligible) {
        return eligible.stream()
                       .filter(node -> Placement.accepts(m, ctx, artifact, node))
                       .min(Comparator.<NodeId, Integer> comparing(node -> Placement.load(m, node)).thenComparing(Comparator.naturalOrder()))
                       .map(Option::some)
                       .orElse(Option.none());
    }

    /// The replacement is recorded for an original that has none; with two nodes draining that need not be the one being stepped.
    private static ClusterModel deployReplacement(ClusterModel m, SlicePair original, NodeId node) {
        var artifact = original.artifact();
        var current = Rows.allInstances(m, artifact).size();
        var replacement = SlicePair.slicePair(node, artifact);

        m.drainReplacements = m.drainReplacements.put(Option.from(unreplaced(m, artifact).stream().findFirst()).or(original),
                                                      replacement);
        Outbox.goalAnnouncing(m,
                              replacement,
                              SliceGoal.LOADED,
                              GoalMode.FRESH,
                              Option.none(),
                              "drain-replacement",
                              List.of(new RoutedEvent.ReconciliationAdjustment(artifact, current, current + 1)));

        return m;
    }

    /// B-060: a blueprint with an instance on a draining node is not placed by the reconcile; the drain loop owns it.
    static boolean hasInstanceOnDrainingNode(ClusterModel m, Artifact artifact) {
        return Rows.allInstances(m, artifact)
                   .stream()
                   .anyMatch(pair -> m.seams.draining()
                                            .contains(pair.node()));
    }

    record unused() implements Drains {}
}
