// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics;

import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.metrics.DirectoryFixtures.RecordingNetwork;
import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPong;
import org.pragmatica.cluster.metrics.DirectoryVersion;
import org.pragmatica.consensus.drain.ReportedInstance;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.metrics.DirectoryFixtures.CORE;
import static org.pragmatica.aether.metrics.DirectoryFixtures.LEADER;
import static org.pragmatica.aether.metrics.DirectoryFixtures.SELF;
import static org.pragmatica.aether.metrics.DirectoryFixtures.ping;

/// #3413 P7a: the pong the collector builds carries the `reported` answer its supplier gives, or none while no supplier is wired.
/// It never derives an answer from the node id. Each test names the mutation that turns it red.
class ClusterSyncReportedInstanceTest {
    private ClusterSyncCollector collector;
    private RecordingNetwork network;

    @BeforeEach
    void setUp() {
        network = new RecordingNetwork(Set.of(CORE, LEADER));
        collector = ClusterSyncCollector.clusterSyncCollector(SELF, network);
    }

    /// Mutation: ignore the supplier in `buildPong` (the pong carries none), or derive the answer from the sender's node id.
    @Test
    void aPong_carriesTheValueTheSupplierGives() {
        var instance = ReportedInstance.reportedInstance("aws", "i-42").unwrap();

        collector.setReportedInstanceSupplier(() -> Option.some(instance));
        collector.onClusterSyncPing(ping(CORE, 5, false, DirectoryVersion.NONE, Option.none()));

        assertThat(network.sentTo(CORE, ClusterSyncPong.class)).singleElement()
                                                               .satisfies(pong -> assertThat(pong.reported()).isEqualTo(Option.some(instance)));
    }

    /// Mutation: default the supplier to a `ReportedInstance` built from the node id (F6).
    @Test
    void aPong_carriesNone_whenNoSupplierIsWired() {
        collector.onClusterSyncPing(ping(CORE, 5, false, DirectoryVersion.NONE, Option.none()));

        assertThat(network.sentTo(CORE, ClusterSyncPong.class)).singleElement()
                                                               .satisfies(pong -> assertThat(pong.reported().isEmpty()).isTrue());
    }

    /// The supplier is read per pong, so a later answer replaces an earlier one. Mutation: capture the value at wiring time.
    @Test
    void aPong_followsTheSupplier_onEveryPing() {
        var first = ReportedInstance.reportedInstance("aws", "i-1").unwrap();
        var second = ReportedInstance.reportedInstance("aws", "i-2").unwrap();
        var current = new AtomicReference<Option<ReportedInstance>>(Option.some(first));

        collector.setReportedInstanceSupplier(current::get);
        collector.onClusterSyncPing(ping(CORE, 5, false, DirectoryVersion.NONE, Option.none()));
        current.set(Option.some(second));
        collector.onClusterSyncPing(ping(CORE, 5, false, DirectoryVersion.NONE, Option.none()));

        assertThat(network.sentTo(CORE, ClusterSyncPong.class)).extracting(ClusterSyncPong::reported)
                                                               .containsExactly(Option.some(first), Option.some(second));
    }

    /// The seam is `@Contract` (callers outside the type system), so a null supplier is refused at the setter and reads as "unwired"
    /// (the sibling `setNodeReportedStateSupplier` treats null the same way); a null kept would throw inside the ping handler and the node
    /// would stop answering pings. Mutation: remove the null guard in `ClusterSyncCollector.setReportedInstanceSupplier`.
    @Test
    void aNullSupplier_isRefused_andThePongCarriesNone() {
        var instance = ReportedInstance.reportedInstance("aws", "i-7").unwrap();

        collector.setReportedInstanceSupplier(() -> Option.some(instance));
        collector.setReportedInstanceSupplier(null);
        collector.onClusterSyncPing(ping(CORE, 5, false, DirectoryVersion.NONE, Option.none()));

        assertThat(network.sentTo(CORE, ClusterSyncPong.class)).singleElement()
                                                               .satisfies(pong -> assertThat(pong.reported().isEmpty()).isTrue());
    }
}
