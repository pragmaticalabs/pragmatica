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

/// #3980 D1 round 3: the one fact behind v3986c's C1, C2 and C4. Every drain command names (node, processToken) and the receiver compares the token on EVERY
/// path, the viewless one included (I1); the producer publishes the pins as ONE immutable (node -> token) value (I2); the unbound-head WARN is per entry (I4).
class DrainCommandProcessIdentityTest {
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

    private static ClusterSyncPing pingOf(NodeId sender, long term, Map<NodeId, Long> drainNodes, Option<DrainView> view) {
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
    void viewlessCommandNamingSelf_newBoot_isNotDrained() {
        var runs = new AtomicInteger();
        var collector = collectorOf(D, NEW_BOOT, runs);

        collector.onClusterSyncPing(pingOf(L1, 1L, Map.of(D, OLD_BOOT), Option.none()));
        assertThat(runs.get()).as("INV-P' receiver: a process the head is not bound to must not drain").isZero();
    }

    @Test
    void viewlessCommandNamingSelf_boundBoot_isStillDrained_theInvL4Backstop() {
        var runs = new AtomicInteger();
        var collector = collectorOf(D, OLD_BOOT, runs);

        collector.onClusterSyncPing(pingOf(L1, 1L, Map.of(D, OLD_BOOT), Option.none()));
        assertThat(runs.get()).as("positive control: the viewless drain stays for the process the entry is bound to").isEqualTo(1);
    }

    @Test
    void viewlessCommandNamingSelf_unknownToken_isDrained_unknownIsNotEvidenceOfAnotherProcess() {
        var runs = new AtomicInteger();
        var collector = collectorOf(D, NEW_BOOT, runs);

        collector.onClusterSyncPing(pingOf(L1, 1L, Map.of(D, 0L), Option.none()));
        assertThat(runs.get()).as("an unbound pin (boot window, token 0) must not stall the data-loss backstop").isEqualTo(1);
    }

    // ---- C4: the unbound-head WARN is keyed by the last AcceptId, so two entries alternating warn on every ping.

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
            collector.onClusterSyncPing(pingOf(L1, 1L, Map.of(D, OLD_BOOT), e1));
            collector.onClusterSyncPing(pingOf(L2, 2L, Map.of(D, OLD_BOOT), e2));
            collector.onClusterSyncPing(pingOf(L1, 3L, Map.of(D, OLD_BOOT), e1));
            collector.onClusterSyncPing(pingOf(L2, 4L, Map.of(D, OLD_BOOT), e2));
            assertThat(runs.get()).as("instrument: no drain (token mismatch)").isZero();

            return capture.messages(Level.WARN).size();
        }
    }

    // ---- C2: the pins are ONE immutable value replaced by one swap: a reader takes one value and never sees two heads in it.

    private static DrainCommandRegistry.Head head(NodeId node) {
        return DrainCommandRegistry.Head.head(node, DrainCommandRegistry.Requester.OPERATOR, 1L);
    }

    /// Deterministic half: a value a reader took before the head moved is not changed by the move (it holds the old head alone), the value taken after holds the new
    /// head alone, and the value names the term it was projected in. A mutable set behind the reader, or a value mutated in place, fails the first assertion.
    @Test
    void registry_headMoves_aValueAReaderHoldsNeverMixesTwoHeads() {
        var registry = DrainCommandRegistry.drainCommandRegistry();

        registry.bindSubject(DrainSubject.drainSubject(_ -> OLD_BOOT, _ -> 1L));
        registry.projectExactly(Option.some(head(D)), 4L);
        var before = registry.pins();

        registry.projectExactly(Option.some(head(E)), 5L);
        var after = registry.pins();

        assertThat(before.tokens()).as("the value taken before the move still holds the old head alone, bound to its boot").isEqualTo(Map.of(D, OLD_BOOT));
        assertThat(before.term()).isEqualTo(4L);
        assertThat(after.tokens()).as("the value taken after the move holds the new head alone").isEqualTo(Map.of(E, OLD_BOOT));
        assertThat(after.term()).isEqualTo(5L);
        assertThat(registry.drainTargets()).as("the target set is the nodes of one value").containsExactly(E);
    }

    /// Concurrent half (green on a correct registry at any speed, so it cannot flake; it goes red within milliseconds when the move is two writes):
    /// four readers take the value while one writer moves the head D <-> E.
    @Test
    void registry_headMoves_lockFreeReaderNeverSeesTwoPinnedNodes() throws Exception {
        assertThat(twoPinnedReads(1_000_000_000L)).as("a ping snapshot named two pinned nodes").isZero();
    }

    /// Reads the pins from four threads while one writer moves the head D <-> E; returns how many reads saw two nodes. Stops at the first sighting.
    private static long twoPinnedReads(long budgetNanos) throws Exception {
        var registry = DrainCommandRegistry.drainCommandRegistry();
        var stop = new AtomicBoolean();
        var reads = new AtomicLong();
        var ones = new AtomicLong();
        var twos = new AtomicLong();
        Runnable read = () -> {
            while (!stop.get()) {
                var size = registry.pins().tokens().size();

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

        registry.projectExactly(Option.some(head(D)), 1L);
        readers.forEach(Thread::start);
        var deadline = System.nanoTime() + budgetNanos;

        for (var i = 0; System.nanoTime() < deadline && !stop.get(); i++) {
            registry.projectExactly(Option.some(head(i % 2 == 0 ? E : D)), 1L);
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
