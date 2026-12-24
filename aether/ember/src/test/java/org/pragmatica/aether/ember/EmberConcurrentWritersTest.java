// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerKey;
import org.pragmatica.aether.stream.StreamCreateOutcome;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.StaleSubmission;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.NewBatch;
import org.pragmatica.consensus.rabia.SubmissionOutcome;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;


/// #4334 on whole nodes: writers of one key that submit at the same moment do not fail a node boot or a stream create, although the
/// store refuses the submissions that commit after a higher stamp ([StaleSubmission]).
///
/// Nodes of one JVM share the system clock and a loopback link delivers in microseconds, so a submission almost never commits after a higher
/// stamp. A skewed round therefore gives one node a submission clock [#SKEW_MS] ahead and another one ([#SLOW]) as far behind, and every
/// consensus message the slow node sends arrives [#LINK_DELAY_MS] late, in order: the others decide their writes before they see its write.
/// Both tests count the refusals in the committed ledgers of the engines and fail without one: such a run proves nothing.
@PortBudget
class EmberConcurrentWritersTest {
    private static final Logger log = LoggerFactory.getLogger(EmberConcurrentWritersTest.class);
    private static final int NODES = 5;
    private static final int CREATORS = 3;
    private static final int ROUNDS = 20;
    private static final long SKEW_MS = 5_000L;
    private static final long LINK_DELAY_MS = 50L;
    private static final String PREFIX = "cw";
    private static final String SLOW = PREFIX + "-2";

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
    /// The marker entry each submission of the current round wrote, by submission id, read from the batches the nodes send each other.
    private final Map<Object, Object> markerWrites = new ConcurrentHashMap<>();
    /// Carries the slow node's messages. One thread, so messages with the same delay keep their order.
    private final ScheduledExecutorService slowLink = Executors.newSingleThreadScheduledExecutor();
    private EmberCluster cluster;

    @AfterEach
    void tearDown() {
        stopCluster();
        slowLink.shutdownNow();
    }

    /// What the committed ledgers of one round hold: all submissions, the refused ones by key, and the refused marker writes that carried
    /// the value the store holds, which is an older identical write decided after a newer one.
    private record Ledgers(int submissions, Map<String, Integer> refused, int identicalMarkers) {}

    @Test
    @Timeout(2_400)
    void fiveNodesStartedTogetherFromEmpty_allComeUp_everyTime() {
        var failures = new ArrayList<String>();
        var refusals = new TreeMap<String, Integer>();
        int started = 0;
        int submissions = 0;
        int identicalMarkers = 0;

        for (int round = 1; round <= ROUNDS; round++) {
            var skewed = round % 2 == 0;
            var outcome = startRound(skewed);
            var ledgers = readLedgers();

            log.info("#4334 start {}/{} skewed={}: {}; {}",
                     round,
                     ROUNDS,
                     skewed,
                     outcome.isEmpty()
                     ? "up"
                     : outcome,
                     ledgers);
            ledgers.refused().forEach((key, count) -> refusals.merge(key, count, Integer::sum));
            submissions += ledgers.submissions();
            identicalMarkers += ledgers.identicalMarkers();
            if (outcome.isEmpty()) {
                started++;
            } else {
                failures.add("start " + round + " (skewed=" + skewed + "): " + outcome + "; " + ledgers);
            }

            stopCluster();
        }

        log.info("#4334 {} starts, {} up, {} failed; {} submissions, refused by key: {}, older identical marker writes: {}",
                 ROUNDS,
                 started,
                 failures.size(),
                 submissions,
                 refusals,
                 identicalMarkers);
        assertThat(submissions).as("submissions read from the committed ledgers").isPositive();
        assertThat(refusals).as("without one StaleSubmission in %s starts this test proves nothing", ROUNDS)
                  .isNotEmpty();
        assertThat(identicalMarkers).as("older identical marker writes decided after a newer one").isPositive();
        assertThat(failures).as("starts in which a node did not come up").isEmpty();
    }

    @Test
    @Timeout(900)
    void oneStreamCreatedFromThreeNodesTogether_answersEveryCreator() throws Exception {
        assertThat(startRound(true)).as("the cluster starts").isEmpty();
        var failures = new ArrayList<String>();

        for (int round = 1; round <= ROUNDS; round++) {
            failures.addAll(createTogether("together-" + round));
        }

        var ledgers = readLedgers();
        var streamRefusals = ledgers.refused().keySet().stream().filter(key -> key.contains("together-")).toList();

        log.info("#4334 {} streams, {} creates, {} failed creates; {}",
                 ROUNDS,
                 ROUNDS * CREATORS,
                 failures.size(),
                 ledgers);
        assertThat(ledgers.submissions()).as("submissions read from the committed ledgers").isPositive();
        assertThat(streamRefusals).as("without one StaleSubmission on a stream key this test proves nothing")
                  .isNotEmpty();
        assertThat(failures).as("creates answered neither with success nor with already-exists").isEmpty();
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
        markerWrites.clear();
        fresh.nodeFactoryForTest((config, exit) -> AetherNode.aetherNode(config, exit)
                                                             .onSuccess(created::add)
                                                             .onSuccess(node -> interceptInbound(node, skewed)));
        if (skewed) {
            fresh.withSubmissionClock(PREFIX + "-1", () -> System.currentTimeMillis() + SKEW_MS);
            fresh.withSubmissionClock(SLOW, () -> System.currentTimeMillis() - SKEW_MS);
        }

        return fresh;
    }

