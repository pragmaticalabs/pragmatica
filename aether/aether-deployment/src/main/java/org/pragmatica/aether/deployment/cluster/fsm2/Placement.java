// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.stream.Stream;
import java.util.HashMap;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.config.PlacementPolicy;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.GoalMode;
import org.pragmatica.aether.slice.kvstore.AetherValue.CommunityValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.CommunityState;
import org.pragmatica.aether.slice.kvstore.AetherValue.GovernorAnnouncementValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;


/// Placement per committed target (spec reconcile step 3, R-3.3.9, B-030 to B-033, B-060).
///
/// - The **audience** of a target is the placement policy applied to the allocation pool: the counted, ready, not
///   draining cores, and the placeable workers of ACTIVE communities.
/// - **Candidates** are the audience minus every node where `occupies(pair)` holds for the artifact, minus departed,
///   departing and unresponsive nodes (R-3.3.9, NT-14).
/// - **Least-loaded first**, ties by NodeId (B-030, NT-13). **Scale-down** takes victims from the most-loaded node first,
///   down to `minInstances` (B-032, NT-15). **Load before unload**: a displaced instance is retired only after the
///   instances in the audience are ACTIVE (B-033).
/// - All the goals of one pass are intents of one drain, and ride the per-node transactions of one flush.
public sealed interface Placement {
    /// Step 3: every committed target, in base order.
    static ClusterModel run(ClusterModel m, Ctx ctx) {
        Rebalance.forgetReplaced(m);
        m.targets.entries()
                 .stream()
                 .sorted(Comparator.comparing(entry -> entry.getKey()
                                                            .toString()))
                 .forEach(entry -> reconcileTarget(m,
                                                   ctx,
                                                   entry.getKey(),
                                                   entry.getValue()));

        return m;
    }

    private static ClusterModel reconcileTarget(ClusterModel m, Ctx ctx, ArtifactBase base, SliceTargetValue target) {
        var artifact = base.withVersion(target.currentVersion());

        if (Slices.permanentlyFailed(m, artifact) || Drains.hasInstanceOnDrainingNode(m, artifact)) {
            m.imbalancedTicks = m.imbalancedTicks.remove(artifact);

            return m;
        }
        // FER (degrade forward): an unparsable placement leaves this one target unplaced and is reported to the operator once per
        // episode; the other targets are placed as usual. Guarantee: the failure is visible, never silent and never mistaken for a
        // default placement. Mechanism: the warning below (D.6 row 10: once, until the first pass that parses it raises
        // `placement-valid`, or the target is removed).
        Result.lift(_ -> unparsable(),
                    () -> PlacementPolicy.valueOf(target.effectivePlacement()))
              .onFailure(cause -> invalid(m, ctx, artifact, target, cause))
              .onSuccess(policy -> reconcileWithPolicy(placementValid(m, ctx, base),
                                                       ctx,
                                                       artifact,
                                                       target,
                                                       policy));

        return m;
    }

    private static ClusterModel invalid(ClusterModel m,
                                        Ctx ctx,
                                        Artifact artifact,
                                        SliceTargetValue target,
                                        Cause cause) {
        return Warnings.raise(closeEmptyAudience(m, ctx, artifact.base(), "its placement does not parse"),
                              Warnings.INVALID_PLACEMENT,
                              artifact.asString(),
                              Warnings.SINGLE,
                              Warnings.SINGLE,
                              "Invalid placement " + target.placement() + " for " + artifact + ": " + cause.message());
    }

    /// The cause of an unparsable placement: a fixed text, never the exception's message (#2108). The raw placement value is
    /// already in the warning (`Invalid placement <value>`), so the operator keeps the one thing the parse failure adds.
    private static Cause unparsable() {
        return Causes.cause("not a known placement policy");
    }

    /// D.6 row 10: the first pass that parses the placement of `base` closes every reported version of it: `placement-valid`.
    private static ClusterModel placementValid(ClusterModel m, Ctx ctx, ArtifactBase base) {
        return closeReported(m, ctx, base, "the placement parses");
    }

    /// Closes every reported `invalid-placement` of `base` with `placement-valid`, the reason being `why`.
    static ClusterModel closeReported(ClusterModel m, Ctx ctx, ArtifactBase base, String why) {
        m.invalidPlacementWarned.toList()
                                .stream()
                                .filter(artifact -> artifact.base()
                                                            .equals(base))
                                .sorted(Comparator.comparing(Artifact::asString))
                                .forEach(artifact -> closeOne(m, ctx, artifact, why));

        return m;
    }

