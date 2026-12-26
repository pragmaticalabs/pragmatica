package org.pragmatica.dht;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Deadline;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DistributedDHTClient.distributedDHTClient;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// Every peer is disconnected, so each request frame waits in the transport's offline buffer until its expiry. Once the
/// operation that sent it has failed, the peer reconnecting must not deliver it.
class DistributedDHTClientOfflineExpiryTest {
    private static final NodeId LOCAL = new NodeId("local");
    private static final TimeSpan BUFFER_CAP = timeSpan(30).seconds();
    private static final TimeSpan OPERATION_TIMEOUT = timeSpan(300).millis();
    private static final DHTConfig CONFIG = new DHTConfig(3, 2, 2, OPERATION_TIMEOUT);
    private static final byte[] KEY = "offline-expiry".getBytes();
    private static final long SETTLE_MS = 50;
    private static final long REISSUE_AFTER_MS = 150;
    private static final long PHASE_ELAPSED_MS = 200;
    private static final DHTConfig LONG_CONFIG = new DHTConfig(3, 2, 2, timeSpan(3).seconds());
    private static final TimeSpan CALLER_BUDGET = timeSpan(400).millis();
    private static final long LATER_FRAMES_MS = 1_800;

    private final DisconnectedNetwork network = new DisconnectedNetwork();
    private final ConsistentHashRing<NodeId> ring = ringOf(3);
    private final DistributedDHTClient client = distributedDHTClient(dhtNode(LOCAL, memoryStorageEngine(), ring, CONFIG),
                                                                    network,
                                                                    CONFIG);

    @Test
    void get_leavesNothingToDeliver_onceTheOperationFailed() {
        assertNothingDelivered(client.get(KEY));
    }

    @Test
    void put_leavesNothingToDeliver_onceTheOperationFailed() {
        assertNothingDelivered(client.put(KEY, new byte[]{1}));
    }

    @Test
    void remove_leavesNothingToDeliver_onceTheOperationFailed() {
        assertNothingDelivered(client.remove(KEY));
    }

    @Test
    void exists_leavesNothingToDeliver_onceTheOperationFailed() {
        assertNothingDelivered(client.exists(KEY));
    }

    @Test
    void getContentAddressed_leavesNothingToDeliver_onceTheOperationFailed() {
        assertNothingDelivered(client.getContentAddressed(KEY, new byte[32]));
    }

    @Test
    void existsContentAddressed_leavesNothingToDeliver_onceTheOperationFailed() {
        assertNothingDelivered(client.existsContentAddressed(KEY, new byte[32]));
    }

    /// The quorum read behind a verified read, and the bounded probe after it, start after part of the operation is spent.
    @Test
    void verifiedReadFallbackProbe_leavesNothingToDeliver_onceTheOperationFailed() {
        ring.addNode(new NodeId("replica-4"));
        var operation = client.getContentAddressed(KEY, new byte[32]);

        pause(PHASE_ELAPSED_MS);
        var quorumReads = sentGets();

        assertThat(quorumReads).as("control: the quorum read is out").hasSize(3);
        quorumReads.forEach(frame -> answerWithNothing(client, frame));
        assertThat(sentGets()).as("control: the fallback probe is out").hasSize(4);
        assertNothingDelivered(operation);
    }

    private List<Buffered> sentGets() {
        return network.sent()
                      .stream()
                      .filter(frame -> frame.message() instanceof DHTMessage.GetRequest)
                      .toList();
    }

    private static void answerWithNothing(DistributedDHTClient reader, Buffered frame) {
        reader.onGetResponse(new DHTMessage.GetResponse(((DHTMessage.GetRequest) frame.message()).requestId(),
                                                        frame.target(),
                                                        none(),
                                                        DHTMessage.Readiness.SERVING));
    }

    /// A read re-issued to a replacement part-way through has only the rest of the operation to wait, and so has its frame.
    @Test
    void reissuedRead_leavesNothingToDeliver_onceTheOperationFailed() {
        ring.addNode(new NodeId("replica-4"));
        var operation = client.get(KEY);
        var first = network.sent().getFirst().target();

        pause(REISSUE_AFTER_MS);
        ring.removeNode(first);

        assertThat(network.sent()).as("control: the departure dispatched a replacement read").hasSize(4);
        assertNothingDelivered(operation);
    }

    /// A caller with less time left than the operation timeout stops waiting sooner, and its frames expire with it.
    @Test
    void put_boundsTheFrameByTheCallersDeadline() {
        var callerBudget = timeSpan(40).millis();
        var op = Deadline.runWith(Deadline.startingNow(callerBudget), () -> client.put(KEY, new byte[]{1}));

        assertThat(network.longestTtlNanos()).as("longest time a frame may wait for its peer")
                                             .isLessThanOrEqualTo(callerBudget.nanos());
        op.await(timeSpan(5).seconds());
    }

