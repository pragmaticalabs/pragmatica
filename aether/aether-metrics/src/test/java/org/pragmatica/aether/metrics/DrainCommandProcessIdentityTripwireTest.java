// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPing;
import org.pragmatica.cluster.metrics.DirectoryVersion;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DrainView;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.lang.Option;
import org.pragmatica.testlogging.LogCapture;

import static org.assertj.core.api.Assertions.assertThat;

/// #3980 D1 round 3, lane A: the tripwires for the one fact behind v3986c's C1, C2 and C4. The viewless path acts on `drainNodes`, an unversioned per-tick set
/// with no process identity; the invariant round 3 implements is that EVERY drain command names (node, processToken) and the receiver compares the token on
/// every path. Each case below is a pair: an ENABLED tripwire that asserts today's behaviour (its failure message names the `@Disabled` test to enable), and
/// the real assertion, `@Disabled` beside it until the fix lands. The enabled test goes red the moment the behaviour changes, which is the cue to swap them.
class DrainCommandProcessIdentityTripwireTest {
    private static final NodeId L1 = NodeId.nodeId("leader-1").unwrap();
    private static final NodeId L2 = NodeId.nodeId("leader-2").unwrap();
    private static final NodeId D = NodeId.nodeId("head-d").unwrap();
    private static final NodeId E = NodeId.nodeId("head-e").unwrap();
    private static final long OLD_BOOT = 7L;
    private static final long NEW_BOOT = 8L;

    private static OpenDrain open(NodeId target, long token) {
        return OpenDrain.openDrain(target, AcceptId.acceptId(UUID.randomUUID()), token, Origin.OPERATOR, true, Option.none(), 1L);
    }

    private static Option<DrainView> viewOf(OpenDrain head) {
        return Option.some(DrainView.drainView(5L, List.of(head), List.of()));
    }

    private static ClusterSyncPing pingOf(NodeId sender, long term, Set<NodeId> drainNodes, Option<DrainView> view) {
        return new ClusterSyncPing(sender, Map.of(), term, 0L, term, 0L, Set.of(), drainNodes, Map.of(), Set.of(), true, true,
                                   DirectoryVersion.NONE, Option.none(), view);
    }

    private static ClusterSyncCollector collectorOf(NodeId self, long ownToken, AtomicInteger runs) {
        var collector = ClusterSyncCollector.clusterSyncCollector(self, new DrainCommandPlumbingTest.RecordingNetwork());

        collector.setMetricsProducerEligibility(_ -> true);
        collector.setPingAuthority(sender -> sender.equals(L1) || sender.equals(L2), sender -> sender.equals(L1) || sender.equals(L2));
        collector.setDrainCommandHandler(runs::incrementAndGet);
        collector.setSelfBootToken(() -> ownToken);

        return collector;
    }

    private static LogCapture warnings() {
        return LogCapture.capture(ClusterSyncCollector.class.getName() + "Impl", Level.WARN, false);
    }

    // ---- C1 (receiver half): a viewless command naming self carries no process identity, so it drains a boot the head is not bound to.

    @Test
    void viewlessCommandNamingSelf_drainsAnyBootWithNoTokenCompare_today() {
        var runs = new AtomicInteger();
        var collector = collectorOf(D, NEW_BOOT, runs);

        collector.onClusterSyncPing(pingOf(L1, 1L, Set.of(D), Option.none()));
        assertThat(runs.get()).as("TRIPWIRE (today's behaviour): a viewless command drains boot " + NEW_BOOT
                                  + " with no token compare; when the receiver compares on every path, enable "
                                  + "viewlessCommandNamingSelf_newBoot_isNotDrained and delete this test").isEqualTo(1);
    }

    @Disabled("round 3 lane B: the token compare runs on every command path")
    @Test
    void viewlessCommandNamingSelf_newBoot_isNotDrained() {
        var runs = new AtomicInteger();
        var collector = collectorOf(D, NEW_BOOT, runs);

        collector.onClusterSyncPing(pingOf(L1, 1L, Set.of(D), Option.none()));
        assertThat(runs.get()).as("INV-P' receiver: a process the head is not bound to must not drain").isZero();
    }

    // ---- C4: the unbound-head WARN is keyed by the last AcceptId, so two entries alternating warn on every ping.

