/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.pragmatica.dht;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.io.TimeSpan;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.DHTAntiEntropy.dhtAntiEntropy;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DHTRebalancer.dhtRebalancer;
import static org.pragmatica.dht.DistributedDHTClient.distributedDHTClient;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #3256: a node drains while a client keeps writing new keys, 100 a second, from before the drain until it has ended. Writers keep
/// choosing the draining node, so every inventory re-read can find new keys, and the exit needs one that finds none it cannot rely
/// on. Five real nodes (RF 3, W 2) over an in-process wire with a one-way delay; the push runs with its production tuning.
class DepartureDrainUnderWritesTest {
    private static final DHTConfig CONFIG = new DHTConfig(3, 2, 2, timeSpan(5).seconds());
    private static final TimeSpan WINDOW = timeSpan(30).seconds();
    private static final long WRITE_PERIOD_MS = 10;
    private static final int SEEDED = 500;
    private static final NodeId DRAINER = new NodeId("node-0");
    private static final NodeId WRITER = new NodeId("node-1");

    private final Map<NodeId, Member> members = new ConcurrentHashMap<>();
    private final List<byte[]> acked = new CopyOnWriteArrayList<>();
    private final List<Promise<?>> writes = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService wire = Executors.newSingleThreadScheduledExecutor();
    private final ScheduledExecutorService writer = Executors.newSingleThreadScheduledExecutor();

    private record Member(DHTNode node, DHTRebalancer rebalancer, DHTAntiEntropy antiEntropy, DistributedDHTClient client) {}

    private record Drain(DeparturePushReport report, long millis, int writes) {}

    @AfterEach
    void stop() {
        writer.shutdownNow();
        wire.shutdownNow();
    }

    @Test
    @Timeout(90)
    void drainUnderNewKeyWrites_oneMillisecondWire_completesBeforeTheDeadline() {
        assertCompleted(drainUnderWrites(timeSpan(1).millis()));
    }

    @Test
    @Timeout(90)
    void drainUnderNewKeyWrites_fiveMillisecondWire_completesBeforeTheDeadline() {
        assertCompleted(drainUnderWrites(timeSpan(5).millis()));
    }

    @Test
    @Timeout(90)
    void drainUnderNewKeyWrites_twentyMillisecondWire_completesBeforeTheDeadline() {
        assertCompleted(drainUnderWrites(timeSpan(20).millis()));
    }

    private void assertCompleted(Drain drain) {
        assertThat(drain.report().enumeratedKeys()).as("the drain met keys written after its first inventory: %s", drain)
                                                   .isGreaterThan(seededOn(DRAINER));
        assertThat(drain.report().owed()).as("%s", drain).isZero();
        assertThat(drain.report().dataAtRisk()).as("%s", drain).isFalse();
        assertThat(drain.millis()).as("%s", drain).isLessThan(WINDOW.millis());
        assertThat(acked).as("every acknowledged write is on a node that stays").isNotEmpty().allMatch(this::heldByAStayingNode);
    }

    private Drain drainUnderWrites(TimeSpan oneWay) {
        form(oneWay);
        IntStream.range(0, SEEDED).mapToObj(i -> key("seeded-" + i)).forEach(this::seed);
        var task = writer.scheduleAtFixedRate(this::writeNext, 0, WRITE_PERIOD_MS, TimeUnit.MILLISECONDS);
        pause(300);
        var before = writes.size();
        var start = System.nanoTime();
        var window = DepartureWindow.departureWindow(start + WINDOW.nanos());
        var report = members.get(DRAINER).rebalancer()
                            .pushOnDeparture(window, DeparturePushTuning.DEFAULT, () -> Set.of(DRAINER), (_, _) -> {})
                            .await(WINDOW.plus(timeSpan(10).seconds()))
                            .unwrap();
        var drain = new Drain(report, (System.nanoTime() - start) / 1_000_000, writes.size() - before);
        task.cancel(false);
        List.copyOf(writes).forEach(write -> write.await(timeSpan(10).seconds()));
        System.out.printf("DRAIN-UNDER-WRITES one-way %d ms: %s, seeded on the drainer %d%n", oneWay.millis(), drain, seededOn(DRAINER));

        return drain;
    }

    private void form(TimeSpan oneWay) {
        var ids = IntStream.range(0, 5).mapToObj(i -> new NodeId("node-" + i)).toList();
        ids.forEach(id -> members.put(id, member(id, ids, oneWay)));
    }

    private Member member(NodeId id, List<NodeId> ids, TimeSpan oneWay) {
        var ring = ConsistentHashRing.<NodeId>consistentHashRing();
        ids.forEach(ring::addNode);
        var node = dhtNode(id, memoryStorageEngine(), ring, CONFIG);
        DHTNetwork network = (target, message) -> transmit(target, message, oneWay);

        return new Member(node,
                          dhtRebalancer(node, network, CONFIG),
                          dhtAntiEntropy(node, network, CONFIG, DRAINER::equals),
                          distributedDHTClient(node, network, CONFIG));
    }

    private Promise<WriteOutcome> transmit(NodeId target, ProtocolMessage message, TimeSpan oneWay) {
        wire.schedule(() -> route(members.get(target), message, oneWay), oneWay.nanos(), TimeUnit.NANOSECONDS);

        return Promise.success(new WriteOutcome.Sent(target));
    }

    private void route(Member member, ProtocolMessage message, TimeSpan oneWay) {
        switch (message) {
            case DHTMessage.PutRequest request ->
                member.node().handlePutRequest(request, response -> transmit(request.sender(), response, oneWay));
            case DHTMessage.PutResponse response -> member.client().onPutResponse(response);
            case DHTMessage.ExistsRequest request ->
                member.node().handleExistsRequest(request, response -> transmit(request.sender(), response, oneWay));
            case DHTMessage.ExistsResponse response -> {
                member.client().onExistsResponse(response);
                member.rebalancer().onExistsResponse(response);
            }
            case DHTMessage.MigrationDataResponse response -> member.antiEntropy().onMigrationDataResponse(response);
            case DHTMessage.MigrationDataAck ack -> member.rebalancer().onMigrationDataAck(ack);
            default -> { }
        }
    }

    private void writeNext() {
        var key = key("written-" + writes.size());
        writes.add(members.get(WRITER).client().put(key, key).onSuccess(_ -> acked.add(key)));
    }

    private void seed(byte[] key) {
        replicasOf(key).forEach(id -> members.get(id).node().putLocal(key, key).await());
    }

    private int seededOn(NodeId id) {
        return (int) IntStream.range(0, SEEDED).filter(i -> replicasOf(key("seeded-" + i)).contains(id)).count();
    }

    private List<NodeId> replicasOf(byte[] key) {
        return members.get(WRITER).node().ring().nodesFor(key, CONFIG.replicationFactor());
    }

    private boolean heldByAStayingNode(byte[] key) {
        return members.entrySet().stream()
                      .filter(member -> !member.getKey().equals(DRAINER))
                      .anyMatch(member -> member.getValue().node().getLocal(key).await().or(Option.none()).isPresent());
    }

    private static byte[] key(String name) {
        return name.getBytes(StandardCharsets.UTF_8);
    }

    private static void pause(long millis) {
        Promise.promise(timeSpan(millis).millis(), Result::unitResult).await();
    }
}
