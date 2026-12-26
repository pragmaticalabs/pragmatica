package org.pragmatica.dht;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.function.Predicate;
import java.util.stream.IntStream;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.DHTMessage.Readiness;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DhtClientCluster.CONFIG;
import static org.pragmatica.dht.DhtClientCluster.bytes;
import static org.pragmatica.dht.TestVersions.writeVersionAt;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;
import static org.assertj.core.api.Assertions.assertThat;


/// A node that does not own the key by its own ring answers a get or an exists as a replica catching up, with the entry it holds
/// (#4457). A reader whose ring is older still asks it as a replica; writes no longer reach it, so neither its "absent" nor its
/// old entry may count toward the read quorum.
@Timeout(60)
class DHTNonOwnerReadTest {
    private static final NodeId SELF = new NodeId("node-0");
    private static final NodeId JOINER = new NodeId("node-5");

    @Test
    void nonOwner_answersCatchingUp_withTheEntryItHolds() {
        var ring = ringOf(5);
        var node = dhtNode(SELF, memoryStorageEngine(), ring, CONFIG);
        var key = keyWhere(candidate -> !owns(ring, candidate));

        node.putLocalVersioned(key, bytes("stray"), writeVersionAt(7L)).await();
        var get = getFrom(node, key);

        assertThat(get.readiness()).isEqualTo(Readiness.CATCHING_UP);
        assertThat(get.value().map(value -> new String(value, StandardCharsets.UTF_8))).as("the fallback probe needs the entry")
                  .isEqualTo(Option.some("stray"));
        assertThat(get.version()).isEqualTo(writeVersionAt(7L));
        var exists = existsFrom(node, key);

        assertThat(exists.readiness()).isEqualTo(Readiness.CATCHING_UP);
        assertThat(exists.exists()).isTrue();
    }

    @Test
    void owner_answersServing() {
        var ring = ringOf(5);
        var node = dhtNode(SELF, memoryStorageEngine(), ring, CONFIG);
        var key = keyWhere(candidate -> owns(ring, candidate));

        assertThat(getFrom(node, key).readiness()).isEqualTo(Readiness.SERVING);
        assertThat(existsFrom(node, key).readiness()).isEqualTo(Readiness.SERVING);
    }

    /// The configured factor of full replication is 0, which would make every node a non-owner of everything.
    @Test
    void fullReplication_everyNodeOwnsEveryKey() {
        var ring = ringOf(5);
        var node = dhtNode(SELF, memoryStorageEngine(), ring, DHTConfig.FULL);
        var key = keyWhere(candidate -> !owns(ring, candidate));

        assertThat(getFrom(node, key).readiness()).isEqualTo(Readiness.SERVING);
        assertThat(existsFrom(node, key).readiness()).isEqualTo(Readiness.SERVING);
    }

    /// The ring already names this node an owner while the change is still being applied, and the gained partitions are marked
    /// catching up only afterwards: a read in between must not find it serving.
    @Test
    void ownerByARingChangeInProgress_answersCatchingUp_beforeTheGainedPartitionsAreMarked() {
        var full = ringOf(5);
        var leaving = new NodeId("node-4");
        var without = ringOf(4);
        var key = keyWhere(candidate -> !owns(full, candidate) && owns(without, candidate));
        var node = dhtNode(SELF, memoryStorageEngine(), full, CONFIG);
        var during = new ArrayList<Readiness>();

        node.changeRing(ring -> {
            ring.removeNode(leaving);
            during.add(getFrom(node, key).readiness());
            during.add(existsFrom(node, key).readiness());
        });
        assertThat(during).containsExactly(Readiness.CATCHING_UP, Readiness.CATCHING_UP);
        assertThat(getFrom(node, key).readiness()).as("gained, not filled yet").isEqualTo(Readiness.CATCHING_UP);
    }

    @Test
    void ownerBeforeAndAfterARingChange_servesAgainOnceItIsApplied() {
        var ring = ringOf(5);
        var without = ringOf(4);
        var key = keyWhere(candidate -> owns(ring, candidate) && owns(without, candidate));
        var node = dhtNode(SELF, memoryStorageEngine(), ring, CONFIG);

        node.changeRing(changed -> changed.removeNode(new NodeId("node-4")));
        assertThat(getFrom(node, key).readiness()).isEqualTo(Readiness.SERVING);
    }

    /// The reader has not heard of the join. The displaced replica knows it is none any more and holds nothing; one replica missed
    /// the write, the one that has the value is silent. Two empty answers would be a false "absent".
    @Test
    void readerWithAnOlderRing_displacedReplicaAndOneThatMissedTheWrite_isNotAbsent() {
        var cluster = DhtClientCluster.of(5);
        var key = cluster.keyGainedBy(JOINER, "displaced");
        var before = cluster.replicasOf(key);
        var after = ringOf(6).nodesFor(key, 3);
        var displaced = Option.from(before.stream().filter(id -> !after.contains(id)).findFirst()).unwrap();
        var holder = Option.from(before.stream().filter(after::contains).findFirst()).unwrap();
        var client = cluster.member(cluster.readerOutside(before)).client();

        cluster.seedOnly(holder, key);
        cluster.silence(holder);
        cluster.member(displaced).node().changeRing(ring -> ring.addNode(JOINER));
        var get = client.get(key).await();
        var exists = client.exists(key).await();

        assertThat(get.isFailure()).as("get: %s", get).isTrue();
        assertThat(exists.isFailure()).as("exists: %s", exists).isTrue();
    }

    private static DHTMessage.GetResponse getFrom(DHTNode node, byte[] key) {
        Promise<DHTMessage.GetResponse> answer = Promise.promise();

        node.handleGetRequest(new DHTMessage.GetRequest("get", JOINER, key), answer::succeed);

        return answer.await()
                     .unwrap();
    }

    private static DHTMessage.ExistsResponse existsFrom(DHTNode node, byte[] key) {
        Promise<DHTMessage.ExistsResponse> answer = Promise.promise();

        node.handleExistsRequest(new DHTMessage.ExistsRequest("exists", JOINER, key), answer::succeed);

        return answer.await()
                     .unwrap();
    }

    private static boolean owns(ConsistentHashRing<NodeId> ring, byte[] key) {
        return ring.nodesFor(key, 3)
                   .contains(SELF);
    }

    private static byte[] keyWhere(Predicate<byte[]> wanted) {
        return Option.from(IntStream.range(0, 20_000).mapToObj(i -> bytes("owned-" + i)).filter(wanted).findFirst()).unwrap();
    }

    private static ConsistentHashRing<NodeId> ringOf(int size) {
        var ring = ConsistentHashRing.<NodeId> consistentHashRing();

        IntStream.range(0, size).mapToObj(i -> new NodeId("node-" + i)).forEach(ring::addNode);

        return ring;
    }
}
