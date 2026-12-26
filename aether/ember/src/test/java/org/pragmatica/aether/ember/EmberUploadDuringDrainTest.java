// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.membership.ntt.DrainProcedure;
import org.pragmatica.aether.deployment.membership.ntt.DrainProcedure.DrainState;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.dht.DHTNode;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.io.TimeSpan;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.pragmatica.testing.PollUntil.pollUntil;


/// #4457: an artifact upload that was acknowledged, before or during a drain, is readable in full after the drained node has
/// left; an upload that cannot keep that is refused with an error, not acknowledged.
///
/// Five cores with the production DHT factors (3 copies, 2 confirm a write). Clients upload through the leader and through a
/// follower that stays, without a pause, while two other followers are drained by two commands sent back to back.
///
/// Why this level: the upload route (forwarded to the owner of the deployment task group), the drain route with its queue on
/// the leader, and the departure push of an assembled node meet only in a running cluster; one JVM is the cheapest one.
///
/// Reading the bytes back cannot show a missing departure push on its own: two of the three copies stay, and catch-up restores
/// the third one later. What the push owes is that the third copy exists BEFORE the node leaves, so that is asserted at the moment
/// the drain ends: every block the drained node held has all its copies on the nodes that stay.
@PortBudget
class EmberUploadDuringDrainTest {
    private static final int CLUSTER_SIZE = 5;
    private static final int SLOTS = 2 * CLUSTER_SIZE;
    private static final int MGMT_OFFSET = 40;
    private static final int APP_HTTP_OFFSET = 80;
    private static final EmberTestPorts.Block PORTS = new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST,
                                                                               EmberTestPorts.POOL_LAST,
                                                                               EmberTestPorts.POOL_STEP,
                                                                               SLOTS,
                                                                               MGMT_OFFSET,
                                                                               APP_HTTP_OFFSET);
    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(180).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final TimeSpan READ_BOUND = TimeSpan.timeSpan(10).seconds();
    /// Longer than the store's own 30 s limit for one upload, so a slow upload is answered by the server, not cut by the client.
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(45);
    private static final Duration FORMATION_BUDGET = Duration.ofSeconds(90);
    private static final Duration DRAINS_BUDGET = Duration.ofSeconds(120);
    private static final Duration READABLE_BUDGET = Duration.ofSeconds(60);
    private static final Duration READ_AGAIN_AFTER = Duration.ofMillis(200);
    /// Longer than everything the uploads run beside; the loop ends when the test tells it to.
    private static final Duration UPLOADING_BUDGET = Duration.ofMinutes(5);
    private static final Duration UPLOAD_PAUSE = Duration.ofMillis(100);
    private static final Duration SAMPLE = Duration.ofMillis(5);
    private static final int UPLOADS_BEFORE = 6;
    /// Four blocks and the manifest: an artifact is spread over several partitions.
    private static final int ARTIFACT_BYTES = 200 * 1024;
    private static final String BLOCK_PREFIX = "artifacts-blocks";

    private final AtomicInteger sequence = new AtomicInteger();
    private final AtomicBoolean uploading = new AtomicBoolean(true);
    private final List<Upload> uploads = new CopyOnWriteArrayList<>();
    private EmberCluster cluster;

    private record Upload(int number, String via, long startedAt, long answeredAt, Answer answer) {
        static Upload upload(int number, String via, long startedAt, Answer answer) {
            return new Upload(number, via, startedAt, System.currentTimeMillis(), answer);
        }

        boolean acknowledged() {
            return answer.status() / 100 == 2;
        }

        @Override
        public String toString() {
            return "#" + number + " via " + via + " -> " + answer;
        }
    }

    /// The HTTP answer; status -1 means no answer was received.
    private record Answer(int status, String body) {
        static Answer answer(int status, String body) {
            return new Answer(status, body);
        }
    }

    /// What the two drains did: their end times, samples at which both ran, and blocks short of copies at each end.
    private record Drains(long firstEnd, long secondEnd, List<String> overlaps, List<String> shortAtFirst, List<String> shortAtSecond) {
        static Drains drains(long firstEnd, long secondEnd, List<String> overlaps, List<String> shortAtFirst, List<String> shortAtSecond) {
            return new Drains(firstEnd, secondEnd, overlaps, shortAtFirst, shortAtSecond);
        }
    }

    @AfterEach
    void tearDown() {
        uploading.set(false);

        if (cluster != null) {
            assertThat(cluster.stop().await(STOP_BOUND).fold(Cause::message, _ -> "stopped")).isEqualTo("stopped");
        }
    }

    @Test
    @Timeout(420)
    void acknowledgedUploads_areReadableInFull_afterTwoQueuedDrains() throws InterruptedException {
        start();
        var leaderId = cluster.currentLeader().unwrap();
        var leader = cluster.getNode(leaderId).unwrap();
        var followers = cluster.allNodes()
                               .stream()
                               .filter(node -> !idOf(node).equals(leaderId))
                               .toList();
        var follower = followers.getFirst();
        var first = followers.get(2);
        var second = followers.get(3);
        var staying = List.of(leader, follower, followers.get(1));
        var leaderPort = managementPortOf(leader);
        var followerPort = managementPortOf(follower);

        EmberLeaderDrainTest.awaitFollowersReady(leader, followers.stream().map(EmberUploadDuringDrainTest::idOf).toList());
        for (int i = 0; i < UPLOADS_BEFORE; i++) {
            upload("leader", leaderPort);
            upload("follower", followerPort);
        }

        assertThat(uploads).as("arming: every upload before the drains is acknowledged").allMatch(Upload::acknowledged);
        assertThat(blocksOf(first)).as("arming: the first node to leave holds blocks").isNotEmpty();
        assertThat(blocksOf(second)).as("arming: the second node to leave holds blocks").isNotEmpty();

        var clients = List.of(Thread.startVirtualThread(() -> uploadUntilStopped("leader", leaderPort)),
                              Thread.startVirtualThread(() -> uploadUntilStopped("follower", followerPort)));
        var drains = drainBoth(leaderPort, first, second);

        awaitCondition("both drained nodes have left",
                       DRAINS_BUDGET,
                       () -> cluster.getNode(idOf(first)).isEmpty() && cluster.getNode(idOf(second)).isEmpty());
        uploading.set(false);
        for (var client : clients) {
            client.join();
        }

        var unanswered = uploads.stream().filter(upload -> upload.answer().status() < 0).toList();
        var acknowledged = uploads.stream().filter(Upload::acknowledged).toList();

        System.out.println("T4457 uploads=" + uploads.size() + " acknowledged=" + acknowledged.size() + " refused="
                           + uploads.stream().filter(upload -> !upload.acknowledged()).toList());
        assertThat(drains.overlaps()).as("the second drain starts only after the first has ended").isEmpty();
        assertThat(unanswered).as("an upload is acknowledged or refused, never left without an answer").isEmpty();
        assertThat(acknowledgedDuring(acknowledged, "leader", drains)).as("arming: uploads through the leader ran during the drains").isPositive();
        assertThat(acknowledgedDuring(acknowledged, "follower", drains)).as("arming: uploads through the follower ran during the drains")
                  .isPositive();
        assertThat(drains.shortAtFirst()).as("blocks of the first drained node without all copies on the staying nodes when its drain ended")
                  .isEmpty();
        assertThat(drains.shortAtSecond()).as("blocks of the second drained node without all copies on the staying nodes when its drain ended")
                  .isEmpty();
        assertReadableInFull(staying, acknowledged);
    }

    /// Both commands back to back, then samples of the two drain procedures until both have ended.
    private Drains drainBoth(int port, AetherNode first, AetherNode second) {
        var firstProcedure = EmberLeaderDrainTest.drainProcedureOf(first);
        var secondProcedure = EmberLeaderDrainTest.drainProcedureOf(second);
        var firstBlocks = blocksOf(first);

        var startedAt = System.currentTimeMillis();
        assertAdmitted(port, first);
        assertAdmitted(port, second);

        var overlaps = new ArrayList<String>();

        awaitCondition("the first drain ends", DRAINS_BUDGET, () -> endedAlone(firstProcedure, secondProcedure, overlaps));
        var firstEnd = System.currentTimeMillis();
        var secondBlocks = blocksOf(second);
        var shortAtFirst = shortOfCopies(firstBlocks, Set.of(idOf(first)));

        awaitCondition("the second drain ends", DRAINS_BUDGET, () -> secondProcedure.state() == DrainState.EXITED);
        var secondEnd = System.currentTimeMillis();
        var shortAtSecond = shortOfCopies(secondBlocks, Set.of(idOf(first), idOf(second)));

        System.out.println("T4457 first drain ended t+" + (firstEnd - startedAt) + " ms (" + firstBlocks.size()
                           + " blocks), second t+" + (secondEnd - startedAt) + " ms (" + secondBlocks.size() + " blocks)");

        return Drains.drains(firstEnd, secondEnd, overlaps, shortAtFirst, shortAtSecond);
    }

    /// The first procedure is read before the second: a second drain seen running then started before the first had ended.
    private static boolean endedAlone(DrainProcedure first, DrainProcedure second, List<String> overlaps) {
        var firstState = first.state();
        var secondState = second.state();

        if (firstState != DrainState.EXITED && secondState != DrainState.INACTIVE) {
            overlaps.add("first=" + firstState + " second=" + secondState);
        }

        return firstState == DrainState.EXITED;
    }

    private static void assertAdmitted(int port, AetherNode node) {
        var answer = exchange(port, "/api/v1/nodes/drain/" + idOf(node), "POST", HttpRequest.BodyPublishers.noBody());

        assertThat(answer.status()).as("the drain of " + idOf(node) + " is admitted, answered: " + answer).isEqualTo(200);
    }

    /// The given blocks that fewer than three of the nodes outside `left` hold.
    private List<String> shortOfCopies(Set<String> blocks, Set<String> left) {
        var copies = new HashMap<String, Integer>();

        cluster.allNodes()
               .stream()
               .filter(node -> !left.contains(idOf(node)))
               .map(EmberUploadDuringDrainTest::blocksOf)
               .forEach(held -> held.forEach(block -> copies.merge(block, 1, Integer::sum)));

        return blocks.stream()
                     .filter(block -> copies.getOrDefault(block, 0) < DHTConfig.DEFAULT.replicationFactor())
                     .map(block -> block + " copies=" + copies.getOrDefault(block, 0))
                     .toList();
    }

    /// The artifact blocks in the node's own DHT store (not the memory and disk tiers in front of the DHT).
    private static Set<String> blocksOf(AetherNode node) {
        return dhtNode(node).storage()
                            .entries()
                            .await(READ_BOUND)
                            .unwrap()
                            .stream()
                            .filter(entry -> !entry.tombstone())
                            .map(entry -> new String(entry.key(), StandardCharsets.UTF_8))
                            .filter(key -> key.startsWith(BLOCK_PREFIX))
                            .collect(Collectors.toSet());
    }

    private static long acknowledgedDuring(List<Upload> acknowledged, String via, Drains drains) {
        return acknowledged.stream()
                           .filter(upload -> upload.via().equals(via))
                           .filter(upload -> upload.answeredAt() > drains.firstEnd() - 1_000L && upload.startedAt() < drains.secondEnd())
                           .count();
    }

    private void uploadUntilStopped(String via, int port) {
        pollUntil(() -> uploadedAndGoOn(via, port), goOn -> !goOn, UPLOADING_BUDGET, UPLOAD_PAUSE);
    }

    private boolean uploadedAndGoOn(String via, int port) {
        upload(via, port);

        return uploading.get();
    }

    private void upload(String via, int port) {
        var number = sequence.incrementAndGet();
        var name = "probe-" + number;
        var startedAt = System.currentTimeMillis();
        var answer = exchange(port,
                              "/repository/org/aether/drain/" + name + "/1.0.0/" + name + "-1.0.0.jar",
                              "PUT",
                              HttpRequest.BodyPublishers.ofByteArray(content(number)));

        uploads.add(Upload.upload(number, via, startedAt, answer));
    }

    /// Different for every artifact, so no two share a block.
    private static byte[] content(int number) {
        var bytes = new byte[ARTIFACT_BYTES];

        new Random(number).nextBytes(bytes);

        return bytes;
    }

    /// Read on every staying node by its own store, not by the route: the route forwards to the one node that ran the uploads and
    /// has the bytes in its local tiers. A read may be refused until catch-up has ended, so each one is repeated for a bounded time.
    private static void assertReadableInFull(List<AetherNode> staying, List<Upload> acknowledged) {
        var missing = pollUntil(() -> notFull(staying, acknowledged), Map::isEmpty, READABLE_BUDGET, READ_AGAIN_AFTER).finalValue();

        assertThat(missing).as("acknowledged uploads that a staying node cannot read in full after the drained nodes left")
                  .isEqualTo(Map.of());
    }

    /// One pass over every staying node and every upload: what each read answered where it was not the whole artifact.
    private static Map<String, String> notFull(List<AetherNode> staying, List<Upload> acknowledged) {
        var missing = new HashMap<String, String>();

        for (var node : staying) {
            for (var upload : acknowledged) {
                var outcome = read(node, upload.number());

                if (!outcome.equals("full")) {
                    missing.put(upload + " on " + idOf(node), outcome);
                }
            }
        }

        return missing;
    }

    private static String read(AetherNode node, int number) {
        return node.artifactStore()
                   .resolve(Artifact.artifact("org.aether.drain:probe-" + number + ":1.0.0").unwrap())
                   .await(READ_BOUND)
                   .fold(Cause::message, bytes -> Arrays.equals(bytes, content(number)) ? "full" : "other bytes, length " + bytes.length);
    }

    private void start() {
        cluster = EmberTestPorts.startedCluster(PORTS, EmberUploadDuringDrainTest::placedCluster, START_BOUND);
        awaitCondition("a leader is elected", FORMATION_BUDGET, () -> cluster.getLeaderManagementPort().isPresent());
        awaitCondition("every DHT node has its replication factors",
                       FORMATION_BUDGET,
                       () -> cluster.allNodes().stream().map(EmberUploadDuringDrainTest::dhtNode).allMatch(DHTNode::replicationResolved));
        awaitCondition("every node is ready", FORMATION_BUDGET, () -> cluster.allNodes().stream().allMatch(AetherNode::isReady));
    }

    /// The harness default keeps every key on every node, where a drain has nothing to push.
    private static EmberCluster placedCluster(int basePort) {
        var created = emberCluster(CLUSTER_SIZE, basePort, basePort + MGMT_OFFSET, basePort + APP_HTTP_OFFSET, "updrain");

        created.withDhtReplication(DHTConfig.DEFAULT);

        return created;
    }

    private int managementPortOf(AetherNode node) {
        return cluster.status()
                      .nodes()
                      .stream()
                      .filter(status -> status.id().equals(idOf(node)))
                      .findFirst()
                      .orElseThrow()
                      .mgmtPort();
    }

    private static String idOf(AetherNode node) {
        return node.self().id();
    }

    private static DHTNode dhtNode(AetherNode node) {
        return node.dhtNode().unwrap();
    }

    private static Answer exchange(int port, String path, String method, HttpRequest.BodyPublisher body) {
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://127.0.0.1:" + port + path))
                                 .timeout(REQUEST_TIMEOUT)
                                 .method(method, body)
                                 .build();

        try (var client = HttpClient.newBuilder().connectTimeout(REQUEST_TIMEOUT).build()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());

            return Answer.answer(response.statusCode(), response.body());
        } catch (Exception e) {
            return Answer.answer(-1, e.toString());
        }
    }

    private static void awaitCondition(String what, Duration budget, BooleanSupplier condition) {
        pollUntil(condition::getAsBoolean, met -> met, budget, SAMPLE).assertMet(what);
    }
}
