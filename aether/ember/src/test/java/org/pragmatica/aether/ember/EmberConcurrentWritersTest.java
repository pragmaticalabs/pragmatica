// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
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
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.LogLevelKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.LogLevelValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValue;
import org.pragmatica.aether.stream.StreamCreateOutcome;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.StaleSubmission;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.NewBatch;
import org.pragmatica.consensus.rabia.SubmissionOutcome;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.Message;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;


/// #4334 on whole nodes: writers of one key that submit at the same moment do not fail a node boot or a stream create, although the
/// store refuses the submissions that would change a key after a higher stamp ([StaleSubmission]).
///
/// Nodes of one JVM share the system clock and a loopback link delivers in microseconds, so a submission almost never commits after a higher
/// stamp. A skewed cluster therefore has one node ([#AHEAD]) with a submission clock [#SKEW_MS] ahead and one ([#BEHIND]) as far behind, and
/// the first other node that writes a contended key loses its outgoing links at that moment: for [#STALL_MS] its consensus messages are held,
/// then delivered in order. The remaining nodes are a quorum and decide their writes of the key, with higher stamps, before they see its write.
/// Both tests read the decision order from the committed ledgers of the engines and fail without one late write, that is one an older
/// submission had decided after the store admitted a newer one of the same marker or stream: such a run proves nothing. The contention itself
/// ends the same without the stamp check, because a late write of an equal marker changes nothing and a stream of another life is refused by
/// its incarnation. So each test also submits, on its running nodes, an older id after a newer one wrote the same key, and requires the
/// refusal. The refusals of the contention are only logged: the fixed cluster may have none.
@PortBudget
class EmberConcurrentWritersTest {
    private static final Logger log = LoggerFactory.getLogger(EmberConcurrentWritersTest.class);
    private static final int NODES = 5;
    private static final int CREATORS = 3;
    private static final int ROUNDS = 20;
    private static final long SKEW_MS = 5_000L;
    private static final long STALL_MS = 100L;
    private static final String PREFIX = "cw";
    private static final String AHEAD = PREFIX + "-1";
    private static final String BEHIND = PREFIX + "-2";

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
    /// The marker and stream entries each batch of the current round wrote, by batch id, read from the batches the nodes send each other.
    private final Map<Object, List<Map.Entry<?, ?>>> contendedWrites = new ConcurrentHashMap<>();
    /// The first writer of each contended key, or of the markers of one start together, whose links stall. One per start, so a quorum remains.
    private final Map<String, NodeId> firstWriters = new ConcurrentHashMap<>();
    private final ScheduledExecutorService stallTimer = Executors.newSingleThreadScheduledExecutor();
    /// The keys whose first writer stalls: the stream test leaves the boot markers alone, so that its cluster starts.
    private Class<?> contended = EncryptionMarkerKey.class;
    private EmberCluster cluster;

    @AfterEach
    void tearDown() {
        stopCluster();
        stallTimer.shutdownNow();
    }

    /// What the committed ledgers of one round hold: all submissions, the refused ones by key, and the late writes by key.
    private record Ledgers(int submissions, Map<String, Integer> refused, Map<String, Integer> late) {}

    /// One batch in the decision order of one replica, and whether the replica refused it.
    private record Decided(long position, Object batchId, boolean refused) {}

    /// One key a batch wrote after the store admitted a write of it with a higher stamp ([#contested]).
    private record LateWrite(Object batchId, Object key) {}

    @Test
    @Timeout(2_400)
    void fiveNodesStartedTogetherFromEmpty_allComeUp_everyTime() {
        var failures = new ArrayList<String>();
        var refusals = new TreeMap<String, Integer>();
        var late = new TreeMap<String, Integer>();
        int started = 0;
        int submissions = 0;

        for (int round = 1; round <= ROUNDS; round++) {
            var skewed = round % 2 == 0;
            var outcome = startRound(skewed);
            var ledgers = readLedgers();

            if (round == 1 && outcome.isEmpty()) {
                assertAnOlderSubmissionIsRefused();
            }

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
            ledgers.late().forEach((key, count) -> late.merge(key, count, Integer::sum));
            if (outcome.isEmpty()) {
                started++;
            } else {
                failures.add("start " + round + " (skewed=" + skewed + "): " + outcome + "; " + ledgers);
            }

            stopCluster();
        }

        log.info("#4334 {} starts, {} up, {} failed; {} submissions, refused by key: {}, late by key: {}",
                 ROUNDS,
                 started,
                 failures.size(),
                 submissions,
                 refusals,
                 late);
        assertThat(submissions).as("submissions read from the committed ledgers").isPositive();
        assertThat(late.keySet()).as("without one late marker write in %s starts this test proves nothing", ROUNDS)
                  .anyMatch(key -> key.startsWith("marker"));
        assertThat(failures).as("starts in which a node did not come up").isEmpty();
    }

