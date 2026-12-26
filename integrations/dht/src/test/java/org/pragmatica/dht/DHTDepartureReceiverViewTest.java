package org.pragmatica.dht;

import static org.pragmatica.dht.TestVersions.writeVersionAt;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.dht.storage.KeyStamp;
import org.pragmatica.dht.storage.StorageEngine;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.testlogging.LogCapture;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.DHTAntiEntropy.dhtAntiEntropy;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DHTRebalancer.dhtRebalancer;
import static org.pragmatica.dht.NeverClosedStorage.neverClosed;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;

/// #1818 L1 (v1820 r4's probe): the drain set reaches the pusher and each receiver in separate leader pings, so a receiver may not
/// yet know a co-drainer the pusher excluded. A newcomer the pusher legitimately targets must still take the copy: a refusal that
/// never clears loses it. Real rings of 5–9 nodes, under-replicated keys (one responsible replica lacks each, as run 7's joiners left
/// them), two or three concurrent drainers, 120 random topologies. The pre-#1818 arm (no co-drain exclusion anywhere) is the positive
/// control; its nodes also keep taking writes while they leave ([NeverClosedStorage]), or a co-drainer would refuse the copy and the
/// push would go on to the next node (#3256). A push goes to every replica left (#4457), so only a drain of more nodes than there are
/// replicas can lose a key: the control and its exact-set counterpart drain one more. The receiver's use of the carried leaving set
/// is pinned apart, with one drainer more than the replication factor: with fewer, a first surviving target accepts even without it.
class DHTDepartureReceiverViewTest {
    private static final DHTConfig CONFIG = new DHTConfig(3, 2, 2, DHTConfig.DEFAULT_TIMEOUT);
    private static final byte[] V0 = "v0".getBytes(StandardCharsets.UTF_8);
    private static final int KEYS = 400;
    /// Fails only on a hang: an arm is read once every push has classified its keys, however long that takes.
    private static final TimeSpan RUN_CEILING = TimeSpan.timeSpan(60).seconds();
    private static final TimeSpan ATTEMPTS_WINDOW = TimeSpan.timeSpan(50).millis();
    /// The operator-visible line that names every key a push still owes when it closes (the observer's sample is bounded).
    private static final String OWED_LINE = "Departure push incomplete: ";

    /// #4027: the attempts window starts before enumeration (DHTRebalancer.pushOnDeparture takes t0 first), so an enumeration that
    /// outlasts it resolves NOT_ENUMERATED with nothing pushed. That is a CLASSIFIED outcome (at-risk, reported), and an arm
    /// counts losses only when every push enumerated. This pin keeps the classification honest: a drainer whose enumeration
    /// stalls past the window must report NOT_ENUMERATED and data at risk, never a clean run. The stall is an ordering, not a margin
    /// (#4088): the seam answers only once the deadline's timeout has already resolved the promise it handed out.
    @Test
    void slowEnumeration_isReportedAsNotEnumerated_neverAsClean() {
        var rnd = new Random(1820);
        int trials = 0;

        while (trials < 3) {
            var topology = topology(rnd);

            if (topology == null) {
                continue;
            }

            trials++;

            var slow = topology.drainers().iterator().next();
            var outcome = losses(topology.names(), topology.drainers(), topology.drainers(), topology.drainers(), slow, Set.of());

            assertThat(outcome.reports().get(slow)).as("report of the drainer whose enumeration completes only after the attempts deadline")
                                                   .isEqualTo(DeparturePushReport.NOT_ENUMERATED);
            assertThat(outcome.reports().get(slow).dataAtRisk()).isTrue();
        }
    }

    /// #4426: a push that listed its keys and whose window ends before all of them are confirmed. No survivor answers (pages to
    /// them are accepted and never arrive), so every key is still owed at the deadline, on any host and without a delay. Silencing only
    /// some is not enough: a key goes to several survivors, and with at most RF of them each one is a target.
    /// Such a key may die with the drainers; what the push owes the operator is its name.
    @Test
    void windowEndsBeforeAllKeysAreConfirmed_everyLostKeyIsReported() {
        var rnd = new Random(1820);
        int trials = 0;
        int lost = 0;

        while (trials < 3) {
            var topology = topology(rnd);

            if (topology == null) {
                continue;
            }

            trials++;

            var drainers = topology.drainers();
            var silent = topology.names().stream().map(NodeId::new).filter(id -> !drainers.contains(id)).collect(Collectors.toSet());
            var outcome = losses(topology.names(), drainers, drainers, drainers, null, silent);

            lost += outcome.lost().size();
            assertThat(outcome.enumerated()).as("every push listed its keys: %s", outcome).isTrue();
            assertThat(outcome.owedKeys()).as("the named keys are the keys the reports count: %s", outcome)
                                          .hasSize(outcome.reports().values().stream().mapToInt(DeparturePushReport::owed).sum());
            assertThat(outcome.broken()).as("keys lost against the push's promise: %s", outcome).isEmpty();
        }

        assertThat(lost).as("the forced case: keys no survivor holds").isPositive();
    }

