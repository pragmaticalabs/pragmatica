// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerKey;
import org.pragmatica.aether.stream.StreamCreateOutcome;
import org.pragmatica.cluster.state.kvstore.StaleSubmission;
import org.pragmatica.consensus.rabia.SubmissionOutcome;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

/// #4334 on whole nodes: writers of one key that submit at the same moment do not fail a node boot or a stream create, although the
/// store refuses the submissions that commit after a higher stamp ([StaleSubmission]).
///
/// Nodes of one JVM share the system clock, so every second round gives one node a submission clock [#SKEW_MS] ahead and another one as
/// far behind. Both tests count the refusals in the committed ledgers of the engines and fail without one: such a run proves nothing.
@PortBudget
class EmberConcurrentWritersTest {
    private static final Logger log = LoggerFactory.getLogger(EmberConcurrentWritersTest.class);

    private static final int NODES = 5;
    private static final int CREATORS = 3;
    private static final int ROUNDS = 20;
    private static final long SKEW_MS = 5_000L;
    private static final String PREFIX = "cw";
    private static final Set<String> ALL_IDS = IntStream.rangeClosed(1, NODES)
                                                        .mapToObj(i -> PREFIX + "-" + i)
                                                        .collect(Collectors.toUnmodifiableSet());
    private static final int SLOTS = 2 * NODES;
    private static final int MGMT_OFFSET = 40;
    private static final int APP_OFFSET = 80;
    private static final EmberTestPorts.Block PORTS = new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST,
                                                                                EmberTestPorts.POOL_LAST,
                                                                                EmberTestPorts.POOL_STEP,
                                                                                SLOTS,
                                                                                MGMT_OFFSET,
                                                                                APP_OFFSET);
    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(120).seconds();
    private static final TimeSpan MARKER_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();

    /// Every node constructed in the current round, started or not: its ledger stays readable after a failed start.
    private final List<AetherNode> created = new CopyOnWriteArrayList<>();
    private EmberCluster cluster;

    @AfterEach
    void tearDown() {
        stopCluster();
    }

    @Test
    @Timeout(2_400)
    void fiveNodesStartedTogetherFromEmpty_allComeUp_everyTime() {
        var failures = new ArrayList<String>();
        var refusals = new TreeMap<String, Integer>();

        for (int round = 1; round <= ROUNDS; round++) {
            var skewed = round % 2 == 0;
            var outcome = startRound(skewed);
            var refused = refusalsByKey();

            log.info("#4334 start {}/{} skewed={}: {}; refused submissions by key: {}", round, ROUNDS, skewed, outcome, refused);
            refused.forEach((key, count) -> refusals.merge(key, count, Integer::sum));
            if (!outcome.isEmpty()) {
                failures.add("start " + round + " (skewed=" + skewed + "): " + outcome);
            }
            stopCluster();
        }
        log.info("#4334 {} starts, {} failed, refused submissions by key: {}", ROUNDS, failures.size(), refusals);
        assertThat(failures).as("starts in which a node did not come up").isEmpty();
        assertThat(refusals).as("without one StaleSubmission in %s starts this test proves nothing", ROUNDS).isNotEmpty();
    }

    @Test
    @Timeout(900)
    void oneStreamCreatedFromThreeNodesTogether_answersEveryCreator() throws Exception {
        assertThat(startRound(true)).as("the cluster starts").isEmpty();
        var failures = new ArrayList<String>();

        for (int round = 1; round <= ROUNDS; round++) {
            failures.addAll(createTogether("together-" + round));
        }
        var refused = refusalsByKey();
        var streamRefusals = refused.keySet().stream().filter(key -> key.contains("together-")).toList();

        log.info("#4334 {} streams, {} failed creates, refused submissions by key: {}", ROUNDS, failures.size(), refused);
        assertThat(failures).as("creates answered neither with success nor with already-exists").isEmpty();
        assertThat(streamRefusals).as("without one StaleSubmission on a stream key this test proves nothing").isNotEmpty();
    }

    /// Empty when all nodes came up and the boot marker of each is decided, else what went wrong.
    private String startRound(boolean skewed) {
        created.clear();
        try {
            cluster = EmberTestPorts.startedCluster(PORTS,
                                                    base -> newCluster(base, skewed),
                                                    EmberConcurrentWritersTest::startTogether,
                                                    EmberCluster::stop,
                                                    START_BOUND);
        } catch (AssertionError failed) {
            return String.valueOf(failed.getMessage());
        }
        return markerFailures();
    }

    private EmberCluster newCluster(int base, boolean skewed) {
        var fresh = EmberCluster.emberCluster(NODES, base, base + MGMT_OFFSET, base + APP_OFFSET, PREFIX);

        created.clear();
        fresh.nodeFactoryForTest((config, exit) -> AetherNode.aetherNode(config, exit).onSuccess(created::add));
        if (skewed) {
            fresh.withSubmissionClock(PREFIX + "-1", () -> System.currentTimeMillis() + SKEW_MS);
            fresh.withSubmissionClock(PREFIX + "-2", () -> System.currentTimeMillis() - SKEW_MS);
        }
        return fresh;
    }

    /// Every node is constructed first and none is started, then all five start in one pass.
    private static Promise<Unit> startTogether(EmberCluster cluster) {
        return cluster.startWithLateGenesisMembers(ALL_IDS)
                      .flatMap(_ -> cluster.startHeldBackNodes());
    }

    /// `AetherNode.start()` does not wait for the marker check, so its outcome is read here.
    private String markerFailures() {
        var up = cluster.allNodes();

        if (up.size() != NODES) {
            return up.size() + " of " + NODES + " nodes are up";
        }
        return up.stream()
                 .map(EmberConcurrentWritersTest::markerFailure)
                 .filter(failure -> !failure.isEmpty())
                 .collect(Collectors.joining("; "));
    }

    private static String markerFailure(AetherNode node) {
        var outcome = node.dhtMarkerCheck().await(MARKER_BOUND).fold(Cause::message, _ -> "");

        if (!outcome.isEmpty()) {
            return node.self().id() + ": " + outcome;
        }
        return node.kvStore().snapshot().keySet().stream().anyMatch(EncryptionMarkerKey.class::isInstance)
               ? ""
               : node.self().id() + ": no encryption marker, so the boot had no contended write";
    }

    private List<String> createTogether(String stream) throws Exception {
        var config = StreamTripwireSupport.smallRingStream(stream, 1, 100, 60_000L);
        var barrier = new CyclicBarrier(CREATORS);

        try (var executor = Executors.newFixedThreadPool(CREATORS)) {
            var calls = cluster.allNodes()
                               .stream()
                               .sorted((left, right) -> left.self().id().compareTo(right.self().id()))
                               .limit(CREATORS)
                               .<Callable<String>>map(node -> () -> {
                                   barrier.await(30, TimeUnit.SECONDS);
                                   return StreamCreateOutcome.tolerateAlreadyExists(node.streamPartitionManager().createStream(config))
                                                             .fold(cause -> stream + " on " + node.self().id() + ": " + cause.message(),
                                                                   _ -> "");
                               })
                               .toList();
            var failures = new ArrayList<String>();

            for (var answer : executor.invokeAll(calls)) {
                failures.add(answer.get());
            }
            failures.removeIf(String::isEmpty);
            return failures;
        }
    }

    private void stopCluster() {
        if (cluster != null) {
            cluster.stop().await(STOP_BOUND);
            cluster = null;
        }
    }

    /// The submissions the store refused as stale, per refused key. Every replica records the same refusal, so a submission counts once.
    private Map<String, Integer> refusalsByKey() {
        var seen = new HashSet<Object>();
        var byKey = new TreeMap<String, Integer>();

        for (var node : created) {
            var ledger = field(field(field(node, "clusterNode"), "consensus"), "committedLedger");

            synchronized (ledger) {
                for (var submissions : ((Map<?, ?>) field(ledger, "committed")).values()) {
                    ((Map<?, ?>) submissions).forEach((id, entry) -> staleKeyOf(entry).filter(_ -> seen.add(id))
                                                                                      .forEach(key -> byKey.merge(key, 1, Integer::sum)));
                }
            }
        }
        return byKey;
    }

    private static Stream<String> staleKeyOf(Object committed) {
        return ((SubmissionOutcome) field(committed, "outcome")).refusal()
                                                                .stream()
                                                                .filter(StaleSubmission.class::isInstance)
                                                                .map(refusal -> ((StaleSubmission) refusal).key());
    }

    private static Object field(Object owner, String name) {
        try {
            var field = owner.getClass().getDeclaredField(name);

            field.setAccessible(true);
            return field.get(owner);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("no field " + name + " in " + owner.getClass(), e);
        }
    }
}
