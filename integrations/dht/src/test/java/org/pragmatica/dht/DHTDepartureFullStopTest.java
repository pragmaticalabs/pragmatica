package org.pragmatica.dht;

import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.dht.DrainCluster.id;
import static org.assertj.core.api.Assertions.assertThat;


/// Every node of a three-node cluster drains, each with all three in the drain set (#3256). No node is left that the drain set does
/// not name, so no key has a copy that counts: each drain ends by its window deadline and reports every key it held as at risk.
///
/// Not pinned here: the number of targets each key is sent to, and when before the deadline a drain ends.
@Timeout(30)
class DHTDepartureFullStopTest {
    /// Every full walk of the three nodes; RF=2 puts each key on the first two, so each node holds four of the six keys.
    private static final List<List<String>> WALKS = List.of(List.of("n1", "n2", "n3"),
                                                            List.of("n1", "n3", "n2"),
                                                            List.of("n2", "n1", "n3"),
                                                            List.of("n2", "n3", "n1"),
                                                            List.of("n3", "n1", "n2"),
                                                            List.of("n3", "n2", "n1"));

    private static final int KEYS_PER_NODE = 4;

    @Test
    void fullStop_allThreeDrainTogether_everyDrainEndsByItsDeadlineAndReportsEveryHeldKeyAtRisk() {
        var cluster = new DrainCluster(List.of("n1", "n2", "n3"));
        var everyone = Set.of(id("n1"), id("n2"), id("n3"));
        var heldKeys = WALKS.stream().flatMap(walk -> putOnReplicas(cluster, walk)).toList();
        var started = System.nanoTime();
        var reports = cluster.drain(everyone, everyone);
        var elapsed = System.nanoTime() - started;

        assertThat(cluster.entriesTo).as("instrument: every node pushed to, so the refusals are real")
                  .containsOnlyKeys(everyone);
        assertThat(elapsed).as("every drain resolved within its window")
                  .isLessThanOrEqualTo(DrainCluster.BUDGET.nanos());
        assertThat(reports).hasSize(3).allSatisfy(DHTDepartureFullStopTest::assertEveryHeldKeyAtRisk);
        assertThat(cluster.atRiskKeys).as("each node names every key it held")
                  .containsExactlyInAnyOrderElementsOf(heldKeys);
    }

    @Test
    void fullStop_firstDrainerIsAckedByNamedNodesStillUp_itStillReportsEveryHeldKeyAtRisk() {
        var cluster = new DrainCluster(List.of("n1", "n2", "n3"));
        var everyone = Set.of(id("n1"), id("n2"), id("n3"));
        var key = cluster.keyInOrder("n1", "n2", "n3");

        cluster.put(key, "n1");
        var reports = cluster.drain(Set.of(id("n1")), everyone);

        assertThat(cluster.holds("n2", key) && cluster.holds("n3", key)).as("instrument: both named nodes are still up, so they store and acknowledge the key")
                  .isTrue();
        assertThat(reports).singleElement().satisfies(DHTDepartureFullStopTest::assertOnlyKeyAtRisk);
    }

    private static Stream<String> putOnReplicas(DrainCluster cluster, List<String> walk) {
        var key = cluster.keyInOrder(walk.toArray(String[]::new));

        cluster.put(key, walk.get(0), walk.get(1));
        var hex = HexFormat.of().formatHex(key);

        return Stream.of(hex, hex);
    }

    private static void assertOnlyKeyAtRisk(DeparturePushReport report) {
        assertThat(report.soleCopyAtRisk()).as("an ack from a node named in the drain set never makes a key safe")
                  .isEqualTo(1);
        assertThat(report.dataAtRisk()).isTrue();
    }

    private static void assertEveryHeldKeyAtRisk(DeparturePushReport report) {
        assertThat(report.enumerated()).as("the drain resolved with its inventory listed").isTrue();
        assertThat(report.enumeratedKeys()).isEqualTo(KEYS_PER_NODE);
        assertThat(report.soleCopyAtRisk()).as("no held key is reported safe").isEqualTo(KEYS_PER_NODE);
        assertThat(report.replicatedAtRisk()).isZero();
        assertThat(report.dataAtRisk()).isTrue();
    }
}
