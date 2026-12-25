// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.update;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.blueprint.ExpandedBlueprint;
import org.pragmatica.aether.slice.blueprint.ResolvedSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.VersionRoutingKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.VersionRoutingValue;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence.SliceTargetFenceError;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.testlogging.LogCapture;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.update.DeploymentError.SliceOwnerUnknown.sliceOwnerUnknown;
import static org.pragmatica.aether.update.DeploymentError.SliceOwnershipConflict.sliceOwnershipConflict;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// Every slice target and version routing a rollout commits names an artifact that the new blueprint names or that ran before the
/// rollout, for that slice. A blueprint version and the versions of its slices are independent, so the blueprint version is never
/// a slice version, and one slice's version is never another's: the blueprint and its two slices have three different versions here.
///
/// Faked: consensus only. The committing node applies each command batch straight into the same `KVStore` the manager
/// reads; the manager and the store are the production ones. The manager is called as the deploy route calls it: with
/// the blueprint coordinates as the id and the version part of those coordinates as the new version.
class DeploymentStartTargetsTest {
    private static final String BLUEPRINT = "org.test:my-app:2.0.0";
    private static final String PREVIOUS_BLUEPRINT = "org.test:my-app:1.0.0";
    private static final Version BLUEPRINT_VERSION = Version.version("2.0.0").unwrap();
    private static final Version FIRST_RUNNING = Version.version("1.0.0").unwrap();
    private static final Version SECOND_RUNNING = Version.version("3.3.0").unwrap();
    private static final Artifact FIRST = artifact("org.test:first-slice:1.1.0");
    private static final Artifact SECOND = artifact("org.test:second-slice:3.4.0");
    private static final String NEXT_BLUEPRINT = "org.test:my-app:3.0.0";
    private static final String OTHER_BLUEPRINT = "org.test:other-app:1.0.0";
    private static final Artifact NEXT_FIRST = artifact("org.test:first-slice:1.2.0");
    private static final Artifact NEXT_SECOND = artifact("org.test:second-slice:3.5.0");
    private static final Artifact THIRD = artifact("org.test:third-slice:5.1.0");
    private static final Version THIRD_RUNNING = Version.version("5.0.0").unwrap();
    private static final StrategyConfig BLUE_GREEN = new StrategyConfig.BlueGreenConfig(timeSpan(30).seconds());
    private static final StrategyConfig CANARY = new StrategyConfig.CanaryConfig(CanaryStage.defaultStages(),
                                                                                 CanaryAnalysisConfig.DEFAULT);

    @Test
    void start_commitsBlueprintArtifacts_whenSliceVersionsEqualBlueprintVersion() {
        assertStartCommitsBlueprintArtifacts(artifact("org.test:first-slice:2.0.0"),
                                             artifact("org.test:second-slice:2.0.0"));
    }

    @Test
    void start_commitsBlueprintArtifacts_whenSliceVersionsDifferFromBlueprintVersion() {
        assertStartCommitsBlueprintArtifacts(FIRST, SECOND);
    }

    @Test
    void start_commitsEachSlicesOwnVersionsAsItsRouting() {
        var store = storeRunning(FIRST, SECOND);

        started(activeManager(store), BLUE_GREEN);

        assertRoutingsNameEachSlicesOwnVersions(store);
    }

    @Test
    void rollback_restoresEachSlicesOwnVersion() {
        var store = storeRunning(FIRST, SECOND);
        var manager = activeManager(store);
        var deployment = started(manager, BLUE_GREEN);

        assertRollbackRestoresTheRunningVersions(store, manager, deployment);
    }

    @Test
    void rollback_restoresEachSlicesOwnVersion_afterLeaderChange() {
        var store = storeRunning(FIRST, SECOND);
        var deployment = started(activeManager(store), BLUE_GREEN);

        assertRollbackRestoresTheRunningVersions(store, activeManager(store), deployment);
    }

