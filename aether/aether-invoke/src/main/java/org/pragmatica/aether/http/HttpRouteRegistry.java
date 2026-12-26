// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import java.util.HashMap;
import java.util.Comparator;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.aether.http.handler.security.SecurityPolicy;
import org.pragmatica.http.routing.RouteShape;
import org.pragmatica.http.routing.RouteShapeSelector;
import org.pragmatica.http.routing.UploadSpec;
import org.pragmatica.aether.slice.kvstore.AetherKey.HttpNodeRouteKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.HttpNodeRouteValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Verify;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


public interface HttpRouteRegistry {
    /// The route with the longest prefix that admits `path`, with every sibling under it.
    Option<RouteInfo> findRoute(String httpMethod, String path);

    /// #3941: the route published under exactly `pathPrefix`. Unlike [#findRoute] it never answers with a broader one, so
    /// whoever already picked a route and asks who serves it NOW is not handed another route's nodes.
    default Option<RouteInfo> routeAt(String httpMethod, String pathPrefix) {
        return findRoute(httpMethod, pathPrefix).filter(route -> route.pathPrefix()
                                                                      .equals(pathPrefix));
    }

    List<RouteInfo> allRoutes();

    /// Applies a committed route publication. There is deliberately no generation or staleness check here: the
    /// value's `observedCoreEpoch` is carried on the wire but never read. Stale routes are handled by four mechanisms:
    /// Rabia's total order per `NodeRoutesKey(node, artifact)` with the #1314 replace-contribution in this class
    /// (a later put replaces the earlier one), the publisher's unpublish `Remove` (`HttpRoutePublisher`), departure
    /// cleanup (`fsm2/DepartureFlow`), and the `StaleEntryCleaner` sweep.
    @SuppressWarnings("JBCT-RET-01")
    void onNodeRoutesPut(ValuePut<NodeRoutesKey, NodeRoutesValue> valuePut);

    @SuppressWarnings("JBCT-RET-01")
    void onNodeRoutesRemove(ValueRemove<NodeRoutesKey, NodeRoutesValue> valueRemove);

    @SuppressWarnings("JBCT-RET-01")
    void evictNode(NodeId nodeId);

    /// One node's policies for a route: `enforced` is what that node published as enforced, `declared` the
    /// slice-declared policy it was derived from (#1659).
    ///
    /// `uploadSpec` is the route's declared ingest limits as that node published them, so an ingress that does not host the
    /// route can bound a request body before reading it.
    record NodeRouteSecurity(String enforced, String declared, UploadSpec uploadSpec) {
        /// A node that publishes no ingest limits.
        public NodeRouteSecurity(String enforced, String declared) {
            this(enforced, declared, UploadSpec.NONE);
        }

        public static NodeRouteSecurity nodeRouteSecurity(String enforced, String declared) {
            return new NodeRouteSecurity(enforced, declared);
        }

        public static NodeRouteSecurity nodeRouteSecurity(String enforced, String declared, UploadSpec uploadSpec) {
            return new NodeRouteSecurity(enforced, declared, uploadSpec);
        }

        NodeRouteSecurity withUploadSpec(UploadSpec spec) {
            return nodeRouteSecurity(enforced, declared, spec);
        }

        /// The stronger of two entries for one sibling, field by field, in the route's total order.
        static NodeRouteSecurity strongerOf(NodeRouteSecurity left, NodeRouteSecurity right) {
            return nodeRouteSecurity(RouteInfo.strongest(List.of(left.enforced(), right.enforced())),
                                     RouteInfo.strongest(List.of(left.declared(), right.declared())),
                                     left.uploadSpec().stricter(right.uploadSpec()));
        }
    }

    /// Who published a route entry: a node, for one artifact it serves (#1659, v1670 F3). One node can serve the
    /// same route from two artifacts (two versions during a rollout); keyed by node alone, the later put overwrote
    /// the other and removing either artifact's key dropped the node from every route it still served.
    ///
    /// #1678: and for one route SHAPE (`pathArity`, `spacers`, `spacerSlots`) under the base path -- sibling routes of one
    /// slice share the base, so an entry is keyed by the sibling it describes, not only by who published it. #4771: the
    /// slots are part of the shape, so `/users/{id}/edit` and `/users/edit/{id}` are two entries with their own policy.
    record RouteSource(NodeId nodeId, String artifact, int pathArity, List<String> spacers, List<Integer> spacerSlots) {
        public RouteSource {
            spacers = List.copyOf(spacers);
            spacerSlots = List.copyOf(spacerSlots);
        }

