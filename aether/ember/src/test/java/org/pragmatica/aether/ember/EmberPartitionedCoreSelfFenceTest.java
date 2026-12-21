// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.util.List;
import java.util.function.IntFunction;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.config.TimeoutsConfig;
import org.pragmatica.aether.deployment.membership.ntt.QuorumLossSnapshot;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.pragmatica.lang.Option.some;

/// #1560 — a single black-holed core of a five-core cluster must fence itself (self-drain and leave the
/// cluster) within a bounded interval, whether or not it is the leader. Before #1390 it self-drained about
/// 18 s after isolation; after #1390 a black-holed non-leader stayed registered and unfenced indefinitely,
/// so on heal it reclaimed stream ownership or served a stale view.
///
/// The black-hole starts only after the cold-boot convergence window has elapsed on every node, because a
/// quorum-loss self-drain is deliberately deferred during that window (A6); the property under test is the
/// steady-state fence, not the boot deferral.
@PortBudget
class EmberPartitionedCoreSelfFenceTest {
    private static final Logger log = LoggerFactory.getLogger(EmberPartitionedCoreSelfFenceTest.class);
    private static final int CLUSTER_SIZE = 5;
    private static final int SLOTS = 2 * CLUSTER_SIZE;
    private static final int MGMT_OFFSET = 40;
    private static final int APP_HTTP_OFFSET = 80;
    /// The shared Ember pool below the ephemeral floor (EmberTestPorts.POOL_FIRST).
    private static final int FIRST_CANDIDATE_BASE = EmberTestPorts.POOL_FIRST;
    private static final int LAST_CANDIDATE_BASE = EmberTestPorts.POOL_LAST;
    private static final int CANDIDATE_STEP = EmberTestPorts.POOL_STEP;
    /// #1667: probed through the shared EmberTestPorts, which also probes each node's SWIM UDP port.
    private static final EmberTestPorts.Block PORTS = new EmberTestPorts.Block(FIRST_CANDIDATE_BASE,
                                                                                LAST_CANDIDATE_BASE,
                                                                                CANDIDATE_STEP,
                                                                                SLOTS,
                                                                                MGMT_OFFSET,
                                                                                APP_HTTP_OFFSET);
    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(120).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();
    /// Past AetherNode.COLD_BOOT_CONVERGENCE_WINDOW_MS (75 s), measured from cluster start.
    private static final long COLD_BOOT_CLEARANCE_MS = 80_000L;
    /// The pre-#1390 measurement was ~18 s; the bound leaves room for a loaded CI host.
    private static final long FENCE_BOUND_MS = 30_000L;
    private static final long OBSERVE_MS = 60_000L;
    /// How long one flap may stay black-holed while it arms. A flap is armed when a survivor sees the flapper
    /// SUSPECT AND the flapper's own quorum-loss detector has gone below threshold (it sees its peers SUSPECT
    /// too) — the path the #1560 re-check guards. It is healed the moment both hold, so it never reaches
    /// FAULTY, which in the black-hole tests follows SUSPECT by several seconds more. Round-robin probing
    /// (1 s period over four peers, 800 ms ack timeout, then an indirect round) can take about 5 s to suspect
    /// a peer. A fixed 4 s flap missed that in all five cycles of one CI run: the 12 s flap period is a
    /// multiple of the probe round, so every cycle landed on the same late phase.
    private static final long SUSPECT_BOUND_MS = 10_000L;
    /// Bound on a healed flapper being Member again on every survivor. Lifeguard suspicion windows run 10-40 s
    /// (an effective window of 41.6 s was logged on a loaded host, #4235); a fixed sleep let the suspicion carry
    /// into the next cycle, FAULTY follow, and LeaderReconciler provision a replacement. These windows hold only
    /// while no transport death hint is current: the leader's ClusterSync `PEER_UNRESPONSIVE` hint floors a
    /// suspicion to 3 s (SwimProtocol.TRANSPORT_HINT_SUSPECT_FLOOR_MS), which [#FLAP_PING_INTERVAL] keeps out of
    /// every flap (#4251).
    private static final long REFUTE_BOUND_MS = 60_000L;
    /// #4251: the ClusterSync ping period of the flap test's cluster. While SWIM holds a peer non-ALIVE, the leader
    /// records a `PEER_UNRESPONSIVE` transport hint after three consecutive missed pongs, and that hint floors every
    /// running suspicion of the peer to 3 s (SwimProtocol.TRANSPORT_HINT_SUSPECT_FLOOR_MS), so a flap still armed
    /// 3 s after the leader suspects it reaches FAULTY, DEAD and a replacement (CI: armed after 3.7 s, FAULTY at
    /// exactly +3000 ms). At the 1 s default the hint lands about 2-3 s after the black-hole; at 6 s the third missed
    /// ping is sent no earlier than about 12 s after it, past the whole [#SUSPECT_BOUND_MS] arming window, provided the
    /// count starts each cycle at most 1, which [#PONG_RESET_WAIT_MS] secures. The two black-hole tests keep the default.
    private static final TimeSpan FLAP_PING_INTERVAL = TimeSpan.timeSpan(6).seconds();
    /// The ClusterSync ping period the harness gives a node no seam overrides; the black-hole tests run at it.
    private static final TimeSpan DEFAULT_PING_INTERVAL = TimeoutsConfig.timeoutsConfig().cluster().pingInterval();
    /// #4251: how long a refuted flapper stays healed before the next black-hole. The leader's missed-pong count resets
    /// only on a pong (or a link re-establish, or NodeGone), never on SWIM ALIVE or a refutation, and the black-hole keeps
    /// the links open. Refutation can come 1-3 s after the heal, inside one ping period, so without this wait a tick
    /// that falls in a black-hole counts up and the count carries into the next cycle, landing the hint about 3 s into
    /// a later suspicion. One full period plus a margin lets one leader tick and its pong reset the count, so every
    /// cycle starts from a count of at most 1.
    private static final long PONG_RESET_WAIT_MS = FLAP_PING_INTERVAL.millis() + 1_000L;
    private static final int FLAP_CYCLES = 5;

