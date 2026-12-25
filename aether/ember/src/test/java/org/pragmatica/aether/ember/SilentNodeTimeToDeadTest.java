// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.stream.Stream;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LogEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.RepetitionInfo;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.deployment.membership.MembershipConfig;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.AetherNodeConfig;
import org.pragmatica.aether.node.NodeReplacementWiring;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.quic.QuicClusterNetwork;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.swim.SwimProtocol;
import org.pragmatica.testlogging.LogCapture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #2021: measures how long a node that is silent while its channels stay open takes to be read as dead, with the transport tick
/// and ping a production node gets (`AetherNodeConfig.builder()`: 5 s and 1 s) instead of Ember's (1 s and 10 s). A measurement:
/// it asserts only that each run measured what it claims to, never the 15 s bound. Every value is printed on a line starting T2021.
///
/// - Healthy before: every survivor's SWIM read the victim HEALTHY, then it goes silent. Time zero is the silencing.
/// - Never seen healthy: the victim is a configured core the survivors formed without; it comes up already silent, inside their
///   cold-boot window. Its Hello still attaches the channels. Time zero is the first attach on any survivor.
///
/// The victim alone gets a long `splitTimeout`: with the default it drains itself after losing quorum and closes its channels,
/// which ends the condition under measurement. A hung process does not do that.
@PortBudget
class SilentNodeTimeToDeadTest {
    private static final int MGMT_OFFSET = 40;
    private static final int APP_HTTP_OFFSET = 80;
    private static final TimeSpan PRODUCTION_TICK = timeSpan(5).seconds();
    private static final TimeSpan PRODUCTION_PING = timeSpan(1).seconds();
    private static final TimeSpan VICTIM_SPLIT_TIMEOUT = timeSpan(30).minutes();
    private static final TimeSpan START_BOUND = timeSpan(120).seconds();
    private static final TimeSpan STOP_BOUND = timeSpan(60).seconds();
    private static final long BOUND_MS = 120_000L;
    private static final long DEAD_BOUND_MS = 180_000L;
    private static final long SAMPLE_MS = 10L;
    private static final long CUT_MS = 5L;
    /// How long after the first attach the SWIM cut is still re-applied: it acts only on a transport that is already running.
    private static final long CUT_AFTER_ATTACH_MS = 5_000L;
    private static final int LEADER_ATTEMPTS = 5;
    private static final int RUNS = 5;

    private final Map<String, AetherNode> built = new ConcurrentHashMap<>();
    private final List<LogCapture> captures = new ArrayList<>();
    private EmberCluster cluster;

    @AfterEach
    void tearDown() {
        stopCluster();
    }

    @RepeatedTest(RUNS)
    @Timeout(600)
    void timeToDead_healthyBefore_threeCores(RepetitionInfo info) {
        healthyBeforeItWentSilent(3, info.getCurrentRepetition());
    }

    @RepeatedTest(RUNS)
    @Timeout(600)
    void timeToDead_healthyBefore_fiveCores(RepetitionInfo info) {
        healthyBeforeItWentSilent(5, info.getCurrentRepetition());
    }

    @RepeatedTest(RUNS)
    @Timeout(600)
    void timeToDead_neverSeenHealthy_threeCores(RepetitionInfo info) {
        neverSeenHealthy(3, info.getCurrentRepetition());
    }

    @RepeatedTest(RUNS)
    @Timeout(600)
    void timeToDead_neverSeenHealthy_fiveCores(RepetitionInfo info) {
        neverSeenHealthy(5, info.getCurrentRepetition());
    }

    private void healthyBeforeItWentSilent(int size, int run) {
        var victimId = NodeId.nodeId("sha-" + size).unwrap();

        startUntilTheVictimFollows(size, victimId);
        var survivors = survivorsOf(victimId);

        await("every survivor's SWIM reads the victim healthy", () -> survivors.stream().allMatch(node -> healthy(node, victimId)));
        await("every survivor has a channel to the victim", () -> survivors.stream().allMatch(node -> connected(node, victimId)));
        captureLogs();
        var silencedAt = System.currentTimeMillis();

        built.get(victimId.id()).blackhole(true);
        var observed = observe(survivors, victimId, silencedAt);

        report("healthy-before", size, run, observed, survivors, victimId, silencedAt);
        assertThat(observed.everHealthy().keySet()).as("every survivor read the victim healthy at the silencing").hasSize(size - 1);
    }

