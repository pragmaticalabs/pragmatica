package org.pragmatica.dht;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.dht.storage.OwnerEpochGate;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.DHTAntiEntropy.dhtAntiEntropy;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DHTRebalancer.dhtRebalancer;
import static org.pragmatica.dht.DHTTopologyListener.dhtTopologyListener;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;

/// Issue #3345, shape 1: can ONE drain at N=3, RF=2 lose the last copy of a key when its two possible targets are each
/// absent in turn during the push? The drainer's view of a peer is changed through the product's own edges
/// ([DHTTopologyListener#onNodeDeparting] / [DHTTopologyListener#onNodeRecovered]); an absent peer's traffic is dropped, so its
/// page is never acknowledged. Controls: the same drain with no absence delivers; with one absence episode the other target
/// receives the key.
@Timeout(60)
class DHTDepartureSequentialAbsenceTest {
    private static final DHTConfig CONFIG = new DHTConfig(3, 2, 2, DHTConfig.DEFAULT_TIMEOUT);
    private static final byte[] V0 = "v0".getBytes(StandardCharsets.UTF_8);
    private static final NodeId DRAINER = new NodeId("n-d");
    private static final NodeId N_A = new NodeId("n-a");
    private static final NodeId N_B = new NodeId("n-b");
    /// Short windows so a repeat is quick: a page resent every 300 ms, the nack pause capped at 1 s.
    private static final DeparturePushTuning TUNING = new DeparturePushTuning(TimeSpan.timeSpan(300).millis(),
                                                                              TimeSpan.timeSpan(1).seconds(),
                                                                              DeparturePushTuning.DEFAULT.reportAfter(),
                                                                              TimeSpan.timeSpan(200).millis());

    /// The target that is absent first and returns; the other is then absent and pruned.
    private static final NodeId RETURNED = N_A;

    /// #3345: the plan registers a page for each live node, the newcomer (the live node that gains the key at the departure) first.
    /// No exit starts while a planned page's chain is live, so the other node's page is sent too, although the newcomer's ack
    /// already makes the key Safe; a run that counted only started chains could close between the two and leave it unsent.
    @Test
    void control_noAbsence_theKeyIsDeliveredToALiveNode() {
        var h = new Harness(true);
        var newcomer = h.newcomer();
        var report = h.push().await().or(DeparturePushReport.NOT_ENUMERATED);

        h.halt();
        assertThat(report.soleCopyAtRisk()).as("no absence: nothing at risk").isZero();
        assertThat(h.heldByALiveNode()).as("no absence: the key is on a live node").isTrue();
        assertThat(h.pageTargets.getFirst()).as("instrument: the first page goes to the newcomer").isEqualTo(newcomer);
        assertThat(Set.copyOf(h.pageTargets)).as("no exit while a planned page is live: both targets are paged")
                                             .containsExactlyInAnyOrder(newcomer, other(newcomer));
        assertThat(h.holds(newcomer)).as("no absence: the newcomer's page was applied").isTrue();
    }

    /// #3345 P1 (from the v3394d review): "the run exits only after every registered page is delivered or failed". The newcomer's
    /// ack is recorded inside its send; right after it one re-plan trigger fires (onViewChange with the view unchanged, standing
    /// for any trigger: a ring change elsewhere, a lost holder). The key is now safe at one deliverer, but the other node still
    /// gains it and holds no copy, so it is still owed there: its planned page is kept and sent, never cancelled.
    @Test
    void replanAfterNewcomerAck_otherRegisteredPageStillSent() {
        var h = new Harness(true);
        var newcomer = h.newcomer();
        var fired = new AtomicBoolean();

        h.afterPage.set(target -> replanOnceAfter(h, newcomer, target, fired));
        h.push().await();
        h.halt();
        assertThat(fired.get()).as("control: the re-plan fired after the newcomer's ack").isTrue();
        assertThat(h.holds(newcomer)).as("control: the newcomer's page was applied").isTrue();
        assertThat(h.pageTargets.getFirst()).as("control: the first page goes to the newcomer").isEqualTo(newcomer);
        assertThat(Set.copyOf(h.pageTargets)).as("every registered page is sent: both targets are paged")
                                             .containsExactlyInAnyOrder(newcomer, other(newcomer));
    }

    private static void replanOnceAfter(Harness h, NodeId newcomer, NodeId target, AtomicBoolean fired) {
        if (target.equals(newcomer) && fired.compareAndSet(false, true)) {
            h.members.get(DRAINER).rebalancer().onViewChange();
        }
    }

    @Test
    void control_oneAbsenceEpisode_theOtherTargetReceivesTheKey() {
        var h = new Harness(true);
        // #3345: the plan pages the newcomer first (see control_noAbsence), so the absent first target is the newcomer.
        var first = h.newcomer();
        var other = other(first);

        h.absent.add(first);
        var push = h.push();
        h.await(() -> h.pageTargets.contains(first), "page to the first target");
        h.listener.onNodeDeparting(first);
        h.await(() -> h.pageTargets.contains(other), "the retargeted page to the other target");
        var report = push.await().or(DeparturePushReport.NOT_ENUMERATED);

        h.halt();
        assertThat(h.pageTargets).as("instrument: the page was retargeted to the other node").contains(other);
        assertThat(report.soleCopyAtRisk()).as("one absence: nothing at risk").isZero();
        assertThat(h.holds(other)).as("one absence: the other target holds the key").isTrue();
    }

