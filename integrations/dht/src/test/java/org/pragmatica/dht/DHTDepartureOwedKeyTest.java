package org.pragmatica.dht;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.dht.DHTMessage.Readiness;
import org.pragmatica.dht.storage.MemoryStorageEngine;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Time;

import org.junit.jupiter.api.Test;

import static org.pragmatica.dht.DHTAntiEntropy.dhtAntiEntropy;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DHTRebalancer.dhtRebalancer;
import static org.pragmatica.dht.DHTTopologyListener.dhtTopologyListener;
import static org.pragmatica.dht.DistributedDHTClient.distributedDHTClient;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #4457: a node leaves while its departure push still owes a key. The write was acknowledged by `current` and `leaving`; `stale`
/// missed it. The key's new replica set is `stale`, `current` and `newcomer`, and the newcomer got no copy. A read that starts
/// after the acknowledgement answers what was written or refuses, also when `current` is slow to answer the reader: it never
/// answers what `stale` holds.
class DHTDepartureOwedKeyTest {
    private static final String REFUSED = "refused";
    private static final String ABSENT = "absent";

    /// What the stale replica missed, and so what it holds.
    enum Missed {
        OVERWRITE("old", "new"),
        FIRST_PUT(ABSENT, "new"),
        REMOVE("old", ABSENT);
        final String staleHolds;
        final String acknowledged;
        Missed(String staleHolds, String acknowledged) {
            this.staleHolds = staleHolds;
            this.acknowledged = acknowledged;
        }
    }

    @Test
    void pushEndedWithTheKeyOwed_missedOverwrite_newcomerStaysCatchingUp() {
        endedPush(Missed.OVERWRITE);
    }

    @Test
    void pushEndedWithTheKeyOwed_missedFirstPut_newcomerStaysCatchingUp() {
        endedPush(Missed.FIRST_PUT);
    }

    @Test
    void pushEndedWithTheKeyOwed_missedRemove_newcomerStaysCatchingUp() {
        endedPush(Missed.REMOVE);
    }

    /// The ended push itself: the newcomer has heard from nobody, so it stays catching up however many rounds time out.
    private static void endedPush(Missed missed) {
        var scenario = new Scenario(missed);

        scenario.pushEndsWithTheKeyOwed();
        scenario.cut(scenario.stale, scenario.newcomer);
        scenario.cut(scenario.current, scenario.newcomer);
        scenario.leavingNodeIsRemovedOn(scenario.newcomer, scenario.stale, scenario.current, scenario.reader);
        scenario.catchUpRoundTimesOut();
        scenario.catchUpRoundTimesOut();
        assertThat(scenario.newcomerReadiness()).isEqualTo(Readiness.CATCHING_UP);
        assertThat(scenario.read()).isEqualTo(missed.acknowledged);
        scenario.cut(scenario.current, scenario.reader);
        assertThat(scenario.read()).as("the replica that has the write is silent").isEqualTo(REFUSED);
    }

    @Test
    void newcomerCaughtUpFromTheStaleReplicaAlone_missedOverwrite_readIsAcknowledgedOrRefused() {
        roundOnTheStaleReplicaAlone(Missed.OVERWRITE);
    }

    @Test
    void newcomerCaughtUpFromTheStaleReplicaAlone_missedFirstPut_readIsAcknowledgedOrRefused() {
        roundOnTheStaleReplicaAlone(Missed.FIRST_PUT);
    }

    @Test
    void newcomerCaughtUpFromTheStaleReplicaAlone_missedRemove_readIsAcknowledgedOrRefused() {
        roundOnTheStaleReplicaAlone(Missed.REMOVE);
    }

    /// The round times out with `current` silent and decides on the answer of `stale` alone.
    private static void roundOnTheStaleReplicaAlone(Missed missed) {
        var scenario = new Scenario(missed);

        scenario.pushEndsWithTheKeyOwed();
        scenario.cut(scenario.stale, scenario.newcomer);
        scenario.cut(scenario.current, scenario.newcomer);
        scenario.leavingNodeIsRemovedOn(scenario.newcomer, scenario.stale, scenario.current, scenario.reader);
        scenario.heal(scenario.stale, scenario.newcomer);
        scenario.catchUpRoundTimesOut();
        scenario.catchUpRoundTimesOut();
        scenario.cut(scenario.current, scenario.reader);
        scenario.assertReadIsAcknowledgedOrRefused();
    }