    @Test
    @Timeout(900)
    void oneStreamCreatedFromThreeNodesTogether_answersEveryCreator() {
        contended = StreamConfigKey.class;
        assertThat(startRound(true)).as("the cluster starts").isEmpty();
        assertAnOlderSubmissionIsRefused();
        var failures = new ArrayList<String>();

        for (int round = 1; round <= ROUNDS; round++) {
            failures.addAll(createTogether("together-" + round));
        }

        var ledgers = readLedgers();
        var lateCreates = ledgers.late().keySet().stream().filter(key -> key.contains("together-")).toList();

        log.info("#4334 {} streams, {} creates, {} failed creates; {}",
                 ROUNDS,
                 ROUNDS * CREATORS,
                 failures.size(),
                 ledgers);
        assertThat(ledgers.submissions()).as("submissions read from the committed ledgers").isPositive();
        assertThat(lateCreates).as("without one late write of a stream key this test proves nothing").isNotEmpty();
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
        contendedWrites.clear();
        firstWriters.clear();
        fresh.nodeFactoryForTest((config, exit) -> AetherNode.aetherNode(config, exit)
                                                             .onSuccess(created::add)
                                                             .onSuccess(node -> interceptInbound(node, skewed)));
        if (skewed) {
            fresh.withSubmissionClock(AHEAD, () -> System.currentTimeMillis() + SKEW_MS);
            fresh.withSubmissionClock(BEHIND, () -> System.currentTimeMillis() - SKEW_MS);
        }

        return fresh;
    }

    /// The filter answers false for a message a stalled link holds.
    private void interceptInbound(AetherNode receiver, boolean skewed) {
        var links = new ConcurrentHashMap<NodeId, Link>();

        receiver.setInboundFaultFilter((sender, message) -> {
            var link = links.computeIfAbsent(sender, _ -> new Link(receiver));

            if (message instanceof NewBatch<?> batch) {
                recordContendedWrites(batch.batch());
                if (skewed && writesFirst(sender, batch.batch())) {
                    link.stall();
                }
            }

            return ! (message instanceof RabiaProtocolMessage) || !link.holds(message);
        });
    }

    /// The node whose clock is ahead never stalls: its stamp is the high one the stalled write loses to.
    private boolean writesFirst(NodeId sender, Batch<?> batch) {
        return ! sender.id()
                       .equals(AHEAD) && puts(batch).filter(put -> contended.isInstance(put.key()))
                                             .flatMap(put -> contendedKey(put.key()))
                                             .anyMatch(key -> firstWriters.computeIfAbsent(key, _ -> sender)
                                                                          .equals(sender));
    }

    private static Stream<String> contendedKey(Object key) {
        return switch (key) {
            case EncryptionMarkerKey _ -> Stream.of("marker");
            case StreamConfigKey stream -> Stream.of(stream.asString());
            default -> Stream.empty();
        };
    }

    private void recordContendedWrites(Batch<?> batch) {
        var writes = puts(batch).filter(put -> contendedKey(put.key()).findAny()
                                                           .isPresent())
                         .<Map.Entry<?, ?>> map(put -> Map.entry(put.key(),
                                                                 put.value()))
                         .toList();

        if (!writes.isEmpty()) {
            contendedWrites.put(batch.id(), writes);
        }
    }

    private static Stream<KVCommand.Put<?, ?>> puts(Batch<?> batch) {
        return batch.commands()
                    .stream()
                    .flatMap(command -> switch (command) {
                                 case KVCommand.Put<?, ?> put -> Stream.of(put);
                                 case KVCommand.FencedWrite<?, ?> write -> write.puts().stream();
                                 default -> Stream.empty();
                             });
    }

    /// The consensus messages of one sender to `receiver`: passed on, or held while the link stalls and then delivered in order.
    private final class Link {
        private final AetherNode receiver;
        private final Queue<Message.Wired> held = new ArrayDeque<>();
        private boolean stalled;

        private Link(AetherNode receiver) {
            this.receiver = receiver;
        }

        private synchronized void stall() {
            if (!stalled) {
                stalled = true;
                stallTimer.schedule(this::release, STALL_MS, TimeUnit.MILLISECONDS);
            }
        }

        private synchronized boolean holds(Message.Wired message) {
            return stalled && held.add(message);
        }

