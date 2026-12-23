// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.concurrent.atomic.AtomicLong;

import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.ReplicaKeyFilter;
import org.pragmatica.cluster.state.kvstore.StructuredKey;


/// The worker-replica exclusion set, in one place: the store's replica ring and its replica snapshot both ask this class, so what a
/// replica is fed and what it is snapshotted from cannot disagree. Part of the worker replica feed (owner ruling QJ-7: workers hold a
/// full replica of the KV, fed by a core and governor replica feed).
///
/// The classification is an EXHAUSTIVE `switch` over the sealed [AetherKey] with no `default`: a new key class does not compile
/// until it is classified here. The replica is "full minus an exclusion set": the stream cursor checkpoints (declarative consumers are
/// core-only, programmatic ones read cursors through forwarded batches) and the cluster configuration (its TOML may carry credentials).
/// Of the five keys of the deployment state machine rewrite, P3-D (F3) settles the classification by what a worker's node FSM reads (owner
/// ruling D.2, know `23ca0fd65f`: the FSM keys reach a worker over this feed, and each node FSM filters its own `NodeId`):
/// - `SliceDesiredKey` is INCLUDED: a worker's goals (the node FSM's own-node routes, NI-2).
/// - `SliceObservedKey` is INCLUDED: the node FSM settles a write only on the echo of its own observed row (`Accepted` waits for its own
///   `ObservedPut`, design 4.5 L4), and it reads its peers' rows for the replica index and the last-replica guards (NI-3).
/// - `NodeDepartureKey` is INCLUDED (F5a, know `63ff3388bd`): the traffic feed binds departure records on a worker too (R-1.6.6, G-N.1), so a
///   worker's `EndpointRegistry` drops a departed node's endpoints once the record commits, not when the observed rows are removed.
/// - `DeclaredRouteKey` (#3389) is INCLUDED, as every key a worker has no reason to be denied (the route lookup that reads it is package B of #3389).
/// - `DeploymentApplyKey` and `ArtifactJudgmentKey` stay EXCLUDED: only the cluster FSM reads them, and a worker never leads.
/// - `DirectiveReceiptKey` (#3828) is EXCLUDED: only the cluster FSM reads it (the leader's issue and retire transactions and its mirror), and no worker code does.
/// - `AdmissionEpochKey` (#4226 I-EPOCH) is EXCLUDED: only the cluster FSM reads it (the leader's admission transaction and its mirror).
/// `DeploymentEngineKey` (the engine marker, phase-3 design 8.2) is INCLUDED: the marker is a cluster-wide fact, and a worker's engine
/// marker guard reads it from its own replica, so a worker of the other engine refuses itself on positive evidence rather than opening on
/// an absent marker (ruling D.2: workers switch with the cores).
/// `NodeIdentityKey` (O3-1) is INCLUDED, classified as `CapacityReservationKey` is today (q4 7.1.2): workers read the reservations it replaces.
/// `NodeRecordKey` (membership Wave 1, lane L2) is INCLUDED: one row per core, so O(cores) on a worker (Q13).
/// `GlobalGcSweepKey` and `GlobalDeleteLogKey` (DHT Wave 1 D3) are INCLUDED: GLOBAL_STORAGE workers read the sweep stamp and the delete log from their replica.
/// `EncryptionMarkerKey`, `EncryptionMarkerCoveredKey` (O-1219-ENC-B) and `ArtifactPointerKey` (DHT Wave 1 D3) are INCLUDED: the marker, its
/// remote-backup attestation and the pointer are cluster-wide facts a worker's storage reads.
/// `Streams.CursorKey` (streams Wave 1, lane K) is EXCLUDED, as the legacy `StreamCursorCheckpointKey` is: declarative consumers are core-only. The other seven `Streams` keys (`LandingMarkKey`, `StreamNameIndexKey`, `StreamDefKey`, `PartitionMetaKey`, `ConsumerGroupKey`, `EntityCheckpointKey`, `StreamHolderKey`) are INCLUDED: the documented default.
/// `BackupRemoteKey` and `Streams.LandingMarkKey` (#2981) are INCLUDED, as `PartitionMetaKey` is: a worker can own a partition, and its owner reads both.
/// `QuorumHeartbeatKey` is EXCLUDED: the one cluster-wide quorum heartbeat row is core-only (seams S4).
/// `RingStateKey` (membership Wave 1, lane L5b1, A-6) is EXCLUDED: a core row the leader reads at activation (one core KV key per ring);
/// no worker reads it.
/// Every other key class is INCLUDED, including the ones a worker has never seen (deployment, capacity, provisioning, upgrade and
/// auto-heal state, the API key audit, the leader key).
///
/// The store is mixed: besides [AetherKey] it holds [LeaderKey]. The leader key is INCLUDED; any other key type is EXCLUDED and counted
/// ([#foreignKeyExclusions()]), so an unclassified key family fails closed.
public final class ReplicaFilter implements ReplicaKeyFilter {
    private static final ReplicaFilter INSTANCE = new ReplicaFilter();

    private final AtomicLong foreignKeyExclusions = new AtomicLong();

    private ReplicaFilter() {}

    public static ReplicaFilter replicaFilter() {
        return INSTANCE;
    }

    @Override
    public boolean excludes(StructuredKey key) {
        return switch (key) {
            case AetherKey aether -> excludesAetherKey(aether);
            case LeaderKey _ -> false;
            default -> excludesForeignKey();
        };
    }