    /// A promotion step rewrites every routing entry, and the entries are what the next leader restores the slice versions from.
    @Test
    void promote_keepsEachSlicesOwnVersions_soRollbackAfterLeaderChangeRestoresThem() {
        var store = storeRunning(FIRST, SECOND);
        var manager = activeManager(store);
        var deployment = started(manager, CANARY);

        manager.promote(deployment.deploymentId()).onFailure(cause -> Assertions.fail("promote refused: " + cause.message()));

        assertRoutingsNameEachSlicesOwnVersions(store);
        assertRollbackRestoresTheRunningVersions(store, activeManager(store), deployment);
    }

    @Test
    void activeRouting_namesEachSlicesOwnVersions_alsoAfterLeaderChange() {
        var store = storeRunning(FIRST, SECOND);
        var manager = activeManager(store);

        started(manager, BLUE_GREEN);

        assertActiveRoutingsNameEachSlicesOwnVersions(manager);
        assertActiveRoutingsNameEachSlicesOwnVersions(activeManager(store));
    }

    /// The versions of a slice the blueprint leaves alone are equal, so there is nothing to split its traffic between.
    @Test
    void activeRouting_isAbsent_forASliceTheBlueprintDoesNotChange() {
        var unchanged = artifact("org.test:second-slice:3.3.0");
        var store = storeRunning(FIRST, unchanged);
        var manager = activeManager(store);

        started(manager, BLUE_GREEN);

        assertThat(committedArtifact(store, unchanged)).isEqualTo(unchanged.asString());
        assertThat(manager.activeRouting(FIRST.base()).isPresent()).isTrue();
        assertThat(manager.activeRouting(unchanged.base()).isPresent()).isFalse();
    }

    @Test
    void start_isAccepted_whenTheFirstSliceAlreadyRunsAVersionEqualToTheBlueprintVersion() {
        var first = artifact("org.test:first-slice:2.1.0");
        var store = storeRunning(first, BLUEPRINT_VERSION, SECOND, SECOND_RUNNING);

        started(activeManager(store), BLUE_GREEN);

        assertThat(committedArtifacts(store, first, SECOND)).containsExactly(first.asString(), SECOND.asString());
    }

    @Test
    void start_isRefused_whenEverySliceAlreadyRunsTheVersionTheBlueprintNames() {
        var store = storeRunning(FIRST, FIRST.version(), SECOND, SECOND.version());

        start(activeManager(store), BLUE_GREEN).onSuccess(_ -> Assertions.fail("a rollout that changes no slice was started"))
                                               .onFailure(cause -> assertThat(cause).isInstanceOf(DeploymentError.SameVersionDeployment.class));
    }

    /// A slice base has one committed version routing, so a second rollout over it would overwrite what the first one's rollback needs.
    @Test
    void start_isRefused_whileAnotherVersionOfTheBlueprintIsRolledOut() {
        var store = storeRunning(FIRST, SECOND);
        var manager = activeManager(store);

        started(manager, BLUE_GREEN);
        publish(store, NEXT_BLUEPRINT, NEXT_FIRST, NEXT_SECOND);

        assertOverlappingStartRefused(store, manager, NEXT_BLUEPRINT);
    }

    @Test
    void start_isRefused_whileAnotherVersionOfTheBlueprintIsRolledOut_afterLeaderChange() {
        var store = storeRunning(FIRST, SECOND);

        started(activeManager(store), BLUE_GREEN);
        publish(store, NEXT_BLUEPRINT, NEXT_FIRST, NEXT_SECOND);

        assertOverlappingStartRefused(store, activeManager(store), NEXT_BLUEPRINT);
    }

    /// The shared slice is neither blueprint's only one, and it is the last one the refused blueprint names. The first blueprint owns it, so
    /// the start is refused for the owner, before the running rollout is looked at.
    @Test
    void start_isRefused_whileAnotherBlueprintSharingOneSliceIsRolledOut() {
        var store = storeRunning(FIRST, SECOND);
        var manager = activeManager(store);

        started(manager, BLUE_GREEN);
        publishWithThirdSliceRunning(store, THIRD, NEXT_SECOND);

        assertStartRefused(store,
                           manager,
                           OTHER_BLUEPRINT,
                           sliceOwnershipConflict(BlueprintId.blueprintId(OTHER_BLUEPRINT).unwrap(),
                                                  Map.of(SECOND.base(), BlueprintId.blueprintId(BLUEPRINT).unwrap())));
        assertThat(committedArtifact(store, THIRD)).isEqualTo("org.test:third-slice:5.0.0");
    }

