// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import org.pragmatica.aether.http.HttpRoutePublisher.LocalResolution;
import org.pragmatica.aether.http.HttpRoutePublisher.LocalRouteInfo;
import org.pragmatica.aether.http.HttpRouteRegistry.RouteInfo;
import org.pragmatica.lang.Option;


/// #3941: the ONE answer to "which route serves `(method, path)`", for ingress, forwarding and authorization alike. The
/// longest prefix served anywhere in the cluster wins, then the shape rule ([RouteShapeSelector]) picks among the siblings
/// under it. Whether this node hosts the route decides only HOW it is served, never WHICH route it is, so a node hosting
/// `/api/` hands a request for `/api/admin/` to the node that serves it (#1674).
///
/// It reads the live registry and the live publisher, not the route-table snapshot: the snapshot is empty while a node is
/// quiesced or starting, and picking from it would let a broader local route take the request. A local route the registry
/// does not know yet (its publication is held or in flight) is still picked, unless a published route has a longer prefix, or
/// the same prefix and a sibling this node does not serve whose shape admits the path.
public record HttpRouteIndex(HttpRouteRegistry registry, Option<HttpRoutePublisher> publisher) {
    /// What serves a request. A caller that authorizes, bounds or dispatches it reads all of that from one pick.
    public sealed interface RoutePick {
        /// This node serves it. `published` is the same route as the cluster knows it, empty while it is not published.
        record Local(LocalResolution resolution, Option<RouteInfo> published) implements RoutePick {
            static RoutePick local(LocalResolution resolution, Option<RouteInfo> published) {
                return new Local(resolution, published);
            }
        }

        /// Another node serves it. When no sibling's shape matches the path, `route` is the whole base, whose policy is the
        /// strictest across its siblings.
        record Remote(RouteInfo route) implements RoutePick {
            static RoutePick remote(RouteInfo route) {
                return new Remote(route);
            }
        }

        enum Unrouted implements RoutePick {
            UNROUTED
        }
    }

    public static HttpRouteIndex httpRouteIndex(HttpRouteRegistry registry, Option<HttpRoutePublisher> publisher) {
        return new HttpRouteIndex(registry, publisher);
    }

    public RoutePick pick(String method, String path) {
        var published = registry.findRoute(method, path);

        return publisher.flatMap(pub -> pub.resolveLocal(method, path))
                        .map(local -> pickNearest(local, published, path))
                        .or(() -> pickPublished(published, path));
    }

    private static RoutePick pickPublished(Option<RouteInfo> published, String path) {
        return published.map(route -> RoutePick.Remote.remote(route.servingShape(path)))
                        .or(RoutePick.Unrouted.UNROUTED);
    }

    private RoutePick pickNearest(LocalResolution local, Option<RouteInfo> published, String path) {
        return published.filter(route -> isServedElsewhere(local.route(),
                                                           route,
                                                           path))
                        .map(route -> RoutePick.Remote.remote(route.servingShape(path)))
                        .or(() -> RoutePick.Local.local(local,
                                                        publishedAs(local.route(),
                                                                    published,
                                                                    path)));
    }

    /// Both prefixes admit the same path, so the longer one is the more specific and equal lengths are the same base.
    private boolean isServedElsewhere(LocalRouteInfo local, RouteInfo published, String path) {
        return isSameBase(local, published)
               ? isSiblingServedElsewhere(published, path)
               : published.pathPrefix()
                          .length() > local.pathPrefix()
                                           .length();
    }

    /// The base is shared: the sibling the shape rule picks across the cluster is remote when this node does not serve it.
    /// A publisher that cannot name its shapes serves the whole base (#1678, C1).
    private boolean isSiblingServedElsewhere(RouteInfo published, String path) {
        return publisher.flatMap(pub -> pub.localShapeKeys(published.httpMethod(),
                                                           published.pathPrefix()))
                        .flatMap(localKeys -> published.matchingShape(path)
                                                       .filter(sibling -> !localKeys.contains(sibling.shapeKey())))
                        .isPresent();
    }

    private static Option<RouteInfo> publishedAs(LocalRouteInfo local, Option<RouteInfo> published, String path) {
        return published.filter(route -> isSameBase(local, route))
                        .flatMap(route -> route.matchingShape(path));
    }

    private static boolean isSameBase(LocalRouteInfo local, RouteInfo published) {
        return local.pathPrefix()
                    .length() == published.pathPrefix()
                                          .length();
    }
}