    private static ClusterModel closeOne(ClusterModel m, Ctx ctx, Artifact artifact, String why) {
        return Warnings.raise(m,
                              Recoveries.PLACEMENT_VALID,
                              artifact.asString(),
                              Warnings.SINGLE,
                              Warnings.SINGLE,
                              "Placement of " + artifact.asString() + ": " + why);
    }

    private static ClusterModel reconcileWithPolicy(ClusterModel m,
                                                    Ctx ctx,
                                                    Artifact artifact,
                                                    SliceTargetValue target,
                                                    PlacementPolicy policy) {
        var audience = audience(m, policy);

        return audience.isEmpty()
               ? emptyAudience(m, ctx, artifact.base(), policy)
               : reconcileAudience(closeEmptyAudience(m, ctx, artifact.base(), "the audience is not empty"),
                                   ctx,
                                   artifact,
                                   target,
                                   policy,
                                   audience);
    }

    /// #3815: a committed target whose audience is empty is not placed, and the operator is told once per episode (`placement-audience-empty`,
    /// closed by `placement-audience-available`). FER (degrade forward): the target stays unplaced; the floor is not lowered here, because it
    /// is the DHT replication factor. Guarantee: the stall is visible, never silent. Mechanism: the committed open set of `Warnings`.
    ///
    /// #3870: an unwired view is not an empty one. The audience reads `ready`, which is `none` until the readiness view has observed anything
    /// (a `Rebuild` snapshot can take it before the first pong), so an empty audience read from an unwired view is not a stall and the event
    /// waits: a clean deploy would otherwise open and close it inside one startup window. No sample-timing condition: the sample that wires
    /// the view differs from `none`, so `Lifecycle.onSeams` requests the pass that tells a genuinely empty audience.
    private static ClusterModel emptyAudience(ClusterModel m, Ctx ctx, ArtifactBase base, PlacementPolicy policy) {
        return m.seams.ready()
                      .isEmpty() || activationInFlight(m, ctx, policy)
               ? m
               : Warnings.raise(m,
                                Warnings.EMPTY_AUDIENCE,
                                base.asString(),
                                Warnings.SINGLE,
                                Warnings.SINGLE,
                                emptyAudienceText(m, ctx, base, policy));
    }

    /// The empty audience of a worker-reading policy waits only while the community's own FORMING/DEGRADED to ACTIVE write is in flight, never
    /// on a draft: the event is computed from committed state, and `Communities.run` redrafts a refused or lost write every pass, so a
    /// suppression read from the draft would hide the stall for good. A due community (its next state is ACTIVE) is in flight until its
    /// window (`ClusterModel.activationDeadline`) ends: it has not been drafted yet (this pass, before `Communities.run`; a slot holding another
    /// write's window counts as not drafted), or the bound since the first draft of that ACTIVE write has not passed (a lost write), and no
    /// refusal or failure of that write closed it.
    private static boolean activationInFlight(ClusterModel m, Ctx ctx, PlacementPolicy policy) {
        // #4398: `Communities.run` drafts nothing while the community policy cannot be told, so no write is in flight and the stall is shown.
        if (CommunityPolicies.unknown(m)) {
            return false;
        }

        var floor = CommunityPolicies.current(m, ctx).viabilityFloor();

        return policy != PlacementPolicy.CORE_ONLY && m.communities.entries()
                                                                   .stream()
                                                                   .filter(entry -> due(m, floor, entry))
                                                                   .anyMatch(entry -> windowOpen(m, ctx, entry));
    }

    private static boolean due(ClusterModel m, int floor, Map.Entry<String, CommunityValue> entry) {
        var state = entry.getValue().state();

        return state != CommunityState.ACTIVE && Communities.next(state,
                                                                  Communities.liveMembers(m, entry.getKey()),
                                                                  floor) == CommunityState.ACTIVE;
    }