    @Test
    void start_isAccepted_whileABlueprintSharingNoSliceIsRolledOut() {
        var store = storeRunning(FIRST, SECOND);
        var manager = activeManager(store);

        started(manager, BLUE_GREEN);
        publishWithThirdSliceRunning(store, THIRD);
        started(manager, OTHER_BLUEPRINT, BLUE_GREEN);

        assertThat(committedArtifact(store, THIRD)).isEqualTo(THIRD.asString());
        assertRoutingsNameEachSlicesOwnVersions(store);
    }

    @Test
    void start_isAccepted_afterTheOverlappingRolloutCompleted() {
        var store = storeRunning(FIRST, SECOND);
        var manager = activeManager(store);
        var deployment = started(manager, BLUE_GREEN);

        publish(store, NEXT_BLUEPRINT, NEXT_FIRST, NEXT_SECOND);
        manager.promote(deployment.deploymentId()).onFailure(cause -> Assertions.fail("promote refused: " + cause.message()));
        manager.complete(deployment.deploymentId()).onFailure(cause -> Assertions.fail("complete refused: " + cause.message()));
        started(manager, NEXT_BLUEPRINT, BLUE_GREEN);

        assertThat(committedArtifacts(store, FIRST, SECOND)).containsExactly(NEXT_FIRST.asString(), NEXT_SECOND.asString());
    }

    @Test
    void start_isAccepted_afterTheOverlappingRolloutWasRolledBack() {
        var store = storeRunning(FIRST, SECOND);
        var manager = activeManager(store);
        var deployment = started(manager, BLUE_GREEN);

        publish(store, NEXT_BLUEPRINT, NEXT_FIRST, NEXT_SECOND);
        assertRollbackRestoresTheRunningVersions(store, manager, deployment);
        started(manager, NEXT_BLUEPRINT, BLUE_GREEN);

        assertThat(committedArtifacts(store, FIRST, SECOND)).containsExactly(NEXT_FIRST.asString(), NEXT_SECOND.asString());
    }

    @Test
    void start_isAccepted_forTheNextVersionOfTheApplicationThatDeclaredTheSliceFirst() {
        var store = storeRunningWithoutAnOwnerOfTheSecondSlice();

        started(activeManager(store), NEXT_BLUEPRINT, BLUE_GREEN);

        assertThat(committedArtifacts(store, FIRST, SECOND)).containsExactly(NEXT_FIRST.asString(), NEXT_SECOND.asString());
    }

    @Test
    void rollback_restoresATargetWithoutAnOwner_afterItsStartChangedIt() {
        var store = storeRunningWithoutAnOwnerOfTheSecondSlice();
        var manager = activeManager(store);

        assertRollbackRestoresTheRunningVersions(store, manager, started(manager, NEXT_BLUEPRINT, BLUE_GREEN));
    }

    /// Red when: a rollback leaves the new version running because the target names no owner, or claims the target, or does not say so.
    @Test
    void rollback_restoresATargetWithoutAnOwner_heldByTheRolledBackApplication() {
        var store = storeRunning(FIRST, SECOND);
        var manager = activeManager(store);
        var deployment = started(manager, BLUE_GREEN);

        disownTheSecondSlice(store, SECOND.version());

        var warnings = warningsWhile(() -> assertRollbackRestoresTheRunningVersions(store, manager, deployment));

        assertThat(warnings).singleElement().asString().contains(SECOND.base().asString(), "names no owner");
        assertThat(ownerOfTheSecondSlice(store)).isEqualTo(Option.none());
    }

    /// Red when: a start is admitted for a target that nobody holds, and its rollback then leaves the new version running.
    @Test
    void rollback_restoresATargetWithoutAnOwner_thatNoPublishedBlueprintDeclares() {
        var store = storeRunning(FIRST, SECOND);
        var manager = activeManager(store);

        registerOnly(store, BLUEPRINT, FIRST, SECOND);
        disownTheSecondSlice(store, SECOND_RUNNING);

        assertRollbackRestoresTheRunningVersions(store, manager, started(manager, BLUE_GREEN));
        assertThat(ownerOfTheSecondSlice(store)).isEqualTo(Option.none());
    }

