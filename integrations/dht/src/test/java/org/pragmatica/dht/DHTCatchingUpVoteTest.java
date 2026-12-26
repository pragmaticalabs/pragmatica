package org.pragmatica.dht;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.dht.DHTMessage.Readiness;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DistributedDHTClient.distributedDHTClient;
import static org.pragmatica.dht.TestVersions.writeVersionAt;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// An answer from a replica that is catching up never counts toward the read quorum, also when it carries an entry: that entry
/// may be older than the last acknowledged write, and counting it breaks the overlap of the read and write quorums. The entry
/// itself is still compared with the others, so it can supply the newest value (#4457).
///
/// The reader is no replica of the key and every request it sends is held, so the test decides who answers what, in which order.
@Timeout(60)
class DHTCatchingUpVoteTest {
    private static final DHTConfig CONFIG = new DHTConfig(3, 2, 2, timeSpan(5).seconds());
    private static final byte[] KEY = bytes("voted-key");
    private static final long OLD = 1L;
    private static final long NEW = 2L;

    private final HeldNetwork network = new HeldNetwork();
    private List<NodeId> replicas;
    private NodeId substitute;
    private DHTNode reader;
    private DistributedDHTClient client;

    /// The reader is the outsider that stays one when the first replica leaves; `substitute` is the one that takes its place.
    @BeforeEach
    void setUp() {
        var ids = IntStream.range(0, 5).mapToObj(i -> new NodeId("node-" + i)).toList();
        var ring = ringOf(ids);

        replicas = ring.nodesFor(KEY, 3);
        substitute = Option.from(ringOf(ids.stream().filter(id -> !id.equals(replicas.getFirst())).toList()).nodesFor(KEY,
                                                                                                                      3)
                                       .stream()
                                       .filter(id -> !replicas.contains(id))
                                       .findFirst()).unwrap();
        var readerId = Option.from(ids.stream()
                                      .filter(id -> !replicas.contains(id) && !id.equals(substitute))
                                      .findFirst()).unwrap();

        reader = dhtNode(readerId, memoryStorageEngine(), ring, CONFIG);
        client = distributedDHTClient(reader, network, CONFIG);
    }

    @Test
    void get_oldEntryOfACatchingUpReplica_doesNotCompleteTheQuorum() {
        var read = client.get(KEY);

        answerGet(replicas.get(1), Readiness.CATCHING_UP, "old", OLD);
        answerGet(replicas.get(2), Readiness.SERVING, "old", OLD);
        answerGet(replicas.get(0), Readiness.SERVING, "new", NEW);
        assertThat(text(read.await())).isEqualTo("new");
    }

    @Test
    void exists_oldEntryOfACatchingUpReplica_doesNotCompleteTheQuorum() {
        var read = client.exists(KEY);

        answerExists(replicas.get(1), Readiness.CATCHING_UP, false, OLD);
        answerExists(replicas.get(2), Readiness.SERVING, false, OLD);
        answerExists(replicas.get(0), Readiness.SERVING, true, NEW);
        assertThat(read.await()).as("the key was removed, and two serving replicas had to answer")
                  .isEqualTo(Result.success(false));
    }

    @Test
    void get_newestEntryOfACatchingUpReplica_isTheAnswer() {
        var read = client.get(KEY);

        answerGet(replicas.get(0), Readiness.CATCHING_UP, "new", NEW);
        answerGet(replicas.get(1), Readiness.SERVING, "old", OLD);
        answerGet(replicas.get(2), Readiness.SERVING, "old", OLD);
        assertThat(text(read.await())).isEqualTo("new");
    }

    @Test
    void exists_newestTombstoneOfACatchingUpReplica_isTheAnswer() {
        var read = client.exists(KEY);

        answerExists(replicas.get(0), Readiness.CATCHING_UP, true, NEW);
        answerExists(replicas.get(1), Readiness.SERVING, false, OLD);
        answerExists(replicas.get(2), Readiness.SERVING, false, OLD);
        assertThat(read.await()).isEqualTo(Result.success(false));
    }

    @Test
    void get_twoCatchingUpReplicasWithEntries_isRefusedAsNotCaughtUp() {
        var read = client.get(KEY);

        answerGet(replicas.get(0), Readiness.CATCHING_UP, "old", OLD);
        answerGet(replicas.get(1), Readiness.CATCHING_UP, "old", OLD);
        assertNotCaughtUp(read.await());
    }

