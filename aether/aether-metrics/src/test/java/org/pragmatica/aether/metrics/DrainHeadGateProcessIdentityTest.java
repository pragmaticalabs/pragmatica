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

/// #3980 D1, INV-P': the receiver enforces process identity. The producer pins the ledger head whatever incarnation membership holds for it (an incarnation is a
/// SWIM refutation counter, so no reading of it separates the same process refuted from a new boot under the same id); the entry's `processToken` does. A node that is
/// the head of the view drains only when that token is not KNOWN_DIFFERENT from its own boot token (0 is unknown and never refuses).
class DrainHeadGateProcessIdentityTest {
    private static final NodeId LEADER = NodeId.nodeId("leader-1").unwrap();
    private static final NodeId SELF = NodeId.nodeId("head-d").unwrap();
    private static final long BOUND_TO = 7L;
    private static final long NEW_BOOT = 8L;

    private static Option<DrainView> headBoundTo(long token) {
        var head = OpenDrain.openDrain(SELF, AcceptId.acceptId(UUID.randomUUID()), token, Origin.OPERATOR, false, Option.none(), 1L);

        return Option.some(DrainView.drainView(5L, List.of(head), List.of()));
    }

    private static ClusterSyncPing pingOf(long term, Option<DrainView> view) {
        return new ClusterSyncPing(LEADER, Map.of(), term, 0L, term, 0L, Set.of(), Map.of(SELF, 0L), Map.of(), Set.of(), true, true,
                                   DirectoryVersion.NONE, Option.none(), view);
    }

    private static ClusterSyncCollector collectorBooted(long ownToken, AtomicInteger runs) {
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, new DrainCommandPlumbingTest.RecordingNetwork());

        collector.setMetricsProducerEligibility(_ -> true);
        collector.setPingAuthority(LEADER::equals, LEADER::equals);
        collector.setDrainCommandHandler(runs::incrementAndGet);
        collector.setSelfBootToken(() -> ownToken);

        return collector;
    }

    private static LogCapture warnings() {
        return LogCapture.capture(ClusterSyncCollector.class.getName() + "Impl", Level.WARN, false);
    }

    /// F2 through a restart, at the receiver: the entry was opened for boot 7, the node now runs boot 8 under the same id. The producer may pin it; this node must not drain.
    @Test
    void headBoundToAnotherBoot_ofTheSameId_isNotDrained_andWarnsOnce() {
        var runs = new AtomicInteger();
        var collector = collectorBooted(NEW_BOOT, runs);
        var view = headBoundTo(BOUND_TO);

        try (var capture = warnings()) {
            collector.onClusterSyncPing(pingOf(1L, view));
            collector.onClusterSyncPing(pingOf(2L, view));
            assertThat(collector.commandedDrainNodes()).as("instrument: the pings were processed").containsExactly(SELF);
            assertThat(runs.get()).as("the process the entry is not bound to is not told to drain").isZero();
            assertThat(capture.messages(Level.WARN)).as("one WARN for the entry, not one per ping").hasSize(1);
        }
    }

    /// (a): a refutation (a newer incarnation of the SAME process) keeps the token, so the drain runs.
    @Test
    void headBoundToThisBoot_isDrained() {
        var runs = new AtomicInteger();
        var collector = collectorBooted(BOUND_TO, runs);

        collector.onClusterSyncPing(pingOf(1L, headBoundTo(BOUND_TO)));
        assertThat(runs.get()).as("same process, same token: drained").isEqualTo(1);
    }

    /// 0 is unknown and never refuses: an unknown own token (not yet injected) drains, because refusing on no evidence would stall a drain the operator commanded.
    @Test
    void unknownOwnToken_drains() {
        var runs = new AtomicInteger();
        var collector = collectorBooted(0L, runs);

        collector.onClusterSyncPing(pingOf(1L, headBoundTo(BOUND_TO)));
        assertThat(runs.get()).isEqualTo(1);
    }

    @Test
    void unknownEntryToken_drains() {
        var runs = new AtomicInteger();
        var collector = collectorBooted(NEW_BOOT, runs);

        collector.onClusterSyncPing(pingOf(1L, headBoundTo(0L)));
        assertThat(runs.get()).isEqualTo(1);
    }

    /// A DELIBERATE choice, pinned as today's behaviour (CTO ruling, 2026-12-14): a collector whose boot-token seam was never injected reads its own token as
    /// 0 (unknown) and drains the head that names it, rather than refusing. Safe only because unknown is unreachable in production: the ledger never holds
    /// token 0 (`DrainLedgerWriterTest#accept_withNoRecordedToken_isRefusedAndNothingIsCommitted`) and `AetherNode` injects the real boot token
    /// (`NodeDrainPortIdentityBootTest#collectorOfTheBootedNode_...`). If either premise goes, this test is the one to change, with the behaviour.
    @Test
    void seamNeverInjected_drains_byDeliberateChoice_unknownIsUnreachableInProduction() {
        var runs = new AtomicInteger();
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, new DrainCommandPlumbingTest.RecordingNetwork());

        collector.setMetricsProducerEligibility(_ -> true);
        collector.setPingAuthority(LEADER::equals, LEADER::equals);
        collector.setDrainCommandHandler(runs::incrementAndGet);

        collector.onClusterSyncPing(pingOf(1L, headBoundTo(BOUND_TO)));
        assertThat(runs.get()).isEqualTo(1);
    }
}
