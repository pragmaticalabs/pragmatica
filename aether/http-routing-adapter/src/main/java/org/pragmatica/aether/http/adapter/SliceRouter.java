// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.http.adapter;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.http.adapter.impl.SliceRequestContext;
import org.pragmatica.aether.http.handler.HttpRequestContext;
import org.pragmatica.aether.http.handler.HttpResponseData;
import org.pragmatica.http.ContentType;
import org.pragmatica.http.HttpError;
import org.pragmatica.http.HttpMethod;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.HttpStatusAware;
import org.pragmatica.http.JsonCodec;
import org.pragmatica.http.ProblemDetailJson;
import org.pragmatica.http.ProblemDetail;
import org.pragmatica.http.ResponseSerializer;
import org.pragmatica.http.routing.JsonCodecAdapter;
import org.pragmatica.http.routing.RequestRouter;
import org.pragmatica.http.routing.ParameterError;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.http.routing.Route;
import org.pragmatica.http.routing.RouteMountMode;
import org.pragmatica.http.routing.RouteMounting;
import org.pragmatica.http.routing.RouteSource;
import org.pragmatica.http.routing.SliceVersionRegistry;
import org.pragmatica.http.routing.SuccessSpec;
import org.pragmatica.http.routing.VersionResponseHeaders;
import org.pragmatica.http.routing.VersionSelectionError;
import org.pragmatica.http.routing.VersionSelector;
import org.pragmatica.http.routing.VersioningMetricsSink;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.Functions.Fn1;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


public interface SliceRouter {
    Logger log = LoggerFactory.getLogger(SliceRouter.class);
    Promise<HttpResponseData> handle(HttpRequestContext request);

    /// The slice's API version registry (#198 §6.4), exposed for runtime introspection
    /// (`GET /api/versions`) and for the deprecation/sunset/successor header policy (§8.2).
    SliceVersionRegistry versionRegistry();

    /// Return a router that emits #198 §11.1 versioning metrics under `sliceName` to `sink`, sharing
    /// this router's composed routes and registry. The publisher calls this once per deployed slice
    /// so the metrics backend (Micrometer) stays out of the generated factory; the default no-op sink
    /// keeps unobserved routers (tests, unversioned wiring) zero-cost.
    ///
    /// @param sliceName the slice's identity used as the `slice` metric tag
    /// @param sink      the versioning metrics sink
    /// @return an observability-wired router
    SliceRouter withObservability(String sliceName, VersioningMetricsSink sink);

    /// Return a router whose every route handler is wrapped once with its per-injection-point
    /// observability cell (#277 increment 2). The publisher supplies a `RouteDecorator` that mints,
    /// registers, and closes each route's handler over its cell; applying it here rebuilds the dispatch
    /// routers over the rewrapped routes so the per-call path stays a plain route lookup with no per-call
    /// cell resolution. `RouteDecorator.IDENTITY` leaves the router untouched.
    ///
    /// @param decorator the per-route handler rewrap to apply once
    /// @return a router dispatching over the decorated routes
    SliceRouter withInvocationCells(RouteDecorator decorator);

    static SliceRouter sliceRouter(RouteSource routes, ErrorMapper errorMapper, JsonMapper jsonMapper) {
        return sliceRouter(routes, errorMapper, jsonMapper, RouteMountMode.pathMode());
    }

    static SliceRouter sliceRouter(RouteSource routes,
                                   ErrorMapper errorMapper,
                                   JsonMapper jsonMapper,
                                   RouteMountMode mountMode) {
        return sliceRouter(routes, errorMapper, jsonMapper, mountMode, JsonCodecAdapter.forMapper(jsonMapper));
    }

    /// As [#sliceRouter(RouteSource, ErrorMapper, JsonMapper, RouteMountMode)], with the JSON codec request
    /// bodies and responses go through: a slice's generated routes pass [GeneratedJsonCodec] here, with
    /// `jsonMapper` as its fallback.
    static SliceRouter sliceRouter(RouteSource routes,
                                   ErrorMapper errorMapper,
                                   JsonMapper jsonMapper,
                                   RouteMountMode mountMode,
                                   JsonCodec jsonCodec) {
        return sliceRouter(routes, errorMapper, jsonMapper, mountMode, JsonCodecSource.constant(jsonCodec));
    }