    /// Red when: a rollback writes a target without an owner that another application holds, or does not name it.
    @Test
    void rollback_leavesATargetWithoutAnOwner_heldByAnotherApplication() {
        var store = storeRunning(FIRST, SECOND);
        var manager = activeManager(store);
        var deployment = started(manager, BLUE_GREEN);

        publish(store, OTHER_BLUEPRINT, 0L, SECOND);
        disownTheSecondSlice(store, SECOND.version());

        var warnings = warningsWhile(() -> manager.rollback(deployment.deploymentId())
                                                  .onFailure(cause -> Assertions.fail("rollback refused: " + cause.message())));

        assertThat(warnings).singleElement().asString().contains(SECOND.base().asString(), OTHER_BLUEPRINT);
        assertThat(committedArtifacts(store, FIRST, SECOND)).containsExactly("org.test:first-slice:1.0.0", SECOND.asString());
        assertThat(ownerOfTheSecondSlice(store)).isEqualTo(Option.none());
    }

    /// Red when: a rollback overwrites the version a publish deployed since, because the target names no owner.
    @Test
    void rollback_leavesATargetWithoutAnOwner_thatNoLongerRunsTheRolledOutVersion() {
        var store = storeRunning(FIRST, SECOND);
        var manager = activeManager(store);
        var deployment = started(manager, BLUE_GREEN);

        disownTheSecondSlice(store, NEXT_SECOND.version());
        manager.rollback(deployment.deploymentId()).onFailure(cause -> Assertions.fail("rollback refused: " + cause.message()));

        assertThat(committedArtifacts(store, FIRST, SECOND)).containsExactly("org.test:first-slice:1.0.0", NEXT_SECOND.asString());
    }

    /// Red when: a start takes a running slice that another application declared first, or the refusal does not name that application.
    @Test
    void start_isRefused_whenAnotherApplicationDeclaredTheSliceFirst() {
        var store = storeRunningWithoutAnOwnerOfTheSecondSlice();

        var before = committedArtifacts(store, FIRST, SECOND);

        publish(store, OTHER_BLUEPRINT, 3L, NEXT_SECOND);

        start(activeManager(store), OTHER_BLUEPRINT, BLUE_GREEN).onSuccess(_ -> Assertions.fail("the start took a slice another application holds"))
             .onFailure(cause -> assertThat(cause).isEqualTo(sliceOwnershipConflict(BlueprintId.blueprintId(OTHER_BLUEPRINT).unwrap(),
                                                                                    Map.of(SECOND.base(),
                                                                                           BlueprintId.blueprintId(BLUEPRINT).unwrap()))));
        assertThat(committedArtifacts(store, FIRST, SECOND)).as("nothing is written").isEqualTo(before);
    }

    /// Red when: the refusal leaves out how the target gets an owner.
    @Test
    void sliceOwnerUnknown_namesTheSliceAndTheWayOut() {
        var message = sliceOwnerUnknown(BlueprintId.blueprintId(BLUEPRINT).unwrap(), SECOND.base()).message();

        assertThat(message).contains(BLUEPRINT, SECOND.base().asString(), "Publish the application that holds the slice")
                           .doesNotContain("recreate the cluster");
    }

    /// The new leader has no old version to restore for the second slice, so the rollback leaves it alone and still ends the rollout.
    @Test
    void rollback_withoutCommittedRouting_neverWritesAnotherVersion() {
        var store = storeRunning(FIRST, SECOND);
        var deployment = started(activeManager(store), BLUE_GREEN);

        DeploymentManagerImplStatusTest.commit(store,
                                               List.of(new KVCommand.Remove<AetherKey>(VersionRoutingKey.versionRoutingKey(SECOND.base()))));

        assertThat(activeManager(store).rollback(deployment.deploymentId())
                                .map(Deployment::state)
                                .onFailure(cause -> Assertions.fail("rollback refused: " + cause.message()))
                                .unwrap()).isEqualTo(DeploymentState.ROLLED_BACK);
        assertThat(committedArtifacts(store, FIRST, SECOND)).containsExactly("org.test:first-slice:1.0.0", SECOND.asString());
    }

