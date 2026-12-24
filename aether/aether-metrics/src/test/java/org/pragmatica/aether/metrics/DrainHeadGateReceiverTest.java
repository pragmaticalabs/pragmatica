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


/// #3980 D1 (C-P12B-HOLD), site 2 of 3: the CONSUMER of the drain command. `ClusterSyncCollector.handleDrainCommand` runs the local drain
/// handler only when the ping's `drainNodes` names this node AND this node is the head of the `drainView` the SAME ping carries. It reads that
/// view and never recomputes the head; a ping with NO view is acted on by the set alone (WARN once per drain episode).
///
/// Invariant (#3980 D1): at most one commanded drain is delivered; only the ledger view head is ever commanded, a QUEUED entry never is.
/// Failure input: the ping's view is [head d OPEN, q QUEUED] and its `drainNodes` is {d, q} (a stale leader's set outliving its view): q's
/// handler must not run. The producer side (`DrainLedgerWriter.mirror`) already shrinks the set to {d}; this is the second reader.
class DrainHeadGateReceiverTest {
    private static final NodeId LEADER = NodeId.nodeId("leader").unwrap();
    private static final NodeId HEAD = NodeId.nodeId("head-d").unwrap();
    private static final NodeId QUEUED = NodeId.nodeId("queued-q").unwrap();

    private static OpenDrain open(NodeId target, boolean started) {
        return OpenDrain.openDrain(target, AcceptId.acceptId(UUID.randomUUID()), 7L, Origin.OPERATOR, started, Option.none(), 1L);
    }

    /// The leader's authority ping while the ledger is [head d OPEN (started), q QUEUED] and a stale drain set that still names the whole open set.
    private static ClusterSyncPing pingHeadAndQueued() {
        return pingOf(Set.of(HEAD, QUEUED),
                      Option.some(DrainView.drainView(5L, List.of(open(HEAD, true), open(QUEUED, false)), List.of())));
    }

    private static ClusterSyncPing pingOf(Set<NodeId> drainNodes, Option<DrainView> view) {
        return new ClusterSyncPing(LEADER,
                                   Map.of(),
                                   0L,
                                   0L,
                                   0L,
                                   0L,
                                   Set.of(),
                                   drainNodes.stream().collect(java.util.stream.Collectors.toMap(node -> node, node -> 0L)),
                                   Map.of(),
                                   Set.of(),
                                   true,
                                   true,
                                   DirectoryVersion.NONE,
                                   Option.none(),
                                   view);
    }

    private static ClusterSyncCollector collectorOf(NodeId self, AtomicInteger handlerRuns) {
        var collector = ClusterSyncCollector.clusterSyncCollector(self, new DrainCommandPlumbingTest.RecordingNetwork());

        collector.setMetricsProducerEligibility(_ -> true);
        collector.setPingAuthority(LEADER::equals, LEADER::equals);
        collector.setDrainCommandHandler(handlerRuns::incrementAndGet);

        return collector;
    }

    @Test
    void aQueuedEntry_isNeverCommandedToDrain() {
        var runs = new AtomicInteger();
        var collector = collectorOf(QUEUED, runs);

        collector.onClusterSyncPing(pingHeadAndQueued());
        assertThat(collector.commandedDrainNodes()).as("control: the ping was processed").contains(QUEUED);
        assertThat(runs.get()).as("#3980 D1: q is QUEUED behind head d in the ping's own view; its drain handler must not run").isZero();
    }

    @Test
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

    /// The head is read from the ping's view, not recomputed from the set: the set names {d, q} but the view's head is q, so q is commanded
    /// and d is not. Red when: the receiver derives the head from `drainNodes` (first by id, first by iteration) instead of reading the view.
    @Test
    void theHeadIsReadFromThePingsView_notRecomputedFromTheDrainSet() {
        var headRuns = new AtomicInteger();
        var queuedRuns = new AtomicInteger();
        var d = collectorOf(HEAD, headRuns);
        var q = collectorOf(QUEUED, queuedRuns);
        var ping = pingOf(Set.of(HEAD, QUEUED), Option.some(DrainView.drainView(6L, List.of(open(QUEUED, true), open(HEAD, false)), List.of())));

        d.onClusterSyncPing(ping);
        q.onClusterSyncPing(ping);
        assertThat(queuedRuns.get()).as("control: the view's head is commanded").isEqualTo(1);
        assertThat(headRuns.get()).as("d is named by the set but QUEUED in the view: not commanded").isZero();
    }

    /// A node that is the head of the view but is not named by the set is not commanded: both readers must agree (the set is the producer's
    /// word, the view is the ledger's), and a disagreement commands nothing.
    @Test
    void aViewHeadTheSetDoesNotName_isNotCommanded() {
        var runs = new AtomicInteger();
        var collector = collectorOf(HEAD, runs);

        collector.onClusterSyncPing(pingOf(Set.of(QUEUED), Option.some(DrainView.drainView(7L, List.of(open(HEAD, true)), List.of()))));
        assertThat(runs.get()).isZero();
    }

    /// No view: the receiver acts on the set alone (the producer already projects the head only) and says so once per drain episode.
    /// A fail-closed receiver would withhold the drain until the manager's grace-terminate backstop reaps the node with no drain push.
    /// Red when: the receiver refuses a ping with no view, or does not log the WARN.
    @Test
    void aPingWithoutAView_drainsOnTheSetAlone_andWarnsOnce() {
        var runs = new AtomicInteger();
        var collector = collectorOf(HEAD, runs);

        try (var capture = LogCapture.capture(ClusterSyncCollector.class.getName() + "Impl", Level.WARN, false)) {
            collector.onClusterSyncPing(pingOf(Set.of(HEAD), Option.none()));
            collector.onClusterSyncPing(pingOf(Set.of(HEAD), Option.none()));
            assertThat(runs.get()).as("no view: the set alone commands the drain").isEqualTo(2);
            assertThat(capture.messages(Level.WARN)).as("one WARN per drain episode").hasSize(1)
                                                    .allMatch(message -> message.contains("drain view absent, receiver head check skipped"));
        }
    }

    /// A new episode (self left the set, then named again) warns again.
    @Test
    void aViewlessEpisodeAfterTheNodeLeftTheSet_warnsAgain() {
        var runs = new AtomicInteger();
        var collector = collectorOf(HEAD, runs);

        try (var capture = LogCapture.capture(ClusterSyncCollector.class.getName() + "Impl", Level.WARN, false)) {
            collector.onClusterSyncPing(pingOf(Set.of(HEAD), Option.none()));
            collector.onClusterSyncPing(pingOf(Set.of(), Option.none()));
            collector.onClusterSyncPing(pingOf(Set.of(HEAD), Option.none()));
            assertThat(capture.messages(Level.WARN)).hasSize(2);
        }
    }

    /// With the producer's set shrunk to {d}, the head's own excluded set (`commandedDrainNodes`, the departure push's drain set) no longer holds q, so
    /// q is a valid push target of d (`DhtDeparturePushTest`). No last-copy loss: q drains only after it becomes head and then pushes everything it holds.
    @Test
    void aPingWithTheHeadAlone_commandsTheHead_andRecordsOnlyTheHeadAsDrainSet() {
        var runs = new AtomicInteger();
        var head = collectorOf(HEAD, runs);

        head.onClusterSyncPing(pingOf(Set.of(HEAD), Option.some(DrainView.drainView(8L, List.of(open(HEAD, true), open(QUEUED, false)), List.of()))));
        assertThat(runs.get()).as("control: the head is commanded").isEqualTo(1);
        assertThat(head.commandedDrainNodes()).containsExactly(HEAD);
    }
}
