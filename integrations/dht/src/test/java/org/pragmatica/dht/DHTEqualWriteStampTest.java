package org.pragmatica.dht;

import static org.pragmatica.dht.TestVersions.readingOf;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.dht.storage.OwnerEpochGate;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.lang.Promise;
import org.pragmatica.testing.ControlledTime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DistributedDHTClient.distributedDHTClient;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// Two writers, R and A, write one key under one owner epoch with clocks that read the same millisecond, so their first
/// HLC stamps are equal (#4617). Each row asserts that premise before its invariant. RF3 / W2; replicas R, A and N.
class DHTEqualWriteStampTest {
    private static final DHTConfig CONFIG = new DHTConfig(3, 2, 2, timeSpan(500).millis());
    private static final long FROZEN_MILLIS = 1_700_000_000_000L;
    /// Longer than the evidence wait (operationTimeout / 10): each writer has applied its own slot.
    private static final long PAST_EVIDENCE_WAIT_MS = 60L;

    private static final long[] EPOCH = {0L, 1L, 1L};

    private static final long[] NEW_EPOCH = {0L, 2L, 2L};

    private static final NodeId A = new NodeId("a-writer");
    private static final NodeId R = new NodeId("r-writer");
    private static final NodeId N = new NodeId("n-replica");
    private static final List<NodeId> ALL = List.of(A, R, N);
    private static final byte[] KEY = "stamp-4617".getBytes(StandardCharsets.UTF_8);
    private static final byte[] WITNESS = "witness-4617".getBytes(StandardCharsets.UTF_8);

    @RegisterExtension
    final ControlledTime time = ControlledTime.controlledTime();

    /// Invariant: once every request is delivered, all replicas hold the same entry.
    @Test
    void putAgainstPut_equalStamps_everyReplicaEndsWithTheSameValue() {
        var outcome = concurrentWrites(0L, false);

        assertThat(outcome.otherStamp()).as("premise: the two stamps are equal").isEqualTo(outcome.xStamp());
        assertConverged(outcome);
    }

    /// Invariant: as above, the second write being a remove.
    @Test
    void putAgainstRemove_equalStamps_everyReplicaEndsWithTheSameEntry() {
        var outcome = concurrentWrites(0L, true);

        assertThat(outcome.otherStamp()).as("premise: the two stamps are equal").isEqualTo(outcome.xStamp());
        assertConverged(outcome);
    }

    /// Control: the same schedule with A's clock 3 ms ahead.
    @Test
    void putAgainstPut_stampsThreeMillisApart_everyReplicaEndsWithTheSameValue() {
        var outcome = concurrentWrites(3L, false);

        assertThat(outcome.otherStamp()).as("premise: W is stamped after X").isGreaterThan(outcome.xStamp());
        assertConverged(outcome);
    }

    /// Invariant: rolling back a FAILED write leaves the other writer's acknowledged X on at least W = 2 replicas.
    @Test
    void rollbackOfAFailedPut_equalStamps_keepsTheAcknowledgedValueOnAQuorum() {
        var outcome = fencedSecondWrite(0L, false);

        assertThat(outcome.otherStamp()).as("premise: the two stamps are equal").isEqualTo(outcome.xStamp());
        assertAcknowledgedValueOnQuorum(outcome);
    }

    /// Invariant: as above, the failed write being a remove.
    @Test
    void rollbackOfAFailedRemove_equalStamps_keepsTheAcknowledgedValueOnAQuorum() {
        var outcome = fencedSecondWrite(0L, true);

        assertThat(outcome.otherStamp()).as("premise: the two stamps are equal").isEqualTo(outcome.xStamp());
        assertAcknowledgedValueOnQuorum(outcome);
    }

    /// Control: the same failed put with A's clock 3 ms ahead.
    @Test
    void rollbackOfAFailedPut_stampsThreeMillisApart_keepsTheAcknowledgedValueOnAQuorum() {
        var outcome = fencedSecondWrite(3L, false);

        assertThat(outcome.otherStamp()).as("premise: W is stamped after X").isGreaterThan(outcome.xStamp());
        assertAcknowledgedValueOnQuorum(outcome);
    }