    /// Open when the window in the slot belongs to the community's ACTIVE write (its edge leaves the committed state for ACTIVE) and its bound
    /// has not passed. A slot with no window, or with the window of another write, means the ACTIVE write has not been drafted yet (this pass,
    /// before `Communities.run` opens its window): open, and never closed by the other write's deadline.
    private static boolean windowOpen(ClusterModel m, Ctx ctx, Map.Entry<String, CommunityValue> entry) {
        return m.activationDeadline.get(entry.getKey())
                                   .filter(window -> window.isFor(entry.getValue().state(),
                                                                  CommunityState.ACTIVE))
                                   .map(window -> window.openAt(ctx.monoNs()))
                                   .or(true);
    }

    private static String emptyAudienceText(ClusterModel m, Ctx ctx, ArtifactBase base, PlacementPolicy policy) {
        return "Target " + base.asString()
             + " is not placed: its placement " + policy
             + " has an empty audience (" + cores(m).size()
             + " eligible cores; " + communityCensus(m)
             + "). " + floorText(m, ctx);
    }

    private static String floorText(ClusterModel m, Ctx ctx) {
        return CommunityPolicies.unknown(m)
               ? "The community viability floor is not known, because the stored cluster configuration cannot be read"
               : "The community viability floor is " + CommunityPolicies.current(m, ctx).viabilityFloor()
                + " live members: add workers, or lower viability_floor in [community_policy] with allow_below_rf = true";
    }

    /// Every community with its state and its live members, in id order.
    private static String communityCensus(ClusterModel m) {
        var census = m.communities.entries()
                                  .stream()
                                  .sorted(Comparator.comparing(Map.Entry::getKey))
                                  .map(entry -> entry.getKey()
                                               + " " + entry.getValue()
                                                            .state()
                                               + " with " + Communities.liveMembers(m,
                                                                                    entry.getKey())
                                               + " live")
                                  .collect(Collectors.joining(", "));

        return census.isEmpty()
               ? "no communities"
               : "communities: " + census;
    }

    /// Closes the open `placement-audience-empty` episode of `base` with `placement-audience-available`, the reason being `why`; nothing
    /// when none is open.
    static ClusterModel closeEmptyAudience(ClusterModel m, Ctx ctx, ArtifactBase base, String why) {
        return m.emptyAudienceWarned.contains(base)
               ? Warnings.raise(m,
                                Recoveries.PLACEMENT_AUDIENCE_AVAILABLE,
                                base.asString(),
                                Warnings.SINGLE,
                                Warnings.SINGLE,
                                "Placement audience of " + base.asString() + ": " + why)
               : m;
    }

    private static ClusterModel reconcileAudience(ClusterModel m,
                                                  Ctx ctx,
                                                  Artifact artifact,
                                                  SliceTargetValue target,
                                                  PlacementPolicy policy,
                                                  List<NodeId> audience) {
        var eligible = Set.copyOf(audience);
        var desired = target.targetInstances();
        var placed = placedOn(m, artifact, eligible);
        var held = Holds.heldSlots(m, ctx, artifact) + heldByPendingCores(m, ctx, artifact);

        scaleToDesired(m, ctx, artifact, target, audience, placed, held);

        return balance(m,
                       ctx,
                       artifact,
                       policy,
                       audience,
                       placed.size(),
                       held,
                       desired,
                       retireDisplaced(m, artifact, eligible, desired));
    }

    private static List<SlicePair> placedOn(ClusterModel m, Artifact artifact, Set<NodeId> eligible) {
        return Rows.allInstances(m, artifact)
                   .stream()
                   .filter(pair -> eligible.contains(pair.node()) && Rows.countsForPlacement(m,
                                                                                             pair.node(),
                                                                                             artifact))
                   .toList();
    }

    /// A held slot counts as missing and gets no goal: only what is missing beyond the held slots is placed. `held` is the slots of dead workers
    /// ([Holds], #3374) plus those of pending cores ([#heldByPendingCores], #4509).
    private static ClusterModel scaleToDesired(ClusterModel m,
                                               Ctx ctx,
                                               Artifact artifact,
                                               SliceTargetValue target,
                                               List<NodeId> audience,
                                               List<SlicePair> placed,
                                               int held) {
        var desired = target.targetInstances();

        if (isWaitingForHeld(placed.size(), held, desired)) {
            return m;
        }

        if (placed.size() < desired) {
            return scaleUp(m,
                           ctx,
                           artifact,
                           audience,
                           desired - placed.size() - held,
                           adjustment(artifact, placed.size(), desired));
        }

        return placed.size() > desired
               ? scaleDown(m,
                           placed,
                           placed.size() - desired,
                           target.effectiveMinInstances(),
                           adjustment(artifact, placed.size(), desired))
               : m;
    }

