// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.IntStream;

import org.pragmatica.aether.api.ClusterEvent;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.metrics.NodeReportedState;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.testing.Pause;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.assertj.core.api.Assertions.assertThat;


/// #2015: a slice-floor refusal and its admission reach the cluster event stream as one pair across a leader change.
///
/// Three cores and three workers (the community viability floor); a slice of three instances with `minAvailable` three is deployed on
/// the workers only, so draining any worker is refused. The refusing leader is then killed, the same drain is refused again by the
/// new leader, and a forced drain admits it.
@PortBudget
class EmberSliceFloorEventsTest {
    private static final int CORES = 3;
    private static final int WORKERS = 3;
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
    private static final Duration SETTLE = Duration.ofSeconds(5);
    private static final String REFUSED = "slice-floor-drain-refused";
    private static final String ADMITTED = "slice-floor-drain-admitted";
    private static final Artifact SLICE = Artifact.artifact("org.example:w2015-floor-slice:1.0.0").unwrap();

    @TempDir
    Path stagedRoot;

    private EmberCluster cluster;
    private WorkerConsumerSlice slice;

    @AfterEach
    void tearDown() {
        if (cluster != null) {
            assertThat(cluster.stop().await(STOP_BOUND).fold(Cause::message, _ -> "stopped")).isEqualTo("stopped");
        }
    }

    @Test
    @Timeout(900)
    void refusalThenLeaderChangeThenAdmission_givesOneRefusedAndOneAdmitted() throws IOException {
        start();
        var workers = IntStream.range(0, WORKERS)
                               .mapToObj(_ -> addWorker())
                               .toList();
        var target = workers.getFirst();

        slice.deployOnWorkers(cluster, WORKERS);
        slice.awaitActiveOnEveryWorker(this::leader, workers, BUDGET_MS, () -> "");
        awaitDrainable(target);
        awaitRefusedDrain(target);
        awaitEvent(REFUSED, target);

        changeLeader();
        slice.awaitActiveOnEveryWorker(this::leader, workers, BUDGET_MS, () -> "");
        awaitDrainable(target);
        awaitRefusedDrain(target);
        forceDrain(target);
        awaitEvent(ADMITTED, target);
        Pause.pause(SETTLE);

        assertThat(count(REFUSED, target)).as("one refused event across the leader change: %s", floorEvents(target)).isEqualTo(1);
        assertThat(count(ADMITTED, target)).as("one admitted event: %s", floorEvents(target)).isEqualTo(1);
    }

    private void start() throws IOException {
        slice = WorkerConsumerSlice.stagedAt(stagedRoot, SLICE);
        cluster = EmberTestPorts.startedCluster(PORTS,
                                                basePort -> slice.install(emberCluster(CORES,
                                                                                       basePort,
                                                                                       basePort + MGMT_OFFSET,
                                                                                       basePort + APP_HTTP_OFFSET,
                                                                                       "floor")),
                                                START_BOUND);
        StreamTripwireSupport.awaitUntil(() -> cluster.getLeaderManagementPort()
                                                      .isPresent(),
                                         BUDGET_MS,
                                         "a leader is elected");
    }

    private NodeId addWorker() {
        var added = cluster.addWorkerNode().await(START_BOUND);

        assertThat(added.isSuccess()).as("the worker process starts").isTrue();
        var worker = added.unwrap();

        StreamTripwireSupport.awaitUntil(() -> leader().membershipFsm().workerCountedMembers().contains(worker),
                                         BUDGET_MS,
                                         "the leader counts the worker " + worker.id() + " as a member");

        return worker;
    }

    private void changeLeader() {
        var old = cluster.currentLeader().unwrap();

        assertThat(cluster.killNode(old).await(STOP_BOUND).isSuccess()).as("the leader %s is stopped", old).isTrue();
        StreamTripwireSupport.awaitUntil(() -> cluster.currentLeader()
                                                      .filter(id -> !id.equals(old))
                                                      .isPresent() && cluster.getLeaderManagementPort().isPresent(),
                                         BUDGET_MS,
                                         "a new leader replaces " + old);
    }

    private AetherNode leader() {
        return cluster.getNode(cluster.currentLeader().unwrap())
                      .unwrap();
    }

    private void awaitDrainable(NodeId worker) {
        StreamTripwireSupport.awaitUntil(() -> leader().metricsCollector()
                                                       .reportedStates()
                                                       .get(worker) == NodeReportedState.READY,
                                         BUDGET_MS,
                                         "the leader's readiness view reports " + worker.id() + " READY");
    }

    /// Repeated until the leader answers with the floor refusal: a refusal is idempotent, so a leader still settling costs a retry only.
    private void awaitRefusedDrain(NodeId worker) {
        StreamTripwireSupport.awaitUntil(() -> refusedByFloor(worker), BUDGET_MS, "the slice floor refuses the drain of " + worker.id());
    }

    private boolean refusedByFloor(NodeId worker) {
        var response = drain(worker, "");

        return response.status() == 409 && response.body().contains("Cannot drain node " + worker.id());
    }

    /// Sent once, not polled: a second forced drain of a node already draining is refused, and
    /// [StreamTripwireSupport#awaitUntil] evaluates its condition again after it held.
    private void forceDrain(NodeId worker) {
        var response = drain(worker, "?force=true");

        assertThat(response.acked()).as("the forced drain of %s is admitted: %s", worker.id(), response)
                  .isTrue();
    }

    private StreamTripwireSupport.Response drain(NodeId worker, String query) {
        return StreamTripwireSupport.post(cluster.getLeaderManagementPort().or(-1),
                                          "/api/v1/nodes/drain/" + worker.id() + query,
                                          "");
    }

    private void awaitEvent(String code, NodeId worker) {
        StreamTripwireSupport.awaitUntil(() -> count(code, worker) > 0, BUDGET_MS, "the event stream carries " + code + " for " + worker.id());
    }

    private long count(String code, NodeId worker) {
        return floorEvents(worker).stream()
                                  .filter(details -> details.startsWith(code + " "))
                                  .count();
    }

    /// `code eventId` of every slice-floor operator warning the leader's stream window holds for `worker`, one per published event.
    private List<String> floorEvents(NodeId worker) {
        return leader().eventAggregator()
                       .events()
                       .await()
                       .or(List.of())
                       .stream()
                       .filter(event -> event instanceof ClusterEvent.OperatorWarning && worker.id()
                                                                                               .equals(event.details().get("subject")))
                       .map(event -> event.details().get("code") + " " + event.details().get("eventId"))
                       .toList();
    }
}
