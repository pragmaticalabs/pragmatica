// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.api.routes.ManagementRouter.GrantedHandler;
import org.pragmatica.aether.http.security.Authenticated;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.http.routing.RequestContext;
import org.pragmatica.http.routing.Route;
import org.pragmatica.http.routing.RouteSource;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;

/// A `GET` management route whose [GrantedHandler] runs a test-supplied body, for tests outside this package. It stands in for
/// a real [ManagementRoute], because the router dispatches only a path one of those matches (#4679).
public final class GrantedBodyRoute implements RouteSource {
    public interface Body {
        Promise<String> run(RequestContext request, Authenticated authenticated);
    }

    private final ManagementRoute standsInFor;
    private final Body body;

    private GrantedBodyRoute(ManagementRoute standsInFor, Body body) {
        this.standsInFor = standsInFor;
        this.body = body;
    }

    public static GrantedBodyRoute grantedBodyRoute(ManagementRoute standsInFor, Body body) {
        return new GrantedBodyRoute(standsInFor, body);
    }

    public static Result<ManagementRouter> routerWith(RouteSource[] sources, RouteSource... extra) {
        var replaced = Stream.of(extra)
                             .flatMap(RouteSource::routes)
                             .map(Route::name)
                             .collect(Collectors.toSet());
        RouteSource others = () -> Stream.of(sources)
                                         .flatMap(RouteSource::routes)
                                         .filter(route -> !replaced.contains(route.name()));

        return ManagementRouter.managementRouter(Stream.concat(Stream.of(others), Stream.of(extra))
                                                       .toArray(RouteSource[]::new));
    }

    @Override
    public Stream<Route<?>> routes() {
        GrantedHandler<String> handler = body::run;
        return Stream.of(ManagementRoutes.<String>route(standsInFor).toJson(handler));
    }
}
