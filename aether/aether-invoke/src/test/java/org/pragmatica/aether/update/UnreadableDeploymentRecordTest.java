// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.update;

import java.util.List;
import java.util.Set;

import org.pragmatica.aether.artifact.Version;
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
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;

import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.update.CanaryRollouts.activeManager;
import static org.pragmatica.aether.update.CanaryRollouts.clusterStore;
import static org.pragmatica.aether.update.CanaryRollouts.committedRecord;
import static org.pragmatica.aether.update.CanaryRollouts.leaderChange;
import static org.pragmatica.aether.update.CanaryRollouts.startCanary;
import static org.pragmatica.aether.update.CanaryRollouts.succeeded;
import static org.pragmatica.aether.update.SliceTargetOverridePreservationTest.BASE;
import static org.pragmatica.aether.update.SliceTargetOverridePreservationTest.V1;
import static org.pragmatica.aether.update.SliceTargetOverridePreservationTest.seed;
import static org.assertj.core.api.Assertions.assertThat;


/// #4401: a deployment record that cannot be read back is reported as such and blocks promote and complete. It is neither replaced by
/// defaults nor treated as absent. One case per stored field the reconstruction parses; each corrupts that field alone in the committed
/// record of a running canary, then changes the leader.
class UnreadableDeploymentRecordTest {
    private static final String CANNOT_BE_READ = "cannot be read";
    private static final String WAY_OUT = "end it with: rollback ";
    private static final String GARBAGE = "#garbage#";
    private static final BlueprintId OTHER_APP = BlueprintId.blueprintId("org.test:owning-app:3.0.0").unwrap();
    private static final Version V3 = Version.version("3.0.0").unwrap();
    /// As many stages as the canary was started with, so only their order is wrong.
    private static final List<Integer> FALLING_PERCENTS = List.of(90, 40, 10, 3, 2);

    enum StoredField {
        NONE,
        OLD_VERSION,
        NEW_VERSION,
        STRATEGY,
        STATE,
        ROUTING,
        CANARY_STAGES,
        THRESHOLDS,
        CLEANUP_POLICY,
        ARTIFACTS,
        /// The thresholds text is empty, which the writer never produces.
        EMPTY_THRESHOLDS,
        /// The manual approval flag alone is corrupt.
        APPROVAL_FLAG,
        /// The slice list is empty, which no started deployment has.
        EMPTY_ARTIFACTS
    }

    /// The fields a rollback does without: a record corrupt in one of these can still be rolled back, so it holds its slices.
    private static final Set<StoredField> BLOCKING = Set.of(StoredField.ROUTING,
                                                            StoredField.CANARY_STAGES,
                                                            StoredField.THRESHOLDS,
                                                            StoredField.CLEANUP_POLICY,
                                                            StoredField.EMPTY_THRESHOLDS,
                                                            StoredField.APPROVAL_FLAG);

    /// A canary whose committed record has one corrupt field, served by a manager that took over after the corruption.
    private record Resumed(DeploymentManager manager,
                           KVStore<AetherKey, AetherValue> store,
                           String deploymentId,
                           DeploymentValue stored) {
        static Resumed resumed(StoredField corrupted) {
            var store = clusterStore();
            var starter = activeManager(store);
            var deploymentId = startCanary(starter);

            succeeded(starter.promote(deploymentId));
            var stored = corrupt(committedRecord(store, deploymentId), corrupted);

            seed(store, DeploymentKey.deploymentKey(deploymentId), stored);

            return new Resumed(leaderChange(starter, store), store, deploymentId, stored);
        }
    }

    /// Control of the instrument: the same path with an intact record promotes, completes and reports.
    @Test
    void promoteCompleteStatus_intactRecord_succeed() {
        var promoted = Resumed.resumed(StoredField.NONE);
        var completed = Resumed.resumed(StoredField.NONE);
        var reported = Resumed.resumed(StoredField.NONE);

        assertThat(promoted.manager().promote(promoted.deploymentId()).isSuccess()).isTrue();
        assertThat(completed.manager().complete(completed.deploymentId()).isSuccess()).isTrue();
        assertThat(reported.manager().status(reported.deploymentId()).isSuccess()).isTrue();
    }

    @Test
    void promoteCompleteStatus_corruptOldVersion_reportTheRecordUnreadable() {
        assertReportedUnreadable(StoredField.OLD_VERSION);
    }