        public static RouteSource routeSource(NodeId nodeId, String artifact) {
            return new RouteSource(nodeId, artifact, 0, List.of(), List.of());
        }

        public static RouteSource routeSource(NodeId nodeId,
                                              String artifact,
                                              int pathArity,
                                              List<String> spacers,
                                              List<Integer> spacerSlots) {
            return new RouteSource(nodeId, artifact, pathArity, spacers, spacerSlots);
        }

        boolean publishedBy(NodeId node, String artifactCoord) {
            return nodeId.equals(node) && artifact.equals(artifactCoord);
        }

        ShapeView shape(String pathPrefix) {
            return new ShapeView(pathPrefix, pathArity, spacers, spacerSlots);
        }
    }

    /// One sibling's shape under a base path, as [RouteShapeSelector] reads it.
    record ShapeView(String path, int pathParamCount, List<String> spacers, List<Integer> spacerSlots) implements RouteShape {}

    /// A route and the policies EACH source serving it published (#1659). Before, the route kept whichever policy
    /// was registered FIRST for as long as any node stayed registered, so an override republished afterwards never
    /// reached it, and a node that did not host the route authorized requests against the stale policy -- fail
    /// OPEN. Now a source's re-put replaces its own entry, its key's removal drops that entry, a node's departure
    /// drops all of its entries, and the route reports the STRONGEST policy across them: while they disagree (a
    /// republish still in flight or failed) the route is as strict as its strictest source, and it relaxes once
    /// every source has republished.
    record RouteInfo(String httpMethod, String pathPrefix, Map<RouteSource, NodeRouteSecurity> securityBySource) {
        public RouteInfo {
            securityBySource = Map.copyOf(securityBySource);
        }

        public static RouteInfo routeInfo(String httpMethod, String pathPrefix, Set<NodeId> nodes, String security) {
            return new RouteInfo(httpMethod, pathPrefix, uniform(nodes, security));
        }

        public static RouteInfo routeInfo(String httpMethod, String pathPrefix, Set<NodeId> nodes) {
            return routeInfo(httpMethod, pathPrefix, nodes, "PUBLIC");
        }

        public Set<NodeId> nodes() {
            return securityBySource.keySet()
                                   .stream()
                                   .map(RouteSource::nodeId)
                                   .collect(Collectors.toUnmodifiableSet());
        }

        /// The strongest policy any serving source enforces.
        public String security() {
            return strongest(securityBySource.values().stream().map(NodeRouteSecurity::enforced).toList());
        }

        /// The strongest slice-declared policy among the serving sources (they agree unless versions differ).
        public String declaredSecurity() {
            return strongest(securityBySource.values().stream().map(NodeRouteSecurity::declared).toList());
        }

        /// The strictest ingest limits any serving source declared: the smaller declared limit wins, so a request is
        /// never admitted past what a serving node declared.
        public UploadSpec uploadSpec() {
            return securityBySource.values()
                                   .stream()
                                   .map(NodeRouteSecurity::uploadSpec)
                                   .reduce(UploadSpec.NONE, UploadSpec::stricter);
        }

        RouteInfo withSource(RouteSource source, NodeRouteSecurity security) {
            var updated = new HashMap<>(securityBySource);

            updated.put(source, security);

            return new RouteInfo(httpMethod, pathPrefix, updated);
        }

        /// Every entry that node published for that artifact, whatever sibling shape it describes.
        RouteInfo withoutSource(RouteSource source) {
            var updated = new HashMap<>(securityBySource);

            updated.keySet().removeIf(entry -> entry.publishedBy(source.nodeId(), source.artifact()));

            return new RouteInfo(httpMethod, pathPrefix, updated);
        }

