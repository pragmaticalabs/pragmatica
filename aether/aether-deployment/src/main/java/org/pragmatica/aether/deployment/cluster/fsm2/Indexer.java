// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Set;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ArtifactJudgmentKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.CommunityKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeclaredRouteKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentApplyKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentOutcomeKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DirectiveReceiptKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.GovernorAnnouncementKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeDepartureKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SchemaVersionKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.VersionRoutingKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactJudgmentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CommunityValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeclaredRouteValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentApplyValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureState;
import org.pragmatica.aether.slice.kvstore.AetherValue.DirectiveReceiptValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.GovernorAnnouncementValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CommunityPlacementOperationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodePlacementValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaMigrationLockValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaVersionValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceDesiredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.VersionRoutingValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;


/// The incremental fact and derived indexes of the model (spec R-3.3.1): one `index...` function per KV key family,
/// used both by `Rebuild`, which only indexes, and by the live handlers, which index and then react.
///
/// Every function mutates the working model it is given (see [ClusterModel]) and returns it. Each costs O(log n) for
/// the keys it touches; none iterates a model-wide index (R-7.3.1), except where a loop over the artifacts or rows
/// of one node is the definition ("re-classifies n's rows", R-3.3.1).
public sealed interface Indexer {
    // -- dispatch --------------------------------------------------------------------------------------------------
    /// Index one committed put of any key family the FSM reads.
    static ClusterModel indexPut(ClusterModel m, Ctx ctx, AetherKey key, AetherValue value) {
        return switch (key) {
            case AppBlueprintKey k -> value instanceof AppBlueprintValue v
                                      ? Blueprints.admit(m, k.blueprintId(), v)
                                      : m;
            case SliceTargetKey k -> value instanceof SliceTargetValue v
                                     ? indexTarget(m, k, v)
                                     : m;
            case VersionRoutingKey k -> value instanceof VersionRoutingValue v
                                        ? indexRouting(m, k, v)
                                        : m;
            case SliceDesiredKey k -> value instanceof SliceDesiredValue v
                                      ? indexDesired(m,
                                                     ctx,
                                                     SlicePair.slicePair(k.nodeId(), k.artifact()),
                                                     v)
                                      : m;
            case SliceObservedKey k -> value instanceof SliceObservedValue v
                                       ? indexObserved(m,
                                                       ctx,
                                                       SlicePair.slicePair(k.nodeId(), k.artifact()),
                                                       v)
                                       : m;
            case ActivationDirectiveKey k -> value instanceof ActivationDirectiveValue v
                                             ? indexDirective(m, k.nodeId(), v)
                                             : m;
            case CommunityKey k -> value instanceof CommunityValue v
                                   ? indexCommunity(m, k.communityId(), v)
                                   : m;
            case GovernorAnnouncementKey k -> value instanceof GovernorAnnouncementValue v
                                              ? indexAnnouncement(m, ctx, k.communityId(), v)
                                              : m;
            case NodeDepartureKey k -> value instanceof NodeDepartureValue v
                                       ? indexRecord(m, k.nodeId(), v)
                                       : m;
            case DirectiveReceiptKey k -> value instanceof DirectiveReceiptValue v
                                          ? indexReceipt(m, k.nodeId(), v)
                                          : m;
            case AetherKey.NodeRecordKey k -> value instanceof AetherValue.NodeRecordValue v
                                              ? indexNodeRecord(m, k.nodeId(), v)
                                              : m;
            case AetherKey.RingStateKey k -> value instanceof AetherValue.RingStateValue v
                                             ? indexRingState(m, k, v)
                                             : m;
            case AetherKey.QuorumHeartbeatKey _ -> value instanceof AetherValue.QuorumHeartbeatValue v
                                                   ? indexHeartbeat(m, v)
                                                   : m;
            case AetherKey.AdmissionEpochKey _ -> value instanceof AetherValue.AdmissionEpochValue v
                                                  ? indexHighWater(m, v)
                                                  : m;
            case ArtifactJudgmentKey k -> value instanceof ArtifactJudgmentValue v
                                          ? indexJudgment(m, ctx, k.artifact(), v)
                                          : m;
            case DeploymentApplyKey k -> value instanceof DeploymentApplyValue v
                                         ? indexApply(m, k.application(), v)
                                         : m;
            case DeploymentOutcomeKey k -> value instanceof DeploymentOutcomeValue v
                                           ? indexOutcome(m, k.blueprintId(), v)
                                           : m;
            case SchemaVersionKey k -> value instanceof SchemaVersionValue v
                                       ? indexSchema(m, k.datasourceName(), v)
                                       : m;
            case AetherKey.SchemaMigrationLockKey k -> value instanceof SchemaMigrationLockValue v
                                                       ? indexLock(m, k.datasourceName(), v)
                                                       : m;
            case AetherKey.NodeRoutesKey k -> value instanceof NodeRoutesValue v
                                              ? indexRoutes(m,
                                                            SlicePair.slicePair(k.nodeId(), k.artifact()),
                                                            v)
                                              : m;
            case AetherKey.NodePlacementKey k -> value instanceof NodePlacementValue v
                                                 ? indexNodePlacement(m, k.nodeId(), v)
                                                 : m;
            case AetherKey.CommunityPlacementOperationKey k -> value instanceof CommunityPlacementOperationValue v
                                                               ? indexPlacementOp(m, k.communityId(), v)
                                                               : m;
            case AetherKey.ClusterConfigKey _ -> value instanceof ClusterConfigValue v
                                                 ? indexClusterConfig(m, v)
                                                 : m;
            case DeclaredRouteKey k -> value instanceof DeclaredRouteValue v
                                       ? indexDeclaredRoute(m, k, v)
                                       : m;
            case AetherKey.TopicSubscriptionKey k -> indexTopicRow(m, k, k.nodeId(), value);
            case AetherKey.TopicPublisherKey k -> indexTopicRow(m, k, k.nodeId(), value);
            case AetherKey.FsmWarningKey k -> value instanceof AetherValue.FsmWarningValue v
                                              ? Warnings.indexRow(m, k, v)
                                              : m;
            default -> m;
        };
    }

