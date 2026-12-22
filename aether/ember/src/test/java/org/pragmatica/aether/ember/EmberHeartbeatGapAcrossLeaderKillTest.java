// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.kvstore.AetherKey.QuorumHeartbeatKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentEngine;
import org.pragmatica.aether.slice.kvstore.AetherValue.QuorumHeartbeatValue;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.io.TimeSpan;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.ember.EmberCluster.emberCluster;

/// The longest gap between two consecutive applied `QuorumHeartbeatKey` commits across a leader kill, three FSM2 cores.
///
/// Why it is measured. The serving gate closes a core that sees no committed heartbeat for its quorum window, so a commit
/// stall of that length closes every armed core together: a cluster-wide serving outage, because the heartbeat is ONE
/// commit. A leader change is the commonest cause of such a stall, so the gap it leaves between two heartbeats must be
/// known to stay well under the window.
///
/// What is measured. Each survivor's applied heartbeat is the `QuorumHeartbeatKey` value in its own KV store: the monitor is
/// fed from the same apply, and the node-side monitor is not reachable from outside the node package, so the test samples the
/// slot every [#SAMPLE_MS] ms and stamps each change. The resolution is therefore [#SAMPLE_MS] ms: a reported gap is within
/// that of the true apply-to-apply gap, on either end. The number is, over survivors, the gap between the last change at or
/// before the kill began and the first change after it.
///
/// What is asserted. Only the controls: heartbeats flow on every core before the kill (else there is nothing to measure),
/// a new leader is elected, and heartbeats resume on every survivor. The gap itself is logged as one INFO line, because
/// a threshold near a timing boundary would flake; the decision on the number is made from the quoted runs.
@PortBudget
class EmberHeartbeatGapAcrossLeaderKillTest {
    private static final Logger log = LoggerFactory.getLogger(EmberHeartbeatGapAcrossLeaderKillTest.class);
    private static final int CORES = 3;
    private static final int SLOTS = 2 * CORES + 1;
    private static final int MGMT_OFFSET = 40;
    private static final int APP_HTTP_OFFSET = 80;
    private static final EmberTestPorts.Block PORTS = new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST,
                                                                               EmberTestPorts.POOL_LAST,
                                                                               EmberTestPorts.POOL_STEP,
                                                                               SLOTS,
                                                                               MGMT_OFFSET,
                                                                               APP_HTTP_OFFSET);
    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(180).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final long SAMPLE_MS = 50L;
    private static final long LEADER_BUDGET_MS = 90_000L;
    private static final long FLOW_BUDGET_MS = 90_000L;
    private static final long RESUME_BUDGET_MS = 120_000L;
    private static final int FLOWING_CHANGES = 3;

    private EmberCluster cluster;
    private Sampler sampler;

    @AfterEach
    void tearDown() {
        if (sampler != null) {
            sampler.stop();
        }
        if (cluster != null) {
            assertThat(cluster.stop().await(STOP_BOUND).fold(Cause::message, _ -> "stopped")).isEqualTo("stopped");
        }
    }

    @Test
    @Timeout(600)
    void leaderKill_underFsm2_heartbeatsResumeOnEverySurvivor_andTheGapIsLogged() {
        cluster = EmberTestPorts.startedCluster(PORTS, EmberHeartbeatGapAcrossLeaderKillTest::fsm2Cluster, START_BOUND);
        awaitCondition(() -> "a leader", LEADER_BUDGET_MS, () -> cluster.currentLeader().isPresent());
        sampler = new Sampler(cluster);
        sampler.start();
        awaitCondition(() -> "control: heartbeats flow on every core before the kill; changes " + sampler.changeCounts(),
                       FLOW_BUDGET_MS,
                       () -> sampler.everyNodeChanged(CORES, FLOWING_CHANGES));

        var leaderId = cluster.currentLeader().unwrap();
        var killStartedNanos = System.nanoTime();

        sampler.markKill(leaderId, killStartedNanos);
        assertThat(cluster.killNode(leaderId).await(STOP_BOUND).fold(Cause::message, _ -> "killed")).as("kill leader %s", leaderId)
                  .isEqualTo("killed");
        awaitCondition(() -> "control: a new leader is elected after the kill of " + leaderId,
                       LEADER_BUDGET_MS,
                       () -> sampler.newLeaderAtNanos() > 0L);
        awaitCondition(() -> "control: heartbeats resume on every survivor; changes " + sampler.changeCounts(),
                       RESUME_BUDGET_MS,
                       () -> sampler.survivorsResumed(leaderId, killStartedNanos));

        logGap(leaderId, killStartedNanos);
    }

    private void logGap(String leaderId, long killStartedNanos) {
        var spanning = sampler.spanningGapsMs(leaderId, killStartedNanos);
        var steady = sampler.steadyMaxGapMs(killStartedNanos);
        var max = spanning.values().stream().mapToLong(Long::longValue).max().orElse(-1L);

        log.info("HEARTBEAT-GAP engine=FSM2 cores={} killedLeader={} leaderChangeMs={} maxSpanningGapMs={} perSurvivorMs={} "
                 + "preKillMaxGapMs={} resolutionMs={}",
                 CORES,
                 leaderId,
                 (sampler.newLeaderAtNanos() - killStartedNanos) / 1_000_000L,
                 max,
                 spanning,
                 steady,
                 SAMPLE_MS);
        assertThat(spanning.keySet()).as("a spanning gap was measured on every survivor").hasSize(CORES - 1);
    }

    private static EmberCluster fsm2Cluster(int basePort) {
        var created = emberCluster(CORES, basePort, basePort + MGMT_OFFSET, basePort + APP_HTTP_OFFSET, "hbgap");

        created.withDeploymentEngine(DeploymentEngine.FSM2);

        return created;
    }

    private static void awaitCondition(Supplier<String> what, long budgetMs, BooleanSupplier condition) {
        var deadline = System.currentTimeMillis() + budgetMs;

        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            sleepQuietly(250L);
        }
        throw new AssertionError("timed out: " + what.get());
    }

    @SuppressWarnings("JBCT-EX-01")
    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /// Samples every live core's applied heartbeat slot and stamps each change; also stamps the first moment a leader other
    /// than the killed one is seen.
    private static final class Sampler {
        private final EmberCluster cluster;
        private final Map<String, List<Long>> changes = new ConcurrentHashMap<>();
        private final Map<String, Long> lastSlot = new ConcurrentHashMap<>();
        private final AtomicLong newLeaderAt = new AtomicLong();
        private volatile String killedLeader = "";
        private volatile boolean running = true;
        private final Thread thread;

        Sampler(EmberCluster cluster) {
            this.cluster = cluster;
            this.thread = new Thread(this::run, "hbgap-sampler");
            this.thread.setDaemon(true);
        }

        void start() {
            thread.start();
        }

        void stop() {
            running = false;
            thread.interrupt();
        }

        void markKill(String leaderId, long killStartedNanos) {
            killedLeader = leaderId;
        }

        long newLeaderAtNanos() {
            return newLeaderAt.get();
        }

        boolean everyNodeChanged(int nodes, int count) {
            return changes.size() >= nodes && changes.values().stream().allMatch(list -> list.size() >= count);
        }

        boolean survivorsResumed(String killed, long killStartedNanos) {
            return changes.entrySet()
                          .stream()
                          .filter(entry -> !entry.getKey().equals(killed))
                          .filter(entry -> entry.getValue().stream().anyMatch(at -> at > killStartedNanos))
                          .count() == CORES - 1;
        }

        Map<String, Integer> changeCounts() {
            var counts = new TreeMap<String, Integer>();

            changes.forEach((id, list) -> counts.put(id, list.size()));
            return counts;
        }

        /// Per survivor: the gap between its last change at or before the kill began and its first change after.
        Map<String, Long> spanningGapsMs(String killed, long killStartedNanos) {
            var gaps = new TreeMap<String, Long>();

            changes.forEach((id, list) -> spanning(list, killStartedNanos).filter(_ -> !id.equals(killed))
                                                                          .ifPresent(gap -> gaps.put(id, gap)));
            return gaps;
        }

        /// The longest gap between consecutive changes entirely before the kill: the cadence the spanning gap is read against.
        long steadyMaxGapMs(long killStartedNanos) {
            return changes.values().stream().mapToLong(list -> maxGapBefore(list, killStartedNanos)).max().orElse(-1L);
        }

        private static java.util.Optional<Long> spanning(List<Long> list, long killStartedNanos) {
            var before = list.stream().filter(at -> at <= killStartedNanos).mapToLong(Long::longValue).max();
            var after = list.stream().filter(at -> at > killStartedNanos).mapToLong(Long::longValue).min();

            return before.isPresent() && after.isPresent()
                   ? java.util.Optional.of((after.getAsLong() - before.getAsLong()) / 1_000_000L)
                   : java.util.Optional.empty();
        }

        private static long maxGapBefore(List<Long> list, long killStartedNanos) {
            var before = new ArrayList<>(list.stream().filter(at -> at <= killStartedNanos).toList());
            var max = -1L;

            for (var i = 1; i < before.size(); i++) {
                max = Math.max(max, (before.get(i) - before.get(i - 1)) / 1_000_000L);
            }
            return max;
        }

        private void run() {
            while (running) {
                sampleOnce();
                sleepQuietly(SAMPLE_MS);
            }
        }

        @SuppressWarnings("JBCT-EX-01")
        private void sampleOnce() {
            try {
                cluster.allNodes().forEach(this::sample);
                observeLeader();
            } catch (RuntimeException e) {
                log.debug("sample skipped: {}", e.toString());
            }
        }

        private void sample(AetherNode node) {
            var id = node.self().id();

            node.kvStore()
                .getTyped(QuorumHeartbeatKey.INSTANCE, QuorumHeartbeatValue.class)
                .onPresent(value -> stamp(id, value.slot()));
        }

        private void stamp(String id, long slot) {
            var previous = lastSlot.put(id, slot);

            if (previous == null || previous != slot) {
                changes.computeIfAbsent(id, _ -> new CopyOnWriteArrayList<>()).add(System.nanoTime());
            }
        }

        private void observeLeader() {
            if (!killedLeader.isEmpty() && newLeaderAt.get() == 0L) {
                cluster.currentLeader()
                       .filter(id -> !id.equals(killedLeader))
                       .onPresent(_ -> newLeaderAt.compareAndSet(0L, System.nanoTime()));
            }
        }
    }
}
