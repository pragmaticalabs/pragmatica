/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.pragmatica.dht;

import static org.pragmatica.dht.TestVersions.writeVersionAt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.pragmatica.lang.Promise;
import org.pragmatica.consensus.net.WriteOutcome;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.ConsistentHashRing.consistentHashRing;
import static org.pragmatica.dht.DHTAntiEntropy.dhtAntiEntropy;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;

class DHTAntiEntropyTest {
    private static final NodeId LOCAL = new NodeId("local");
    private static final NodeId PEER = new NodeId("peer");

    private static byte[] key(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] value(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Nested
    class DigestComputation {
        @Test
        void computeDigest_isDeterministic_forSameEntries() {
            var entries = List.of(
                new DHTMessage.KeyValue(key("a"), value("1"), writeVersionAt(100L), 0L, 0L, 0L),
                new DHTMessage.KeyValue(key("b"), value("2"), writeVersionAt(200L), 0L, 0L, 0L)
            );

            var digest1 = DHTNode.computeDigest(entries);
            var digest2 = DHTNode.computeDigest(entries);

            assertThat(digest1).isEqualTo(digest2);
        }

        @Test
        void computeDigest_isDeterministic_regardlessOfInputOrder() {
            var ordered = List.of(
                new DHTMessage.KeyValue(key("a"), value("1"), writeVersionAt(100L), 0L, 0L, 0L),
                new DHTMessage.KeyValue(key("b"), value("2"), writeVersionAt(200L), 0L, 0L, 0L)
            );
            var reversed = List.of(
                new DHTMessage.KeyValue(key("b"), value("2"), writeVersionAt(200L), 0L, 0L, 0L),
                new DHTMessage.KeyValue(key("a"), value("1"), writeVersionAt(100L), 0L, 0L, 0L)
            );

            var digest1 = DHTNode.computeDigest(ordered);
            var digest2 = DHTNode.computeDigest(reversed);

            assertThat(digest1).isEqualTo(digest2);
        }

        @Test
        void computeDigest_differs_forDifferentEntries() {
            var entries1 = List.of(new DHTMessage.KeyValue(key("a"), value("1"), writeVersionAt(100L), 0L, 0L, 0L));
            var entries2 = List.of(new DHTMessage.KeyValue(key("a"), value("2"), writeVersionAt(300L), 0L, 0L, 0L));

            var digest1 = DHTNode.computeDigest(entries1);
            var digest2 = DHTNode.computeDigest(entries2);

            assertThat(digest1).isNotEqualTo(digest2);
        }

        @Test
        void computeDigest_producesNonEmptyResult_forEmptyEntries() {
            var digest = DHTNode.computeDigest(List.of());

            assertThat(digest).hasSize(8);
        }
    }

    @Nested
    class DigestResponseHandling {
        private DHTNode node;
        private CapturingNetwork network;
        private DHTAntiEntropy antiEntropy;

        @BeforeEach
        void setUp() {
            var storage = memoryStorageEngine();
            var ring = ConsistentHashRing.<NodeId>consistentHashRing();
            ring.addNode(LOCAL);
            ring.addNode(PEER);
            node = dhtNode(LOCAL, storage, ring, new DHTConfig(2, 1, 1, DHTConfig.DEFAULT_TIMEOUT));
            network = new CapturingNetwork();
            antiEntropy = dhtAntiEntropy(node, network, new DHTConfig(2, 1, 1, DHTConfig.DEFAULT_TIMEOUT));
        }

        @Test
        void onDigestResponse_noAction_whenDigestsMatch() {
            // Simulate a pending digest with known local digest
            var localDigest = DHTNode.computeDigest(List.of());
            var requestId = "test-req-1";
            injectPendingDigest(requestId, PEER, 0, localDigest);

            // Respond with matching digest
            antiEntropy.onDigestResponse(new DHTMessage.DigestResponse(requestId, PEER, localDigest, DHTMessage.Readiness.SERVING));

            // No migration data request should be sent
            var migrationRequests = network.captured.stream()
                                                     .filter(m -> m.message() instanceof DHTMessage.MigrationDataRequest)
                                                     .toList();
            assertThat(migrationRequests).isEmpty();
        }

        @Test
        void onDigestResponse_requestsMigration_whenDigestsDiffer() {
            var localDigest = DHTNode.computeDigest(List.of());
            var remoteDigest = DHTNode.computeDigest(List.of(new DHTMessage.KeyValue(key("x"), value("y"), writeVersionAt(100L), 0L, 0L, 0L)));
            var requestId = "test-req-2";
            injectPendingDigest(requestId, PEER, 5, localDigest);

            // Respond with different digest
            antiEntropy.onDigestResponse(new DHTMessage.DigestResponse(requestId, PEER, remoteDigest, DHTMessage.Readiness.SERVING));

            // Should send the first page request of a paged pull (A6)
            var migrationRequests = network.captured.stream()
                                                     .filter(m -> m.message() instanceof DHTMessage.MigrationPageRequest)
                                                     .toList();
            assertThat(migrationRequests).hasSize(1);

            var req = (DHTMessage.MigrationPageRequest) migrationRequests.getFirst().message();
            assertThat(req.partition()).isEqualTo(5);
            assertThat(req.sender()).isEqualTo(LOCAL);
            assertThat(req.after().isEmpty()).as("a fresh pull starts at the first key").isTrue();
            assertThat(req.pageBytes()).isEqualTo(PageBudget.DEFAULT_BYTES);
            assertThat(network.captured.stream().filter(m -> m.message() instanceof DHTMessage.MigrationDataRequest).toList())
                .as("no legacy whole-partition pull to a peer not recorded as legacy")
                .isEmpty();
        }

        /// A6, mixed versions: a peer that asked this node a legacy question is pulled from in the legacy protocol.
        @Test
        void onDigestResponse_requestsLegacyMigration_whenThePeerIsRecordedAsLegacy() {
            node.handleDigestRequest(new DHTMessage.DigestRequest("legacy-hello", PEER, 5, 5), _ -> {});
            var localDigest = DHTNode.computeDigest(List.of());
            var remoteDigest = DHTNode.computeDigest(List.of(new DHTMessage.KeyValue(key("x"), value("y"), writeVersionAt(100L), 0L, 0L, 0L)));
            injectPendingDigest("test-req-legacy", PEER, 5, localDigest);

            antiEntropy.onDigestResponse(new DHTMessage.DigestResponse("test-req-legacy", PEER, remoteDigest, DHTMessage.Readiness.SERVING));

            var legacy = network.captured.stream()
                                         .filter(m -> m.message() instanceof DHTMessage.MigrationDataRequest)
                                         .map(m -> (DHTMessage.MigrationDataRequest) m.message())
                                         .toList();
            assertThat(legacy).hasSize(1);
            assertThat(legacy.getFirst().partitionStart()).isEqualTo(5);
            assertThat(network.captured.stream().filter(m -> m.message() instanceof DHTMessage.MigrationPageRequest).toList())
                .as("a legacy peer would drop a page request")
                .isEmpty();
        }

        @Test
        void onDigestResponse_ignoresUnknownRequestId() {
            var digest = DHTNode.computeDigest(List.of());

            // Respond with unknown request ID
            antiEntropy.onDigestResponse(new DHTMessage.DigestResponse("unknown-id", PEER, digest, DHTMessage.Readiness.SERVING));

            // No migration request sent
            assertThat(network.captured).isEmpty();
        }

        @Test
        void onDigestResponse_removesPendingEntry() {
            var localDigest = DHTNode.computeDigest(List.of());
            var requestId = "test-req-3";
            injectPendingDigest(requestId, PEER, 0, localDigest);

            assertThat(antiEntropy.pendingDigestCount()).isEqualTo(1);

            antiEntropy.onDigestResponse(new DHTMessage.DigestResponse(requestId, PEER, localDigest, DHTMessage.Readiness.SERVING));

            assertThat(antiEntropy.pendingDigestCount()).isEqualTo(0);
        }

        /// #420 round 2 — the complement of the test above. The ring that justified the digest can go
        /// stale before the answer arrives: a joiner's ring grows one `NodeJoined` at a time, and a
        /// decision landing mid-round can take a partition away from this node. Ownership is therefore
        /// re-evaluated when the RESPONSE lands, not only when the request went out, so a diverged
        /// partition this node no longer replicates is not pulled.
        @Test
        void onDigestResponse_doesNotRequestMigration_whenTheRingNoLongerMakesThisNodeAReplica() {
            var localDigest = DHTNode.computeDigest(List.of());
            var remoteDigest = DHTNode.computeDigest(List.of(new DHTMessage.KeyValue(key("x"), value("y"), writeVersionAt(100L), 0L, 0L, 0L)));

            // The ring grows while the digest is in flight — widening only, the same `addNode` the join
            // path uses. Afterwards some partitions no longer have LOCAL among their replicas.
            for (int i = 0; i < 8; i++) {
                node.ring().addNode(new NodeId("grown-" + i));
            }

            var partitionIndex = firstPartitionWithoutLocal();

            System.out.printf("STALE-RING-PIN grown ring nodeCount=%d first partition without LOCAL=%d owners=%s%n",
                              node.ring().nodeCount(),
                              partitionIndex,
                              partitionIndex < 0 ? "none" : node.ring().nodesFor(Partition.at(partitionIndex), 2));
            assertThat(partitionIndex).as("control: the grown ring has a partition LOCAL does not replicate").isNotNegative();

            injectPendingDigest("test-req-stale-ring", PEER, partitionIndex, localDigest);

            antiEntropy.onDigestResponse(new DHTMessage.DigestResponse("test-req-stale-ring", PEER, remoteDigest, DHTMessage.Readiness.SERVING));

            assertThat(network.captured.stream()
                                       .filter(m -> m.message() instanceof DHTMessage.MigrationDataRequest
                                                    || m.message() instanceof DHTMessage.MigrationPageRequest)
                                       .toList())
                .as("a partition this node no longer replicates is not pulled")
                .isEmpty();
        }

        private int firstPartitionWithoutLocal() {
            for (int p = 0; p < Partition.MAX_PARTITIONS; p++) {
                if (!node.ring().nodesFor(Partition.at(p), 2).contains(LOCAL)) {
                    return p;
                }
            }

            return -1;
        }

        private void injectPendingDigest(String requestId, NodeId peer, int partitionIndex, byte[] localDigest) {
            // Use reflection-free approach: send a digest request and intercept it to get the correlation ID
            // Simpler: directly test via the public onDigestResponse method with known pending state
            // We need access to pendingDigests — use the package-private constructor path
            // Actually, since PendingDigest and pendingDigests are package-private, we can access them from the test
            try {
                var field = DHTAntiEntropy.class.getDeclaredField("pendingDigests");
                field.setAccessible(true);
                @SuppressWarnings("unchecked")
                var map = (java.util.concurrent.ConcurrentHashMap<String, DHTAntiEntropy.PendingDigest>) field.get(antiEntropy);
                map.put(requestId, new DHTAntiEntropy.PendingDigest(peer, partitionIndex, localDigest, System.nanoTime()));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }

    @Nested
    class MigrationDataResponseHandling {
        @Test
        /// A survivor-rebalance push from a co-replica of the entries' partitions is applied. (Before #1818
        /// round 3 this fixture fed a batch from a node outside the ring and expected it stored — the
        /// injection hole, specified as behaviour; `DHTMigrationResponseAuthenticityTest` pins the refusal.)
        void onMigrationDataResponse_fromACoReplica_appliesEntries_toLocalStorage() {
            var storage = memoryStorageEngine();
            var ring = ConsistentHashRing.<NodeId>consistentHashRing();
            ring.addNode(LOCAL);
            ring.addNode(PEER);
            var config = new DHTConfig(3, 2, 2, DHTConfig.DEFAULT_TIMEOUT);
            var node = dhtNode(LOCAL, storage, ring, config);
            var network = new CapturingNetwork();
            var antiEntropy = dhtAntiEntropy(node, network, config);

            var entries = List.of(
                new DHTMessage.KeyValue(key("repaired-k1"), value("repaired-v1"), writeVersionAt(100L), 0L, 0L, 0L),
                new DHTMessage.KeyValue(key("repaired-k2"), value("repaired-v2"), writeVersionAt(200L), 0L, 0L, 0L)
            );

            antiEntropy.onMigrationDataResponse(
                new DHTMessage.MigrationDataResponse("mig-1", PEER, entries, false, List.of()));

            // Verify entries were applied to local storage
            node.getLocal(key("repaired-k1"))
                .await()
                .onSuccess(opt -> assertThat(opt.isPresent()).isTrue());
            node.getLocal(key("repaired-k2"))
                .await()
                .onSuccess(opt -> assertThat(opt.isPresent()).isTrue());
        }

        @Test
        void onMigrationDataResponse_ignoresEmptyEntries() {
            var storage = memoryStorageEngine();
            var ring = ConsistentHashRing.<NodeId>consistentHashRing();
            ring.addNode(LOCAL);
            var node = dhtNode(LOCAL, storage, ring, DHTConfig.SINGLE_NODE);
            var network = new CapturingNetwork();
            var antiEntropy = dhtAntiEntropy(node, network, DHTConfig.SINGLE_NODE);

            antiEntropy.onMigrationDataResponse(
                new DHTMessage.MigrationDataResponse("mig-2", PEER, List.of(), false, List.of()));

            // No storage changes
            assertThat(node.localSize()).isEqualTo(0);
        }

        @Test
        void onMigrationDataResponse_ackRequested_fromADepartingNode_appliesEntriesAndSendsAck() {
            var storage = memoryStorageEngine();
            var ring = ConsistentHashRing.<NodeId>consistentHashRing();
            ring.addNode(LOCAL);
            var node = dhtNode(LOCAL, storage, ring, DHTConfig.SINGLE_NODE);
            var network = new CapturingNetwork();
            var antiEntropy = dhtAntiEntropy(node, network, DHTConfig.SINGLE_NODE, PEER::equals);

            var entries = List.of(new DHTMessage.KeyValue(key("pushed-k1"), value("pushed-v1"), writeVersionAt(100L), 0L, 0L, 0L));

            antiEntropy.onMigrationDataResponse(
                new DHTMessage.MigrationDataResponse("push-1", PEER, entries, true, List.of()));

            node.getLocal(key("pushed-k1"))
                .await()
                .onSuccess(opt -> assertThat(opt.isPresent()).isTrue());

            var acks = network.captured.stream()
                                       .filter(m -> m.message() instanceof DHTMessage.MigrationDataAck)
                                       .map(m -> (DHTMessage.MigrationDataAck) m.message())
                                       .toList();
            assertThat(acks).hasSize(1);
            assertThat(acks.getFirst().requestId()).isEqualTo("push-1");
            assertThat(acks.getFirst().sender()).isEqualTo(LOCAL);
            assertThat(network.captured.getFirst().target()).isEqualTo(PEER);
        }

        @Test
        void onMigrationDataResponse_notAckRequested_sendsNoAck() {
            var storage = memoryStorageEngine();
            var ring = ConsistentHashRing.<NodeId>consistentHashRing();
            ring.addNode(LOCAL);
            ring.addNode(PEER);
            var config = new DHTConfig(3, 2, 2, DHTConfig.DEFAULT_TIMEOUT);
            var node = dhtNode(LOCAL, storage, ring, config);
            var network = new CapturingNetwork();
            var antiEntropy = dhtAntiEntropy(node, network, config);

            var entries = List.of(new DHTMessage.KeyValue(key("pull-k1"), value("pull-v1"), writeVersionAt(100L), 0L, 0L, 0L));

            antiEntropy.onMigrationDataResponse(
                new DHTMessage.MigrationDataResponse("pull-1", PEER, entries, false, List.of()));

            var acks = network.captured.stream()
                                       .filter(m -> m.message() instanceof DHTMessage.MigrationDataAck)
                                       .toList();
            assertThat(acks).isEmpty();
        }
    }

    // --- Test infrastructure ---

    private record CapturedMessage(NodeId target, ProtocolMessage message) {}

    private static final class CapturingNetwork implements DHTNetwork {
        final CopyOnWriteArrayList<CapturedMessage> captured = new CopyOnWriteArrayList<>();

        @Override
        public Promise<WriteOutcome> send(NodeId nodeId, ProtocolMessage message) {
            captured.add(new CapturedMessage(nodeId, message));

            return Promise.success(new WriteOutcome.Sent(nodeId));
        }
    }
}