    /// Red when: a completed rollout leaves a slice it moved to the blueprint it replaced, or moves the owner before the rollout ends.
    @Test
    void complete_makesTheRolledOutBlueprintTheOwnerOfItsSlices() {
        var store = storeRunningThePreviousBlueprint();
        var manager = activeManager(store);
        var deployment = started(manager, BLUE_GREEN);

        promote(manager, deployment);
        assertThat(committedOwners(store)).as("before the completion").containsExactly(PREVIOUS_BLUEPRINT, PREVIOUS_BLUEPRINT);
        complete(manager, deployment);

        assertThat(committedOwners(store)).containsExactly(BLUEPRINT, BLUEPRINT);
        assertThat(committedArtifacts(store, FIRST, SECOND)).containsExactly(FIRST.asString(), SECOND.asString());
    }

    /// Red when: the completion gives a slice to the rolled out blueprint although the slice runs another blueprint version's artifact.
    @Test
    void complete_leavesASliceThatAPublishMovedOnDuringTheRollout() {
        var store = storeRunningThePreviousBlueprint();
        var manager = activeManager(store);
        var deployment = started(manager, BLUE_GREEN);

        moveTheFirstSliceOn(store);
        promote(manager, deployment);
        complete(manager, deployment);

        assertThat(committedOwners(store)).containsExactly(NEXT_BLUEPRINT, BLUEPRINT);
        assertThat(committedArtifacts(store, FIRST, SECOND)).containsExactly(NEXT_FIRST.asString(), SECOND.asString());
    }

    /// Red when: a completion ends the rollout of a removed blueprint, or the refused completion leaves no way out.
    @Test
    void complete_isRefused_whenTheBlueprintIsNotCommitted_andTheRollbackKeepsThePreviousOwner() {
        var store = storeRunningThePreviousBlueprint();
        var manager = activeManager(store);
        var deployment = started(manager, BLUE_GREEN);

        promote(manager, deployment);
        DeploymentManagerImplStatusTest.commit(store, List.of(new KVCommand.Remove<AetherKey>(blueprintKey(BLUEPRINT))));

        manager.complete(deployment.deploymentId())
               .onSuccess(_ -> Assertions.fail("the rollout of a removed blueprint was completed"))
               .onFailure(cause -> assertThat(cause).isInstanceOf(SliceTargetFenceError.OrphanTarget.class));
        assertThat(committedOwners(store)).as("nothing is written").containsExactly(PREVIOUS_BLUEPRINT, PREVIOUS_BLUEPRINT);
        assertRollbackRestoresTheRunningVersions(store, manager, deployment);
        assertThat(committedOwners(store)).containsExactly(PREVIOUS_BLUEPRINT, PREVIOUS_BLUEPRINT);
    }

    /// Red when: the rollback writes the version from before the rollout into a target that a newer blueprint owns by now.
    @Test
    void rollback_leavesASliceThatAPublishMovedOnDuringTheRollout() {
        var store = storeRunningThePreviousBlueprint();
        var manager = activeManager(store);
        var deployment = started(manager, BLUE_GREEN);

        moveTheFirstSliceOn(store);
        manager.rollback(deployment.deploymentId()).onFailure(cause -> Assertions.fail("rollback refused: " + cause.message()));

        assertThat(committedOwners(store)).containsExactly(NEXT_BLUEPRINT, PREVIOUS_BLUEPRINT);
        assertThat(committedArtifacts(store, FIRST, SECOND)).containsExactly(NEXT_FIRST.asString(), "org.test:second-slice:3.3.0");
    }

    private static void assertOverlappingStartRefused(KVStore<AetherKey, AetherValue> store,
                                                      DeploymentManager manager,
                                                      String blueprintId) {
        var holder = manager.list().getFirst();

        assertStartRefused(store,
                           manager,
                           blueprintId,
                           DeploymentError.DeploymentAlreadyExists.deploymentAlreadyExists(BLUEPRINT,
                                                                                          holder.deploymentId(),
                                                                                          holder.state()));
    }

