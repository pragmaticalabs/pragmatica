// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.update;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DurableResource;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.messaging.MessageRouter;

import org.junit.jupiter.api.Assertions;


/// An active production `DeploymentManager` over a store in which `running` is the committed target, owned by the version of the blueprint
/// that carries the version of `running`, and `blueprintId` names `next`, ready to start a rollout from one to the other. Neither blueprint
/// uses a durable resource. Only consensus is faked: the committing node applies each command batch straight into the store.
public final class RolloutFixture {
    private RolloutFixture() {}

    public static DeploymentManager managerReadyToRollOut(String blueprintId, Artifact running, Artifact next) {
        var store = new KVStore<AetherKey, AetherValue>(MessageRouter.mutable(),
                                                        DeploymentManagerImplStatusTest.stubSerializer(),
                                                        DeploymentManagerImplStatusTest.stubDeserializer());
        var nextId = BlueprintId.blueprintId(blueprintId).unwrap();
        var runningId = BlueprintId.blueprintId(nextId.base().withVersion(running.version()));

        DeploymentManagerImplStatusTest.commit(store,
                                               List.of(publish(runningId, running),
                                                       publish(nextId, next),
                                                       new KVCommand.Put<AetherKey, AetherValue>(SliceTargetKey.sliceTargetKey(running.base()),
                                                                                                 SliceTargetValue.sliceTargetValue(running.version(),
                                                                                                                                   1,
                                                                                                                                   runningId))));
        SliceTargetOverridePreservationTest.seedLeaderAndOwner(store);
        var manager = DeploymentManager.deploymentManager(DeploymentManagerImplStatusTest.committingNode(store), store);

        manager.activate().await().onFailure(cause -> Assertions.fail(cause.message()));

        return manager;
    }

    /// The record a publish commits when no slice of `blueprint` uses a durable resource.
    static AppBlueprintValue recordUsingNothingDurable(ExpandedBlueprint blueprint, long publishedAt) {
        var unused = blueprint.loadOrder()
                              .stream()
                              .collect(Collectors.toMap(ResolvedSlice::artifact,
                                                        _ -> List.<DurableResource> of()));

        return AppBlueprintValue.appBlueprintValue(blueprint,
                                                   false,
                                                   AppBlueprintValue.NO_ATTEMPT,
                                                   Map.of(),
                                                   unused,
                                                   publishedAt);
    }

    private static KVCommand<AetherKey> publish(BlueprintId id, Artifact slice) {
        var blueprint = ExpandedBlueprint.expandedBlueprint(id,
                                                            List.of(ResolvedSlice.resolvedSlice(slice, 1, false).unwrap()));

        return new KVCommand.Put<AetherKey, AetherValue>(AppBlueprintKey.appBlueprintKey(id),
                                                         recordUsingNothingDurable(blueprint, 1L));
    }
}