        private synchronized void release() {
            stalled = false;
            for (var message = held.poll(); message != null; message = held.poll()) {
                receiver.route(message);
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

    private List<String> createTogether(String stream) {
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

            for (var answer : Result.lift(() -> executor.invokeAll(calls)).expect("the creates of " + stream + " ran")) {
                failures.add(Result.lift(() -> answer.get()).expect("a create of " + stream + " answered"));
            }

            failures.removeIf(String::isEmpty);

            return failures;
        }
    }

    /// The control of the stamp check on whole nodes: an id minted first, submitted after a newer one wrote the same key, is refused.
    @SuppressWarnings("unchecked")
    private void assertAnOlderSubmissionIsRefused() {
        var node = (ClusterNode<KVCommand<AetherKey>>) field(cluster.allNodes().getFirst(),
                                                             "clusterNode");
        var older = node.submissionIds().next();
        var newer = node.submissionIds().next();

        node.apply(newer, probe("DEBUG")).await(MARKER_BOUND).expect("the newer write of the probe key is applied");
        var late = node.apply(older, probe("TRACE")).await(MARKER_BOUND);

        assertThat(late.fold(StaleSubmission.class::isInstance, _ -> false)).as("the older submission is refused: %s",
                                                                                late)
                  .isTrue();
    }

    private static List<KVCommand<AetherKey>> probe(String level) {
        return List.of(new KVCommand.Put<>(LogLevelKey.forLogger(PREFIX), LogLevelValue.logLevelValue(PREFIX, level)));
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

        return new Ledgers(submissions.size(), byKey, lateByKey());
    }

    /// The late writes most replicas agree on: one replica may record a decided batch again at a later position, a quorum does not.
    private Map<String, Integer> lateByKey() {
        var replicas = new HashMap<LateWrite, Integer>();
        var byKey = new TreeMap<String, Integer>();

        created.forEach(node -> lateWrites(node).forEach(write -> replicas.merge(write, 1, Integer::sum)));
        replicas.entrySet()
                .stream()
                .filter(seen -> seen.getValue() > NODES / 2)
                .flatMap(seen -> contendedKey(seen.getKey().key()))
                .forEach(key -> byKey.merge(key, 1, Integer::sum));

        return byKey;
    }

    /// A batch id is a fixed prefix and then the stamp in fixed width, so their order as text is the order of the stamps.
    private Set<LateWrite> lateWrites(AetherNode node) {
        var newest = new HashMap<Object, String>();
        var held = new HashMap<Object, Object>();
        var late = new HashSet<LateWrite>();

        for (var decided : decisionOrder(node)) {
            var stamp = decided.batchId().toString();

            for (var write : contendedWrites.getOrDefault(decided.batchId(), List.of())) {
                if (stamp.compareTo(newest.getOrDefault(contested(write), "")) < 0) {
                    late.add(new LateWrite(decided.batchId(), write.getKey()));
                } else if (!decided.refused() && admits(Option.option(held.get(write.getKey())),
                                                        write.getValue())) {
                    held.put(write.getKey(), write.getValue());
                    newest.put(contested(write), stamp);
                }
            }
        }

        return late;
    }

    /// What two writes must share to contend: a marker its value too, a stream only its key, because the entry holds the time its creator read.
    private static Object contested(Map.Entry<?, ?> write) {
        return write.getKey() instanceof StreamConfigKey stream
               ? stream
               : write;
    }

    /// Whether the fence of the key lets `value` follow what it holds: a marker is written once, a stream keeps the life it was created with.
    private static boolean admits(Option<Object> held, Object value) {
        return held.map(current -> current instanceof StreamConfigValue stored && value instanceof StreamConfigValue incoming
                                   ? stored.fenceIncarnation() == 0 || stored.fenceIncarnation() == incoming.fenceIncarnation()
                                   : current.equals(value))
                   .or(true);
    }

    private static List<Decided> decisionOrder(AetherNode node) {
        var ledger = field(field(field(node, "clusterNode"), "consensus"), "committedLedger");

        synchronized (ledger) {
            return ((Map<?, ?>) field(ledger, "committed")).entrySet()
                                                           .stream()
                                                           .map(EmberConcurrentWritersTest::decided)
                                                           .sorted(Comparator.comparingLong(Decided::position))
                                                           .toList();
        }
    }

    /// The first position a batch still holds: a repeat only moves a submission later.
    private static Decided decided(Map.Entry<?, ?> batch) {
        return new Decided(((Map<?, ?>) batch.getValue()).values()
                                                         .stream()
                                                         .mapToLong(entry -> (Long) field(entry, "sequence"))
                                                         .min()
                                                         .orElse(Long.MAX_VALUE),
                           batch.getKey(),
                           ((Map<?, ?>) batch.getValue()).values()
                                                         .stream()
                                                         .anyMatch(entry -> ((SubmissionOutcome) field(entry, "outcome")).refusal()
                                                                                                                         .isPresent()));
    }

    private static Stream<String> staleKeyOf(Object committed) {
        return ((SubmissionOutcome) field(committed, "outcome")).refusal()
                                                                .stream()
                                                                .filter(StaleSubmission.class::isInstance)
                                                                .map(refusal -> ((StaleSubmission) refusal).key());
    }

    private static Object field(Object owner, String name) {
        return Result.lift(() -> owner.getClass()
                                      .getDeclaredField(name))
                     .onSuccess(field -> field.setAccessible(true))
                     .flatMap(field -> Result.lift(() -> field.get(owner)))
                     .expect("field " + name + " in " + owner.getClass());
    }
}
