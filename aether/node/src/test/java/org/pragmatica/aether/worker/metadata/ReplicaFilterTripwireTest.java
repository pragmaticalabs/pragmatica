// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.worker.metadata;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.node.NodeCodecs;
import org.pragmatica.aether.node.ReplicaIncarnationSource;
import org.pragmatica.aether.node.assembly.ReplicaFeedAssembly;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.SliceState;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.ReplicaFilter;
import org.pragmatica.aether.slice.stream.ConsumerGroupId;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamAddress;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.cluster.replica.ReplicaApplier;
import org.pragmatica.cluster.replica.ReplicaClientLimits;
import org.pragmatica.cluster.replica.ReplicaFeedClient;
import org.pragmatica.cluster.replica.ReplicaFeedMessage.ReplicaEntries;
import org.pragmatica.cluster.replica.ReplicaFeedMessage.ReplicaHeartbeat;
import org.pragmatica.cluster.replica.ReplicaFeedMessage.ReplicaRefused;
import org.pragmatica.cluster.replica.ReplicaFeedMessage.ReplicaSnapshotChunk;
import org.pragmatica.cluster.replica.ReplicaFeedMessage.ReplicaSnapshotRequest;
import org.pragmatica.cluster.replica.ReplicaFeedMessage.ReplicaSubscribe;
import org.pragmatica.cluster.replica.ReplicaFeedServer;
import org.pragmatica.cluster.replica.ReplicaReadiness;
import org.pragmatica.cluster.state.kvstore.CommitRing;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderAuthorized;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.rabia.SubmissionIds;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.FrameworkCodecs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/// TW-O1, TW-O2 and TW-O15 of the worker-replica-feed design (W-OBS). A worker holds a full KV replica minus an exclusion set:
/// `ReplicaFilter` classifies every `AetherKey` class INCLUDE or EXCLUDE, and TW-O15 pins that classification.
///
/// The `replicaHolds...` tests read the replica itself: a worker's store filled by a core's feed ([WorkerReplica]), once from the snapshot
/// and once from the live entries, because the store applies the filter to each separately. The other tests of a worker's view pin the
/// worker metadata projection (`WorkerMetadataIndex`), which has scopes of its own and does not ask the filter.
class ReplicaFilterTripwireTest {
    private static final NodeId WORKER = new NodeId("worker");
    private static final NodeId CORE = new NodeId("core");
    private static final Artifact ARTIFACT = Artifact.artifact("org.example:orders:1.0.0").unwrap();
    private static final ArtifactBase ARTIFACT_BASE = ArtifactBase.artifactBase("org.example:orders").unwrap();
    private static final BlueprintId BLUEPRINT = BlueprintId.blueprintId("org.example:blueprint:1.0.0").unwrap();
    private static final String OPAQUE = "opaque value: the unscoped arms of the projection never read it";

    /// The 22 `AetherKey` classes the projection gives NO scope (`WorkerMetadataIndex.scopesFor`, the arm that
    /// returns `Set.of()`), keyed by class name. The filter EXCLUDES two of them: `ClusterConfigKey` and `DirectiveReceiptKey`.
    private static Map<String, AetherKey> unscopedKeys() {
        var keys = new LinkedHashMap<String, AetherKey>();

        keys.put("DeploymentOutcomeKey", new AetherKey.DeploymentOutcomeKey(BLUEPRINT));
        keys.put("ArtifactVersionsKey", new AetherKey.ArtifactVersionsKey(ARTIFACT_BASE));
        keys.put("ArtifactContentKey", new AetherKey.ArtifactContentKey(ARTIFACT_BASE, "1.0.0", "slice.jar"));
        keys.put("DeploymentKey", new AetherKey.DeploymentKey("deployment-1"));
        keys.put("ApiKeyAuditKey", new AetherKey.ApiKeyAuditKey("entry-1"));
        keys.put("ClusterConfigKey", AetherKey.ClusterConfigKey.CURRENT);
        keys.put("ClusterIncarnationKey", new AetherKey.ClusterIncarnationKey());
        keys.put("DhtReplicationChangeKey", new AetherKey.DhtReplicationChangeKey());
        keys.put("DhtReplicationReportKey", new AetherKey.DhtReplicationReportKey(CORE));
        keys.put("StreamPartitionRecoveryKey", new AetherKey.StreamPartitionRecoveryKey("orders", 0));
        keys.put("CapacityLedgerKey", new AetherKey.CapacityLedgerKey());
        keys.put("CapacityReservationKey", new AetherKey.CapacityReservationKey(CORE));
        keys.put("NodeReplacementKey", new AetherKey.NodeReplacementKey(CORE));
        keys.put("UpgradeRunKey", new AetherKey.UpgradeRunKey());
        keys.put("UnconfirmedTerminationKey", new AetherKey.UnconfirmedTerminationKey(CORE));
        keys.put("CapacityAdmissionKey", new AetherKey.CapacityAdmissionKey(CORE));
        keys.put("CommunityPlacementAvailabilityKey", new AetherKey.CommunityPlacementAvailabilityKey("community-1", "source-1", Option.none()));
        keys.put("ProvisioningSlotKey", new AetherKey.ProvisioningSlotKey("slot-1"));
        keys.put("AutoHealStateKey", new AetherKey.AutoHealStateKey());
        keys.put("NodeIdHighWaterKey", new AetherKey.NodeIdHighWaterKey("src", "core"));
        keys.put("NodeLeaseKey", AetherKey.NodeLeaseKey.nodeLeaseKey(CORE));
        keys.put("DirectiveReceiptKey", new AetherKey.DirectiveReceiptKey(CORE));

        return keys;
    }