    @Test
    void promoteCompleteStatus_corruptNewVersion_reportTheRecordUnreadable() {
        assertReportedUnreadable(StoredField.NEW_VERSION);
    }

    @Test
    void promoteCompleteStatus_corruptStrategy_reportTheRecordUnreadable() {
        assertReportedUnreadable(StoredField.STRATEGY);
    }

    @Test
    void promoteCompleteStatus_corruptState_reportTheRecordUnreadable() {
        assertReportedUnreadable(StoredField.STATE);
    }

    @Test
    void promoteCompleteStatus_corruptRouting_reportTheRecordUnreadable() {
        assertReportedUnreadable(StoredField.ROUTING);
    }

    @Test
    void promoteCompleteStatus_corruptCanaryStages_reportTheRecordUnreadable() {
        assertReportedUnreadable(StoredField.CANARY_STAGES);
    }

    @Test
    void promoteCompleteStatus_corruptThresholds_reportTheRecordUnreadable() {
        assertReportedUnreadable(StoredField.THRESHOLDS);
    }

    @Test
    void promoteCompleteStatus_corruptCleanupPolicy_reportTheRecordUnreadable() {
        assertReportedUnreadable(StoredField.CLEANUP_POLICY);
    }

    @Test
    void promoteCompleteStatus_corruptArtifacts_reportTheRecordUnreadable() {
        assertReportedUnreadable(StoredField.ARTIFACTS);
    }

    @Test
    void promoteCompleteStatus_emptyThresholds_reportTheRecordUnreadable() {
        assertReportedUnreadable(StoredField.EMPTY_THRESHOLDS);
    }

    @Test
    void promoteCompleteStatus_corruptApprovalFlag_reportTheRecordUnreadable() {
        assertReportedUnreadable(StoredField.APPROVAL_FLAG);
    }

    @Test
    void promoteCompleteStatus_emptyArtifacts_reportTheRecordUnreadable() {
        assertReportedUnreadable(StoredField.EMPTY_ARTIFACTS);
    }

    /// Without its slices there is nothing a rollback could restore.
    @Test
    void rollback_emptyArtifacts_reportsTheRecordUnreadableAndChangesNothing() {
        var resumed = Resumed.resumed(StoredField.EMPTY_ARTIFACTS);
        var before = resumed.store().snapshot();

        assertThat(outcome(resumed.manager().rollback(resumed.deploymentId()))).contains(CANNOT_BE_READ);
        assertThat(resumed.store().snapshot()).isEqualTo(before);
    }

    /// The manager that started the rollout holds a readable copy, which must not outlive the record becoming unreadable.
    @Test
    void reload_recordThatBecameUnreadable_dropsTheReadableCopy() {
        var store = clusterStore();
        var manager = activeManager(store);
        var deploymentId = startCanary(manager);

        seed(store,
             DeploymentKey.deploymentKey(deploymentId),
             corrupt(committedRecord(store, deploymentId), StoredField.ROUTING));
        manager.reloadRestoredState();
        assertThat(manager.list()).isEmpty();
        assertThat(manager.listUnreadable()).extracting(Deployment::deploymentId).containsExactly(deploymentId);
    }

    /// A rollback needs the versions, not the stages: the way out of a canary stays open, and what could not be read is left as found.
    @Test
    void rollback_corruptCanaryStages_restoresTheOldVersionAndChangesOnlyTheRecordsState() {
        var resumed = Resumed.resumed(StoredField.CANARY_STAGES);
        var rolledBack = succeeded(resumed.manager().rollback(resumed.deploymentId()));

        assertThat(rolledBack.state()).isEqualTo(DeploymentState.ROLLED_BACK);
        assertThat(committedRecord(resumed.store(), resumed.deploymentId())).isEqualTo(resumed.stored()
                                                                                              .withState(DeploymentState.ROLLED_BACK.name(),
                                                                                                         rolledBack.updatedAt()));
        assertThat(resumed.store().get(VersionRoutingKey.versionRoutingKey(BASE)).isEmpty()).as("the traffic split is gone")
                  .isTrue();
        assertThat(runningVersion(resumed.store())).isEqualTo(V1);
    }

