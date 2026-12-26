// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.stream.Collectors;

import org.pragmatica.aether.deployment.membership.MembershipConfig;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.AetherNodeConfig;
import org.pragmatica.aether.node.NodeReplacementWiring;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.io.TimeSpan;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.testing.Pause.pause;
import static org.pragmatica.testing.PollUntil.pollUntil;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;


/// #2021: time until a node that is silent while its channels stay open is no longer counted by a survivor's membership view
/// ("Dead"), with the transport tick and ping a production node gets (`AetherNodeConfig.builder()`: 5 s and 1 s). The asserted
/// bounds are the measured values plus a margin, not a guarantee of the product.
///
/// - Healthy before: every survivor's SWIM read the victim HEALTHY, then it goes silent. Time zero is the silencing.
///   Asserted: the leader at most 12 s, every other survivor at most 22 s.
/// - Never seen healthy: the victim is a configured core the survivors formed without; it comes up already silent, inside their
///   cold-boot window. Its Hello still attaches the channels. Time zero is the first attach on any survivor.
///   Asserted: every survivor, leader included, at least 10 s and at most 18 s.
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
    private static final int CORES = 3;
    private static final long LEADER_DEAD_MAX_MS = 12_000L;
    private static final long FOLLOWER_DEAD_MAX_MS = 22_000L;
    private static final long NEVER_HEALTHY_DEAD_MIN_MS = 10_000L;
    private static final long NEVER_HEALTHY_DEAD_MAX_MS = 18_000L;
    private static final long BOUND_MS = 120_000L;
    private static final long DEAD_BOUND_MS = 180_000L;
    private static final long SAMPLE_MS = 10L;
    private static final long CUT_MS = 5L;
    /// How long after the first attach the SWIM cut is still re-applied: it acts only on a transport that is already running.
    private static final long CUT_AFTER_ATTACH_MS = 5_000L;
    private static final int LEADER_ATTEMPTS = 5;
    private static final int OWN_VIEW_CORES = 5;
    private static final long OWN_PASSIVE_MAX_MS = 15_000L;
    private static final long OWN_WATCHED_MS = 90_000L;

    private final Map<String, AetherNode> built = new ConcurrentHashMap<>();
    private EmberCluster cluster;

    @AfterEach
    void tearDown() {
        stopCluster();
    }

    @Test
    @Timeout(600)
    void silentAfterHealthy_isDeadWithin12sForTheLeader_andWithin22sForOtherSurvivors() {
        var victimId = NodeId.nodeId("sha-" + CORES).unwrap();

        startUntilTheVictimFollows(CORES, victimId);
        var survivors = survivorsOf(victimId);

        await("every survivor's SWIM reads the victim healthy",
              () -> survivors.stream()
                             .allMatch(node -> healthy(node, victimId)));
        await("every survivor has a channel to the victim",
              () -> survivors.stream()
                             .allMatch(node -> connected(node, victimId)));
        await("every survivor counts the victim alive",
              () -> survivors.stream()
                             .allMatch(node -> alive(node, victimId)));
        var silencedAt = System.currentTimeMillis();

        built.get(victimId.id()).blackhole(true);
        var observed = observe(survivors, victimId, silencedAt);
        var others = new TreeMap<>(observed.deadAt());

        others.remove(observed.leader());
        report("healthy-before", observed, victimId);
        assertThat(observed.everHealthy().keySet()).as("every survivor read the victim healthy at the silencing")
                  .hasSize(CORES - 1);
        assertThat(observed.deadAt()).as("every survivor reads the victim Dead").hasSize(CORES - 1);
        assertThat(observed.deadAt().get(observed.leader())).as("ms until the leader %s reads the victim Dead, at most %d",
                                                                observed.leader(),
                                                                LEADER_DEAD_MAX_MS)
                  .isNotNull()
                  .isLessThanOrEqualTo(LEADER_DEAD_MAX_MS);
        assertThat(others.values()).as("ms until each other survivor reads the victim Dead, at most %d: %s",
                                       FOLLOWER_DEAD_MAX_MS,
                                       others)
                  .hasSize(CORES - 2)
                  .allMatch(ms -> ms <= FOLLOWER_DEAD_MAX_MS);
    }

    @Test
    @Timeout(600)
    void silentAndNeverSeenHealthy_isDeadWithin18sForEverySurvivor() {
        var victimId = NodeId.nodeId("shb-" + CORES).unwrap();

        cluster = startedCluster(CORES,
                                 victimId,
                                 Set.of(victimId.id()));
        var survivors = survivorsOf(victimId);

        await("the survivors elect a leader",
              () -> survivors.stream()
                             .anyMatch(AetherNode::isLeader));
        var victim = built.get(victimId.id());

        victim.blackhole(true);
        cluster.startHeldBackNodes().onResult(result -> System.out.println("T2021 victim start settled: " + result));
        var attachedAt = cutUntilAttached(victim, victimId, survivors);
        var observed = observe(survivors, victimId, attachedAt);

        report("never-healthy", observed, victimId);
        assertThat(observed.everHealthy()).as("no survivor's SWIM ever read the victim healthy").isEmpty();
        assertThat(observed.deadAt().values()).as("ms until each survivor reads the victim Dead, between %d and %d: %s",
                                                  NEVER_HEALTHY_DEAD_MIN_MS,
                                                  NEVER_HEALTHY_DEAD_MAX_MS,
                                                  observed.deadAt())
                  .hasSize(CORES - 1)
                  .allMatch(ms -> ms >= NEVER_HEALTHY_DEAD_MIN_MS && ms <= NEVER_HEALTHY_DEAD_MAX_MS);
    }

    /// #4798: five nodes, the links of one stay open but silent. When does that node itself stop its engine? The bound is the one of
    /// the simulated scene with the hint at 13 s. Measured (temper swsbkp0uky1e): PASSIVE after 44.8 s. The transport dropped the
    /// silent links after about 9 s but had each connected again within 30 ms, which takes the hint LINK_LOST back.
    /// `blackhole` drops messages but lets a new handshake through; a network that drops every packet would not.
    @Disabled("#4798: the silent node goes PASSIVE after about 45 s; the reconnect takes the hint back, so a rule that needs the hint does not help yet")
    @Test
    @Timeout(600)
    void silentNode_goesPassiveWithin15s() {
        var victimId = NodeId.nodeId("own-" + OWN_VIEW_CORES).unwrap();

        startUntilTheVictimFollows(OWN_VIEW_CORES, victimId);
        var victim = built.get(victimId.id());
        var peers = survivorsOf(victimId).stream().map(AetherNode::self).toList();

        await("the victim reads every peer healthy and is connected to it",
              () -> peers.stream()
                         .allMatch(peer -> healthy(victim, peer) && connected(victim, peer)));
        await("the victim's engine is active", () -> EmberAmnesiacRestartTest.runtime(victim).isActive());
        var silencedAt = System.currentTimeMillis();

        victim.blackhole(true);
        var view = observeSelf(victim, silencedAt);

        System.out.println("T4798 own view passiveAt=" + view.passiveAt() + " counted=" + view.counted() + " connected=" + view.connected());
        assertThat(view.passiveAt()).as("ms until the silent node goes PASSIVE (-1: never), links: %s", view.connected())
                  .isBetween(0L, OWN_PASSIVE_MAX_MS);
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

            assertThat(System.currentTimeMillis()).as("the silent victim attaches a channel in time")
                      .isLessThan(deadline);
            pause(Duration.ofMillis(CUT_MS));
        }

        return attachedAt;
    }

    /// What the survivors showed from time zero on, in ms after it, by node id.
    private record Observed(Map<String, Long> deadAt,
                            Map<String, Long> channelLostAt,
                            Map<String, Long> everHealthy,
                            String leader) {}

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

            pause(Duration.ofMillis(SAMPLE_MS));
        }

        return new Observed(deadAt, lostAt, healthyAt, leader);
    }

    private void report(String kind, Observed observed, NodeId victimId) {
        System.out.println("T2021 " + kind
                          + " leader=" + observed.leader()
                          + " deadBySurvivor=" + observed.deadAt()
                          + " channelLost=" + observed.channelLostAt()
                          + " swimHealthySeen=" + observed.everHealthy()
                          + " victimExit=" + cluster.exitCodeOf(victimId.id()));
    }

    /// What the silent node itself sees, in ms after the silencing: every change of its set of connected peers and of the voters
    /// it counts for its majority, and when its consensus engine left the active state (-1: never).
    private record OwnView(Map<Long, Set<String>> connected, Map<Long, Integer> counted, long passiveAt) {}

    private static OwnView observeSelf(AetherNode victim, long zero) {
        var connected = new TreeMap<Long, Set<String>>();
        var counted = new TreeMap<Long, Integer>();
        var passiveAt = -1L;

        while (System.currentTimeMillis() < zero + OWN_WATCHED_MS) {
            var now = System.currentTimeMillis() - zero;
            var peers = victim.connectedPeerIds().stream().map(NodeId::id).collect(Collectors.toCollection(TreeSet::new));
            var voters = victim.membershipFsm().coreObservedMembers(victim.self()).size();

            if (connected.isEmpty() || !connected.lastEntry().getValue().equals(peers)) {
                connected.put(now, peers);
            }

            if (counted.isEmpty() || counted.lastEntry().getValue() != voters) {
                counted.put(now, voters);
            }

            if (passiveAt < 0 && !EmberAmnesiacRestartTest.runtime(victim).isActive()) {
                passiveAt = now;
            }

            pause(Duration.ofMillis(SAMPLE_MS));
        }

        return new OwnView(connected, counted, passiveAt);
    }

    /// The victim's id is fixed before the start (its config differs), so a cluster it happens to lead is stopped and started again.
    private void startUntilTheVictimFollows(int size, NodeId victimId) {
        for (int attempt = 1; attempt <= LEADER_ATTEMPTS; attempt++) {
            cluster = startedCluster(size, victimId, Set.of());
            await("a leader is elected",
                  () -> built.values()
                             .stream()
                             .anyMatch(AetherNode::isLeader));
            if (!built.get(victimId.id()).isLeader()) {
                return;
            }

            stopCluster();
        }

        throw new AssertionError("the victim led in each of " + LEADER_ATTEMPTS + " clusters");
    }

    private EmberCluster startedCluster(int size, NodeId victimId, Set<String> heldBack) {
        var prefix = victimId.id().substring(0,
                                             victimId.id().lastIndexOf('-'));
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

        created.withPingIntervalForNewNodes(PRODUCTION_PING);
        created.nodeFactoryForTest((config, exit) -> node(atProductionTransport(config, victimId), exit));

        return created;
    }

    private Result<AetherNode> node(AetherNodeConfig config, IntConsumer exit) {
        return AetherNode.aetherNode(config, exit).onSuccess(node -> built.put(config.self().id(),
                                                                               node));
    }

    /// The same config with the production tick and ping, and for the victim alone a `splitTimeout` it never reaches.
    private static AetherNodeConfig atProductionTransport(AetherNodeConfig c, NodeId victimId) {
        var t = c.topology();
        var topology = new TopologyConfig(t.self(),
                                          t.clusterSize(),
                                          PRODUCTION_TICK,
                                          PRODUCTION_PING,
                                          t.helloTimeout(),
                                          t.coreNodes(),
                                          t.tls(),
                                          t.backoff(),
                                          t.coreMax(),
                                          t.coreMin());
        var membership = c.self().equals(victimId)
                         ? Option.some(new MembershipConfig(VICTIM_SPLIT_TIMEOUT))
                         : c.membership();

        return new AetherNodeConfig(topology,
                                    c.protocol(),
                                    c.sliceAction(),
                                    c.sliceConfig(),
                                    c.managementPort(),
                                    c.artifactRepo(),
                                    c.cache(),
                                    c.tls(),
                                    c.quicTls(),
                                    c.appHttp(),
                                    c.controllerConfig(),
                                    c.configProvider(),
                                    c.environment(),
                                    c.autoHeal(),
                                    c.observability(),
                                    c.atomicity(),
                                    c.activationGated(),
                                    c.timeouts(),
                                    c.certificateProvider(),
                                    c.workerConfig(),
                                    c.deploymentDefaults(),
                                    c.managementHttpProtocol(),
                                    c.storageConfig(),
                                    c.backupConfig(),
                                    membership,
                                    c.streaming(),
                                    c.clusterName(),
                                    c.storageEncryption(),
                                    c.alerts(),
                                    c.clusterSecret());
    }

    private List<AetherNode> survivorsOf(NodeId victimId) {
        return built.values()
                    .stream()
                    .filter(node -> !node.self()
                                         .equals(victimId))
                    .toList();
    }

    private static boolean healthy(AetherNode node, NodeId victimId) {
        return node.metricsCollector()
                   .peerLocallyAlive(victimId);
    }

    private static boolean connected(AetherNode node, NodeId victimId) {
        return node.connectedPeerIds()
                   .contains(victimId);
    }

    private static boolean alive(AetherNode node, NodeId victimId) {
        if (node.nodeReplacementService() instanceof NodeReplacementWiring.Wired wired) {
            return wired.memberAlive(victimId);
        }

        return fail("node replacement is not wired on " + node.self());
    }

    private void stopCluster() {
        Option.option(cluster).onPresent(this::stopWithUnregistered);
        cluster = null;
    }

    /// A held-back node is registered only when its start resolves, which a silent one's may never do, so it is stopped by hand.
    private void stopWithUnregistered(EmberCluster running) {
        var registered = running.allNodes().stream().map(node -> node.self()
                                                                     .id()).toList();

        running.stop().await(STOP_BOUND);
        built.forEach((id, node) -> {
            if (!registered.contains(id)) {
                node.stop()
                    .await(STOP_BOUND);
            }
        });
    }

    private static void await(String what, BooleanSupplier condition) {
        pollUntil(condition::getAsBoolean, Boolean::booleanValue, Duration.ofMillis(BOUND_MS)).assertMet(what);
    }
}