    private EmberCluster cluster;

    @AfterEach
    void tearDown() {
        if (cluster != null) {
            cluster.stop().await(STOP_BOUND);
        }
    }

    @Test
    @Timeout(660)
    void blackholedNonLeaderCore_selfFences_withinBound() {
        startCluster();
        assertPingInterval(DEFAULT_PING_INTERVAL);
        var leader = cluster.currentLeader().unwrap();
        var target = cluster.allNodes()
                            .stream()
                            .map(node -> node.self().id())
                            .filter(id -> !id.equals(leader))
                            .findFirst()
                            .orElseThrow();

        assertFences(target);
    }

    @Test
    @Timeout(660)
    void blackholedLeaderCore_selfFences_withinBound() {
        startCluster();

        assertFences(cluster.currentLeader().unwrap());
    }

    /// The false-fence guard for the #1560 re-check: a healthy five-core cluster in which ONE non-leader
    /// flaps — black-holed until it is armed (bounded by [#SUSPECT_BOUND_MS]), then healed until every survivor sees it Member (bounded by [#REFUTE_BOUND_MS]) and for [#PONG_RESET_WAIT_MS] more,
    /// [#FLAP_CYCLES] times — must never fence any node. Armed on every cycle, and at the end by every
    /// survivor seeing it MEMBER again, so the test cannot pass by never disturbing the cluster. (Which survivor suspects it varies:
    /// SWIM probes a random member per interval, and the leader alone missed every flap in one run.) Partition mechanism: Ember `blackhole` (#1563: it still lets a
    /// QUIC Hello through, which is irrelevant here). A flap CAN reach DEAD at the default ping period: the leader's
    /// `PEER_UNRESPONSIVE` hint floors its suspicion to 3 s (#4251), so this cluster runs at [#FLAP_PING_INTERVAL].
    @Test
    @Timeout(660)
    void flappingPeer_suspectThenRefutes_noNodeFences() {
        startCluster(EmberPartitionedCoreSelfFenceTest::flapCluster);
        assertPingInterval(FLAP_PING_INTERVAL);
        var leaderId = cluster.currentLeader().unwrap();
        var flapper = cluster.allNodes()
                             .stream()
                             .filter(node -> !node.self().id().equals(leaderId))
                             .findFirst()
                             .orElseThrow();
        var survivors = cluster.allNodes()
                               .stream()
                               .filter(node -> node != flapper)
                               .toList();

        for (int cycle = 0; cycle < FLAP_CYCLES; cycle++) {
            flapper.blackhole(true);
            var armed = awaitArmed(survivors, flapper, SUSPECT_BOUND_MS);
            flapper.blackhole(false);
            assertThat(armed.suspectedBySurvivor())
                .as("arming, cycle %d: a survivor must see the black-holed peer SUSPECT within %d ms", cycle, SUSPECT_BOUND_MS)
                .isTrue();
            assertThat(armed.flapperBelowThreshold())
                .as("arming, cycle %d: the flapper's quorum-loss detector must go below threshold within %d ms",
                    cycle,
                    SUSPECT_BOUND_MS)
                .isTrue();
            var refuted = awaitRefuted(survivors, flapper, REFUTE_BOUND_MS);
            var cycleNo = cycle;
            assertThat(refuted).as("refutation, cycle %d: every survivor must see the flapper Member within %d ms; states %s, nodeCount %d",
                                   cycleNo,
                                   REFUTE_BOUND_MS,
                                   survivorStates(survivors, flapper),
                                   cluster.nodeCount())
                               .isTrue();
            assertThat(cluster.nodeCount()).as("node count after flap cycle %d (6 = a replacement was provisioned, 4 = a node fenced)",
                                               cycleNo)
                                           .isEqualTo(CLUSTER_SIZE);
            // Only a pong resets the leader's missed-pong count, not SWIM ALIVE: wait for one tick and its pong.
            sleep(PONG_RESET_WAIT_MS);
        }
        sleep(OBSERVE_MS);

        survivors.forEach(node -> assertThat(node.membershipFsm().memberStates().get(flapper.self()))
                                      .as("the flapping peer refuted on %s", node.self().id())
                                      .isEqualTo("Member"));
        assertThat(cluster.nodeCount()).as("no node of a healthy cluster with one flapping peer fences")
                                       .isEqualTo(CLUSTER_SIZE);
    }

