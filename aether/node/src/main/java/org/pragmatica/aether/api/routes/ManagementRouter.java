// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.http.handler.security.SecurityContext;
import org.pragmatica.aether.http.security.Authenticated;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.aether.management.route.MatchedRoute;
import org.pragmatica.http.ContentCategory;
import org.pragmatica.http.ContentType;
import org.pragmatica.http.Headers;
import org.pragmatica.http.HttpMethod;
import org.pragmatica.http.HttpStatusAware;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.JsonCodec;
import org.pragmatica.http.ResponseSerializer;
import org.pragmatica.http.routing.Handler;
import org.pragmatica.http.routing.JsonCodecAdapter;
import org.pragmatica.http.routing.PathUtils;
import org.pragmatica.http.routing.RequestContext;
import org.pragmatica.http.routing.RequestRouter;
import org.pragmatica.http.routing.Route;
import org.pragmatica.http.routing.RouteSource;
import org.pragmatica.http.HttpRequest;
import org.pragmatica.http.server.ResponseWriter;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.type.TypeToken;
import org.pragmatica.lang.utils.Causes;

import io.netty.handler.codec.http.DefaultHttpHeadersFactory;
import io.netty.handler.codec.http.HttpHeaders;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


public final class ManagementRouter {
    private static final Logger log = LoggerFactory.getLogger(ManagementRouter.class);

    private final RequestRouter requestRouter;
    private final JsonCodec jsonCodec;
    private final Map<String, Route<?>> routesByName;

    private ManagementRouter(RequestRouter requestRouter, JsonCodec jsonCodec, Map<String, Route<?>> routesByName) {
        this.requestRouter = requestRouter;
        this.jsonCodec = jsonCodec;
        this.routesByName = routesByName;
    }

    /// Assembles the router over `sources`. A route table has one handler per route name: a name two registrations share
    /// refuses the whole table with a [DuplicateRoute] naming both sources, so a node never starts with one handler silently
    /// hiding another. A route with no name is not a registration under a name (it dispatches by path) and may repeat.
    public static Result<ManagementRouter> managementRouter(RouteSource... sources) {
        var registrations = Stream.of(sources).flatMap(ManagementRouter::registrationsOf).toList();

        return firstDuplicate(registrations).fold(() -> Result.success(assemble(sources, registrations)),
                                                  DuplicateRoute::result);
    }

    private static ManagementRouter assemble(RouteSource[] sources, List<Registration> registrations) {
        var byName = registrations.stream().collect(Collectors.toMap(Registration::name, Registration::route));

        return new ManagementRouter(RequestRouter.with(sources), JsonCodecAdapter.defaultCodec(), Map.copyOf(byName));
    }

    private static Stream<Registration> registrationsOf(RouteSource source) {
        return source.routes()
                     .filter(route -> !route.name()
                                            .isEmpty())
                     .map(route -> Registration.registration(source, route));
    }

    private static Option<DuplicateRoute> firstDuplicate(List<Registration> registrations) {
        return Option.from(registrations.stream()
                                        .collect(Collectors.groupingBy(Registration::name,
                                                                       LinkedHashMap::new,
                                                                       Collectors.toList()))
                                        .values()
                                        .stream()
                                        .filter(group -> group.size() > 1)
                                        .findFirst()).map(DuplicateRoute::duplicateRoute);
    }

    private record Registration(String source, Route<?> route) {
        static Registration registration(RouteSource source, Route<?> route) {
            return new Registration(source.getClass().getName(),
                                    route);
        }

        String name() {
            return route.name();
        }
    }

    /// Two registrations under one route name: the table cannot say which handler the name reaches. Names the route and the
    /// source of the first two registrations (the same source twice when one source registers the name twice).
    public record DuplicateRoute(String routeName, String firstSource, String secondSource) implements Cause, HttpStatusAware {
        static DuplicateRoute duplicateRoute(List<Registration> registrations) {
            return new DuplicateRoute(registrations.get(0).name(),
                                      registrations.get(0).source(),
                                      registrations.get(1).source());
        }

        @Override
        public String message() {
            return "Route '" + routeName
                 + "' is registered twice: by " + firstSource
                 + " and by " + secondSource
                 + "; a route table has one handler per route name";
        }

        @Override
        public HttpStatus httpStatus() {
            return HttpStatus.INTERNAL_SERVER_ERROR;
        }
    }

