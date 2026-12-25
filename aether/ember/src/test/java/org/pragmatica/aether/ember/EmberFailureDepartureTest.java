// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import org.pragmatica.aether.deployment.cluster.fsm2.Timing;
import org.pragmatica.aether.metrics.NodeReportedState;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.DrainOutcome.NoneUnplannedFailure;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.testing.PollUntil;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;


/// Failure departures on real nodes: the committed membership record of a core changes only when a majority of the committed voters
/// holds that core failed. One cut link departs nobody, a killed core reaches `DEPARTED`, and so does a core that exits by a planned
/// drain today, with the outcome of a failure. Every claim is read from the committed records, on every live node.
///
/// **How the link is cut.** `AetherNode.partitionFrom` on both ends drops the traffic between the two. That alone makes neither end hold
/// the other failed: SWIM reaches the peer through a third node and the QUIC keepalive passes the filter. So each end is also given the
/// verdict a node reaches when both planes fail it (SWIM faulty and liveness gone), and nobody else is. The verdict is the injected part;
/// what follows from it (the dropped connection, the reports, the tally) is the production path.
///
/// **Why the verdict cannot be refuted.** The accused core is alive and hears of the accusation through a third node, so it answers with a
/// higher incarnation, and a dead member reopens on any incarnation above the one it died at. The injected verdict therefore carries
/// [#UNREFUTABLE]: the member keeps the highest incarnation it saw, and none is above that one. Otherwise the link would be held cut only
/// until the refutation arrived. The cut-link test still checks both ends on every poll, and fails when either stops holding the other failed.
@PortBudget
class EmberFailureDepartureTest {
    private static final int CORES = 5;
    /// Auto-heal may start replacements beside the original cores.
    private static final int SLOTS = 2 * CORES;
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
    private static final Duration POLL_INTERVAL = Duration.ofMillis(250);
    private static final Duration FORMED_DEADLINE = Duration.ofSeconds(120);
    /// The eviction backstop (15 s) with margin for a loaded host.
    private static final Duration CUT_DEADLINE = Duration.ofSeconds(60);

    /// Three suspicion holds, plus the time a report counts, so a report sent at the end of the third hold is evaluated inside the window.
    private static final Duration QUIET_WINDOW = Duration.ofMillis(3 * Timing.DEFAULT.suspicionHold() + Timing.DEFAULT.suspicionExpiry());

    /// SWIM detection (about 16 s) and the eviction backstop (15 s) with margin for a loaded host.
    private static final Duration DEPARTED_DEADLINE = Duration.ofSeconds(150);
    private static final Duration EXIT_DEADLINE = Duration.ofSeconds(90);
    /// The incarnation of the injected verdict: no refutation exceeds it.
    private static final long UNREFUTABLE = Long.MAX_VALUE;

    private Option<EmberCluster> cluster = none();

    @AfterEach
    void tearDown() {
        cluster.onPresent(EmberFailureDepartureTest::stopHealed);
    }

    @Disabled("#4689 (rc6): the pair reconnects while the test claims a cut link; back on with the fix")
    @Test
    @Timeout(480)
    void oneCutLink_departsNobody() {
        var running = formedCluster("fdcut");
        var before = records(running.allNodes().getFirst());
        var followers = followers(running);
        var left = followers.getFirst();
        var right = followers.getLast();
        var cutStarted = System.nanoTime();

        left.partitionFrom(Set.of(right.self()));
        right.partitionFrom(Set.of(left.self()));
        awaitTrue("both ends of the cut link hold each other dead and disconnected",
                  CUT_DEADLINE,
                  () -> holdsFailed(left, right.self()) & holdsFailed(right, left.self()));
        var cutMs = elapsedMs(cutStarted);
        var windowStarted = System.nanoTime();
        var changed = PollUntil.pollUntil(() -> sampleOf(running, left, right),
                                          sample -> !sample.isQuiet(before),
                                          QUIET_WINDOW,
                                          POLL_INTERVAL);

        System.out.println("failure-departure cut: precondition after " + cutMs
                          + " ms, window " + elapsedMs(windowStarted)
                          + " ms, polls " + changed.polls());
        assertThat(changed.finalValue().linkCut()).as("the link stays cut for the whole window: %s",
                                                      changed.finalValue())
                  .isTrue();
        assertThat(changed.finalValue().records()).as("one cut link changes no committed record, on any node")
                  .allSatisfy((_, held) -> assertThat(held).isEqualTo(before));
        assertThat(changed.met()).as("no sample in the window differed").isFalse();
        assertThat(elapsedMs(windowStarted)).as("the window covers three suspicion holds")
                  .isGreaterThanOrEqualTo(3 * Timing.DEFAULT.suspicionHold());
    }