    /// Every key and value the worker's projection would carry: the union of the scopes a worker selects.
    private static List<StructuredKey> workerView(WorkerMetadataIndex index) {
        return index.scopesForWorker(WORKER)
                    .stream()
                    .flatMap(scope -> index.snapshot(scope)
                                           .keySet()
                                           .stream())
                    .toList();
    }

    @Test
    void unscopedKeyClasses_enterNoWorkerScope_today() {
        var index = WorkerMetadataIndex.workerMetadataIndex();
        var keys = unscopedKeys();

        // Positive control: the instrument CAN see a scoped key. A scoped put raises the index revision and the key
        // lands in the worker's view; without this, "revision did not move" would also hold for a dead index.
        var control = new AetherKey.LogLevelKey("org.example");

        index.put(control, OPAQUE);
        assertThat(index.revision()).as("control: a scoped key moves the revision").isPositive();
        assertThat(workerView(index)).as("control: a scoped key reaches the worker's view").contains(control);

        var before = index.revision();

        keys.forEach((name, key) -> index.put(key, OPAQUE));

        assertThat(keys).as("the 22 key classes the projection leaves unscoped (TW-O1)").hasSize(22);
        assertThat(index.revision()).as("TW-O1: an unscoped key moves no scope revision, so none of the 22 is in any scope").isEqualTo(before);
        assertThat(workerView(index)).as("TW-O1: none of the 22 reaches a worker through the projection")
                                     .doesNotContainAnyElementsOf(keys.values());
    }

    /// O3-1: `NodeIdentityKey` is classified as `CapacityReservationKey` is (q4 7.1.2): the projection gives it no scope, and the filter does not EXCLUDE
    /// it. A scope moves what a worker selects, so a GLOBAL or per-node scope on the record would ship every node record to every worker.
    @Test
    void nodeIdentityKey_entersNoWorkerScope_likeTheReservationItReplaces() {
        var index = WorkerMetadataIndex.workerMetadataIndex();
        var control = new AetherKey.LogLevelKey("org.example");

        index.put(control, OPAQUE);
        var before = index.revision();
        var identity = new AetherKey.NodeIdentityKey(CORE);
        var reservation = new AetherKey.CapacityReservationKey(CORE);

        index.put(identity, OPAQUE);
        index.put(reservation, OPAQUE);

        assertThat(workerView(index)).as("control: a scoped key reaches the worker").contains(control);
        assertThat(index.revision()).as("neither record moves a scope revision").isEqualTo(before);
        assertThat(workerView(index)).as("neither record is in a worker scope").doesNotContain(identity, reservation);
        assertThat(ReplicaFilter.replicaFilter().excludes(identity)).as("INCLUDED, as the reservation is").isEqualTo(ReplicaFilter.replicaFilter().excludes(reservation)).isFalse();
    }

    /// The engine marker is INCLUDED: a worker's engine marker guard reads it from the replica, so a worker of the other engine refuses itself on
    /// positive evidence. Mutation: move `DeploymentEngineKey` to the EXCLUDE arm and this goes red.
    @Test
    void deploymentEngineMarker_isIncluded_soAWorkersGuardSeesTheClustersEngine() {
        assertThat(ReplicaFilter.replicaFilter().excludes(AetherKey.DeploymentEngineKey.deploymentEngineKey())).as("the engine marker reaches the worker replica")
                                                                                                         .isFalse();
    }

    /// #3389: the declared-route row is INCLUDED and enters the scope of its artifact, so a worker holding the artifact reads the route's declared
    /// state from its replica. Mutation: move `DeclaredRouteKey` to the EXCLUDE arm, or drop its `scopesFor` arm, and this goes red.
    @Test
    void declaredRouteKey_isIncluded_andEntersTheScopeOfItsArtifact() {
        var index = WorkerMetadataIndex.workerMetadataIndex();
        var key = AetherKey.DeclaredRouteKey.declaredRouteKey(ARTIFACT, "GET", "/orders/{id}").unwrap();

        index.put(key, OPAQUE);

        assertThat(ReplicaFilter.replicaFilter().excludes(key)).as("the declared-route row reaches the worker replica").isFalse();
        assertThat(index.snapshot("artifact:" + ARTIFACT.base().asString())).as("scoped by its artifact").containsKey(key);
    }