    /// The product's working arm, pinned: the drainer is primary of the key in the two-node ring {drainer, returned target}, so
    /// when the second target is pruned the drainer's survivor-side rebalance ([DHTRebalancer#onNodeRemoved]) pushes the key to the
    /// returned target. The survival comes from that rebalance, not from the departure push (the push's page was abandoned).
    @RepeatedTest(5)
    void twoAbsenceEpisodesInTurn_primaryInPair_theKeyStillSurvivesTheHalt() {
        assertSurvives(sequentialAbsence(false, true), "drainer primary in the pair ring, in its own ring");
    }

    // ---- #3345 shape 1: the push re-plans when a target is lost and pages the key again, so a later target receives it.

    /// Drainer secondary in the pair ring: the survivor-side rebalance does not run on it; the departure push re-pages the key to
    /// the returned target once the second target is lost, so a live node holds it after the halt.
    @Test
    void twoAbsenceEpisodesInTurn_secondaryInPair_theKeyStillSurvivesTheHalt() {
        assertSurvives(sequentialAbsence(false, false), "drainer secondary in the pair ring, in its own ring");
    }

    @Test
    void twoAbsenceEpisodesInTurn_primaryInPairPrunedFromOwnRing_theKeyStillSurvivesTheHalt() {
        assertSurvives(sequentialAbsence(true, true), "drainer primary in the pair ring, pruned from its own ring");
    }

    @Test
    void twoAbsenceEpisodesInTurn_secondaryInPairPrunedFromOwnRing_theKeyStillSurvivesTheHalt() {
        assertSurvives(sequentialAbsence(true, false), "drainer secondary in the pair ring, pruned from its own ring");
    }

    private static void assertSurvives(Run run, String arm) {
        assertThat(run.heldByALiveNode)
            .as("#3345 shape 1 [%s]: key on no live node after the halt; report=%s targets=%s", arm, run.report, run.targets)
            .isTrue();
    }

    private record Run(DeparturePushReport report, boolean heldByALiveNode, List<NodeId> targets) {}

    /// Both targets are paged at once (RF=2 at N=3, the key's two new owners). The first is absent and pruned across a resend; it
    /// returns and is re-added; the second is then absent and pruned across a resend; the push runs out; the drainer halts.
    private static Run sequentialAbsence(boolean drainerPrunedFromOwnRing, boolean primaryInPair) {
        var first = RETURNED;
        var other = other(first);
        var h = new Harness(primaryInPair);

        if (drainerPrunedFromOwnRing) {
            h.listener.onNodeDeparting(DRAINER);
        }
        h.absent.add(first);
        h.absent.add(other);
        var push = h.push();
        h.await(() -> h.pageTargets.contains(first) && h.pageTargets.contains(other), "pages to both targets");
        h.listener.onNodeDeparting(first);
        h.awaitResendTick(other);
        h.absent.remove(first);
        h.listener.onNodeRecovered(first);
        h.listener.onNodeDeparting(other);
        var report = push.await().or(DeparturePushReport.NOT_ENUMERATED);

        h.halt();
        h.absent.remove(other);
        h.listener.onNodeRecovered(other);

        return new Run(report, h.heldByALiveNode(), List.copyOf(h.pageTargets));
    }

    private static NodeId other(NodeId target) {
        return target.equals(N_A) ? N_B : N_A;
    }

    private static final class Harness {
        final Map<NodeId, Member> members = new LinkedHashMap<>();
        final Set<NodeId> absent = ConcurrentHashMap.newKeySet();
        final List<NodeId> pageTargets = new CopyOnWriteArrayList<>();
        final AtomicReference<Consumer<NodeId>> afterPage = new AtomicReference<>(_ -> {});
        final DHTTopologyListener listener;
        final byte[] key;

        Harness(boolean primaryInPair) {
            var ids = List.of(N_A, N_B, DRAINER);

            ids.forEach(id -> {
                var ring = ConsistentHashRing.<NodeId>consistentHashRing();
                ids.forEach(ring::addNode);
                var node = dhtNode(id, memoryStorageEngine(new Gate()), ring, CONFIG);
                DHTNetwork net = AcceptingNetwork.accepting(this::deliver);
                members.put(id, new Member(id, node, dhtRebalancer(node, net, CONFIG), dhtAntiEntropy(node, net, CONFIG, _ -> false)));
            });
            var drainer = members.get(DRAINER);

            listener = dhtTopologyListener(drainer.node(), drainer.rebalancer(), drainer.antiEntropy());
            key = soleKeyOn(drainer, primaryInPair);
            drainer.node().putLocalVersioned(key, V0, 1L, 0L, 1L, 1L).await();
        }

