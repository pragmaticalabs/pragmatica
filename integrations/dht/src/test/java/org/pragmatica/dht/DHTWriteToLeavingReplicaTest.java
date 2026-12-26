package org.pragmatica.dht;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.dht.storage.StorageEngine;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Time;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.DHTAntiEntropy.dhtAntiEntropy;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DHTRebalancer.dhtRebalancer;
import static org.pragmatica.dht.DistributedDHTClient.distributedDHTClient;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4457: a leaving node stays a target of every write, and its acknowledgement counts, until it refuses writes itself. The count is
/// safe because the node closes its store before it lists the keys it owes: what it acknowledged is on the list and is pushed.
///
/// Five real nodes (RF 3, W 2) that all know the drain. The writer holds no replica, and one staying replica never receives the
/// writer's requests, so a write is acknowledged only if the leaving replica takes it.
class DHTWriteToLeavingReplicaTest {
    private static final DHTConfig CONFIG = new DHTConfig(3, 2, 2, timeSpan(2).seconds());
    private static final byte[] KEY = "written-while-a-replica-leaves".getBytes(StandardCharsets.UTF_8);
    private static final byte[] VALUE = "value".getBytes(StandardCharsets.UTF_8);
    private static final Runnable NOTHING = () -> {};

    private final Map<NodeId, Member> members = new ConcurrentHashMap<>();
    private final Set<NodeId> leaving = ConcurrentHashMap.newKeySet();
    private final Set<NodeId> deafToWrites = ConcurrentHashMap.newKeySet();
    private final AtomicReference<Runnable> beforeTheClose = new AtomicReference<>(NOTHING);
    private final ScheduledExecutorService wire = Executors.newSingleThreadScheduledExecutor();

    private NodeId leaver;
    private NodeId staying;
    private NodeId missed;
    private NodeId writer;
    private NodeId outsider;

    private record Member(DHTNode node, DHTRebalancer rebalancer, DHTAntiEntropy antiEntropy, DistributedDHTClient client) {}

    @BeforeEach
    void form() {
        var ids = IntStream.range(0, 5).mapToObj(i -> new NodeId("node-" + i)).toList();
        ids.forEach(id -> members.put(id, member(id, ids)));
        var replicas = members.get(ids.getFirst()).node().ring().nodesFor(KEY, CONFIG.replicationFactor());
        var others = ids.stream().filter(id -> !replicas.contains(id)).toList();
        leaver = replicas.get(0);
        staying = replicas.get(1);
        missed = replicas.get(2);
        writer = others.get(0);
        outsider = others.get(1);
        leaving.add(leaver);
        deafToWrites.add(missed);
    }

    @AfterEach
    void stop() {
        wire.shutdownNow();
    }

    @Test
    @Timeout(60)
    void put_acknowledgedByTheLeavingReplicaBeforeItsClose_isOnTwoStayingNodes() {
        var acknowledged = new AtomicReference<Result<?>>();
        beforeTheClose.set(() -> acknowledged.set(client().put(KEY, VALUE).await()));

        var report = pushAndLeave();

        assertThat(acknowledged.get().isSuccess()).as("put before the close: %s", acknowledged).isTrue();
        assertThat(report.owed()).as("%s", report).isZero();
        assertThat(stayingHolders(entry -> !entry.tombstone())).hasSizeGreaterThanOrEqualTo(2);
    }

    @Test
    @Timeout(60)
    void remove_acknowledgedByTheLeavingReplicaBeforeItsClose_isOnTwoStayingNodes() {
        List.of(leaver, staying, missed).forEach(this::seed);
        var acknowledged = new AtomicReference<Result<?>>();
        beforeTheClose.set(() -> acknowledged.set(client().remove(KEY).await()));

        var report = pushAndLeave();

        assertThat(acknowledged.get().isSuccess()).as("remove before the close: %s", acknowledged).isTrue();
        assertThat(report.owed()).as("%s", report).isZero();
        assertThat(stayingHolders(DHTMessage.KeyValue::tombstone)).hasSizeGreaterThanOrEqualTo(2);
    }

    /// The copy sits outside the replica set, so the read finds it by its fallback probe and writes it back to the replicas.
    @Test
    @Timeout(60)
    void readRepair_whileAReplicaLeaves_reachesTheLeavingReplica() {
        seed(outsider);

        var read = client().get(KEY).await().or(Option.none());

        assertThat(read.isPresent()).isTrue();
        assertThat(holds(leaver, entry -> !entry.tombstone())).isTrue();
    }

    @Test
    @Timeout(60)
    void put_twoReplicasLeavingAndOpen_isAcknowledged() {
        leaving.add(staying);

        var written = client().put(KEY, VALUE).await();

        assertThat(written.isSuccess()).as("%s", written).isTrue();
    }