    /// As [#sliceRouter(RouteSource, ErrorMapper, JsonMapper, RouteMountMode, JsonCodec)], with the codec taken from
    /// `jsonCodecs` once per request: that one codec decodes the request body and encodes the response, so a codec
    /// switch (a slice's `[json]` settings changing) never splits a request between two codecs. A slice's generated
    /// routes pass a source over the slice's JSON codec settings here.
    static SliceRouter sliceRouter(RouteSource routes,
                                   ErrorMapper errorMapper,
                                   JsonMapper jsonMapper,
                                   RouteMountMode mountMode,
                                   JsonCodecSource jsonCodecs) {
        var composed = RouteMounting.compose(routes, mountMode);

        record sliceRouter(RequestRouter requestRouter,
                           Map<Integer, RequestRouter> versionedRouters,
                           SliceVersionRegistry versionRegistry,
                           RouteMountMode mountMode,
                           ErrorMapper errorMapper,
                           JsonMapper jsonMapper,
                           JsonCodecSource jsonCodecs,
                           String sliceName,
                           VersioningMetricsSink metricsSink,
                           List<Route<?>> composedRoutes) implements SliceRouter {
            /// #2791: every error answer of a slice route is an RFC 9457 problem document.
            private static final Map<String, String> PROBLEM_HEADERS = Map.of("Content-Type", "application/problem+json");

            private static final byte[] NO_BODY = new byte[0];

            private static final Fn1<Cause, String> NULL_SUCCESS = Causes.forOneValue("Route %s completed with a null success value, a JBCT violation: return Unit for no body or Option for an absent value");

            private static final Cause EMPTY_OPTION = Causes.cause("Resource not found");

            @Override
            public SliceRouter withObservability(String sliceName, VersioningMetricsSink sink) {
                return new sliceRouter(requestRouter,
                                       versionedRouters,
                                       versionRegistry,
                                       mountMode,
                                       errorMapper,
                                       jsonMapper,
                                       jsonCodecs,
                                       sliceName,
                                       sink,
                                       composedRoutes);
            }

            /// Rebuild the dispatch routers over the decorator-rewrapped routes (#277 increment 2). Each
            /// route keeps its method/path/spacers/arity/version/security identity — only the handler is
            /// wrapped — so routing behaviour is unchanged while every invocation now flows through its
            /// cell. Both the path-mode router and any per-version routers are rebuilt from the SAME
            /// decorated list so every dispatch shape is covered.
            @Override
            public SliceRouter withInvocationCells(RouteDecorator decorator) {
                var decorated = composedRoutes.stream().map(decorator::decorate).toList();
                var newVersioned = mountMode.isHeaderMode() && versionRegistry.isVersioned()
                                   ? perVersionRouters(decorated)
                                   : Map.<Integer, RequestRouter> of();

                return new sliceRouter(RequestRouter.with(routeSourceOf(decorated)),
                                       newVersioned,
                                       versionRegistry,
                                       mountMode,
                                       errorMapper,
                                       jsonMapper,
                                       jsonCodecs,
                                       sliceName,
                                       metricsSink,
                                       decorated);
            }

            @Override
            public Promise<HttpResponseData> handle(HttpRequestContext request) {
                return parseMethod(request.method()).map(method -> findAndHandleRoute(method, request))
                                  .or(() -> Promise.success(methodNotAllowed(request)));
            }

            private Promise<HttpResponseData> findAndHandleRoute(HttpMethod method, HttpRequestContext request) {
                return mountMode.isHeaderMode()
                       ? handleHeaderMode(method, request)
                       : handlePathMode(method, request);
            }

            private Promise<HttpResponseData> handlePathMode(HttpMethod method, HttpRequestContext request) {
                return requestRouter.findRoute(method,
                                               request.path())
                                    .map(route -> handleVersionedRoute(route, request))
                                    .or(() -> Promise.success(notFound(request)));
            }

            private Promise<HttpResponseData> handleHeaderMode(HttpMethod method, HttpRequestContext request) {
                // Unversioned slices are unaffected by header mode — route them with the full
                // spacer-aware path matcher, exactly as in path mode.
                if (!versionRegistry.isVersioned()) {
                    return handlePathMode(method, request);
                }

                return dispatchHeaderMode(method, request);
            }

            /// Header-mode dispatch (#198 §7), with version factored OUT of route matching: each
            /// declared version owns a dedicated [RequestRouter] built from that version's routes at
            /// their bare paths. The version is selected by [VersionSelector] from the set of versions
            /// that actually have a matching route for `(method, barePath)`; the chosen version's
            /// router then performs the SAME arity+spacer-aware selection used in path mode. This keeps
            /// path-shape selection (collection vs get vs nested spacer) independent of version
            /// selection, so every shape of every version is reachable.
            private Promise<HttpResponseData> dispatchHeaderMode(HttpMethod method, HttpRequestContext request) {
                var barePath = request.path();
                var available = availableVersions(method, barePath);

                if (available.isEmpty()) {
                    return Promise.success(notFound(request));
                }
                // #198 §11.1: a header-mode request to a routable bare path that omitted the version
                // header is observable here (the absent-header branch) whether the registry resolves
                // it via fallback or rejects it — emit the missing-header counter, mirroring the prior
                // dispatcher which fired it only after a matching route for the path was found.
                if (headerValue(request).isEmpty()) {
                    metricsSink.missingVersionHeader(sliceName);
                }

                return VersionSelector.select(versionRegistry,
                                              available,
                                              mountMode.headerName(),
                                              headerValue(request))
                                      .fold(cause -> Promise.success(versionError(cause, request)),
                                            version -> dispatchToVersion(version, method, request));
            }

            /// The versions whose dedicated router has a matching route for `(method, barePath)`.
            private Set<Integer> availableVersions(HttpMethod method, String barePath) {
                return versionedRouters.entrySet()
                                       .stream()
                                       .filter(entry -> entry.getValue()
                                                             .findRoute(method, barePath)
                                                             .isPresent())
                                       .map(Map.Entry::getKey)
                                       .collect(Collectors.toUnmodifiableSet());
            }

            /// Delegate to the chosen version's router for the final arity+spacer-aware route match.
            private Promise<HttpResponseData> dispatchToVersion(int version,
                                                                HttpMethod method,
                                                                HttpRequestContext request) {
                return Option.option(versionedRouters.get(version))
                             .flatMap(router -> router.findRoute(method,
                                                                 request.path()))
                             .map(route -> handleVersionedRoute(route, request))
                             .or(() -> Promise.success(notFound(request)));
            }

            private Option<String> headerValue(HttpRequestContext request) {
                return Option.option(request.headers().get(mountMode.headerName().toLowerCase(Locale.ROOT))).flatMap(values -> Option.from(values.stream()
                                                                                                                                                 .findFirst()));
            }

            private HttpResponseData versionError(Cause cause, HttpRequestContext request) {
                var status = cause instanceof VersionSelectionError.MissingVersionHeader
                             ? HttpStatus.BAD_REQUEST
                             : HttpStatus.NOT_FOUND;

                return problemResponse(cause, status, HttpError.clientMessage(cause), request);
            }

            private Promise<HttpResponseData> handleVersionedRoute(Route<?> route, HttpRequestContext request) {
                return handleRoute(route, request).map(response -> decorateVersioned(route, request, response));
            }

            /// #198 §8.2 + §11.1: enrich a versioned route's response with deprecation/sunset/successor
            /// headers and emit the versioned + (when applicable) deprecated request counters. Bypassed
            /// for unversioned routes (`version == 0`) so unversioned slices are untouched.
            private HttpResponseData decorateVersioned(Route<?> route,
                                                       HttpRequestContext request,
                                                       HttpResponseData response) {
                if (route.version() == 0) {
                    return response;
                }

                emitVersionMetrics(route.version(), request.method(), response.statusCode());

                return withLifecycleHeaders(route.version(), request.path(), response);
            }

            @Contract
            private void emitVersionMetrics(int version, String method, int status) {
                metricsSink.versionedRequest(sliceName, version, method, status);
                if (isDeprecated(version)) {
                    metricsSink.deprecatedRequest(sliceName, version);
                }
            }

            private boolean isDeprecated(int version) {
                return versionRegistry.versions()
                                      .stream()
                                      .anyMatch(info -> info.version() == version && info.deprecated());
            }

            private HttpResponseData withLifecycleHeaders(int version, String requestPath, HttpResponseData response) {
                var lifecycleHeaders = VersionResponseHeaders.headers(versionRegistry, version, requestPath);

                return lifecycleHeaders.isEmpty()
                       ? response
                       : new HttpResponseData(response.statusCode(),
                                              mergeHeaders(response.headers(), lifecycleHeaders),
                                              response.body());
            }

            private static Map<String, String> mergeHeaders(Map<String, String> base, Map<String, String> extra) {
                var merged = new HashMap<>(base);

                merged.putAll(extra);

                return Map.copyOf(merged);
            }

            private Promise<HttpResponseData> handleRoute(Route<?> route, HttpRequestContext request) {
                // Sampled once: the body is decoded and the response encoded by this one codec.
                var jsonCodec = jsonCodecs.current();
                var context = SliceRequestContext.sliceRequestContext(request, route, jsonCodec);

                return invokeHandler(route, context).map(result -> resultToResponse(result, route, request, jsonCodec))
                                    .recover(cause -> errorToResponse(cause, request));
            }

            private HttpResponseData resultToResponse(Object result,
                                                      Route<?> route,
                                                      HttpRequestContext request,
                                                      JsonCodec jsonCodec) {
                return switch (result) {
                    case Result.Success<?> success -> successToResponse(success.value(), route, request, jsonCodec);
                    case Result.Failure<?> failure -> errorToResponse(failure.cause(), request);
                    case null, default -> successToResponse(result, route, request, jsonCodec);
                };
            }

            private <T> Promise<T> invokeHandler(Route<T> route, SliceRequestContext context) {
                return route.handler()
                            .handle(context);
            }

            /// The success answer (#2805). A null value is a JBCT violation and answers 500, logged at WARN with the route;
            /// an empty [Option] answers 404 and a present one answers its value; a [Unit] answers with no body, 204 unless
            /// the route declares a status; any other value answers its body, 200 unless the route declares a status.
            private HttpResponseData successToResponse(Object value,
                                                       Route<?> route,
                                                       HttpRequestContext request,
                                                       JsonCodec jsonCodec) {
                return switch (value) {
                    case null -> errorToResponse(HttpStatus.INTERNAL_SERVER_ERROR.with(NULL_SUCCESS.apply(routeLabel(route))),
                                                 request);
                    case Option.None<?>_ -> errorToResponse(HttpStatus.NOT_FOUND.with(EMPTY_OPTION), request);
                    case Option.Some<?> some -> presentToResponse(some.value(), route, request, jsonCodec);
                    default -> presentToResponse(value, route, request, jsonCodec);
                };
            }

            private static String routeLabel(Route<?> route) {
                return route.name()
                            .isEmpty()
                       ? route.method() + " " + route.path()
                       : "'" + route.name() + "' (" + route.method() + " " + route.path() + ")";
            }

            private HttpResponseData presentToResponse(Object value,
                                                       Route<?> route,
                                                       HttpRequestContext request,
                                                       JsonCodec jsonCodec) {
                var success = route.successSpec();
                var location = locationHeader(success, value);

                return value instanceof Unit
                       ? HttpResponseData.httpResponseData(success.status().or(204),
                                                           location,
                                                           NO_BODY)
                       : serializeSuccess(value,
                                          route.contentType(),
                                          success.status().or(200),
                                          location,
                                          request,
                                          jsonCodec);
            }

            private static Map<String, String> locationHeader(SuccessSpec success, Object value) {
                return success.location()
                              .map(location -> Map.of("Location",
                                                      location.apply(value)))
                              .or(Map.of());
            }

            private HttpResponseData serializeSuccess(Object value,
                                                      ContentType contentType,
                                                      int status,
                                                      Map<String, String> location,
                                                      HttpRequestContext request,
                                                      JsonCodec jsonCodec) {
                var headers = mergeHeaders(headersForContentType(contentType), location);

                return ResponseSerializer.serialize(value, contentType, jsonCodec)
                                         .onFailure(cause -> logSerializationFailure(cause, request))
                                         .fold(cause -> problemResponse(cause,
                                                                        HttpStatus.INTERNAL_SERVER_ERROR,
                                                                        "Serialization failed",
                                                                        request),
                                               body -> HttpResponseData.httpResponseData(status, headers, body));
            }

            /// #3723: the serializer's cause is the only record of why a success could not be written. The client
            /// body says "Serialization failed" and nothing more; the chain goes to the log with the requestId that
            /// correlates it.
            @Contract
            private void logSerializationFailure(Cause cause, HttpRequestContext request) {
                log.warn("[requestId={}] SliceRouter response serialization failed: {} {} (cause chain: {})",
                         request.requestId(),
                         request.method(),
                         request.path(),
                         HttpError.causeChain(cause));
            }

            private HttpResponseData errorToResponse(Cause cause, HttpRequestContext request) {
                var httpError = resolveHttpError(cause);

                logFailure(cause, httpError, request);
                var problemDetail = ProblemDetail.fromHttpError(httpError, request.path(), request.requestId());

                return HttpResponseData.httpResponseData(httpError.status().code(),
                                                         mergeHeaders(PROBLEM_HEADERS, httpError.responseHeaders()),
                                                         encodeProblem(problemDetail));
            }

            private static final String FAILURE_LOG_FORMAT = "[requestId={}] SliceRouter error: {} {} -> {} {} (cause chain: {})";

            /// #2881: the level keys on the resolved outer status -- 5xx (503 included) is a server-side fault and is
            /// logged at WARN with the cause chain; 4xx is the caller's fault and is logged at DEBUG. The requestId in
            /// the RFC 9457 body still correlates a 4xx response.
            private void logFailure(Cause cause, HttpError httpError, HttpRequestContext request) {
                var status = httpError.status().code();

                if (status >= 500) {
                    log.warn(FAILURE_LOG_FORMAT,
                             request.requestId(),
                             request.method(),
                             request.path(),
                             status,
                             cause.message(),
                             HttpError.causeChain(cause));
                } else {
                    log.debug(FAILURE_LOG_FORMAT,
                              request.requestId(),
                              request.method(),
                              request.path(),
                              status,
                              cause.message(),
                              HttpError.causeChain(cause));
                }
            }

            /// Resolve the HTTP error for a failure. A boundary parse failure — e.g. a value-object
            /// path/query segment the framework could not lift (#397) — is a typed [HttpError] that
            /// `matchPath`/`matchQuery` wrap in a `Causes.CompositeCause` via `Result.all`. Unwrap that
            /// (a direct [HttpError], or one carried as a composite member) so its typed status (400) is
            /// honored instead of collapsing to the slice mapper's 500 default. Any other cause falls
            /// through to the slice error mapper; a 500 it leaves unmapped is re-derived by the default
            /// mapper so a transient cause answers 503 (#1737) — the generated mapper's `default` is a
            /// hard-coded 500 that cannot see [Cause#isTransient].
            ///
            /// A cause declaring its own status ([HttpStatusAware]) wins anywhere in the cause chain. A [Cause.Validation]
            /// anywhere in the chain, left at 500 by the mapper, answers 422 ([#markedValidation]); nothing else is inferred.
            ///
            /// A composite is resolved member by member ([#mapComposite]): it keeps a status only when EVERY member agrees,
            /// so a parameter error next to a server fault answers 500, never the client error that would conceal it.
            private HttpError resolveHttpError(Cause cause) {
                return cause instanceof Causes.CompositeCause
                       ? mapWithTransientFallback(cause)
                       : Option.from(chain(cause).flatMap(this::boundaryError).findFirst()).or(() -> mapWithTransientFallback(cause));
            }

            /// The cause, its composite members, and every member's `source()` chain.
            private Stream<Cause> chain(Cause cause) {
                return cause.stream()
                            .flatMap(this::withSources);
            }

            private Stream<Cause> withSources(Cause member) {
                return Stream.concat(Stream.of(member),
                                     member.source().stream().flatMap(this::chain));
            }

            private Stream<HttpError> boundaryError(Cause cause) {
                return switch (cause) {
                    case HttpError error -> Stream.of(error);
                    case HttpStatusAware aware -> Stream.of(aware.httpStatus().with(cause));
                    case ParameterError _ -> Stream.of(HttpStatus.BAD_REQUEST.with(cause));
                    default -> Stream.empty();
                };
            }

            private HttpError mapWithTransientFallback(Cause cause) {
                var mapped = errorMapper.orElse(ErrorMapper.defaultMapper()).map(cause);

                return cause instanceof Causes.CompositeCause composite && mapped.status() == HttpStatus.INTERNAL_SERVER_ERROR
                       ? mapComposite(composite, mapped)
                       : markedValidation(cause, mapped);
            }

            /// A [Cause.Validation] anywhere in the cause chain answers 422, but only where the mapper left the cause at 500:
            /// a status the slice mapper chose explicitly (and a transient 503) still wins.
            private HttpError markedValidation(Cause cause, HttpError mapped) {
                return mapped.status() == HttpStatus.INTERNAL_SERVER_ERROR && chain(cause).anyMatch(Cause.Validation.class::isInstance)
                       ? HttpStatus.UNPROCESSABLE_ENTITY.with(cause)
                       : mapped;
            }

            /// A composite preserves a domain mapping only when every member has the same status.
            /// Mixed failures retain the outer 500 rather than concealing a server fault as a client error.
            private HttpError mapComposite(Causes.CompositeCause cause, HttpError fallback) {
                var statuses = cause.stream().map(this::resolveHttpError).map(HttpError::status).distinct().toList();

                return statuses.size() == 1
                       ? statuses.getFirst()
                                 .with(cause)
                       : fallback;
            }

            private HttpResponseData notFound(HttpRequestContext request) {
                return problemResponse(HttpStatus.NOT_FOUND,
                                       "No route found for " + request.method() + " " + request.path(),
                                       request);
            }

            private HttpResponseData methodNotAllowed(HttpRequestContext request) {
                return problemResponse(HttpStatus.METHOD_NOT_ALLOWED,
                                       "Invalid HTTP method: " + request.method(),
                                       request);
            }

            private HttpResponseData problemResponse(HttpStatus status, String detail, HttpRequestContext request) {
                var problemDetail = ProblemDetail.problemDetail(status, detail, request.path(), request.requestId());

                return HttpResponseData.httpResponseData(status.code(), PROBLEM_HEADERS, encodeProblem(problemDetail));
            }

            /// The answer for a failure with a cause behind it: the `type` is derived from that cause (`ProblemType` in http-types).
            private HttpResponseData problemResponse(Cause cause,
                                                     HttpStatus status,
                                                     String detail,
                                                     HttpRequestContext request) {
                var problemDetail = ProblemDetail.problemDetail(cause,
                                                                status,
                                                                detail,
                                                                request.path(),
                                                                request.requestId());

                return HttpResponseData.httpResponseData(status.code(), PROBLEM_HEADERS, encodeProblem(problemDetail));
            }

            // Generated, reflection-free; byte-identical to what Jackson wrote here before (pinned by
            // SliceRouterGeneratedCodecTest). Generated encoding cannot fail, so no plain-text fallback.
            private static byte[] encodeProblem(ProblemDetail problemDetail) {
                return ProblemDetailJson.CODEC.encode(problemDetail);
            }

            private static Option<HttpMethod> parseMethod(String method) {
                return HttpMethod.fromString(method);
            }

            private static Map<String, String> headersForContentType(ContentType contentType) {
                return Map.of("Content-Type", contentType.headerText());
            }
        }
        var composedRoutes = composed.routes().toList();
        var versionRegistry = composed.versionRegistry();
        var versionedRouters = mountMode.isHeaderMode() && versionRegistry.isVersioned()
                               ? perVersionRouters(composedRoutes)
                               : Map.<Integer, RequestRouter> of();

        return new sliceRouter(RequestRouter.with(routeSourceOf(composedRoutes)),
                               versionedRouters,
                               versionRegistry,
                               mountMode,
                               errorMapper,
                               jsonMapper,
                               jsonCodecs,
                               "",
                               VersioningMetricsSink.noop(),
                               composedRoutes);
    }

    /// Partition a slice's composed (bare-path, header-mode) routes by [Route#version()] into one
    /// [RequestRouter] per version (#198 §7). Each version's router owns only that version's routes,
    /// so version selection and path-shape (arity/spacer) selection are fully independent: the
    /// dispatcher first picks a version, then asks that version's router to match the path with the
    /// same deterministic logic used in path mode.
    private static Map<Integer, RequestRouter> perVersionRouters(List<Route<?>> routes) {
        return routes.stream()
                     .collect(Collectors.groupingBy(Route::version))
                     .entrySet()
                     .stream()
                     .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,
                                                           entry -> RequestRouter.with(routeSourceOf(entry.getValue()))));
    }

    /// Wrap an already-composed route list as a [RouteSource] for [RequestRouter#with], so a
    /// materialized partition can be fed to the router without re-running composition.
    private static RouteSource routeSourceOf(List<Route<?>> routes) {
        return routes::stream;
    }
}
