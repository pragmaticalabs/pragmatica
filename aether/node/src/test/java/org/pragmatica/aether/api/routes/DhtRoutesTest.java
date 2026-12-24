// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.api.ManagementApiResponses.DhtReplicationMapResponse;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.ConsistentHashRing;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.dht.DHTNode;
import org.pragmatica.dht.storage.MemoryStorageEngine;
import org.pragmatica.lang.Option;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/// Covers the DHT replication-map endpoint introduced by P-NEW-F (replication-map inspect).
/// The P-NEW-B dev-mode inject route was deleted (DHT redesign Wave 1 D8).
/// See `aether/docs/internal/production-readiness-followup-2026-05-21.md`.
class DhtRoutesTest {

    private static final NodeId LOCAL_NODE = new NodeId("node-1");
    private static final NodeId PEER_2 = new NodeId("node-2");
    private static final NodeId PEER_3 = new NodeId("node-3");

    private DHTNode dhtNode;

    @BeforeEach
    void setUp() {
        var ring = ConsistentHashRing.<NodeId>consistentHashRing();
        ring.addNode(LOCAL_NODE);
        ring.addNode(PEER_2);
        ring.addNode(PEER_3);
        var storage = MemoryStorageEngine.memoryStorageEngine();
        dhtNode = DHTNode.dhtNode(LOCAL_NODE, storage, ring, DHTConfig.DEFAULT);
    }

    private DhtRoutes newRoutes() {
        return DhtRoutes.dhtRoutes(this::nodeProxy);
    }

    private void seed(String key, String value) {
        dhtNode.putLocal(key.getBytes(StandardCharsets.UTF_8), value.getBytes(StandardCharsets.UTF_8))
               .onFailure(cause -> fail("Seeding must succeed: " + cause.message()))
               .await();
    }

    private ManageableNode nodeProxy() {
        return (ManageableNode) Proxy.newProxyInstance(
            ManageableNode.class.getClassLoader(),
            new Class[]{ManageableNode.class},
            (_, method, _1) -> switch (method.getName()) {
                case "self" -> LOCAL_NODE;
                case "dhtNode" -> Option.some(dhtNode);
                case "dhtClient" -> Option.none();
                default -> throw new UnsupportedOperationException("Not implemented in test proxy: " + method.getName());
            }
        );
    }

    @Nested
    class ReplicationMap {

        @Test
        void replicationMap_emptyStorage_emptyEntries() {
            var routes = newRoutes();

            var response = routes.handleReplicationMapForTest(Option.none(), Option.none())
                                  .onFailure(cause -> fail("Replication-map must succeed: " + cause.message()))
                                  .await()
                                  .or((DhtReplicationMapResponse) null);

            assertNotNull(response);
            assertEquals(0, response.totalKeys());
            assertEquals(0, response.returned());
            assertTrue(response.entries().isEmpty());
            assertEquals(3, response.replicationFactor(),
                          "Effective replication factor must reflect DHTConfig.DEFAULT (3) for 3-node ring");
        }

        @Test
        void replicationMap_afterSeeding_listsKeysWithNodes() {
            var routes = newRoutes();

            seed("alpha", "v1");
            seed("beta", "v2");

            var response = routes.handleReplicationMapForTest(Option.none(), Option.none())
                                  .onFailure(cause -> fail("Replication-map must succeed: " + cause.message()))
                                  .await()
                                  .or((DhtReplicationMapResponse) null);

            assertNotNull(response);
            assertEquals(2, response.totalKeys());
            assertEquals(2, response.returned());
            assertEquals(2, response.entries().size());
            for (var entry : response.entries()) {
                assertNotNull(entry.key());
                assertThat(entry.nodes()).isNotEmpty();
                assertThat(entry.nodes()).hasSizeLessThanOrEqualTo(3);
            }
        }

        @Test
        void replicationMap_prefixFilter_restrictsEntries() {
            var routes = newRoutes();

            seed("user:1", "v1");
            seed("user:2", "v2");
            seed("order:1", "v3");

            var response = routes.handleReplicationMapForTest(Option.none(), Option.some("user:"))
                                  .onFailure(cause -> fail("Replication-map must succeed: " + cause.message()))
                                  .await()
                                  .or((DhtReplicationMapResponse) null);

            assertNotNull(response);
            assertEquals(2, response.totalKeys(),
                          "Prefix filter must report total of matched keys, not full-storage count");
            for (var entry : response.entries()) {
                assertTrue(entry.key().startsWith("user:"),
                            "All returned keys must match the supplied prefix: " + entry.key());
            }
        }

        @Test
        void replicationMap_limit_caps_returned_entries() {
            var routes = newRoutes();

            for (int i = 0; i < 5; i++) {
                seed("k" + i, "v" + i);
            }

            var response = routes.handleReplicationMapForTest(Option.some("2"), Option.none())
                                  .onFailure(cause -> fail("Replication-map must succeed: " + cause.message()))
                                  .await()
                                  .or((DhtReplicationMapResponse) null);

            assertNotNull(response);
            assertEquals(5, response.totalKeys());
            assertEquals(2, response.returned(),
                          "limit=2 must cap entries to 2 even though totalKeys is 5");
            assertEquals(2, response.entries().size());
        }

        @Test
        void replicationMap_routesIncludesReplicationMapRoute() {
            var routes = newRoutes();

            var names = routes.routes().map(r -> r.name()).toList();

            assertThat(names).contains("DHT_REPLICATION_MAP");
        }
    }
}