    /// Invariant: replicas holding different values under one version hold one value after anti-entropy and catch-up.
    @Test
    void repair_twoValuesUnderOneStamp_leavesEveryReplicaWithTheSameValue() {
        var cluster = partitionedWrites(0L);

        assertThat(readingOf(stored(cluster, "a", KEY).version())).as("premise: the two stamps are equal")
                  .isEqualTo(readingOf(stored(cluster, "r", KEY).version()));
        assertThat(values(cluster)).as("premise: the replicas differ").containsExactly("W", "X", "X");
        assertRepairConverges(cluster);
    }

    /// Control: the same partition and repair with A's clock 3 ms ahead.
    @Test
    void repair_stampsThreeMillisApart_leavesEveryReplicaWithTheSameValue() {
        var cluster = partitionedWrites(3L);

        assertThat(readingOf(stored(cluster, "a", KEY).version())).as("premise: W is stamped after X")
                  .isGreaterThan(readingOf(stored(cluster, "r", KEY).version()));
        assertThat(values(cluster)).as("premise: the replicas differ").containsExactly("W", "X", "W");
        assertRepairConverges(cluster);
    }

    /// R and A lose each other's messages: R puts X (on R and N), then A puts W (on A, and on N if it is newer). A second
    /// key that A misses shows later that the repair rounds reach A.
    private RepairCluster partitionedWrites(long aAheadMillis) {
        var cluster = new RepairCluster(CONFIG,
                                        id -> clock(id,
                                                    id.id().equals("a")
                                                    ? aAheadMillis
                                                    : 0L),
                                        "a",
                                        "r",
                                        "n");

        cluster.cut("r", "a");
        cluster.cut("a", "r");
        var x = cluster.member("r").client().put(KEY, "X".getBytes(StandardCharsets.UTF_8));

        time.advance(timeSpan(PAST_EVIDENCE_WAIT_MS).millis());
        var w = cluster.member("a").client().put(KEY, "W".getBytes(StandardCharsets.UTF_8));

        time.advance(timeSpan(PAST_EVIDENCE_WAIT_MS).millis());
        var witness = cluster.member("r").client().put(WITNESS, "Y".getBytes(StandardCharsets.UTF_8));

        time.advance(timeSpan(PAST_EVIDENCE_WAIT_MS).millis());
        assertThat(List.of(x, w, witness)).as("premise: every write is acknowledged")
                  .allMatch(write -> write.await(timeSpan(2).seconds())
                                          .isSuccess());

        return cluster;
    }

    private void assertRepairConverges(RepairCluster cluster) {
        cluster.cutLinks.clear();
        for (int round = 0; round < 3; round++) {
            cluster.members.values().forEach(DHTEqualWriteStampTest::repair);
            time.advance(timeSpan(PAST_EVIDENCE_WAIT_MS).millis());
        }

        assertThat(cluster.member("a").node().storage().entries().await().or(List.of())).as("premise: the repair rounds brought A the witness")
                  .anyMatch(entry -> Arrays.equals(entry.key(),
                                                   WITNESS));
        assertThat(values(cluster).stream().distinct()).as("values on a, r, n after repair: %s",
                                                           values(cluster))
                  .hasSize(1);
    }

    private static HlcClock clock(NodeId id, long aheadMillis) {
        return HlcClock.hlcClock(id, () -> FROZEN_MILLIS + aheadMillis, 500L);
    }

    private static void repair(RepairCluster.Member member) {
        member.antiEntropy().synchronizeNow();
        member.antiEntropy().catchUpNow();
    }

    private static List<String> values(RepairCluster cluster) {
        return List.of("a", "r", "n")
                   .stream()
                   .map(id -> new String(stored(cluster, id, KEY).value(),
                                         StandardCharsets.UTF_8))
                   .toList();
    }

    private static DHTMessage.KeyValue stored(RepairCluster cluster, String id, byte[] key) {
        return cluster.member(id)
                      .node()
                      .storage()
                      .entries()
                      .await()
                      .or(List.of())
                      .stream()
                      .filter(entry -> Arrays.equals(entry.key(),
                                                     key))
                      .findFirst()
                      .orElseThrow(() -> new AssertionError("arming: nothing stored on " + id));
    }