    /// F3 (P3-D, know `23ca0fd65f` D.2): the node FSM's two key families reach a worker over the replica feed: its goals (`SliceDesiredKey`) and
    /// the observed rows, its own echo included (`SliceObservedKey`). The cluster FSM's own families do not. MT: either family moved back to
    /// EXCLUDE is red here.
    @Test
    void theNodeFsmKeys_areIncluded_andTheClusterFsmKeysAreNot() {
        var filter = ReplicaFilter.replicaFilter();

        assertThat(filter.excludes(AetherKey.SliceDesiredKey.sliceDesiredKey(CORE, ARTIFACT))).as("a worker's goals").isFalse();
        assertThat(filter.excludes(AetherKey.SliceObservedKey.sliceObservedKey(CORE, ARTIFACT))).as("the observed rows, the own echo included").isFalse();
        assertThat(filter.excludes(instanceOf(AetherKey.DeploymentApplyKey.class))).as("cluster FSM only").isTrue();
        assertThat(filter.excludes(instanceOf(AetherKey.ArtifactJudgmentKey.class))).as("cluster FSM only").isTrue();
        assertThat(filter.excludes(instanceOf(AetherKey.NodeDepartureKey.class))).as("INCLUDED (F5a, know 63ff3388bd): a worker's traffic feed binds departures").isFalse();
        assertThat(filter.excludes(instanceOf(AetherKey.FsmWarningKey.class))).as("cluster FSM only (#2834)").isTrue();
        assertThat(filter.excludes(instanceOf(AetherKey.DirectiveReceiptKey.class))).as("cluster FSM only (#3828)").isTrue();
        assertThat(filter.excludes(AetherKey.AdmissionEpochKey.INSTANCE)).as("cluster FSM only (#4226 I-EPOCH)").isTrue();
    }

    /// Membership Wave 1, lane L2 (Q13, seams S4): the node record is INCLUDED (one row per core) and gives the projection no scope, as
    /// `NodeIdentityKey` does; the quorum heartbeat row is EXCLUDED and gives no scope. Mutation: move `QuorumHeartbeatKey` to the INCLUDE arm
    /// (the default for a new key) and the second assertion goes red.
    @Test
    void nodeRecordKey_isIncluded_andQuorumHeartbeatKey_isExcluded_andNeitherEntersAWorkerScope() {
        var index = WorkerMetadataIndex.workerMetadataIndex();
        var control = new AetherKey.LogLevelKey("org.example");

        index.put(control, OPAQUE);
        var before = index.revision();
        var record = AetherKey.NodeRecordKey.nodeRecordKey(CORE);
        var heartbeat = AetherKey.QuorumHeartbeatKey.INSTANCE;

        index.put(record, OPAQUE);
        index.put(heartbeat, OPAQUE);

        assertThat(workerView(index)).as("control: a scoped key reaches the worker").contains(control);
        assertThat(index.revision()).as("neither row moves a scope revision").isEqualTo(before);
        assertThat(ReplicaFilter.replicaFilter().excludes(record)).as("the node record is replicated to workers").isFalse();
        assertThat(ReplicaFilter.replicaFilter().excludes(heartbeat)).as("the heartbeat row is core-only").isTrue();
    }

    /// TW-O1 on the replica. The two excluded classes are written out, not asked of the filter. Mutation: move `DirectiveReceiptKey` or
    /// `ClusterConfigKey` to the INCLUDE arm of `ReplicaFilter`, or any of the other 20 to the EXCLUDE arm.
    @Test
    void replicaHoldsEveryKeyOutsideTheFilter_andNoneInsideIt() {
        var keys = unscopedKeys();
        var excluded = List.of(keys.get("ClusterConfigKey"), keys.get("DirectiveReceiptKey"));
        var included = keys.values().stream().filter(key -> !excluded.contains(key)).toList();

        assertThat(included).as("control: 20 of the 22 classes are expected in the replica").hasSize(20);
        assertThat(replicaFromSnapshot(keys.values())).as("the replica installed from the feed's snapshot")
                                                      .containsAll(included)
                                                      .doesNotContainAnyElementsOf(excluded);
        assertThat(replicaFromEntries(keys.values())).as("the replica applied from the feed's live entries")
                                                     .containsAll(included)
                                                     .doesNotContainAnyElementsOf(excluded);
    }

    /// The rows of one consumed stream: the artifact on the worker, the registration of its consumer, and that consumer's cursor checkpoint.
    private static List<AetherKey> streamKeys() {
        var method = MethodName.methodName("onOrder").unwrap();

        return List.of(new AetherKey.NodeArtifactKey(WORKER, ARTIFACT),
                       new AetherKey.StreamRegistrationKey("orders", "orders-config", ARTIFACT, method),
                       new AetherKey.StreamCursorCheckpointKey("orders", 0, "billing"));
    }

