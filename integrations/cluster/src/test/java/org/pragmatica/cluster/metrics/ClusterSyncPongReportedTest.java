// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// See LICENSE in the repository root for full terms.
package org.pragmatica.cluster.metrics;

import java.util.List;
import java.util.Map;

import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPong;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.ReportedInstance;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #3413 P7a: a pong carries the node's final `reported` answer or none; it is never a default derived from the sender's node id.
/// The enforcer is the type: `reported` is the trailing component and every older constructor shape defaults it to `Option.none()`.
/// Mutation (F6): default the field to a `ReportedInstance` built from the sender's node id (red on both tests).
class ClusterSyncPongReportedTest {
    private static final NodeId SENDER = NodeId.nodeId("sender").unwrap();
    private static final MetricObservation OBSERVATION = MetricObservation.metricObservation(1L, 1L, 1_000L, Map.of());

    @Test
    void pongBuiltWithThePreDirectoryShape_reportsNothing() {
        var pong = new ClusterSyncPong(SENDER, OBSERVATION, 1L, 5L, 1L, 5L, 0L, "READY", List.of(), List.of(), List.of(), Option.none());

        assertThat(pong.reported().isEmpty()).isTrue();
    }

    @Test
    void pongBuiltWithThePreReportedShape_reportsNothing() {
        var pong = new ClusterSyncPong(SENDER, OBSERVATION, 1L, 5L, 1L, 5L, 0L, "READY", List.of(), List.of(), List.of(), Option.none(),
                                       DirectoryVersion.NONE, Option.none());

        assertThat(pong.reported().isEmpty()).isTrue();
    }

    @Test
    void pongBuiltWithTheFullShape_keepsTheReportedAnswer() {
        var instance = ReportedInstance.reportedInstance("aws", "i-1").unwrap();
        var pong = new ClusterSyncPong(SENDER, OBSERVATION, 1L, 5L, 1L, 5L, 0L, "READY", List.of(), List.of(), List.of(), Option.none(),
                                       DirectoryVersion.NONE, Option.none(), Option.some(instance));

        assertThat(pong.reported()).isEqualTo(Option.some(instance));
    }
}
