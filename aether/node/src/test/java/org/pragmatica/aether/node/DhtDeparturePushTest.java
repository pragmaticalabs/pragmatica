// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import org.pragmatica.aether.deployment.membership.ntt.DepartureOutcome;
import org.pragmatica.aether.deployment.membership.ntt.DrainWindow;
import org.pragmatica.aether.metrics.ClusterSyncCollector;
import org.pragmatica.aether.node.assembly.LedgerIssuerHarness;
import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPing;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.NetworkServiceMessage.Broadcast;
import org.pragmatica.consensus.net.NetworkServiceMessage.ConnectNode;
import org.pragmatica.consensus.net.NetworkServiceMessage.DisconnectNode;
import org.pragmatica.consensus.net.NetworkServiceMessage.ListConnectedNodes;
import org.pragmatica.consensus.net.NetworkServiceMessage.Send;
import org.pragmatica.dht.ConsistentHashRing;
import org.pragmatica.dht.DHTAntiEntropy;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.dht.DHTMessage;
import org.pragmatica.dht.DHTNetwork;
import org.pragmatica.dht.DHTNode;
import org.pragmatica.dht.DHTRebalancer;
import org.pragmatica.dht.DHTTopologyListener;
import org.pragmatica.dht.DeparturePushObserver;
import org.pragmatica.dht.DeparturePushReport;
import org.pragmatica.dht.version.WriteVersion;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Time;
import org.pragmatica.net.tcp.Server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.lang.io.TimeSpan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;

/// Pins the wiring that carries the leader's co-drain set to the DHT departure push (#1818): the
/// collector that received the drain ping, and the rebalancer that pushes, are joined only by
/// [DhtDeparturePush] — the piece `AetherNode` assembles. Two holders of one key drain in the same
/// ping; the push must stock BOTH slots they vacate, which it can do only if it sees the co-drainer.
class DhtDeparturePushTest {
    private static final DHTConfig CONFIG = new DHTConfig(3, 2, 2, DHTConfig.DEFAULT_TIMEOUT);
    private static final NodeId SELF = new NodeId("node-0");
    private static final NodeId CO_DRAINER = new NodeId("node-1");
    private static final NodeId LEADER = new NodeId("node-6");
    private static final List<NodeId> RING_MEMBERS = IntStream.range(0, 7)
                                                              .mapToObj(i -> new NodeId("node-" + i))
                                                              .toList();

    @Test
    void departurePush_seesTheCoDrainerFromTheDrainPing_andStocksBothVacatedSlots() {
        var ring = ConsistentHashRing.<NodeId>consistentHashRing();
        RING_MEMBERS.forEach(ring::addNode);
        var key = keyHeldByBoth(ring);
        var pushedTo = new CopyOnWriteArrayList<NodeId>();
        var node = DHTNode.dhtNode(SELF, memoryStorageEngine(), ring, CONFIG);
        var rebalancer = DHTRebalancer.dhtRebalancer(node, recordingNetwork(pushedTo), CONFIG);
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, new SilentClusterNetwork());

        node.putLocal(key, "payload".getBytes(StandardCharsets.UTF_8)).await();
        collector.setMetricsProducerEligibility(_ -> true);
        collector.setPingAuthority(LEADER::equals, LEADER::equals);
        collector.onClusterSyncPing(drainPing(Set.of(SELF, CO_DRAINER)));

        // #2034: the push resends an unacked page until its window ends, so it is awaited and the targets are read as a set. The
        // default tuning keeps the last 2 s for event delivery, so 3 s leaves 1 s of sending.
        var window = DrainWindow.drainWindow(Time.nanos() + TimeSpan.timeSpan(3).seconds().nanos(),
                                             Time.millis(),
                                             () -> false);
        DhtDeparturePush.dhtDeparturePush(rebalancer, collector, SELF, () -> _ -> DeparturePushObserver.noop())
                        .apply(window)
                        .await();

        var vacatedSlots = ring.nodesFor(key, 3, id -> !id.equals(SELF) && !id.equals(CO_DRAINER))
                               .stream()
                               .filter(id -> !ring.nodesFor(key, 3).contains(id))
                               .toList();

        assertThat(vacatedSlots).as("control: both drainers held the key, so two slots open").hasSize(2);
        var pushed = pushedTo.stream().distinct().toList();

