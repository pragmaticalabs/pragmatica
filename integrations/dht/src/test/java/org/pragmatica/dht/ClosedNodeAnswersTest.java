package org.pragmatica.dht;

import static org.pragmatica.dht.TestVersions.writeVersionAt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Time;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.AcceptingNetwork.accepting;
import static org.pragmatica.dht.DHTAntiEntropy.dhtAntiEntropy;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DHTRebalancer.dhtRebalancer;
import static org.pragmatica.dht.DistributedDHTClient.distributedDHTClient;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #3256: what a node that started its departure push answers. Its storage is closed to writes: a pushed page is answered
/// `draining` and never applied, a client write is answered with the retriable `fenceUnknown` and never as done, and the node runs
/// no anti-entropy round of its own. An open node is asked the same as the control.
class ClosedNodeAnswersTest {
    private static final DHTConfig CONFIG = new DHTConfig(3, 2, 2, timeSpan(1).seconds());
    private static final NodeId SELF = new NodeId("node-0");
    private static final NodeId PEER = new NodeId("node-1");
    private static final NodeId STRANGER = new NodeId("stranger");
    private static final byte[] KEY = bytes("key");
    private static final byte[] VALUE = bytes("value");

    private final Map<NodeId, Member> members = new ConcurrentHashMap<>();
    private final List<ProtocolMessage> sent = new CopyOnWriteArrayList<>();

    private record Member(DHTNode node, DHTRebalancer rebalancer, DHTAntiEntropy antiEntropy, DistributedDHTClient client) {}

    @BeforeEach
    void form() {
        form(3, CONFIG);
    }

    @Test
    void dataPage_closedNode_isAnsweredDrainingAndStoresNothing() {
        depart(SELF);

        assertThat(answerTo(page(PEER, entry()))).isEqualTo(draining());
        assertThat(stored(SELF)).isZero();
    }

    /// The closed check comes before the sender and placement checks: a node outside the ring gets the same answer.
    @Test
    void dataPage_closedNodeAndUnknownSender_isAnsweredDraining() {
        depart(SELF);

        assertThat(answerTo(page(STRANGER, entry()))).isEqualTo(draining());
        assertThat(stored(SELF)).isZero();
    }

    @Test
    void emptyProbe_closedNode_isAnsweredDraining() {
        depart(SELF);

        assertThat(answerTo(page(PEER))).isEqualTo(draining());
        assertThat(answerTo(page(STRANGER))).isEqualTo(draining());
    }

    @Test
    void pageWithoutAckRequest_closedNode_isSilentAndStoresNothing() {
        depart(SELF);
        members.get(SELF).antiEntropy().onMigrationDataResponse(new DHTMessage.MigrationDataResponse("page", PEER, List.of(entry()), false, false));

        assertThat(sent).isEmpty();
        assertThat(stored(SELF)).isZero();
    }

    @Test
    void dataPageAndProbe_openNode_areApplied() {
        assertThat(answerTo(page(PEER, entry()))).isEqualTo(new DHTMessage.MigrationDataAck("page", SELF, true));
        assertThat(stored(SELF)).isEqualTo(1);
        assertThat(answerTo(page(PEER))).isEqualTo(new DHTMessage.MigrationDataAck("page", SELF, true));
    }

    @Test
    void putRequest_closedNode_isRefusedAsFenceUnknown() {
        depart(SELF);
        var response = new AtomicReference<DHTMessage.PutResponse>();
        members.get(SELF).node().handlePutRequest(new DHTMessage.PutRequest("put", PEER, KEY, VALUE, writeVersionAt(1L), 0L, 0L, 0L, Long.MAX_VALUE), response::set);

        assertThat(response.get().success()).isFalse();
        assertThat(response.get().fenceUnknown()).isTrue();
        assertThat(response.get().fenced()).as("says nothing about the writer").isFalse();
        assertThat(stored(SELF)).isZero();
    }

    /// `found = false` alone would count as a remove that is done and met no value.
    @Test
    void removeRequest_closedNode_isRefusedAsFenceUnknownAndKeepsTheValue() {
        members.get(SELF).node().putLocalVersioned(KEY, VALUE, writeVersionAt(1L), 0L, 0L, 0L).await();
        depart(SELF);
        var response = new AtomicReference<DHTMessage.RemoveResponse>();
        members.get(SELF).node().handleRemoveRequest(new DHTMessage.RemoveRequest("remove", PEER, KEY, writeVersionAt(2L), 0L, 0L, 0L, Long.MAX_VALUE), response::set);

        assertThat(response.get().found()).isFalse();
        assertThat(response.get().fenceUnknown()).isTrue();
        assertThat(response.get().fenced()).as("says nothing about the writer").isFalse();
        assertThat(members.get(SELF).node().getLocal(KEY).await().or(Option.<byte[]>none()).isPresent()).isTrue();
    }

    @Test
    void antiEntropy_closedNode_runsNoRound() {
        members.get(SELF).node().beginCatchUp();
        depart(SELF);
        sent.clear();

        members.get(SELF).antiEntropy().synchronizeNow();
        members.get(SELF).antiEntropy().catchUpNow();

        assertThat(sent).isEmpty();
    }

    @Test
    void antiEntropy_openNode_runsBothRounds() {
        members.get(SELF).antiEntropy().synchronizeNow();
        assertThat(sent).as("digest round").isNotEmpty();

        sent.clear();
        members.get(PEER).node().beginCatchUp();
        members.get(PEER).antiEntropy().catchUpNow();
        assertThat(sent).as("catch-up round").isNotEmpty();
    }