    /// #1818 L1, the receiver's half. A survivor that ignores the pusher's carried leaving set counts the co-drainers it has not heard
    /// of as replicas ahead of it, finds itself outside the replica set and refuses the page. With the pusher itself dropped either way,
    /// that takes as many co-drainers as there are replicas, so one drainer more than the replication factor. Counted by keys lost, not
    /// by refusals: by its sender check, a receiver that has not heard of a drainer also refuses any page of that drainer that
    /// holds a copy the drainer is not a replica of.
    @Test
    void receiversKnowNothing_oneDrainerMoreThanReplicas_losesNoKey() {
        var rnd = new Random(1821);

        for (int t = 0; t < 4; t++) {
            var names = IntStream.range(0, 8).mapToObj(_ -> "node-" + Integer.toString(rnd.nextInt(1 << 20), 36)).toList();
            var drainers = names.stream()
                                .limit(CONFIG.effectiveReplicationFactor(names.size()) + 1)
                                .map(NodeId::new)
                                .collect(Collectors.toSet());
            var outcome = losses(names, drainers, drainers, Set.of());

            assertThat(outcome.enumerated()).as("every push listed its keys: %s", outcome).isTrue();
            assertThat(outcome.broken()).as("keys lost against the push's promise: %s", outcome).isEmpty();
        }
    }

    @Test
    void concurrentDrain_losesNoKey_whateverPartOfTheDrainSetTheReceiversHaveSeen() {
        var rnd = new Random(1820);
        var arms = new Arms();

        for (int t = 0; t < 120; t++) {
            trial(rnd, arms);
        }

        System.out.printf("L1 trials=%d receiversKnowExact=%d receiversKnowNothing=%d receiversKnowFirstOnly=%d "
                          + "staleAtPusherOnly=%d staleKnownByAll=%d pre1818(control)=%d unclassifiedArms=%d%n",
                          arms.trials, arms.exactKnown, arms.noneKnown, arms.firstOnlyKnown,
                          arms.staleAtPusher, arms.staleKnownByAll, arms.control, arms.notEnumerated);

        assertThat(arms.counted).as("zero-loss arms whose pushes all enumerated (an arm with a NOT_ENUMERATED push is not counted)").isPositive();

        assertThat(arms.control).as("positive control: the pre-#1818 push loses keys in this harness").isPositive();
        assertThat(arms.wideExactKnown).as("the control's drain with the exact set known: %s", arms.evidence).isZero();
        assertThat(arms.exactKnown).as("receivers know the exact drain set: %s", arms.evidence).isZero();
        assertThat(arms.noneKnown).as("receivers have not yet heard of any co-drainer: %s", arms.evidence).isZero();
        assertThat(arms.firstOnlyKnown).as("staggered: receivers know only the first drainer: %s", arms.evidence).isZero();
        assertThat(arms.staleAtPusher).as("a stale entry in the pusher's set only: %s", arms.evidence).isZero();
        assertThat(arms.staleKnownByAll).as("a stale entry everyone has seen: %s", arms.evidence).isZero();
    }

    private static final class Arms {
        int trials, exactKnown, wideExactKnown, noneKnown, firstOnlyKnown, staleAtPusher, staleKnownByAll, control, counted, notEnumerated;
        /// Every outcome that broke the promise, with the reports of all its drainers.
        final List<String> evidence = new ArrayList<>();

        /// The broken-promise count of a zero-loss arm, read only when every push classified its keys (enumerated); else 0 and noted.
        int zeroLossArm(String arm, Outcome outcome) {
            if (outcome.enumerated()) {
                counted++;

                if (!outcome.broken().isEmpty()) {
                    evidence.add(arm + " trial " + trials + ": " + outcome);
                }

                return outcome.broken().size();
            }

            notEnumerated++;

            return 0;
        }
    }