    /// How many keys of a type this filter does not know were excluded (fail closed).
    public long foreignKeyExclusions() {
        return foreignKeyExclusions.get();
    }

    private boolean excludesForeignKey() {
        foreignKeyExclusions.incrementAndGet();

        return true;
    }

    /// The classification table. EXCLUDE: stream cursor checkpoints (legacy and `Streams.CursorKey`), the cluster configuration, the cluster-FSM-only keys (the deployment-apply, artifact-judgment, FSM-warning and directive-receipt keys), the drain ledger, the quorum heartbeat row and the ring state rows.
    /// INCLUDE: everything else, by name.
    static boolean excludesAetherKey(AetherKey key) {
        return switch (key) {
            case AetherKey.StreamCursorCheckpointKey _, AetherKey.Streams.CursorKey _, AetherKey.ClusterConfigKey _, AetherKey.DeploymentApplyKey _, AetherKey.ArtifactJudgmentKey _, AetherKey.FsmWarningKey _, AetherKey.DirectiveReceiptKey _, AetherKey.DrainLedgerKey _, AetherKey.QuorumHeartbeatKey _, AetherKey.RingStateKey _, AetherKey.AdmissionEpochKey _ -> true;
            case AetherKey.SliceDesiredKey _, AetherKey.SliceObservedKey _, AetherKey.NodeDepartureKey _, AetherKey.DeploymentEngineKey _, AetherKey.ActivationDirectiveKey _, AetherKey.AlertThresholdKey _, AetherKey.ApiKeyAuditKey _, AetherKey.ApiKeyKey _, AetherKey.AppBlueprintKey _, AetherKey.ArtifactContentKey _, AetherKey.ArtifactVersionsKey _, AetherKey.AutoHealStateKey _, AetherKey.BackupRestoreKey _, AetherKey.BlueprintStreamBindingsKey _, AetherKey.CapacityAdmissionKey _, AetherKey.CapacityLedgerKey _, AetherKey.CapacityReservationKey _, AetherKey.ClusterIncarnationKey _, AetherKey.CommunityKey _, AetherKey.CommunityPlacementAvailabilityKey _, AetherKey.CommunityPlacementOperationKey _, AetherKey.ConfigKey _, AetherKey.DeclaredRouteKey _, AetherKey.ConsumerAssignmentKey _, AetherKey.ConsumerGroupKey _, AetherKey.DeploymentKey _, AetherKey.DeploymentOutcomeKey _, AetherKey.DhtPartitionOwnershipKey _, AetherKey.DhtReplicationChangeKey _, AetherKey.DhtReplicationReportKey _, AetherKey.EndpointKey _, AetherKey.EntityArcWaiverKey _, AetherKey.EntityCheckpointKey _, AetherKey.EntityKeyspaceRegistrationKey _, AetherKey.EntitySeedOfferKey _, AetherKey.GossipKeyRotationKey _, AetherKey.GovernorAnnouncementKey _, AetherKey.HttpNodeRouteKey _, AetherKey.LogLevelKey _, AetherKey.NodeArtifactKey _, AetherKey.NodeIdHighWaterKey _, AetherKey.NodeIdentityKey _, AetherKey.NodeLeaseKey _, AetherKey.NodePlacementKey _, AetherKey.NodeRecordKey _, AetherKey.NodeReplacementKey _, AetherKey.NodeRoutesKey _, AetherKey.ObservabilityConfigKey _, AetherKey.PreviousVersionKey _, AetherKey.ProvisioningSlotKey _, AetherKey.ScheduledTaskClaimKey _, AetherKey.ScheduledTaskKey _, AetherKey.ScheduledTaskPauseKey _, AetherKey.ScheduledTaskStateKey _, AetherKey.SchemaMigrationLockKey _, AetherKey.SchemaVersionKey _, AetherKey.SliceNodeKey _, AetherKey.SliceTargetKey _, AetherKey.SpokesmanKey _, AetherKey.StorageStatusKey _, AetherKey.StreamConfigKey _, AetherKey.StreamPartitionOwnershipKey _, AetherKey.StreamPartitionRecoveryKey _, AetherKey.StreamRegistrationKey _, AetherKey.StreamRegistryHolderKey _, AetherKey.StreamRegistryKey _, AetherKey.TopicPublisherKey _, AetherKey.TopicSubscriptionKey _, AetherKey.UnconfirmedTerminationKey _, AetherKey.UpgradeRunKey _, AetherKey.VersionRoutingKey _, AetherKey.WorkflowClaimKey _, AetherKey.WorkflowRunKey _, AetherKey.GlobalGcSweepKey _, AetherKey.GlobalDeleteLogKey _, AetherKey.EncryptionMarkerKey _, AetherKey.EncryptionMarkerCoveredKey _, AetherKey.ArtifactPointerKey _, AetherKey.Streams.StreamNameIndexKey _, AetherKey.Streams.StreamDefKey _, AetherKey.Streams.PartitionMetaKey _, AetherKey.Streams.LandingMarkKey _, AetherKey.BackupRemoteKey _, AetherKey.Streams.ConsumerGroupKey _, AetherKey.Streams.EntityCheckpointKey _, AetherKey.Streams.StreamHolderKey _ -> false;
        };
    }
}
