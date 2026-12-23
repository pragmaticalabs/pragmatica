// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.util.stream.Stream;

import org.pragmatica.aether.http.adapter.ErrorMapper;
import org.pragmatica.aether.http.adapter.SliceRouter;
import org.pragmatica.aether.http.adapter.SliceRouterFactory;
import org.pragmatica.aether.http.handler.security.SecurityPolicy;
import org.pragmatica.http.routing.Route;
import org.pragmatica.http.routing.RouteSource;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Promise;


/// ServiceLoader-discoverable [`SliceRouterFactory`] used by [`AppHttpServerRolloutSplitTest`]: every version of the
/// slice serves the same route, and the response body names the version that served the request.
public final class VersionedRouteFactory implements RouteSource, SliceRouterFactory<VersionedRouteFactory.Slice> {
    public static final String PATH_PREFIX = "/split/";

    /// The slice instance: carries only its version.
    public record Slice(String version) {}

    @Override
    public Class<Slice> sliceType() {
        return Slice.class;
    }

    @Override
    public int routeSecurityContract() {
        return ROUTE_SECURITY_CONTRACT;
    }

    @Override
    public SliceRouter create(Slice slice) {
        return create(slice, JsonMapper.defaultJsonMapper());
    }

    @Override
    public SliceRouter create(Slice slice, JsonMapper jsonMapper) {
        RouteSource source = () -> versionRoutes(slice.version());

        return SliceRouter.sliceRouter(source, ErrorMapper.defaultMapper(), jsonMapper);
    }

    @Override
    public Stream<Route<?>> routes() {
        return versionRoutes("declared");
    }

    private static Stream<Route<?>> versionRoutes(String version) {
        return Stream.of(Route.<String> get(PATH_PREFIX)
                              .withoutParameters()
                              .to(_ -> Promise.success(version))
                              .named("list")
                              .withSecurity(SecurityPolicy.publicRoute())
                              .asJson());
    }
}