    @Test
    void rollback_corruptOldVersion_reportsTheRecordUnreadableAndChangesNothing() {
        var resumed = Resumed.resumed(StoredField.OLD_VERSION);
        var before = resumed.store().snapshot();

        assertThat(outcome(resumed.manager().rollback(resumed.deploymentId()))).contains(CANNOT_BE_READ);
        assertThat(resumed.store().snapshot()).isEqualTo(before);
    }

    /// A later rollback of the unreadable rollout would take the slice back past whatever the second rollout did to it.
    @Test
    void start_sliceHeldByAnUnreadableRollout_isRefusedUntilThatRolloutIsRolledBack() {
        var resumed = Resumed.resumed(StoredField.CANARY_STAGES);

        seed(resumed.store(), AppBlueprintKey.appBlueprintKey(OTHER_APP), otherBlueprint());
        var before = resumed.store().snapshot();

        assertThat(outcome(startOther(resumed.manager()))).contains(CANNOT_BE_READ).contains(resumed.deploymentId());
        assertThat(resumed.store().snapshot()).isEqualTo(before);
        succeeded(resumed.manager().rollback(resumed.deploymentId()));
        assertThat(startOther(resumed.manager()).isSuccess()).isTrue();
    }

    /// The operator who gets the refusal needs nothing else: the command it names is run as written.
    @Test
    void start_refusedForAnUnreadableRollout_namesTheRollbackAfterWhichItIsAccepted() {
        var resumed = Resumed.resumed(StoredField.CANARY_STAGES);

        seed(resumed.store(), AppBlueprintKey.appBlueprintKey(OTHER_APP), otherBlueprint());
        var refusal = outcome(startOther(resumed.manager()));

        assertThat(refusal).contains(WAY_OUT);
        succeeded(resumed.manager().rollback(refusal.substring(refusal.indexOf(WAY_OUT) + WAY_OUT.length())));
        assertThat(startOther(resumed.manager()).isSuccess()).isTrue();
    }

    /// Only a rollback ends an unreadable rollout, so one that is past the point of rolling back must not hold its slices for ever.
    @Test
    void start_sliceOfAnUnreadableRolloutThatCannotBeRolledBack_isAccepted() {
        var resumed = Resumed.resumed(StoredField.CANARY_STAGES);

        seed(resumed.store(),
             DeploymentKey.deploymentKey(resumed.deploymentId()),
             resumed.stored().withState(DeploymentState.DRAINING.name(),
                                        resumed.stored().updatedAt()));
        seed(resumed.store(), AppBlueprintKey.appBlueprintKey(OTHER_APP), otherBlueprint());
        assertThat(resumed.manager().rollback(resumed.deploymentId()).isFailure()).isTrue();
        assertThat(outcome(startOther(resumed.manager()))).startsWith("succeeded");
    }

    /// What is listed is exactly what a start is refused for: each of these records either blocks the slice and is listed, or neither.
    @Test
    void listUnreadable_showsARecordExactlyWhenItRefusesAStart() {
        for (var corrupted : StoredField.values()) {
            var resumed = Resumed.resumed(corrupted);

            seed(resumed.store(), AppBlueprintKey.appBlueprintKey(OTHER_APP), otherBlueprint());
            var listed = resumed.manager().listUnreadable().stream().map(Deployment::deploymentId).toList();
            var refusedAsUnreadable = outcome(startOther(resumed.manager())).contains(CANNOT_BE_READ);

            assertThat(listed).as("corrupt %s", corrupted)
                      .isEqualTo(refusedAsUnreadable
                                 ? List.of(resumed.deploymentId())
                                 : List.of());
            assertThat(refusedAsUnreadable).as("corrupt %s", corrupted).isEqualTo(BLOCKING.contains(corrupted));
        }
    }

    @Test
    void listUnreadable_afterTheRollback_isEmpty() {
        var resumed = Resumed.resumed(StoredField.CANARY_STAGES);

        succeeded(resumed.manager().rollback(resumed.deploymentId()));
        assertThat(resumed.manager().listUnreadable()).isEmpty();
    }

    /// A rollback that would be refused is not offered.
    @Test
    void status_recordNoRollbackCanEnd_doesNotNameTheRollback() {
        var resumed = Resumed.resumed(StoredField.OLD_VERSION);

        assertThat(outcome(resumed.manager().status(resumed.deploymentId()))).contains(CANNOT_BE_READ)
                  .doesNotContain(WAY_OUT);
    }