    private static boolean awaitRefuted(List<AetherNode> observers, AetherNode flapper, long boundMs) {
        var deadline = System.currentTimeMillis() + boundMs;

        while (System.currentTimeMillis() < deadline) {
            if (observers.stream()
                         .allMatch(observer -> "Member".equals(observer.membershipFsm().memberStates().get(flapper.self())))) {
                return true;
            }
            sleep(250);
        }
        return false;
    }

    private static String survivorStates(List<AetherNode> observers, AetherNode flapper) {
        return observers.stream()
                        .map(observer -> observer.self().id() + "=" + observer.membershipFsm().memberStates().get(flapper.self()))
                        .toList()
                        .toString();
    }

    private record Armed(boolean suspectedBySurvivor, boolean flapperBelowThreshold) {}

    private static Armed awaitArmed(List<AetherNode> observers, AetherNode flapper, long boundMs) {
        var deadline = System.currentTimeMillis() + boundMs;
        var suspected = false;
        var below = false;

        while (!(suspected && below) && System.currentTimeMillis() < deadline) {
            suspected |= observers.stream()
                                  .anyMatch(observer -> "Suspect".equals(observer.membershipFsm().memberStates().get(flapper.self())));
            below |= flapper.quorumLossSnapshot().map(QuorumLossSnapshot::belowThreshold).or(false);
            if (!(suspected && below)) {
                sleep(100);
            }
        }

        return new Armed(suspected, below);
    }

    private void startCluster() {
        startCluster(EmberPartitionedCoreSelfFenceTest::defaultCluster);
    }

    private static EmberCluster defaultCluster(int basePort) {
        return emberCluster(CLUSTER_SIZE, basePort, basePort + MGMT_OFFSET, basePort + APP_HTTP_OFFSET, "psf");
    }

    /// #4251: the default cluster with [#FLAP_PING_INTERVAL] as its ClusterSync ping period.
    private static EmberCluster flapCluster(int basePort) {
        var flapCluster = defaultCluster(basePort);

        flapCluster.withPingIntervalForNewNodes(FLAP_PING_INTERVAL);

        return flapCluster;
    }

    private void startCluster(IntFunction<EmberCluster> clusterAt) {
        var startedAt = System.currentTimeMillis();

        // #1667: a port lost between the probe and the bind moves the start to a fresh block instead of failing.
        cluster = EmberTestPorts.startedCluster(PORTS, clusterAt, START_BOUND);
        awaitCondition("a leader is elected", 60_000L, () -> cluster.currentLeader().isPresent());
        sleep(Math.max(0, COLD_BOOT_CLEARANCE_MS - (System.currentTimeMillis() - startedAt)));
        assertThat(cluster.nodeCount()).as("control: no node fenced before the black-hole").isEqualTo(CLUSTER_SIZE);
    }

    /// #4251: pins the ClusterSync ping period every node of the cluster was created with, read back from the harness, so
    /// a seam that stops reaching the nodes fails here at once instead of as a rare flake.
    private void assertPingInterval(TimeSpan expected) {
        assertThat(cluster.allNodes()).as("nodes whose ping period is pinned").hasSize(CLUSTER_SIZE);
        cluster.allNodes()
               .forEach(node -> assertThat(pingIntervalOf(node)).as("ClusterSync ping period of %s", node.self().id())
                                                                .isEqualTo(some(expected)));
    }

    private Option<TimeSpan> pingIntervalOf(AetherNode node) {
        return cluster.timeoutsOf(node.self().id())
                      .map(timeouts -> timeouts.cluster().pingInterval());
    }

    private void assertFences(String target) {
        var node = cluster.getNode(target).unwrap();
        var blackholedAt = System.currentTimeMillis();

        cluster.blackhole(target).await(STOP_BOUND);
        var fencedAfter = awaitFence(target, node, blackholedAt);

        log.info("#1560 probe: {} fenced after {} ms", target, fencedAfter);
        assertThat(fencedAfter).as("black-holed core %s self-fences within %d ms", target, FENCE_BOUND_MS)
                               .isBetween(0L, FENCE_BOUND_MS);
    }

    private long awaitFence(String target, AetherNode node, long blackholedAt) {
        var deadline = blackholedAt + OBSERVE_MS;

        while (System.currentTimeMillis() < deadline) {
            if (cluster.getNode(target).isEmpty()) {
                return System.currentTimeMillis() - blackholedAt;
            }
            log.info("#1560 probe t+{}ms {}: quorumLoss={} fsm={}",
                     System.currentTimeMillis() - blackholedAt,
                     target,
                     node.quorumLossSnapshot(),
                     node.membershipFsm().memberStates());
            sleep(1_000);
        }

        return -1L;
    }

    private static void awaitCondition(String what, long boundMs, java.util.function.BooleanSupplier condition) {
        var deadline = System.currentTimeMillis() + boundMs;

        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("timed out waiting: " + what);
            }
            sleep(250);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

}