    private void neverSeenHealthy(int size, int run) {
        var victimId = NodeId.nodeId("shb-" + size).unwrap();

        cluster = startedCluster(size, victimId, Set.of(victimId.id()));
        var survivors = survivorsOf(victimId);

        await("the survivors elect a leader", () -> survivors.stream().anyMatch(AetherNode::isLeader));
        captureLogs();
        var victim = built.get(victimId.id());

        victim.blackhole(true);
        cluster.startHeldBackNodes().onResult(result -> System.out.println("T2021 victim start settled: " + result));
        var attachedAt = cutUntilAttached(victim, victimId, survivors);
        var observed = observe(survivors, victimId, attachedAt);

        report("never-healthy", size, run, observed, survivors, victimId, attachedAt);
        assertThat(observed.everHealthy()).as("no survivor's SWIM ever read the victim healthy").isEmpty();
    }

    /// Re-applies the cut every few milliseconds until it has outlived the start of the victim's SWIM transport, and answers when the
    /// first survivor had a channel to it.
    private static long cutUntilAttached(AetherNode victim, NodeId victimId, List<AetherNode> survivors) {
        var deadline = System.currentTimeMillis() + BOUND_MS;
        var attachedAt = -1L;

        while (attachedAt < 0 || System.currentTimeMillis() < attachedAt + CUT_AFTER_ATTACH_MS) {
            victim.blackhole(true);

            if (attachedAt < 0 && survivors.stream().anyMatch(node -> connected(node, victimId))) {
                attachedAt = System.currentTimeMillis();
            }
            assertThat(System.currentTimeMillis()).as("the silent victim attaches a channel in time").isLessThan(deadline);
            sleep(CUT_MS);
        }

        return attachedAt;
    }

    /// What the survivors showed from time zero on, in ms after it, by node id.
    private record Observed(Map<String, Long> deadAt, Map<String, Long> channelLostAt, Map<String, Long> everHealthy, String leader) {}

    private static Observed observe(List<AetherNode> survivors, NodeId victimId, long zero) {
        var deadAt = new TreeMap<String, Long>();
        var lostAt = new TreeMap<String, Long>();
        var healthyAt = new TreeMap<String, Long>();
        var leader = "none";

        while (deadAt.size() < survivors.size() && System.currentTimeMillis() < zero + DEAD_BOUND_MS) {
            for (var node : survivors) {
                var id = node.self().id();
                var now = System.currentTimeMillis() - zero;

                if (!alive(node, victimId)) {
                    deadAt.putIfAbsent(id, now);
                }

                if (!connected(node, victimId)) {
                    lostAt.putIfAbsent(id, now);
                }

                if (healthy(node, victimId)) {
                    healthyAt.putIfAbsent(id, now);
                }

                if (node.isLeader()) {
                    leader = id;
                }
            }
            sleep(SAMPLE_MS);
        }

        return new Observed(deadAt, lostAt, healthyAt, leader);
    }

    private void report(String kind, int size, int run, Observed observed, List<AetherNode> survivors, NodeId victimId, long zero) {
        var head = "T2021 " + kind + " cores=" + size + " run=" + run;
        var leaderDead = Option.option(observed.deadAt().get(observed.leader())).map(ms -> ms + " ms").or("not within " + DEAD_BOUND_MS + " ms");

        System.out.println(head + " leader=" + observed.leader() + " leaderReadsDead=" + leaderDead + " deadBySurvivor=" + observed.deadAt()
                           + " channelLost=" + observed.channelLostAt() + " swimHealthySeen=" + observed.everHealthy()
                           + " victimExit=" + cluster.exitCodeOf(victimId.id()) + " load=" + java.lang.management.ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage());
        captures.stream()
                .flatMap(capture -> capture.events().stream())
                .filter(event -> event.getMessage().getFormattedMessage().contains(victimId.id()))
                .filter(event -> !event.getMessage().getFormattedMessage().contains("blackhole="))
                .sorted(java.util.Comparator.comparingLong(LogEvent::getTimeMillis))
                .limit(120)
                .forEach(event -> System.out.println(head + " +" + (event.getTimeMillis() - zero) + " ms [" + event.getThreadName() + "] "
                                                     + event.getLevel() + " " + event.getMessage().getFormattedMessage()));
        assertThat(survivors).as("survivors were observed").hasSize(size - 1);
    }

    /// The victim's id is fixed before the start (its config differs), so a cluster it happens to lead is stopped and started again.
    private void startUntilTheVictimFollows(int size, NodeId victimId) {
        for (int attempt = 1; attempt <= LEADER_ATTEMPTS; attempt++) {
            cluster = startedCluster(size, victimId, Set.of());
            await("a leader is elected", () -> built.values().stream().anyMatch(AetherNode::isLeader));

            if (!built.get(victimId.id()).isLeader()) {
                return;
            }
            stopCluster();
        }
        throw new AssertionError("the victim led in each of " + LEADER_ATTEMPTS + " clusters");
    }

