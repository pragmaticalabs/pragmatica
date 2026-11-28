// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.util.Map;
import java.util.Set;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.http.adapter.SliceRouter;
import org.pragmatica.aether.slice.ObservabilityCellRegistrar;
import org.pragmatica.aether.slice.SliceInvokerFacade;
import org.pragmatica.aether.slice.blueprint.SecurityOverrides;
import org.pragmatica.aether.slice.kvstore.AetherKey.HttpNodeRouteKey;
import org.pragmatica.http.routing.SliceVersionRegistry;
import org.pragmatica.http.routing.VersioningMetricsSink;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import static org.pragmatica.lang.Unit.unit;

/// A route publisher that hosts nothing: its presence makes the server's route-ready barrier real (a server with no publisher is always
/// ready), and every request for a route takes the remote branch.
final class HostsNothingRoutePublisher implements HttpRoutePublisher {
    @Override
    public Set<HttpNodeRouteKey> allLocalRoutes() {
        return Set.of();
    }

    @Override
    public Option<SliceRouter> findLocalRouter(String method, String prefix) {
        return Option.none();
    }

    @Override
    public Option<LocalRouteInfo> findLocalRoute(String method, String path) {
        return Option.none();
    }

    @Override
    public Promise<Unit> publishRoutes(Artifact artifact, ClassLoader classLoader, Object sliceInstance, SliceInvokerFacade invokerFacade) {
        return Promise.success(unit());
    }

    @Override
    public boolean hasRoutes(ClassLoader classLoader, Object sliceInstance) {
        return false;
    }

    @Override
    public Promise<Unit> unpublishRoutes(Artifact artifact) {
        return Promise.success(unit());
    }

    @Override
    public Option<SliceRouter> getSliceRouter(Artifact artifact) {
        return Option.none();
    }

    @Override
    public Unit updateSecurityOverrides(SecurityOverrides overrides) {
        return unit();
    }

    @Override
    public Unit setVersioningMetricsSink(VersioningMetricsSink sink) {
        return unit();
    }

    @Override
    public Map<Artifact, SliceVersionRegistry> versionRegistries() {
        return Map.of();
    }

    @Override
    public Unit setObservabilityCellRegistrar(ObservabilityCellRegistrar registrar) {
        return unit();
    }
}