    private static void assertStartRefused(KVStore<AetherKey, AetherValue> store,
                                           DeploymentManager manager,
                                           String blueprintId,
                                           DeploymentError refusal) {
        start(manager, blueprintId, BLUE_GREEN).onSuccess(_ -> Assertions.fail("a second rollout over the same slice was started"))
             .onFailure(cause -> assertThat(cause).isEqualTo(refusal));

        assertThat(committedArtifacts(store, FIRST, SECOND)).containsExactly(FIRST.asString(), SECOND.asString());
        assertRoutingsNameEachSlicesOwnVersions(store);
    }

    private static void assertStartCommitsBlueprintArtifacts(Artifact first, Artifact second) {
        var store = storeRunning(first, second);

        started(activeManager(store), BLUE_GREEN);

        assertThat(committedArtifacts(store, first, second)).as("artifacts named by the committed slice targets after starting blueprint " + BLUEPRINT)
                  .containsExactly(first.asString(),
                                   second.asString());
    }

    private static void assertRollbackRestoresTheRunningVersions(KVStore<AetherKey, AetherValue> store,
                                                                 DeploymentManager manager,
                                                                 Deployment deployment) {
        manager.rollback(deployment.deploymentId()).onFailure(cause -> Assertions.fail("rollback refused: " + cause.message()));

        assertThat(committedArtifacts(store, FIRST, SECOND)).as("artifacts named by the committed slice targets after the rollback")
                  .containsExactly("org.test:first-slice:1.0.0",
                                   "org.test:second-slice:3.3.0");
    }

    private static void assertRoutingsNameEachSlicesOwnVersions(KVStore<AetherKey, AetherValue> store) {
        assertThat(List.of(committedRouting(store, FIRST), committedRouting(store, SECOND))).as("old -> new version of each committed routing")
                  .containsExactly("1.0.0 -> 1.1.0",
                                   "3.3.0 -> 3.4.0");
    }

    private static void assertActiveRoutingsNameEachSlicesOwnVersions(DeploymentManager manager) {
        assertThat(List.of(activeVersions(manager, FIRST), activeVersions(manager, SECOND))).as("old -> new version of each active routing")
                  .containsExactly("1.0.0 -> 1.1.0",
                                   "3.3.0 -> 3.4.0");
    }

    /// A manager activated over the committed state, as on the node that has just become leader.
    private static DeploymentManager activeManager(KVStore<AetherKey, AetherValue> store) {
        var manager = DeploymentManager.deploymentManager(DeploymentManagerImplStatusTest.committingNode(store), store, timeSpan(15).minutes());

        manager.activate().await().onFailure(cause -> Assertions.fail(cause.message()));

        return manager;
    }

    private static Result<Deployment> start(DeploymentManager manager, StrategyConfig config) {
        return start(manager, BLUEPRINT, config);
    }

    private static Result<Deployment> start(DeploymentManager manager, String blueprintId, StrategyConfig config) {
        return manager.start(blueprintId,
                             artifact(blueprintId).version(),
                             config instanceof StrategyConfig.CanaryConfig
                             ? DeploymentStrategy.CANARY
                             : DeploymentStrategy.BLUE_GREEN,
                             config,
                             HealthThresholds.DEFAULT,
                             CleanupPolicy.GRACE_PERIOD,
                             3);
    }

    private static Deployment started(DeploymentManager manager, StrategyConfig config) {
        return started(manager, BLUEPRINT, config);
    }

    private static Deployment started(DeploymentManager manager, String blueprintId, StrategyConfig config) {
        return start(manager, blueprintId, config).fold(cause -> Assertions.<Deployment> fail("start refused: " + cause.message()),
                                           deployment -> deployment);
    }

    private static void publishWithThirdSliceRunning(KVStore<AetherKey, AetherValue> store, Artifact... named) {
        DeploymentManagerImplStatusTest.commit(store, List.of(runningTarget(OTHER_BLUEPRINT, THIRD, THIRD_RUNNING)));
        publish(store, OTHER_BLUEPRINT, named);
    }