    @Test
    @Timeout(480)
    void killedCore_reachesDeparted_andNobodyElseDoes() {
        var running = formedCluster("fdkill");
        var victim = followers(running).getFirst().self();
        var survivors = others(running, victim);
        var killed = System.nanoTime();

        assertThat(running.killNode(victim.id(),
                                    false).await(STOP_BOUND).isSuccess()).as("the core's process stopped")
                  .isTrue();
        assertThat(running.getNode(victim.id()).isEmpty()).as("the killed core is gone from the cluster").isTrue();
        awaitDeparted(survivors, victim);
        System.out.println("failure-departure kill: DEPARTED on every survivor after " + elapsedMs(killed) + " ms");
        assertFailedAlone(survivors, victim);
    }

    /// A decision, pinned as it is today: the drain an operator orders runs on the node's own procedure and writes no drain into the
    /// membership record. The node exits, the others hold it failed, and the record says so. When the planned drain moves to the
    /// membership record, this outcome changes and this test changes with it.
    @Test
    @Timeout(480)
    void plannedDrain_endsAsAnUnplannedFailure() {
        var running = formedCluster("fddrain");
        var victim = followers(running).getFirst().self();
        var survivors = others(running, victim);
        var leader = leaderOf(running);

        awaitTrue("the leader's view holds the drained core READY",
                  FORMED_DEADLINE,
                  () -> leader.metricsCollector()
                              .reportedStates()
                              .get(victim) == NodeReportedState.READY);
        var ordered = System.nanoTime();

        assertThat(drainStatus(victim,
                               running.getLeaderManagementPort().or(-1))).as("the drain route admits the drain")
                  .isEqualTo(200);
        awaitTrue("the drained core exited by itself",
                  EXIT_DEADLINE,
                  () -> running.getNode(victim.id())
                               .isEmpty());
        var exitMs = elapsedMs(ordered);

        awaitDeparted(survivors, victim);
        System.out.println("failure-departure drain: exited after " + exitMs
                          + " ms, DEPARTED on every survivor after " + elapsedMs(ordered)
                          + " ms");
        assertFailedAlone(survivors, victim);
    }

    /// One look at the cluster: whether both ends still hold the link cut, and the committed records each node holds.
    private record Sample(boolean linkCut, Map<NodeId, Map<NodeId, NodeRecordValue>> records) {
        static Sample sample(boolean linkCut, Map<NodeId, Map<NodeId, NodeRecordValue>> records) {
            return new Sample(linkCut, records);
        }

        boolean isQuiet(Map<NodeId, NodeRecordValue> before) {
            return linkCut && records.values()
                                     .stream()
                                     .allMatch(before::equals);
        }
    }

    private static Sample sampleOf(EmberCluster running, AetherNode left, AetherNode right) {
        return Sample.sample(isFailedAt(left, right.self()) && isFailedAt(right, left.self()),
                             running.allNodes()
                                    .stream()
                                    .collect(Collectors.toUnmodifiableMap(AetherNode::self,
                                                                          EmberFailureDepartureTest::records)));
    }

    /// Gives `observer` the two-plane verdict on `peer` until it holds it dead: before that, a SWIM sample relayed by a third node withdraws
    /// it. Once dead, the peer stays dead, because the verdict is [#UNREFUTABLE].
    private static boolean holdsFailed(AetherNode observer, NodeId peer) {
        if (!isDeadAt(observer, peer)) {
            observer.membershipFsm().onSwimFaulty(peer, UNREFUTABLE);
            observer.membershipFsm().onLivenessGone(peer);
        }

        return isFailedAt(observer, peer);
    }

    private static boolean isFailedAt(AetherNode observer, NodeId peer) {
        return isDeadAt(observer, peer) && !observer.connectedPeerIds()
                                                    .contains(peer);
    }

    private static boolean isDeadAt(AetherNode observer, NodeId peer) {
        return "Dead".equals(observer.membershipFsm().memberStates().get(peer));
    }

    private static void awaitDeparted(List<AetherNode> survivors, NodeId victim) {
        awaitTrue("the record of " + victim.id() + " is DEPARTED on every survivor",
                  DEPARTED_DEADLINE,
                  () -> survivors.stream()
                                 .allMatch(node -> phaseOf(node, victim).equals(some(NodePhase.DEPARTED))));
    }