        /// #1678: this route narrowed to the sibling that serves `path` -- picked by [RouteShapeSelector], the rule
        /// the hosting slice's router dispatches by, over this base's shapes in a fixed order. Its policy and its
        /// nodes are then that sibling's alone; its ingest limits are the strictest of every sibling a host could serve
        /// `path` with (#4771). When no shape matches (the host would answer 404) the whole base is
        /// returned, whose policy is the strongest across every sibling: an ambiguity fails closed.
        public RouteInfo servingShape(String path) {
            return matchingShape(path).or(this);
        }

        /// #1678 (C1): this route narrowed to the sibling that serves `path`, or empty when no sibling's shape matches
        /// it -- for routing decisions that must not fall back to the whole base.
        public Option<RouteInfo> matchingShape(String path) {
            var shapes = orderedShapes();

            return RouteShapeSelector.select(shapes, path).map(pick -> narrowedTo(pick).boundedBy(strictestSpecAt(shapes,
                                                                                                                  pick,
                                                                                                                  path)));
        }

        /// #4771: the host applies no ingest limit to a forwarded request and its router, listing the siblings in its own
        /// order, may serve `path` with another one than `pick`. So the limit is the strictest over every sibling the
        /// selector takes over `pick` when listed first. A sibling that only admits `path` by prefix is never taken over
        /// `pick`, and does not bound it.
        private UploadSpec strictestSpecAt(List<ShapeView> shapes, ShapeView pick, String path) {
            return shapes.stream()
                         .filter(shape -> RouteShapeSelector.select(List.of(shape, pick),
                                                                    path)
                                                            .equals(Option.some(shape)))
                         .map(shape -> narrowedTo(shape).uploadSpec())
                         .reduce(UploadSpec.NONE, UploadSpec::stricter);
        }

        private RouteInfo boundedBy(UploadSpec spec) {
            return new RouteInfo(httpMethod,
                                 pathPrefix,
                                 securityBySource.entrySet()
                                                 .stream()
                                                 .collect(Collectors.toMap(Map.Entry::getKey,
                                                                           entry -> entry.getValue()
                                                                                         .withUploadSpec(spec))));
        }

        /// The sibling shapes in an order every node agrees on: the source map iterates in an order seeded per JVM, and
        /// the selector takes the first shape when two admit one path (`/users/edit/edit` for siblings differing by slot).
        private List<ShapeView> orderedShapes() {
            return securityBySource.keySet()
                                   .stream()
                                   .map(source -> source.shape(pathPrefix))
                                   .distinct()
                                   .sorted(Comparator.comparingInt(ShapeView::pathParamCount).thenComparing(RouteInfo::keyOf))
                                   .toList();
        }

        /// #1678 (C1): this route without the sibling shapes named by `shapeKeys` (see [#shapeKey]); empty when no
        /// entry is left. A node excludes from its REMOTE view only the siblings it serves itself, so a sibling that
        /// lives only elsewhere stays reachable by forwarding.
        public Option<RouteInfo> withoutShapeKeys(Set<String> shapeKeys) {
            var remaining = securityBySource.entrySet()
                                            .stream()
                                            .filter(entry -> !shapeKeys.contains(keyOf(entry.getKey().shape(pathPrefix))))
                                            .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));

