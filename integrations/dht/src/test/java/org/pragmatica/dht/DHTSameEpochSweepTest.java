package org.pragmatica.dht;

import static org.pragmatica.dht.TestVersions.readingOf;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.dht.storage.OwnerEpochGate;
import org.pragmatica.dht.version.WriteVersion;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Time;
import org.pragmatica.testing.ControlledTime;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DistributedDHTClient.distributedDHTClient;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// The sweep v1882 wrote (adapted from its V1882SameEpochSweepTest: package, name and the step parameter): the SAME-EPOCH two-writer shape of F15 on the owner-epoch (#1818) path, with
/// no hand-chosen schedule. Replicas A (deposed writer), R (writer; its high-water advances mid-run) and N (already
/// advanced); RF3 / W2; both writers stamp the OLD epoch. R writes X, then A writes W (a put, or a remove). The four
/// remote requests are held, then delivered in EVERY order, with R's advance inserted at EVERY position (24 x 5 = 120
/// schedules). Invariant: an acknowledged X is held — X or anything newer — by at least W = 2 replicas.
///
/// The equal-clock schedules run the same sweep with X and W stamped by the SAME clock reading, so only the writer id
/// orders them, and run it with each of the two writer ids greater. There the order is (reading, writer id), computed by
/// this test from the version's parts, never by asking the version. Invariant: every acknowledged write, X or W, is held
/// — itself or anything newer — by at least 2 replicas; and once every replica has been offered every other replica's
/// copy (anti-entropy), all three hold the same entry. Only the 10 ms sweeps test that last part: some of their schedules
/// reach the exchange with two different entries. In the 70 ms sweeps no schedule does, so those only check that
/// acknowledged writes are held.
class DHTSameEpochSweepTest {
    private static final DHTConfig CONFIG = new DHTConfig(3, 2, 2, timeSpan(500).millis());
    /// The pause after issuing and after each delivery. Against the fixture's evidence bound (operationTimeout / 10 = 50 ms):
    /// ABOVE it, every schedule opens with a silence longer than the bound (the named no-evidence residual); BELOW it, every
    /// delivery lands inside the evidence window. Both are run.
    private static final long FAST_STEP_MS = 10L;
    private static final long SLOW_STEP_MS = 70L;
    private static final long[] OLD_EPOCH = {0L, 1L, 1L};
    private static final long[] NEW_EPOCH = {0L, 2L, 2L};
    private static final NodeId A = new NodeId("a-deposed");
    private static final NodeId R = new NodeId("r-advancing");
    private static final NodeId N = new NodeId("n-new");
    /// The deposed writer of the equal-clock schedules whose id is greater than R's; [#A] is the one that is smaller.
    private static final NodeId Z = new NodeId("z-deposed");
    private static final long STAMP_GAP_MS = 3L;
    private static final byte[] KEY = "sweep-1818".getBytes(StandardCharsets.UTF_8);

    /// The pauses, the evidence bound and the operation timeout run on this clock: a pause moves time and returns once
    /// every task it started is quiet, so 480 schedules cost no waiting.
    @RegisterExtension
    final ControlledTime time = ControlledTime.controlledTime();

    @Test
    void put_everySchedule_deliveriesInsideTheEvidenceWait() {
        sweep(false, FAST_STEP_MS);
    }

    @Test
    void put_everySchedule_silenceLongerThanTheEvidenceWait() {
        sweep(false, SLOW_STEP_MS);
    }

    @Test
    void remove_everySchedule_deliveriesInsideTheEvidenceWait() {
        sweep(true, FAST_STEP_MS);
    }

    @Test
    void remove_everySchedule_silenceLongerThanTheEvidenceWait() {
        sweep(true, SLOW_STEP_MS);
    }

    @Test
    void equalClockPut_everySchedule_deliveriesInsideTheEvidenceWait() {
        equalClockSweep(false, FAST_STEP_MS);
    }