        assertThat(pushed).as("the push reached every node that newly owns the key").containsAll(vacatedSlots);
        // #3208/#3209: the drain set may name a live node (#1818), so the push also reaches the named prefix of the ring walk and the
        // first unnamed node. That is the co-drainer and a node that already held the key, never a node outside the replica set.
        // The old exact-target pin asserted the narrower pre-#3208 set, which could strand the copy.
        assertThat(pushed.stream().filter(id -> !vacatedSlots.contains(id)).toList())
            .as("the extra targets are the co-drainer and an existing replica, nobody else")
            .allMatch(id -> id.equals(CO_DRAINER) || ring.nodesFor(key, 3).contains(id));
    }

    /// #3980 D1, R3: the leader's drain set is the ledger head alone, so a QUEUED entry (q = CO_DRAINER) is no longer excluded from the head's push
    /// (`commandedDrainNodes` is `DhtDeparturePush:56`'s excluded set). The key's slot that the head vacates goes to q, which holds the copy afterwards.
    /// Red when: q is still named in the drain set the head's push reads.
    @Test
    void departurePush_ofTheHead_mayTargetAQueuedEntry_whichIsNoLongerNamedInTheDrainSet() {
        var ring = ConsistentHashRing.<NodeId>consistentHashRing();
        RING_MEMBERS.forEach(ring::addNode);
        var key = keyWhoseVacatedSlotGoesTo(ring, CO_DRAINER);
        var pushedTo = new CopyOnWriteArrayList<NodeId>();
        var node = DHTNode.dhtNode(SELF, memoryStorageEngine(), ring, CONFIG);
        var rebalancer = DHTRebalancer.dhtRebalancer(node, recordingNetwork(pushedTo), CONFIG);
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, new SilentClusterNetwork());

        node.putLocal(key, "payload".getBytes(StandardCharsets.UTF_8)).await();
        collector.setMetricsProducerEligibility(_ -> true);
        collector.setPingAuthority(LEADER::equals, LEADER::equals);
        collector.onClusterSyncPing(drainPing(Set.of(SELF)));

        var window = DrainWindow.drainWindow(Time.nanos() + TimeSpan.timeSpan(3).seconds().nanos(),
                                             Time.millis(),
                                             () -> false);
        DhtDeparturePush.dhtDeparturePush(rebalancer, collector, SELF, () -> _ -> DeparturePushObserver.noop())
                        .apply(window)
                        .await();

        assertThat(collector.commandedDrainNodes()).as("control: the drain set is the head alone").containsExactly(SELF);
        assertThat(pushedTo.stream().distinct().toList()).as("the queued entry is a target of the head's push").contains(CO_DRAINER);
    }

    /// #3980 D1, R3: the other half of the no-last-copy-loss argument. q received d's copy; when q becomes the head and drains it enumerates every
    /// locally-held chunk (the one it held and the one it received) and pushes it to the nodes that newly own it, excluding only itself.
    @Test
    void departurePush_ofTheNewHead_pushesEveryChunkItHolds_includingOneItReceivedFromThePreviousHead() {
        var ring = ConsistentHashRing.<NodeId>consistentHashRing();
        RING_MEMBERS.forEach(ring::addNode);
        var key = keyWhoseVacatedSlotGoesTo(ring, CO_DRAINER);
        var pushedTo = new CopyOnWriteArrayList<NodeId>();
        var node = DHTNode.dhtNode(CO_DRAINER, memoryStorageEngine(), ring, CONFIG);
        var rebalancer = DHTRebalancer.dhtRebalancer(node, recordingNetwork(pushedTo), CONFIG);
        var collector = ClusterSyncCollector.clusterSyncCollector(CO_DRAINER, new SilentClusterNetwork());

        node.putLocal(key, "received-from-the-previous-head".getBytes(StandardCharsets.UTF_8)).await();
        collector.setMetricsProducerEligibility(_ -> true);
        collector.setPingAuthority(LEADER::equals, LEADER::equals);
        collector.onClusterSyncPing(drainPing(Set.of(CO_DRAINER)));

        var window = DrainWindow.drainWindow(Time.nanos() + TimeSpan.timeSpan(3).seconds().nanos(),
                                             Time.millis(),
                                             () -> false);
        DhtDeparturePush.dhtDeparturePush(rebalancer, collector, CO_DRAINER, () -> _ -> DeparturePushObserver.noop())
                        .apply(window)
                        .await();

        assertThat(pushedTo).as("the copy q holds is pushed when q drains as the head").isNotEmpty();
        assertThat(pushedTo).as("q never pushes to itself").doesNotContain(CO_DRAINER);
    }

    /// #2684 round B, N09: the drain window's `halted` reaches the DHT window, so a node that already halted sends nothing.
    @Test
    @Timeout(20)
    void departurePush_haltedDrainWindow_sendsNothing() {
        var ring = ConsistentHashRing.<NodeId>consistentHashRing();
        RING_MEMBERS.forEach(ring::addNode);
        var key = keyHeldByBoth(ring);
        var pushedTo = new CopyOnWriteArrayList<NodeId>();
        var node = DHTNode.dhtNode(SELF, memoryStorageEngine(), ring, CONFIG);
        var rebalancer = DHTRebalancer.dhtRebalancer(node, recordingNetwork(pushedTo), CONFIG);
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, new SilentClusterNetwork());

        node.putLocal(key, "payload".getBytes(StandardCharsets.UTF_8)).await();
        collector.setMetricsProducerEligibility(_ -> true);
        collector.setPingAuthority(LEADER::equals, LEADER::equals);
        collector.onClusterSyncPing(drainPing(Set.of(SELF, CO_DRAINER)));

        var window = DrainWindow.drainWindow(Time.nanos() + TimeSpan.timeSpan(3).seconds().nanos(),
                                             Time.millis(),
                                             () -> true);
        DhtDeparturePush.dhtDeparturePush(rebalancer, collector, SELF, () -> _ -> DeparturePushObserver.noop())
                        .apply(window)
                        .await();

        assertThat(pushedTo).isEmpty();
    }

    /// #2684 round B, N08: the drain window's event floor reaches the DHT window. The legs deadline is 150 ms away, the floor 10 s:
    /// the at-risk event in flight for 3 s is awaited for the push's event wait (2 s), not abandoned at the legs deadline.
    @Test
    @Timeout(20)
    void departurePush_eventFloor_extendsTheEventWaitPastTheLegsDeadline() {
        var ring = ConsistentHashRing.<NodeId>consistentHashRing();
        List.of(SELF, CO_DRAINER).forEach(ring::addNode);
        var node = DHTNode.dhtNode(SELF, memoryStorageEngine(), ring, CONFIG);
        var rebalancer = DHTRebalancer.dhtRebalancer(node, recordingNetwork(new CopyOnWriteArrayList<>()), CONFIG);
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, new SilentClusterNetwork());
        var atRiskCalls = new AtomicInteger();

        node.putLocal("floor".getBytes(StandardCharsets.UTF_8), "payload".getBytes(StandardCharsets.UTF_8)).await();
        collector.setMetricsProducerEligibility(_ -> true);
        collector.setPingAuthority(LEADER::equals, LEADER::equals);
        collector.onClusterSyncPing(drainPing(Set.of(SELF, CO_DRAINER)));

        var started = Time.nanos();
        var window = DrainWindow.drainWindow(started + TimeSpan.timeSpan(10).seconds().nanos(),
                                             Time.millis(),
                                             () -> false)
                                .withDeadline(started + TimeSpan.timeSpan(150).millis().nanos());
        DhtDeparturePush.dhtDeparturePush(rebalancer, collector, SELF, () -> _ -> slowAtRisk(atRiskCalls))
                        .apply(window)
                        .await();

        assertThat(atRiskCalls.get()).as("control: the sole key was reported at risk").isEqualTo(1);
        assertThat(Time.nanos() - started).isGreaterThanOrEqualTo(TimeSpan.timeSpan(1_500).millis().nanos());
    }

    private static DeparturePushObserver slowAtRisk(AtomicInteger calls) {
        return new DeparturePushObserver() {
            @Override
            public void onIncomplete(int keysAtRisk, List<String> sampleKeys) {}

            @Override
            public Promise<Unit> onSoleCopyAtRisk(int count, List<String> sampleKeys) {
                calls.incrementAndGet();

                return Promise.promise(TimeSpan.timeSpan(3).seconds(), Result::unitResult);
            }
        };
    }

    /// #2684 round B, N06/N14: the report-to-outcome mapping. Sole-copy keys unconfirmed, or an inventory never enumerated, is data at
    /// risk; replicated keys unconfirmed are repaired from their survivor and are not.
    @Test
    void outcome_soleCopyKeysUnconfirmed_isCompletedWithDataAtRisk() {
        assertThat(DhtDeparturePush.outcome(DeparturePushReport.departurePushReport(1, 0))).isEqualTo(DepartureOutcome.COMPLETED_WITH_DATA_AT_RISK);
    }

    @Test
    void outcome_inventoryNotEnumerated_isCompletedWithDataAtRisk() {
        assertThat(DhtDeparturePush.outcome(DeparturePushReport.NOT_ENUMERATED)).isEqualTo(DepartureOutcome.COMPLETED_WITH_DATA_AT_RISK);
    }

    @Test
    void outcome_onlyReplicatedKeysUnconfirmed_isCompleted() {
        assertThat(DhtDeparturePush.outcome(DeparturePushReport.departurePushReport(0, 3))).isEqualTo(DepartureOutcome.COMPLETED);
    }

    @Test
    void outcome_nothingAtRisk_isCompleted() {
        assertThat(DhtDeparturePush.outcome(DeparturePushReport.COMPLETE)).isEqualTo(DepartureOutcome.COMPLETED);
    }

    /// #1818 round 3, the receiving side: a departure push is accepted from a node the leader's drain ping
    /// named, or that this node's membership saw enter DEPARTING — and from no one else.
    @Test
    void departingSenders_areTheDrainSetAndTheMembershipDeparting_andNoOneElse() {
        var ring = ConsistentHashRing.<NodeId>consistentHashRing();
        RING_MEMBERS.forEach(ring::addNode);
        var node = DHTNode.dhtNode(SELF, memoryStorageEngine(), ring, CONFIG);
        var topology = DHTTopologyListener.dhtTopologyListener(node);
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, new SilentClusterNetwork());
        var membershipDeparting = new NodeId("node-3");
        var bystander = new NodeId("node-4");

        collector.setMetricsProducerEligibility(_ -> true);
        collector.setPingAuthority(LEADER::equals, LEADER::equals);

        var accepts = DhtDeparturePush.departingSenders(collector, topology, Set::of);

        assertThat(accepts.test(CO_DRAINER)).as("nothing commanded yet").isFalse();

        collector.onClusterSyncPing(drainPing(Set.of(CO_DRAINER)));
        topology.onNodeDeparting(membershipDeparting);

        assertThat(accepts.test(CO_DRAINER)).as("named by the leader's drain set").isTrue();
        assertThat(accepts.test(membershipDeparting)).as("seen entering DEPARTING").isTrue();
        assertThat(accepts.test(bystander)).isFalse();
    }

    /// #4457, the leader as receiver: it commands the drain, its membership withdraws it at the DEPARTING timeout, and the node that got the command
    /// late still pushes. The command stands, so the push is applied, also for a key the drainer is no replica of. The real ledger writer pins the
    /// drain and the real anti-entropy judges the push. Red when: the push check does not read the leader's own pinned drains.
    @Test
    void pushToTheLeader_afterItsWithdrawalOfACommandedDrain_isAccepted_forAKeyTheDrainerIsNoReplicaOf() {
        var ledger = new LedgerIssuerHarness();
        var ring = ConsistentHashRing.<NodeId>consistentHashRing();
        RING_MEMBERS.forEach(ring::addNode);
        var node = DHTNode.dhtNode(SELF, memoryStorageEngine(), ring, CONFIG);
        var topology = DHTTopologyListener.dhtTopologyListener(node);
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, new SilentClusterNetwork());
        var acks = new CopyOnWriteArrayList<DHTMessage.MigrationDataAck>();
        var antiEntropy = DHTAntiEntropy.dhtAntiEntropy(node,
                                                        AcceptingTransports.acceptingDht((_, message) -> recordAck(acks, message)),
                                                        DhtDeparturePush.departingSenders(collector, topology, ledger.registry::drainTargets));
        var key = keyOfSelfWithout(ring, CO_DRAINER);

        antiEntropy.onMigrationDataResponse(departurePush("before", key));
        await().untilAsserted(() -> assertThat(acks).as("control: no drain is commanded, the push is refused").extracting(DHTMessage.MigrationDataAck::applied).containsExactly(false));

        ledger.admitted(CO_DRAINER, 7L);
        assertThat(ledger.operatorAccept(CO_DRAINER).await(TimeSpan.timeSpan(30).seconds()).isSuccess()).as("instrument: the ACCEPT committed").isTrue();
        await().untilAsserted(() -> assertThat(ledger.registry.drainTargets()).as("instrument: the drain is commanded").containsExactly(CO_DRAINER));
        topology.onNodeDraining(CO_DRAINER);
        topology.onNodeRecovered(CO_DRAINER);

        antiEntropy.onMigrationDataResponse(departurePush("after", key));
        await().untilAsserted(() -> assertThat(acks).as("the push is applied and acknowledged").extracting(DHTMessage.MigrationDataAck::applied).containsExactly(false, true));
        assertThat(node.getLocal(key).await(TimeSpan.timeSpan(30).seconds()).unwrap().isPresent()).as("the leader holds the pushed copy").isTrue();
    }

    private static DHTMessage.MigrationDataResponse departurePush(String requestId, byte[] key) {
        var entry = new DHTMessage.KeyValue(key, "value".getBytes(StandardCharsets.UTF_8), writeVersionAt(100L), 0L, 0L, 0L);

        return new DHTMessage.MigrationDataResponse(requestId, CO_DRAINER, List.of(entry), true, List.of(CO_DRAINER));
    }

    private static WriteVersion writeVersionAt(long reading) {
        var writer = new NodeId("test-writer");

        return WriteVersion.writeVersion(new HlcTimestamp(reading, writer), writer);
    }

    private static void recordAck(List<DHTMessage.MigrationDataAck> acks, ProtocolMessage message) {
        if (message instanceof DHTMessage.MigrationDataAck ack) {
            acks.add(ack);
        }
    }

    private static byte[] keyOfSelfWithout(ConsistentHashRing<NodeId> ring, NodeId other) {
        return IntStream.range(0, 20_000)
                        .mapToObj(i -> ("withdrawn-" + i).getBytes(StandardCharsets.UTF_8))
                        .filter(candidate -> ring.nodesFor(candidate, 3).contains(SELF))
                        .filter(candidate -> !ring.nodesFor(candidate, 3).contains(other))
                        .findFirst()
                        .orElseThrow();
    }

    /// A key SELF holds whose slot, once SELF leaves, is taken by `next` (the first node of the ring walk that does not already hold the key).
    private static byte[] keyWhoseVacatedSlotGoesTo(ConsistentHashRing<NodeId> ring, NodeId next) {
        return IntStream.range(0, 20_000)
                        .mapToObj(i -> ("queued-" + i).getBytes(StandardCharsets.UTF_8))
                        .filter(candidate -> ring.nodesFor(candidate, 3).contains(SELF))
                        .filter(candidate -> !ring.nodesFor(candidate, 3).contains(next))
                        .filter(candidate -> ring.nodesFor(candidate, 3, id -> !id.equals(SELF)).contains(next))
                        .findFirst()
                        .orElseThrow();
    }

    private static byte[] keyHeldByBoth(ConsistentHashRing<NodeId> ring) {
        return IntStream.range(0, 20_000)
                        .mapToObj(i -> ("wiring-" + i).getBytes(StandardCharsets.UTF_8))
                        .filter(candidate -> ring.nodesFor(candidate, 3).containsAll(List.of(SELF, CO_DRAINER)))
                        .findFirst()
                        .orElseThrow();
    }

    /// Records each departure-push target. The pushes are never acked; the test reads the targets only.
    private static DHTNetwork recordingNetwork(List<NodeId> pushedTo) {
        return AcceptingTransports.acceptingDht((target, message) -> recordPush(pushedTo, target, message));
    }

    private static void recordPush(List<NodeId> pushedTo, NodeId target, ProtocolMessage message) {
        if (message instanceof DHTMessage.MigrationDataResponse) {
            pushedTo.add(target);
        }
    }

    private static ClusterSyncPing drainPing(Set<NodeId> drainNodes) {
        return new ClusterSyncPing(LEADER,
                                   Map.of(),
                                   0L,
                                   0L,
                                   0L,
                                   0L,
                                   Set.of(),
                                   drainNodes.stream().collect(java.util.stream.Collectors.toMap(node -> node, node -> 0L)),
                                   Map.of(),
                                   Set.of(),
                                   true,
                                   true);
    }

    private static final class SilentClusterNetwork implements ClusterNetwork {
        @Override
        public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message) {
            return Promise.success(new WriteOutcome.Sent(nodeId));
        }

        @Override
        public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message, TimeSpan offlineTtl) {
            return send(nodeId, message);
        }

        @Override
        public <M extends ProtocolMessage> Unit broadcast(M message) {
            return Unit.unit();
        }

        @Override
        public void connect(ConnectNode connectNode) {}

        @Override
        public void disconnect(DisconnectNode disconnectNode) {}

        @Override
        public void listNodes(ListConnectedNodes listConnectedNodes) {}

        @Override
        public void handleSend(Send send) {}

        @Override
        public void handleBroadcast(Broadcast broadcast) {}

        @Override
        public Promise<Unit> start() {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<Unit> stop() {
            return Promise.success(Unit.unit());
        }

        @Override
        public int connectedNodeCount() {
            return 0;
        }

        @Override
        public Set<NodeId> connectedPeers() {
            return Set.of();
        }

        @Override
        public Option<Server> server() {
            return Option.none();
        }
    }
}
