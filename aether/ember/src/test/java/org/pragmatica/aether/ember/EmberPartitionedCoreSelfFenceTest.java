// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.TimeoutsConfig;
import org.pragmatica.aether.deployment.membership.ntt.QuorumLossSnapshot;
import org.pragmatica.aether.e2e.slice.EchoService;
import org.pragmatica.aether.invoke.InvocationAdmission;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.MethodHandle;
import org.pragmatica.aether.slice.SliceInvokerFacade;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.type.TypeToken;
import org.pragmatica.lang.utils.Causes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.pragmatica.aether.ember.ServingGateRig.probe;
import static org.pragmatica.aether.ember.ServingGateRig.refusedByGate;
import static org.pragmatica.aether.ember.ServingGateRig.registerProbe;
import static org.pragmatica.lang.Option.some;

/// #1560, #4271: a single black-holed core of a five-core cluster must fence itself within a bounded interval, whether or not
/// it is the leader. These are armed FSM2 cores, so the fence is the serving gate: the core refuses slice execution and stays
/// up. It does not drain or exit; LEGACY cores, workers and never-armed cores still do.
///
/// The gate is read where it acts: a probe slice registered on the node's own invocation handler, called through the admission
/// every local slice call passes. The compute provider refuses to terminate instances, so the majority cannot reap the
/// core first and only the core itself could leave the cluster.
///
/// The black-hole starts only after the cold-boot convergence window has elapsed on every node, because a quorum-loss
/// self-drain is deliberately deferred during that window (A6): a drain that is merely deferred must not read as no drain.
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
    /// The gate closes one quorum timeout (15 s) after the last applied heartbeat; the bound leaves room for a loaded CI host.
    private static final long FENCE_BOUND_MS = 30_000L;
    /// Past the point where a draining core was gone: it left about 19 s after the black-hole when quorum loss still drained it (#1560).
    private static final long OBSERVE_MS = 60_000L;
    private static final long PROBE_EVERY_MS = 250L;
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

    private static final Artifact HTTP_PROBE = Artifact.artifact("org.example:serving-gate-http-probe:1.0.0").unwrap();
    private static final Duration HTTP_BOUND = Duration.ofSeconds(10);

    private EmberCluster cluster;

    @AfterEach
    void tearDown() {
        if (cluster != null) {
            cluster.stop().await(STOP_BOUND);
        }
    }

    @Test
    @Timeout(660)
    void blackholedNonLeaderCore_closesItsServingGate_withinBound_andDoesNotDrain() {
        startCluster();
        assertPingInterval(DEFAULT_PING_INTERVAL);
        var leader = cluster.currentLeader().unwrap();
        var target = cluster.allNodes()
                            .stream()
                            .map(node -> node.self().id())
                            .filter(id -> !id.equals(leader))
                            .findFirst()
                            .orElseThrow();

        assertGatesWithoutDraining(target);
    }

    @Test
    @Timeout(660)
    void blackholedLeaderCore_closesItsServingGate_withinBound_andDoesNotDrain() {
        startCluster();

        assertGatesWithoutDraining(cluster.currentLeader().unwrap());
    }

    /// #4317: app HTTP takes the gate through the production assembly. An app request invokes the local router, not the slice
    /// bridge, so the probe slice of the other tests does not see whether HTTP admission carries the gate. The route is a
    /// real generated one ([EchoService]), published through the node's own route publisher before the black-hole.
    @Test
    @Timeout(660)
    void blackholedCore_answersAppHttpWith503_whileItsServingGateIsClosed() {
        startCluster();
        var target = follower();
        var node = cluster.getNode(target).unwrap();

        registerProbe(node);
        publishPingRoute(node);
        awaitCondition("control: " + target + " serves GET /ping while its gate is open",
                       60_000L,
                       () -> ping(node).statusCode() == 200);
        var blackholedAt = System.currentTimeMillis();

        cluster.blackhole(target).await(STOP_BOUND);
        assertThat(awaitGateClosed(target, node, blackholedAt)).as("black-holed core %s closes its gate", target)
                                                               .isBetween(0L, FENCE_BOUND_MS);
        var refused = ping(node);

        assertThat(refused.statusCode()).as("GET /ping on the closed core %s: %s", target, refused.body())
                                        .isEqualTo(503);
        assertThat(refused.body()).as("the refusal is the serving gate's")
                                  .contains(InvocationAdmission.Error.QUORUM_UNAVAILABLE.message());
    }

    /// The false-fence guard for the #1560 re-check: a healthy five-core cluster in which ONE non-leader
    /// flaps — black-holed until it is armed (bounded by [#SUSPECT_BOUND_MS]), then healed until every survivor sees it Member (bounded by [#REFUTE_BOUND_MS]) and for [#PONG_RESET_WAIT_MS] more,
    /// [#FLAP_CYCLES] times — must never fence any node: none leaves, and no node's serving gate ever closes (sampled on every node for the whole test,
    /// [#PROBE_EVERY_MS] apart). Armed on every cycle, and at the end by every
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
        var gates = GateSampler.gateSampler(cluster.allNodes());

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
        assertThat(gates.stopped()).as("control: the gate sampler ran until the end of the test").isTrue();
        assertThat(gates.refusals()).as("no node of a healthy cluster with one flapping peer closes its serving gate").isEmpty();
        assertThat(gates.admitted()).as("control: every node admitted the probe slice while it was sampled").hasSize(CLUSTER_SIZE);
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

    private String follower() {
        var leader = cluster.currentLeader().unwrap();

        return cluster.allNodes()
                      .stream()
                      .map(node -> node.self().id())
                      .filter(id -> !id.equals(leader))
                      .findFirst()
                      .orElseThrow();
    }

    /// The route never calls out, so the invoker facade it is published with is never used.
    private static void publishPingRoute(AetherNode node) {
        var published = node.appHttpServer()
                            .httpRoutePublisher()
                            .unwrap()
                            .publishRoutes(HTTP_PROBE,
                                           EchoService.class.getClassLoader(),
                                           EchoService.echoService(),
                                           new NoCalls())
                            .await(STOP_BOUND);

        assertThat(published.isSuccess()).as("the echo routes are published: %s", published).isTrue();
    }

    private static final class NoCalls implements SliceInvokerFacade {
        @Override
        public <R, T> Result<MethodHandle<R, T>> methodHandle(String sliceArtifact,
                                                              String methodName,
                                                              TypeToken<T> requestType,
                                                              TypeToken<R> responseType) {
            return Causes.cause("the echo slice calls no other slice").result();
        }
    }

    private static HttpResponse<String> ping(AetherNode node) {
        var port = node.appHttpServer().boundPort().unwrap();
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://localhost:" + port + "/ping"))
                                 .timeout(HTTP_BOUND)
                                 .GET()
                                 .build();

        try (var client = HttpClient.newHttpClient()) {
            return client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                         .join();
        }
    }

    private void startCluster() {
        startCluster(EmberPartitionedCoreSelfFenceTest::defaultCluster);
    }

    private static EmberCluster defaultCluster(int basePort) {
        var defaultCluster = emberCluster(CLUSTER_SIZE, basePort, basePort + MGMT_OFFSET, basePort + APP_HTTP_OFFSET, "psf");

        defaultCluster.withComputeProviderDecorator(ServingGateRig.BlockedTermination::new);

        return defaultCluster;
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

    private void assertGatesWithoutDraining(String target) {
        var node = cluster.getNode(target).unwrap();

        registerProbe(node);
        assertThat(probe(node).isSuccess()).as("control: %s executes the probe slice before the black-hole", target).isTrue();
        var blackholedAt = System.currentTimeMillis();

        cluster.blackhole(target).await(STOP_BOUND);
        var closedAfter = awaitGateClosed(target, node, blackholedAt);

        log.info("#4271 probe: {} closed its serving gate after {} ms", target, closedAfter);
        assertThat(closedAfter).as("black-holed core %s refuses slice execution within %d ms", target, FENCE_BOUND_MS)
                               .isBetween(0L, FENCE_BOUND_MS);
        assertStaysGated(target, node, blackholedAt);
    }

    private long awaitGateClosed(String target, AetherNode node, long blackholedAt) {
        var deadline = blackholedAt + OBSERVE_MS;

        while (System.currentTimeMillis() < deadline) {
            if (refusedByGate(probe(node))) {
                return System.currentTimeMillis() - blackholedAt;
            }
            logProbe(target, node, blackholedAt);
            sleep(PROBE_EVERY_MS);
        }

        return -1L;
    }

    /// For the rest of the window the core is up, refuses with the gate's own reason, and has not exited, while its quorum-loss
    /// detector stays armed and below threshold: the condition that drains a core with no gate.
    private void assertStaysGated(String target, AetherNode node, long blackholedAt) {
        while (System.currentTimeMillis() < blackholedAt + OBSERVE_MS) {
            assertThat(cluster.getNode(target).isPresent()).as("%s gates instead of draining: still running %d ms after the black-hole",
                                                               target,
                                                               System.currentTimeMillis() - blackholedAt)
                                                           .isTrue();
            assertThat(refusedByGate(probe(node))).as("%s keeps its serving gate closed", target).isTrue();
            sleep(1_000);
        }
        logProbe(target, node, blackholedAt);
        assertThat(cluster.exitCodeOf(target)).as("%s did not exit", target).isEqualTo(Option.none());
        assertThat(node.quorumLossSnapshot().filter(QuorumLossSnapshot::belowThreshold).filter(QuorumLossSnapshot::armed).isPresent())
            .as("%s's quorum-loss detector is armed and below threshold, so only the gate kept it from draining", target)
            .isTrue();
    }

    private static void logProbe(String target, AetherNode node, long blackholedAt) {
        log.info("#4271 probe t+{}ms {}: quorumLoss={} fsm={}",
                 System.currentTimeMillis() - blackholedAt,
                 target,
                 node.quorumLossSnapshot(),
                 node.membershipFsm().memberStates());
    }

    /// Calls the probe slice on every node each [#PROBE_EVERY_MS] until stopped, and keeps which nodes admitted it and every
    /// refusal by the serving gate.
    private static final class GateSampler {
        private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
        private final ConcurrentHashMap<String, AtomicInteger> admitted = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, AtomicInteger> refusals = new ConcurrentHashMap<>();
        private ScheduledFuture<?> sampling;

        static GateSampler gateSampler(List<AetherNode> nodes) {
            var sampler = new GateSampler();

            nodes.forEach(ServingGateRig::registerProbe);
            sampler.sampling = sampler.timer.scheduleWithFixedDelay(() -> nodes.forEach(sampler::sample),
                                                                    0L,
                                                                    PROBE_EVERY_MS,
                                                                    TimeUnit.MILLISECONDS);
            return sampler;
        }

        private void sample(AetherNode node) {
            var outcome = probe(node);

            if (outcome.isSuccess()) {
                count(admitted, node);
            } else if (refusedByGate(outcome)) {
                count(refusals, node);
            }
        }

        private static void count(ConcurrentHashMap<String, AtomicInteger> counts, AetherNode node) {
            counts.computeIfAbsent(node.self().id(), _ -> new AtomicInteger()).incrementAndGet();
        }

        /// Stops the sampler; false when a sample had already ended it by throwing.
        boolean stopped() {
            var running = !sampling.isDone();

            timer.shutdownNow();
            return running;
        }

        Map<String, AtomicInteger> admitted() {
            return admitted;
        }

        Map<String, AtomicInteger> refusals() {
            return refusals;
        }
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