            return remaining.isEmpty()
                   ? Option.none()
                   : Option.some(new RouteInfo(httpMethod, pathPrefix, remaining));
        }

        /// Separates a route identity's base from its sibling shape (`GET:/orders/#2:admin`) -- a character a
        /// normalized path prefix cannot contain.
        public static final String SHAPE_MARK = "#";

        /// The sibling shape this route is narrowed to, as `#<arity>:<spacer/spacer>@<slot/slot>`; empty when it spans
        /// several. Local to this node: it is never sent or stored.
        public String shapeKey() {
            var shapes = securityBySource.keySet().stream().map(source -> source.shape(pathPrefix)).distinct().toList();

            return shapes.size() == 1
                   ? keyOf(shapes.getFirst())
                   : "";
        }

        /// This route narrowed to the sibling named by `shapeKey` (see [#shapeKey]); the whole route when it is empty.
        public RouteInfo withShapeKey(String shapeKey) {
            return shapeKey.isEmpty()
                   ? this
                   : new RouteInfo(httpMethod,
                                   pathPrefix,
                                   securityBySource.entrySet()
                                                   .stream()
                                                   .filter(entry -> keyOf(entry.getKey().shape(pathPrefix)).equals(shapeKey))
                                                   .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)));
        }

        private static String keyOf(ShapeView shape) {
            return shapeKeyOf(shape.pathParamCount(), shape.spacers(), shape.spacerSlots());
        }

        /// The key of a sibling shape, `#<arity>:<spacer/spacer>@<slot/slot>` -- one format for the registry and the
        /// publisher.
        public static String shapeKeyOf(int pathArity, List<String> spacers, List<Integer> spacerSlots) {
            return SHAPE_MARK + pathArity
                 + ":" + String.join("/", spacers)
                 + "@" + spacerSlots.stream()
                                    .map(String::valueOf)
                                    .collect(Collectors.joining("/"));
        }

        private RouteInfo narrowedTo(ShapeView shape) {
            return new RouteInfo(httpMethod,
                                 pathPrefix,
                                 securityBySource.entrySet()
                                                 .stream()
                                                 .filter(entry -> entry.getKey()
                                                                       .shape(pathPrefix)
                                                                       .equals(shape))
                                                 .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)));
        }

        RouteInfo withoutNode(NodeId nodeId) {
            var updated = new HashMap<>(securityBySource);

            updated.keySet().removeIf(source -> source.nodeId()
                                                      .equals(nodeId));

            return new RouteInfo(httpMethod, pathPrefix, updated);
        }

        private static Map<RouteSource, NodeRouteSecurity> uniform(Set<NodeId> nodes, String security) {
            return nodes.stream()
                        .collect(Collectors.toMap(node -> RouteSource.routeSource(node, ""),
                                                  _ -> NodeRouteSecurity.nodeRouteSecurity(security, security)));
        }

        /// Strongest by [SecurityPolicy#strength], with one adjustment: `UNSPECIFIED` (strength -1, "inherit the
        /// global mode") ranks just ABOVE `PUBLIC` and `OPTIONAL`, never below them -- the ingress resolves it to the
        /// configured default (at least public, in effect at least optional) BEFORE it enforces, so an explicit
        /// `PUBLIC` or `OPTIONAL` must not outrank a node that inherits a stricter global policy (#2946). An empty set is
        /// `UNSPECIFIED`.
        ///
        /// A TOTAL order (v1670 F4): equal strengths (`API_KEY` and `BEARER_TOKEN`, `ROLE:a` and `ROLE:b`) are broken
        /// by the policy's canonical string. The values arrive in `Map.copyOf` iteration order, which is seeded per
        /// JVM, so without the tie-break two ingresses could resolve one route to different policies.
        private static String strongest(List<String> policies) {
            return Option.from(policies.stream()
                                       .max(Comparator.comparingInt(RouteInfo::rank).thenComparing(Comparator.naturalOrder()))).or("UNSPECIFIED");
        }

        private static int rank(String policy) {
            return switch (SecurityPolicy.fromString(policy)) {
                case SecurityPolicy.Public _ -> 0;
                case SecurityPolicy.OptionalAuth _ -> 1;
                case SecurityPolicy.Unspecified _ -> 2;
                case SecurityPolicy other -> other.strength() + 3;
            };
        }

        public String routeIdentity() {
            return httpMethod + ":" + pathPrefix;
        }
    }

    static HttpRouteRegistry httpRouteRegistry() {
        record httpRouteRegistry(Map<String, AtomicReference<TreeMap<String, RouteInfo>>> routesByMethod) implements HttpRouteRegistry {
            private static final Logger log = LoggerFactory.getLogger(httpRouteRegistry.class);

            @Override
            @SuppressWarnings("JBCT-RET-01")
            public void onNodeRoutesPut(ValuePut<NodeRoutesKey, NodeRoutesValue> valuePut) {
                var key = valuePut.cause().key();
                var value = valuePut.cause().value();
                var nodeId = key.nodeId();
                // #1678 (CodeRabbit C2): one publication can carry the same sibling shape more than once -- header-mode
                // versions of one route. They are merged to the STRONGEST before registering, as the hosting node takes
                // the strictest of them; entry by entry, the one listed last would silently win.
                var merged = new LinkedHashMap<PublishedEntry, NodeRouteSecurity>();

                for (var route : value.routes()) {
                    if (!route.isRoutable()) {
                        continue;
                    }

                    var source = RouteSource.routeSource(nodeId,
                                                         key.artifact().asString(),
                                                         route.pathArity(),
                                                         route.spacers(),
                                                         route.spacerSlots());

                    merged.merge(new PublishedEntry(route.httpMethod(), route.pathPrefix(), source),
                                 NodeRouteSecurity.nodeRouteSecurity(route.security(),
                                                                     route.declaredSecurity(),
                                                                     UploadSpec.uploadSpec(route.upload(),
                                                                                           route.maxBodyBytes(),
                                                                                           route.maxDurationMillis(),
                                                                                           route.maxFiles(),
                                                                                           route.maxFileBytes(),
                                                                                           route.maxFields(),
                                                                                           route.maxFieldBytes())),
                                 NodeRouteSecurity::strongerOf);
                }

                replaceContribution(RouteSource.routeSource(nodeId,
                                                            key.artifact().asString()),
                                    merged);
            }

            private record PublishedEntry(String method, String prefix, RouteSource source) {}

            /// #1314: a publication REPLACES what its (node, artifact) published before, so an entry the new value
            /// omits is subtracted. Each method's map is swapped in one step, so a lookup never sees the contribution
            /// half-replaced; methods the publication no longer names are visited too, to subtract them.
            private void replaceContribution(RouteSource publisher, Map<PublishedEntry, NodeRouteSecurity> entries) {
                var byMethod = entries.entrySet()
                                      .stream()
                                      .collect(Collectors.groupingBy(entry -> entry.getKey()
                                                                                   .method(),
                                                                     Collectors.toMap(Map.Entry::getKey,
                                                                                      Map.Entry::getValue)));

                byMethod.keySet()
                        .forEach(method -> routesByMethod.computeIfAbsent(method,
                                                                          _ -> new AtomicReference<>(new TreeMap<>())));
                routesByMethod.forEach((method, ref) -> ref.updateAndGet(current -> replaceInMethod(current,
                                                                                                    publisher,
                                                                                                    byMethod.getOrDefault(method,
                                                                                                                          Map.of()))));
                entries.keySet()
                       .forEach(entry -> log.debug("HttpRouteRegistry: Registered compound route {} {} node={}",
                                                   entry.method(),
                                                   entry.prefix(),
                                                   publisher.nodeId()));
            }

            private TreeMap<String, RouteInfo> replaceInMethod(TreeMap<String, RouteInfo> current,
                                                               RouteSource publisher,
                                                               Map<PublishedEntry, NodeRouteSecurity> entries) {
                var updated = removeSourceFromAllRoutes(current, publisher);

                entries.forEach((entry, security) -> addSourceToRoute(updated,
                                                                      entry.method(),
                                                                      entry.prefix(),
                                                                      entry.source(),
                                                                      security));

                return updated;
            }

            @Override
            @SuppressWarnings("JBCT-RET-01")
            public void onNodeRoutesRemove(ValueRemove<NodeRoutesKey, NodeRoutesValue> valueRemove) {
                var key = valueRemove.cause().key();
                var source = RouteSource.routeSource(key.nodeId(),
                                                     key.artifact().asString());

                routesByMethod.values()
                              .forEach(ref -> ref.updateAndGet(current -> removeSourceFromAllRoutes(current, source)));
            }

            /// #1659 (v1670 F3): only THIS artifact's entries go; the node keeps serving routes from its others.
            private TreeMap<String, RouteInfo> removeSourceFromAllRoutes(TreeMap<String, RouteInfo> current,
                                                                         RouteSource source) {
                var updated = new TreeMap<String, RouteInfo>();

                for (var entry : current.entrySet()) {
                    var remaining = entry.getValue().withoutSource(source);

                    if (!remaining.nodes().isEmpty()) {
                        updated.put(entry.getKey(), remaining);
                    }
                }

                return updated;
            }

            /// #1659: the source's own entry is REPLACED, so a republish carrying a changed policy reaches the route.
            /// Mutates `updated`, a copy private to the caller's update.
            private static void addSourceToRoute(TreeMap<String, RouteInfo> updated,
                                                 String method,
                                                 String prefix,
                                                 RouteSource source,
                                                 NodeRouteSecurity security) {
                var existing = Option.option(updated.get(prefix)).or(() -> new RouteInfo(method, prefix, Map.of()));

                updated.put(prefix, existing.withSource(source, security));
            }

            @Override
            public Option<RouteInfo> findRoute(String httpMethod, String path) {
                return Option.option(routesByMethod.get(httpMethod.toUpperCase(Locale.ROOT)))
                             .map(AtomicReference::get)
                             .filter(routes -> !routes.isEmpty())
                             .flatMap(routes -> findMatchingRoute(routes, path));
            }

            private Option<RouteInfo> findMatchingRoute(TreeMap<String, RouteInfo> routes, String path) {
                var normalizedPath = normalizePath(path);

                // #3941: descending from the path, the first prefix that admits it is the longest. The nearest key alone is
                // not enough: `/a/b/` sorts between `/a/` and `/a/c/`, and does not admit `/a/c/`.
                return Option.from(routes.headMap(normalizedPath, true)
                                         .descendingMap()
                                         .entrySet()
                                         .stream()
                                         .filter(entry -> isSameOrStartOfPath(normalizedPath,
                                                                              entry.getKey()))
                                         .map(Map.Entry::getValue)
                                         .findFirst());
            }

            @Override
            public List<RouteInfo> allRoutes() {
                return routesByMethod.values()
                                     .stream()
                                     .map(AtomicReference::get)
                                     .flatMap(map -> map.values()
                                                        .stream())
                                     .toList();
            }

            @Override
            @SuppressWarnings("JBCT-RET-01")
            public void evictNode(NodeId nodeId) {
                var totalAffected = new int[]{0};

                routesByMethod.values().forEach(ref -> totalAffected[0] += evictNodeFromMethodRoutes(ref, nodeId));
                log.info("Evicted node {} from route cache, {} routes affected", nodeId, totalAffected[0]);
            }

            private int evictNodeFromMethodRoutes(AtomicReference<TreeMap<String, RouteInfo>> ref, NodeId nodeId) {
                var affected = new int[]{0};

                ref.updateAndGet(current -> buildEvictedMap(current, nodeId, affected));

                return affected[0];
            }

            /// #1659: a departed node's entries are dropped with it, so its last published policy cannot pin a route
            /// it no longer serves (a stricter one would otherwise hold the route strict forever).
            private TreeMap<String, RouteInfo> buildEvictedMap(TreeMap<String, RouteInfo> current,
                                                               NodeId nodeId,
                                                               int[] affected) {
                var updated = new TreeMap<String, RouteInfo>();

                for (var entry : current.entrySet()) {
                    var route = entry.getValue();

                    if (!route.nodes().contains(nodeId)) {
                        updated.put(entry.getKey(), route);
                        continue;
                    }

                    affected[0]++;
                    var remaining = route.withoutNode(nodeId);

                    if (!remaining.nodes().isEmpty()) {
                        updated.put(entry.getKey(), remaining);
                    }
                }

                return updated;
            }

            private String normalizePath(String path) {
                if (!Verify.Is.present(path)) {
                    return "/";
                }

                var normalized = path.strip();

                if (!normalized.startsWith("/")) {
                    normalized = "/" + normalized;
                }

                if (!normalized.endsWith("/")) {
                    normalized = normalized + "/";
                }

                return normalized;
            }

            private boolean isSameOrStartOfPath(String inputPath, String routePath) {
                return (inputPath.length() == routePath.length() && inputPath.equals(routePath)) || (inputPath.length() > routePath.length()
                                                                                                     && inputPath.startsWith(routePath)
                                                                                                     && inputPath.charAt(routePath.length() - 1) == '/');
            }
        }

        return new httpRouteRegistry(new ConcurrentHashMap<>());
    }
}