    /// Index one committed remove of any key family the FSM reads.
    static ClusterModel indexRemove(ClusterModel m, Ctx ctx, AetherKey key) {
        return switch (key) {
            case AppBlueprintKey k -> removeBlueprint(m, k.blueprintId());
            case SliceTargetKey k -> removeTarget(m, k);
            case VersionRoutingKey k -> removeRouting(m, k);
            case SliceDesiredKey k -> removeDesired(m,
                                                    SlicePair.slicePair(k.nodeId(), k.artifact()));
            case SliceObservedKey k -> removeObserved(m,
                                                      SlicePair.slicePair(k.nodeId(), k.artifact()));
            case ActivationDirectiveKey k -> removeDirective(m, k.nodeId());
            case CommunityKey k -> removeCommunity(m, k.communityId());
            case GovernorAnnouncementKey k -> removeAnnouncement(m, k.communityId());
            case NodeDepartureKey k -> removeRecord(m, k.nodeId());
            case DirectiveReceiptKey k -> removeReceipt(m, k.nodeId());
            case AetherKey.NodeRecordKey k -> removeNodeRecord(m, k.nodeId());
            case AetherKey.RingStateKey k -> removeRingState(m, k);
            case AetherKey.QuorumHeartbeatKey _ -> removeHeartbeat(m);
            case AetherKey.AdmissionEpochKey _ -> removeHighWater(m);
            case ArtifactJudgmentKey k -> removeJudgment(m, ctx, k.artifact());
            case DeploymentApplyKey k -> removeApply(m, k.application());
            case DeploymentOutcomeKey k -> removeOutcome(m, k.blueprintId());
            case SchemaVersionKey k -> removeSchema(m, k.datasourceName());
            case AetherKey.SchemaMigrationLockKey k -> removeLock(m, k.datasourceName());
            case AetherKey.NodeRoutesKey k -> removeRoutes(m,
                                                           SlicePair.slicePair(k.nodeId(), k.artifact()));
            case AetherKey.NodePlacementKey k -> removeNodePlacement(m, k.nodeId());
            case AetherKey.CommunityPlacementOperationKey k -> removePlacementOp(m, k.communityId());
            case DeclaredRouteKey k -> removeDeclaredRoute(m, k);
            case AetherKey.TopicSubscriptionKey k -> removeTopicRow(m, k, k.nodeId());
            case AetherKey.TopicPublisherKey k -> removeTopicRow(m, k, k.nodeId());
            case AetherKey.FsmWarningKey k -> Warnings.removeRow(m, k);
            default -> m;
        };
    }