    @Test
    @Timeout(60)
    void put_twoReplicasLeavingAndClosed_isRefused() {
        leaving.add(staying);
        deafToWrites.clear();
        List.of(leaver, staying).forEach(id -> members.get(id).node().storage().closeToWrites());

        var written = client().put(KEY, VALUE).await();

        assertThat(written.isFailure()).as("%s", written).isTrue();
    }

    private DistributedDHTClient client() {
        return members.get(writer).client();
    }

    /// The leaving node's push to its end, then the node is gone: only the other members are asked afterwards.
    private DeparturePushReport pushAndLeave() {
        var window = DepartureWindow.departureWindow(Time.nanos() + timeSpan(10).seconds().nanos());

        return members.get(leaver).rebalancer()
                      .pushOnDeparture(window, DeparturePushTuning.DEFAULT, () -> Set.copyOf(leaving), (_, _) -> {})
                      .await(timeSpan(20).seconds())
                      .unwrap();
    }

    private Set<NodeId> stayingHolders(Predicate<DHTMessage.KeyValue> expected) {
        return members.keySet().stream()
                      .filter(id -> !leaving.contains(id))
                      .filter(id -> holds(id, expected))
                      .collect(Collectors.toSet());
    }

    private boolean holds(NodeId id, Predicate<DHTMessage.KeyValue> expected) {
        return members.get(id).node().storage().getEntry(KEY).await().or(Option.none())
                      .filter(expected)
                      .isPresent();
    }

    private void seed(NodeId id) {
        members.get(id).node().putLocal(KEY, VALUE).await();
    }

    private Member member(NodeId id, List<NodeId> ids) {
        var ring = ConsistentHashRing.<NodeId>consistentHashRing();
        ids.forEach(ring::addNode);
        var node = dhtNode(id, closingLate(id, memoryStorageEngine()), ring, CONFIG);
        var network = new Wire();

        return new Member(node,
                          dhtRebalancer(node, network, CONFIG),
                          dhtAntiEntropy(node, network, CONFIG, leaving::contains),
                          distributedDHTClient(node, network, CONFIG));
    }

    /// The leaving node's store, which runs `beforeTheClose` as the last thing before it closes to writes.
    private StorageEngine closingLate(NodeId id, StorageEngine delegate) {
        return (StorageEngine) Proxy.newProxyInstance(StorageEngine.class.getClassLoader(),
                                                      new Class<?>[]{StorageEngine.class},
                                                      (_, method, args) -> invoke(id, delegate, method, args));
    }

    private Object invoke(NodeId id, StorageEngine delegate, Method method, Object[] args) throws Throwable {
        if (id.equals(leaver) && method.getName().equals("closeToWrites")) {
            beforeTheClose.getAndSet(NOTHING).run();
        }

        try {
            return method.invoke(delegate, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private void route(NodeId target, ProtocolMessage message) {
        var member = members.get(target);

        switch (message) {
            case DHTMessage.PutRequest request when hears(target) ->
                member.node().handlePutRequest(request, response -> transmit(request.sender(), response));
            case DHTMessage.PutResponse response -> member.client().onPutResponse(response);
            case DHTMessage.RemoveRequest request when hears(target) ->
                member.node().handleRemoveRequest(request, response -> transmit(request.sender(), response));
            case DHTMessage.RemoveResponse response -> member.client().onRemoveResponse(response);
            case DHTMessage.GetRequest request ->
                member.node().handleGetRequest(request, response -> transmit(request.sender(), response));
            case DHTMessage.GetResponse response -> member.client().onGetResponse(response);
            case DHTMessage.ExistsRequest request ->
                member.node().handleExistsRequest(request, response -> transmit(request.sender(), response));
            case DHTMessage.ExistsResponse response -> member.client().onExistsResponse(response);
            case DHTMessage.MigrationDataResponse response -> member.antiEntropy().onMigrationDataResponse(response);
            case DHTMessage.MigrationDataAck ack -> member.rebalancer().onMigrationDataAck(ack);
            default -> { }
        }
    }

    private boolean hears(NodeId target) {
        return !deafToWrites.contains(target);
    }

    private Promise<WriteOutcome> transmit(NodeId target, ProtocolMessage message) {
        wire.execute(() -> route(target, message));

        return Promise.success(new WriteOutcome.Sent(target));
    }

    /// Every node knows who is leaving: `livePeers` is without them, `runningPeers` has everyone.
    private final class Wire implements DHTNetwork {
        @Override
        public Promise<WriteOutcome> send(NodeId target, ProtocolMessage message) {
            return transmit(target, message);
        }

        @Override
        public Set<NodeId> livePeers() {
            return members.keySet().stream().filter(id -> !leaving.contains(id)).collect(Collectors.toSet());
        }

        @Override
        public Set<NodeId> runningPeers() {
            return Set.copyOf(members.keySet());
        }
    }
}
