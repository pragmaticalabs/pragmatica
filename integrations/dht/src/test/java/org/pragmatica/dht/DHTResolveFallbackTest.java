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

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.Time;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DistributedDHTClient.distributedDHTClient;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// In-JVM coverage for resolve-time alternate-target fallback + read-repair (RFC/#428, C2 — staged
/// arm B). Runs a small multi-`DistributedDHTClient` cluster over a shared synchronous in-process
/// routing fabric (get/put requests fan to the target node and route the response back to the
/// sender's client), so an end-to-end `get` misses its R-set, probes the bounded ring beyond it,
/// finds a stranded copy, and read-repairs it back onto the R-set — with the [ResolveFallbackObserver]
/// surfacing every fallback outcome.
class DHTResolveFallbackTest {
    /// Local mirror of `DistributedDHTClient.DEFAULT_FALLBACK_PROBE_LIMIT` (private there): the
    /// bounded ring-probe cap the observer's `probed` argument must respect.
    private static final int FALLBACK_PROBE_LIMIT = 8;
    private static final TimeSpan OP_TIMEOUT = timeSpan(2).seconds();
    private static final DHTConfig CONFIG = new DHTConfig(3, 2, 2, OP_TIMEOUT);
    private static final boolean READ_THROUGH_REPLICA = true;
    private static final boolean READ_THROUGH_OUTSIDER = false;
    private static final DHTConfig FULL = new DHTConfig(DHTConfig.FULL_REPLICATION, 1, 1, OP_TIMEOUT);