    // -- blueprints, targets, routings -----------------------------------------------------------------------------
    static ClusterModel indexBlueprint(ClusterModel m, BlueprintId id, AppBlueprintValue value) {
        return indexClaimed(m,
                            id,
                            value,
                            value.blueprint().loadOrder());
    }

    /// The stored version of a refused blueprint ([Blueprints#isRefused]): it claims only the slices whose committed target names it.
    static ClusterModel indexRefused(ClusterModel m, BlueprintId id, AppBlueprintValue value) {
        return indexClaimed(m,
                            id,
                            value,
                            value.blueprint()
                                 .loadOrder()
                                 .stream()
                                 .filter(slice -> Blueprints.ownsTarget(m,
                                                                        id,
                                                                        slice.artifact().base()))
                                 .toList());
    }

    private static ClusterModel indexClaimed(ClusterModel m,
                                             BlueprintId id,
                                             AppBlueprintValue value,
                                             List<ResolvedSlice> claimed) {
        removeBlueprint(m, id);
        m.blueprints = m.blueprints.put(id, value);
        claimed.forEach(slice -> indexSlice(m, id, slice));
        if (!value.registerOnly()) {
            claimed.forEach(slice -> m.ownerByBase = m.ownerByBase.put(slice.artifact().base(),
                                                                       id));
        }

        return m;
    }

    private static ClusterModel indexSlice(ClusterModel m, BlueprintId id, ResolvedSlice slice) {
        var artifact = slice.artifact();

        m.blueprintsByArtifact = Idx.add(m.blueprintsByArtifact, artifact, id);
        m.dependencies = m.dependencies.put(artifact, setOf(slice.dependencies()));
        slice.dependencies().forEach(dependency -> m.dependents = Idx.add(m.dependents, dependency, artifact));

        return m;
    }

    private static PSet<Artifact> setOf(Set<Artifact> artifacts) {
        var set = PSet.<Artifact> empty();

        for (var artifact : artifacts) {
            set = set.add(artifact);
        }

        return set;
    }

    static ClusterModel removeBlueprint(ClusterModel m, BlueprintId id) {
        m.blueprints.get(id).onPresent(old -> old.blueprint()
                                                 .loadOrder()
                                                 .forEach(slice -> unindexSlice(m, id, slice)));
        m.blueprints = m.blueprints.remove(id);

        return m;
    }

    /// The dependencies belong to the artifact, so they stay while another blueprint declares it.
    private static ClusterModel unindexSlice(ClusterModel m, BlueprintId id, ResolvedSlice slice) {
        var artifact = slice.artifact();

        m.blueprintsByArtifact = Idx.remove(m.blueprintsByArtifact, artifact, id);
        m.ownerByBase.get(artifact.base())
                     .filter(id::equals)
                     .onPresent(_ -> m.ownerByBase = m.ownerByBase.remove(artifact.base()));
        if (!m.blueprintsByArtifact.containsKey(artifact)) {
            m.dependencies = m.dependencies.remove(artifact);
            slice.dependencies().forEach(dependency -> m.dependents = Idx.remove(m.dependents, dependency, artifact));
        }

        return m;
    }

    static ClusterModel indexTarget(ClusterModel m, SliceTargetKey key, SliceTargetValue value) {
        m.targets = m.targets.put(key.artifactBase(), value);

        return m;
    }

    static ClusterModel removeTarget(ClusterModel m, SliceTargetKey key) {
        m.targets = m.targets.remove(key.artifactBase());

        return m;
    }

    static ClusterModel indexRouting(ClusterModel m, VersionRoutingKey key, VersionRoutingValue value) {
        m.routings = m.routings.put(key.artifactBase(), value);

        return m;
    }

    static ClusterModel removeRouting(ClusterModel m, VersionRoutingKey key) {
        m.routings = m.routings.remove(key.artifactBase());

        return m;
    }

    // -- the slice pair: desired, observed, derived (R-3.3.1, R-3.3.11) --------------------------------------------
    static ClusterModel indexDesired(ClusterModel m, Ctx ctx, SlicePair pair, SliceDesiredValue value) {
        var changed = !m.desired.get(pair).equals(Option.some(value));

        m.desired = m.desired.put(pair, value);
        m.desiredByNode = Idx.add(m.desiredByNode, pair.node(), pair.artifact());
        m.desiredByArtifact = Idx.add(m.desiredByArtifact, pair.artifact(), pair.node());
        if (changed) {
            m.seenAt = m.seenAt.put(pair, ctx.monoNs());
        }

        clearMatchingPending(m, pair, value.generation());
        noteGeneration(m, value.generation());
        trackVersion(m, pair);

        return refreshPair(m, pair);
    }