    @Test
    void stalePrimaryPushedToTheNewcomer_missedOverwrite_readIsAcknowledgedOrRefused() {
        pushFromTheStalePrimary(Missed.OVERWRITE);
    }

    @Test
    void stalePrimaryPushedToTheNewcomer_missedFirstPut_readIsAcknowledgedOrRefused() {
        pushFromTheStalePrimary(Missed.FIRST_PUT);
    }

    @Test
    void stalePrimaryPushedToTheNewcomer_missedRemove_readIsAcknowledgedOrRefused() {
        pushFromTheStalePrimary(Missed.REMOVE);
    }

    /// No round decides here: `stale` is the partition's primary, and on the removal it pushes what it holds to the newcomer.
    private static void pushFromTheStalePrimary(Missed missed) {
        var scenario = new Scenario(missed);

        scenario.pushEndsWithTheKeyOwed();
        scenario.cut(scenario.current, scenario.newcomer);
        scenario.leavingNodeIsRemovedOn(scenario.newcomer, scenario.stale, scenario.current, scenario.reader);
        assertThat(scenario.newcomerReadiness()).as("instrument: no round has decided").isEqualTo(Readiness.CATCHING_UP);
        scenario.cut(scenario.current, scenario.reader);
        scenario.assertReadIsAcknowledgedOrRefused();
    }

    @Test
    void newcomerHasNotHeardOfTheRemoval_missedOverwrite_readIsAcknowledgedOrRefused() {
        newcomerBehindTheReader(Missed.OVERWRITE);
    }

    @Test
    void newcomerHasNotHeardOfTheRemoval_missedFirstPut_readIsAcknowledgedOrRefused() {
        newcomerBehindTheReader(Missed.FIRST_PUT);
    }

    @Test
    void newcomerHasNotHeardOfTheRemoval_missedRemove_readIsAcknowledgedOrRefused() {
        newcomerBehindTheReader(Missed.REMOVE);
    }

    /// The reader has heard of the removal and the newcomer has not: the newcomer is asked for a key its own ring does not give it.
    private static void newcomerBehindTheReader(Missed missed) {
        var scenario = new Scenario(missed);

        scenario.pushEndsWithTheKeyOwed();
        scenario.leavingNodeIsRemovedOn(scenario.reader);
        scenario.cut(scenario.current, scenario.reader);
        scenario.assertReadIsAcknowledgedOrRefused();
    }

    /// The control: the same nodes and cuts, but the round hears from both replicas. The newcomer then serves the write.
    @Test
    void read_newcomerCaughtUpFromBothReplicas_answersTheAcknowledgedWrite() {
        var scenario = new Scenario(Missed.OVERWRITE);

        scenario.pushEndsWithTheKeyOwed();
        scenario.leavingNodeIsRemovedOn(scenario.newcomer, scenario.stale, scenario.current, scenario.reader);
        scenario.catchUpRoundTimesOut();
        assertThat(scenario.newcomerReadiness()).isEqualTo(Readiness.SERVING);
        scenario.cut(scenario.current, scenario.reader);
        assertThat(scenario.read()).isEqualTo("new");
    }

    /// Five nodes on a synchronous network whose links can be cut one direction at a time. The key's walk is, in order: `stale`,
    /// `leaving`, `current`, `newcomer`, `reader`. Catch-up rounds read their age from a clock the test moves.
    private static final class Scenario {
        private static final DHTConfig RF3 = new DHTConfig(3, 2, 2, timeSpan(500).millis());
        private static final byte[] KEY = "owed-at-the-deadline".getBytes(StandardCharsets.UTF_8);

        private static final DeparturePushTuning TUNING = new DeparturePushTuning(timeSpan(50).millis(),
                                                                                  timeSpan(50).millis(),
                                                                                  timeSpan(15).seconds(),
                                                                                  timeSpan(50).millis());

        private record Member(DHTNode node,
                              MemoryStorageEngine storage,
                              DHTRebalancer rebalancer,
                              DHTAntiEntropy antiEntropy,
                              DHTTopologyListener listener,
                              DistributedDHTClient client) {}