    /// The frames below are sent from callbacks, where the caller's deadline is no longer bound: the fallback probe of a
    /// plain read, a reissued read, and the hedges and quorum read of a content-addressed read.
    @Test
    void fallbackProbe_boundsTheFrameByTheCallersDeadline() {
        ring.addNode(new NodeId("replica-4"));
        var longClient = longClient();

        Deadline.runWith(Deadline.startingNow(CALLER_BUDGET), () -> longClient.get(KEY));
        sentGets().forEach(frame -> answerWithNothing(longClient, frame));
        pause(SETTLE_MS);

        assertThat(sentGets()).as("control: the fallback probe is out").hasSize(4);
        assertEveryFrameWithinTheCallersBudget();
    }

    @Test
    void reissuedRead_boundsTheFrameByTheCallersDeadline() {
        ring.addNode(new NodeId("replica-4"));
        var longClient = longClient();

        Deadline.runWith(Deadline.startingNow(CALLER_BUDGET), () -> longClient.get(KEY));
        ring.removeNode(network.sent().getFirst().target());

        assertThat(network.sent()).as("control: the departure dispatched a replacement read").hasSize(4);
        assertEveryFrameWithinTheCallersBudget();
    }

    @Test
    void verifiedReadLaterFrames_boundTheFrameByTheCallersDeadline() {
        var longClient = longClient();

        Deadline.runWith(Deadline.startingNow(CALLER_BUDGET),
                         () -> longClient.getContentAddressed(KEY, new byte[32]));
        pause(LATER_FRAMES_MS);

        assertThat(sentGets()).as("control: the quorum read behind the verified read is out").isNotEmpty();
        assertEveryFrameWithinTheCallersBudget();
    }

    private DistributedDHTClient longClient() {
        return distributedDHTClient(dhtNode(LOCAL, memoryStorageEngine(), ring, LONG_CONFIG), network, LONG_CONFIG);
    }

    private void assertEveryFrameWithinTheCallersBudget() {
        assertThat(network.longestTtlNanos()).as("longest time a frame may wait for its peer")
                                             .isLessThanOrEqualTo(CALLER_BUDGET.nanos());
    }

    private <T> void assertNothingDelivered(Promise<T> operation) {
        var outcome = operation.await(timeSpan(5).seconds());

        assertThat(outcome.isFailure()).as("control: an operation with every peer disconnected fails").isTrue();
        assertThat(network.sent()).as("control: the operation sent request frames").isNotEmpty();
        pause(SETTLE_MS);

        assertThat(network.deliveredOnReconnect()).as("frames delivered after the caller stopped waiting")
                                                  .isEmpty();
    }

    private static void pause(long millis) {
        Promise.<Long> promise().timeout(timeSpan(millis).millis()).await();
    }

    private static ConsistentHashRing<NodeId> ringOf(int replicas) {
        var ring = ConsistentHashRing.<NodeId> consistentHashRing();

        for (var i = 1; i <= replicas; i++) {
            ring.addNode(new NodeId("replica-" + i));
        }

        return ring;
    }

    private record Buffered(NodeId target, ProtocolMessage message, long ttlNanos, long expiryNanos) {}

    /// Holds each frame as the cluster transport does for a disconnected peer: reported sent, kept until the caller's TTL or the
    /// buffer cap, whichever is shorter.
    private static final class DisconnectedNetwork implements DHTNetwork {
        private final CopyOnWriteArrayList<Buffered> buffer = new CopyOnWriteArrayList<>();

        @Override
        public Promise<WriteOutcome> send(NodeId target, ProtocolMessage message) {
            return send(target, message, BUFFER_CAP);
        }

        @Override
        public Promise<WriteOutcome> send(NodeId target, ProtocolMessage message, TimeSpan offlineTtl) {
            var ttlNanos = Math.min(offlineTtl.nanos(), BUFFER_CAP.nanos());

            buffer.add(new Buffered(target, message, ttlNanos, System.nanoTime() + ttlNanos));
            return Promise.success(new WriteOutcome.Sent(target));
        }

        List<Buffered> sent() {
            return List.copyOf(buffer);
        }

        long longestTtlNanos() {
            return buffer.stream().mapToLong(Buffered::ttlNanos).max().orElseThrow();
        }

        List<ProtocolMessage> deliveredOnReconnect() {
            var now = System.nanoTime();

            return buffer.stream()
                         .filter(frame -> frame.expiryNanos() - now > 0)
                         .map(Buffered::message)
                         .toList();
        }
    }
}
