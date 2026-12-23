// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.update;

import java.util.List;
import java.util.Map;

import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;


/// A rollout of one blueprint version. `oldVersion` and `newVersion` describe the rollout as a whole (`newVersion` is the blueprint's)
/// and name no slice artifact: a slice's versions are its own, in `sliceVersions`.
public record Deployment(String deploymentId,
                         String blueprintId,
                         Version oldVersion,
                         Version newVersion,
                         DeploymentState state,
                         DeploymentStrategy strategy,
                         StrategyConfig strategyConfig,
                         VersionRouting routing,
                         HealthThresholds thresholds,
                         CleanupPolicy cleanupPolicy,
                         List<ArtifactBase> artifacts,
                         Map<ArtifactBase, SliceVersions> sliceVersions,
                         int newInstances,
                         long createdAt,
                         long updatedAt) {
    /// The version of one slice that ran before the rollout and the version the rolled-out blueprint names for it.
    public record SliceVersions(Version oldVersion, Version newVersion) {
        public static SliceVersions sliceVersions(Version oldVersion, Version newVersion) {
            return new SliceVersions(oldVersion, newVersion);
        }

        public boolean isChanged() {
            return ! oldVersion.equals(newVersion);
        }
    }

    private static final Fn1<Cause, String> INVALID_TRANSITION = Causes.forOneValue("Invalid deployment state transition: %s");

    public static Deployment deployment(String deploymentId,
                                        String blueprintId,
                                        Version oldVersion,
                                        Version newVersion,
                                        DeploymentStrategy strategy,
                                        StrategyConfig strategyConfig,
                                        HealthThresholds thresholds,
                                        CleanupPolicy cleanupPolicy,
                                        List<ArtifactBase> artifacts,
                                        Map<ArtifactBase, SliceVersions> sliceVersions,
                                        int newInstances) {
        var now = System.currentTimeMillis();

        return new Deployment(deploymentId,
                              blueprintId,
                              oldVersion,
                              newVersion,
                              DeploymentState.PENDING,
                              strategy,
                              strategyConfig,
                              VersionRouting.ALL_OLD,
                              thresholds,
                              cleanupPolicy,
                              List.copyOf(artifacts),
                              Map.copyOf(sliceVersions),
                              newInstances,
                              now,
                              now);
    }

    /// The versions of the slice `base`; empty when the rollout does not include it or its versions are no longer committed.
    public Option<SliceVersions> versionsOf(ArtifactBase base) {
        return Option.option(sliceVersions.get(base));
    }

    public Result<Deployment> deploy() {
        return transitionTo(DeploymentState.DEPLOYING);
    }

    public Result<Deployment> deployed() {
        return transitionTo(DeploymentState.DEPLOYED);
    }

    public Result<Deployment> route(VersionRouting newRouting) {
        return transitionTo(DeploymentState.ROUTING).map(d -> d.withRouting(newRouting));
    }

    /// Promotion moves all traffic to the new version, so it carries that routing itself: a caller that only
    /// changed the state would commit `PROMOTING` with the last split (#4378).
    public Result<Deployment> promote() {
        return transitionTo(DeploymentState.PROMOTING).map(d -> d.withRouting(VersionRouting.ALL_NEW));
    }

    public Result<Deployment> rollback() {
        return transitionTo(DeploymentState.ROLLING_BACK);
    }

    public Result<Deployment> rolledBack() {
        return transitionTo(DeploymentState.ROLLED_BACK);
    }

    public Result<Deployment> complete() {
        return transitionTo(DeploymentState.COMPLETED);
    }

    public Result<Deployment> fail() {
        return transitionTo(DeploymentState.FAILED);
    }

    public boolean isTerminal() {
        return state.isTerminal();
    }

    public boolean isActive() {
        return state.isActive();
    }

    public long age() {
        return System.currentTimeMillis() - createdAt;
    }

    public long timeSinceUpdate() {
        return System.currentTimeMillis() - updatedAt;
    }

    private Result<Deployment> transitionTo(DeploymentState newState) {
        if (!state.validTransitions().contains(newState)) {
            return INVALID_TRANSITION.apply(state + " -> " + newState).result();
        }

        return Result.success(new Deployment(deploymentId,
                                             blueprintId,
                                             oldVersion,
                                             newVersion,
                                             newState,
                                             strategy,
                                             strategyConfig,
                                             routing,
                                             thresholds,
                                             cleanupPolicy,
                                             artifacts,
                                             sliceVersions,
                                             newInstances,
                                             createdAt,
                                             System.currentTimeMillis()));
    }

    private Deployment withRouting(VersionRouting newRouting) {
        return new Deployment(deploymentId,
                              blueprintId,
                              oldVersion,
                              newVersion,
                              state,
                              strategy,
                              strategyConfig,
                              newRouting,
                              thresholds,
                              cleanupPolicy,
                              artifacts,
                              sliceVersions,
                              newInstances,
                              createdAt,
                              updatedAt);
    }
}