    @Test
    void departure_fullReplication_closesTheStorageToo() {
        form(3, DHTConfig.FULL);

        depart(SELF);

        assertThat(members.get(SELF).node().storage().closedToWrites()).isTrue();
    }

    @Test
    @Timeout(20)
    void clientWrites_threeNodesOneClosed_areAcceptedByTheOtherTwo() {
        depart(SELF);

        for (var writer : members.keySet()) {
            var key = bytes("written-by-" + writer.id());
            var client = members.get(writer).client();

            assertThat(client.put(key, VALUE).await().isSuccess()).as("the put by %s", writer).isTrue();
            assertThat(liveCopies(key)).as("after the put by %s", writer).containsExactlyInAnyOrder(PEER, new NodeId("node-2"));
            assertThat(client.remove(key).await().isSuccess()).as("the remove by %s", writer).isTrue();
            assertThat(liveCopies(key)).as("after the remove by %s", writer).isEmpty();
        }
    }

    /// Two nodes hold two copies and a write needs both, so no key can be written until the leaving node has left the ring.
    @Test
    @Timeout(20)
    void clientWrites_twoNodesOneClosed_failWithTheRetriableRefusal() {
        form(2, CONFIG);
        members.values().forEach(member -> member.node().putLocalVersioned(KEY, VALUE, writeVersionAt(1L), 0L, 0L, 0L).await());
        depart(SELF);

        for (var writer : members.keySet()) {
            assertRefused(writer, members.get(writer).client().put(bytes("new-key"), VALUE).await());
            assertRefused(writer, members.get(writer).client().remove(KEY).await());
        }
    }

    /// FULL replication confirms a write on a majority: one open node of three must not ack alone.
    @Test
    @Timeout(20)
    void clientPut_fullReplicationMajorityClosed_fails() {
        form(3, DHTConfig.FULL);
        depart(SELF);
        depart(PEER);

        assertThat(members.get(new NodeId("node-2")).client().put(KEY, VALUE).await().isFailure()).isTrue();
    }

    private static void assertRefused(NodeId writer, Result<?> outcome) {
        var cause = outcome.fold(Option::some, _ -> Option.<Cause>none());

        assertThat(cause.isPresent()).as("the write by %s is not reported as done", writer).isTrue();
        cause.onPresent(refusal -> assertThat(refusal).as("by %s", writer)
                                                      .isInstanceOf(DHTError.ReplicationFenceUnknown.class)
                                                      .isInstanceOf(Cause.Transient.class));
    }

    /// The production start of a drain: the departure push closes the storage before anything else.
    private void depart(NodeId id) {
        members.get(id).rebalancer()
               .pushOnDeparture(DepartureWindow.departureWindow(Time.nanos() + timeSpan(1).seconds().nanos()),
                                DeparturePushes.tuningFor(timeSpan(500).millis()),
                                () -> Set.of(id),
                                (_, _) -> {});
        sent.clear();
    }

    private DHTMessage.MigrationDataAck answerTo(DHTMessage.MigrationDataResponse page) {
        sent.clear();
        members.get(SELF).antiEntropy().onMigrationDataResponse(page);
        assertThat(sent).as("answers to the page").hasSize(1).first().isInstanceOf(DHTMessage.MigrationDataAck.class);

        return (DHTMessage.MigrationDataAck) sent.getFirst();
    }

    private static DHTMessage.MigrationDataAck draining() {
        return new DHTMessage.MigrationDataAck("page", SELF, false, 0L, 0L, true);
    }

    private DHTMessage.MigrationDataResponse page(NodeId sender, DHTMessage.KeyValue... entries) {
        return new DHTMessage.MigrationDataResponse("page", sender, List.of(entries), true, false, List.of(sender), List.copyOf(members.keySet()));
    }

    private static DHTMessage.KeyValue entry() {
        return new DHTMessage.KeyValue(KEY, VALUE, writeVersionAt(1L), 0L, 0L, 0L);
    }

    private long stored(NodeId id) {
        return members.get(id).node().storage().size();
    }

    private List<NodeId> liveCopies(byte[] key) {
        return members.entrySet().stream()
                      .filter(member -> member.getValue().node().getLocal(key).await().or(Option.<byte[]>none()).isPresent())
                      .map(Map.Entry::getKey)
                      .toList();
    }

    private void form(int size, DHTConfig config) {
        var ids = IntStream.range(0, size).mapToObj(i -> new NodeId("node-" + i)).toList();
        members.clear();
        ids.forEach(id -> members.put(id, member(id, ids, config)));
    }

    private Member member(NodeId id, List<NodeId> ids, DHTConfig config) {
        var ring = ConsistentHashRing.<NodeId>consistentHashRing();
        ids.forEach(ring::addNode);
        var node = dhtNode(id, memoryStorageEngine(), ring, config);
        var network = accepting(this::deliver);

        return new Member(node, dhtRebalancer(node, network, config), dhtAntiEntropy(node, network, config), distributedDHTClient(node, network, config));
    }

    private void deliver(NodeId target, ProtocolMessage message) {
        sent.add(message);
        Option.option(members.get(target)).onPresent(member -> route(member, message));
    }

    /// Client traffic only: the pages, acks and digests stay in `sent`.
    private void route(Member member, ProtocolMessage message) {
        switch (message) {
            case DHTMessage.PutRequest request -> member.node().handlePutRequest(request, response -> deliver(request.sender(), response));
            case DHTMessage.PutResponse response -> member.client().onPutResponse(response);
            case DHTMessage.RemoveRequest request -> member.node().handleRemoveRequest(request, response -> deliver(request.sender(), response));
            case DHTMessage.RemoveResponse response -> member.client().onRemoveResponse(response);
            default -> { }
        }
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
