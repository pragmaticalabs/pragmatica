// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.stream.Collectors;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CommunityValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureCause;
import org.pragmatica.aether.slice.kvstore.CommunityState;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;


/// Absence, judged per node class (spec R-2.15, C9 to C11): the leader-local, monotonic measure `absentSince` for every
/// node that holds a directive, observed rows or route rows (#3771).
///
/// - **Core**: absent iff the core view is wired and does not list the node.
/// - **Assigned worker** (a WORKER directive naming community `c`): **exempt** when `c` is retiring (`targetSize == 0`) or
///   DISSOLVED; **unjudgeable** while `c`'s announcement is not fresh (R-2.14c) or the local alive supplier is unwired;
///   otherwise absent iff it is in no roster and not locally alive.
/// - **Unassigned worker**: the B-017 dual-signal rule: unjudgeable while no roster exists (`M` empty) or the local supplier
///   is unwired; otherwise absent iff in neither.
///
/// `absentSince[n]` is set on the first absent evaluation and cleared on any present, exempt or unjudgeable one, and
/// once the node holds neither a directive nor a row. It is never
/// earlier than the leader's own activation. Nothing here removes anything.
public sealed interface Absence {
    String CORE = "core";
    String WORKER = "worker";

    /// The verdict of one evaluation.
    enum Verdict {
        PRESENT,
        ABSENT,
        EXEMPT,
        UNJUDGEABLE
    }

    /// The class of a node (R-2.15, "common to every class"): the directive's role, else a configured seed core, else membership.
    enum NodeClass {
        CORE,
        ASSIGNED_WORKER,
        UNASSIGNED_WORKER
    }

    /// A configured seed core (`Settings.seedCores`) is CORE even with no directive and outside every live view (#2868): seed cores never
    /// receive a directive, and the live views drop a node when it departs, so they cannot class a departed seed core.
    static NodeClass classOf(ClusterModel m, Ctx ctx, NodeId node) {
        var directive = m.directives.get(node);

        if (directive.map(Rows::isCommunityWorker).or(false)) {
            return NodeClass.ASSIGNED_WORKER;
        }

        var core = directive.map(Absence::isCoreDirective).or(false) || isSeedCore(m, ctx, node) || isLiveCore(m, node);

        return core
               ? NodeClass.CORE
               : NodeClass.UNASSIGNED_WORKER;
    }

    private static boolean isCoreDirective(ActivationDirectiveValue directive) {
        return ActivationDirectiveValue.CORE.equals(directive.role());
    }

    /// The boot-time configured cores, or the role-core members the cluster admitted since (#2887): a seed core a cloud-discovery boot missed is still known.
    private static boolean isSeedCore(ClusterModel m, Ctx ctx, NodeId node) {
        return ctx.settings()
                  .seedCores()
                  .contains(node) || m.seams.coreRoleMembers()
                                            .contains(node);
    }

    private static boolean isLiveCore(ClusterModel m, NodeId node) {
        return m.seams.countedCores()
                      .contains(node) || m.seams.coreView()
                                                .map(view -> view.contains(node))
                                                .or(false);
    }

    static String labelOf(NodeClass nodeClass) {
        return nodeClass == NodeClass.CORE
               ? CORE
               : WORKER;
    }

    static String communityOf(ClusterModel m, NodeId node) {
        return m.directives.get(node)
                           .map(ActivationDirectiveValue::communityId)
                           .or("");
    }

    // -- evaluation ------------------------------------------------------------------------------------------------
    static Verdict verdict(ClusterModel m, Ctx ctx, NodeId node) {
        return switch (classOf(m, ctx, node)) {
            case CORE -> coreVerdict(m, node);
            case ASSIGNED_WORKER -> assignedVerdict(m, ctx, node);
            case UNASSIGNED_WORKER -> unassignedVerdict(m, node);
        };
    }