    /// `lost`: keys no survivor holds. `owedKeys`: every key a drainer named as owed at its close, once per drainer. `refused`: keys of a
    /// page a survivor nacked.
    private record Outcome(List<String> lost, List<String> owedKeys, Set<String> refused, Map<NodeId, DeparturePushReport> reports) {
        /// The keys lost against the promise. A push whose window ends owes the operator the name of each key it could not confirm, so a
        /// reported key is not lost silently (#4426). A key a survivor refused counts even when reported: that is a delivery the
        /// receiver's view broke (#1818 L1), not a window that ended. The comparison is with the keys the reports NAME, never with
        /// `dataAtRisk()` or the sole-copy count: a count does not say which key was lost.
        List<String> broken() {
            return lost.stream().filter(key -> !owedKeys.contains(key) || refused.contains(key)).toList();
        }

        @Override
        public String toString() {
            return "lost=" + lost.size() + " unreported=" + lost.stream().filter(key -> !owedKeys.contains(key)).toList()
                   + " refused=" + lost.stream().filter(refused::contains).toList() + " reports=" + reports;
        }

        boolean enumerated() {
            return reports.values().stream().allMatch(DeparturePushReport::enumerated);
        }
    }

    private record Topology(List<String> names, Set<NodeId> drainers) {}

    private static Topology topology(Random rnd) {
        int n = 5 + rnd.nextInt(5);
        var names = new ArrayList<String>();

        for (int i = 0; i < n; i++) {
            names.add("node-" + Integer.toString(rnd.nextInt(1 << 20), 36));
        }

        if (new HashSet<>(names).size() != n) {
            return null;
        }

        var shuffled = new ArrayList<>(names.stream().map(NodeId::new).toList());

        Collections.shuffle(shuffled, rnd);

        return new Topology(names, Set.copyOf(shuffled.subList(0, 2 + rnd.nextInt(Math.min(2, n - 3)))));
    }

    private static void trial(Random rnd, Arms arms) {
        int n = 5 + rnd.nextInt(5);
        var names = new ArrayList<String>();

        for (int i = 0; i < n; i++) {
            names.add("node-" + Integer.toString(rnd.nextInt(1 << 20), 36));
        }

        if (new HashSet<>(names).size() != n) {
            return;
        }

        var shuffled = new ArrayList<>(names.stream().map(NodeId::new).toList());

        Collections.shuffle(shuffled, rnd);

        int drainCount = 2 + rnd.nextInt(Math.min(2, n - 3));
        var drainers = Set.copyOf(shuffled.subList(0, drainCount));
        var first = Set.of(shuffled.get(0));
        var stale = new HashSet<>(drainers);

        stale.add(shuffled.get(drainCount));

        arms.trials++;
        arms.exactKnown += arms.zeroLossArm("exactKnown", losses(names, drainers, drainers, drainers));
        arms.noneKnown += arms.zeroLossArm("noneKnown", losses(names, drainers, drainers, Set.of()));
        arms.firstOnlyKnown += arms.zeroLossArm("firstOnlyKnown", losses(names, drainers, drainers, first));
        arms.staleAtPusher += arms.zeroLossArm("staleAtPusher", losses(names, drainers, Set.copyOf(stale), drainers));
        arms.staleKnownByAll += arms.zeroLossArm("staleKnownByAll", losses(names, drainers, Set.copyOf(stale), Set.copyOf(stale)));

        var wide = Set.copyOf(shuffled.subList(0, CONFIG.effectiveReplicationFactor(n) + 1));

        arms.wideExactKnown += arms.zeroLossArm("wideExactKnown", losses(names, wide, wide, wide));
        arms.control += losses(names, wide, Set.of(), Set.of(), new Cluster(names, _ -> neverClosed(memoryStorageEngine()), Set.of())).broken()
                                                                                                                             .size();
    }

    /// Concurrent drain: every drainer pushes from its own pre-drain storage with `coDeparting` as the drain
    /// set it saw, while every receiver knows only `receiversKnow`. Pushes landing on a drainer die with it.
    /// Returns the keys no surviving node holds.
    private static Outcome losses(List<String> names, Set<NodeId> drainers, Set<NodeId> coDeparting, Set<NodeId> receiversKnow) {
        return losses(names, drainers, coDeparting, receiversKnow, null, Set.of());
    }