    /// The handler registered under a [ManagementRoute] name, or none. Read-only; lets a test ask the SAME lookup `dispatch` uses
    /// which handler a declared route resolves to, and how many path slots that handler consumes (#1921).
    public Option<Route<?>> registered(String name) {
        return Option.option(routesByName.get(name));
    }

    /// A route handler that acts on the request's [Authenticated], and through it on the ADMIN grant minted at the
    /// credential match. The router hands it the `Authenticated` the management server validated, as an argument; the
    /// grant is never read from anywhere else. Package-private: only a route declared in this package can receive one.
    @FunctionalInterface
    interface GrantedHandler<T> extends Handler<T> {
        Cause UNGRANTED_CALL = Causes.cause("A granted management route was called without the request's authentication");

        Promise<T> handle(RequestContext request, Authenticated authenticated);

        /// A call that carries no `Authenticated` refuses: a wrapper that hides this type from the router fails closed
        /// instead of running the route ungranted.
        @Override
        default Promise<T> handle(RequestContext request) {
            return UNGRANTED_CALL.promise();
        }
    }

    /// Dispatches with no grant: the route sees an anonymous, ungranted [Authenticated]. For callers that validated
    /// nothing; the management server passes what it validated through [#handle(HttpRequest, ResponseWriter, Authenticated)].
    public boolean handle(HttpRequest ctx, ResponseWriter response) {
        return handle(ctx,
                      response,
                      Authenticated.authenticated(SecurityContext.securityContext()));
    }

    /// Dispatches the request; a [GrantedHandler] route receives `authenticated`, every other route the request alone.
    public boolean handle(HttpRequest ctx, ResponseWriter response, Authenticated authenticated) {
        return parseMethod(ctx.method().name()).flatMap(method -> dispatch(method, ctx, response, authenticated))
                          .or(false);
    }

    private Option<Boolean> dispatch(HttpMethod method,
                                     HttpRequest ctx,
                                     ResponseWriter response,
                                     Authenticated authenticated) {
        var matchResult = ManagementRoute.match(method, ctx.path());

        if (matchResult.isSuccess()) {
            var matched = matchResult.unwrap();
            var route = routesByName.get(matched.route().name());

            if (route != null) {
                log.trace("ManagementRoute matched: {} target={}",
                          matched.route().name(),
                          matched.route().target());
                handleRoute(route, ctx, response, authenticated);

                return Option.some(true);
            }

            log.debug("ManagementRoute {} matched but no Route handler registered under that name",
                      matched.route().name());
        }

        return requestRouter.findRoute(method,
                                       ctx.path())
                            .map(route -> {
                                handleRoute(route, ctx, response, authenticated);

                                return true;
                            });
    }

    private void handleRoute(Route<?> route,
                             HttpRequest serverCtx,
                             ResponseWriter response,
                             Authenticated authenticated) {
        var routingCtx = adaptContext(serverCtx, route);

        invoke(route.handler(),
               routingCtx,
               authenticated).onFailure(cause -> writeError(response, cause, serverCtx))
              .onSuccess(value -> writeSuccess(value,
                                               route.contentType(),
                                               response,
                                               serverCtx));
    }

    private static Promise<?> invoke(Handler<?> handler, RequestContext routingCtx, Authenticated authenticated) {
        return switch (handler) {
            case GrantedHandler<?> granted -> handleGranted(granted, routingCtx, authenticated);
            default -> handler.handle(routingCtx);
        };
    }

    /// The one place a grant reaches route code: a dead grant is refused here with `SecurityError.DEAD_GRANT` before the
    /// route body runs (#3907, RULING C-3907-1). The route reads the grant through [Authenticated#liveGrant()], which
    /// refuses the same way if the route holds the `Authenticated` past this call.
    private static <T> Promise<T> handleGranted(GrantedHandler<T> granted,
                                                RequestContext routingCtx,
                                                Authenticated authenticated) {
        return authenticated.liveGrant()
                            .fold(ManagementRouter::refuseDeadGrant,
                                  _ -> granted.handle(routingCtx, authenticated));
    }

    /// A dead grant reaching a route is a server defect (the grant leaked out of its request): the details go to the
    /// server log, the client body stays generic (RULING C-3907-2).
    private static <T> Promise<T> refuseDeadGrant(Cause cause) {
        log.error("Refused a granted route: {}", cause.message());

        return cause.promise();
    }