        private byte[] soleKeyOn(Member drainer, boolean primary) {
            var rf = CONFIG.effectiveReplicationFactor(3);
            var pair = ConsistentHashRing.<NodeId>consistentHashRing();

            pair.addNode(DRAINER);
            pair.addNode(RETURNED);

            return java.util.stream.IntStream.range(0, 200)
                       .mapToObj(i -> ("k-" + i).getBytes(StandardCharsets.UTF_8))
                       .filter(k -> drainer.node().ring().nodesFor(k, rf).contains(DRAINER))
                       .filter(k -> pair.nodesFor(k, rf).get(primary ? 0 : 1).equals(DRAINER))
                       .findFirst().orElseThrow();
        }

        Promise<DeparturePushReport> push() {
            return members.get(DRAINER).rebalancer()
                          .pushOnDeparture(DepartureWindow.departureWindow(System.nanoTime() + 5_200_000_000L),
                                           TUNING,
                                           Set::of,
                                           DeparturePushObserver.noop());
        }

        /// The drainer's LEAVE: its traffic stops, and the survivors keep what they hold.
        void halt() {
            members.remove(DRAINER);
        }

        boolean holds(NodeId id) {
            return Option.option(members.get(id))
                         .map(m -> m.node().getLocal(key).await().or(Option.<byte[]>none()).isPresent())
                         .or(false);
        }

        /// The live node that gains the key when the drainer leaves: of the post-departure set {n-a, n-b} (RF=2), the one outside the
        /// key's replica set in the drainer's full ring.
        NodeId newcomer() {
            var before = members.get(DRAINER).node().ring().nodesFor(key, CONFIG.effectiveReplicationFactor(3));

            return before.contains(N_A) ? N_B : N_A;
        }

        boolean heldByALiveNode() {
            return holds(N_A) || holds(N_B);
        }

        int sendsTo(NodeId target) {
            return (int) pageTargets.stream().filter(target::equals).count();
        }

        /// The absence episode spans a resend of a page that is still live: `target`'s page is sent again after the departure just
        /// made. The resend timer's own consequence (a send), observed, instead of a pause longer than the interval.
        void awaitResendTick(NodeId target) {
            var before = sendsTo(target);

            await(() -> sendsTo(target) > before, "a resend to " + target.id());
        }

        void await(BooleanSupplier condition, String what) {
            var deadline = System.nanoTime() + 10_000_000_000L;

            while (!condition.getAsBoolean()) {
                if (System.nanoTime() > deadline) {
                    throw new AssertionError("instrument: never saw " + what);
                }
                Thread.onSpinWait();
                try {
                    Thread.sleep(5);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            }
        }

        private void deliver(NodeId target, ProtocolMessage message) {
            if (message instanceof DHTMessage.MigrationDataResponse r && r.ackRequested()) {
                pageTargets.add(target);
            }
            if (!absent.contains(target)) {
                Option.option(members.get(target)).onPresent(m -> route(m, message));
            }
            if (message instanceof DHTMessage.MigrationDataResponse r && r.ackRequested() && !r.entries().isEmpty()) {
                afterPage.get().accept(target);
            }
        }

        private void route(Member m, ProtocolMessage message) {
            switch (message) {
                case DHTMessage.DigestRequest r -> m.node().handleDigestRequest(r, resp -> deliver(r.sender(), resp));
                case DHTMessage.StampDigestRequest r -> m.node().handleStampDigestRequest(r, resp -> deliver(r.sender(), resp));
                case DHTMessage.DigestResponse r -> m.antiEntropy().onDigestResponse(r);
                case DHTMessage.MigrationDataRequest r -> m.node().handleMigrationDataRequest(r, resp -> deliver(r.sender(), resp));
                case DHTMessage.MigrationPageRequest r -> m.node().handleMigrationPageRequest(r, resp -> deliver(r.sender(), resp));
                case DHTMessage.MigrationDataResponse r -> m.antiEntropy().onMigrationDataResponse(r);
                case DHTMessage.MigrationPageResponse r -> m.antiEntropy().onMigrationPageResponse(r);
                case DHTMessage.MigrationDataAck a -> m.rebalancer().onMigrationDataAck(a);
                case DHTMessage.ExistsRequest r -> m.node().handleExistsRequest(r, resp -> deliver(r.sender(), resp));
                case DHTMessage.ExistsResponse r -> m.rebalancer().onExistsResponse(r);
                default -> {}
            }
        }
    }

    private record Member(NodeId id, DHTNode node, DHTRebalancer rebalancer, DHTAntiEntropy antiEntropy) {}

    private static final class Gate implements OwnerEpochGate {
        private final AtomicReference<long[]> highWater = new AtomicReference<>(new long[]{0L, 0L, 0L});

        @Override
        public boolean isStale(byte[] key, long i, long t, long c) {
            return Arrays.compare(highWater.get(), new long[]{i, t, c}) > 0;
        }

        @Override
        public void advance(byte[] key, long i, long t, long c) {
            highWater.accumulateAndGet(new long[]{i, t, c}, (cur, p) -> Arrays.compare(p, cur) > 0 ? p : cur);
        }
    }
}
