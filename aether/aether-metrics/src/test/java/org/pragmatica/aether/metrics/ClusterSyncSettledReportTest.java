// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.metrics.DirectoryFixtures.RecordingNetwork;
import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPong;
import org.pragmatica.cluster.metrics.DirectoryVersion;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.metrics.DirectoryFixtures.CORE;
import static org.pragmatica.aether.metrics.DirectoryFixtures.LEADER;
import static org.pragmatica.aether.metrics.DirectoryFixtures.SELF;
import static org.pragmatica.aether.metrics.DirectoryFixtures.ping;

/// #4715: the drained node learns that its `SETTLED` report has left, and the receiver keeps that report after the node is gone.
class ClusterSyncSettledReportTest {
    private final RecordingNetwork network = new RecordingNetwork(Set.of(CORE, LEADER));
    private final ClusterSyncCollector collector = ClusterSyncCollector.clusterSyncCollector(SELF, network);

    @Test
    void onlyAnAnswerThatSaysSettled_runsTheListener() {
        var state = new AtomicReference<>(NodeReportedState.DRAINING);
        var answered = new AtomicInteger();

        collector.setNodeReportedStateSupplier(state::get);
        collector.setSettledAnsweredListener(answered::incrementAndGet);
        collector.setPingAuthority(_ -> true, LEADER::equals);
        collector.onClusterSyncPing(ping(LEADER, 5, true, DirectoryVersion.NONE, Option.none()));

        assertThat(answered.get()).isZero();

        state.set(NodeReportedState.SETTLED);
        collector.onClusterSyncPing(ping(LEADER, 5, true, DirectoryVersion.NONE, Option.none()));

        assertThat(answered.get()).isEqualTo(1);
    }

    @Test
    void aSettledAnswerToANodeThatIsNotTheLeader_doesNotRunTheListener() {
        var answered = new AtomicInteger();

        collector.setNodeReportedStateSupplier(() -> NodeReportedState.SETTLED);
        collector.setSettledAnsweredListener(answered::incrementAndGet);
        collector.setPingAuthority(_ -> true, LEADER::equals);
        collector.onClusterSyncPing(ping(CORE, 5, false, DirectoryVersion.NONE, Option.none()));

        assertThat(network.sentTo(CORE, ClusterSyncPong.class)).hasSize(1);
        assertThat(answered.get()).isZero();
    }

    @Test
    void aSettledReport_isRemembered_afterTheSenderIsRemoved_andWithdrawnByAnotherState() {
        collector.setNodeReportedStateSupplier(() -> NodeReportedState.SETTLED);
        collector.onClusterSyncPing(ping(CORE, 5, false, DirectoryVersion.NONE, Option.none()));
        var settled = network.sentTo(CORE, ClusterSyncPong.class).getFirst();

        assertThat(collector.reportedSettled(settled.sender())).isFalse();
        collector.onClusterSyncPong(settled);
        collector.removeNode(settled.sender());

        assertThat(collector.reportedSettled(settled.sender())).isTrue();

        collector.setNodeReportedStateSupplier(() -> NodeReportedState.READY);
        collector.onClusterSyncPing(ping(CORE, 5, false, DirectoryVersion.NONE, Option.none()));
        collector.onClusterSyncPong(network.sentTo(CORE, ClusterSyncPong.class).getLast());

        assertThat(collector.reportedSettled(settled.sender())).isFalse();
    }
}