    private static void assertConverged(Outcome outcome) {
        assertThat(outcome.xAcked() && outcome.otherAcked()).as("premise: both writes are acknowledged").isTrue();
        assertThat(outcome.replicas().values().stream().distinct()).as("replicas after both acknowledged writes: %s",
                                                                       outcome.replicas())
                  .hasSize(1);
    }

    private static void assertAcknowledgedValueOnQuorum(Outcome outcome) {
        assertThat(outcome.xAcked()).as("premise: X is acknowledged").isTrue();
        assertThat(outcome.otherAcked()).as("premise: the second write fails").isFalse();
        assertThat(outcome.replicas().values().stream().filter("X"::equals)).as("replicas holding the acknowledged X: %s",
                                                                                outcome.replicas())
                  .hasSizeGreaterThanOrEqualTo(2);
    }

    private record Outcome(boolean xAcked,
                           boolean otherAcked,
                           long xStamp,
                           long otherStamp,
                           Map<String, String> replicas) {
        static Outcome outcome(boolean xAcked,
                               boolean otherAcked,
                               long xStamp,
                               long otherStamp,
                               Map<String, String> replicas) {
            return new Outcome(xAcked, otherAcked, xStamp, otherStamp, replicas);
        }
    }

    /// R puts X and A writes (W, or a remove) before either has heard of the other: each applies its own slot. N takes A's
    /// write and then R's, which decides both operations; only then do the writers get each other's request, because a
    /// replica with an undecided write of its own on the key refuses another writer's.
    private Outcome concurrentWrites(long aAheadMillis, boolean remove) {
        var cluster = new Cluster(aAheadMillis);

        cluster.holding = true;
        var x = cluster.put(R, "X");
        var other = remove
                    ? cluster.remove(A)
                    : cluster.put(A, "W");

        time.advance(timeSpan(PAST_EVIDENCE_WAIT_MS).millis());
        List.of(List.of(A, N),
                List.of(R, N),
                List.of(R, A),
                List.of(A, R))
            .forEach(link -> deliverHeld(cluster,
                                         link.getFirst(),
                                         link.getLast()));

        return outcome(cluster, x, other);
    }

    /// R's X reaches A and is acknowledged by R and A. R and N then learn of a newer owner epoch, so A's write under the
    /// old one is refused by both, fails, and is rolled back on A.
    private Outcome fencedSecondWrite(long aAheadMillis, boolean remove) {
        var cluster = new Cluster(aAheadMillis);

        cluster.holding = true;
        var x = cluster.put(R, "X");

        deliverHeld(cluster, R, A);
        cluster.holding = false;
        cluster.advanceEpoch(R);
        cluster.advanceEpoch(N);
        var other = remove
                    ? cluster.remove(A)
                    : cluster.put(A, "W");

        time.advance(timeSpan(PAST_EVIDENCE_WAIT_MS).millis());

        return outcome(cluster, x, other);
    }

    private void deliverHeld(Cluster cluster, NodeId writer, NodeId target) {
        cluster.deliverHeld(writer, target);
        time.advance(timeSpan(1).millis());
    }

    private static Outcome outcome(Cluster cluster, Promise<?> x, Promise<?> other) {
        return Outcome.outcome(x.await(timeSpan(2).seconds()).isSuccess(),
                               other.await(timeSpan(2).seconds()).isSuccess(),
                               cluster.stampOf(R),
                               cluster.stampOf(A),
                               cluster.replicas());
    }

    private static final class Gate implements OwnerEpochGate {
        private final AtomicReference<long[]> highWater = new AtomicReference<>(EPOCH);

        @Override
        public boolean isStale(byte[] key, long incarnation, long term, long counter) {
            return Arrays.compare(highWater.get(), new long[]{incarnation, term, counter}) > 0;
        }

        @Override
        public void advance(byte[] key, long incarnation, long term, long counter) {
            highWater.accumulateAndGet(new long[]{incarnation, term, counter},
                                       (current, presented) -> Arrays.compare(presented, current) > 0
                                                               ? presented
                                                               : current);
        }
    }

    private record Request(NodeId writer, NodeId target, long stamp, ProtocolMessage message) {
        static Request request(NodeId writer, NodeId target, long stamp, ProtocolMessage message) {
            return new Request(writer, target, stamp, message);
        }
    }

