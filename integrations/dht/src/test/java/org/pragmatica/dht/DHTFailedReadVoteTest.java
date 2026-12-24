package org.pragmatica.dht;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.DHTMessage.Readiness;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DurableDeleteCluster.bytes;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// A replica that could not read its store knows nothing of the key: its answer must not count as "absent" (#4457). Two such votes
/// would make an acknowledged value unfindable while its replicas are all up.
@Timeout(30)
class DHTFailedReadVoteTest {
    private static final NodeId SELF = new NodeId("node-0");
    private static final NodeId PEER = new NodeId("node-1");
    private static final byte[] KEY = bytes("key");

    private final HeldReadStorage store = new HeldReadStorage(memoryStorageEngine());
    private final DHTNode node = node();

    private DHTNode node() {
        var ring = ConsistentHashRing.<NodeId>consistentHashRing();

        ring.addNode(SELF);
        ring.addNode(PEER);

        return dhtNode(SELF, store.engine(), ring, new DHTConfig(2, 1, 1, timeSpan(2).seconds()));
    }

    @Test
    void getRequest_theStoreFails_theAnswerDoesNotVoteAbsent() {
        assertThat(get().readiness()).as("control: an empty store that can be read votes absent").isEqualTo(Readiness.SERVING);

        store.failReads(Causes.cause("disk"));

        assertThat(get().readiness()).isEqualTo(Readiness.CATCHING_UP);
        assertThat(get().value().isPresent()).isFalse();
    }

    @Test
    void existsRequest_theStoreFails_theAnswerDoesNotVoteAbsent() {
        assertThat(exists().readiness()).as("control: an empty store that can be read votes absent").isEqualTo(Readiness.SERVING);

        store.failReads(Causes.cause("disk"));

        assertThat(exists().readiness()).isEqualTo(Readiness.CATCHING_UP);
        assertThat(exists().exists()).isFalse();
    }

    private DHTMessage.GetResponse get() {
        var answer = Promise.<DHTMessage.GetResponse>promise();

        node.handleGetRequest(new DHTMessage.GetRequest("r", PEER, KEY), answer::succeed);

        return answer.await().unwrap();
    }

    private DHTMessage.ExistsResponse exists() {
        var answer = Promise.<DHTMessage.ExistsResponse>promise();

        node.handleExistsRequest(new DHTMessage.ExistsRequest("r", PEER, KEY), answer::succeed);

        return answer.await().unwrap();
    }
}
