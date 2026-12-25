package org.pragmatica.dht;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.dht.storage.MemoryStorageEngine;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.dht.DHTAntiEntropy.dhtAntiEntropy;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DHTRebalancer.dhtRebalancer;
import static org.pragmatica.dht.DHTTopologyListener.dhtTopologyListener;
import static org.pragmatica.dht.DistributedDHTClient.distributedDHTClient;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #4457: a node leaves with its newest key delivered to nobody, and the few events of its departure reach the other nodes in
/// any order. A read that starts after the acknowledged write answers what was written or refuses, after every sequence of
/// distinct events: it never answers what the replica that missed the write holds.
///
/// Every sequence gets a cluster of its own and one read, so no read repairs what a later one sees.
@Timeout(300)
class DHTDepartureOrdersTest {
    private static final String REFUSED = "refused";
    private static final String ABSENT = "absent";
    private static final String PRESENT = "present";

    /// What the stale replica missed, and so what it holds.
    private enum Missed {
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

    private enum Event {
        CATCH_UP_ROUND_TIMES_OUT,
        STALE_REPLICA_HEARS_OF_THE_REMOVAL,
        READER_HEARS_OF_THE_REMOVAL,
        NEWCOMER_HEARS_OF_THE_REMOVAL,
        LEAVING_NODE_HALTS
    }

    @Test
    void get_missedOverwrite_everyOrder_isAcknowledgedOrRefused() {
        assertEveryOrder(Missed.OVERWRITE, Scenario::get, "new");
    }

    @Test
    void get_missedFirstPut_everyOrder_isAcknowledgedOrRefused() {
        assertEveryOrder(Missed.FIRST_PUT, Scenario::get, "new");
    }

    @Test
    void get_missedRemove_everyOrder_isAcknowledgedOrRefused() {
        assertEveryOrder(Missed.REMOVE, Scenario::get, ABSENT);
    }

    /// The old and the new value both exist, so here only a false "absent" can be wrong.
    @Test
    void exists_missedOverwrite_everyOrder_isAcknowledgedOrRefused() {
        assertEveryOrder(Missed.OVERWRITE, Scenario::exists, PRESENT);
    }

    @Test
    void exists_missedFirstPut_everyOrder_isAcknowledgedOrRefused() {
        assertEveryOrder(Missed.FIRST_PUT, Scenario::exists, PRESENT);
    }

    @Test
    void exists_missedRemove_everyOrder_isAcknowledgedOrRefused() {
        assertEveryOrder(Missed.REMOVE, Scenario::exists, ABSENT);
    }

    private static void assertEveryOrder(Missed missed, Function<Scenario, String> read, String acknowledged) {
        var orders = orders();
        var after = new LinkedHashMap<List<Event>, String>();
        var during = new LinkedHashMap<List<Event>, String>();

        orders.forEach(order -> after.put(order, readAfter(missed, order, read)));
        orders.stream()
              .filter(order -> order.getLast() == Event.NEWCOMER_HEARS_OF_THE_REMOVAL)
              .forEach(order -> during.put(order,
                                           readDuringTheLast(missed, order, read)));
        assertThat(orders).as("instrument: 5 + 20 + 60 + 120 + 120 sequences").hasSize(325).doesNotHaveDuplicates();
        assertThat(during).as("instrument: the sequences the newcomer's removal ends").hasSize(65);
        assertThat(wrong(after, acknowledged)).as("sequences after which a read answers other than %s", acknowledged)
                  .isEmpty();
        assertThat(wrong(during, acknowledged)).as("sequences where a read answers other than %s while the newcomer applies the removal",
                                                   acknowledged)
                  .isEmpty();
        assertThat(after.entrySet()).as("a reader that still asks the leaving node, which still runs, is answered: refusing everything is no pass")
                  .filteredOn(entry -> leavingNodeAnswersTheReader(entry.getKey()))
                  .hasSize(15)
                  .allMatch(entry -> entry.getValue()
                                          .equals(acknowledged));
    }

    private static Map<List<Event>, String> wrong(Map<List<Event>, String> answers, String acknowledged) {
        var wrong = new LinkedHashMap<>(answers);

        wrong.values().removeAll(Set.of(acknowledged, REFUSED));

        return wrong;
    }

    private static boolean leavingNodeAnswersTheReader(List<Event> order) {
        return ! order.contains(Event.READER_HEARS_OF_THE_REMOVAL) && !order.contains(Event.LEAVING_NODE_HALTS);
    }

    private static String readAfter(Missed missed, List<Event> order, Function<Scenario, String> read) {
        var scenario = new Scenario(missed);

        order.forEach(scenario::happens);

        return read.apply(scenario);
    }

    /// The read runs when the newcomer's ring has changed and the partitions it gained are not marked yet.
    private static String readDuringTheLast(Missed missed, List<Event> order, Function<Scenario, String> read) {
        var scenario = new Scenario(missed);
        var answers = new ArrayList<String>();

        order.subList(0, order.size() - 1).forEach(scenario::happens);
        scenario.whenTheNewcomersRingChanges(() -> answers.add(read.apply(scenario)));
        scenario.happens(order.getLast());
        assertThat(answers).as("instrument: one read during %s", order).hasSize(1);

        return answers.getFirst();
    }