    private EmberCluster startedCluster(int size, NodeId victimId, Set<String> heldBack) {
        var prefix = victimId.id().substring(0, victimId.id().lastIndexOf('-'));
        var block = new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST,
                                             EmberTestPorts.POOL_LAST,
                                             EmberTestPorts.POOL_STEP,
                                             2 * size + 4,
                                             MGMT_OFFSET,
                                             APP_HTTP_OFFSET);

        return EmberTestPorts.startedCluster(block,
                                             base -> clusterAt(base, size, prefix, victimId),
                                             started -> started.start(heldBack),
                                             EmberCluster::stop,
                                             START_BOUND);
    }

    private EmberCluster clusterAt(int base, int size, String prefix, NodeId victimId) {
        built.clear();
        var created = emberCluster(size, base, base + MGMT_OFFSET, base + APP_HTTP_OFFSET, prefix);

        created.nodeFactoryForTest((config, exit) -> node(atProductionTransport(config, victimId), exit));

        return created;
    }

    private Result<AetherNode> node(AetherNodeConfig config, IntConsumer exit) {
        return AetherNode.aetherNode(config, exit)
                         .onSuccess(node -> built.put(config.self().id(), node));
    }

    /// The same config with the production tick and ping, and for the victim alone a `splitTimeout` it never reaches.
    private static AetherNodeConfig atProductionTransport(AetherNodeConfig c, NodeId victimId) {
        var t = c.topology();
        var topology = new TopologyConfig(t.self(), t.clusterSize(), PRODUCTION_TICK, PRODUCTION_PING, t.helloTimeout(),
                                          t.coreNodes(), t.tls(), t.backoff(), t.coreMax(), t.coreMin());
        var membership = c.self().equals(victimId)
                         ? Option.some(new MembershipConfig(VICTIM_SPLIT_TIMEOUT))
                         : c.membership();

        return new AetherNodeConfig(topology, c.protocol(), c.sliceAction(), c.sliceConfig(), c.managementPort(), c.artifactRepo(),
                                    c.cache(), c.tls(), c.quicTls(), c.appHttp(), c.controllerConfig(), c.configProvider(),
                                    c.environment(), c.autoHeal(), c.observability(), c.atomicity(), c.activationGated(), c.timeouts(),
                                    c.certificateProvider(), c.workerConfig(), c.deploymentDefaults(), c.managementHttpProtocol(),
                                    c.storageConfig(), c.backupConfig(), membership, c.streaming(), c.clusterName(),
                                    c.storageEncryption(), c.alerts(), c.clusterSecret());
    }

    private void captureLogs() {
        Stream.of(SwimProtocol.class, QuicClusterNetwork.class, MembershipFsm.class)
              .map(type -> LogCapture.capture(type, Level.INFO, false))
              .forEach(captures::add);
    }

    private List<AetherNode> survivorsOf(NodeId victimId) {
        return built.values().stream().filter(node -> !node.self().equals(victimId)).toList();
    }

    private static boolean healthy(AetherNode node, NodeId victimId) {
        return node.metricsCollector().peerLocallyAlive(victimId);
    }

    private static boolean connected(AetherNode node, NodeId victimId) {
        return node.connectedPeerIds().contains(victimId);
    }

    private static boolean alive(AetherNode node, NodeId victimId) {
        return ((NodeReplacementWiring.Wired) node.nodeReplacementService()).memberAlive(victimId);
    }

    private void stopCluster() {
        captures.forEach(LogCapture::close);
        captures.clear();
        Option.option(cluster).onPresent(this::stopWithUnregistered);
        cluster = null;
    }

    /// A held-back node is registered only when its start resolves, which a silent one's may never do, so it is stopped by hand.
    private void stopWithUnregistered(EmberCluster running) {
        var registered = running.allNodes().stream().map(node -> node.self().id()).toList();

        running.stop().await(STOP_BOUND);
        built.forEach((id, node) -> {
            if (!registered.contains(id)) {
                node.stop().await(STOP_BOUND);
            }
        });
    }

    private static void await(String what, BooleanSupplier condition) {
        var deadline = System.currentTimeMillis() + BOUND_MS;

        while (!condition.getAsBoolean()) {
            assertThat(System.currentTimeMillis()).as("timed out waiting: " + what).isLessThan(deadline);
            sleep(SAMPLE_MS);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted", e);
        }
    }
}