    static ClusterModel removeDesired(ClusterModel m, SlicePair pair) {
        m.desired = m.desired.remove(pair);
        m.desiredByNode = Idx.remove(m.desiredByNode, pair.node(), pair.artifact());
        m.desiredByArtifact = Idx.remove(m.desiredByArtifact, pair.artifact(), pair.node());
        clearRemovedPending(m, pair);
        m.reissues = m.reissues.remove(pair);
        dropUnkeyedSighting(m, pair);
        trackVersion(m, pair);

        return refreshPair(m, pair);
    }

    static ClusterModel indexObserved(ClusterModel m, Ctx ctx, SlicePair pair, SliceObservedValue value) {
        m.observed = m.observed.put(pair, value);
        m.observedByNode = Idx.add(m.observedByNode, pair.node(), pair.artifact());
        m.observedByArtifact = Idx.add(m.observedByArtifact, pair.artifact(), pair.node());
        m.seenAt = m.seenAt.put(pair, ctx.monoNs());
        m.transitionedAt = m.transitionedAt.put(pair, value.transitionedAt());
        noteGeneration(m, value.forGeneration());
        trackVersion(m, pair);

        return refreshPair(m, pair);
    }

    static ClusterModel removeObserved(ClusterModel m, SlicePair pair) {
        m.observed = m.observed.remove(pair);
        m.observedByNode = Idx.remove(m.observedByNode, pair.node(), pair.artifact());
        m.observedByArtifact = Idx.remove(m.observedByArtifact, pair.artifact(), pair.node());
        m.transitionedAt = m.transitionedAt.remove(pair);
        dropUnkeyedSighting(m, pair);
        trackVersion(m, pair);

        return refreshPair(m, pair);
    }

    /// `versionsByBase[base]` holds every artifact (version) of the base that has a desired or observed key.
    private static ClusterModel trackVersion(ClusterModel m, SlicePair pair) {
        var artifact = pair.artifact();
        var present = m.desiredByArtifact.containsKey(artifact) || m.observedByArtifact.containsKey(artifact);

        m.versionsByBase = present
                           ? Idx.add(m.versionsByBase, artifact.base(), artifact)
                           : Idx.remove(m.versionsByBase, artifact.base(), artifact);

        return m;
    }

    /// #4049: a pair with no key left has no sighting. Its one reader (`Divergence.ageMs`) needs a desired key, and [#indexDesired] sets the
    /// clock again when one is committed.
    private static ClusterModel dropUnkeyedSighting(ClusterModel m, SlicePair pair) {
        if (!m.desired.containsKey(pair) && !m.observed.containsKey(pair)) {
            m.seenAt = m.seenAt.remove(pair);
        }

        return m;
    }

    /// A goal in flight is answered by the desired key that carries it (C11b), and is dropped when the desired key goes.
    /// C11b: a committed desired key answers only the in-flight goal of its own generation; a goal issued later stays in flight.
    static ClusterModel clearMatchingPending(ClusterModel m, SlicePair pair, AetherValue.Generation committed) {
        return m.pendingGoals.get(pair)
                             .filter(pending -> pending.generation()
                                                       .equals(committed))
                             .map(_ -> clearPending(m, pair))
                             .or(m);
    }

    /// C11b: a committed removal answers an in-flight UNLOADED goal only; a placement issued after it stays in flight.
    static ClusterModel clearRemovedPending(ClusterModel m, SlicePair pair) {
        return m.pendingGoals.get(pair)
                             .filter(pending -> pending.goal() == SliceGoal.UNLOADED)
                             .map(_ -> clearPending(m, pair))
                             .or(m);
    }

    static ClusterModel clearPending(ClusterModel m, SlicePair pair) {
        m.pendingGoals = m.pendingGoals.remove(pair);
        m.pendingByArtifact = Idx.remove(m.pendingByArtifact, pair.artifact(), pair.node());
        m.pendingByNode = Idx.remove(m.pendingByNode, pair.node(), pair.artifact());

        return m;
    }

    static ClusterModel putPending(ClusterModel m, SlicePair pair, ClusterModel.PendingGoal pending) {
        m.pendingGoals = m.pendingGoals.put(pair, pending);
        m.pendingByArtifact = Idx.add(m.pendingByArtifact, pair.artifact(), pair.node());
        m.pendingByNode = Idx.add(m.pendingByNode, pair.node(), pair.artifact());

        return m;
    }