    private static List<StructuredKey> streamScopedWorkerView(WorkerMetadataIndex index) {
        streamKeys().forEach(key -> index.put(key, OPAQUE));

        return workerView(index);
    }

    @Test
    void streamCursorCheckpoint_reachesAWorkerThroughItsStreamScope_today() {
        var index = WorkerMetadataIndex.workerMetadataIndex();
        var view = streamScopedWorkerView(index);

        assertThat(view).as("control: the stream registration reaches the worker through its artifact")
                        .anyMatch(key -> key instanceof AetherKey.StreamRegistrationKey);
        assertThat(view).as("TW-O2: the projection carries the cursor checkpoint through stream:orders; the replica does not (replicaHoldsNoStreamCursorCheckpoint)")
                        .anyMatch(key -> key instanceof AetherKey.StreamCursorCheckpointKey);
    }

    /// TW-O2 on the replica. Mutation: move `StreamCursorCheckpointKey` to the INCLUDE arm of `ReplicaFilter`.
    @Test
    void replicaHoldsNoStreamCursorCheckpoint() {
        assertNoCursorCheckpoint(replicaFromSnapshot(streamKeys()));
        assertNoCursorCheckpoint(replicaFromEntries(streamKeys()));
    }

    private static void assertNoCursorCheckpoint(Set<StructuredKey> replica) {
        assertThat(replica).as("cursor checkpoints are excluded from the worker replica (owner ruling): declarative consumers are core-only, programmatic ones read through forwarded batches")
                           .noneMatch(key -> key instanceof AetherKey.StreamCursorCheckpointKey);
        assertThat(replica).as("the consumer assignment and the registration stay in the replica")
                           .anyMatch(key -> key instanceof AetherKey.NodeArtifactKey)
                           .anyMatch(key -> key instanceof AetherKey.StreamRegistrationKey);
    }

    /// The keys a worker's replica holds when a core committed `keys` before the worker subscribed: they travel in the snapshot.
    private static Set<StructuredKey> replicaFromSnapshot(Collection<AetherKey> keys) {
        var replica = new WorkerReplica();

        replica.commit(keys);
        replica.subscribe();

        return replica.keys();
    }

    /// The keys a worker's replica holds when a core commits `keys` after the worker's snapshot is installed: they travel as live entries.
    private static Set<StructuredKey> replicaFromEntries(Collection<AetherKey> keys) {
        var replica = new WorkerReplica();

        replica.subscribe();
        replica.commit(keys);

        return replica.keys();
    }

    /// A core's store and a worker's store joined by the feed as a node wires it: the core serves through [ReplicaFeedAssembly#replicaFeed], the
    /// worker follows it with a [ReplicaFeedClient] over its [ReplicaApplier], and the snapshot is encoded by the node's codec. Only the
    /// transport is replaced: a message is handed to the other side directly.
    private static final class WorkerReplica {
        private static final AetherKey LAST = new AetherKey.LogLevelKey("committed.last");
        private static final LeaderValue LEADER = LeaderValue.leaderValue(CORE, 1L);
        private static final Epoch ASSIGNED = new Epoch(1L, 1L, 1L);

        private final KVStore<AetherKey, AetherValue> core = store();
        private final KVStore<AetherKey, AetherValue> worker = store();
        private final ReplicaFeedServer<AetherKey, AetherValue> server = ReplicaFeedAssembly.replicaFeed(CORE,
                                                                                                       core,
                                                                                                       this::toWorker,
                                                                                                       () -> true,
                                                                                                       _ -> true,
                                                                                                       _ -> true,
                                                                                                       new ArrayList<>(),
                                                                                                       _ -> {});
        private final ReplicaFeedClient<AetherKey, AetherValue> client = client();
        private long revision;

        private WorkerReplica() {
            apply(List.of(election()));
            commit(List.of(new AetherKey.ClusterIncarnationKey()));
        }

        /// The leader is a row of the same store, under a key that is not an `AetherKey`.
        @SuppressWarnings("unchecked")
        private static KVCommand<AetherKey> election() {
            return (KVCommand<AetherKey>) (KVCommand<?>) new KVCommand.Put<>(LeaderKey.INSTANCE, LEADER);
        }

        private static KVStore<AetherKey, AetherValue> store() {
            var codec = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());

            return new KVStore<>(MessageRouter.mutable(),
                                 codec,
                                 codec,
                                 ReplicaFilter.replicaFilter(),
                                 ReplicaIncarnationSource.replicaIncarnationSource(),
                                 CommitRing.DEFAULT_BUDGET_BYTES);
        }