    @Test
    void equalClockPut_everySchedule_silenceLongerThanTheEvidenceWait() {
        equalClockSweep(false, SLOW_STEP_MS);
    }

    @Test
    void equalClockRemove_everySchedule_deliveriesInsideTheEvidenceWait() {
        equalClockSweep(true, FAST_STEP_MS);
    }

    @Test
    void equalClockRemove_everySchedule_silenceLongerThanTheEvidenceWait() {
        equalClockSweep(true, SLOW_STEP_MS);
    }

    private void sweep(boolean removeMode, long stepMs) {
        var violations = new ArrayList<String>();
        var xAcked = 0;
        var runs = 0;
        long maxX = 0, maxW = 0;
        var timeouts = new ArrayList<String>();

        for (var order : permutations(List.of(0, 1, 2, 3))) {
            for (int advanceAt = 0; advanceAt <= 4; advanceAt++) {
                var outcome = runOnce(removeMode, stepMs, order, advanceAt);

                runs++;
                maxX = Math.max(maxX, outcome.xMs());
                maxW = Math.max(maxW, outcome.wMs());
                if (outcome.anyTimeout() || outcome.xMs() >= CONFIG.operationTimeout().millis() || outcome.wMs() >= CONFIG.operationTimeout().millis()) {
                    timeouts.add("order=" + order + " advanceAt=" + advanceAt + " xMs=" + outcome.xMs() + " wMs=" + outcome.wMs());
                }
                if (outcome.xAcked()) {
                    xAcked++;
                }
                if (outcome.violation() != null) {
                    violations.add(outcome.violation());
                }
            }
        }

        System.out.println("SWEEP mode=" + (removeMode ? "remove" : "put") + " stepMs=" + stepMs + " runs=" + runs + " xAcked=" + xAcked
                           + " violations=" + violations.size()
                           + " maxXms=" + maxX + " maxWms=" + maxW + " timeouts=" + timeouts.size());
        timeouts.stream().limit(3).forEach(t -> System.out.println("SWEEP   timeout " + t));
        violations.stream().limit(5).forEach(v -> System.out.println("SWEEP   " + v));
        assertThat(xAcked).as("arming: some schedules acknowledge X").isGreaterThan(0);
        assertThat(violations).as("schedules where an acknowledged X is on fewer than W = 2 replicas").isEmpty();
    }

    private record Outcome(boolean xAcked, String violation, long xMs, long wMs, boolean anyTimeout) {}

    /// The writer of W, and how far the held clock moves between the stamping of X and of W.
    private record Writers(NodeId deposed, long gapMs) {}

    /// One finished schedule: the cluster it left, the four requests by role (0 = X->A, 1 = X->N, 2 = W->R, 3 = W->N), and
    /// both outcomes with the time each took (-1 when it did not resolve).
    private record Race(Cluster cluster, List<ProtocolMessage> requests, Result<?> x, Result<?> w, long xMs, long wMs) {}

    private Outcome runOnce(boolean removeMode, long stepMs, List<Integer> order, int advanceAt) {
        var race = race(removeMode, stepMs, order, advanceAt, new Writers(A, STAMP_GAP_MS));
        var cluster = race.cluster();
        boolean anyTimeout = race.x().fold(c -> c.message().contains("imeout"), _ -> false)
                             || race.w().fold(c -> c.message().contains("imeout"), _ -> false)
                             || race.xMs() < 0 || race.wMs() < 0;

        if (race.x().isFailure()) {
            return new Outcome(false, null, race.xMs(), race.wMs(), anyTimeout);
        }

        // X's version is its write stamp, read from the held request: X may be superseded (legitimately) everywhere
        var xVersion = readingOf(((DHTMessage.PutRequest) race.requests().get(0)).version());

        var atOrAbove = cluster.ids.stream().filter(id -> cluster.entryOf(id).map(e -> readingOf(e.version()) >= xVersion).orElse(false)).count();

        return new Outcome(true, atOrAbove >= 2
                                 ? null
                                 : "order=" + order + " advanceAt=" + advanceAt + " xVersion=" + xVersion + " atOrAboveX=" + atOrAbove + " "
                                   + cluster.dump(), race.xMs(), race.wMs(), anyTimeout);
    }

