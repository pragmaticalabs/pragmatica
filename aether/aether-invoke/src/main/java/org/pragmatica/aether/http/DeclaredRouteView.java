// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.pragmatica.aether.http.handler.RouteIdentity;
import org.pragmatica.aether.slice.kvstore.AetherKey.DeclaredRouteKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeclaredRouteValue;
import org.pragmatica.aether.slice.kvstore.RouteState;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.http.routing.RouteShape;
import org.pragmatica.http.routing.RouteShapeSelector;
import org.pragmatica.lang.Unit;


/// A node's read-only view of the declared-route table (#3389): the committed [DeclaredRouteKey] rows, fed by the node's KV router
/// exactly as [HttpRouteRegistry] is fed the published ones. The view answers ONE question: which [RouteState]s do the declared routes
/// a request would reach hold. It decides nothing about the request; the caller owns the answer.
///
/// A row matches a request when the request path starts with the template's normalized prefix at a segment boundary, and the
/// template's shape ([RouteIdentity#ofTemplate]) admits the request path under [RouteShapeSelector], the rule the runtime matcher
/// selects a route with. A template naming no parameter is the one exception to the selector's prefix tolerance: that tolerance exists
/// for static-file routes that consume the remainder themselves, and a blueprint declares a literal route, so it matches its own path only.
///
/// The LEGACY deployment engine never writes the table, so under it the view stays empty and every query answers "no state".
public interface DeclaredRouteView {
    /// A committed put of a declared-route row: the row's state replaces any earlier state of the same key.
    Unit onPut(ValuePut<DeclaredRouteKey, DeclaredRouteValue> valuePut);
    /// A committed removal of a declared-route row: the key no longer matches any request.
    Unit onRemove(ValueRemove<DeclaredRouteKey, DeclaredRouteValue> valueRemove);
    /// The state of every declared route of `httpMethod` (case-insensitive) that a request for `path` reaches; empty when none does.
    List<RouteState> statesOf(String httpMethod, String path);

    static DeclaredRouteView declaredRouteView() {
        record Row(RouteIdentity identity, RouteState state) implements RouteShape {
            @Override
            public String path() {
                return identity.prefix();
            }

            @Override
            public int pathParamCount() {
                return identity.arity();
            }

            @Override
            public List<String> spacers() {
                return identity.spacers();
            }

            @Override
            public List<Integer> spacerSlots() {
                return identity.spacerSlots();
            }

            boolean reachedBy(String method, String requestPath) {
                return identity.method()
                               .equals(method) && reaches(requestPath);
            }

            private boolean reaches(String requestPath) {
                return requestPath.startsWith(identity.prefix()) && admits(requestPath);
            }

            private boolean admits(String requestPath) {
                return identity.arity() == 0
                       ? requestPath.equals(identity.prefix())
                       : RouteShapeSelector.select(List.of(this),
                                                   requestPath)
                                           .isPresent();
            }
        }
        record view(Map<DeclaredRouteKey, Row> rows) implements DeclaredRouteView {
            @Override
            public Unit onPut(ValuePut<DeclaredRouteKey, DeclaredRouteValue> valuePut) {
                var key = valuePut.cause().key();
                var value = valuePut.cause().value();

                rows.put(key,
                         new Row(RouteIdentity.ofTemplate(key.httpMethod(), key.pathTemplate()),
                                 value.state()));

                return Unit.unit();
            }

            @Override
            public Unit onRemove(ValueRemove<DeclaredRouteKey, DeclaredRouteValue> valueRemove) {
                rows.remove(valueRemove.cause().key());

                return Unit.unit();
            }

            @Override
            public List<RouteState> statesOf(String httpMethod, String path) {
                var method = httpMethod.toUpperCase(Locale.ROOT);
                var requestPath = RouteIdentity.normalizePrefix(path);

                return rows.values()
                           .stream()
                           .filter(row -> row.reachedBy(method, requestPath))
                           .map(Row::state)
                           .toList();
            }
        }

        return new view(new ConcurrentHashMap<>());
    }
}