    /// The generation counter never falls behind any generation the model has seen (NT-114): a fresh generation is
    /// strictly greater than every observation, after GC and after a leader change.
    static ClusterModel noteGeneration(ClusterModel m, AetherValue.Generation seen) {
        var leaderSequence = m.leader.map(leader -> leader.viewSequence()).or(0L);

        if (seen.viewSequence() == leaderSequence && seen.counter() >= m.genCounter) {
            m.genCounter = seen.counter() + 1;
        }

        return m;
    }

    /// Recompute the three derived memberships of one pair: `stray`, `divergent`, `unloadedDesired`.
    static ClusterModel refreshPair(ClusterModel m, SlicePair pair) {
        var goal = m.desired.get(pair);
        var current = Rows.current(m, pair);
        var isStray = goal.isEmpty() && current.map(value -> value.state() != SliceObservedState.UNLOADED).or(false);

        m.stray = isStray
                  ? m.stray.add(pair)
                  : m.stray.remove(pair);
        m.unloadedDesired = goal.map(value -> value.goal() == SliceGoal.UNLOADED).or(false)
                            ? m.unloadedDesired.add(pair)
                            : m.unloadedDesired.remove(pair);
        m.failedPairs = goal.flatMap(value -> current.filter(row -> awaitsFailureHandling(value, row))).isPresent()
                        ? m.failedPairs.add(pair)
                        : m.failedPairs.remove(pair);
        m.divergent = goal.map(value -> !Rows.isSettled(value, current)).or(false)
                      ? m.divergent.add(pair)
                      : m.divergent.remove(pair);

        return m;
    }

    /// A FAILED row at the goal's current generation under a goal other than UNLOADED: the failure handling (C10c) owns it.
    private static boolean awaitsFailureHandling(SliceDesiredValue goal, SliceObservedValue row) {
        return row.state() == SliceObservedState.FAILED
               && goal.goal() != SliceGoal.UNLOADED
               && row.forGeneration()
                     .equals(goal.generation());
    }

    /// Re-classify every row of `node` (R-3.3.1): O(rows of node).
    static ClusterModel refreshNodeRows(ClusterModel m, NodeId node) {
        var artifacts = Idx.members(m.observedByNode, node).toList();

        for (var artifact : artifacts) {
            refreshPair(m, SlicePair.slicePair(node, artifact));
        }

        return m;
    }

    // -- directives, communities, announcements --------------------------------------------------------------------
    static ClusterModel indexDirective(ClusterModel m, NodeId node, ActivationDirectiveValue value) {
        removeDirective(m, node);
        m.directives = m.directives.put(node, value);
        if (!value.communityId().isEmpty() && !m.departed.contains(node)) {
            m.assignedByCommunity = Idx.add(m.assignedByCommunity, value.communityId(), node);
        }

        return m;
    }

    static ClusterModel removeDirective(ClusterModel m, NodeId node) {
        m.directives.get(node)
                    .filter(old -> !old.communityId()
                                       .isEmpty())
                    .onPresent(old -> m.assignedByCommunity = Idx.remove(m.assignedByCommunity,
                                                                         old.communityId(),
                                                                         node));
        m.directives = m.directives.remove(node);

        return m;
    }

    static ClusterModel indexCommunity(ClusterModel m, String id, CommunityValue value) {
        m.communities = m.communities.put(id, value);

        return m;
    }

    static ClusterModel removeCommunity(ClusterModel m, String id) {
        m.communities = m.communities.remove(id);

        return m;
    }

    /// Index a committed roster and stamp the leader-local time of this Put (R-2.14c). `rosterCount` counts, per node,
    /// the non-dissolved rosters that list it: `rosterUnion` (`M`) is its key set.
    static ClusterModel indexAnnouncement(ClusterModel m, Ctx ctx, String community, GovernorAnnouncementValue value) {
        removeRoster(m, community);
        m.rosters = m.rosters.put(community, value);
        if (!value.dissolved()) {
            value.members()
                 .forEach(member -> m.rosterCount = m.rosterCount.put(member,
                                                                      m.rosterCount.get(member).or(0) + 1));
        }

        m.announcementSeenAt = m.announcementSeenAt.put(community, ctx.monoNs());

        return m;
    }