    private Race race(boolean removeMode, long stepMs, List<Integer> order, int advanceAt, Writers writers) {
        var deposed = writers.deposed();
        var cluster = new Cluster(deposed);

        cluster.holding = true;
        var started = Time.nanos();
        var xDone = new java.util.concurrent.atomic.AtomicLong(-1);
        var wDone = new java.util.concurrent.atomic.AtomicLong(-1);
        var x = cluster.clients.get(R).put(KEY, "X".getBytes(StandardCharsets.UTF_8));
        x.onResult(_ -> xDone.set((Time.nanos() - started) / 1_000_000L));
        if (writers.gapMs() > 0) {
            time.advance(timeSpan(writers.gapMs()).millis());
        }
        Promise<?> w = removeMode
                       ? cluster.clients.get(deposed).remove(KEY)
                       : cluster.clients.get(deposed).put(KEY, "W".getBytes(StandardCharsets.UTF_8));
        w.onResult(_ -> wDone.set((Time.nanos() - started) / 1_000_000L));
        cluster.holding = false;
        time.advance(timeSpan(stepMs).millis());

        // held requests by role: 0 = X->A, 1 = X->N, 2 = W->R, 3 = W->N
        var byRole = new ArrayList<ProtocolMessage>();
        var byTarget = new ArrayList<NodeId>();

        for (var role : List.of(new Object[]{R, deposed}, new Object[]{R, N}, new Object[]{deposed, R}, new Object[]{deposed, N})) {
            var sender = (NodeId) role[0];
            var target = (NodeId) role[1];
            var found = cluster.held.stream()
                                    .filter(e -> e.getKey().equals(target) && senderOf(e.getValue()).equals(sender))
                                    .findFirst()
                                    .orElseThrow(() -> new AssertionError("arming: no held request " + sender.id() + "->" + target.id()
                                                                          + " in " + cluster.held));

            byRole.add(found.getValue());
            byTarget.add(target);
        }

        cluster.held.clear();
        for (int step = 0; step <= order.size(); step++) {
            if (step == advanceAt) {
                cluster.gates.get(R).advance(KEY, NEW_EPOCH[0], NEW_EPOCH[1], NEW_EPOCH[2]);
            }
            if (step < order.size()) {
                var role = order.get(step);

                cluster.route(byTarget.get(role), byRole.get(role));
                time.advance(timeSpan(stepMs).millis());
            }
        }

        var xOutcome = x.await(timeSpan(2).seconds());
        var wOutcome = w.await(timeSpan(2).seconds());
        time.advance(timeSpan(stepMs).millis());

        return new Race(cluster, byRole, xOutcome, wOutcome, xDone.get(), wDone.get());
    }

    /// The order of two writes: the clock reading, then the writer id.
    private record Stamp(long reading, String writer) implements Comparable<Stamp> {
        static Stamp stamp(WriteVersion version) {
            return new Stamp(readingOf(version), version.writer().id());
        }

        @Override
        public int compareTo(Stamp other) {
            var byReading = Long.compare(reading, other.reading);

            return byReading != 0 ? byReading : writer.compareTo(other.writer);
        }
    }