    private static byte[] key(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] value(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void get_rSetMiss_strandedCopyOnNonReplica_fallbackHitAndReadRepairs() {
        var observer = new RecordingResolveFallbackObserver();
        var fabric = fabric(CONFIG, observer, 5);
        var probeKey = key("stranded-key");
        var rSet = fabric.rSetFor(probeKey);
        var holder = fabric.outsiderFor(probeKey);

        // The only copy lives on a node OUTSIDE the R-set — the exact stranded-copy loss window.
        fabric.seedOnly(holder, probeKey, value("payload"));

        fabric.client(rSet.getFirst())
              .get(probeKey)
              .await()
              .onFailure(cause -> Assertions.fail(cause.message()))
              .onSuccess(opt -> {
                             assertThat(opt.isPresent()).isTrue();
                             opt.onPresent(v -> assertThat(v).isEqualTo(value("payload")));
                         });

        // Read-repair re-homed the stranded copy onto every current R-set member.
        rSet.forEach(member -> assertThat(fabric.localGet(member, probeKey).isPresent())
                                   .as("R-set member " + member.id() + " holds the read-repaired copy")
                                   .isTrue());
        assertThat(observer.resolvedCount()).isEqualTo(1);
        assertThat(observer.unresolvedCount()).isZero();
    }

    @Test
    void get_allNodesMiss_returnsNoneAndObservesUnresolved() {
        var observer = new RecordingResolveFallbackObserver();
        var fabric = fabric(CONFIG, observer, 5);
        var absentKey = key("absent-key");
        var rSet = fabric.rSetFor(absentKey);

        fabric.client(rSet.getFirst())
              .get(absentKey)
              .await()
              .onFailure(cause -> Assertions.fail(cause.message()))
              .onSuccess(opt -> assertThat(opt.isEmpty()).isTrue());

        assertThat(observer.unresolvedCount()).isEqualTo(1);
        assertThat(observer.resolvedCount()).isZero();
        assertThat(observer.lastProbed()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void get_allMiss_healthyCluster_reportsAbsentEverywhereWithKeyAndCounts() {
        var observer = new RecordingResolveFallbackObserver();
        var fabric = fabric(CONFIG, observer, 5);
        var absentKey = key("absent-key");
        var rSet = fabric.rSetFor(absentKey);

        fabric.client(rSet.getFirst()).get(absentKey).await();

        var miss = observer.lastMiss();
        assertThat(miss.keyHex()).isEqualTo(java.util.HexFormat.of().formatHex(absentKey));
        assertThat(miss.rSetSize()).isEqualTo(3);
        assertThat(miss.rSetLive()).isEqualTo(3);
        assertThat(miss.rSetAnswered()).isEqualTo(3);
        assertThat(miss.probesFailed()).isZero();
        assertThat(miss.unprobed()).isZero();
        assertThat(miss.verdict()).isEqualTo("absent-everywhere");
        assertThat(miss.kind()).isEqualTo("quorum-empty");
    }

    @Test
    void get_allMiss_fallbackProbeToDepartedHolder_reportsUnreachable() {
        var observer = new RecordingResolveFallbackObserver();
        var fabric = fabric(CONFIG, observer, 5);
        var absentKey = key("absent-key");
        var rSet = fabric.rSetFor(absentKey);
        // A killed holder outside the R-set: its probe times out and the client degrades it to an empty.
        fabric.depart(fabric.outsiderFor(absentKey));

        fabric.client(rSet.getFirst()).get(absentKey).await();

        var miss = observer.lastMiss();
        assertThat(miss.probesFailed()).isGreaterThanOrEqualTo(1);
        assertThat(miss.verdict()).isEqualTo("unreachable");
        assertThat(miss.kind()).isEqualTo("fallback-degraded");
        // the dead holder's probe ran to the 2s operation timeout, and the report says so
        assertThat(miss.elapsedMillis()).isGreaterThanOrEqualTo(1500L);
    }

    /// #4457: a probed node that is leaving refuses the read. It may hold the copy, so the report must not call the key absent.
    @Test
    void get_allMiss_fallbackProbeToLeavingNode_reportsUnreachable() {
        assertProbeCountedAsFailed((fabric, outsider) -> fabric.closeToReads(outsider), READ_THROUGH_REPLICA);
    }

    /// #4457: a probed node that could not read its store knows nothing about the key.
    @Test
    void get_allMiss_fallbackProbeToNodeWithFailedStore_reportsUnreachable() {
        assertProbeCountedAsFailed((fabric, outsider) -> fabric.failStore(outsider), READ_THROUGH_REPLICA);
    }

    /// The reader itself is outside the replica set and leaving: its own local probe is refused like a peer's.
    @Test
    void get_allMiss_localProbeOfLeavingReader_reportsUnreachable() {
        assertProbeCountedAsFailed((fabric, outsider) -> fabric.closeToReads(outsider), READ_THROUGH_OUTSIDER);
    }

    @Test
    void get_allMiss_localProbeOfReaderWithFailedStore_reportsUnreachable() {
        assertProbeCountedAsFailed((fabric, outsider) -> fabric.failStore(outsider), READ_THROUGH_OUTSIDER);
    }

    /// One of the two nodes outside the replica set cannot say what it holds, the other answers as a non-replica: one failed probe.
    private void assertProbeCountedAsFailed(BiConsumer<DhtFabric, NodeId> disturb, boolean throughReplica) {
        var observer = new RecordingResolveFallbackObserver();
        var fabric = fabric(CONFIG, observer, 5);
        var absentKey = key("absent-key");
        var outsider = fabric.outsiderFor(absentKey);

        disturb.accept(fabric, outsider);
        fabric.client(throughReplica ? fabric.rSetFor(absentKey).getFirst() : outsider)
              .get(absentKey)
              .await()
              .onFailure(cause -> Assertions.fail(cause.message()));

        var miss = observer.lastMiss();
        assertThat(miss.probed()).isEqualTo(2);
        assertThat(miss.probesFailed()).isEqualTo(1);
        assertThat(miss.verdict()).isEqualTo("unreachable");
    }

    @Test
    void get_allMiss_thirdRSetReplicaNeverAnswers_reportsUnreachable() {
        var observer = new RecordingResolveFallbackObserver();
        var fabric = fabric(CONFIG, observer, 5);
        var absentKey = key("absent-key");
        var rSet = fabric.rSetFor(absentKey);
        // Quorum (2 of 3) resolves on two empty replies; the third R-set member is gone and never answers.
        fabric.depart(rSet.getLast());

        fabric.client(rSet.getFirst()).get(absentKey).await();

        var miss = observer.lastMiss();
        assertThat(miss.rSetAnswered()).isLessThan(miss.rSetSize());
        assertThat(miss.verdict()).isEqualTo("unreachable");
    }

    @Test
    void get_fallbackBounded_probesAtMostLimit() {
        var observer = new RecordingResolveFallbackObserver();
        // 12 nodes, RF=3 -> 9 non-R-set candidates, more than the probe bound of 8.
        var fabric = fabric(CONFIG, observer, 12);
        var boundedKey = key("bounded-key");
        var rSet = fabric.rSetFor(boundedKey);

        fabric.client(rSet.getFirst())
              .get(boundedKey)
              .await()
              .onFailure(cause -> Assertions.fail(cause.message()))
              .onSuccess(opt -> assertThat(opt.isEmpty()).isTrue());

        assertThat(observer.unresolvedCount()).isEqualTo(1);
        assertThat(observer.lastProbed()).isLessThanOrEqualTo(FALLBACK_PROBE_LIMIT);
        assertThat(observer.lastProbed()).isEqualTo(FALLBACK_PROBE_LIMIT);
        // the bound left one ring member unread, so an empty here cannot be called lost
        assertThat(observer.lastMiss().unprobed()).isEqualTo(1);
        assertThat(observer.lastMiss().verdict()).isEqualTo("unreachable");
    }

    @Test
    void get_rSetHit_noFallback() {
        var observer = new RecordingResolveFallbackObserver();
        var fabric = fabric(CONFIG, observer, 5);
        var presentKey = key("present-key");
        var rSet = fabric.rSetFor(presentKey);
        var coordinator = fabric.client(rSet.getFirst());

        // Normal quorum write puts the value on the full R-set.
        coordinator.put(presentKey, value("payload")).await().onFailure(cause -> Assertions.fail(cause.message()));

        coordinator.get(presentKey)
                   .await()
                   .onFailure(cause -> Assertions.fail(cause.message()))
                   .onSuccess(opt -> {
                                  assertThat(opt.isPresent()).isTrue();
                                  opt.onPresent(v -> assertThat(v).isEqualTo(value("payload")));
                              });

        assertThat(observer.resolvedCount()).isZero();
        assertThat(observer.unresolvedCount()).isZero();
    }

    @Test
    void get_fullReplication_noFallbackTargets_reportsRSetOnlyMiss() {
        var observer = new RecordingResolveFallbackObserver();
        var fabric = fabric(FULL, observer, 5);
        var fullKey = key("full-key");

        fabric.anyClient()
              .get(fullKey)
              .await()
              .onFailure(cause -> Assertions.fail(cause.message()))
              .onSuccess(opt -> assertThat(opt.isEmpty()).isTrue());

        // FULL replication: no fallback candidate, so nothing is probed, but the empty is still reported.
        assertThat(observer.resolvedCount()).isZero();
        assertThat(observer.unresolvedCount()).isEqualTo(1);
        assertThat(observer.lastMiss().probed()).isZero();
        assertThat(observer.lastMiss().rSetSize()).isEqualTo(5);
        assertThat(observer.lastMiss().verdict()).isEqualTo("absent-everywhere");
    }

    @Test
    void get_threeNodeCluster_allMiss_isReported() {
        var observer = new RecordingResolveFallbackObserver();
        var fabric = fabric(CONFIG, observer, 3);
        var absentKey = key("absent-key");

        fabric.anyClient().get(absentKey).await();

        assertThat(observer.unresolvedCount()).isEqualTo(1);
        assertThat(observer.lastMiss().probed()).isZero();
        assertThat(observer.lastMiss().verdict()).isEqualTo("absent-everywhere");
    }

    @Test
    void get_valueOnlyOnThirdRSetReplica_returnsEmptyButReportsLateValueDiscarded() {
        var observer = new RecordingResolveFallbackObserver();
        var fabric = fabric(CONFIG, observer, 5);
        var lateKey = key("late-key");
        var rSet = fabric.rSetFor(lateKey);
        var holder = rSet.getLast();
        fabric.seedOnly(holder, lateKey, value("payload"));

        // read semantics are unchanged: the quorum resolved on two empties, so the read is empty
        fabric.client(rSet.getFirst())
              .get(lateKey)
              .await()
              .onFailure(cause -> Assertions.fail(cause.message()))
              .onSuccess(opt -> assertThat(opt.isEmpty()).isTrue());

        assertThat(observer.lastMiss().verdict()).isEqualTo("late-value-discarded");
        assertThat(observer.lastMiss().lateValueFrom()).isEqualTo(holder.id());
    }

    private DhtFabric fabric(DHTConfig config, ResolveFallbackObserver observer, int nodeCount) {
        var fabric = new DhtFabric(config, observer);
        for (int i = 0; i < nodeCount; i++) {
            fabric.add(new NodeId("node-" + i));
        }
        return fabric;
    }

    // --- In-process multi-node routing fabric ---

    private record Member(NodeId id,
                          DHTNode node,
                          DistributedDHTClient client,
                          ConsistentHashRing<NodeId> ring,
                          HeldReadStorage store) {}

    private static final class DhtFabric {
        private final Map<NodeId, Member> members = new LinkedHashMap<>();
        private final DHTConfig config;
        private final ResolveFallbackObserver observer;

        DhtFabric(DHTConfig config, ResolveFallbackObserver observer) {
            this.config = config;
            this.observer = observer;
        }

        void add(NodeId id) {
            members.values().forEach(existing -> existing.ring().addNode(id));
            var ring = ConsistentHashRing.<NodeId>consistentHashRing();
            members.keySet().forEach(ring::addNode);
            ring.addNode(id);
            var store = new HeldReadStorage(memoryStorageEngine());
            var node = dhtNode(id, store.engine(), ring, config);
            DHTNetwork network = AcceptingNetwork.accepting(this::deliver);
            var client = distributedDHTClient(node, network, config).withResolveFallbackObserver(observer);
            members.put(id, new Member(id, node, client, ring, store));
        }

        /// Remove a member from routing while every ring still lists it, as a killed node looks to its peers.
        void depart(NodeId id) {
            members.remove(id);
        }

        void closeToReads(NodeId id) {
            members.get(id).node().closeToReadsAt(Time.nanos());
        }

        void failStore(NodeId id) {
            members.get(id).store().failReads(Causes.cause("disk"));
        }

        DistributedDHTClient client(NodeId id) {
            return members.get(id).client();
        }

        DistributedDHTClient anyClient() {
            return members.values().iterator().next().client();
        }

        List<NodeId> rSetFor(byte[] key) {
            return anyRing().nodesFor(key, config.effectiveReplicationFactor(members.size()));
        }

        NodeId outsiderFor(byte[] key) {
            var rSet = new HashSet<>(rSetFor(key));

            return members.keySet()
                          .stream()
                          .filter(id -> !rSet.contains(id))
                          .findFirst()
                          .orElseThrow(() -> new AssertionError("no non-R-set node for key"));
        }

        void seedOnly(NodeId holder, byte[] key, byte[] value) {
            members.get(holder).node().putLocal(key, value).await();
        }

        Option<byte[]> localGet(NodeId id, byte[] key) {
            return members.get(id).node().getLocal(key).await().or(Option.<byte[]>none());
        }

        private ConsistentHashRing<NodeId> anyRing() {
            return members.values().iterator().next().ring();
        }

        private void deliver(NodeId target, ProtocolMessage message) {
            var targetMember = members.get(target);

            if (targetMember == null) {
                return;  // target has departed — message dropped, as on a real halted node
            }
            route(targetMember, message);
        }

        private void route(Member target, ProtocolMessage message) {
            switch (message) {
                case DHTMessage.GetRequest req -> target.node().handleGetRequest(req, resp -> replyGet(req.sender(), resp));
                case DHTMessage.PutRequest req -> target.node().handlePutRequest(req, resp -> replyPut(req.sender(), resp));
                default -> { }
            }
        }

        private void replyGet(NodeId sender, DHTMessage.GetResponse response) {
            var senderMember = members.get(sender);

            if (senderMember != null) {
                senderMember.client().onGetResponse(response);
            }
        }

        private void replyPut(NodeId sender, DHTMessage.PutResponse response) {
            var senderMember = members.get(sender);

            if (senderMember != null) {
                senderMember.client().onPutResponse(response);
            }
        }
    }

    /// Records resolve-time fallback outcomes for assertions.
    private static final class RecordingResolveFallbackObserver implements ResolveFallbackObserver {
        private final AtomicInteger resolvedCount = new AtomicInteger();
        private final AtomicInteger unresolvedCount = new AtomicInteger();
        private final AtomicInteger lastProbed = new AtomicInteger();
        private final AtomicReference<ResolveMiss> lastMiss = new AtomicReference<>();

        @Override
        public void onResolvedViaFallback(String keyHex, int probed) {
            resolvedCount.incrementAndGet();
            lastProbed.set(probed);
        }

        @Override
        public void onUnresolvedAfterFallback(ResolveMiss miss) {
            unresolvedCount.incrementAndGet();
            lastProbed.set(miss.probed());
            lastMiss.set(miss);
        }

        ResolveMiss lastMiss() {
            return lastMiss.get();
        }

        int resolvedCount() {
            return resolvedCount.get();
        }

        int unresolvedCount() {
            return unresolvedCount.get();
        }

        int lastProbed() {
            return lastProbed.get();
        }
    }
}