    static ClusterModel removeAnnouncement(ClusterModel m, String community) {
        removeRoster(m, community);
        m.announcementSeenAt = m.announcementSeenAt.remove(community);

        return m;
    }

    private static ClusterModel removeRoster(ClusterModel m, String community) {
        m.rosters.get(community)
                 .filter(old -> !old.dissolved())
                 .onPresent(old -> old.members()
                                      .forEach(member -> decrementRoster(m, member)));
        m.rosters = m.rosters.remove(community);

        return m;
    }

    private static ClusterModel decrementRoster(ClusterModel m, NodeId member) {
        var count = m.rosterCount.get(member).or(0) - 1;

        m.rosterCount = count > 0
                        ? m.rosterCount.put(member, count)
                        : m.rosterCount.remove(member);

        return m;
    }

    // -- departure records (R-4.3.0) -------------------------------------------------------------------------------
    static ClusterModel indexRecord(ClusterModel m, NodeId node, NodeDepartureValue value) {
        forgetInherited(m, node, Option.some(value));
        m.records = m.records.put(node, value);

        return refreshDeparted(m, node);
    }

    /// Lane L5a: the committed membership record of `node`, kept verbatim in the slice (see [MembershipSlice]). Its phase decides whether
    /// the node's DEPARTED row can be superseded, so `departed` is recomputed with it.
    static ClusterModel indexNodeRecord(ClusterModel m, NodeId node, AetherValue.NodeRecordValue value) {
        m.membership = m.membership.withCommitted(node, value);
        Suspicions.recordCommitted(m, node, value);

        return refreshDeparted(m, node);
    }

    static ClusterModel removeNodeRecord(ClusterModel m, NodeId node) {
        m.membership = m.membership.withoutCommitted(node);

        return refreshDeparted(m, node);
    }

    /// Lane L5b2: the committed state of one ring (A-6), kept verbatim in the slice; the leader reads it at activation through
    /// the rebuild that indexes every committed row.
    static ClusterModel indexRingState(ClusterModel m, AetherKey.RingStateKey key, AetherValue.RingStateValue value) {
        m.membership = m.membership.withCommittedRing(key, value);

        return m;
    }

    /// Lane L9: the committed quorum heartbeat (A-3), kept verbatim in the slice; the leader's next heartbeat is a CAS on it.
    static ClusterModel indexHeartbeat(ClusterModel m, AetherValue.QuorumHeartbeatValue value) {
        m.membership = m.membership.withCommittedHeartbeat(value);

        return m;
    }

    static ClusterModel removeHeartbeat(ClusterModel m) {
        m.membership = m.membership.withoutCommittedHeartbeat();

        return m;
    }

    /// #4226 I-EPOCH: the committed admission epoch high-water, mirrored so the next admission draft expects it.
    static ClusterModel indexHighWater(ClusterModel m, AetherValue.AdmissionEpochValue value) {
        m.highWater = Option.some(value);

        return m;
    }

    static ClusterModel removeHighWater(ClusterModel m) {
        m.highWater = Option.none();

        return m;
    }

    static ClusterModel removeRingState(ClusterModel m, AetherKey.RingStateKey key) {
        m.membership = m.membership.withoutCommittedRing(key);

        return m;
    }

    static ClusterModel removeRecord(ClusterModel m, NodeId node) {
        forgetInherited(m, node, Option.none());
        m.records = m.records.remove(node);

        return refreshDeparted(m, node);
    }

    // -- directive receipts (#3828, design 3.3) ----------------------------------------------------------------------
    static ClusterModel indexReceipt(ClusterModel m, NodeId node, DirectiveReceiptValue value) {
        m.receipts = m.receipts.put(node, value);

        return m;
    }

    static ClusterModel removeReceipt(ClusterModel m, NodeId node) {
        m.receipts = m.receipts.remove(node);

        return m;
    }

    /// R-2.11 (H-1): an id leaves `inherited` when its record changes.
    private static ClusterModel forgetInherited(ClusterModel m, NodeId node, Option<NodeDepartureValue> next) {
        if (!m.records.get(node).equals(next)) {
            m.inherited = m.inherited.remove(node);
        }

        return m;
    }

    /// `departed` = {n : records[n] is DEPARTED and not superseded on read} (R-4.3.0). Recomputed for one node whenever its
    /// record, its membership record, its admission or its `joined` membership changes, together with that node's assignment accounting and row classification.
    private static PMap<String, PSet<NodeId>> assignment(ClusterModel m,
                                                         String community,
                                                         NodeId node,
                                                         boolean departed) {
        return departed
               ? Idx.remove(m.assignedByCommunity, community, node)
               : Idx.add(m.assignedByCommunity, community, node);
    }