        private ReplicaFeedClient<AetherKey, AetherValue> client() {
            var limits = ReplicaClientLimits.DEFAULT;
            var applier = ReplicaApplier.replicaApplier(worker, limits.bufferBytes(), SubmissionIds.submissionIds());
            var readiness = ReplicaReadiness.replicaReadiness(System::nanoTime, applier::position, () -> true, () -> true, _ -> {}, limits);
            var serial = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("replica-filter-test").factory());

            return ReplicaFeedClient.replicaFeedClient(WORKER,
                                                       applier,
                                                       readiness,
                                                       this::toCore,
                                                       () -> List.of(CORE),
                                                       serial,
                                                       System::nanoTime,
                                                       limits,
                                                       () -> {},
                                                       new ReplicaFeedClient.GovernorArm(() -> false, Option::none));
        }

        /// Commits each key the way production writes it: a [LeaderAuthorized] value in a leader transaction, any other by a plain put. The store
        /// drops a write it does not admit without a word, and a key the core never held would pass for one the filter left out, hence the control.
        void commit(Collection<AetherKey> keys) {
            var rows = keys.stream().flatMap(WorkerReplica::withMate).toList();
            var puts = rows.stream().filter(key -> !leaderWrites(key)).map(WorkerReplica::put);
            var byLeader = rows.stream().filter(WorkerReplica::leaderWrites).toList();
            var transactions = byLeader.isEmpty() ? Stream.<KVCommand<AetherKey>>empty() : Stream.of(transaction(byLeader));

            apply(Stream.concat(puts, transactions).toList());
            assertThat(Set.<StructuredKey>copyOf(core.snapshot().keySet())).as("control: the core's store holds every committed key").containsAll(keys);
        }

        private void apply(List<KVCommand<AetherKey>> commands) {
            revision++;
            core.processCommitted(core.createBatch(commands), revision);
            core.onPhaseCompleted(revision);
        }

        /// A key with the row the store admits it only beside: a receipt enters in the transaction that issues the directive, a cursor checkpoint
        /// is written by the committed assignee of its group.
        private static Stream<AetherKey> withMate(AetherKey key) {
            return switch (key) {
                case AetherKey.DirectiveReceiptKey receipt -> Stream.of(new AetherKey.ActivationDirectiveKey(receipt.nodeId()), receipt);
                case AetherKey.StreamCursorCheckpointKey cursor -> Stream.of(new AetherKey.ConsumerAssignmentKey(cursor.streamName(),
                                                                                                                cursor.partitionIndex(),
                                                                                                                cursor.consumerGroup()),
                                                                             cursor);
                default -> Stream.of(key);
            };
        }

        private static boolean leaderWrites(AetherKey key) {
            return key instanceof AetherKey.ActivationDirectiveKey || valueOf(key) instanceof LeaderAuthorized;
        }

        private static KVCommand<AetherKey> put(AetherKey key) {
            return new KVCommand.Put<>(key, valueOf(key));
        }

        private static KVCommand<AetherKey> transaction(List<AetherKey> rows) {
            var mutations = rows.stream()
                                .map(key -> new KVCommand.Mutation<>(key, Option.none(), Option.some(valueOf(key))))
                                .toList();

            return new KVCommand.LeaderTransaction<>(mutations.getFirst().key(), "replica-filter-test", LEADER, List.of(), mutations);
        }

        /// A value of the key's own type: the store refuses any other.
        private static AetherValue valueOf(AetherKey key) {
            return switch (key) {
                case AetherKey.DeploymentOutcomeKey _ -> AetherValue.DeploymentOutcomeValue.succeeded(1L);
                case AetherKey.ArtifactVersionsKey _ -> AetherValue.ArtifactVersionsValue.empty();
                case AetherKey.ArtifactContentKey _ -> new AetherValue.ArtifactContentValue(1L, "md5", "sha1", "sha256", 1L, new byte[]{1});
                case AetherKey.DeploymentKey deployment -> deployment(deployment.deploymentId());
                case AetherKey.ApiKeyAuditKey _ -> AetherValue.ApiKeyAuditValue.apiKeyAuditValue("key-1", AetherValue.ApiKeyAuditValue.ACTION_CREATED, "operator");
                case AetherKey.ClusterConfigKey _ -> AetherValue.ClusterConfigValue.bootstrapSeed("cluster", "1.0.0", List.of(), 3, 5, "local", 1L);
                case AetherKey.ClusterIncarnationKey _ -> AetherValue.ClusterIncarnationValue.genesis("lineage", "id-A");
                case AetherKey.DhtReplicationChangeKey _ -> new AetherValue.DhtReplicationChangeValue(1L, 3, 2, 2, 2, 3, AetherValue.DhtReplicationStage.APPLYING, 1L, false);
                case AetherKey.DhtReplicationReportKey _ -> new AetherValue.DhtReplicationReportValue(1L, 1L, true);
                case AetherKey.StreamPartitionRecoveryKey _ -> new AetherValue.StreamPartitionRecoveryValue(AetherValue.PartitionRecoveryState.CONSISTENT, Set.of());
                case AetherKey.CapacityLedgerKey _ -> new AetherValue.CapacityLedgerValue(1, 1L, true);
                case AetherKey.CapacityReservationKey _ -> new AetherValue.CapacityReservationValue("source-1", "binding", "core", AetherValue.CapacityReservationPhase.DISPATCHED);
                case AetherKey.NodeReplacementKey _ -> new AetherValue.NodeReplacementValue(WORKER, "core", AetherValue.NodeReplacementPhase.PROVISIONING, 1L);
                case AetherKey.UpgradeRunKey _ -> new AetherValue.UpgradeRunValue("1.0.1", List.of(CORE), 0, "", AetherValue.UpgradeRunState.RUNNING, AetherValue.UpgradeStop.NONE, "", 1L, 1L, 1L);
                case AetherKey.UnconfirmedTerminationKey _ -> new AetherValue.UnconfirmedTerminationValue("timeout", false, false);
                case AetherKey.CapacityAdmissionKey _ -> new AetherValue.CapacityAdmissionValue(1L);
                case AetherKey.CommunityPlacementAvailabilityKey _ -> new AetherValue.CommunityPlacementAvailabilityValue("policy", "binding", WORKER, 1L, 1);
                case AetherKey.ProvisioningSlotKey _ -> AetherValue.ProvisioningSlotValue.provisioningSlotValue(1L);
                case AetherKey.AutoHealStateKey _ -> AetherValue.AutoHealStateValue.autoHealStateValue(true, "enabled");
                case AetherKey.NodeIdHighWaterKey _ -> new AetherValue.NodeIdHighWaterValue(1);
                case AetherKey.NodeLeaseKey _ -> AetherValue.NodeLeaseValue.nodeLeaseValue(1L);
                case AetherKey.DirectiveReceiptKey _ -> AetherValue.DirectiveReceiptValue.directiveReceiptValue(AetherValue.ActivationDirectiveValue.CORE);
                case AetherKey.ActivationDirectiveKey _ -> AetherValue.ActivationDirectiveValue.core();
                case AetherKey.NodeArtifactKey _ -> AetherValue.NodeArtifactValue.nodeArtifactValue(SliceState.ACTIVE);
                case AetherKey.StreamRegistrationKey _ -> AetherValue.StreamRegistrationValue.streamRegistrationValue(WORKER, "billing", false, "Order");
                case AetherKey.ConsumerAssignmentKey _ -> assignment();
                case AetherKey.StreamCursorCheckpointKey _ -> AetherValue.StreamCursorCheckpointValue.streamCursorCheckpointValue(1L, assignment().token());
                case AetherKey.LogLevelKey _ -> AetherValue.LogLevelValue.logLevelValue("org.example", "DEBUG");
                default -> throw new AssertionError("no value for this key: " + key);
            };
        }

        private static AetherValue deployment(String id) {
            return AetherValue.DeploymentValue.deploymentValue(id, BLUEPRINT.asString(), "1.0.0", "1.0.1", "ROLLING", "DEPLOYING", "1:1", List.of(), List.of(), "", "", ARTIFACT.asString(), 1, 1L, 1L);
        }

        private static AetherValue.ConsumerAssignmentValue assignment() {
            return AetherValue.ConsumerAssignmentValue.consumerAssignmentValue(CORE, ASSIGNED, 1L, HlcTimestamp.ZERO, Option.none());
        }

        void subscribe() {
            client.tick();
            await().atMost(Duration.ofSeconds(10))
                   .untilAsserted(() -> assertThat(client.counters()).as("the snapshot is installed").containsEntry("replica_snapshots_installed_total", 1L));
        }

        /// Commits one more key and waits for it: the feed applies commits in order, so everything committed before it was fed or left out by then.
        Set<StructuredKey> keys() {
            commit(List.of(LAST));
            await().atMost(Duration.ofSeconds(10)).until(() -> {
                server.tick();

                return worker.snapshot().containsKey(LAST);
            });
            assertThat(client.counters()).as("no second snapshot: what was committed after the first came as entries").containsEntry("replica_snapshots_installed_total", 1L);

            return Set.copyOf(worker.snapshot().keySet());
        }

        private void toWorker(NodeId peer, ProtocolMessage message) {
            switch (message) {
                case ReplicaEntries entries -> client.onEntries(entries);
                case ReplicaHeartbeat heartbeat -> client.onHeartbeat(heartbeat);
                case ReplicaRefused refused -> client.onRefused(refused);
                case ReplicaSnapshotChunk chunk -> client.onSnapshotChunk(chunk);
                default -> throw new AssertionError("not a message a worker receives: " + message);
            }
        }

        private void toCore(NodeId peer, ProtocolMessage message) {
            switch (message) {
                case ReplicaSubscribe subscribe -> server.onSubscribe(subscribe);
                case ReplicaSnapshotRequest request -> server.onSnapshotRequest(request);
                default -> throw new AssertionError("not a message a core receives: " + message);
            }
        }
    }

    /// TW-O15, flipped by W1. The filter is an exhaustive `switch` over the sealed `AetherKey` with no default, so a new key class does not
    /// compile until it is classified: that property is the compiler's, and a reflection test cannot add to it. What the test pins is the
    /// classification itself, on the classes the worker projection never saw (the 22 that had no scope) plus the excluded ones, and the
    /// fail-closed rule for a key type the filter does not know.
    @Test
    void theFilterClassifiesTheKeyClasses_andFailsClosedOnAnUnknownKeyType() {
        var filter = ReplicaFilter.replicaFilter();
        var excluded = unscopedKeys().entrySet().stream().filter(entry -> filter.excludes(entry.getValue())).map(Map.Entry::getKey).toList();

        assertThat(excluded).as("of the 22 classes the projection left unscoped only the cluster configuration (credentials in its TOML) and the directive receipt (cluster FSM only, #3828) are EXCLUDED").containsExactlyInAnyOrder("ClusterConfigKey", "DirectiveReceiptKey");
        assertThat(filter.excludes(new AetherKey.StreamCursorCheckpointKey("orders", 0, "billing"))).as("cursor checkpoints are EXCLUDED").isTrue();
        assertThat(filter.excludes(org.pragmatica.cluster.state.kvstore.LeaderKey.INSTANCE)).as("the leader key is INCLUDED").isFalse();

        var before = filter.foreignKeyExclusions();

        assertThat(filter.excludes(new StructuredKey() {})).as("a key family the filter does not know is EXCLUDED").isTrue();
        assertThat(filter.foreignKeyExclusions()).as("and counted").isEqualTo(before + 1);
    }

    /// DHT Wave 1 D3: the sweep stamp, the delete log, the encryption marker and the artifact pointer are INCLUDED. GLOBAL_STORAGE workers read the
    /// delete log and the sweep stamp from their replica, and the pointer and marker are cluster-wide facts a worker's storage reads. None enters a
    /// projection scope, as `NodeRecordKey` does not.
    @Test
    void dhtCoreKeys_areIncluded_andEnterNoWorkerScope() {
        var index = WorkerMetadataIndex.workerMetadataIndex();
        var control = new AetherKey.LogLevelKey("org.example");

        index.put(control, OPAQUE);
        var before = index.revision();
        var keys = List.<AetherKey>of(AetherKey.GlobalGcSweepKey.globalGcSweepKey(),
                                      AetherKey.GlobalDeleteLogKey.globalDeleteLogKey(7).unwrap(),
                                      AetherKey.EncryptionMarkerKey.forNamespace("orders-ns").unwrap(),
                                      AetherKey.EncryptionMarkerCoveredKey.forNamespace("orders-ns").unwrap(),
                                      AetherKey.ArtifactPointerKey.artifactPointerKey(ARTIFACT_BASE, "1.0.0", "slice.jar").unwrap());

        keys.forEach(key -> index.put(key, OPAQUE));

        assertThat(workerView(index)).as("control: a scoped key reaches the worker").contains(control);
        assertThat(index.revision()).as("none of the five moves a scope revision").isEqualTo(before);
        assertThat(keys).as("each is replicated to workers").noneMatch(key -> ReplicaFilter.replicaFilter().excludes(key));
    }

    /// Streams Wave 1 lane K: `Streams.CursorKey` is EXCLUDED as the legacy cursor checkpoint is (declarative consumers are core-only); the other seven
    /// `Streams` keys are INCLUDED, and the cluster-wide `BackupRemoteKey` (#2981) is INCLUDED beside them; none enters a worker scope (no worker reads them yet).
    @Test
    void streamsKeys_areIncluded_exceptTheCursor_andEnterNoWorkerScope() {
        var index = WorkerMetadataIndex.workerMetadataIndex();
        var control = new AetherKey.LogLevelKey("org.example");

        index.put(control, OPAQUE);
        var before = index.revision();
        var uid = StreamUid.streamUid(11L, 22L);
        var group = ConsumerGroupId.consumerGroupId("orders", "fold");
        var included = List.<AetherKey>of(AetherKey.Streams.StreamNameIndexKey.streamNameIndexKey(StreamAddress.streamAddress("orders:events:1.0.0").unwrap()),
                                          AetherKey.Streams.StreamDefKey.streamDefKey(uid),
                                          AetherKey.Streams.PartitionMetaKey.partitionMetaKey(uid, 0).unwrap(),
                                          AetherKey.Streams.LandingMarkKey.landingMarkKey(uid, 0).unwrap(),
                                          AetherKey.Streams.DeclaredLossKey.declaredLossKey(uid, 0, OwnerEpoch.ownerEpoch(1L, 1L).unwrap()).unwrap(),
                                          AetherKey.BackupRemoteKey.INSTANCE,
                                          AetherKey.Streams.ConsumerGroupKey.consumerGroupKey(uid, group),
                                          AetherKey.Streams.EntityCheckpointKey.entityCheckpointKey(uid, 0).unwrap(),
                                          AetherKey.Streams.StreamHolderKey.streamHolderKey(uid, NodeId.nodeId("core-1").unwrap(), Artifact.artifact("org.example:orders:1.0.0").unwrap(), 0L).unwrap());
        var cursor = AetherKey.Streams.CursorKey.cursorKey(uid, group, 0).unwrap();

        included.forEach(key -> index.put(key, OPAQUE));
        index.put(cursor, OPAQUE);

        assertThat(workerView(index)).as("control: a scoped key reaches the worker").contains(control);
        assertThat(index.revision()).as("none of the nine moves a scope revision").isEqualTo(before);
        assertThat(included).as("eight are replicated to workers").noneMatch(key -> ReplicaFilter.replicaFilter().excludes(key));
        assertThat(ReplicaFilter.replicaFilter().excludes(cursor)).as("the cursor is EXCLUDED").isTrue();
    }

    /// Every concrete `AetherKey` class, found by walking the sealed hierarchy from `AetherKey.getPermittedSubclasses()`.
    private static List<Class<?>> everyAetherKeyClass() {
        var classes = new java.util.ArrayList<Class<?>>();

        collectConcrete(AetherKey.class, classes);

        return classes;
    }

    private static void collectConcrete(Class<?> type, List<Class<?>> classes) {
        if (!type.isSealed()) {
            classes.add(type);

            return;
        }

        for (var permitted : type.getPermittedSubclasses()) {
            collectConcrete(permitted, classes);
        }
    }

    /// An instance of a key class with no constructor run: the filter's switch reads only the runtime class, so the components do not matter.
    private static AetherKey instanceOf(Class<?> keyClass) {
        try {
            var field = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");

            field.setAccessible(true);
            var unsafe = field.get(null);

            return (AetherKey) unsafe.getClass().getMethod("allocateInstance", Class.class).invoke(unsafe, keyClass);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("cannot instantiate " + keyClass.getName(), e);
        }
    }

    /// TW-O15, the full classification: every `AetherKey` class in the sealed hierarchy, not a sample, is classified, and the EXCLUDE set is
    /// exactly the stream cursor checkpoints, the cluster configuration, the cluster-FSM-only keys (P3-D, F3; #2834; the directive receipt, #3828), the drain ledger (#3413), the core-only quorum heartbeat row (membership L2) and the core-only ring state rows (membership L5b1, A-6). Mutation: move
    /// any other class (say `SliceTargetKey`) to EXCLUDE, and the set has an extra member.
    @Test
    void everyAetherKeyClass_isIncluded_exceptTheCheckpointsTheConfigurationAndTheClusterFsmKeys() {
        var classes = everyAetherKeyClass();
        var excluded = classes.stream()
                              .filter(keyClass -> ReplicaFilter.replicaFilter().excludes(instanceOf(keyClass)))
                              .map(Class::getSimpleName)
                              .collect(Collectors.toSet());

        assertThat(classes).as("control: the walk reaches the whole hierarchy, the 22 classes of TW-O1 among them")
                           .hasSizeGreaterThan(60)
                           .extracting(Class::getSimpleName)
                           .containsAll(unscopedKeys().keySet());
        assertThat(excluded).as("the EXCLUDE set, over every AetherKey class").containsExactlyInAnyOrder("StreamCursorCheckpointKey", "ClusterConfigKey", "DeploymentApplyKey", "ArtifactJudgmentKey", "FsmWarningKey", "DirectiveReceiptKey", "DrainLedgerKey", "QuorumHeartbeatKey", "RingStateKey", "CursorKey", "AdmissionEpochKey");
    }

    /// The ring's byte measure sizes a key by `asString()` (R-07). `StructuredKey` gives a default for key families with no canonical text;
    /// `AetherKey` re-declares it abstract, so every `AetherKey` class implements its own and none reaches that default.
    @Test
    void everyAetherKeyClass_declaresItsOwnAsString() {
        var inheriting = everyAetherKeyClass().stream()
                                              .filter(keyClass -> !declaresAsString(keyClass))
                                              .map(Class::getSimpleName)
                                              .toList();

        assertThat(inheriting).as("AetherKey classes without their own asString()").isEmpty();
    }

    private static boolean declaresAsString(Class<?> keyClass) {
        try {
            return !java.lang.reflect.Modifier.isAbstract(keyClass.getDeclaredMethod("asString").getModifiers());
        } catch (NoSuchMethodException _) {
            return false;
        }
    }
}
