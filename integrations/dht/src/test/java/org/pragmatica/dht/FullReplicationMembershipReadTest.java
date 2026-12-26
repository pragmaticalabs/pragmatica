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

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.AcceptingNetwork.accepting;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DistributedDHTClient.distributedDHTClient;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.testing.PollUntil.pollUntil;

/// FULL replication: an acknowledged write is read through the client while the holders of the value answer late.
/// The guarantee covers an unchanged membership and any single join or leave. Two or more changes without repair are
/// not covered: the two-join case below passes only because a 2-node write is held by both original nodes.
@Timeout(60)
class FullReplicationMembershipReadTest {
    private static final byte[] KEY = "key".getBytes(StandardCharsets.UTF_8);
    private static final byte[] VALUE = "value".getBytes(StandardCharsets.UTF_8);

    private static final Duration EARLY_ANSWER_WINDOW = Duration.ofMillis(500);

    private record Member(DHTNode node, DistributedDHTClient client) {}

    private record Held(NodeId target, ProtocolMessage message) {}

    private final Map<NodeId, Member> members = new ConcurrentHashMap<>();
    private final Set<NodeId> deaf = ConcurrentHashMap.newKeySet();
    private final Set<NodeId> slow = ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<Held> held = new ConcurrentLinkedQueue<>();

    @Test
    void get_unchangedMembership_returnsAcknowledgedValue() {
        form(3);
        ackedPutMissedBy(2);

        assertThat(readWhileHoldersAreSlow(2, 0, 1)).isEqualTo("value");
    }

    @Test
    void get_oneHolderLeavesThreeToTwo_returnsAcknowledgedValue() {
        form(3);
        ackedPutMissedBy(2);
        leave(0);

        assertThat(readWhileHoldersAreSlow(2, 1)).isEqualTo("value");
    }

    @Test
    void get_oneNodeJoinsThreeToFour_returnsAcknowledgedValue() {
        form(3);
        ackedPutMissedBy(2);
        join(3);

        assertThat(readWhileHoldersAreSlow(3, 0, 1)).isEqualTo("value");
    }

    @Test
    void get_oneNodeJoinsWhilePutInFlight_returnsAcknowledgedValue() {
        form(3);
        deaf.add(id(2));
        slow.add(id(1));
        var put = members.get(id(0)).client().put(KEY, VALUE);
        join(3);
        release();

        assertThat(put.await().isSuccess()).as("acknowledged").isTrue();
        deaf.clear();
        assertThat(readWhileHoldersAreSlow(3, 0, 1)).isEqualTo("value");
    }

    @Test
    void get_twoNodesJoinAfterWriteHeldByBothNodes_returnsAcknowledgedValue() {
        form(2);
        assertThat(members.get(id(0)).client().put(KEY, VALUE).await().isSuccess()).as("acknowledged").isTrue();
        join(2);
        join(3);

        assertThat(readWhileHoldersAreSlow(3, 0, 1)).isEqualTo("value");
    }

    private void ackedPutMissedBy(int index) {
        deaf.add(id(index));
        assertThat(members.get(id(0)).client().put(KEY, VALUE).await().isSuccess()).as("acknowledged").isTrue();
        deaf.clear();
        assertThat(holds(0) && holds(1) && !holds(index)).as("held by exactly nodes 0 and 1").isTrue();
    }

    private boolean holds(int index) {
        return members.get(id(index)).node().getLocal(KEY).await().or(Option.<byte[]>none()).isPresent();
    }

    private String readWhileHoldersAreSlow(int reader, int... holders) {
        IntStream.of(holders).forEach(holder -> slow.add(id(holder)));
        var read = members.get(id(reader)).client().get(KEY);

        // the holders' answers stay held while the other replicas vote; a too small quorum resolves the read here
        pollUntil(read::isResolved, resolved -> resolved, EARLY_ANSWER_WINDOW);
        release();

        return read.await(timeSpan(10).seconds())
                   .fold(cause -> "failed: " + cause.message(),
                         found -> found.map(bytes -> new String(bytes, StandardCharsets.UTF_8)).or("ABSENT"));
    }

    private void release() {
        slow.clear();
        for (var next = held.poll(); next != null; next = held.poll()) {
            route(next.target(), next.message());
        }
    }

    private static NodeId id(int index) {
        return new NodeId("node-" + index);
    }

    private void form(int size) {
        var ids = IntStream.range(0, size).mapToObj(FullReplicationMembershipReadTest::id).toList();
        ids.forEach(id -> members.put(id, member(id, ids)));
    }

    private void join(int index) {
        members.values().forEach(member -> member.node().changeRing(ring -> ring.addNode(id(index))));
        members.put(id(index), member(id(index), IntStream.rangeClosed(0, index).mapToObj(FullReplicationMembershipReadTest::id).toList()));
    }

    private void leave(int index) {
        members.remove(id(index));
        members.values().forEach(member -> member.node().changeRing(ring -> ring.removeNode(id(index))));
    }

    private Member member(NodeId id, List<NodeId> ids) {
        var ring = ConsistentHashRing.<NodeId>consistentHashRing();
        ids.forEach(ring::addNode);
        var node = dhtNode(id, memoryStorageEngine(), ring, DHTConfig.FULL);

        return new Member(node, distributedDHTClient(node, accepting(this::deliver), DHTConfig.FULL));
    }

    private void deliver(NodeId target, ProtocolMessage message) {
        if (deaf.contains(target)) {
            return;
        }
        if (slow.contains(target)) {
            held.add(new Held(target, message));
        } else {
            route(target, message);
        }
    }

    private void route(NodeId target, ProtocolMessage message) {
        Option.option(members.get(target)).onPresent(member -> handle(member, message));
    }

    private void handle(Member member, ProtocolMessage message) {
        switch (message) {
            case DHTMessage.PutRequest request -> member.node().handlePutRequest(request, response -> deliver(request.sender(), response));
            case DHTMessage.PutResponse response -> member.client().onPutResponse(response);
            case DHTMessage.GetRequest request -> member.node().handleGetRequest(request, response -> deliver(request.sender(), response));
            case DHTMessage.GetResponse response -> member.client().onGetResponse(response);
            default -> { }
        }
    }
}