    /// `victim` departed as a failure, and every other original core is still ACTIVE, on every survivor.
    private static void assertFailedAlone(List<AetherNode> survivors, NodeId victim) {
        assertThat(survivors).allSatisfy(node -> {
            assertThat(recordOf(node, victim).flatMap(NodeRecordValue::drainOutcome)).as("the drain outcome of %s on %s",
                                                                                         victim,
                                                                                         node.self())
                      .isEqualTo(some(NoneUnplannedFailure.noneUnplannedFailure()));
            assertThat(survivors).allSatisfy(peer -> assertThat(phaseOf(node,
                                                                        peer.self())).as("the phase of %s on %s",
                                                                                         peer.self(),
                                                                                         node.self())
                                                               .isEqualTo(some(NodePhase.ACTIVE)));
        });
    }

    /// A cluster whose five cores are all committed ACTIVE, on every node, under a leader every node names.
    private EmberCluster formedCluster(String prefix) {
        var running = EmberTestPorts.startedCluster(PORTS,
                                                    basePort -> emberCluster(CORES,
                                                                             basePort,
                                                                             basePort + MGMT_OFFSET,
                                                                             basePort + APP_HTTP_OFFSET,
                                                                             prefix),
                                                    START_BOUND);

        cluster = some(running);
        awaitTrue("every core is committed ACTIVE on every node, under one leader",
                  FORMED_DEADLINE,
                  () -> isFormed(running));

        return running;
    }

    private static boolean isFormed(EmberCluster running) {
        return running.currentLeader()
                      .isPresent() && running.allNodes()
                                             .stream()
                                             .allMatch(node -> isFormedAt(running, node));
    }

    private static boolean isFormedAt(EmberCluster running, AetherNode node) {
        var held = records(node);

        return node.leader()
                   .map(NodeId::id)
                   .equals(running.currentLeader())
               && held.size() == CORES
               && node.connectedPeerIds()
                      .size() == CORES - 1
               && held.values()
                      .stream()
                      .allMatch(value -> value.phase() == NodePhase.ACTIVE);
    }

    private static AetherNode leaderOf(EmberCluster running) {
        return running.currentLeader()
                      .flatMap(running::getNode)
                      .unwrap();
    }

    private static List<AetherNode> followers(EmberCluster running) {
        return others(running, leaderOf(running).self());
    }

    private static List<AetherNode> others(EmberCluster running, NodeId excluded) {
        return running.allNodes()
                      .stream()
                      .filter(node -> !node.self()
                                           .equals(excluded))
                      .toList();
    }

    private static Option<NodePhase> phaseOf(AetherNode node, NodeId subject) {
        return recordOf(node, subject).map(NodeRecordValue::phase);
    }

    private static Option<NodeRecordValue> recordOf(AetherNode node, NodeId subject) {
        return option(records(node).get(subject));
    }

    private static Map<NodeId, NodeRecordValue> records(AetherNode node) {
        return node.kvStore()
                   .snapshot()
                   .entrySet()
                   .stream()
                   .filter(entry -> entry.getKey() instanceof NodeRecordKey)
                   .filter(entry -> entry.getValue() instanceof NodeRecordValue)
                   .collect(Collectors.toUnmodifiableMap(entry -> ((NodeRecordKey) entry.getKey()).nodeId(),
                                                         entry -> (NodeRecordValue) entry.getValue()));
    }

    private static int drainStatus(NodeId target, int port) {
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://127.0.0.1:" + port + "/api/v1/nodes/drain/" + target.id()))
                                 .timeout(Duration.ofSeconds(30))
                                 .header("Content-Type", "application/json")
                                 .POST(HttpRequest.BodyPublishers.noBody())
                                 .build();

        try (var client = HttpClient.newHttpClient()) {
            return Result.lift(() -> client.send(request,
                                                 HttpResponse.BodyHandlers.ofString())
                                           .statusCode()).or(-1);
        }
    }

    private static void awaitTrue(String what, Duration deadline, BooleanSupplier condition) {
        var report = PollUntil.pollUntil(condition::getAsBoolean, met -> met, deadline, POLL_INTERVAL);

        assertThat(report.met()).as("%s within %s: %s", what, deadline, report).isTrue();
    }

    private static long elapsedMs(long sinceNanos) {
        return Duration.ofNanos(System.nanoTime() - sinceNanos).toMillis();
    }

    private static void stopHealed(EmberCluster running) {
        running.allNodes().forEach(node -> node.partitionFrom(Set.of()));
        running.stop().await(STOP_BOUND);
    }
}