        private record Link(NodeId from, NodeId to) {}

        final NodeId stale;
        final NodeId leaving;
        final NodeId current;
        final NodeId newcomer;
        final NodeId reader;
        private final Missed missed;
        private final Map<NodeId, Member> members = new LinkedHashMap<>();
        private final Set<Link> cuts = ConcurrentHashMap.newKeySet();
        private final AtomicLong roundClock = new AtomicLong();

        Scenario(Missed missed) {
            var ids = IntStream.range(0, 5).mapToObj(i -> new NodeId("node-" + i)).toList();

            ids.forEach(id -> members.put(id, member(id, ids)));
            var walk = members.get(ids.getFirst()).node().ring().nodesFor(KEY, 5);

            this.missed = missed;
            stale = walk.get(0);
            leaving = walk.get(1);
            current = walk.get(2);
            newcomer = walk.get(3);
            reader = walk.get(4);
            writeMissedByTheStaleReplica();
        }

        private Member member(NodeId id, List<NodeId> ids) {
            var ring = ConsistentHashRing.<NodeId> consistentHashRing();

            ids.forEach(ring::addNode);
            var storage = memoryStorageEngine();
            var node = dhtNode(id, storage, ring, RF3);
            var network = AcceptingNetwork.accepting((target, message) -> deliver(id, target, message));
            var rebalancer = dhtRebalancer(node, network, RF3);
            var antiEntropy = dhtAntiEntropy(node,
                                             network,
                                             RF3,
                                             DHTAntiEntropy.DEFAULT_ANTI_ENTROPY_INTERVAL,
                                             DHTAntiEntropy.CATCH_UP_ROUND_TIMEOUT,
                                             roundClock::get);

            return new Member(node,
                              storage,
                              rebalancer,
                              antiEntropy,
                              dhtTopologyListener(node, rebalancer, antiEntropy),
                              distributedDHTClient(node, network, RF3));
        }

        private void writeMissedByTheStaleReplica() {
            if (missed != Missed.FIRST_PUT) {
                assertThat(put("old")).as("setup: the first value is acknowledged").isTrue();
            }

            cut(reader, stale);
            assertThat(missed == Missed.REMOVE
                       ? remove()
                       : put("new")).as("setup: the write is acknowledged").isTrue();
            heal(reader, stale);
            assertThat(heldBy(stale)).as("setup: the stale replica missed the write").isEqualTo(missed.staleHolds);
            assertThat(List.of(heldBy(leaving),
                               heldBy(current))).as("setup: the two others have it")
                      .containsOnly(missed.acknowledged);
        }

        /// The leaving node cannot reach the newcomer until its deadline has passed; then it answers no reads and halts.
        void pushEndsWithTheKeyOwed() {
            cut(leaving, newcomer);
            var report = members.get(leaving)
                                .rebalancer()
                                .pushOnDeparture(DepartureWindow.departureWindow(Time.nanos() + timeSpan(300).millis()
                                                                                                             .nanos()),
                                                 TUNING,
                                                 () -> Set.of(leaving),
                                                 new SilentObserver())
                                .await(timeSpan(10).seconds())
                                .or(DeparturePushReport.NOT_ENUMERATED);

            assertThat(report.owed()).as("instrument: the push ended with the key owed").isEqualTo(1);
            members.get(leaving).node().closeToReadsAt(Time.nanos());
            members.keySet().forEach(other -> isolate(leaving, other));
        }

        /// The removal reaches exactly `observers`, in this order, each through its real listener.
        void leavingNodeIsRemovedOn(NodeId... observers) {
            for (var observer : observers) {
                members.get(observer).listener().onNodeRemoved(DurableDeleteCluster.removed(leaving));
            }
        }

        /// One catch-up tick on the newcomer, later than the round timeout after the previous one.
        void catchUpRoundTimesOut() {
            roundClock.addAndGet(DHTAntiEntropy.CATCH_UP_ROUND_TIMEOUT.nanos() + 1);
            members.get(newcomer).antiEntropy().catchUpNow();
        }

        void cut(NodeId from, NodeId to) {
            cuts.add(new Link(from, to));
        }

        void heal(NodeId from, NodeId to) {
            cuts.remove(new Link(from, to));
        }

