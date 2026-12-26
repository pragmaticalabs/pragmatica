// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.pragmatica.aether.api.routes.ManagementRouter.GrantedHandler;
import org.pragmatica.aether.http.security.Authenticated;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.http.routing.RequestContext;
import org.pragmatica.http.routing.Route;
import org.pragmatica.http.routing.RouteSource;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;


/// A `GET` management route whose handler is a [GrantedHandler], for tests outside this package (the type is
/// package-private, so only code here can implement it). It records the [Authenticated] the router handed it and
/// whether that grant was live while the handler ran; the throwing variant then throws, as a broken handler does.
public final class GrantedRouteProbe implements RouteSource {
    /// The router dispatches only a path a [ManagementRoute] matches (#4679), so the probe stands in for a real one.
    private static final ManagementRoute STANDS_IN_FOR = ManagementRoute.CLUSTER_MEMBERSHIP_GET;

    public static final String PATH = STANDS_IN_FOR.prefix();

    private final boolean throwing;
    private final AtomicReference<Authenticated> received = new AtomicReference<>();
    private final AtomicBoolean liveAtCall = new AtomicBoolean();
    private final AtomicReference<String> grantedByAtCall = new AtomicReference<>("");

    private GrantedRouteProbe(boolean throwing) {
        this.throwing = throwing;
    }

    public static GrantedRouteProbe answering() {
        return new GrantedRouteProbe(false);
    }

    public static GrantedRouteProbe throwing() {
        return new GrantedRouteProbe(true);
    }

    /// The router a management server assembles from its own `sources`, with this probe's route in place of the one it
    /// stands in for.
    public Result<ManagementRouter> routerWith(RouteSource[] sources) {
        RouteSource others = () -> Stream.of(sources)
                                         .flatMap(RouteSource::routes)
                                         .filter(route -> !route.name()
                                                                .equals(STANDS_IN_FOR.name()));

        return ManagementRouter.managementRouter(others, this);
    }

    @Override
    public Stream<Route<?>> routes() {
        GrantedHandler<String> handler = this::handle;

        return Stream.of(ManagementRoutes.<String>route(STANDS_IN_FOR).toJson(handler));
    }

    /// The [Authenticated] the router handed the route, none if the route never ran.
    public Option<Authenticated> received() {
        return Option.option(received.get());
    }

    /// True when the route ran with a grant that was live at that moment.
    public boolean liveAtCall() {
        return liveAtCall.get();
    }

    /// The principal named on the grant the route saw while it ran, empty if it saw none (or the route never ran).
    public String grantedByAtCall() {
        return grantedByAtCall.get();
    }

    private Promise<String> handle(RequestContext request, Authenticated authenticated) {
        received.set(authenticated);
        liveAtCall.set(authenticated.liveGrant()
                                    .map(Option::isPresent)
                                    .or(false));

        grantedByAtCall.set(authenticated.liveGrant()
                                         .unwrap()
                                         .map(grant -> grant.grantedBy().value())
                                         .or(""));

        if (throwing) {
            throw new IllegalStateException("The granted probe route throws");
        }

        return Promise.success("\"granted\"");
    }
}