    /// Everything that is missing is held.
    private static boolean isWaitingForHeld(int placed, int held, int desired) {
        return placed < desired && placed + held >= desired;
    }

    /// #4509: the live instances on cores whose join is still open ([Liveness#isPending]). They are not placed, but a scale-up leaves their share
    /// free: a replacement placed now would make the instance a stray once its core answers. The hold ends with the core's answer, the end of its
    /// join window or its removal. A core that drains holds nothing: it accepts no new work and exits, so its share is placed on a ready peer at
    /// once. Only the scale-up and its report read it.
    /// A slot is held once: an id that died as a worker and is listed again as a core is a pending core whose row is still the dead worker's, and
    /// that slot is already counted by [Holds#heldSlots].
    private static int heldByPendingCores(ClusterModel m, Ctx ctx, Artifact artifact) {
        return (int) Idx.members(m.observedByArtifact, artifact)
                        .toList()
                        .stream()
                        .filter(node -> isPendingCore(m, node) && !Holds.holds(m, ctx, node, artifact))
                        .flatMap(node -> Rows.current(m,
                                                      SlicePair.slicePair(node, artifact))
                                             .stream())
                        .filter(row -> Rows.isLive(row.state()))
                        .count();
    }

    private static boolean isPendingCore(ClusterModel m, NodeId node) {
        return m.seams.countedCores()
                      .contains(node)
               && m.departed.contains(node)
               && !m.seams.draining()
                          .contains(node)
               && Liveness.isPending(m, node);
    }

    /// A count that differs from the target is reported and resets the imbalance clock; a matching one may be levelled. Nothing is adjusted,
    /// and nothing reported, while everything missing is held.
    private static ClusterModel balance(ClusterModel m,
                                        Ctx ctx,
                                        Artifact artifact,
                                        PlacementPolicy policy,
                                        List<NodeId> audience,
                                        int placed,
                                        int held,
                                        int desired,
                                        boolean displaced) {
        if (isWaitingForHeld(placed, held, desired)) {
            m.imbalancedTicks = m.imbalancedTicks.remove(artifact);

            return m;
        }

        if (placed != desired) {
            adjusted(m, ctx, artifact, placed, desired);
            m.imbalancedTicks = m.imbalancedTicks.remove(artifact);

            return m;
        }

        return policy == PlacementPolicy.CORE_ONLY && !displaced
               ? Rebalance.consider(m, ctx, artifact, audience)
               : m;
    }

    private static ClusterModel adjusted(ClusterModel m, Ctx ctx, Artifact artifact, int current, int desired) {
        ctx.emit(new ClusterEffect.Audit(desired > current
                                         ? "reconciliation-scale-up"
                                         : "reconciliation-scale-down",
                                         artifact.asString() + " " + current + " -> " + desired));

        return m;
    }

    // -- the audience ----------------------------------------------------------------------------------------------
    /// A node the readiness view lists. An unwired view (`none`) lists nobody: the reader waits, and `emptyAudience` does not tell it.
    private static boolean isReady(ClusterModel m, NodeId node) {
        return m.seams.ready()
                      .map(ready -> ready.contains(node))
                      .or(false);
    }

    /// Allocatable cores: counted, ready and not draining (B-034, B-035), and counting (not departed, not departing).
    static List<NodeId> cores(ClusterModel m) {
        return readyOf(m, countedCores(m));
    }

    private static List<NodeId> readyOf(ClusterModel m, List<NodeId> nodes) {
        return nodes.stream()
                    .filter(node -> isReady(m, node))
                    .toList();
    }

    /// The allocatable cores, ready or not.
    private static List<NodeId> countedCores(ClusterModel m) {
        return Rows.byId(m.seams.countedCores()
                                .stream()
                                .filter(node -> !m.seams.draining()
                                                        .contains(node))
                                .filter(node -> Rows.counts(m, node))
                                .toList());
    }

    /// Workers of ACTIVE communities that are placeable members of the community's roster, ready and not draining.
    static List<NodeId> mainWorkers(ClusterModel m) {
        return readyOf(m, countedWorkers(m));
    }