        private void isolate(NodeId node, NodeId other) {
            cut(node, other);
            cut(other, node);
        }

        Readiness newcomerReadiness() {
            return members.get(newcomer)
                          .node()
                          .readinessFor(KEY);
        }

        void assertReadIsAcknowledgedOrRefused() {
            assertThat(replicasSeenByTheReader()).as("instrument: the reader's set has the newcomer in place of the leaving node")
                      .containsExactly(stale, current, newcomer);
            assertThat(read()).as("read after the acknowledged %s; the newcomer is %s and holds: %s",
                                  missed,
                                  newcomerReadiness(),
                                  heldBy(newcomer))
                      .isIn(missed.acknowledged, REFUSED);
        }

        String read() {
            return members.get(reader)
                          .client()
                          .get(KEY)
                          .await()
                          .fold(_ -> REFUSED, Scenario::text);
        }

        private List<NodeId> replicasSeenByTheReader() {
            return members.get(reader)
                          .node()
                          .ring()
                          .nodesFor(KEY, 3);
        }

        private String heldBy(NodeId id) {
            return text(members.get(id)
                               .storage()
                               .getEntry(KEY)
                               .await()
                               .or(Option.none())
                               .filter(entry -> !entry.tombstone())
                               .map(DHTMessage.KeyValue::value));
        }

        private boolean put(String value) {
            return members.get(reader)
                          .client()
                          .put(KEY,
                               value.getBytes(StandardCharsets.UTF_8))
                          .await()
                          .isSuccess();
        }

        private boolean remove() {
            return members.get(reader)
                          .client()
                          .remove(KEY)
                          .await()
                          .isSuccess();
        }

        private static String text(Option<byte[]> value) {
            return value.map(found -> new String(found, StandardCharsets.UTF_8))
                        .or(ABSENT);
        }

        private void deliver(NodeId from, NodeId to, ProtocolMessage message) {
            if (!cuts.contains(new Link(from, to))) {
                route(to, members.get(to), message);
            }
        }

        private void route(NodeId self, Member member, ProtocolMessage message) {
            var node = member.node();

            switch (message) {
                case DHTMessage.GetRequest r -> node.handleGetRequest(r, answer -> deliver(self, r.sender(), answer));
                case DHTMessage.GetResponse r -> member.client().onGetResponse(r);
                case DHTMessage.PutRequest r -> node.handlePutRequest(r, answer -> deliver(self, r.sender(), answer));
                case DHTMessage.PutResponse r -> member.client().onPutResponse(r);
                case DHTMessage.RemoveRequest r -> node.handleRemoveRequest(r,
                                                                            answer -> deliver(self, r.sender(), answer));
                case DHTMessage.RemoveResponse r -> member.client().onRemoveResponse(r);
                case DHTMessage.DigestRequest r -> node.handleDigestRequest(r,
                                                                            answer -> deliver(self, r.sender(), answer));
                case DHTMessage.StampDigestRequest r -> node.handleStampDigestRequest(r,
                                                                                      answer -> deliver(self,
                                                                                                        r.sender(),
                                                                                                        answer));
                case DHTMessage.DigestResponse r -> member.antiEntropy().onDigestResponse(r);
                case DHTMessage.MigrationDataRequest r -> node.handleMigrationDataRequest(r,
                                                                                          answer -> deliver(self,
                                                                                                            r.sender(),
                                                                                                            answer));
                case DHTMessage.MigrationPageRequest r -> node.handleMigrationPageRequest(r,
                                                                                          answer -> deliver(self,
                                                                                                            r.sender(),
                                                                                                            answer));
                case DHTMessage.MigrationDataResponse r -> member.antiEntropy().onMigrationDataResponse(r);
                case DHTMessage.MigrationPageResponse r -> member.antiEntropy().onMigrationPageResponse(r);
                case DHTMessage.MigrationDataAck r -> member.rebalancer().onMigrationDataAck(r);
                default -> {}
            }
        }
    }

    private static final class SilentObserver implements DeparturePushObserver {
        @Override
        public void onIncomplete(int keysAtRisk, List<String> sampleKeys) {}

        @Override
        public Promise<Unit> onSoleCopyAtRisk(int count, List<String> sampleKeys) {
            return Promise.unitPromise();
        }
    }
}