    static ClusterModel refreshDeparted(ClusterModel m, NodeId node) {
        var departed = m.records.get(node)
                                .map(record -> record.state() == DepartureState.DEPARTED && !Departures.isSuperseded(m,
                                                                                                                     node,
                                                                                                                     record))
                                .or(false);

        m.departed = departed
                     ? m.departed.add(node)
                     : m.departed.remove(node);
        m.directives.get(node)
                    .filter(directive -> !directive.communityId()
                                                   .isEmpty())
                    .onPresent(directive -> m.assignedByCommunity = assignment(m,
                                                                               directive.communityId(),
                                                                               node,
                                                                               departed));

        return m;
    }

    // -- judgments, applies, outcomes, schemas ---------------------------------------------------------------------
    /// D.6 rows 18/19: an update that leaves the artifact with no exclusion closes `slice-unresponsive` (`Judgments.exclusionsEnded`).
    static ClusterModel indexJudgment(ClusterModel m, Ctx ctx, Artifact artifact, ArtifactJudgmentValue value) {
        var excluding = Judgments.excludes(m, artifact);

        unindexExclusions(m, artifact);
        m.judgments = m.judgments.put(artifact, value);
        value.unresponsive()
             .keySet()
             .forEach(node -> m.unresponsiveByNode = Idx.add(m.unresponsiveByNode, node, artifact));

        return Judgments.exclusionsEnded(m,
                                         ctx,
                                         artifact,
                                         excluding,
                                         m.exclusionEndReasons.get(artifact)
                                                              .or("The exclusions of " + artifact + " ended"));
    }

    /// D.6 rows 18/19: the judgment going with exclusions in it closes `slice-unresponsive`: with the reason of this leader's clear when the
    /// judgment went because its last exclusion was cleared, else with the reason subject-gone.
    static ClusterModel removeJudgment(ClusterModel m, Ctx ctx, Artifact artifact) {
        var excluding = Judgments.excludes(m, artifact);

        unindexExclusions(m, artifact);
        m.judgments = m.judgments.remove(artifact);

        return Judgments.exclusionsEnded(m,
                                         ctx,
                                         artifact,
                                         excluding,
                                         m.exclusionEndReasons.get(artifact)
                                                              .or(() -> Recoveries.gone(artifact.asString(),
                                                                                        "its judgment was removed")));
    }

    private static ClusterModel unindexExclusions(ClusterModel m, Artifact artifact) {
        m.judgments.get(artifact)
                   .onPresent(old -> old.unresponsive()
                                        .keySet()
                                        .forEach(node -> m.unresponsiveByNode = Idx.remove(m.unresponsiveByNode,
                                                                                           node,
                                                                                           artifact)));

        return m;
    }

    static ClusterModel indexApply(ClusterModel m, ArtifactBase application, DeploymentApplyValue value) {
        m.applies = m.applies.put(application, value);

        return m;
    }

    static ClusterModel removeApply(ClusterModel m, ArtifactBase application) {
        m.applies.get(application)
                 .onPresent(apply -> m.refusedPublishes = m.refusedPublishes.remove(apply.blueprintId()));
        m.applies = m.applies.remove(application);

        return m;
    }

    static ClusterModel indexOutcome(ClusterModel m, BlueprintId id, DeploymentOutcomeValue value) {
        m.outcomes = m.outcomes.put(id, value);

        return m;
    }

    static ClusterModel removeOutcome(ClusterModel m, BlueprintId id) {
        m.outcomes = m.outcomes.remove(id);

        return m;
    }

    static ClusterModel indexSchema(ClusterModel m, String datasource, SchemaVersionValue value) {
        m.schemas = m.schemas.put(datasource, value);

        return m;
    }

    static ClusterModel indexRoutes(ClusterModel m, SlicePair pair, NodeRoutesValue value) {
        m.routes = m.routes.put(pair, value);
        m.routesByNode = Idx.add(m.routesByNode, pair.node(), pair.artifact());
        m.routesByArtifact = Idx.add(m.routesByArtifact, pair.artifact(), pair.node());

        return m;
    }

