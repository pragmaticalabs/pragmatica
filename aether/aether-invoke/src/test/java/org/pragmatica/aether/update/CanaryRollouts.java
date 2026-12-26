// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.update;

import java.util.List;
import java.util.Map;

import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.VersionRoutingKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.VersionRoutingValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.messaging.MessageRouter;

import org.junit.jupiter.api.Assertions;

import static org.pragmatica.aether.update.SliceTargetOverridePreservationTest.BASE;
import static org.pragmatica.aether.update.SliceTargetOverridePreservationTest.OWNER;
import static org.pragmatica.aether.update.SliceTargetOverridePreservationTest.SELF;
import static org.pragmatica.aether.update.SliceTargetOverridePreservationTest.V1;
import static org.pragmatica.aether.update.SliceTargetOverridePreservationTest.V2;
import static org.pragmatica.aether.update.SliceTargetOverridePreservationTest.ownerBlueprint;
import static org.pragmatica.aether.update.SliceTargetOverridePreservationTest.seed;
import static org.pragmatica.aether.update.SliceTargetOverridePreservationTest.seedLeaderAndOwner;
import static org.pragmatica.aether.update.SliceTargetOverridePreservationTest.stubDeserializer;
import static org.pragmatica.aether.update.SliceTargetOverridePreservationTest.stubSerializer;


/// A canary started with its own stages over a real `KVStore`, and the ways another manager comes to serve it.
final class CanaryRollouts {
    /// Differs from [CanaryStage#defaultStages] in every position, in the traffic share and in the observation time.
    static final List<CanaryStage> CUSTOM_STAGES = List.of(stage(2, 1),
                                                           stage(3, 2),
                                                           stage(10, 3),
                                                           stage(40, 4),
                                                           stage(90, 6));

    static final StrategyConfig CUSTOM_CONFIG = new StrategyConfig.CanaryConfig(CUSTOM_STAGES,
                                                                                CanaryAnalysisConfig.DEFAULT);

    private static final NodeId NEXT_LEADER = NodeId.nodeId("node-2").unwrap();

    private static final BlueprintId PREVIOUS_OWNER = BlueprintId.blueprintId("org.test:owning-app:0.9.0").unwrap();

    private CanaryRollouts() {}

    /// V1 runs for the previous version of the blueprint, and [SliceTargetOverridePreservationTest#OWNER] names V2 as the slice's new version.
    static KVStore<AetherKey, AetherValue> clusterStore() {
        var store = emptyStore();

        seed(store, AppBlueprintKey.appBlueprintKey(OWNER), ownerBlueprint(V2));
        seed(store, AppBlueprintKey.appBlueprintKey(PREVIOUS_OWNER), previousBlueprint());
        seed(store, SliceTargetKey.sliceTargetKey(BASE), SliceTargetValue.sliceTargetValue(V1, 3, PREVIOUS_OWNER));

        return store;
    }

    private static AppBlueprintValue previousBlueprint() {
        var slice = ResolvedSlice.resolvedSlice(BASE.withVersion(V1), 3, false).unwrap();

        return RolloutFixture.recordUsingNothingDurable(ExpandedBlueprint.expandedBlueprint(PREVIOUS_OWNER,
                                                                                            List.of(slice)),
                                                        1L);
    }

    /// A cluster that has a leader and nothing deployed: what a restore lands in.
    static KVStore<AetherKey, AetherValue> emptyStore() {
        var store = new KVStore<AetherKey, AetherValue>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());

        seedLeaderAndOwner(store);

        return store;
    }

    static DeploymentManager activeManager(KVStore<AetherKey, AetherValue> store) {
        return activeManager(store, SELF);
    }

    private static DeploymentManager activeManager(KVStore<AetherKey, AetherValue> store, NodeId self) {
        var manager = DeploymentManager.deploymentManager(DeploymentManagerImplStatusTest.committingNode(store, self),
                                                          store);

        activate(manager);

        return manager;
    }

    static void activate(DeploymentManager manager) {
        manager.activate().await().onFailure(cause -> Assertions.fail(cause.message()));
    }

    static void deactivate(DeploymentManager manager) {
        manager.deactivate().await().onFailure(cause -> Assertions.fail(cause.message()));
    }

    /// The election commits, the old leader's manager goes passive, the new leader's manager activates over the committed state.
    @SuppressWarnings({"unchecked", "rawtypes"})
    static DeploymentManager leaderChange(DeploymentManager current, KVStore<AetherKey, AetherValue> store) {
        store.process(store.createBatch((List) List.of(new KVCommand.Put<>(LeaderKey.INSTANCE,
                                                                           new LeaderValue(NEXT_LEADER, 2)))));
        deactivate(current);

        return activeManager(store, NEXT_LEADER);
    }

    static String startCanary(DeploymentManager manager) {
        return succeeded(startCanary(manager, CUSTOM_CONFIG)).deploymentId();
    }

    static Result<Deployment> startCanary(DeploymentManager manager, StrategyConfig config) {
        return manager.start(OWNER.asString(),
                             V2,
                             DeploymentStrategy.CANARY,
                             config,
                             HealthThresholds.DEFAULT,
                             CleanupPolicy.GRACE_PERIOD,
                             3);
    }

    static Deployment succeeded(Result<Deployment> result) {
        return result.fold(cause -> Assertions.fail(cause.message()),
                           deployment -> deployment);
    }

    /// The committed share of traffic on the new version, in percent.
    static int trafficPercent(KVStore<AetherKey, AetherValue> store) {
        return store.get(VersionRoutingKey.versionRoutingKey(BASE))
                    .filter(VersionRoutingValue.class::isInstance)
                    .map(VersionRoutingValue.class::cast)
                    .map(CanaryRollouts::trafficPercent)
                    .unwrap();
    }

    private static int trafficPercent(VersionRoutingValue routing) {
        return 100 * routing.newWeight() / (routing.newWeight() + routing.oldWeight());
    }

    static DeploymentValue committedRecord(KVStore<AetherKey, AetherValue> store, String deploymentId) {
        return store.get(DeploymentKey.deploymentKey(deploymentId))
                    .filter(DeploymentValue.class::isInstance)
                    .map(DeploymentValue.class::cast)
                    .unwrap();
    }

    static void seedAll(KVStore<AetherKey, AetherValue> store, Map<AetherKey, AetherValue> entries) {
        entries.forEach((key, value) -> seed(store, key, value));
    }

    static CanaryStage stage(int trafficPercent, int observationMinutes) {
        return CanaryStage.canaryStage(trafficPercent, observationMinutes).unwrap();
    }
}
