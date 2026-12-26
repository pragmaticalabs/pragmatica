// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.pragmatica.aether.metrics.fsm.ClusterSyncContext;
import org.pragmatica.aether.metrics.fsm.ClusterSyncState;
import org.pragmatica.aether.metrics.observation.PeerObservationStore;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPing;
import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPong;
import org.pragmatica.cluster.metrics.MetricObservation;
import org.pragmatica.aether.worker.metrics.CommunityMetricsSnapshot;
import org.pragmatica.aether.worker.metrics.SourceMetricsBatch;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.statemachine.Fsm;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Promise;
import org.pragmatica.consensus.net.WriteOutcome;

import static org.assertj.core.api.Assertions.assertThat;


class ClusterSyncMetricsScopeTest {
    private static final NodeId SELF = new NodeId("self");
    private static final NodeId CORE = new NodeId("core");
    private static final NodeId WORKER = new NodeId("worker");

    @Test
    void completeCoreCoverageUsesBoundedBatchesAndWorkerReceivesOnlySenderSample() {
        verifyCoverage(300);
    }

    @Test
    void tenThousandProducerCoverageRemainsCompleteAndWorkerPayloadRemainsConstant() {
        verifyCoverage(10_000);
    }

    @Test
    void sourceRelayDoesNotRepublishExpiredOrFutureReports() {
        var network = new RecordingNetwork();
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, network);
        var context = context(network, collector);
        var now = System.currentTimeMillis();
        var fresh = new CommunityMetricsSnapshot("c", SELF, 1, List.of(), now, 1, 1);
        context.setMetricsRecipient(CORE::equals);
        context.setSourceMetricsSupplier(() -> List.of(fresh,
            new CommunityMetricsSnapshot("c", WORKER, 1, List.of(), now - 60_000, 1, 1),
            new CommunityMetricsSnapshot("c", CORE, 1, List.of(), now + 60_000, 1, 1)));
        context.broadcastPing(Epoch.epoch(0L, 1, 0), 1);
        assertThat(network.sent.stream().filter(item -> item.message() instanceof SourceMetricsBatch).toList())
            .singleElement().satisfies(item -> assertThat(((SourceMetricsBatch) item.message()).snapshots()).containsExactly(fresh));
    }

    @Test
    void departedWorkerIsNoPingRecipient() {
        var network = new RecordingNetwork();
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, network);
        var context = context(network, collector);

        collector.setDepartedWorkers(WORKER::equals);
        assertThat(context.pingRecipients()).containsExactly(CORE);
        context.broadcastPing(Epoch.epoch(0L, 1, 0), 1);
        assertThat(network.pingsTo(WORKER)).isEmpty();
        assertThat(network.pingsTo(CORE)).isNotEmpty().noneMatch(ClusterSyncPing::isObservationProbe);
    }

    /// #4715 with #4678: the leader learns the end of a drain only from an answer to its ping, so the departure record of a worker that is still
    /// draining does not silence the leader before that answer. The control departs without a drain.
    @Test
    void departedWorkerThatStillDrains_isPingedUntilItAnsweredSettled() {
        var network = new RecordingNetwork();
        var leader = ClusterSyncCollector.clusterSyncCollector(SELF, network);
        var context = context(network, leader);
        var workerNetwork = new RecordingNetwork();
        var worker = ClusterSyncCollector.clusterSyncCollector(WORKER, workerNetwork);
        var state = new AtomicReference<>(NodeReportedState.READY);

        worker.setNodeReportedStateSupplier(state::get);
        exchange(context, network, worker, workerNetwork, leader);
        leader.setDepartedWorkers(WORKER::equals);
        assertThat(context.pingRecipients()).as("control: departed, no drain acknowledged").containsExactly(CORE);

        leader.setDepartedWorkers(_ -> false);
        state.set(NodeReportedState.DRAINING);
        exchange(context, network, worker, workerNetwork, leader);
        leader.setDepartedWorkers(WORKER::equals);
        assertThat(context.pingRecipients()).as("departed, still draining").containsExactlyInAnyOrder(CORE, WORKER);

        exchange(context, network, worker, workerNetwork, leader);
        assertThat(leader.reportedSettled(WORKER)).isFalse();
        assertThat(context.pingRecipients()).as("an answer that is not the end of the drain").contains(WORKER);

        state.set(NodeReportedState.SETTLED);
        exchange(context, network, worker, workerNetwork, leader);
        assertThat(leader.reportedSettled(WORKER)).isTrue();
        assertThat(context.pingRecipients()).as("the end of the drain is known").containsExactly(CORE);

        var pings = network.pingsTo(WORKER).size();

        context.broadcastPing(Epoch.epoch(0L, 1, 0), 1);
        assertThat(network.pingsTo(WORKER)).hasSize(pings);
    }

    /// One ping round of the leader, with the worker's answer to it.
    private static void exchange(ClusterSyncContext context,
                                 RecordingNetwork network,
                                 ClusterSyncCollector worker,
                                 RecordingNetwork workerNetwork,
                                 ClusterSyncCollector leader) {
        var pings = network.pingsTo(WORKER).size();

        context.broadcastPing(Epoch.epoch(0L, 1, 0), 1);
        assertThat(network.pingsTo(WORKER)).hasSizeGreaterThan(pings);
        worker.onClusterSyncPing(network.pingsTo(WORKER).getLast());
        leader.onClusterSyncPong((ClusterSyncPong) workerNetwork.sent.getLast().message());
    }

    private void verifyCoverage(int producerCount) {
        var network = new RecordingNetwork();
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, network);
        collector.setMetricsProducerEligibility(_ -> true);
        var source = IntStream.range(0, producerCount)
                              .boxed()
                              .collect(Collectors.toMap(n -> new NodeId("producer-" + n),
                                                        _ -> new MetricObservation(1,
                                                                                   1,
                                                                                   System.currentTimeMillis(),
                                                                                   Map.of("cpu", 0.5))));

        collector.onClusterSyncPing(new ClusterSyncPing(CORE,
                                                        source,
                                                        1,
                                                        0L,
                                                        1,
                                                        0,
                                                        Set.of(),
                                                        Map.of(),
                                                        Map.of(),
                                                        Set.of(),
                                                        false,
                                                        false));
        network.sent.clear();
        var context = context(network, collector);

        context.setMetricsRecipient(CORE::equals);
        context.setDispatchedNodesSupplier(() -> Set.of(WORKER));
        context.setSourceMetricsSupplier(() -> source.keySet()
                                                     .stream()
                                                     .map(producer -> new CommunityMetricsSnapshot("community",
                                                                                                   producer,
                                                                                                   1,
                                                                                                   List.of(),
                                                                                                   System.currentTimeMillis(),
                                                                                                   1,
                                                                                                   1))
                                                     .toList());
        context.broadcastPing(Epoch.epoch(0L, 1, 0), 1);
        var typedBatches = network.sent.stream().filter(item -> item.message() instanceof SourceMetricsBatch).toList();

        assertThat(typedBatches).hasSize(Math.ceilDiv(producerCount, 128))
                  .allSatisfy(item -> assertThat(item.peer()).isEqualTo(CORE));
        assertThat(typedBatches).allSatisfy(item -> assertThat(((SourceMetricsBatch) item.message()).snapshots()).hasSizeLessThanOrEqualTo(128));
        assertThat(typedBatches.stream()
                               .mapToInt(item -> ((SourceMetricsBatch) item.message()).snapshots()
                                                                                      .size())
                               .sum()).isEqualTo(producerCount);
        var corePings = network.pingsTo(CORE);

        assertThat(corePings).hasSize(Math.ceilDiv(producerCount + 1, 128));
        assertThat(corePings).allSatisfy(ping -> assertThat(ping.observations()).hasSizeLessThanOrEqualTo(128));
        var delivered = corePings.stream()
                                 .flatMap(ping -> ping.observations()
                                                      .keySet()
                                                      .stream())
                                 .collect(Collectors.toSet());

        assertThat(delivered).containsAll(source.keySet()).contains(SELF).hasSize(producerCount + 1);
        assertThat(corePings.stream().filter(ClusterSyncPing::carriesAuthority)).hasSize(1);
        assertThat(corePings.stream().filter(ping -> !ping.carriesAuthority())).allSatisfy(ping -> assertThat(ping.dispatchedNodes()).isEmpty());
        assertThat(network.pingsTo(WORKER)).singleElement()
                  .satisfies(ping -> {
                                 assertThat(ping.observations()).containsOnlyKeys(SELF);
                                 assertThat(ping.dispatchedNodes()).isEmpty();
                                 assertThat(ping.completeMetricsRoster()).isFalse();
                             });
    }

    private static ClusterSyncContext context(RecordingNetwork network, ClusterSyncCollector collector) {
        var ref = new AtomicReference<ClusterSyncContext>();

        Fsm.<ClusterSyncState, ClusterFsmEvent> fsm("metrics-scope",
                                                    fsm -> {
                                                        var context = new ClusterSyncContext(fsm,
                                                                                             SELF,
                                                                                             network,
                                                                                             collector,
                                                                                             TimeSpan.timeSpan(1).hours(),
                                                                                             () -> 1L,
                                                                                             3,
                                                                                             () -> Epoch.epoch(0L, 1, 0),
                                                                                             PeerObservationStore.peerObservationStore());

                                                        ref.set(context);

                                                        return context.dormant();
                                                    });

        return ref.get();
    }

    private record Sent(NodeId peer, ProtocolMessage message) {}

    private static class RecordingNetwork extends NoopNetwork {
        final List<Sent> sent = new ArrayList<>();

        @Override
        public Set<NodeId> connectedPeers() {
            return Set.of(CORE, WORKER);
        }

        @Override
        public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId peer, M message) {
            sent.add(new Sent(peer, message));

            return Promise.success(new WriteOutcome.Sent(peer));
        }

        List<ClusterSyncPing> pingsTo(NodeId peer) {
            return sent.stream()
                       .filter(item -> item.peer()
                                           .equals(peer) && item.message() instanceof ClusterSyncPing)
                       .map(item -> (ClusterSyncPing) item.message())
                       .toList();
        }
    }
}
