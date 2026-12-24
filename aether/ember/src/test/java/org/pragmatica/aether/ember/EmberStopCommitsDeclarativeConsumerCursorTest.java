// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.io.IOException;
import java.nio.file.Path;
import java.util.stream.IntStream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerAssignmentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamCursorCheckpointValue;
import org.pragmatica.aether.stream.StreamConsumerRuntime;
import org.pragmatica.aether.stream.StreamWriteRouter;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.pragmatica.aether.ember.StreamTripwireSupport.PARTITION;
import static org.pragmatica.aether.ember.StreamTripwireSupport.awaitUntil;
import static org.pragmatica.aether.ember.StreamTripwireSupport.engineKey;
import static org.assertj.core.api.Assertions.assertThat;


/// #4259, the declarative arm of [EmberStopCommitsConsumerCursorTest]: the consumer is declared by a registration row and attached by the worker's
/// own `StreamConsumerManager` (no test subscription), and an orderly stop of that worker commits its cursor behind the last handled event.
///
/// A declared consumer takes the default one-second checkpoint interval, and the first ack arms a trailing commit that fires one interval later
/// (#1385). The events are published before the declaration, so they are all handled right after the attach, and the control and the stop must
/// follow inside that second: a red control means the host was slower than that, and a commit issued but not yet applied at the leader at the
/// control would let the assertions pass without the stop flush. The committed row must carry the stopped worker's own assignment token, so a
/// successor's commit cannot stand in for the stop's.
@PortBudget
class EmberStopCommitsDeclarativeConsumerCursorTest {
    private static final int CORES = 3;
    private static final int WORKERS = 3;
    private static final int SLOTS = 2 * CORES;
    private static final int MGMT_OFFSET = 40;
    private static final int APP_OFFSET = 80;