    /// Every non-empty sequence of distinct events.
    private static List<List<Event>> orders() {
        return continuationsOf(List.of()).toList();
    }

    private static Stream<List<Event>> continuationsOf(List<Event> order) {
        return Stream.of(Event.values())
                     .filter(event -> !order.contains(event))
                     .map(event -> Stream.concat(order.stream(),
                                                 Stream.of(event))
                                         .toList())
                     .flatMap(longer -> Stream.concat(Stream.of(longer),
                                                      continuationsOf(longer)));
    }

    /// Five nodes on a synchronous network. The key's walk is, in order: `stale`, `leaving`, `current`, `newcomer`, `reader`; the
    /// write was acknowledged by `leaving` and `current`, and `stale` missed it.
    ///
    /// `leaving` could not deliver the key to `newcomer`. `current`, the other holder, is leaving next: the cluster sends it no
    /// more reads, a catch-up still asks it, and its answers to `newcomer` are lost. So the newcomer hears from `stale` alone. The
    /// reader has no connection to `current` either, or the fallback probe of a false "absent" would find the write there.
    private static final class Scenario {
        private static final DHTConfig RF3 = new DHTConfig(3, 2, 2, timeSpan(2).seconds());
        private static final byte[] KEY = "newest-key-of-a-leaving-node".getBytes(StandardCharsets.UTF_8);

        private record Member(DHTNode node,
                              MemoryStorageEngine storage,
                              DHTRebalancer rebalancer,
                              DHTAntiEntropy antiEntropy,
                              DHTTopologyListener listener,
                              DistributedDHTClient client) {}

        private record Link(NodeId from, NodeId to) {}

        private final NodeId stale;
        private final NodeId leaving;
        private final NodeId current;
        private final NodeId newcomer;
        private final NodeId reader;
        private final Map<NodeId, Member> members = new LinkedHashMap<>();
        private final Set<Link> cuts = ConcurrentHashMap.newKeySet();
        private final Set<Link> dead = ConcurrentHashMap.newKeySet();
        private final Set<NodeId> leavingNext = ConcurrentHashMap.newKeySet();
        private final Set<NodeId> halted = ConcurrentHashMap.newKeySet();
        private final AtomicLong roundClock = new AtomicLong();

        Scenario(Missed missed) {
            var ids = IntStream.range(0, 5).mapToObj(i -> new NodeId("node-" + i)).toList();

            ids.forEach(id -> members.put(id, member(id, ids)));
            var walk = members.get(ids.getFirst()).node().ring().nodesFor(KEY, 5);

            stale = walk.get(0);
            leaving = walk.get(1);
            current = walk.get(2);
            newcomer = walk.get(3);
            reader = walk.get(4);
            writeMissedByTheStaleReplica(missed);
            cuts.add(new Link(leaving, newcomer));
            cuts.add(new Link(current, newcomer));
            dead.add(new Link(reader, current));
            leavingNext.add(current);
        }

