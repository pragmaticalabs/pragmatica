// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.update;

import java.util.List;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.Version;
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
import org.pragmatica.messaging.MessageRouter;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// Starting a rollout of a blueprint commits, for every slice of that blueprint, the artifact the blueprint names.
/// A blueprint version and the versions of its slices are independent, so the blueprint version is never a slice version.
///
/// Faked: consensus only. The committing node applies each command batch straight into the same `KVStore` the manager
/// reads; the manager and the store are the production ones. The manager is called as the deploy route calls it: with
/// the blueprint coordinates as the id and the version part of those coordinates as the new version.
class DeploymentStartTargetsTest {
    private static final String BLUEPRINT = "org.test:my-app:2.0.0";
    private static final Version BLUEPRINT_VERSION = Version.version("2.0.0").unwrap();
    private static final Version FIRST_RUNNING = Version.version("1.0.0").unwrap();
    private static final Version SECOND_RUNNING = Version.version("3.3.0").unwrap();

    @Test
    void start_commitsBlueprintArtifacts_whenSliceVersionsEqualBlueprintVersion() {
        assertStartCommitsBlueprintArtifacts(artifact("org.test:first-slice:2.0.0"),
                                             artifact("org.test:second-slice:2.0.0"));
    }

    @Test
    void start_commitsBlueprintArtifacts_whenSliceVersionsDifferFromBlueprintVersion() {
        assertStartCommitsBlueprintArtifacts(artifact("org.test:first-slice:1.1.0"),
                                             artifact("org.test:second-slice:3.4.0"));
    }

    private static void assertStartCommitsBlueprintArtifacts(Artifact first, Artifact second) {
        var store = storeRunning(first, second);
        var manager = DeploymentManager.deploymentManager(DeploymentManagerImplStatusTest.committingNode(store), store);

        manager.activate().await().onFailure(cause -> Assertions.fail(cause.message()));
        manager.start(BLUEPRINT,
                      BLUEPRINT_VERSION,
                      DeploymentStrategy.BLUE_GREEN,
                      new StrategyConfig.BlueGreenConfig(timeSpan(30).seconds()),
                      HealthThresholds.DEFAULT,
                      CleanupPolicy.GRACE_PERIOD,
                      3)
               .onFailure(cause -> Assertions.fail("start refused: " + cause.message()));
        assertThat(List.of(committedArtifact(store, first),
                           committedArtifact(store, second))).as("artifacts named by the committed slice targets after starting blueprint " + BLUEPRINT)
                  .containsExactly(first.asString(),
                                   second.asString());
    }

    private static KVStore<AetherKey, AetherValue> storeRunning(Artifact first, Artifact second) {
        var store = new KVStore<AetherKey, AetherValue>(MessageRouter.mutable(),
                                                        DeploymentManagerImplStatusTest.stubSerializer(),
                                                        DeploymentManagerImplStatusTest.stubDeserializer());
        var blueprint = ExpandedBlueprint.expandedBlueprint(BlueprintId.blueprintId(BLUEPRINT).unwrap(),
                                                            List.of(slice(first), slice(second)));

        DeploymentManagerImplStatusTest.commit(store,
                                               List.of(new KVCommand.Put<AetherKey, AetherValue>(AppBlueprintKey.appBlueprintKey(blueprint.id()),
                                                                                                 AppBlueprintValue.appBlueprintValue(blueprint)),
                                                       runningTarget(first, FIRST_RUNNING),
                                                       runningTarget(second, SECOND_RUNNING)));
        SliceTargetOverridePreservationTest.seedLeaderAndOwner(store);

        return store;
    }

    private static KVCommand<AetherKey> runningTarget(Artifact artifact, Version running) {
        return new KVCommand.Put<AetherKey, AetherValue>(SliceTargetKey.sliceTargetKey(artifact.base()),
                                                         SliceTargetValue.sliceTargetValue(running, 3));
    }

    private static ResolvedSlice slice(Artifact artifact) {
        return ResolvedSlice.resolvedSlice(artifact, 3, false).unwrap();
    }

    private static Artifact artifact(String coordinates) {
        return Artifact.artifact(coordinates).unwrap();
    }

    private static String committedArtifact(KVStore<AetherKey, AetherValue> store, Artifact named) {
        return store.get(SliceTargetKey.sliceTargetKey(named.base()))
                    .filter(SliceTargetValue.class::isInstance)
                    .map(SliceTargetValue.class::cast)
                    .map(value -> named.base()
                                       .asString() + ":" + value.currentVersion()
                                                                .withQualifier())
                    .or("no committed target");
    }
}
