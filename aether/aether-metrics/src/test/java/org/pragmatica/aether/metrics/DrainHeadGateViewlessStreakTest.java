// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPing;
import org.pragmatica.cluster.metrics.DirectoryVersion;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DrainView;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.lang.Option;
import org.pragmatica.testlogging.LogCapture;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

/// #3980 D1, F4: the receiver's viewless WARN fires once per SENDER per viewless streak. A streak is the run of commands naming self without a
/// view; a ping with a view, or one that does not name self, ends it. The log only: a viewless command is acted on by the set alone in every case.
class DrainHeadGateViewlessStreakTest {
    private static final NodeId L1 = NodeId.nodeId("leader-1").unwrap();
    private static final NodeId L2 = NodeId.nodeId("leader-2").unwrap();
    private static final NodeId D = NodeId.nodeId("head-d").unwrap();

    private static OpenDrain open(NodeId target) {
        return OpenDrain.openDrain(target, AcceptId.acceptId(UUID.randomUUID()), 7L, Origin.OPERATOR, true, Option.none(), 1L);
    }

    private static ClusterSyncPing pingOf(NodeId sender, long term, Set<NodeId> drainNodes, Option<DrainView> view) {
        return new ClusterSyncPing(sender, Map.of(), term, 0L, term, 0L, Set.of(), drainNodes.stream().collect(java.util.stream.Collectors.toMap(node -> node, node -> 0L)), Map.of(), Set.of(), true, true,
                                   DirectoryVersion.NONE, Option.none(), view);
    }

    private static ClusterSyncCollector collectorOf(NodeId self, AtomicInteger runs) {
        var collector = ClusterSyncCollector.clusterSyncCollector(self, new DrainCommandPlumbingTest.RecordingNetwork());

        collector.setMetricsProducerEligibility(_ -> true);
        collector.setPingAuthority(sender -> sender.equals(L1) || sender.equals(L2), sender -> sender.equals(L1) || sender.equals(L2));
        collector.setDrainCommandHandler(runs::incrementAndGet);

        return collector;
    }

    private static Option<DrainView> headIs(NodeId head) {
        return Option.some(DrainView.drainView(5L, List.of(open(head)), List.of()));
    }

    private static LogCapture warnings() {
        return LogCapture.capture(ClusterSyncCollector.class.getName() + "Impl", Level.WARN, false);
    }

    @Test
    void viewlessCommandsFromTwoLeaders_backToBack_warnTwice() {
        var runs = new AtomicInteger();
        var collector = collectorOf(D, runs);

        try (var capture = warnings()) {
            collector.onClusterSyncPing(pingOf(L1, 1L, Set.of(D), Option.none()));
            collector.onClusterSyncPing(pingOf(L2, 2L, Set.of(D), Option.none()));
            assertThat(runs.get()).as("both authority pings were acted on").isEqualTo(2);
            assertThat(capture.messages(Level.WARN)).as("one WARN per sender in the streak").hasSize(2);
        }
    }

    @Test
    void viewlessCommandsFromOneLeader_repeated_warnOnce() {
        var runs = new AtomicInteger();
        var collector = collectorOf(D, runs);

        try (var capture = warnings()) {
            collector.onClusterSyncPing(pingOf(L1, 1L, Set.of(D), Option.none()));
            collector.onClusterSyncPing(pingOf(L1, 2L, Set.of(D), Option.none()));
            collector.onClusterSyncPing(pingOf(L1, 3L, Set.of(D), Option.none()));
            assertThat(runs.get()).as("every ping was acted on").isEqualTo(3);
            assertThat(capture.messages(Level.WARN)).as("one WARN for the sender's streak").hasSize(1);
        }
    }

    @Test
    void aViewArriving_endsTheStreak_soTheNextViewlessCommandWarnsAgain() {
        var runs = new AtomicInteger();
        var collector = collectorOf(D, runs);

        try (var capture = warnings()) {
            collector.onClusterSyncPing(pingOf(L1, 1L, Set.of(D), Option.none()));
            collector.onClusterSyncPing(pingOf(L1, 2L, Set.of(D), headIs(D)));
            collector.onClusterSyncPing(pingOf(L1, 3L, Set.of(D), Option.none()));
            assertThat(runs.get()).as("the viewless pings and the ping whose view heads self were acted on").isEqualTo(3);
            assertThat(capture.messages(Level.WARN)).as("the view ended the streak").hasSize(2);
        }
    }

    @Test
    void aPingWithoutSelf_endsTheStreak_soTheNextViewlessCommandWarnsAgain() {
        var runs = new AtomicInteger();
        var collector = collectorOf(D, runs);

        try (var capture = warnings()) {
            collector.onClusterSyncPing(pingOf(L1, 1L, Set.of(D), Option.none()));
            collector.onClusterSyncPing(pingOf(L1, 2L, Set.of(), Option.none()));
            collector.onClusterSyncPing(pingOf(L1, 3L, Set.of(D), Option.none()));
            assertThat(capture.messages(Level.WARN)).as("the ping without self ended the streak").hasSize(2);
        }
    }

    @Test
    void aPresentButEmptyView_withSelfInTheSet_givesNoDrain() {
        var runs = new AtomicInteger();
        var collector = collectorOf(D, runs);

        collector.onClusterSyncPing(pingOf(L1, 1L, Set.of(D), Option.some(DrainView.drainView(5L, List.of(), List.of()))));
        assertThat(collector.commandedDrainNodes()).as("the ping was processed").containsExactly(D);
        assertThat(runs.get()).as("an empty queue has no head").isZero();
    }
}