    @Test
    void exists_twoCatchingUpReplicasWithEntries_isRefusedAsNotCaughtUp() {
        var read = client.exists(KEY);

        answerExists(replicas.get(0), Readiness.CATCHING_UP, false, OLD);
        answerExists(replicas.get(1), Readiness.CATCHING_UP, false, OLD);
        assertNotCaughtUp(read.await());
    }

    /// The first replica leaves the ring before it answers and the read asks its substitute, which has only begun to catch up.
    @Test
    void get_oldEntryOfACatchingUpSubstitute_doesNotCompleteTheQuorum() {
        var read = client.get(KEY);

        answerGet(replicas.get(1), Readiness.SERVING, "old", OLD);
        reader.changeRing(ring -> ring.removeNode(replicas.getFirst()));
        answerGet(substitute, Readiness.CATCHING_UP, "old", OLD);
        answerGet(replicas.get(2), Readiness.SERVING, "new", NEW);
        assertThat(text(read.await())).isEqualTo("new");
    }

    @Test
    void get_newestEntryOfACatchingUpSubstitute_isTheAnswer() {
        var read = client.get(KEY);

        answerGet(replicas.get(1), Readiness.SERVING, "old", OLD);
        reader.changeRing(ring -> ring.removeNode(replicas.getFirst()));
        answerGet(substitute, Readiness.CATCHING_UP, "new", NEW);
        answerGet(replicas.get(2), Readiness.SERVING, "old", OLD);
        assertThat(text(read.await())).isEqualTo("new");
    }

    /// No replica holds the key; the fallback probe asks the nodes outside the replica set, and the one that holds a copy is
    /// catching up. The probe looks for a stranded copy and takes it whatever the holder's readiness.
    @Test
    void get_copyOfACatchingUpNodeOutsideTheReplicaSet_isFoundByTheProbe() {
        var read = client.get(KEY);

        replicas.forEach(this::answerAbsent);
        answerGet(substitute, Readiness.CATCHING_UP, "stranded", OLD);
        assertThat(text(read.await())).isEqualTo("stranded");
    }

    private void answerGet(NodeId from, Readiness readiness, String value, long version) {
        client.onGetResponse(new DHTMessage.GetResponse(network.correlationOf(from),
                                                        from,
                                                        Option.some(bytes(value)),
                                                        readiness,
                                                        false,
                                                        writeVersionAt(version),
                                                        0L,
                                                        0L,
                                                        0L));
    }

    private void answerAbsent(NodeId from) {
        client.onGetResponse(new DHTMessage.GetResponse(network.correlationOf(from),
                                                        from,
                                                        Option.none(),
                                                        Readiness.SERVING));
    }

    private void answerExists(NodeId from, Readiness readiness, boolean tombstone, long version) {
        client.onExistsResponse(new DHTMessage.ExistsResponse(network.correlationOf(from),
                                                              from,
                                                              !tombstone,
                                                              readiness,
                                                              tombstone,
                                                              writeVersionAt(version),
                                                              0L,
                                                              0L,
                                                              0L));
    }

    private static void assertNotCaughtUp(Result<?> outcome) {
        outcome.onSuccess(value -> org.junit.jupiter.api.Assertions.fail("answered " + value))
               .onFailure(cause -> assertThat(cause).isInstanceOf(DHTError.NotCaughtUp.class));
    }

    private static String text(Result<Option<byte[]>> outcome) {
        return outcome.fold(cause -> "failed: " + cause.message(),
                            found -> found.map(value -> new String(value, StandardCharsets.UTF_8))
                                          .or("absent"));
    }

    private static ConsistentHashRing<NodeId> ringOf(List<NodeId> ids) {
        var ring = ConsistentHashRing.<NodeId> consistentHashRing();

        ids.forEach(ring::addNode);

        return ring;
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /// Delivers nothing and remembers the correlation id of the read sent to each node.
    private static final class HeldNetwork implements DHTNetwork {
        private final Map<NodeId, Promise<String>> reads = new ConcurrentHashMap<>();

        @Override
        public Promise<WriteOutcome> send(NodeId target, ProtocolMessage message) {
            switch (message) {
                case DHTMessage.GetRequest request -> readOf(target).succeed(request.requestId());
                case DHTMessage.ExistsRequest request -> readOf(target).succeed(request.requestId());
                default -> {}
            }

            return Promise.success(new WriteOutcome.Sent(target));
        }

        String correlationOf(NodeId target) {
            return readOf(target).await(timeSpan(4).seconds())
                         .or("never asked " + target.id());
        }

        private Promise<String> readOf(NodeId target) {
            return reads.computeIfAbsent(target, _ -> Promise.promise());
        }
    }
}
