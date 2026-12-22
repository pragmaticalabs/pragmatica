// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.worker.metadata;

import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.pragmatica.lang.Option;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.SliceState;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.slice.stream.ConsumerGroupId;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.consensus.NodeId;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


class WorkerMetadataIndexTest {
    private static final NodeId WORKER = new NodeId("worker");
    private static final NodeId FOREIGN = new NodeId("foreign");
    private static final NodeId CORE = new NodeId("core");
    private static final Artifact ARTIFACT = Artifact.artifact("org.example:probe:1.0.0").unwrap();

    @Test
    void consumerAssignmentTravelsWithItsStreamProjection() {
        var index = WorkerMetadataIndex.workerMetadataIndex();
        var key = new AetherKey.ConsumerAssignmentKey("orders", 0, "billing");
        var assignment = AetherValue.ConsumerAssignmentValue.consumerAssignmentValue(WORKER,
            org.pragmatica.aether.slice.generation.Epoch.epoch(0L, 1, 1), 1, org.pragmatica.hlc.HlcTimestamp.ZERO);

        index.put(key, assignment);
        assertThat(index.snapshot("stream:orders")).containsEntry(key, assignment);
        assertThat(index.snapshot("stream:unrelated")).doesNotContainKey(key);
        assertThat(index.snapshot(WorkerMetadataIndex.GLOBAL)).doesNotContainKey(key);
    }

    /// #3303 A3a (vA3b survivors wmi-seed/waiver-empty and wmi-seed/waiver-global): the seed offer and the arc waiver of an entity
    /// keyspace belong to exactly that keyspace's `entity:` scope, like [AetherKey.EntityCheckpointKey]: not to the empty scope set
    /// (the row would never reach a worker) and not to the global scope (it would reach every worker).
    @Test
    void entityArcKeys_areInExactlyTheirKeyspaceScope() {
        var index = WorkerMetadataIndex.workerMetadataIndex();
        var offer = AetherKey.EntitySeedOfferKey.entitySeedOfferKey("orders", 3);
        var waiver = AetherKey.EntityArcWaiverKey.entityArcWaiverKey("orders", 5);

        index.put(offer, "offer-value");
        index.put(waiver, "waiver-value");

        assertThat(index.snapshot("entity:orders")).containsEntry(offer, "offer-value")
                                                    .containsEntry(waiver, "waiver-value");
        assertThat(index.snapshot("entity:other")).isEmpty();
        assertThat(index.snapshot(WorkerMetadataIndex.GLOBAL)).doesNotContainKeys(offer, waiver);
        assertThat(index.hasScope(WorkerMetadataIndex.GLOBAL)).isFalse();
    }

    /// v-2339 F4 (#1337): a worker receives both topic row kinds: in the global scope and in its artifact's scope. A worker that
    /// hosts a publisher or a subscriber has to see the other side's rows for the activation check, and the delivery path reads them.
    @Test
    void topicSubscriptionAndPublisherRowsAreInTheGlobalAndTheArtifactScopes_andReachAWorker() {
        var index = WorkerMetadataIndex.workerMetadataIndex();
        var artifact = Artifact.artifact("org.example:orders:1.0.0").unwrap();
        var address = org.pragmatica.aether.slice.resource.ResourceAddress.resourceAddress("default", "orders", "1.0.0").unwrap();
        var subscription = AetherKey.TopicSubscriptionKey.topicSubscriptionKey(address, artifact, org.pragmatica.aether.slice.MethodName.methodName("onOrder").unwrap(), CORE);
        var publisher = AetherKey.TopicPublisherKey.topicPublisherKey(address, artifact, CORE);
        var subscriptionValue = AetherValue.TopicSubscriptionValue.topicSubscriptionValue(CORE, AetherValue.TopicTier.DURABLE);
        var publisherValue = AetherValue.TopicPublisherValue.topicPublisherValue(CORE, AetherValue.TopicTier.EPHEMERAL);

        index.put(subscription, subscriptionValue);
        index.put(publisher, publisherValue);

        assertThat(index.snapshot(WorkerMetadataIndex.GLOBAL)).containsEntry(subscription, subscriptionValue).containsEntry(publisher, publisherValue);
        assertThat(index.snapshot("artifact:org.example:orders")).containsEntry(subscription, subscriptionValue).containsEntry(publisher, publisherValue);
        assertThat(index.snapshot("artifact:org.example:other")).doesNotContainKey(publisher).doesNotContainKey(subscription);
        assertThat(index.scopesForWorker(WORKER).stream().flatMap(scope -> index.snapshot(scope).keySet().stream())).contains(subscription, publisher);
    }