    private void equalClockSweep(boolean removeMode, long stepMs) {
        var violations = new ArrayList<String>();

        for (var deposed : List.of(A, Z)) {
            var xAcked = 0;
            var wAcked = 0;
            var differing = 0;

            for (var order : permutations(List.of(0, 1, 2, 3))) {
                for (int advanceAt = 0; advanceAt <= 4; advanceAt++) {
                    var race = race(removeMode, stepMs, order, advanceAt, new Writers(deposed, 0L));
                    var x = Stamp.stamp(versionOf(race.requests().get(0)));
                    var w = Stamp.stamp(versionOf(race.requests().get(2)));
                    var schedule = "deposed=" + deposed.id() + " order=" + order + " advanceAt=" + advanceAt;

                    assertThat(w.reading()).as("arming: equal clock readings, %s", schedule).isEqualTo(x.reading());
                    if (race.x().isSuccess()) {
                        xAcked++;
                        checkHeld(race.cluster(), "X", x, schedule, violations);
                    }
                    if (race.w().isSuccess()) {
                        wAcked++;
                        checkHeld(race.cluster(), "W", w, schedule, violations);
                    }
                    if (holdsDifferentEntries(race.cluster())) {
                        differing++;
                    }
                    checkConverged(race.cluster(), schedule, violations);
                }
            }

            System.out.println("SWEEP equalClock mode=" + (removeMode ? "remove" : "put") + " stepMs=" + stepMs + " deposed="
                               + deposed.id() + " xAcked=" + xAcked + " wAcked=" + wAcked + " violations=" + violations.size());
            assertThat(xAcked).as("arming: some schedules acknowledge X, deposed=%s", deposed.id()).isGreaterThan(0);
            assertThat(wAcked).as("arming: some schedules acknowledge W, deposed=%s", deposed.id()).isGreaterThan(0);
            if (stepMs == FAST_STEP_MS) {
                assertThat(differing).as("arming: some schedules reach the exchange with two different entries, deposed=%s",
                                         deposed.id())
                                     .isGreaterThan(0);
            }
        }

        violations.stream().limit(5).forEach(v -> System.out.println("SWEEP   " + v));
        assertThat(violations).as("schedules where an acknowledged write is lost or undone, or the replicas do not converge").isEmpty();
    }

    private static void checkHeld(Cluster cluster, String name, Stamp acked, String schedule, List<String> violations) {
        var atOrAbove = cluster.ids.stream()
                                   .filter(id -> cluster.entryOf(id).map(e -> Stamp.stamp(e.version()).compareTo(acked) >= 0).orElse(false))
                                   .count();

        if (atOrAbove < 2) {
            violations.add(schedule + " acknowledged " + name + "@" + acked + " atOrAbove=" + atOrAbove + " " + cluster.dump());
        }
    }

    /// Two replicas hold entries that are not the same; a replica holding nothing does not count.
    private static boolean holdsDifferentEntries(Cluster cluster) {
        return cluster.ids.stream()
                          .flatMap(id -> cluster.entryOf(id).stream())
                          .map(Cluster::render)
                          .distinct()
                          .count() > 1;
    }

    /// Offers every replica every replica's copy through the replica-copy apply that migration and repair use.
    private static void checkConverged(Cluster cluster, String schedule, List<String> violations) {
        var copies = cluster.ids.stream().flatMap(id -> cluster.entryOf(id).stream()).toList();

        cluster.ids.forEach(id -> assertThat(cluster.nodes.get(id).applyMigrationData(copies).await(timeSpan(2).seconds()).or(false))
            .as("arming: %s applied the copies, %s", id.id(), schedule)
            .isTrue());
        if (cluster.ids.stream().map(id -> cluster.entryOf(id).map(Cluster::render).orElse("absent")).distinct().count() > 1) {
            violations.add(schedule + " replicas differ after the exchange " + cluster.dump());
        }
    }

    private static WriteVersion versionOf(ProtocolMessage message) {
        return switch (message) {
            case DHTMessage.PutRequest request -> request.version();
            case DHTMessage.RemoveRequest request -> request.version();
            default -> throw new AssertionError("arming: not a write request " + message);
        };
    }

    private static NodeId senderOf(ProtocolMessage message) {
        return switch (message) {
            case DHTMessage.PutRequest request -> request.sender();
            case DHTMessage.RemoveRequest request -> request.sender();
            default -> new NodeId("?");
        };
    }