    private static AppBlueprintValue otherBlueprint() {
        var slice = ResolvedSlice.resolvedSlice(BASE.withVersion(V3), 3, false).unwrap();

        return RolloutFixture.recordUsingNothingDurable(ExpandedBlueprint.expandedBlueprint(OTHER_APP, List.of(slice)),
                                                        1L);
    }

    private static Result<Deployment> startOther(DeploymentManager manager) {
        return manager.start(OTHER_APP.asString(),
                             V3,
                             DeploymentStrategy.ROLLING,
                             new StrategyConfig.RollingConfig(false),
                             HealthThresholds.DEFAULT,
                             CleanupPolicy.GRACE_PERIOD,
                             3);
    }

    private static Version runningVersion(KVStore<AetherKey, AetherValue> store) {
        return store.get(SliceTargetKey.sliceTargetKey(BASE))
                    .filter(SliceTargetValue.class::isInstance)
                    .map(SliceTargetValue.class::cast)
                    .map(SliceTargetValue::currentVersion)
                    .unwrap();
    }

    /// Each operation gets its own cluster, so one that wrongly succeeds does not change what the next one sees.
    private static void assertReportedUnreadable(StoredField corrupted) {
        var promoted = Resumed.resumed(corrupted);
        var completed = Resumed.resumed(corrupted);
        var reported = Resumed.resumed(corrupted);
        var promote = outcome(promoted.manager().promote(promoted.deploymentId()));
        var complete = outcome(completed.manager().complete(completed.deploymentId()));
        var status = outcome(reported.manager().status(reported.deploymentId()));

        SoftAssertions.assertSoftly(softly -> {
            softly.assertThat(promote)
                  .as("promote, corrupt %s", corrupted)
                  .contains(CANNOT_BE_READ);
            softly.assertThat(complete)
                  .as("complete, corrupt %s", corrupted)
                  .contains(CANNOT_BE_READ);
            softly.assertThat(status)
                  .as("status, corrupt %s", corrupted)
                  .contains(CANNOT_BE_READ);
            softly.assertThat(committedRecord(promoted.store(),
                                              promoted.deploymentId()))
                  .as("the record promote left, corrupt %s", corrupted)
                  .isEqualTo(promoted.stored());
            softly.assertThat(committedRecord(completed.store(),
                                              completed.deploymentId()))
                  .as("the record complete left, corrupt %s", corrupted)
                  .isEqualTo(completed.stored());
        });
    }

    private static String outcome(Result<Deployment> result) {
        return result.fold(Cause::message,
                           deployment -> "succeeded: " + deployment.state() + " at " + deployment.routing());
    }

    static DeploymentValue corrupt(DeploymentValue value, StoredField corrupted) {
        return DeploymentValue.deploymentValue(value.deploymentId(),
                                               value.blueprintId(),
                                               stored(StoredField.OLD_VERSION, corrupted, value.oldVersion()),
                                               stored(StoredField.NEW_VERSION, corrupted, value.newVersion()),
                                               stored(StoredField.STRATEGY, corrupted, value.strategy()),
                                               stored(StoredField.STATE, corrupted, value.state()),
                                               stored(StoredField.ROUTING, corrupted, value.routing()),
                                               corrupted == StoredField.CANARY_STAGES
                                               ? FALLING_PERCENTS
                                               : value.canaryStagePercents(),
                                               value.canaryStageMinutes(),
                                               storedThresholds(corrupted, value.thresholds()),
                                               stored(StoredField.CLEANUP_POLICY, corrupted, value.cleanupPolicy()),
                                               corrupted == StoredField.EMPTY_ARTIFACTS
                                               ? ""
                                               : stored(StoredField.ARTIFACTS, corrupted, value.artifacts()),
                                               value.newInstances(),
                                               value.createdAt(),
                                               value.updatedAt());
    }

    private static String storedThresholds(StoredField corrupted, String value) {
        return switch (corrupted) {
            case EMPTY_THRESHOLDS -> "";
            case APPROVAL_FLAG -> "0.01:500:tr#e";
            default -> stored(StoredField.THRESHOLDS, corrupted, value);
        };
    }

    private static String stored(StoredField field, StoredField corrupted, String value) {
        return field == corrupted
               ? GARBAGE
               : value;
    }
}
