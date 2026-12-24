package org.pragmatica.dht;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.DHTMessage.Readiness;
import org.pragmatica.lang.Promise;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.AcceptingNetwork.accepting;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DistributedDHTClient.distributedDHTClient;
import static org.pragmatica.dht.DurableDeleteCluster.bytes;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4457: a leaving node answers no read from its deadline on. The replica set may be served without it by then, so its old value,
/// or its "absent", must not count towards a quorum.
@Timeout(30)
class DHTClosedToReadsTest {
    private static final DHTConfig RF3 = new DHTConfig(3, 2, 2, timeSpan(2).seconds());
    private static final byte[] KEY = bytes("key");
    private static final byte[] VALUE = bytes("value");

    private static byte[] sha256(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    /// Every way a node answers a read, asked twice: once open, and once with the store read held while the deadline passes. The
    /// deadline was set beforehand and only the clock moves, as for a node that is paused and wakes late: nothing calls the node.
    @Nested
    class EveryAnswer {
        private static final NodeId SELF = new NodeId("node-0");
        private static final NodeId PEER = new NodeId("node-1");
        private static final long GRACE_MILLIS = 30_000;

        private final AtomicLong clock = new AtomicLong(1_000);
        private final HeldReadStorage store = new HeldReadStorage(memoryStorageEngine());
        private DHTNode node;
        private DistributedDHTClient client;
        private Partition partition;

        @BeforeEach
        void form() {
            var ring = ConsistentHashRing.<NodeId>consistentHashRing();

            ring.addNode(SELF);
            ring.addNode(PEER);
            ring.addNode(new NodeId("node-2"));
            node = dhtNode(SELF, store.engine(), ring, RF3);
            node.useMonotonicClock(clock::get);
            client = distributedDHTClient(node, accepting((_, _) -> {}), RF3);
            partition = ring.partitionFor(KEY);
            node.repair().noteSynced(partition.value(), PEER, clock.get());
            assertThat(node.putLocal(KEY, VALUE).await().isSuccess()).as("setup: stored").isTrue();
            node.closeToReadsAt(TimeUnit.MILLISECONDS.toNanos(clock.get() + GRACE_MILLIS));
        }

        @Test
        void getRequest() {
            Consumer<Consumer<DHTMessage.GetResponse>> request = answer -> node.handleGetRequest(new DHTMessage.GetRequest("r", PEER, KEY), answer);

            assertThat(open(request).value().unwrap()).as("control: open").isEqualTo(VALUE);
            assertRefused(closedMeanwhile(request));
        }

        @Test
        void existsRequest() {
            Consumer<Consumer<DHTMessage.ExistsResponse>> request = answer -> node.handleExistsRequest(new DHTMessage.ExistsRequest("r", PEER, KEY), answer);

            assertThat(open(request).exists()).as("control: open").isTrue();
            assertRefused(closedMeanwhile(request));
        }

        @Test
        void verifiedGetRequest() {
            Consumer<Consumer<DHTMessage>> request = answer -> node.handleVerifiedReadRequest(verified(false), answer);

            assertThat(((DHTMessage.GetResponse) open(request)).value().unwrap()).as("control: open").isEqualTo(VALUE);
            assertRefused((DHTMessage.GetResponse) closedMeanwhile(request));
        }

        @Test
        void verifiedExistsRequest() {
            Consumer<Consumer<DHTMessage>> request = answer -> node.handleVerifiedReadRequest(verified(true), answer);

            assertThat(((DHTMessage.ExistsResponse) open(request)).exists()).as("control: open").isTrue();
            assertRefused((DHTMessage.ExistsResponse) closedMeanwhile(request));
        }

        @Test
        void digestRequest() {
            Consumer<Consumer<DHTMessage.DigestResponse>> request =
                answer -> node.handleDigestRequest(new DHTMessage.DigestRequest("r", PEER, partition.value(), partition.value()), answer);

            assertThat(open(request).readiness()).as("control: open").isEqualTo(Readiness.SERVING);
            assertRefused(closedMeanwhile(request));
        }

        @Test
        void stampDigestRequest() {
            Consumer<Consumer<DHTMessage.DigestResponse>> request =
                answer -> node.handleStampDigestRequest(new DHTMessage.StampDigestRequest("r", PEER, partition.value()), answer);

            assertThat(open(request).readiness()).as("control: open").isEqualTo(Readiness.SERVING);
            assertRefused(closedMeanwhile(request));
        }

        @Test
        void migrationDataRequest() {
            Consumer<Consumer<DHTMessage.MigrationDataResponse>> request =
                answer -> node.handleMigrationDataRequest(new DHTMessage.MigrationDataRequest("r", PEER, partition.value(), partition.value()), answer);

            assertThat(open(request).entries()).as("control: open").hasSize(1);

            var refusal = closedMeanwhile(request);

            assertThat(refusal.refused()).isTrue();
            assertThat(refusal.entries()).isEmpty();
        }

        @Test
        void migrationPageRequest() {
            Consumer<Consumer<DHTMessage.MigrationPageResponse>> request =
                answer -> node.handleMigrationPageRequest(new DHTMessage.MigrationPageRequest("r", PEER, partition.value(), none(), 1 << 20), answer);

            assertThat(open(request).entries()).as("control: open").hasSize(1);

            var refusal = closedMeanwhile(request);

            assertThat(refusal.refused()).isTrue();
            assertThat(refusal.entries()).isEmpty();
        }

        @Test
        void localGet() {
            assertThat(node.getLocal(KEY).await().unwrap().isPresent()).as("control: open").isTrue();
            assertClosedToReads(closedMeanwhile(() -> node.getLocal(KEY)));
        }

        @Test
        void localExists() {
            assertThat(node.existsLocal(KEY).await().unwrap()).as("control: open").isTrue();
            assertClosedToReads(closedMeanwhile(() -> node.existsLocal(KEY)));
        }

        /// The node's own client asks its own store first and nobody else answers here: the bytes can only come from that store.
        @Test
        void ownClientsVerifiedRead() {
            assertThat(client.getContentAddressed(KEY, sha256(VALUE)).await().unwrap().unwrap()).as("control: open").isEqualTo(VALUE);

            var read = closedMeanwhile(() -> client.getContentAddressed(KEY, sha256(VALUE)));

            assertThat(read.await().or(none()).isPresent()).as("the closed node's own copy").isFalse();
        }

        @Test
        void beforeTheDeadline_theNodeStillAnswers() {
            clock.addAndGet(GRACE_MILLIS - 1);
            assertThat(node.closedToReads()).isFalse();
            assertThat(node.getLocal(KEY).await().isSuccess()).isTrue();
            clock.incrementAndGet();
            assertThat(node.closedToReads()).as("at the deadline").isTrue();
        }

        /// The push ended early, then the grace deadline of the same drain is set again: the node stays closed.
        @Test
        void anEarlierDeadlineWins_andALaterOneDoesNotReopen() {
            node.closeToReadsAt(TimeUnit.MILLISECONDS.toNanos(clock.get()));
            assertThat(node.closedToReads()).isTrue();
            node.closeToReadsAt(TimeUnit.MILLISECONDS.toNanos(clock.get() + GRACE_MILLIS));
            assertThat(node.closedToReads()).isTrue();
        }

        private DHTMessage.VerifiedReadRequest verified(boolean existsOnly) {
            return new DHTMessage.VerifiedReadRequest("r", PEER, KEY, sha256(VALUE), existsOnly);
        }

        private <T> T open(Consumer<Consumer<T>> request) {
            return answered(request).await().unwrap();
        }

        private <T> T closedMeanwhile(Consumer<Consumer<T>> request) {
            return closedMeanwhile(() -> answered(request)).await().unwrap();
        }

        private <T> Promise<T> closedMeanwhile(Supplier<Promise<T>> read) {
            store.hold();

            var answer = read.get();

            assertThat(answer.isResolved()).as("instrument: the store read is pending").isFalse();
            clock.addAndGet(GRACE_MILLIS);
            store.release();

            return answer;
        }

        private static <T> Promise<T> answered(Consumer<Consumer<T>> request) {
            var answer = Promise.<T>promise();

            request.accept(answer::succeed);

            return answer;
        }

        private static void assertRefused(DHTMessage.GetResponse answer) {
            assertThat(answer.readiness()).isEqualTo(Readiness.CATCHING_UP);
            assertThat(answer.value().isPresent()).as("a value would vote whatever the readiness").isFalse();
            assertThat(answer.tombstone()).isFalse();
        }

        private static void assertRefused(DHTMessage.ExistsResponse answer) {
            assertThat(answer.readiness()).isEqualTo(Readiness.CATCHING_UP);
            assertThat(answer.exists()).isFalse();
            assertThat(answer.tombstone()).isFalse();
        }

        private static void assertRefused(DHTMessage.DigestResponse answer) {
            assertThat(answer.readiness()).isEqualTo(Readiness.UNKNOWN);
            assertThat(answer.digest()).isEmpty();
        }

        private static void assertClosedToReads(Promise<?> read) {
            var outcome = read.await();

            assertThat(outcome.isFailure()).as("a closed node's local read: %s", outcome).isTrue();
            outcome.onFailure(cause -> assertThat(cause).isInstanceOf(DHTError.StorageClosedToReads.class));
        }
    }

    /// Reads through a client, three replicas, two answers needed.
    @Nested
    class QuorumRead {
        private final DurableDeleteCluster cluster = new DurableDeleteCluster(4, RF3);
        private final NodeId first = cluster.replicasOf(KEY).get(0);
        private final NodeId second = cluster.replicasOf(KEY).get(1);
        private final NodeId outside = cluster.members().stream()
                                              .map(DurableDeleteCluster.Member::id)
                                              .filter(id -> !cluster.replicasOf(KEY).contains(id))
                                              .findFirst()
                                              .orElseThrow();

        @BeforeEach
        void store() {
            assertThat(client(outside).put(KEY, VALUE).await().isSuccess()).as("setup: acknowledged").isTrue();
        }

        @Test
        void oneReplicaClosed_theOtherTwoAnswer() {
            close(first);

            assertThat(client(outside).get(KEY).await().unwrap().unwrap()).isEqualTo(VALUE);
            assertThat(client(first).get(KEY).await().unwrap().unwrap()).as("through the closed node itself").isEqualTo(VALUE);
        }

        @Test
        void twoReplicasClosed_theReadFailsAndIsNeverAbsent() {
            close(first);
            close(second);

            assertNotCaughtUp(client(outside).get(KEY));
            assertNotCaughtUp(client(outside).exists(KEY));
        }

        /// One of the two closed replicas is the reader itself: its own slot is refused like a peer's.
        @Test
        void twoReplicasClosed_theReadOfAClosedNodesOwnClientFails() {
            close(first);
            close(second);

            assertNotCaughtUp(client(first).get(KEY));
            assertNotCaughtUp(client(first).exists(KEY));
        }

        private void close(NodeId id) {
            cluster.member(id).node().closeToReadsAt(TimeUnit.MILLISECONDS.toNanos(cluster.clock.get()));
        }

        private DistributedDHTClient client(NodeId id) {
            return cluster.member(id).client();
        }

        private static void assertNotCaughtUp(Promise<?> read) {
            var outcome = read.await();

            assertThat(outcome.isFailure()).as("the read must not succeed: %s", outcome).isTrue();
            outcome.onFailure(cause -> assertThat(cause).isInstanceOf(DHTError.NotCaughtUp.class));
        }
    }
}
