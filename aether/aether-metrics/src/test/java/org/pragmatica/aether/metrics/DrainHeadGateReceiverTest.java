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

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #3980 D1 (C-P12B-HOLD), site 2 of 3: the CONSUMER of the drain command. `ClusterSyncCollector.handleDrainCommand` runs the local drain
/// handler whenever the ping's `drainNodes` names this node, and ignores the `drainView` the same ping carries: it never asks whether this
/// node is the view head.
///
/// Invariant (#3980 D1): at most one commanded drain is delivered; only the ledger view head is ever commanded, a QUEUED entry never is.
/// Failure input: the ping's view is [head d OPEN, q QUEUED] and its `drainNodes` is {d, q}: q's handler must not run.
///
/// Also answers whether, on rc6 WITHOUT #3916, the reachable consequence is last-copy loss or two concurrent drains. The departure push of d
/// reads its excluded set from `commandedDrainNodes` (`DhtDeparturePush:56`), which on rc6 holds the WHOLE ping set, q included; so q is
/// never a push target of d, and the reachable consequence is two concurrent drains (INV-L1), not last-copy loss.
class DrainHeadGateReceiverTest {
    private static final NodeId LEADER = NodeId.nodeId("leader").unwrap();
    private static final NodeId HEAD = NodeId.nodeId("head-d").unwrap();
    private static final NodeId QUEUED = NodeId.nodeId("queued-q").unwrap();

    private static OpenDrain open(NodeId target, boolean started) {
        return OpenDrain.openDrain(target, AcceptId.acceptId(UUID.randomUUID()), 7L, Origin.OPERATOR, started, Option.none(), 1L);
    }

    /// The leader's authority ping while the ledger is [head d OPEN (started), q QUEUED] and the drain set is the whole open set.
    private static ClusterSyncPing pingHeadAndQueued() {
        var view = DrainView.drainView(5L, List.of(open(HEAD, true), open(QUEUED, false)), List.of());

        return new ClusterSyncPing(LEADER,
                                   Map.of(),
                                   0L,
                                   0L,
                                   0L,
                                   0L,
                                   Set.of(),
                                   Set.of(HEAD, QUEUED),
                                   Map.of(),
                                   Set.of(),
                                   true,
                                   true,
                                   DirectoryVersion.NONE,
                                   Option.none(),
                                   Option.some(view));
    }

    private static ClusterSyncCollector collectorOf(NodeId self, AtomicInteger handlerRuns) {
        var collector = ClusterSyncCollector.clusterSyncCollector(self, new DrainCommandPlumbingTest.RecordingNetwork());

        collector.setMetricsProducerEligibility(_ -> true);
        collector.setPingAuthority(LEADER::equals, LEADER::equals);
        collector.setDrainCommandHandler(handlerRuns::incrementAndGet);

        return collector;
    }

    @Test
    @Disabled("enable with #3980 fix")
    void aQueuedEntry_isNeverCommandedToDrain() {
        var runs = new AtomicInteger();
        var collector = collectorOf(QUEUED, runs);

        collector.onClusterSyncPing(pingHeadAndQueued());
        assertThat(collector.commandedDrainNodes()).as("control: the ping was processed").contains(QUEUED);
        assertThat(runs.get()).as("#3980 D1: q is QUEUED behind head d in the ping's own view; its drain handler must not run").isZero();
    }

    @Test
    @Disabled("enable with #3980 fix")
    void aPingNamingTheHeadAndAQueuedEntry_commandsExactlyOneDrain() {
        var headRuns = new AtomicInteger();
        var queuedRuns = new AtomicInteger();
        var head = collectorOf(HEAD, headRuns);
        var queued = collectorOf(QUEUED, queuedRuns);
        var ping = pingHeadAndQueued();

        head.onClusterSyncPing(ping);
        queued.onClusterSyncPing(ping);
        assertThat(headRuns.get()).as("control: the head is commanded").isEqualTo(1);
        assertThat(headRuns.get() + queuedRuns.get()).as("#3980 D1 / INV-L1: at most one commanded drain per ping").isEqualTo(1);
    }

    /// Tripwire for both reds above, and the answer to the rc6 consequence question. Today: the QUEUED node's handler runs, so two commanded
    /// drains are delivered (INV-L1 violated), and the head's own excluded set (`commandedDrainNodes`, the departure push's drain set) already
    /// holds q, so d's push never targets q (no last-copy loss on rc6 without #3916). When #3980 D1 is fixed this fails: enable the two
    /// `@Disabled` tests above and delete this one.
    @Test
    void tripwire_today_aQueuedEntryIsCommandedToo_andTheHeadsDrainSetHoldsIt() {
        var headRuns = new AtomicInteger();
        var queuedRuns = new AtomicInteger();
        var head = collectorOf(HEAD, headRuns);
        var queued = collectorOf(QUEUED, queuedRuns);
        var ping = pingHeadAndQueued();

        head.onClusterSyncPing(ping);
        queued.onClusterSyncPing(ping);
        assertThat(headRuns.get()).as("control: the head is commanded").isEqualTo(1);
        assertThat(queuedRuns.get()).as("#3980 D1 tripwire: rc6 commands the QUEUED node too (two concurrent drains, INV-L1); "
                                        + "if this failed the head gate landed: enable the @Disabled tests of DrainHeadGateReceiverTest and delete this tripwire")
                  .isEqualTo(1);
        assertThat(head.commandedDrainNodes()).as("d's departure-push drain set holds q on rc6, so q is never d's push target: no last-copy loss without #3916")
                  .containsExactlyInAnyOrder(HEAD, QUEUED);
    }
}