    private static final EmberTestPorts.Block PORTS = new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST,
                                                                               EmberTestPorts.POOL_LAST,
                                                                               EmberTestPorts.POOL_STEP,
                                                                               SLOTS,
                                                                               MGMT_OFFSET,
                                                                               APP_OFFSET);

    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(120).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final long WAIT_BOUND_MS = 120_000L;
    private static final long SETTLE_BUDGET_MS = 5_000L;
    private static final long EVENTS = 3L;
    private static final String STREAM = "s4259d";
    private static final String ENGINE_KEY = engineKey(STREAM);
    private static final String CONFIG_SECTION = "stream.s4259d";
    private static final String GROUP = "s4259d-group";
    private static final Artifact SLICE = Artifact.artifact("org.example:s4259d-consumer-slice:1.0.0").unwrap();

    private static final AetherKey.ConsumerAssignmentKey ASSIGNMENT = AetherKey.ConsumerAssignmentKey.consumerAssignmentKey(ENGINE_KEY,
                                                                                                                            PARTITION,
                                                                                                                            GROUP);

    private static final AetherKey.StreamCursorCheckpointKey CHECKPOINT = AetherKey.StreamCursorCheckpointKey.streamCursorCheckpointKey(ENGINE_KEY,
                                                                                                                                        PARTITION,
                                                                                                                                        GROUP);

    @TempDir
    Path stagedRoot;

    private EmberCluster cluster;
    private WorkerConsumerSlice slice;

    @AfterEach
    void tearDown() {
        if (cluster != null) {
            cluster.stop().await(STOP_BOUND);
        }
    }

    @Test
    @Timeout(900)
    void orderlyStop_ofTheWorkerHoldingADeclaredConsumer_commitsTheCursorBehindTheLastHandledEvent() throws IOException {
        slice = WorkerConsumerSlice.stagedAt(stagedRoot, SLICE);
        cluster = EmberTestPorts.startedCluster(PORTS, this::stagedCluster, START_BOUND);
        awaitUntil(() -> cluster.currentLeader()
                                .isPresent(),
                   WAIT_BOUND_MS,
                   "a leader is elected");
        var workers = IntStream.range(0, WORKERS).mapToObj(_ -> startedWorker()).toList();

        awaitUntil(() -> leader().membershipFsm()
                               .workerCountedMembers()
                               .containsAll(workers),
                   WAIT_BOUND_MS,
                   "the leader counts every worker as a worker member: " + workers);
        StreamTripwireSupport.createStream(leader(),
                                           StreamTripwireSupport.smallRingStream(STREAM, 1, 1_000L, 3_600_000L));
        slice.deployOnWorkers(cluster);
        slice.awaitActiveOnEveryWorker(this::leader, workers, WAIT_BOUND_MS, () -> "");
        StreamTripwireSupport.awaitFullIsr(cluster, ENGINE_KEY, WAIT_BOUND_MS);
        publishEvents(workers.getFirst());
        WorkerConsumerSlice.commit(leader(),
                                   AetherKey.StreamRegistrationKey.streamRegistrationKey(ENGINE_KEY,
                                                                                         CONFIG_SECTION,
                                                                                         SLICE,
                                                                                         MethodName.methodName("onEvent").unwrap()),
                                   AetherValue.StreamRegistrationValue.streamRegistrationValue(workers.getFirst(),
                                                                                               GROUP,
                                                                                               false,
                                                                                               "java.lang.String"));
        awaitUntil(() -> assignee().filter(workers::contains)
                                 .isPresent(),
                   WAIT_BOUND_MS,
                   "the partition is assigned to a worker");
        var stopping = assignee().unwrap();
        var runtime = StreamTripwireSupport.component(node(stopping),
                                                      "streamConsumerRuntime",
                                                      StreamConsumerRuntime.class);

        awaitUntil(() -> runtime.cursorPosition(ENGINE_KEY, PARTITION, GROUP)
                                .equals(Option.some(EVENTS)),
                   WAIT_BOUND_MS,
                   "the worker's manager attached the declared consumer and it handled every event");
        assertThat(committed().map(StreamCursorCheckpointValue::committedOffset)).as("control: nothing but the stop commits this cursor")
                  .isNotEqualTo(Option.some(EVENTS));
        var stopped = cluster.killNode(stopping.id()).await(STOP_BOUND);

        assertThat(stopped.isSuccess()).as("the orderly stop: %s", stopped).isTrue();
        awaitUntil(() -> committed().map(StreamCursorCheckpointValue::committedOffset)
                                  .equals(Option.some(EVENTS)),
                   SETTLE_BUDGET_MS,
                   "the stopped worker's cursor is committed");
        assertThat(committed().map(StreamCursorCheckpointValue::committedOffset)).as("a surviving node reads the offset behind the last handled event")
                  .isEqualTo(Option.some(EVENTS));
        assertThat(committed().map(value -> value.token()
                                                 .assignee())).as("the commit is the stopped worker's, not a successor's")
                  .isEqualTo(Option.some(stopping));
        assertThat(runtime.cursorCommitFailureCount()).as("the final commit settled on the stopping node itself")
                  .isZero();
    }

    private EmberCluster stagedCluster(int base) {
        return slice.install(emberCluster(CORES, base, base + MGMT_OFFSET, base + APP_OFFSET, STREAM));
    }

    /// The payloads are encoded by the slice's own codec, so the declared method decodes and handles each of them.
    private void publishEvents(NodeId worker) {
        var bridge = node(worker).invocationHandler().localSlice(SLICE).unwrap();
        var router = StreamTripwireSupport.component(leader(), "streamWriteRouter", StreamWriteRouter.class);

        for (var event = 0; event < EVENTS; event++) {
            var payload = bridge.encode("e" + event).await(StreamTripwireSupport.PUBLISH_ATTEMPT_BOUND).unwrap();
            var published = StreamTripwireSupport.publishOnceActivated(router, ENGINE_KEY, payload);

            assertThat(published.isSuccess()).as("event published: %s", published).isTrue();
        }
    }

    private NodeId startedWorker() {
        var added = cluster.addWorkerNode().await(START_BOUND);

        assertThat(added.isSuccess()).as("the worker process starts").isTrue();
        var workerId = added.unwrap();

        awaitUntil(node(workerId)::isReady, WAIT_BOUND_MS, workerId.id() + " reports ready");

        return workerId;
    }

    private Option<NodeId> assignee() {
        return leader().kvStore()
                     .getTyped(ASSIGNMENT, ConsumerAssignmentValue.class)
                     .map(ConsumerAssignmentValue::assignee);
    }

    private Option<StreamCursorCheckpointValue> committed() {
        return leader().kvStore()
                     .getTyped(CHECKPOINT, StreamCursorCheckpointValue.class);
    }

    private AetherNode node(NodeId id) {
        return cluster.getNode(id.id())
                      .unwrap();
    }

    private AetherNode leader() {
        return cluster.currentLeader()
                      .flatMap(cluster::getNode)
                      .unwrap();
    }
}