        private Member member(NodeId id, List<NodeId> ids) {
            var ring = ConsistentHashRing.<NodeId> consistentHashRing();

            ids.forEach(ring::addNode);
            var storage = memoryStorageEngine();
            var node = dhtNode(id, storage, ring, RF3);
            var network = new Links(id);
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

        /// Both writes come from the reader, so one clock orders their versions.
        private void writeMissedByTheStaleReplica(Missed missed) {
            var client = members.get(reader).client();
            var towardsStale = new Link(reader, stale);

            if (missed != Missed.FIRST_PUT) {
                assertThat(client.put(KEY,
                                      bytes("old")).await().isSuccess()).as("setup: the first value is acknowledged")
                          .isTrue();
                assertThat(heldBy(stale)).as("setup: the stale replica holds the first value").isEqualTo("old");
            }

            cuts.add(towardsStale);
            assertThat(missed == Missed.REMOVE
                       ? client.remove(KEY).await().isSuccess()
                       : client.put(KEY,
                                    bytes("new")).await().isSuccess()).as("setup: the write is acknowledged")
                      .isTrue();
            cuts.remove(towardsStale);
            assertThat(heldBy(stale)).as("setup: the stale replica missed the write").isEqualTo(missed.staleHolds);
            assertThat(List.of(heldBy(leaving),
                               heldBy(current))).as("setup: the two others have it")
                      .containsOnly(missed.acknowledged);
        }

        void happens(Event event) {
            switch (event) {
                case CATCH_UP_ROUND_TIMES_OUT -> catchUpRoundTimesOut();
                case STALE_REPLICA_HEARS_OF_THE_REMOVAL -> hearsOfTheRemoval(stale);
                case READER_HEARS_OF_THE_REMOVAL -> hearsOfTheRemoval(reader);
                case NEWCOMER_HEARS_OF_THE_REMOVAL -> hearsOfTheRemoval(newcomer);
                case LEAVING_NODE_HALTS -> halted.add(leaving);
            }
        }

        /// Through the real listener, so the stale replica, the key's primary, also pushes what it holds to the newcomer, and the
        /// newcomer starts its catch-up.
        private void hearsOfTheRemoval(NodeId observer) {
            members.get(observer).listener().onNodeRemoved(DurableDeleteCluster.removed(leaving));
        }

        /// Two ticks of the newcomer, each later than the round timeout after the one before.
        private void catchUpRoundTimesOut() {
            IntStream.range(0, 2).forEach(_ -> catchUpAfterTheRoundTimeout());
        }

        private void catchUpAfterTheRoundTimeout() {
            roundClock.addAndGet(DHTAntiEntropy.CATCH_UP_ROUND_TIMEOUT.nanos() + 1);
            members.get(newcomer).antiEntropy().catchUpNow();
        }

        void whenTheNewcomersRingChanges(Runnable action) {
            members.get(newcomer).node().ring().onNodeRemoved(_ -> action.run());
        }

        String get() {
            return members.get(reader)
                          .client()
                          .get(KEY)
                          .await()
                          .fold(_ -> REFUSED, Scenario::text);
        }

        String exists() {
            return members.get(reader)
                          .client()
                          .exists(KEY)
                          .await()
                          .fold(_ -> REFUSED,
                                found -> found
                                         ? PRESENT
                                         : ABSENT);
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

        private static String text(Option<byte[]> value) {
            return value.map(found -> new String(found, StandardCharsets.UTF_8))
                        .or(ABSENT);
        }

        private static byte[] bytes(String text) {
            return text.getBytes(StandardCharsets.UTF_8);
        }

        private void route(NodeId self, ProtocolMessage message) {
            var member = members.get(self);
            var node = member.node();
            var network = new Links(self);

            switch (message) {
                case DHTMessage.GetRequest r -> node.handleGetRequest(r,
                                                                      answer -> network.send(r.sender(), answer));
                case DHTMessage.GetResponse r -> member.client().onGetResponse(r);
                case DHTMessage.ExistsRequest r -> node.handleExistsRequest(r,
                                                                            answer -> network.send(r.sender(), answer));
                case DHTMessage.ExistsResponse r -> member.client().onExistsResponse(r);
                case DHTMessage.PutRequest r -> node.handlePutRequest(r,
                                                                      answer -> network.send(r.sender(), answer));
                case DHTMessage.PutResponse r -> member.client().onPutResponse(r);
                case DHTMessage.RemoveRequest r -> node.handleRemoveRequest(r,
                                                                            answer -> network.send(r.sender(), answer));
                case DHTMessage.RemoveResponse r -> member.client().onRemoveResponse(r);
                case DHTMessage.DigestRequest r -> node.handleDigestRequest(r,
                                                                            answer -> network.send(r.sender(), answer));
                case DHTMessage.StampDigestRequest r -> node.handleStampDigestRequest(r,
                                                                                      answer -> network.send(r.sender(),
                                                                                                             answer));
                case DHTMessage.DigestResponse r -> member.antiEntropy().onDigestResponse(r);
                case DHTMessage.MigrationDataRequest r -> node.handleMigrationDataRequest(r,
                                                                                          answer -> network.send(r.sender(),
                                                                                                                 answer));
                case DHTMessage.MigrationPageRequest r -> node.handleMigrationPageRequest(r,
                                                                                          answer -> network.send(r.sender(),
                                                                                                                 answer));
                case DHTMessage.MigrationDataResponse r -> member.antiEntropy().onMigrationDataResponse(r);
                case DHTMessage.MigrationPageResponse r -> member.antiEntropy().onMigrationPageResponse(r);
                case DHTMessage.MigrationDataAck r -> member.rebalancer().onMigrationDataAck(r);
                default -> {}
            }
        }

        /// The network as `self` sees it. A cut link loses the message in silence; a dead link or a halted node refuses it, so
        /// a read ends at once instead of after the operation timeout.
        private final class Links implements DHTNetwork {
            private final NodeId self;

            Links(NodeId self) {
                this.self = self;
            }

            @Override
            public Promise<WriteOutcome> send(NodeId target, ProtocolMessage message) {
                if (halted.contains(target) || halted.contains(self) || dead.contains(new Link(self, target))) {
                    return Promise.success(new WriteOutcome.ConnectionDead(target));
                }

                if (!cuts.contains(new Link(self, target))) {
                    route(target, message);
                }

                return Promise.success(new WriteOutcome.Sent(target));
            }

            @Override
            public Set<NodeId> livePeers() {
                var live = ConcurrentHashMap.<NodeId> newKeySet();

                live.addAll(members.keySet());
                live.removeAll(leavingNext);

                return live;
            }

            @Override
            public Set<NodeId> catchUpPeers() {
                return Set.copyOf(members.keySet());
            }
        }
    }
}