    /// X01 (#2505 mutation): a stream-registry holder key travels in the global scope beside the entry record it counts toward, so a
    /// worker reading the registry sees the entry's references and does not report every entry as holder-less (invisible).
    @Test
    void streamRegistryHolderKeyIsInTheGlobalScope_andReachesAWorker() {
        var index = WorkerMetadataIndex.workerMetadataIndex();
        var address = org.pragmatica.aether.slice.resource.ResourceAddress.resourceAddress("default", "orders", "1.0.0").unwrap();
        var holder = AetherKey.StreamRegistryHolderKey.streamRegistryHolderKey(address, CORE, Artifact.artifact("org.example:orders:1.0.0").unwrap(), 0L);
        var value = AetherValue.StreamRegistryHolderValue.streamRegistryHolderValue(1_000L, 1L);

        index.put(holder, value);

        assertThat(index.snapshot(WorkerMetadataIndex.GLOBAL)).containsEntry(holder, value);
        assertThat(index.scopesForWorker(WORKER).stream().flatMap(scope -> index.snapshot(scope).keySet().stream())).contains(holder);
    }

    @Test
    void rawProviderConfigurationNeverEntersWorkerProjection() {
        var index = WorkerMetadataIndex.workerMetadataIndex();
        var configuration = new AetherValue.ClusterConfigValue(Option.some("credentials = 'secret'"),
                                                               "cluster",
                                                               "1",
                                                               java.util.List.of(),
                                                               5,
                                                               7,
                                                               "cloud",
                                                               1,
                                                               0);

        index.put(AetherKey.ClusterConfigKey.CURRENT, configuration);
        assertThat(index.snapshot(WorkerMetadataIndex.GLOBAL)).doesNotContainKey(AetherKey.ClusterConfigKey.CURRENT);
        assertThat(index.scopesForWorker(WORKER).stream().flatMap(scope -> index.snapshot(scope)
                                                                                .values()
                                                                                .stream())).doesNotContain(configuration);
    }

    @Test
    void communityMovementReplacesDirectoryWithoutIncludingForeignCommunities() {
        var index = WorkerMetadataIndex.workerMetadataIndex();
        var assignment = new AetherKey.ActivationDirectiveKey(WORKER);

        index.put(assignment, AetherValue.ActivationDirectiveValue.worker("first", ""));
        index.put(new AetherKey.ActivationDirectiveKey(FOREIGN),
                  AetherValue.ActivationDirectiveValue.worker("second", ""));
        assertThat(index.peersForWorker(WORKER, Set.of(CORE))).containsExactlyInAnyOrder(WORKER, CORE);
        index.put(assignment, AetherValue.ActivationDirectiveValue.worker("second", ""));
        assertThat(index.peersForWorker(WORKER, Set.of(CORE))).containsExactlyInAnyOrder(WORKER, CORE, FOREIGN);
        assertThat(index.scopesForWorker(WORKER)).contains("community:second").doesNotContain("community:first");
        assertThat(index.hasScope("community:first")).isFalse();
    }

    @Test
    void unrelatedNodeMutationDoesNotInvalidateOwnScopes() {
        var index = WorkerMetadataIndex.workerMetadataIndex();

        index.put(new AetherKey.ActivationDirectiveKey(WORKER), AetherValue.ActivationDirectiveValue.worker("first", ""));
        var ownRevision = index.revision("node:worker");
        var communityRevision = index.revision("community:first");

        index.put(new AetherKey.ActivationDirectiveKey(FOREIGN),
                  AetherValue.ActivationDirectiveValue.worker("second", ""));
        assertThat(index.revision("node:worker")).isEqualTo(ownRevision);
        assertThat(index.revision("community:first")).isEqualTo(communityRevision);
    }