    private static final class Cluster {
        private final Map<NodeId, DHTNode> nodes = new LinkedHashMap<>();
        private final Map<NodeId, Gate> gates = new LinkedHashMap<>();
        private final Map<NodeId, DistributedDHTClient> clients = new LinkedHashMap<>();
        private final List<Request> requests = new CopyOnWriteArrayList<>();
        volatile boolean holding;

        Cluster(long aAheadMillis) {
            ALL.forEach(id -> add(id,
                                  clock(id,
                                        id.equals(A)
                                        ? aAheadMillis
                                        : 0L)));
        }

        private void add(NodeId id, HlcClock clock) {
            var ring = ConsistentHashRing.<NodeId> consistentHashRing();

            ALL.forEach(ring::addNode);
            var gate = new Gate();
            var node = dhtNode(id, memoryStorageEngine(gate), ring, CONFIG, clock);
            DHTNetwork network = AcceptingNetwork.accepting(this::send);

            gates.put(id, gate);
            nodes.put(id, node);
            clients.put(id,
                        distributedDHTClient(node,
                                             network,
                                             CONFIG,
                                             () -> OwnerEpochSource.OwnerEpoch.ownerEpoch(EPOCH[0], EPOCH[1], EPOCH[2])));
        }

        Promise<?> put(NodeId writer, String value) {
            return clients.get(writer)
                          .put(KEY,
                               value.getBytes(StandardCharsets.UTF_8));
        }

        Promise<?> remove(NodeId writer) {
            return clients.get(writer)
                          .remove(KEY);
        }

        void advanceEpoch(NodeId id) {
            gates.get(id).advance(KEY, NEW_EPOCH[0], NEW_EPOCH[1], NEW_EPOCH[2]);
        }

        void deliverHeld(NodeId writer, NodeId target) {
            route(target, request(writer, target).message());
        }

        long stampOf(NodeId writer) {
            return requests.stream()
                           .filter(request -> request.writer()
                                                     .equals(writer))
                           .findFirst()
                           .orElseThrow(() -> new AssertionError("arming: no request from " + writer.id()))
                           .stamp();
        }

        private Request request(NodeId writer, NodeId target) {
            return requests.stream()
                           .filter(request -> request.writer()
                                                     .equals(writer) && request.target()
                                                                               .equals(target))
                           .findFirst()
                           .orElseThrow(() -> new AssertionError("arming: no request " + writer.id()
                                                                + "->" + target.id()));
        }

        Map<String, String> replicas() {
            var replicas = new LinkedHashMap<String, String>();

            ALL.forEach(id -> replicas.put(id.id(), entryOf(id)));

            return replicas;
        }

        private String entryOf(NodeId id) {
            var entries = new ArrayList<>(nodes.get(id).storage().entries().await().or(List.of()));

            return entries.stream()
                          .filter(entry -> Arrays.equals(entry.key(),
                                                         KEY))
                          .findFirst()
                          .map(entry -> entry.tombstone()
                                        ? "TOMBSTONE"
                                        : new String(entry.value(),
                                                     StandardCharsets.UTF_8))
                          .orElse("absent");
        }

        private void send(NodeId target, ProtocolMessage message) {
            switch (message) {
                case DHTMessage.PutRequest put -> sendRequest(Request.request(put.sender(), target, readingOf(put.version()), put));
                case DHTMessage.RemoveRequest remove -> sendRequest(Request.request(remove.sender(),
                                                                                    target,
                                                                                    readingOf(remove.version()),
                                                                                    remove));
                default -> route(target, message);
            }
        }

        private void sendRequest(Request request) {
            requests.add(request);
            if (!holding) {
                route(request.target(), request.message());
            }
        }

        private void route(NodeId target, ProtocolMessage message) {
            var node = nodes.get(target);

            switch (message) {
                case DHTMessage.PutRequest request -> node.handlePutRequest(request,
                                                                            response -> send(request.sender(), response));
                case DHTMessage.PutResponse response -> clients.get(target).onPutResponse(response);
                case DHTMessage.RemoveRequest request -> node.handleRemoveRequest(request,
                                                                                  response -> send(request.sender(),
                                                                                                   response));
                case DHTMessage.RemoveResponse response -> clients.get(target).onRemoveResponse(response);
                default -> {}
            }
        }
    }
}
