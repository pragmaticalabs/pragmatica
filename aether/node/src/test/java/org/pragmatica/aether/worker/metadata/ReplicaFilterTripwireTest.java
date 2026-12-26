// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.worker.metadata;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.ReplicaFilter;
import org.pragmatica.aether.slice.stream.ConsumerGroupId;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamAddress;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;

/// Worker-replica tripwires TW-O1, TW-O2 and TW-O15 of the worker-replica-feed design (W-OBS). Each is an ENABLED
/// test of today's behaviour of the worker metadata projection (`WorkerMetadataIndex`, the only per-worker view of
/// the KV at this commit), with the real assertion of the target design `@Disabled` beside it.
///
/// The target is a worker holding a full KV replica minus an exclusion set: `ReplicaFilter` classifies every
/// `AetherKey` class INCLUDE or EXCLUDE, and the initial EXCLUDE set is the stream cursor checkpoints and the
/// cluster configuration. The filter exists (W1) and TW-O15 pins it; the worker replica does not exist yet, so the
/// real assertions of TW-O1/O2 are written against the projection, the only per-worker view: "the worker's view holds
/// the key" stands in for "the replica holds the key". The PR that lands the worker replica (W3/W4) enables them and
/// re-points them at the replica; the enabled halves are deleted then, because they pin behaviour that is meant to change.
class ReplicaFilterTripwireTest {
    private static final NodeId WORKER = new NodeId("worker");
    private static final NodeId CORE = new NodeId("core");
    private static final Artifact ARTIFACT = Artifact.artifact("org.example:orders:1.0.0").unwrap();
    private static final ArtifactBase ARTIFACT_BASE = ArtifactBase.artifactBase("org.example:orders").unwrap();
    private static final BlueprintId BLUEPRINT = BlueprintId.blueprintId("org.example:blueprint:1.0.0").unwrap();
    private static final String OPAQUE = "opaque value: the unscoped arms of the projection never read it";

    /// The 22 `AetherKey` classes the projection gives NO scope (`WorkerMetadataIndex.scopesFor`, the arm that
    /// returns `Set.of()`), keyed by class name. `ClusterConfigKey` is the one the design keeps EXCLUDED.
    private static Map<String, StructuredKey> unscopedKeys() {
        var keys = new LinkedHashMap<String, StructuredKey>();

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
        assertThat(workerView(index)).as("TW-O1: none of the 22 reaches a worker today; W1 replaces this with the ReplicaFilter assertion (enable replicaHoldsEveryKeyOutsideTheFilter)")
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

    @Disabled("enable at W3/W4 (worker replica): when the worker holds a full replica minus the exclusion set, re-point workerView at the filtered replica")
    @Test
    void replicaHoldsEveryKeyOutsideTheFilter_andNoneInsideIt() {
        var index = WorkerMetadataIndex.workerMetadataIndex();
        var keys = unscopedKeys();

        keys.forEach((name, key) -> index.put(key, OPAQUE));

        var view = workerView(index);
        var excluded = Map.of("ClusterConfigKey", keys.get("ClusterConfigKey"));
        var included = keys.entrySet()
                           .stream()
                           .filter(entry -> !excluded.containsKey(entry.getKey()))
                           .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));

        assertThat(view).as("every key class outside ReplicaFilter's EXCLUDE set is in the replica: %s", included.keySet())
                        .containsAll(included.values());
        assertThat(view).as("ClusterConfigKey (may carry credentials in its TOML) is excluded by key")
                        .doesNotContainAnyElementsOf(excluded.values());
    }

    private static List<StructuredKey> streamScopedWorkerView(WorkerMetadataIndex index) {
        var method = MethodName.methodName("onOrder").unwrap();

        index.put(new AetherKey.NodeArtifactKey(WORKER, ARTIFACT), OPAQUE);
        index.put(new AetherKey.StreamRegistrationKey("orders", "orders-config", ARTIFACT, method), OPAQUE);
        index.put(new AetherKey.StreamCursorCheckpointKey("orders", 0, "billing"), OPAQUE);

        return workerView(index);
    }

    @Test
    void streamCursorCheckpoint_reachesAWorkerThroughItsStreamScope_today() {
        var index = WorkerMetadataIndex.workerMetadataIndex();
        var view = streamScopedWorkerView(index);

        assertThat(view).as("control: the stream registration reaches the worker through its artifact")
                        .anyMatch(key -> key instanceof AetherKey.StreamRegistrationKey);
        assertThat(view).as("TW-O2: the cursor checkpoint reaches a worker through stream:orders, so an exclusion has to be introduced, it is not the default")
                        .anyMatch(key -> key instanceof AetherKey.StreamCursorCheckpointKey);
    }

    @Disabled("enable at W3/W4 (worker replica): when the worker's view is the filtered replica, which leaves out StreamCursorCheckpointKey")
    @Test
    void replicaHoldsNoStreamCursorCheckpoint() {
        var index = WorkerMetadataIndex.workerMetadataIndex();
        var view = streamScopedWorkerView(index);

        assertThat(view).as("cursor checkpoints are excluded from the worker replica (owner ruling): declarative consumers are core-only, programmatic ones read through forwarded batches")
                        .noneMatch(key -> key instanceof AetherKey.StreamCursorCheckpointKey);
        assertThat(view).as("the consumer assignment and the registration stay in the replica")
                        .anyMatch(key -> key instanceof AetherKey.StreamRegistrationKey);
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