    private void writeError(ResponseWriter response, org.pragmatica.lang.Cause cause, HttpRequest serverCtx) {
        ProblemResponses.writeProblem(response, cause, serverCtx.path(), serverCtx.requestId());
    }

    private void writeSuccess(Object value, ContentType contentType, ResponseWriter response, HttpRequest serverCtx) {
        if (value instanceof Option<?> opt && opt.isEmpty()) {
            response.noContent();

            return;
        }

        if (value instanceof String json && contentType.category() == ContentCategory.JSON) {
            response.write(HttpStatus.OK, json.getBytes(StandardCharsets.UTF_8), contentType);

            return;
        }

        ResponseSerializer.serialize(value, contentType, jsonCodec)
                          .onFailure(cause -> writeError(response, cause, serverCtx))
                          .onSuccess(bytes -> response.write(successStatus(value),
                                                             bytes,
                                                             contentType));
    }

    /// `200` unless the value declares its own status ([StatusBearingResponse], #1354).
    private static HttpStatus successStatus(Object value) {
        return value instanceof StatusBearingResponse bearing
               ? bearing.httpStatus()
               : HttpStatus.OK;
    }

    private org.pragmatica.http.routing.RequestContext adaptContext(HttpRequest serverCtx, Route<?> route) {
        return ServerRequestContextAdapter.serverRequestContextAdapter(serverCtx, route, jsonCodec);
    }

    private static Option<HttpMethod> parseMethod(String method) {
        return Result.lift(org.pragmatica.lang.utils.Causes::fromThrowable,
                           () -> HttpMethod.valueOf(method.toUpperCase(Locale.ROOT)))
                     .option();
    }

    private record ServerRequestContextAdapter(HttpRequest serverCtx,
                                               Route<?> route,
                                               JsonCodec jsonCodec,
                                               HttpHeaders responseHeaders,
                                               AtomicReference<List<String>> pathParamsRef) implements org.pragmatica.http.routing.RequestContext {
        static ServerRequestContextAdapter serverRequestContextAdapter(HttpRequest serverCtx,
                                                                       Route<?> route,
                                                                       JsonCodec jsonCodec) {
            return new ServerRequestContextAdapter(serverCtx,
                                                   route,
                                                   jsonCodec,
                                                   DefaultHttpHeadersFactory.headersFactory()
                                                                            .withCombiningHeaders(true)
                                                                            .newHeaders(),
                                                   new AtomicReference<>());
        }

        @Override
        public org.pragmatica.http.HttpMethod method() {
            return serverCtx.method();
        }

        @Override
        public String path() {
            return serverCtx.path();
        }

        @Override
        public String requestId() {
            return serverCtx.requestId();
        }

        @Override
        public byte[] body() {
            return serverCtx.body();
        }

        @Override
        public String bodyAsString() {
            return serverCtx.bodyAsString();
        }

        @Override
        public org.pragmatica.http.QueryParams queryParams() {
            return serverCtx.queryParams();
        }

        @Override
        public org.pragmatica.http.Headers headers() {
            return serverCtx.headers();
        }

        @Override
        public Headers trailers() {
            return serverCtx.trailers();
        }

        @Override
        public <T> Result<T> fromJson(TypeToken<T> literal) {
            return jsonCodec.deserialize(serverCtx.body(), literal);
        }

        @Override
        public List<String> pathParams() {
            var params = pathParamsRef.get();

            if (params == null) {
                params = initPathParams();
                pathParamsRef.set(params);
            }

            return params;
        }

        @Override
        public HttpHeaders responseHeaders() {
            return responseHeaders;
        }

        private List<String> initPathParams() {
            var normalizedPath = PathUtils.normalize(serverCtx.path());
            var routePath = route.path();

            if (normalizedPath.length() <= routePath.length()) {
                return List.of();
            }

            var remainder = normalizedPath.substring(routePath.length());

            if (remainder.startsWith("/")) {
                remainder = remainder.substring(1);
            }

            if (remainder.isEmpty()) {
                return List.of();
            }

            var elements = remainder.split("/", 1024);

            if (elements[elements.length - 1].isEmpty()) {
                return List.of(elements).subList(0, elements.length - 1);
            }

            return List.of(elements);
        }
    }
}
