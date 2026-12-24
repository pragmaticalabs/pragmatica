package org.pragmatica.dht;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.consensus.NodeId;

import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.DrainCluster.id;

/// #3256: a departure push meets a receiver that is leaving itself, so its storage is closed to writes and it answers `draining`.
/// That receiver is no target any more: its keys go to the next node at once, and with no next node they are named at risk. No ring
/// changes in these tests, so only the answer tells the pusher.
class DepartureClosedReceiverTest {
    @Test
    @Timeout(30)
    void drain_closedReceiverNotNamedToThePusher_pushesTheKeyToTheNextNode() {
        var cluster = new DrainCluster(List.of("a", "c", "t", "d"));
        var key = cluster.keyInOrder("a", "c", "t", "d");
        cluster.put(key, "a", "c");
        cluster.close("t");

        var started = System.nanoTime();
        var report = cluster.drain(Set.of(id("a")), Set.of(id("a"))).getFirst();

        assertThat(cluster.sentTo).as("the closed node was the planned target, asked once").filteredOn(id("t")::equals).hasSize(1);
        assertThat(cluster.holds("d", key)).as("the next node holds the key").isTrue();
        assertThat(cluster.holds("t", key)).as("the closed node stored nothing").isFalse();
        assertThat(report.owed()).as("%s", report).isZero();
        assertEndedEarly(started);
    }

    @Test
    @Timeout(30)
    void drain_closedReceiverIsTheOnlyTarget_namesTheKeyAtRisk() {
        var cluster = new DrainCluster(List.of("a", "t"));
        var key = cluster.keyInOrder("a", "t");
        cluster.put(key, "a");
        cluster.close("t");

        var report = cluster.drain(Set.of(id("a")), Set.of(id("a"))).getFirst();

        assertThat(cluster.sentTo).as("asked once, never again").containsExactly(id("t"));
        assertThat(cluster.holds("t", key)).isFalse();
        assertThat(report.soleCopyAtRisk()).as("a refused page is never a delivery: %s", report).isEqualTo(1);
        assertThat(report.dataAtRisk()).isTrue();
        assertThat(cluster.atRiskRaised).hasValue(1);
        assertThat(cluster.atRiskKeys).containsExactly(HexFormat.of().formatHex(key));
    }

    /// Each pusher names the other, so the final replica set of each key starts with the other one and each is paged. Both are closed.
    @Test
    @Timeout(30)
    void drain_twoPushersNamingEachOther_bothCompleteBeforeTheDeadline() {
        var cluster = new DrainCluster(List.of("a", "b", "c", "d"));
        var fromA = cluster.keyInOrder("a", "b", "c", "d");
        var fromB = cluster.keyInOrder("b", "a", "d", "c");
        cluster.put(fromA, "a", "b");
        cluster.put(fromB, "a", "b");
        var pushers = Set.of(id("a"), id("b"));

        var started = System.nanoTime();
        var reports = cluster.drain(pushers, pushers);

        assertEndedEarly(started);
        assertThat(cluster.sentTo).as("each pusher paged the other").contains(id("a"), id("b"));
        assertThat(pushers).as("neither left the other's ring").allSatisfy(pusher -> assertThat(ringOf(cluster, pusher)).containsAll(pushers));
        assertThat(reports).hasSize(2).allSatisfy(DepartureClosedReceiverTest::assertCompleted);
        assertThat(cluster.holds("c", fromA)).as("the first staying node holds the key").isTrue();
        assertThat(cluster.holds("d", fromB)).as("the first staying node holds the key").isTrue();
        assertThat(cluster.atRiskRaised).hasValue(0);
    }

    private static void assertCompleted(DeparturePushReport report) {
        assertThat(report.enumeratedKeys()).as("%s", report).isEqualTo(2);
        assertThat(report.owed()).as("%s", report).isZero();
        assertThat(report.dataAtRisk()).as("%s", report).isFalse();
    }

    /// A push that has to wait closes at its attempts deadline: the budget less the time kept for its events.
    private static void assertEndedEarly(long started) {
        var attempts = DrainCluster.BUDGET.millis() - DeparturePushTuning.DEFAULT.eventDeliveryWait().millis();

        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).as("ended before the attempts deadline, in ms")
                                                                             .isLessThan(attempts);
    }

    private static Set<NodeId> ringOf(DrainCluster cluster, NodeId member) {
        return Set.copyOf(cluster.members.get(member).node().ring().snapshot().nodes());
    }
}