    /// [#BLUEPRINT] was published before [#NEXT_BLUEPRINT], both declare the second slice, and the target of that slice names no owner.
    private static KVStore<AetherKey, AetherValue> storeRunningWithoutAnOwnerOfTheSecondSlice() {
        var store = storeRunning(FIRST, SECOND);

        publish(store, NEXT_BLUEPRINT, 2L, NEXT_FIRST, NEXT_SECOND);
        disownTheSecondSlice(store, SECOND_RUNNING);

        return store;
    }

    private static void disownTheSecondSlice(KVStore<AetherKey, AetherValue> store, Version running) {
        DeploymentManagerImplStatusTest.commit(store,
                                               List.of(new KVCommand.Put<AetherKey, AetherValue>(SliceTargetKey.sliceTargetKey(SECOND.base()),
                                                                                                 SliceTargetValue.sliceTargetValue(running, 3))));
    }

    private static Option<BlueprintId> ownerOfTheSecondSlice(KVStore<AetherKey, AetherValue> store) {
        return store.getTyped(SliceTargetKey.sliceTargetKey(SECOND.base()), SliceTargetValue.class)
                    .flatMap(SliceTargetValue::owningBlueprint);
    }

    /// The warnings of the manager while `action` runs.
    private static List<String> warningsWhile(Runnable action) {
        var warnings = new CopyOnWriteArrayList<String>();

        try (var _ = LogCapture.capture(DeploymentManager.class.getName(),
                                        Level.WARN,
                                        true,
                                        event -> warnings.add(event.getMessage().getFormattedMessage()))) {
            action.run();
        }

        return List.copyOf(warnings);
    }

    private static ExpandedBlueprint blueprint(String blueprintId, Artifact... named) {
        return ExpandedBlueprint.expandedBlueprint(BlueprintId.blueprintId(blueprintId).unwrap(),
                                                   Stream.of(named).map(DeploymentStartTargetsTest::slice).toList());
    }

    private static void publish(KVStore<AetherKey, AetherValue> store, String blueprintId, Artifact... named) {
        publish(store, blueprintId, 1L, named);
    }

    private static void publish(KVStore<AetherKey, AetherValue> store, String blueprintId, long publishedAt, Artifact... named) {
        var blueprint = blueprint(blueprintId, named);

        DeploymentManagerImplStatusTest.commit(store,
                                               List.of(new KVCommand.Put<AetherKey, AetherValue>(AppBlueprintKey.appBlueprintKey(blueprint.id()),
                                                                                                 AppBlueprintValue.appBlueprintValue(blueprint, publishedAt))));
    }

    private static void registerOnly(KVStore<AetherKey, AetherValue> store, String blueprintId, Artifact... named) {
        var blueprint = blueprint(blueprintId, named);

        DeploymentManagerImplStatusTest.commit(store,
                                               List.of(new KVCommand.Put<AetherKey, AetherValue>(AppBlueprintKey.appBlueprintKey(blueprint.id()),
                                                                                                 AppBlueprintValue.appBlueprintValue(blueprint, true, 1L))));
    }

    private static KVStore<AetherKey, AetherValue> storeRunning(Artifact first, Artifact second) {
        return storeRunning(first, FIRST_RUNNING, second, SECOND_RUNNING);
    }

    private static KVStore<AetherKey, AetherValue> storeRunning(Artifact first,
                                                                Version firstRunning,
                                                                Artifact second,
                                                                Version secondRunning) {
        var store = new KVStore<AetherKey, AetherValue>(MessageRouter.mutable(),
                                                        DeploymentManagerImplStatusTest.stubSerializer(),
                                                        DeploymentManagerImplStatusTest.stubDeserializer());
        var blueprint = ExpandedBlueprint.expandedBlueprint(BlueprintId.blueprintId(BLUEPRINT).unwrap(),
                                                            List.of(slice(first), slice(second)));

        DeploymentManagerImplStatusTest.commit(store,
                                               List.of(new KVCommand.Put<AetherKey, AetherValue>(AppBlueprintKey.appBlueprintKey(blueprint.id()),
                                                                                                 AppBlueprintValue.appBlueprintValue(blueprint, 1L)),
                                                       runningTarget(BLUEPRINT, first, firstRunning),
                                                       runningTarget(BLUEPRINT, second, secondRunning)));
        SliceTargetOverridePreservationTest.seedLeaderAndOwner(store);

        return store;
    }

