// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.update;

import java.util.List;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;

import org.junit.jupiter.api.Assertions;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// An active production `DeploymentManager` over a store in which `running` is the committed target and `blueprintId`
/// names `next`, ready to start a rollout from one to the other. Only consensus is faked: the committing node applies
/// each command batch straight into the store.
public final class RolloutFixture {
    private RolloutFixture() {}

    public static DeploymentManager managerReadyToRollOut(String blueprintId, Artifact running, Artifact next) {
        var store = new KVStore<AetherKey, AetherValue>(MessageRouter.mutable(),
                                                        DeploymentManagerImplStatusTest.stubSerializer(),
                                                        DeploymentManagerImplStatusTest.stubDeserializer());
        var blueprint = ExpandedBlueprint.expandedBlueprint(BlueprintId.blueprintId(blueprintId).unwrap(),
                                                            List.of(ResolvedSlice.resolvedSlice(next, 1, false).unwrap()));

        DeploymentManagerImplStatusTest.commit(store,
                                               List.of(new KVCommand.Put<AetherKey, AetherValue>(AppBlueprintKey.appBlueprintKey(blueprint.id()),
                                                                                                 AppBlueprintValue.appBlueprintValue(blueprint, 1L)),
                                                       new KVCommand.Put<AetherKey, AetherValue>(SliceTargetKey.sliceTargetKey(running.base()),
                                                                                                 SliceTargetValue.sliceTargetValue(running.version(), 1, Option.some(blueprint.id())))));
        SliceTargetOverridePreservationTest.seedLeaderAndOwner(store);
        var manager = DeploymentManager.deploymentManager(DeploymentManagerImplStatusTest.committingNode(store), store, timeSpan(15).minutes());

        manager.activate().await().onFailure(cause -> Assertions.fail(cause.message()));

        return manager;
    }
}
