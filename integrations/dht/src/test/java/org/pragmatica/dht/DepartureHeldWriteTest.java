package org.pragmatica.dht;

import static org.pragmatica.dht.TestVersions.writeVersionAt;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.dht.storage.HoldingEpochGate;
import org.pragmatica.lang.utils.Time;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.AcceptingNetwork.accepting;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DHTRebalancer.dhtRebalancer;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #3256: a write the leaving node admitted before its departure push started, and still running then, is in the push's first
/// inventory: the push pages the key. The cluster keeps one copy per key, so the leaving node holds the only one.
class DepartureHeldWriteTest {
    private static final DHTConfig CONFIG = new DHTConfig(1, 1, 1, timeSpan(1).seconds());
    private static final NodeId LEAVING = new NodeId("node-0");
    private static final NodeId STAYING = new NodeId("node-1");

    private final ConsistentHashRing<NodeId> ring = ConsistentHashRing.consistentHashRing();
    private final HoldingEpochGate gate = HoldingEpochGate.holdingEpochGate();
    private final CountDownLatch paged = new CountDownLatch(1);

    @Test
    @Timeout(30)
    void departure_writeStillRunning_isInTheFirstInventory() throws InterruptedException {
        ring.addNode(LEAVING);
        ring.addNode(STAYING);
        var key = keyOf(LEAVING);
        var node = dhtNode(LEAVING, memoryStorageEngine(gate), ring, CONFIG);
        var rebalancer = dhtRebalancer(node, accepting((target, message) -> notePage(key, target, message)), CONFIG);
        var writer = Thread.ofPlatform().start(() -> node.putLocalVersioned(key, key, writeVersionAt(1L)).await());
        gate.awaitWriteInside();
        var drain = Thread.ofPlatform().start(() -> depart(rebalancer));

        HoldingEpochGate.awaitParkedOrEnded(drain);
        gate.release();
        writer.join();
        drain.join();

        assertThat(paged.await(5, TimeUnit.SECONDS)).as("the held key is paged to the staying node").isTrue();
    }

    private static void depart(DHTRebalancer rebalancer) {
        rebalancer.pushOnDeparture(DepartureWindow.departureWindow(Time.nanos() + timeSpan(8).seconds().nanos()),
                                   DeparturePushes.tuningFor(timeSpan(500).millis()),
                                   () -> Set.of(LEAVING),
                                   (_, _) -> {});
    }

    private void notePage(byte[] key, NodeId target, ProtocolMessage message) {
        if (target.equals(STAYING) && message instanceof DHTMessage.MigrationDataResponse page
            && page.entries().stream().anyMatch(entry -> Arrays.equals(entry.key(), key))) {
            paged.countDown();
        }
    }

    private byte[] keyOf(NodeId owner) {
        return IntStream.range(0, 1000)
                        .mapToObj(i -> ("key-" + i).getBytes(StandardCharsets.UTF_8))
                        .filter(key -> ring.nodesFor(key, 1).contains(owner))
                        .findFirst()
                        .orElseThrow();
    }
}