    static ClusterModel removeRoutes(ClusterModel m, SlicePair pair) {
        m.routes = m.routes.remove(pair);
        m.routesByNode = Idx.remove(m.routesByNode, pair.node(), pair.artifact());
        m.routesByArtifact = Idx.remove(m.routesByArtifact, pair.artifact(), pair.node());

        return m;
    }

    /// #3389: a declared-route row at its committed value, the keys of its artifact, and the artifacts its owner blueprint holds rows for.
    /// The put replaces the row's previous attribution first, so a row taken over by another blueprint leaves its old owner's set.
    static ClusterModel indexDeclaredRoute(ClusterModel m, DeclaredRouteKey key, DeclaredRouteValue value) {
        removeDeclaredRoute(m, key);
        m.declaredRoutes = m.declaredRoutes.put(key, value);
        m.declaredByArtifact = Idx.add(m.declaredByArtifact, key.artifact(), key);
        owner(value).onPresent(id -> m.declaredByOwner = Idx.add(m.declaredByOwner, id, key.artifact()));

        return m;
    }

    static ClusterModel removeDeclaredRoute(ClusterModel m, DeclaredRouteKey key) {
        var previous = m.declaredRoutes.get(key);

        m.declaredRoutes = m.declaredRoutes.remove(key);
        m.declaredByArtifact = Idx.remove(m.declaredByArtifact, key.artifact(), key);
        previous.flatMap(Indexer::owner).onPresent(id -> unattribute(m, id, key.artifact()));

        return m;
    }

    /// The owner leaves the artifact's set once none of the artifact's remaining rows names it.
    private static ClusterModel unattribute(ClusterModel m, BlueprintId owner, Artifact artifact) {
        var holds = Idx.members(m.declaredByArtifact, artifact)
                       .toList()
                       .stream()
                       .flatMap(key -> m.declaredRoutes.get(key)
                                                       .stream())
                       .anyMatch(row -> row.blueprintId()
                                           .equals(owner.asString()));

        if (!holds) {
            m.declaredByOwner = Idx.remove(m.declaredByOwner, owner, artifact);
        }

        return m;
    }

    /// The blueprint a row names. `Routes` writes the text of a [BlueprintId], so it always parses; a row that does not has no owner.
    private static Option<BlueprintId> owner(DeclaredRouteValue row) {
        return BlueprintId.blueprintId(row.blueprintId()).option();
    }

    /// #1337 (R-CF.15): a node-scoped topic row, kept at its committed value for the departure cleanup.
    static ClusterModel indexTopicRow(ClusterModel m, AetherKey key, NodeId node, AetherValue value) {
        m.topicRows = m.topicRows.put(key, value);
        m.topicRowsByNode = Idx.add(m.topicRowsByNode, node, key);

        return m;
    }

    static ClusterModel removeTopicRow(ClusterModel m, AetherKey key, NodeId node) {
        m.topicRows = m.topicRows.remove(key);
        m.topicRowsByNode = Idx.remove(m.topicRowsByNode, node, key);

        return m;
    }

    static ClusterModel indexNodePlacement(ClusterModel m, NodeId node, NodePlacementValue value) {
        m.nodePlacements = m.nodePlacements.put(node, value);

        return m;
    }

    static ClusterModel removeNodePlacement(ClusterModel m, NodeId node) {
        m.nodePlacements = m.nodePlacements.remove(node);

        return m;
    }

    static ClusterModel indexPlacementOp(ClusterModel m, String community, CommunityPlacementOperationValue value) {
        m.placementOps = m.placementOps.put(community, value);

        return m;
    }

    static ClusterModel removePlacementOp(ClusterModel m, String community) {
        m.placementOps = m.placementOps.remove(community);

        return m;
    }

    static ClusterModel indexClusterConfig(ClusterModel m, ClusterConfigValue value) {
        m.clusterConfig = Option.some(value);
        m.communityPolicy = CommunityPolicies.committed(value);
        m.communityPlacements = CommunityPolicies.placements(value);

        return m;
    }

    static ClusterModel indexLock(ClusterModel m, String datasource, SchemaMigrationLockValue value) {
        m.schemaLocks = m.schemaLocks.put(datasource, value);

        return m;
    }

    static ClusterModel removeLock(ClusterModel m, String datasource) {
        m.schemaLocks = m.schemaLocks.remove(datasource);

        return m;
    }

    static ClusterModel removeSchema(ClusterModel m, String datasource) {
        m.schemas = m.schemas.remove(datasource);

        return m;
    }

    record unused() implements Indexer {}
}