    private static Verdict coreVerdict(ClusterModel m, NodeId node) {
        return m.seams.coreView()
                      .fold(() -> Verdict.UNJUDGEABLE,
                            view -> viewVerdict(view, node));
    }

    private static Verdict viewVerdict(Set<NodeId> view, NodeId node) {
        return view.contains(node)
               ? Verdict.PRESENT
               : Verdict.ABSENT;
    }

    private static Verdict assignedVerdict(ClusterModel m, Ctx ctx, NodeId node) {
        var community = communityOf(m, node);

        if (isRetiringOrDissolved(m, community)) {
            return Verdict.EXEMPT;
        }

        if (!isFresh(m, ctx, community) || m.seams.localAlive().isEmpty()) {
            return Verdict.UNJUDGEABLE;
        }

        return inOwnRoster(m, community, node) || inOtherRoster(m, community, node) || locallyAlive(m, node)
               ? Verdict.PRESENT
               : Verdict.ABSENT;
    }

    private static Verdict unassignedVerdict(ClusterModel m, NodeId node) {
        if (m.rosterCount.isEmpty() || m.seams.localAlive().isEmpty()) {
            return Verdict.UNJUDGEABLE;
        }

        return m.rosterCount.containsKey(node) || locallyAlive(m, node)
               ? Verdict.PRESENT
               : Verdict.ABSENT;
    }

    private static boolean locallyAlive(ClusterModel m, NodeId node) {
        return m.seams.localAlive()
                      .map(alive -> alive.contains(node))
                      .or(false);
    }

    private static boolean inOwnRoster(ClusterModel m, String community, NodeId node) {
        return m.rosters.get(community)
                        .filter(roster -> !roster.dissolved())
                        .map(roster -> roster.members()
                                             .contains(node))
                        .or(false);
    }

    /// Any other non-dissolved roster that lists the node (conservative: freshness is not required of the other rosters).
    private static boolean inOtherRoster(ClusterModel m, String community, NodeId node) {
        var own = inOwnRoster(m, community, node)
                  ? 1
                  : 0;

        return m.rosterCount.get(node)
                            .or(0) - own > 0;
    }

    /// C11 (1), M8-1: retiring is `targetSize == 0`, dissolved is state DISSOLVED. DISSOLVING is not a key: main never writes it.
    static boolean isRetiringOrDissolved(ClusterModel m, String community) {
        return m.communities.get(community)
                            .map(Absence::retiringOrDissolved)
                            .or(false);
    }

    private static boolean retiringOrDissolved(CommunityValue community) {
        return community.targetSize() == 0 || community.state() == CommunityState.DISSOLVED;
    }

    /// R-2.14c: fresh iff this leader has seen a Put for the community in this incarnation, its age is below `S_ann`, and the
    /// announcement is not dissolved.
    static boolean isFresh(ClusterModel m, Ctx ctx, String community) {
        return announcementAgeNs(m, ctx, community).map(age -> age < ctx.settings()
                                                                        .bounds()
                                                                        .announcementFreshness())
                                .or(false) && m.rosters.get(community)
                                                       .map(roster -> !roster.dissolved())
                                                       .or(false);
    }

    static Option<Long> announcementAgeNs(ClusterModel m, Ctx ctx, String community) {
        return m.announcementSeenAt.get(community)
                                   .map(seen -> ctx.monoNs() - seen);
    }

    // -- bookkeeping -----------------------------------------------------------------------------------------------
    /// The nodes that hold a directive, observed rows or route rows (the scope of step 7). A route row can stand alone: a retired
    /// worker's last write may commit after its cleanup (#3771).
    static Set<NodeId> candidates(ClusterModel m) {
        var nodes = new HashSet<NodeId>(m.directives.keys());

        nodes.addAll(m.observedByNode.keys());
        nodes.addAll(m.routesByNode.keys());

        return nodes;
    }

