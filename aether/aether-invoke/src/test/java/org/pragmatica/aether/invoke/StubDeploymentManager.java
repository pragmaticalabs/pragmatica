// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.invoke;

import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.update.CleanupPolicy;
import org.pragmatica.aether.update.Deployment;
import org.pragmatica.aether.update.DeploymentError;
import org.pragmatica.aether.update.DeploymentManager;
import org.pragmatica.aether.update.DeploymentStrategy;
import org.pragmatica.aether.update.HealthThresholds;
import org.pragmatica.aether.update.StrategyConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import java.util.List;

/// Minimal stub for DeploymentManager used in unit tests.
@SuppressWarnings("JBCT-RET-01")
class StubDeploymentManager implements DeploymentManager {
    @Override
    public Result<Deployment> start(String blueprintId,
                                    Version newVersion,
                                    DeploymentStrategy strategy,
                                    StrategyConfig config,
                                    HealthThresholds thresholds,
                                    CleanupPolicy cleanupPolicy,
                                    int instances) {
        return DeploymentError.General.NOT_ASSIGNED.result();
    }

    @Override
    public Result<Deployment> promote(String deploymentId) {
        return DeploymentError.General.NOT_ASSIGNED.result();
    }

    @Override
    public Result<Deployment> rollback(String deploymentId) {
        return DeploymentError.General.NOT_ASSIGNED.result();
    }

    @Override
    public Result<Deployment> complete(String deploymentId) {
        return DeploymentError.General.NOT_ASSIGNED.result();
    }

    @Override
    public Result<Deployment> status(String deploymentId) {
        return DeploymentError.DeploymentNotFound.deploymentNotFound(deploymentId).result();
    }

    @Override
    public List<Deployment> list() {
        return List.of();
    }

    @Override
    public List<Deployment> listUnreadable() {
        return List.of();
    }

    @Override
    public Option<ActiveRouting> activeRouting(ArtifactBase artifactBase) {
        return Option.none();
    }

    @Override
    public Promise<Unit> activate() {
        return Promise.success(Unit.unit());
    }

    @Override
    public Promise<Unit> deactivate() {
        return Promise.success(Unit.unit());
    }

    @Override
    public boolean isActive() {
        return false;
    }
}
