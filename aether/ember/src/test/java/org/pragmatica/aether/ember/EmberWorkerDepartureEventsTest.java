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
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import org.pragmatica.aether.api.ClusterEvent;
import org.pragmatica.aether.metrics.NodeReportedState;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.io.TimeSpan;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.assertj.core.api.Assertions.assertThat;


/// #1137 — a worker's departure reaches the cluster event stream. A worker never reaches `MembershipDecision`, so its events come
/// from the FSM's DEAD edge: an announced drain is a `NodeLeft`, a silent death a CRITICAL `NodeFailed`.
///
/// Three cores and two workers, one worker per departure kind. Events are read from the cores. "Leaves in order" is the drain
/// command: a process stop without one is indistinguishable from a crash at this layer (`AlertManager#GRACEFUL_DEPARTURE_CAUSES`).
@PortBudget
class EmberWorkerDepartureEventsTest {
    private static final int CORES = 3;
    private static final int SLOTS = 10;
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
    private static final long BUDGET_MS = 120_000L;

    private EmberCluster cluster;

    @AfterEach
    void tearDown() {
        if (cluster != null) {
            assertThat(cluster.stop().await(STOP_BOUND).fold(Cause::message, _ -> "stopped")).isEqualTo("stopped");
        }
    }

    @Test
    @Timeout(600)
    void drainedWorker_emitsNodeLeft_andNoNodeFailed() {
        start();
        var worker = addWorker();
        var cores = cores(worker);

        awaitDrainable(worker);
        assertThat(drain(worker)).as("drain admitted").startsWith("2");
        awaitCondition(() -> "the drained worker left the cluster",
                       () -> cluster.getNode(worker)
                                    .isEmpty());
        awaitCondition(() -> "a core's event stream carries NodeLeft for the drained worker; held: " + departureEvents(cores,
                                                                                                                       worker),
                       () -> cores.stream()
                                  .anyMatch(core -> hasNodeLeft(core, worker)));
        assertThat(cores.stream().anyMatch(core -> hasNodeFailed(core, worker))).as("a planned drain is not a failure: " + departureEvents(cores,
                                                                                                                                           worker))
                  .isFalse();
    }

    @Test
    @Timeout(600)
    void silentlyDeadWorker_emitsCriticalNodeFailed() {
        start();
        var worker = addWorker();
        var cores = cores(worker);

        assertThat(cluster.blackhole(worker).await(STOP_BOUND).isSuccess()).isTrue();
        awaitCondition(() -> "a core's event stream carries CRITICAL NodeFailed for the dead worker; held: " + departureEvents(cores,
                                                                                                                               worker),
                       () -> cores.stream()
                                  .anyMatch(core -> hasNodeFailed(core, worker)));
    }

    private void start() {
        cluster = EmberTestPorts.startedCluster(PORTS,
                                                basePort -> emberCluster(CORES,
                                                                         basePort,
                                                                         basePort + MGMT_OFFSET,
                                                                         basePort + APP_HTTP_OFFSET,
                                                                         "wdep"),
                                                START_BOUND);
        awaitCondition(() -> "a leader is elected",
                       () -> cluster.getLeaderManagementPort()
                                    .isPresent());
    }

    /// Adds a worker and waits until the leader holds it as a member: a departure the FSM never saw join would prove nothing.
    private String addWorker() {
        var added = cluster.addWorkerNode().await(START_BOUND);

        assertThat(added.isSuccess()).as("the worker process starts").isTrue();
        var worker = added.unwrap();

        awaitCondition(() -> "the leader counts the worker " + worker.id() + " as a member",
                       () -> "Member".equals(leader().membershipFsm().memberStates().get(worker)));

        return worker.id();
    }

    private AetherNode leader() {
        return cluster.getNode(cluster.currentLeader().unwrap())
                      .unwrap();
    }

    private List<AetherNode> cores(String worker) {
        return cluster.allNodes()
                      .stream()
                      .filter(node -> !node.self()
                                           .id()
                                           .equals(worker))
                      .toList();
    }

    private void awaitDrainable(String worker) {
        var id = NodeId.nodeId(worker).unwrap();

        awaitCondition(() -> "the leader's readiness view reports " + worker + " READY",
                       () -> leader().metricsCollector()
                                   .reportedStates()
                                   .get(id) == NodeReportedState.READY);
    }

    private String drain(String worker) {
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://127.0.0.1:" + cluster.getLeaderManagementPort().or(-1)
                                                + "/api/v1/nodes/drain/" + worker))
                                 .timeout(Duration.ofSeconds(30))
                                 .header("Content-Type", "application/json")
                                 .POST(HttpRequest.BodyPublishers.noBody())
                                 .build();

        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());

            return response.statusCode() + " " + response.body();
        } catch (Exception e) {
            return "-1 " + e;
        }
    }

    private static List<ClusterEvent> events(AetherNode node) {
        return node.eventAggregator()
                   .events()
                   .await()
                   .or(List.of());
    }

    private static boolean hasNodeLeft(AetherNode observer, String departed) {
        return events(observer).stream()
                     .anyMatch(e -> e instanceof ClusterEvent.NodeLeft && departed.equals(e.details().get("nodeId")));
    }

    private static boolean hasNodeFailed(AetherNode observer, String departed) {
        return events(observer).stream()
                     .anyMatch(e -> e instanceof ClusterEvent.NodeFailed
                                    && departed.equals(e.details().get("nodeId"))
                                    && e.severity() == ClusterEvent.Severity.CRITICAL);
    }

    private static List<String> departureEvents(List<AetherNode> observers, String subject) {
        return observers.stream()
                        .flatMap(node -> events(node).stream())
                        .filter(e -> subject.equals(e.details().get("nodeId")))
                        .map(e -> e.getClass()
                                   .getSimpleName() + " " + e.details())
                        .distinct()
                        .toList();
    }

    private static void awaitCondition(Supplier<String> what, BooleanSupplier condition) {
        var deadline = System.currentTimeMillis() + BUDGET_MS;

        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }

            sleepQuietly(500L);
        }

        assertThat(condition.getAsBoolean()).as(what.get()).isTrue();
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