    /// The placeable workers, ready or not.
    private static List<NodeId> countedWorkers(ClusterModel m) {
        return Rows.byId(workersByCommunity(m).values()
                                           .stream()
                                           .flatMap(List::stream)
                                           .distinct()
                                           .filter(node -> !m.seams.draining()
                                                                   .contains(node))
                                           .toList());
    }

    /// The live half of the community planner (B-076): the placeable members of every ACTIVE community's roster.
    static Map<String, List<NodeId>> workersByCommunity(ClusterModel m) {
        var out = new HashMap<String, List<NodeId>>();

        m.communities.entries()
                     .stream()
                     .filter(entry -> entry.getValue()
                                           .state() == CommunityState.ACTIVE)
                     .sorted(Comparator.comparing(Map.Entry::getKey))
                     .forEach(entry -> placeable(m,
                                                 entry.getKey()).onPresent(members -> out.put(entry.getKey(),
                                                                                              members)));

        return Map.copyOf(out);
    }

    /// A roster without members is its governor alone.
    private static List<NodeId> rosterNodes(GovernorAnnouncementValue roster) {
        return roster.members()
                     .isEmpty()
               ? List.of(roster.governorId())
               : roster.members();
    }

    private static Option<List<NodeId>> placeable(ClusterModel m, String community) {
        return m.rosters.get(community)
                        .map(Placement::rosterNodes)
                        .map(members -> members.stream()
                                               .filter(node -> Rows.recordedWorker(m, node) && Rows.counts(m, node))
                                               .distinct()
                                               .toList())
                        .filter(members -> !members.isEmpty());
    }

    static List<NodeId> audience(ClusterModel m, PlacementPolicy policy) {
        var cores = cores(m);
        var workers = mainWorkers(m);

        return switch (policy) {
            case CORE_ONLY -> cores;
            case WORKERS_PREFERRED -> workers.isEmpty()
                                      ? cores
                                      : workers;
            case WORKERS_ONLY -> workers;
            case ALL -> Rows.byId(Stream.concat(cores.stream(), workers.stream()).distinct().toList());
        };
    }

    /// How many counted, non-draining nodes the policy allows, READY OR NOT: the count a removal is decided on (C-4049-DRAIN). The ready view
    /// of a new leader lists almost nobody, so a count taken from `audience` would release an instance early; `audience` only chooses where an
    /// instance goes. Never below the size of `audience`: while WORKERS_PREFERRED has no ready worker, placement uses the cores, so the larger
    /// of the two sets counts.
    static int eligibleCount(ClusterModel m, PlacementPolicy policy) {
        var cores = countedCores(m);
        var workers = countedWorkers(m);

        return switch (policy) {
            case CORE_ONLY -> cores.size();
            case WORKERS_PREFERRED -> readyOf(m, workers).isEmpty()
                                      ? Math.max(cores.size(), workers.size())
                                      : workers.size();
            case WORKERS_ONLY -> workers.size();
            case ALL -> (int) Stream.concat(cores.stream(), workers.stream()).distinct().count();
        };
    }

    // -- load ------------------------------------------------------------------------------------------------------
    /// The number of instances (goal LOADED or ACTIVE, committed or in flight) a node holds across all artifacts.
    static int load(ClusterModel m, NodeId node) {
        var artifacts = new HashSet<Artifact>(Idx.members(m.desiredByNode, node).toList());

        artifacts.addAll(Idx.members(m.pendingByNode, node).toList());

        return (int) artifacts.stream()
                              .filter(artifact -> Rows.wantsInstance(m,
                                                                     SlicePair.slicePair(node, artifact)))
                              .count();
    }

    // -- scale up and down -----------------------------------------------------------------------------------------
    /// R-3.3.7: a node whose transient failure is still within its retry delay is not chosen again yet.
    private static boolean backedOff(ClusterModel m, Ctx ctx, SlicePair pair) {
        return m.retryAt.get(pair)
                        .map(at -> at > ctx.monoNs())
                        .or(false);
    }

    /// Whether a new instance of `artifact` may go to `node` now: no instance there, counted, not excluded (R-4.2.5), not backed off.
    /// The drain asks the same question (`Drains.replacementNode`), or it would place again what placement refuses (#4049).
    static boolean accepts(ClusterModel m, Ctx ctx, Artifact artifact, NodeId node) {
        var pair = SlicePair.slicePair(node, artifact);

        return ! Rows.occupies(m, pair)
               && Rows.countsForPlacement(m, node, artifact)
               && !backedOff(m, ctx, pair);
    }