    private static void promote(DeploymentManager manager, Deployment deployment) {
        manager.promote(deployment.deploymentId()).onFailure(cause -> Assertions.fail("promote refused: " + cause.message()));
    }

    private static void complete(DeploymentManager manager, Deployment deployment) {
        manager.complete(deployment.deploymentId()).onFailure(cause -> Assertions.fail("complete refused: " + cause.message()));
    }

    /// The slices as the previous version of the blueprint deployed them; [#BLUEPRINT] is published and not started.
    private static KVStore<AetherKey, AetherValue> storeRunningThePreviousBlueprint() {
        var store = storeRunning(FIRST, SECOND);

        publish(store,
                PREVIOUS_BLUEPRINT,
                FIRST.base().withVersion(FIRST_RUNNING),
                SECOND.base().withVersion(SECOND_RUNNING));
        DeploymentManagerImplStatusTest.commit(store,
                                               List.of(runningTarget(PREVIOUS_BLUEPRINT, FIRST, FIRST_RUNNING),
                                                       runningTarget(PREVIOUS_BLUEPRINT, SECOND, SECOND_RUNNING)));

        return store;
    }

    /// What a direct publish of [#NEXT_BLUEPRINT] commits once it is applied: the first slice at its version, owned by it.
    private static void moveTheFirstSliceOn(KVStore<AetherKey, AetherValue> store) {
        publish(store, NEXT_BLUEPRINT, NEXT_FIRST);
        DeploymentManagerImplStatusTest.commit(store, List.of(runningTarget(NEXT_BLUEPRINT, NEXT_FIRST, NEXT_FIRST.version())));
    }

    private static AppBlueprintKey blueprintKey(String blueprintId) {
        return AppBlueprintKey.appBlueprintKey(BlueprintId.blueprintId(blueprintId).unwrap());
    }

    private static List<String> committedOwners(KVStore<AetherKey, AetherValue> store) {
        return Stream.of(FIRST, SECOND).map(named -> committedOwner(store, named)).toList();
    }

    private static String committedOwner(KVStore<AetherKey, AetherValue> store, Artifact named) {
        return store.get(SliceTargetKey.sliceTargetKey(named.base()))
                    .filter(SliceTargetValue.class::isInstance)
                    .map(SliceTargetValue.class::cast)
                    .flatMap(SliceTargetValue::owningBlueprint)
                    .map(BlueprintId::asString)
                    .or("no committed owner");
    }

    private static KVCommand<AetherKey> runningTarget(String owner, Artifact artifact, Version running) {
        return new KVCommand.Put<AetherKey, AetherValue>(SliceTargetKey.sliceTargetKey(artifact.base()),
                                                         SliceTargetValue.sliceTargetValue(running, 3, Option.some(BlueprintId.blueprintId(owner).unwrap())));
    }

    private static ResolvedSlice slice(Artifact artifact) {
        return ResolvedSlice.resolvedSlice(artifact, 3, false).unwrap();
    }

    private static Artifact artifact(String coordinates) {
        return Artifact.artifact(coordinates).unwrap();
    }

    private static List<String> committedArtifacts(KVStore<AetherKey, AetherValue> store, Artifact first, Artifact second) {
        return List.of(committedArtifact(store, first), committedArtifact(store, second));
    }

    private static String committedRouting(KVStore<AetherKey, AetherValue> store, Artifact named) {
        return store.get(VersionRoutingKey.versionRoutingKey(named.base()))
                    .filter(VersionRoutingValue.class::isInstance)
                    .map(VersionRoutingValue.class::cast)
                    .map(routing -> versions(routing.oldVersion(), routing.newVersion()))
                    .or("no committed routing");
    }

    private static String activeVersions(DeploymentManager manager, Artifact named) {
        return manager.activeRouting(named.base())
                      .map(routing -> versions(routing.oldVersion(), routing.newVersion()))
                      .or("no active routing");
    }

    private static String versions(Version oldVersion, Version newVersion) {
        return oldVersion.withQualifier() + " -> " + newVersion.withQualifier();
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