    @Test
    void endpointDirectoryIncludesRelevantForeignActiveEndpointsWithoutExpandingMembership() {
        var index = WorkerMetadataIndex.workerMetadataIndex();
        var artifact = Artifact.artifact("com.example:service:1.0.0").unwrap();
        var foreignAssignment = new AetherKey.NodeArtifactKey(FOREIGN, artifact);

        index.put(new AetherKey.NodeArtifactKey(WORKER, artifact),
                  AetherValue.NodeArtifactValue.nodeArtifactValue(SliceState.ACTIVE));
        index.put(foreignAssignment, AetherValue.NodeArtifactValue.nodeArtifactValue(SliceState.ACTIVE));
        assertThat(index.endpointPeersForWorker(WORKER)).containsExactlyInAnyOrder(WORKER, FOREIGN);
        assertThat(index.peersForWorker(WORKER, Set.of(CORE))).doesNotContain(FOREIGN);
        index.put(foreignAssignment, AetherValue.NodeArtifactValue.nodeArtifactValue(SliceState.DEACTIVATING));
        assertThat(index.endpointPeersForWorker(WORKER)).containsExactly(WORKER);
    }

    /// #3533 F2 (survivors of the NodePlacementKey, SpokesmanKey and BackupRestoreKey arms): a node placement row belongs to exactly its
    /// node's scope (not to the global scope, not to the empty scope set); a spokesman row and the restore-authority row belong to the
    /// global scope (not to the empty scope set, where the row would never reach a worker).
    @Test
    void nodePlacementKey_isInExactlyItsNodeScope() {
        var index = WorkerMetadataIndex.workerMetadataIndex();
        var key = new AetherKey.NodePlacementKey(CORE);

        index.put(key, "placement-value");

        assertThat(index.snapshot("node:core")).containsEntry(key, "placement-value");
        assertThat(index.snapshot("node:worker")).doesNotContainKey(key);
        assertThat(index.snapshot(WorkerMetadataIndex.GLOBAL)).doesNotContainKey(key);
    }

    @Test
    void spokesmanKey_isInTheGlobalScope() {
        var index = WorkerMetadataIndex.workerMetadataIndex();
        var key = AetherKey.SpokesmanKey.spokesmanKey(CORE);

        index.put(key, "spokesman-value");

        assertThat(index.snapshot(WorkerMetadataIndex.GLOBAL)).containsEntry(key, "spokesman-value");
        assertThat(index.snapshot("node:core")).doesNotContainKey(key);
    }

    @Test
    void backupRestoreKey_isInTheGlobalScope() {
        var index = WorkerMetadataIndex.workerMetadataIndex();
        var key = AetherKey.BackupRestoreKey.SINGLETON;

        index.put(key, "restore-value");

        assertThat(index.snapshot(WorkerMetadataIndex.GLOBAL)).containsEntry(key, "restore-value");
        assertThat(index.snapshot("node:core")).doesNotContainKey(key);
    }

    /// The key classes `scopesFor` files under a node scope, by the name below `AetherKey`, each with whether `selectOwnScope` widens the
    /// owning worker's subscription from it under a neutral value. `false` rows are reviewed: `NodePlacementKey` and `HttpNodeRouteKey`
    /// belong to their node alone; `NodeRoutesKey` and `SliceObservedKey` reach the artifact scope through the `SliceNodeKey` and
    /// `NodeArtifactKey` rows of the same node; `SliceDesiredKey` and `ActivationDirectiveKey` are selected only for an instance goal or a
    /// directive with a community, which the neutral value is not.
    private static final Map<String, Boolean> NODE_SCOPED = Map.of("NodeArtifactKey", true,
                                                                   "SliceNodeKey", true,
                                                                   "EntityKeyspaceRegistrationKey", true,
                                                                   "StorageStatusKey", true,
                                                                   "NodeRoutesKey", false,
                                                                   "SliceObservedKey", false,
                                                                   "SliceDesiredKey", false,
                                                                   "ActivationDirectiveKey", false,
                                                                   "NodePlacementKey", false,
                                                                   "HttpNodeRouteKey", false);