    /// C11e: re-evaluate one node and update `absentSince`.
    static ClusterModel refresh(ClusterModel m, Ctx ctx, NodeId node) {
        if (m.departing.containsKey(node)) {
            return m;
        }

        if (m.departed.contains(node)) {
            return reappeared(m, ctx, node);
        }

        switch (verdict(m, ctx, node)) {
            case ABSENT -> markAbsent(judgeable(m, ctx, node), ctx, node);
            case UNJUDGEABLE -> unjudgeable(m, ctx, node);
            case PRESENT -> reappeared(judgeable(m, ctx, node), ctx, node);
            case EXEMPT -> clear(m, node);
        }

        return m;
    }

    /// A departed node holds no absence clock; a worker recorded STALE that shows up again is re-admitted (C11f).
    private static ClusterModel reappeared(ClusterModel m, Ctx ctx, NodeId node) {
        clear(m, node);

        return Joins.reappeared(m, ctx, node);
    }

    private static ClusterModel markAbsent(ClusterModel m, Ctx ctx, NodeId node) {
        if (!m.absentSince.containsKey(node)) {
            m.absentSince = m.absentSince.put(node, ctx.monoNs());
        }

        return m;
    }

    /// D.6 row 21: a node of a reported class was judged (present or absent): the class's signals are back, so its episode closes with
    /// `worker-absence-judgeable`, same subject. The subject is a fixed class label, which never leaves the FSM's model, so this recovery has
    /// no subject-gone arm; a class whose nodes all leave stays open until a node of it is judged again.
    private static ClusterModel judgeable(ClusterModel m, Ctx ctx, NodeId node) {
        var label = labelOf(classOf(m, ctx, node));

        return Warnings.raise(m,
                              Recoveries.WORKER_ABSENCE_JUDGEABLE,
                              label,
                              Warnings.SINGLE,
                              Warnings.SINGLE,
                              "The " + label + " class can be judged for absence again (" + node.id() + ")");
    }

    /// `worker-absence-unjudgeable`: once per episode per class (C10), until a node of the class is judged again.
    private static ClusterModel unjudgeable(ClusterModel m, Ctx ctx, NodeId node) {
        var label = labelOf(classOf(m, ctx, node));

        clear(m, node);

        return Warnings.raise(m,
                              Warnings.UNJUDGEABLE,
                              label,
                              Warnings.SINGLE,
                              Warnings.SINGLE,
                              "The " + label
                             + " class cannot be judged for absence on " + node.id()
                             + ": its signals are missing, stale or unwired");
    }

    /// Every node of interest, on a seam refresh or a tick (O(nodes with a directive or rows)).
    static ClusterModel refreshAll(ClusterModel m, Ctx ctx) {
        var candidates = candidates(m);

        dropOldClocks(m, candidates);
        candidates.stream().sorted().forEach(node -> refresh(m, ctx, node));

        return m;
    }

    /// A node that holds nothing any more keeps no clock: otherwise a row it writes later would be judged from its earlier absence and
    /// removed at once, before the bound. A departing node keeps it: every resubmission of its record reads it (`Backstop.warrants`).
    private static ClusterModel dropOldClocks(ClusterModel m, Set<NodeId> candidates) {
        m.absentSince.keys()
                     .stream()
                     .filter(node -> !candidates.contains(node) && !m.departing.containsKey(node))
                     .toList()
                     .forEach(node -> clear(m, node));

        return m;
    }

    static ClusterModel clear(ClusterModel m, NodeId node) {
        m.absentSince = m.absentSince.remove(node);

        return m;
    }

    /// The cause a recorded inference carries.
    static DepartureCause inferredCause() {
        return DepartureCause.STALE;
    }

    /// For metrics: absent node counts by class label.
    static Map<String, Long> absentCounts(ClusterModel m, Ctx ctx) {
        return m.absentSince.keys()
                            .stream()
                            .collect(Collectors.groupingBy(node -> labelOf(classOf(m, ctx, node)),
                                                           Collectors.counting()));
    }

    record unused() implements Absence {}
}
