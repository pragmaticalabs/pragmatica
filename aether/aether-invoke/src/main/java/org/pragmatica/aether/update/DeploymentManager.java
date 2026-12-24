// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.update;

import java.util.List;

import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;


public interface DeploymentManager {
    Promise<Unit> activate();

    /// #1533 — re-read the rollouts from the KV store when a restore has landed after [#activate] (a
    /// fresh cluster activates before its restore). A no-op unless active; idempotent.
    default Unit reloadRestoredState() {
        return Unit.unit();
    }

    Promise<Unit> deactivate();
    boolean isActive();

    Result<Deployment> start(String blueprintId,
                             Version newVersion,
                             DeploymentStrategy strategy,
                             StrategyConfig config,
                             HealthThresholds thresholds,
                             CleanupPolicy cleanupPolicy,
                             int instances);

    Result<Deployment> promote(String deploymentId);
    Result<Deployment> rollback(String deploymentId);
    Result<Deployment> complete(String deploymentId);
    /// Fails with [DeploymentError.DeploymentNotFound] for an id that has no record, and with [DeploymentError.DeploymentUnreadable] for one
    /// whose record cannot be read.
    Result<Deployment> status(String deploymentId);
    /// The active deployments whose record can be read.
    List<Deployment> list();
    /// The deployments that block a start and are not in [#list]: their record cannot be read, and a rollback still ends them. The
    /// settings and the routing in the answer are stand-ins where the stored ones cannot be read.
    List<Deployment> listUnreadable();
    Option<ActiveRouting> activeRouting(ArtifactBase artifactBase);

    record ActiveRouting(VersionRouting routing, Version oldVersion, Version newVersion) {}

    /// `applyDeadline` is the configured limit of a blueprint apply. It is only named in a refusal; the deployment engine enforces it.
    static DeploymentManager deploymentManager(ClusterNode<KVCommand<AetherKey>> clusterNode,
                                               KVStore<AetherKey, AetherValue> kvStore,
                                               TimeSpan applyDeadline) {
        return new DeploymentManagerImpl(clusterNode, kvStore, applyDeadline);
    }
}