    private static ClusterModel scaleUp(ClusterModel m,
                                        Ctx ctx,
                                        Artifact artifact,
                                        List<NodeId> audience,
                                        int toAdd,
                                        List<RoutedEvent> adjustment) {
        var chosen = audience.stream()
                             .filter(node -> accepts(m, ctx, artifact, node))
                             .sorted(Comparator.<NodeId, Integer> comparing(node -> load(m, node)).thenComparing(Comparator.naturalOrder()))
                             .limit(toAdd)
                             .toList();

        IntStream.range(0,
                        chosen.size())
                 .forEach(index -> Outbox.goalAnnouncing(m,
                                                         SlicePair.slicePair(chosen.get(index),
                                                                             artifact),
                                                         SliceGoal.LOADED,
                                                         GoalMode.FRESH,
                                                         Option.none(),
                                                         "place",
                                                         onFirst(index, adjustment)));

        return m;
    }

    private static ClusterModel scaleDown(ClusterModel m,
                                          List<SlicePair> placed,
                                          int toRemove,
                                          int minInstances,
                                          List<RoutedEvent> adjustment) {
        var count = Math.min(toRemove,
                             Math.max(0, placed.size() - minInstances));
        var chosen = placed.stream()
                           .sorted(Comparator.<SlicePair, Integer> comparing(pair -> load(m,
                                                                                          pair.node()))
                                             .reversed()
                                             .thenComparing(pair -> pair.node()
                                                                        .id()))
                           .limit(count)
                           .toList();

        IntStream.range(0,
                        chosen.size())
                 .forEach(index -> Outbox.goalAnnouncing(m,
                                                         chosen.get(index),
                                                         SliceGoal.UNLOADED,
                                                         GoalMode.FRESH,
                                                         Option.none(),
                                                         "scale-down",
                                                         onFirst(index, adjustment)));

        return m;
    }

    /// One announcement per scale operation: the first goal carries it.
    private static List<RoutedEvent> onFirst(int index, List<RoutedEvent> events) {
        return index == 0
               ? events
               : List.of();
    }

    /// The leader's count against the target, announced when the goals that change it are accepted.
    private static List<RoutedEvent> adjustment(Artifact artifact, int current, int desired) {
        return List.of(new RoutedEvent.ReconciliationAdjustment(artifact, current, desired));
    }

    /// B-033: instances on counting nodes outside the audience are retired only once the instances inside it are ACTIVE.
    /// Returns whether any displaced instance exists.
    private static boolean retireDisplaced(ClusterModel m, Artifact artifact, Set<NodeId> eligible, int desired) {
        var instances = Rows.allInstances(m, artifact);
        var displaced = instances.stream()
                                 .filter(pair -> !eligible.contains(pair.node()) && Rows.counts(m,
                                                                                                pair.node()))
                                 .toList();

        retireOnceReplaced(m, displaced, activeOn(m, instances, eligible), desired);

        return ! displaced.isEmpty();
    }

    private static long activeOn(ClusterModel m, List<SlicePair> instances, Set<NodeId> eligible) {
        return instances.stream()
                        .filter(pair -> eligible.contains(pair.node()))
                        .filter(pair -> Rows.current(m, pair)
                                            .map(row -> row.state() == SliceObservedState.ACTIVE)
                                            .or(false))
                        .count();
    }

    /// A displaced instance is retired only once the replacements on the allowed nodes are ACTIVE.
    private static ClusterModel retireOnceReplaced(ClusterModel m,
                                                   List<SlicePair> displaced,
                                                   long active,
                                                   int desired) {
        if (active >= desired) {
            displaced.forEach(pair -> Outbox.goal(m,
                                                  pair,
                                                  SliceGoal.UNLOADED,
                                                  GoalMode.FRESH,
                                                  Option.none(),
                                                  "displaced"));
        }

        return m;
    }

    /// Whether the community is allowed to take placements (R-3.3.4).
    static boolean communityAccepts(CommunityValue community) {
        return community.state() == CommunityState.ACTIVE;
    }

    record unused() implements Placement {}
}
