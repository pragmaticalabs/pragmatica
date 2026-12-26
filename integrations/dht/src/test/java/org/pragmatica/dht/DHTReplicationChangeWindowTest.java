package org.pragmatica.dht;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.DHTMessage.Readiness;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DhtClientCluster.bytes;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// While new replication factors are being applied, a node neither serves a partition it has just gained nor reads below the old
/// read quorum (#4457).
@Timeout(120)
class DHTReplicationChangeWindowTest {
    private static final NodeId SELF = new NodeId("node-0");
    private static final int ROUNDS = 200;

    @Test
    void gainedPartition_isNeverServing_whileTheFactorsAreApplied() throws InterruptedException {
        var ring = ringOf(7);
        var key = gainedKey(ring);
        var seen = 0;

        for (var round = 0; round < ROUNDS; round++) {
            var node = dhtNode(SELF, memoryStorageEngine(), ring, config(3, 2, 2));

            assertThat(node.readinessFor(key)).as("not an owner yet").isEqualTo(Readiness.CATCHING_UP);
            seen += roundsSeen(() -> node.readinessFor(key) == Readiness.SERVING,
                               () -> node.resolveReplication(config(5, 3, 3), 1L));
            assertThat(node.readinessFor(key)).as("gained, not filled yet").isEqualTo(Readiness.CATCHING_UP);
        }

        assertThat(seen).as("rounds of %d in which an empty new replica was seen SERVING", ROUNDS).isZero();
    }

    @Test
    void readQuorum_neverFallsBelowTheOldOne_whileTheFactorsAreApplied() throws InterruptedException {
        var ring = ringOf(7);
        var seen = 0;

        for (var round = 0; round < ROUNDS; round++) {
            var node = dhtNode(SELF, memoryStorageEngine(), ring, config(3, 2, 2));

            seen += roundsSeen(() -> node.config()
                                         .readQuorum() < 2,
                               () -> node.resolveReplication(config(3, 3, 1), 1L));
            assertThat(node.config().readQuorum()).as("held until settled").isEqualTo(2);
        }

        assertThat(seen).as("rounds of %d in which the read quorum was below the old one", ROUNDS).isZero();
    }

    /// 1 when `wrong` was true at any moment while `change` ran on this thread, else 0.
    private static int roundsSeen(BooleanSupplier wrong, Runnable change) throws InterruptedException {
        var stop = new AtomicBoolean();
        var reads = new AtomicInteger();
        var hit = new AtomicBoolean();
        var reader = Thread.ofPlatform().start(() -> {
            while (!stop.get()) {
                if (wrong.getAsBoolean()) {
                    hit.set(true);
                }

                reads.incrementAndGet();
            }
        });

        while (reads.get() == 0) {
            Thread.onSpinWait();
        }

        change.run();
        stop.set(true);
        reader.join();

        return hit.get()
               ? 1
               : 0;
    }

    private static DHTConfig config(int replicationFactor, int writeQuorum, int readQuorum) {
        return new DHTConfig(replicationFactor, writeQuorum, readQuorum, timeSpan(1).seconds());
    }

    private static byte[] gainedKey(ConsistentHashRing<NodeId> ring) {
        return Option.from(IntStream.range(0, 20_000)
                                    .mapToObj(i -> bytes("gained-" + i))
                                    .filter(key -> !ring.nodesFor(key, 3)
                                                        .contains(SELF) && ring.nodesFor(key, 5)
                                                                               .contains(SELF))
                                    .findFirst()).unwrap();
    }

    private static ConsistentHashRing<NodeId> ringOf(int size) {
        var ring = ConsistentHashRing.<NodeId> consistentHashRing();

        IntStream.range(0, size).mapToObj(i -> new NodeId("node-" + i)).forEach(ring::addNode);

        return ring;
    }
}