    /// Streams Wave 3 tripwire (#4246, #4255). Invariant: every key class `scopesFor` files under a node scope is handled by
    /// `selectOwnScope`, or is a reviewed node-only row of [#NODE_SCOPED]. Enforcer: this test, over every concrete class of the sealed
    /// `AetherKey` hierarchy, each probed with its node components set to the worker's id. Failing input: a key class that gains a node
    /// scope unreviewed (a Streams key, which today enters no scope) fails until it is classified here; a class the probe cannot build
    /// fails too, so the tripwire cannot go blind. Every `node:*` scope the index holds after the put is checked, not only the worker's
    /// (v4291b F2), so a node scope built from a `String` component (`node:probe`) is seen too. Out of reach: a scope derived from the VALUE,
    /// because the probe's value is the String `"probe"`; today only `ActivationDirectiveKey` reads its value, and only for its community and
    /// global scopes, its node scope coming from the key.
    @Test
    void everyKeyClassInANodeScope_isSelectedByTheOwnScope_orReviewedAsNodeOnly() {
        var nodeScoped = new TreeMap<String, Boolean>();
        var unprobed = new TreeSet<String>();

        for (var keyClass : concreteKeyClasses(AetherKey.class)) {
            var name = keyClass.getName().substring(AetherKey.class.getName().length() + 1);

            try {
                var index = WorkerMetadataIndex.workerMetadataIndex();

                index.put(probe(keyClass), "probe");

                var nodeScopes = nodeScopes(index);

                if (!nodeScopes.isEmpty()) {
                    nodeScoped.put(name, nodeScopes.stream().anyMatch(scope -> widensItsNode(index, scope)));
                }
            } catch (ReflectiveOperationException | RuntimeException e) {
                unprobed.add(name + " (" + e + ")");
            }
        }

        assertThat(unprobed).as("every concrete AetherKey class is probed").isEmpty();
        assertThat(nodeScoped).as("a key class in a node scope must be handled by selectOwnScope or reviewed into NODE_SCOPED")
                              .isEqualTo(new TreeMap<>(NODE_SCOPED));
    }

    /// Whether the node a `node:<id>` scope names has its subscription widened beyond the global scope and that node scope.
    private static boolean widensItsNode(WorkerMetadataIndex index, String nodeScope) {
        return index.scopesForWorker(new NodeId(nodeScope.substring("node:".length())))
                    .stream()
                    .anyMatch(scope -> !scope.equals(WorkerMetadataIndex.GLOBAL) && !scope.equals(nodeScope));
    }

    /// Every `node:*` scope the index holds. The index exposes no scope listing, so its private map is read; a rename fails the probe loudly
    /// (`NoSuchFieldException` lands in the unprobed set).
    private static List<String> nodeScopes(WorkerMetadataIndex index) throws ReflectiveOperationException {
        var field = WorkerMetadataIndex.class.getDeclaredField("scopes");

        field.setAccessible(true);

        return ((Map<?, ?>) field.get(index)).keySet()
                                              .stream()
                                              .map(String.class::cast)
                                              .filter(scope -> scope.startsWith("node:"))
                                              .sorted()
                                              .toList();
    }

    private static List<Class<?>> concreteKeyClasses(Class<?> type) {
        if (!type.isSealed()) {
            return List.of(type);
        }

        return Arrays.stream(type.getPermittedSubclasses())
                     .flatMap(permitted -> concreteKeyClasses(permitted).stream())
                     .toList();
    }

    /// An instance of a key class whose every component has a valid value of its type, the node components being the worker's id.
    private static StructuredKey probe(Class<?> keyClass) throws ReflectiveOperationException {
        if (keyClass.isEnum()) {
            return (StructuredKey) keyClass.getEnumConstants()[0];
        }

        var components = keyClass.getRecordComponents();
        var types = Arrays.stream(components).map(RecordComponent::getType).toArray(Class<?>[]::new);
        var constructor = keyClass.getDeclaredConstructor(types);

        constructor.setAccessible(true);

        return (StructuredKey) constructor.newInstance(Arrays.stream(types).map(WorkerMetadataIndexTest::sample).toArray());
    }

    private static Object sample(Class<?> type) {
        return switch (type.getSimpleName()) {
            case "NodeId" -> WORKER;
            case "String" -> "probe";
            case "int" -> 1;
            case "long" -> 1L;
            case "boolean" -> false;
            case "Option" -> Option.none();
            case "Artifact" -> ARTIFACT;
            case "ArtifactBase" -> ARTIFACT.base();
            case "BlueprintId" -> BlueprintId.blueprintId("org.example:probe:1.0.0").unwrap();
            case "StreamUid" -> StreamUid.streamUid(1L, 1L);
            case "ConsumerGroupId" -> ConsumerGroupId.consumerGroupId("probe", "probe", Option.none());
            case "ResourceAddress" -> ResourceAddress.resourceAddress("probe", "probe", "1.0.0").unwrap();
            case "MethodName" -> MethodName.methodName("probe").unwrap();
            default -> type.isEnum() ? type.getEnumConstants()[0] : null;
        };
    }
}
