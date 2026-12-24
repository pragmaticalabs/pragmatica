// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.pragmatica.aether.api.ManagementApiResponses.DhtReplicationEntry;
import org.pragmatica.aether.api.ManagementApiResponses.DhtReplicationMapResponse;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.dht.DHTNode;
import org.pragmatica.http.routing.QueryParameter;
import org.pragmatica.http.routing.Route;
import org.pragmatica.http.routing.RouteSource;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;


/// Management route for the DHT subsystem:
///   - `GET /api/dht/replication-map` — operator-facing inspection of the active
///     replication topology (which keys live on which nodes under the current
///     replication factor). Supports `?limit=N` and `?prefix=...` query params.
///
/// See `aether/docs/internal/production-readiness-followup-2026-05-21.md` P-NEW-B / P-NEW-F.
public final class DhtRoutes implements RouteSource {
    private static final int DEFAULT_LIMIT = 100;
    private static final int MAX_LIMIT = 10_000;

    private final Supplier<ManageableNode> nodeSupplier;

    private DhtRoutes(Supplier<ManageableNode> nodeSupplier) {
        this.nodeSupplier = nodeSupplier;
    }

    public static DhtRoutes dhtRoutes(Supplier<ManageableNode> nodeSupplier) {
        return new DhtRoutes(nodeSupplier);
    }

    /// Package-private accessor for unit tests that exercise the replication-map handler
    /// without the HTTP layer.
    Promise<DhtReplicationMapResponse> handleReplicationMapForTest(Option<String> limit, Option<String> prefix) {
        return handleReplicationMap(limit, prefix);
    }

    @Override
    public Stream<Route<?>> routes() {
        return Stream.of(ManagementRoutes.<DhtReplicationMapResponse> route(ManagementRoute.DHT_REPLICATION_MAP)
                                         .withQuery(QueryParameter.aString("limit"),
                                                    QueryParameter.aString("prefix"))
                                         .to(this::handleReplicationMap)
                                         .asJson());
    }

    // --- GET /api/dht/replication-map ---
    private Promise<DhtReplicationMapResponse> handleReplicationMap(Option<String> rawLimit, Option<String> rawPrefix) {
        return resolveDhtNode().flatMap(node -> buildReplicationMap(node, rawLimit, rawPrefix));
    }

    private Promise<DhtReplicationMapResponse> buildReplicationMap(DHTNode node,
                                                                   Option<String> rawLimit,
                                                                   Option<String> rawPrefix) {
        var limit = clampLimit(rawLimit);
        var prefix = rawPrefix.or("");

        return node.storage()
                   .keys()
                   .map(keys -> assembleResponse(node, keys, limit, prefix));
    }

    private static int clampLimit(Option<String> raw) {
        return raw.flatMap(DhtRoutes::parsePositiveIntAsOption)
                  .map(v -> Math.min(v, MAX_LIMIT))
                  .or(DEFAULT_LIMIT);
    }

    private static Option<Integer> parsePositiveIntAsOption(String raw) {
        return org.pragmatica.lang.parse.Number.parseInt(raw)
                                               .option()
                                               .filter(v -> v > 0);
    }

    private static DhtReplicationMapResponse assembleResponse(DHTNode node,
                                                              List<byte[]> keys,
                                                              int limit,
                                                              String prefix) {
        var replicationFactor = node.config().effectiveReplicationFactor(node.ring().nodeCount());
        var prefixBytes = prefix.getBytes(StandardCharsets.UTF_8);
        var matched = keys.stream().filter(key -> matchesPrefix(key, prefixBytes)).toList();
        var entries = matched.stream()
                             .limit(limit)
                             .map(key -> toReplicationEntry(node, key, replicationFactor))
                             .toList();

        return new DhtReplicationMapResponse(replicationFactor, matched.size(), entries.size(), entries);
    }

    private static boolean matchesPrefix(byte[] key, byte[] prefix) {
        if (prefix.length == 0) {
            return true;
        }

        if (key.length < prefix.length) {
            return false;
        }

        for (int i = 0; i < prefix.length; i++) {
            if (key[i] != prefix[i]) {
                return false;
            }
        }

        return true;
    }

    private static DhtReplicationEntry toReplicationEntry(DHTNode node, byte[] key, int replicationFactor) {
        var nodeIds = node.ring()
                          .nodesFor(key, replicationFactor)
                          .stream()
                          .map(org.pragmatica.consensus.NodeId::id)
                          .toList();

        return new DhtReplicationEntry(new String(key, StandardCharsets.UTF_8), nodeIds);
    }

    // --- shared helpers ---
    private Promise<DHTNode> resolveDhtNode() {
        return nodeSupplier.get()
                           .dhtNode()
                           .async(DhtError.DHT_UNAVAILABLE);
    }

    private enum DhtError implements Cause {
        DHT_UNAVAILABLE("DHT subsystem not available on this node");
        private final String message;
        DhtError(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
    }
}