    /// The filter answers false for a message it takes over: `receiver` then gets the message from [#slowLink].
    private void interceptInbound(AetherNode receiver, boolean skewed) {
        receiver.setInboundFaultFilter((sender, message) -> {
            if (message instanceof NewBatch<?> batch) {
                recordMarkerWrite(batch.batch());
            }

            if (!skewed || !sender.id()
                                  .equals(SLOW) || !(message instanceof RabiaProtocolMessage)) {
                return true;
            }

            slowLink.schedule(() -> receiver.route(message), LINK_DELAY_MS, TimeUnit.MILLISECONDS);

            return false;
        });
    }

    private void recordMarkerWrite(Batch<?> batch) {
        for (var command : batch.commands()) {
            if (command instanceof KVCommand.FencedWrite<?, ?> write) {
                write.puts()
                     .stream()
                     .filter(put -> put.key() instanceof EncryptionMarkerKey)
                     .forEach(put -> batch.correlationIds()
                                          .forEach(id -> markerWrites.put(id,
                                                                          Map.entry(put.key(),
                                                                                    put.value()))));
            }
        }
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
            return up.size() + " of " + NODES + " nodes are up; marker check of the others: " + downMarkerChecks(up);
        }

        return up.stream()
                 .map(EmberConcurrentWritersTest::markerFailure)
                 .filter(failure -> !failure.isEmpty())
                 .collect(Collectors.joining("; "));
    }

    private List<String> downMarkerChecks(List<AetherNode> up) {
        return created.stream()
                      .filter(node -> up.stream()
                                        .noneMatch(other -> other.self()
                                                                 .equals(node.self())))
                      .map(node -> node.self()
                                       .id()
                                  + ": " + node.dhtMarkerCheck()
                                               .await(MARKER_BOUND)
                                               .fold(Cause::message, _ -> "passed"))
                      .toList();
    }

    private static String markerFailure(AetherNode node) {
        var outcome = node.dhtMarkerCheck().await(MARKER_BOUND).fold(Cause::message, _ -> "");

        if (!outcome.isEmpty()) {
            return node.self()
                       .id() + ": " + outcome;
        }

        return node.kvStore()
                   .snapshot()
                   .keySet()
                   .stream()
                   .anyMatch(EncryptionMarkerKey.class::isInstance)
               ? ""
               : node.self()
                     .id() + ": no encryption marker, so the boot had no contended write";
    }

    private List<String> createTogether(String stream) throws Exception {
        var config = StreamTripwireSupport.smallRingStream(stream, 1, 100, 60_000L);
        var barrier = new CyclicBarrier(CREATORS);

        try (var executor = Executors.newFixedThreadPool(CREATORS)) {
            var calls = cluster.allNodes()
                               .stream()
                               .sorted((left, right) -> left.self()
                                                            .id()
                                                            .compareTo(right.self().id()))
                               .limit(CREATORS)
                               .<Callable<String>> map(node -> () -> {
                                                           barrier.await(30, TimeUnit.SECONDS);

                                                           return StreamCreateOutcome.tolerateAlreadyExists(node.streamPartitionManager()
                                                                                                                .createStream(config)).fold(cause -> stream
                                                                                                                                                    + " on " + node.self()
                                                                                                                                                                   .id()
                                                                                                                                                    + ": " + cause.message(),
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
            EmberTestPorts.releaseClaims();
        }
    }

    /// Every replica records the same submission, so each id counts once.
    private Ledgers readLedgers() {
        var refusedKeys = new HashMap<Object, String>();
        var submissions = new HashSet<Object>();
        var byKey = new TreeMap<String, Integer>();

        for (var node : created) {
            var ledger = field(field(field(node, "clusterNode"), "consensus"), "committedLedger");

            synchronized (ledger) {
                for (var committed : ((Map<?, ?>) field(ledger, "committed")).values()) {
                    ((Map<?, ?>) committed).forEach((id, entry) -> {
                        submissions.add(id);
                        staleKeyOf(entry).forEach(key -> refusedKeys.put(id, key));
                    });
                }
            }
        }

        refusedKeys.values().forEach(key -> byKey.merge(key, 1, Integer::sum));

        return new Ledgers(submissions.size(), byKey, identicalMarkers(refusedKeys.keySet()));
    }

    private int identicalMarkers(Set<Object> refusedIds) {
        var held = created.stream()
                          .flatMap(node -> node.kvStore()
                                               .snapshot()
                                               .entrySet()
                                               .stream())
                          .filter(entry -> entry.getKey() instanceof EncryptionMarkerKey)
                          .map(entry -> (Object) Map.entry(entry.getKey(),
                                                           entry.getValue()))
                          .collect(Collectors.toSet());

        return (int) refusedIds.stream()
                               .filter(id -> held.contains(markerWrites.getOrDefault(id, "not a marker write")))
                               .count();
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