    /// `slowEnumerator`'s storage answers `stamps()` only after the caller's attempts deadline has fired (the test-side seam of #4027,
    /// ordered by the promise's own resolution since #4088, never by a wall-clock delay racing the deadline timer). Nothing sent to
    /// `silentSurvivors` arrives (#4426).
    private static Outcome losses(List<String> names,
                                  Set<NodeId> drainers,
                                  Set<NodeId> coDeparting,
                                  Set<NodeId> receiversKnow,
                                  NodeId slowEnumerator,
                                  Set<NodeId> silentSurvivors) {
        var cluster = new Cluster(names, id -> Cluster.storage(id, slowEnumerator), silentSurvivors);

        return losses(names, drainers, coDeparting, receiversKnow, cluster);
    }

    private static Outcome losses(List<String> names,
                                  Set<NodeId> drainers,
                                  Set<NodeId> coDeparting,
                                  Set<NodeId> receiversKnow,
                                  Cluster cluster) {
        try (var owedLines = LogCapture.capture(DeparturePushRun.class, Level.WARN, false)) {
            return drain(cluster, names, drainers, coDeparting, receiversKnow, owedLines);
        }
    }

    private static Outcome drain(Cluster cluster,
                                 List<String> names,
                                 Set<NodeId> drainers,
                                 Set<NodeId> coDeparting,
                                 Set<NodeId> receiversKnow,
                                 LogCapture owedLines) {
        var rf = CONFIG.effectiveReplicationFactor(names.size());
        var keys = new ArrayList<byte[]>();

        cluster.queueing = true;
        for (int i = 0; i < KEYS; i++) {
            var key = ("k-" + i).getBytes(StandardCharsets.UTF_8);
            var responsible = new ArrayList<>(cluster.anyRing().nodesFor(key, rf));

            keys.add(key);
            responsible.remove(i % responsible.size());
            responsible.forEach(holder -> cluster.members.get(holder).node().putLocalVersioned(key, V0, writeVersionAt(1L), 0L, 1L, 1L).await());
        }

        cluster.departing.addAll(receiversKnow);

        var pushes = drainers.stream()
                             .map(d -> Map.entry(d,
                                                 DeparturePushes.push(cluster.members.get(d).rebalancer(),
                                                                      ATTEMPTS_WINDOW,
                                                                      coDeparting,
                                                                      DeparturePushObserver.noop())))
                             .toList();

        cluster.queueing = false;
        cluster.flush(drainers);

        var reports = new LinkedHashMap<NodeId, DeparturePushReport>();

        pushes.forEach(e -> reports.put(e.getKey(), e.getValue().await(RUN_CEILING).fold(cause -> {throw new AssertionError("push did not resolve: " + cause.message());}, report -> report)));

        return new Outcome(keys.stream().filter(key -> !cluster.survivorHolds(key, drainers)).map(HexFormat.of()::formatHex).toList(),
                           owedLines.messages().stream().filter(line -> line.startsWith(OWED_LINE)).flatMap(DHTDepartureReceiverViewTest::keysOf).toList(),
                           cluster.refusedBySurvivors(drainers),
                           reports);
    }

    private static Stream<String> keysOf(String owedLine) {
        return Stream.of(owedLine.substring(owedLine.lastIndexOf(": ") + 2).split(","));
    }

    private record Member(NodeId id, DHTNode node, DHTRebalancer rebalancer, DHTAntiEntropy antiEntropy) {}

    private static final class Cluster {
        final Map<NodeId, Member> members = new LinkedHashMap<>();
        final List<Map.Entry<NodeId, ProtocolMessage>> queue = new CopyOnWriteArrayList<>();
        /// The drain set every receiver has seen so far.
        final Set<NodeId> departing = new HashSet<>();
        volatile boolean queueing = false;

        private final Function<NodeId, StorageEngine> storage;
        private final Set<NodeId> silentSurvivors;
        /// The keys of each departure page that arrived, by its request id, and the nacks that answered them.
        private final Map<String, List<String>> pageKeys = new ConcurrentHashMap<>();
        private final List<DHTMessage.MigrationDataAck> nacks = new CopyOnWriteArrayList<>();

        Cluster(List<String> names, Function<NodeId, StorageEngine> storage, Set<NodeId> silentSurvivors) {
            this.storage = storage;
            this.silentSurvivors = silentSurvivors;

            var ids = names.stream().map(NodeId::new).toList();

            ids.forEach(id -> members.put(id, member(id, ids)));
        }

