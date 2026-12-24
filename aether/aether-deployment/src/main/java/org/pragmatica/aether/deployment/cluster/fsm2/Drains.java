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
/// artifact; the original gets goal UNLOADED (NT-41) once the ACTIVE instances elsewhere reach the desired count, or the number of
/// eligible nodes, ready or not, when that is smaller. The loop steps every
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

        return advance(m, ctx, node);
    }

    private static ClusterModel abandon(ClusterModel m, Ctx ctx, NodeId node) {
        m.drainLoops = m.drainLoops.remove(node);

        return Lifecycle.cancel(m, ctx, timer(node));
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
            m.drainLoops = m.drainLoops.remove(node);
            ctx.emit(new ClusterEffect.Log("Drain complete for node " + node.id()));

            return m;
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
        var target = committedTarget(m, artifact);
        var policy = policy(target);
        var required = required(target, Placement.eligibleCount(m, policy));
        var elsewhere = instancesElsewhere(m, artifact);

        if (activeAmong(m, elsewhere) >= required) {
            Outbox.goal(m, original, SliceGoal.UNLOADED, GoalMode.FRESH, Option.none(), "drain");

            return m;
        }

        if (elsewhere.size() < required && !Slices.permanentlyFailed(m, artifact)) {
            replacementNode(m, ctx, artifact, Placement.audience(m, policy)).onPresent(node -> deployReplacement(m,
                                                                                                                 ctx,
                                                                                                                 artifact,
                                                                                                                 node));
        }

        return m;
    }

    /// The committed target that names this exact version. An older version (a rolling update) has none.
    private static Option<SliceTargetValue> committedTarget(ClusterModel m, Artifact artifact) {
        return m.targets.get(artifact.base())
                        .filter(target -> target.currentVersion()
                                                .equals(artifact.version()));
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
    /// hold the drain for ever. At least one while any is desired, so with no eligible node the last ACTIVE instance stays. No target counts
    /// as one desired.
    private static int required(Option<SliceTargetValue> target, int eligible) {
        var desired = target.map(SliceTargetValue::targetInstances).or(1);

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

    private static ClusterModel deployReplacement(ClusterModel m, Ctx ctx, Artifact artifact, NodeId node) {
        var current = Rows.allInstances(m, artifact).size();

        Outbox.goalAnnouncing(m,
                              SlicePair.slicePair(node, artifact),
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
