package org.pragmatica.dht;

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.dht.version.WriteVersion;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Option;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DistributedDHTClient.distributedDHTClient;
import static org.pragmatica.dht.DurableDeleteCluster.bytes;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// Two replicas answer one read with entries whose clock readings are equal and whose writers differ (#4617). Invariant: the
/// read returns the write that is greater in the version order, whichever answer arrives first. The reader holds no copy, and
/// the test hands it the answers one by one. RF3 / R2.
class ReadOrderEqualReadingsTest {
    private static final DHTConfig CONFIG = new DHTConfig(3, 2, 2, timeSpan(5).seconds());
    private static final byte[] KEY = bytes("read-order-4617");
    private static final long READING = HlcTimestamp.pack(1_700_000_000_000L, 0);
    private static final NodeId SMALLER_WRITER = new NodeId("a-writer");
    private static final NodeId GREATER_WRITER = new NodeId("z-writer");

    private final Map<NodeId, String> requestIds = new ConcurrentHashMap<>();
    private final ConsistentHashRing<NodeId> ring = ring();
    private final List<NodeId> replicas = ring.nodesFor(KEY, 3);
    private final DistributedDHTClient reader = reader();

    @Test
    void get_greaterWriteAnswersLast_returnsIt() {
        assertGreaterWriteWins(SMALLER_WRITER, GREATER_WRITER);
    }

    @Test
    void get_greaterWriteAnswersFirst_returnsIt() {
        assertGreaterWriteWins(GREATER_WRITER, SMALLER_WRITER);
    }

    private void assertGreaterWriteWins(NodeId firstWriter, NodeId secondWriter) {
        var read = reader.get(KEY);

        assertThat(requestIds.keySet()).as("arming: every replica was asked").containsExactlyInAnyOrderElementsOf(replicas);
        reader.onGetResponse(answer(replicas.get(0), firstWriter));
        assertThat(read.isResolved()).as("arming: one answer does not decide the read").isFalse();
        reader.onGetResponse(answer(replicas.get(1), secondWriter));

        assertThat(read.await().unwrap().map(value -> new String(value, StandardCharsets.UTF_8)))
            .as("the write of the greater writer").isEqualTo(Option.some(GREATER_WRITER.id()));
    }

    /// The value names its writer.
    private DHTMessage.GetResponse answer(NodeId replica, NodeId writer) {
        return new DHTMessage.GetResponse(requestIds.get(replica),
                                          replica,
                                          Option.some(bytes(writer.id())),
                                          DHTMessage.Readiness.SERVING,
                                          false,
                                          WriteVersion.writeVersion(new HlcTimestamp(READING, writer), writer),
                                          0L,
                                          1L,
                                          1L);
    }

    private DistributedDHTClient reader() {
        var id = ring.nodes().stream().filter(node -> !replicas.contains(node)).findFirst().orElseThrow();

        return distributedDHTClient(dhtNode(id, memoryStorageEngine(), ring, CONFIG),
                                    AcceptingNetwork.accepting(this::recordRequest),
                                    CONFIG);
    }

    private void recordRequest(NodeId target, ProtocolMessage message) {
        if (message instanceof DHTMessage.GetRequest request) {
            requestIds.put(target, request.requestId());
        }
    }

    private static ConsistentHashRing<NodeId> ring() {
        var ring = ConsistentHashRing.<NodeId> consistentHashRing();

        List.of("n1", "n2", "n3", "n4").forEach(id -> ring.addNode(new NodeId(id)));

        return ring;
    }
}