        private Member member(NodeId id, List<NodeId> ids) {
            var ring = ConsistentHashRing.<NodeId>consistentHashRing();

            ids.forEach(ring::addNode);

            var node = dhtNode(id, storage.apply(id), ring, CONFIG);
            DHTNetwork network = AcceptingNetwork.accepting(this::deliver);

            return new Member(id, node, dhtRebalancer(node, network, CONFIG), dhtAntiEntropy(node, network, CONFIG, departing::contains));
        }

        private static StorageEngine storage(NodeId id, NodeId slowEnumerator) {
            StorageEngine real = memoryStorageEngine();

            if (!id.equals(slowEnumerator)) {
                return real;
            }

            return (StorageEngine) Proxy.newProxyInstance(StorageEngine.class.getClassLoader(),
                                                          new Class<?>[]{StorageEngine.class},
                                                          (proxy, method, args) -> {
                                                              if (!method.getName().equals("stamps") || method.getParameterCount() != 0) {
                                                                  try {
                                                                      return method.invoke(real, args);
                                                                  } catch (InvocationTargetException e) {
                                                                      throw e.getCause();
                                                                  }
                                                              }

                                                              // Happens-before, not a delay: the real answer is offered only after the caller's timeout
                                                              // resolved this promise, so it is always late and a no-op, however loaded the host.
                                                              var stalled = Promise.<List<KeyStamp>>promise();

                                                              stalled.onResult(_ -> real.stamps().onSuccess(stalled::succeed));

                                                              return stalled;
                                                          });
        }

        ConsistentHashRing<NodeId> anyRing() {
            return members.values().iterator().next().node().ring();
        }

        boolean survivorHolds(byte[] key, Set<NodeId> drainers) {
            return members.values()
                          .stream()
                          .filter(m -> !drainers.contains(m.id()))
                          .anyMatch(m -> m.node().getLocal(key).await().or(Option.<byte[]>none()).isPresent());
        }

        Set<String> refusedBySurvivors(Set<NodeId> drainers) {
            var refused = new HashSet<String>();

            nacks.stream()
                 .filter(nack -> !drainers.contains(nack.sender()))
                 .forEach(nack -> refused.addAll(pageKeys.getOrDefault(nack.requestId(), List.of())));

            return refused;
        }

        private void notePage(DHTMessage.MigrationDataResponse page) {
            pageKeys.put(page.requestId(), page.entries().stream().map(entry -> HexFormat.of().formatHex(entry.key())).toList());
        }

        private void noteAck(DHTMessage.MigrationDataAck ack) {
            if (!ack.applied()) {
                nacks.add(ack);
            }
        }

        void flush(Set<NodeId> dead) {
            var pending = new ArrayList<>(queue);

            queue.clear();
            pending.stream()
                   .filter(e -> !dead.contains(e.getKey()))
                   .forEach(e -> deliver(e.getKey(), e.getValue()));
        }

        private void deliver(NodeId target, ProtocolMessage message) {
            if (silentSurvivors.contains(target)) {
                return;
            }

            if (queueing) {
                queue.add(Map.entry(target, message));

                return;
            }

            Option.option(members.get(target)).onPresent(m -> route(m, message));
        }

        private void route(Member m, ProtocolMessage message) {
            switch (message) {
                case DHTMessage.DigestRequest r -> m.node().handleDigestRequest(r, resp -> deliver(r.sender(), resp));
                case DHTMessage.StampDigestRequest r -> m.node().handleStampDigestRequest(r, resp -> deliver(r.sender(), resp));
                case DHTMessage.DigestResponse r -> m.antiEntropy().onDigestResponse(r);
                case DHTMessage.MigrationDataRequest r -> m.node().handleMigrationDataRequest(r, resp -> deliver(r.sender(), resp));
                case DHTMessage.MigrationPageRequest r -> m.node().handleMigrationPageRequest(r, resp -> deliver(r.sender(), resp));
                case DHTMessage.MigrationDataResponse r -> {
                    notePage(r);
                    m.antiEntropy().onMigrationDataResponse(r);
                }
                case DHTMessage.MigrationPageResponse r -> m.antiEntropy().onMigrationPageResponse(r);
                case DHTMessage.MigrationDataAck a -> {
                    noteAck(a);
                    m.rebalancer().onMigrationDataAck(a);
                }
                default -> {}
            }
        }
    }
}