    @Test
    void unboundHead_twoEntriesAlternating_warnsOnEveryPing_today() {
        var warns = alternatingEntriesWarnCount();

        assertThat(warns).as("TRIPWIRE (today's behaviour): the WARN is keyed by the last AcceptId, so alternating entries warn per ping (4); "
                             + "when it is keyed per entry, enable unboundHead_twoEntriesAlternating_warnOncePerEntry and delete this test")
                         .isEqualTo(4);
    }

    @Disabled("round 3 lane B: the unbound-head WARN is keyed per entry")
    @Test
    void unboundHead_twoEntriesAlternating_warnOncePerEntry() {
        assertThat(alternatingEntriesWarnCount()).as("one WARN per entry (2 entries), not per ping").isEqualTo(2);
    }

    private static int alternatingEntriesWarnCount() {
        var runs = new AtomicInteger();
        var collector = collectorOf(D, NEW_BOOT, runs);
        var e1 = viewOf(open(D, OLD_BOOT));
        var e2 = viewOf(open(D, OLD_BOOT));

        try (var capture = warnings()) {
            collector.onClusterSyncPing(pingOf(L1, 1L, Set.of(D), e1));
            collector.onClusterSyncPing(pingOf(L2, 2L, Set.of(D), e2));
            collector.onClusterSyncPing(pingOf(L1, 3L, Set.of(D), e1));
            collector.onClusterSyncPing(pingOf(L2, 4L, Set.of(D), e2));
            assertThat(runs.get()).as("instrument: no drain (token mismatch)").isZero();

            return capture.messages(Level.WARN).size();
        }
    }

    // ---- C2: the ping reads `drainTargets` lock-free; projectExactly pins the new head before it drops the old one.

    @Test
    void registry_headMoves_lockFreeReaderSeesTwoPinnedNodes_today() throws Exception {
        var twos = twoPinnedReads(30_000_000_000L);

        assertThat(twos).as("TRIPWIRE (today's behaviour): a lock-free reader of drainTargets sees both heads while the head moves (probabilistic: "
                            + "the race was seen within ms in every run; rerun before ruling); when the pins are one atomically swapped value, "
                            + "enable registry_headMoves_lockFreeReaderNeverSeesTwoPinnedNodes and delete this test").isPositive();
    }

    @Disabled("round 3 lane B: the producer publishes the pins as ONE immutable (node -> token) value")
    @Test
    void registry_headMoves_lockFreeReaderNeverSeesTwoPinnedNodes() throws Exception {
        assertThat(twoPinnedReads(3_000_000_000L)).as("a ping snapshot named two pinned nodes").isZero();
    }

    /// Reads `drainTargets` from four threads while one writer moves the head D <-> E; returns how many reads saw two nodes. Stops at the first sighting.
    private static long twoPinnedReads(long budgetNanos) throws Exception {
        var registry = DrainCommandRegistry.drainCommandRegistry();
        var stop = new AtomicBoolean();
        var reads = new AtomicLong();
        var ones = new AtomicLong();
        var twos = new AtomicLong();
        Runnable read = () -> {
            while (!stop.get()) {
                var size = registry.drainTargets().size();

                reads.incrementAndGet();
                if (size == 1) {
                    ones.incrementAndGet();
                } else if (size > 1) {
                    twos.incrementAndGet();
                    stop.set(true);
                }
            }
        };
        var readers = List.of(new Thread(read), new Thread(read), new Thread(read), new Thread(read));

        registry.projectExactly(Option.some(DrainCommandRegistry.Head.head(D, DrainCommandRegistry.Requester.OPERATOR, 1L)));
        readers.forEach(Thread::start);
        var deadline = System.nanoTime() + budgetNanos;

        for (var i = 0; System.nanoTime() < deadline && !stop.get(); i++) {
            registry.projectExactly(Option.some(DrainCommandRegistry.Head.head(i % 2 == 0 ? E : D, DrainCommandRegistry.Requester.OPERATOR, 1L)));
        }
        stop.set(true);
        for (var reader : readers) {
            reader.join(5_000);
        }
        assertThat(reads.get()).as("instrument: the readers ran").isPositive();
        assertThat(ones.get()).as("instrument: the readers observe pins").isPositive();

        return twos.get();
    }
}
