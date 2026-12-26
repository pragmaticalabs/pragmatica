// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPing;
import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPong;
import org.pragmatica.cluster.metrics.DirectoryVersion;
import org.pragmatica.cluster.metrics.MetricObservation;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DrainView;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Unit;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Promise;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.lang.io.TimeSpan;

import static org.assertj.core.api.Assertions.assertThat;


class ClusterSyncObservationAuthorityTest {
    private static final NodeId SELF = new NodeId("self");
    private static final NodeId CORE = new NodeId("core");
    private static final NodeId WORKER = new NodeId("worker");

    @Test
    @SuppressWarnings("unchecked")
    void rawViewDropsAnExpiredPreviouslyAcceptedObservation() {
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, new RecordingNetwork());
        collector.setMetricsProducerEligibility(_ -> true);
        collector.onClusterSyncPing(ping(WORKER, 0, Map.of(WORKER, sample(1, 1)), false));
        assertThat(collector.allMetrics()).containsKey(WORKER);
        // Age the stored observation deterministically, without a thirty-second wall-clock wait.
        var observations = org.pragmatica.lang.Result.lift(org.pragmatica.lang.utils.Causes::fromThrowable, () -> {
            var field = collector.getClass().getDeclaredField("observations");
            field.setAccessible(true);
            return (Map<NodeId, MetricObservation>) field.get(collector);
        }).unwrap();
        observations.put(WORKER, new MetricObservation(1, 1, System.currentTimeMillis() - 60_000, Map.of("cpu", 0.5)));
        assertThat(collector.allMetrics()).doesNotContainKey(WORKER);
        assertThat(collector.allObservations()).doesNotContainKey(WORKER);
    }

    @Test
    void unknownAndRemovedProducersCannotPopulateViewsButAlwaysReceivePong() {
        var network = new RecordingNetwork();
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, network);

        collector.onClusterSyncPing(ping(WORKER, 0, Map.of(WORKER, sample(1, 1)), false));
        assertThat(collector.metricsFor(WORKER)).isEmpty();
        collector.setMetricsProducerEligibility(WORKER::equals);
        collector.onClusterSyncPing(ping(WORKER, 0, Map.of(WORKER, sample(1, 2)), false));
        assertThat(collector.metricsFor(WORKER)).isNotEmpty();
        collector.setMetricsProducerEligibility(_ -> false);
        collector.onClusterSyncPing(ping(WORKER, 0, Map.of(WORKER, sample(1, 3)), false));
        assertThat(collector.metricsFor(WORKER)).isEmpty();
        assertThat(collector.allMetrics()).doesNotContainKey(WORKER);
        assertThat(collector.allObservations()).doesNotContainKey(WORKER);
        assertThat(network.messages).hasSize(3);
    }

    @Test
    void workerCanPingButCannotAdvanceAuthorityDrainOrRefreshCorePresence() {
        var network = new RecordingNetwork();
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, network);

        collector.setMetricsProducerEligibility(_ -> true);
        var drains = new AtomicInteger();
        var corePings = new AtomicInteger();

        collector.setPingAuthority(CORE::equals, CORE::equals);
        collector.setDrainCommandHandler(drains::incrementAndGet);
        collector.setCorePingObserver(corePings::incrementAndGet);
        collector.onClusterSyncPing(ping(WORKER, 99, Map.of(WORKER, sample(1, 1)), true));
        assertThat(network.messages).hasSize(1).allMatch(ClusterSyncPong.class::isInstance);
        assertThat(collector.metricsFor(WORKER)).containsEntry("cpu", 0.5);
        assertThat(collector.observedRabiaTerm()).isZero();
        assertThat(drains).hasValue(0);
        assertThat(corePings).hasValue(0);
    }

    @Test
    void identifiedCorePongRefreshesPresenceWithoutAdvancingAuthority() {
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, new RecordingNetwork());
        var contacts = new AtomicInteger();

        collector.setPingAuthority(CORE::equals, CORE::equals);
        collector.setCorePingObserver(contacts::incrementAndGet);
        collector.onClusterSyncPong(new ClusterSyncPong(WORKER,
                                                        sample(1, 1),
                                   (sample(1, 1)).incarnation(),
                                                        99,
                                                        0L,
                                                        99,
                                                        99,
                                                        "READY",
                                                        java.util.List.of(),
                                                        java.util.List.of(),
                                                        java.util.List.of(),
                                                        org.pragmatica.lang.Option.none()));
        collector.onClusterSyncPong(new ClusterSyncPong(CORE,
                                                        sample(1, 1),
                                   (sample(1, 1)).incarnation(),
                                                        0,
                                                        0L,
                                                        0,
                                                        0,
                                                        "READY",
                                                        java.util.List.of(),
                                                        java.util.List.of(),
                                                        java.util.List.of(),
                                                        org.pragmatica.lang.Option.none()));
        assertThat(contacts).hasValue(1);
        assertThat(collector.observedRabiaTerm()).isZero();
    }

    @Test
    void departedWorkerGetsNoPongButOtherPeersDo() {
        var network = new RecordingNetwork();
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, network);

        collector.setDepartedWorkers(WORKER::equals);
        collector.onClusterSyncPing(ping(WORKER, 0, Map.of(WORKER, sample(1, 1)), false));
        assertThat(network.messages).isEmpty();
        collector.onClusterSyncPing(ping(CORE, 0, Map.of(CORE, sample(1, 1)), false));
        assertThat(network.messages).hasSize(1).allMatch(ClusterSyncPong.class::isInstance);
    }

    @Test
    void readmittedWorkerGetsPongAgain() {
        var network = new RecordingNetwork();
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, network);
        var departed = new AtomicBoolean(true);

        collector.setDepartedWorkers(peer -> departed.get() && WORKER.equals(peer));
        collector.onClusterSyncPing(ping(WORKER, 0, Map.of(WORKER, sample(1, 1)), false));
        departed.set(false);
        collector.onClusterSyncPing(ping(WORKER, 0, Map.of(WORKER, sample(1, 2)), false));
        assertThat(network.messages).hasSize(1).allMatch(ClusterSyncPong.class::isInstance);
    }

    @Test
    void admissionProbeIsAnsweredButDoesNotRefreshCorePresence() {
        var network = new RecordingNetwork();
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, network);
        var contacts = new AtomicInteger();

        collector.setPingAuthority(CORE::equals, CORE::equals);
        collector.setCorePingObserver(contacts::incrementAndGet);
        collector.onClusterSyncPing(ClusterSyncPing.observationProbe(CORE));
        assertThat(network.messages).hasSize(1).allMatch(ClusterSyncPong.class::isInstance);
        assertThat(contacts).hasValue(0);
        collector.onClusterSyncPing(ping(CORE, 0, Map.of(CORE, sample(1, 1)), false));
        assertThat(contacts).hasValue(1);
    }

    @Test
    void staleAuthorityStillGetsResponseWithoutApplyingControlEffects() {
        var network = new RecordingNetwork();
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, network);

        collector.setMetricsProducerEligibility(_ -> true);
        var drains = new AtomicInteger();

        collector.setPingAuthority(CORE::equals, CORE::equals);
        collector.setDrainCommandHandler(drains::incrementAndGet);
        collector.onClusterSyncPing(ping(CORE, 5, Map.of(), true));
        collector.onClusterSyncPing(ping(CORE, 4, Map.of(), true));
        assertThat(network.messages).hasSize(2);
        assertThat(drains).hasValue(1);
        assertThat(collector.observedRabiaTerm()).isEqualTo(5);
    }

    @Test
    void relayedDuplicateAndReorderedSamplesKeepOriginTimeAndSingleHistoryEntry() {
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, new NoopNetwork());

        collector.setMetricsProducerEligibility(_ -> true);
        var original = sample(7, 10);

        collector.onClusterSyncPing(ping(CORE, 1, Map.of(WORKER, original), false));
        collector.onClusterSyncPing(ping(CORE, 1, Map.of(WORKER, original), false));
        collector.onClusterSyncPing(ping(WORKER, 99, Map.of(WORKER, sample(7, 9)), false));
        assertThat(collector.historicalMetrics().get(WORKER)).hasSize(1);
        assertThat(collector.historicalMetrics().get(WORKER).getFirst().timestamp()).isEqualTo(original.observedAtMs());
        assertThat(collector.allObservations().get(WORKER)).isEqualTo(original);
    }

    @Test
    void expiredAndFutureSamplesCannotReplaceCurrentObservation() {
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, new NoopNetwork());

        collector.setMetricsProducerEligibility(_ -> true);
        var current = sample(7, 10);

        collector.onClusterSyncPing(ping(CORE, 1, Map.of(WORKER, current), false));
        collector.onClusterSyncPing(ping(CORE,
                                         1,
                                         Map.of(WORKER,
                                                new MetricObservation(8,
                                                                      1,
                                                                      System.currentTimeMillis() - 60_000,
                                                                      Map.of())),
                                         false));
        collector.onClusterSyncPing(ping(CORE,
                                         1,
                                         Map.of(WORKER,
                                                new MetricObservation(8,
                                                                      2,
                                                                      System.currentTimeMillis() + 60_000,
                                                                      Map.of())),
                                         false));
        assertThat(collector.allObservations().get(WORKER)).isEqualTo(current);
    }

    /// `incarnation` is the producer's boot token — equality only (owner ruling, session 28). Within
    /// one token the higher sequence wins; a lower sequence is a stale replay.
    @Test
    void sameBootToken_lowerSequence_doesNotReplaceCurrentObservation() {
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, new NoopNetwork());

        collector.setMetricsProducerEligibility(_ -> true);
        var current = sample(7, 10);

        collector.onClusterSyncPing(ping(CORE, 1, Map.of(WORKER, current), false));
        collector.onClusterSyncPing(ping(CORE, 1, Map.of(WORKER, sample(7, 9)), false));
        assertThat(collector.allObservations().get(WORKER)).isEqualTo(current);
    }

    /// The first boot token pins the producer. A sample from a different token is another process
    /// claiming the NodeId (terminal removal) and never replaces the pinned one — whatever its
    /// sequence, and however the two tokens compare numerically.
    @Test
    void differentBootToken_neverSupersedesThePinnedProducer() {
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, new NoopNetwork());

        collector.setMetricsProducerEligibility(_ -> true);
        var pinned = sample(7, 10);

        collector.onClusterSyncPing(ping(CORE, 1, Map.of(WORKER, pinned), false));
        collector.onClusterSyncPing(ping(CORE, 1, Map.of(WORKER, sample(6, 100)), false));
        collector.onClusterSyncPing(ping(CORE, 1, Map.of(WORKER, sample(8, 100)), false));
        assertThat(collector.allObservations().get(WORKER)).isEqualTo(pinned);
    }

    @Test
    void partialCoreBatchDoesNotEvictOtherProducersOrRepeatAuthorityEffects() {
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, new NoopNetwork());

        collector.setMetricsProducerEligibility(_ -> true);
        var drains = new AtomicInteger();

        collector.setPingAuthority(CORE::equals, CORE::equals);
        collector.setDrainCommandHandler(drains::incrementAndGet);
        collector.onClusterSyncPing(ping(CORE, 1, Map.of(WORKER, sample(1, 1)), true));
        collector.onClusterSyncPing(ping(CORE, 1, Map.of(CORE, sample(1, 2)), false));
        assertThat(collector.allObservations()).containsKeys(WORKER, CORE);
        assertThat(drains).hasValue(1);
    }

    @Test
    void batchPingsReuseOneLocalSampleInsteadOfMultiplyingCollectionAndHistory() {
        var network = new RecordingNetwork();
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, network);

        collector.setMetricsProducerEligibility(_ -> true);
        for (var index = 0; index < 50; index++) {
            collector.onClusterSyncPing(ping(CORE, 1, Map.of(), false));
        }

        assertThat(network.messages.stream().map(message -> ((ClusterSyncPong) message).observation()).distinct()).hasSize(1);
        assertThat(collector.historicalMetrics().get(SELF)).hasSize(1);
    }

    @Test
    void operationalHistoryHasExplicitResolutionAndBoundedPointCount() {
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, new NoopNetwork());

        collector.setMetricsProducerEligibility(_ -> true);
        var now = System.currentTimeMillis();

        for (var index = 0; index < 200; index++) {
            collector.injectHistoricalSnapshot(WORKER,
                                               new ClusterSyncCollector.MetricsSnapshot(now - (200 - index) * 1000L,
                                                                                        Map.of("cpu", 0.5)));
        }

        assertThat(collector.historyResolution().millis()).isEqualTo(60_000);
        assertThat(collector.historicalMetrics().get(WORKER)).hasSize(120);
    }

    @Test
    void newerCurrentObservationDoesNotInflateSameBucketHistory() {
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, new NoopNetwork());

        collector.setMetricsProducerEligibility(_ -> true);
        var now = System.currentTimeMillis();

        for (var sequence = 1; sequence <= 3; sequence++) {
            collector.onClusterSyncPing(ping(CORE,
                                             1,
                                             Map.of(WORKER,
                                                    new MetricObservation(1,
                                                                          sequence,
                                                                          now,
                                                                          Map.of("cpu", sequence / 10.0))),
                                             false));
        }

        assertThat(collector.allObservations().get(WORKER).sequence()).isEqualTo(3);
        assertThat(collector.historicalMetrics().get(WORKER)).hasSize(1);
    }

    private static MetricObservation sample(long incarnation, long sequence) {
        return new MetricObservation(incarnation, sequence, System.currentTimeMillis() - 1000, Map.of("cpu", 0.5));
    }

    /// An authority ping names SELF in `drainNodes` and carries a view headed by SELF (#3980 D1: the receiver acts only on the head of the ping's view).
    private static ClusterSyncPing ping(NodeId sender,
                                        long term,
                                        Map<NodeId, MetricObservation> observations,
                                        boolean authority) {
        return new ClusterSyncPing(sender,
                                   observations,
                                   term,
                                   0L,
                                   term,
                                   0L,
                                   Set.of(),
                                   Map.of(SELF, 0L),
                                   Map.of(),
                                   Set.of(),
                                   false,
                                   authority,
                                   DirectoryVersion.NONE,
                                   Option.none(),
                                   Option.some(DrainView.drainView(1L,
                                                                   List.of(OpenDrain.openDrain(SELF,
                                                                                               AcceptId.acceptId(UUID.randomUUID()),
                                                                                               7L,
                                                                                               Origin.OPERATOR,
                                                                                               true,
                                                                                               Option.none(),
                                                                                               1L)),
                                                                   List.of())));
    }

    private static class RecordingNetwork extends NoopNetwork {
        final List<ProtocolMessage> messages = new ArrayList<>();

        @Override
        public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId peer, M message) {
            messages.add(message);

            return Promise.success(new WriteOutcome.Sent(peer));
        }
    }
}