    private static List<List<Integer>> permutations(List<Integer> items) {
        if (items.size() <= 1) {
            return List.of(items);
        }

        var result = new ArrayList<List<Integer>>();

        for (var head : items) {
            var rest = new ArrayList<>(items);

            rest.remove(head);
            for (var tail : permutations(rest)) {
                var p = new ArrayList<Integer>();

                p.add(head);
                p.addAll(tail);
                result.add(p);
            }
        }

        return result;
    }

    private static final class Gate implements OwnerEpochGate {
        private final AtomicReference<long[]> highWater;

        Gate(long[] seeded) {
            highWater = new AtomicReference<>(seeded);
        }

        @Override
        public boolean isStale(byte[] key, long incarnation, long term, long counter) {
            return Arrays.compare(highWater.get(), new long[]{incarnation, term, counter}) > 0;
        }

        @Override
        public void advance(byte[] key, long incarnation, long term, long counter) {
            highWater.accumulateAndGet(new long[]{incarnation, term, counter},
                                       (current, presented) -> Arrays.compare(presented, current) > 0 ? presented : current);
        }
    }

    private record Epoch(long[] epoch) implements OwnerEpochSource {
        @Override
        public OwnerEpoch currentEpoch() {
            return OwnerEpoch.ownerEpoch(epoch[0], epoch[1], epoch[2]);
        }
    }

    private static final class Cluster {
        final Map<NodeId, DHTNode> nodes = new LinkedHashMap<>();
        final Map<NodeId, Gate> gates = new LinkedHashMap<>();
        final Map<NodeId, DistributedDHTClient> clients = new LinkedHashMap<>();
        final List<Map.Entry<NodeId, ProtocolMessage>> held = new java.util.concurrent.CopyOnWriteArrayList<>();
        volatile boolean holding;
        final List<NodeId> ids;

        Cluster(NodeId deposed) {
            ids = List.of(deposed, R, N);
            ids.forEach(id -> {
                var ring = ConsistentHashRing.<NodeId>consistentHashRing();

                ids.forEach(ring::addNode);
                var gate = new Gate(id.equals(N) ? NEW_EPOCH : OLD_EPOCH);
                // Write stamps come from the held clock: X and W are stamped by different nodes, and only the pause
                // between them orders the two stamps.
                var node = dhtNode(id, memoryStorageEngine(gate), ring, CONFIG, HlcClock.hlcClock(id, Time::millis, 500L));
                DHTNetwork network = AcceptingNetwork.accepting(this::deliver);

                gates.put(id, gate);
                nodes.put(id, node);
                clients.put(id, distributedDHTClient(node, network, CONFIG, new Epoch(OLD_EPOCH)));
            });
        }

        java.util.Optional<DHTMessage.KeyValue> entryOf(NodeId id) {
            return nodes.get(id).storage().entries().await().or(List.of()).stream()
                        .filter(entry -> Arrays.equals(entry.key(), KEY))
                        .findFirst();
        }

        static String render(DHTMessage.KeyValue entry) {
            return (entry.tombstone() ? "TOMBSTONE" : new String(entry.value(), StandardCharsets.UTF_8)) + "@" + entry.version();
        }

        String dump() {
            return ids.stream()
                      .map(id -> id.id() + "=" + entryOf(id).map(Cluster::render).orElse("absent"))
                      .toList()
                      .toString();
        }

        private void deliver(NodeId target, ProtocolMessage message) {
            if (holding && (message instanceof DHTMessage.PutRequest || message instanceof DHTMessage.RemoveRequest)) {
                held.add(Map.entry(target, message));

                return;
            }

            route(target, message);
        }

        void route(NodeId target, ProtocolMessage message) {
            var node = nodes.get(target);

            switch (message) {
                case DHTMessage.PutRequest request -> node.handlePutRequest(request, response -> deliver(request.sender(), response));
                case DHTMessage.PutResponse response -> clients.get(target).onPutResponse(response);
                case DHTMessage.RemoveRequest request -> node.handleRemoveRequest(request, response -> deliver(request.sender(), response));
                case DHTMessage.RemoveResponse response -> clients.get(target).onRemoveResponse(response);
                default -> {}
            }
        }
    }
}
