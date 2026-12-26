package org.pragmatica.dht;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.dht.DHTMessage.Readiness;
import org.pragmatica.dht.storage.MemoryStorageEngine;
import org.pragmatica.dht.version.WriteVersion;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Time;

import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.dht.DHTAntiEntropy.dhtAntiEntropy;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DHTRebalancer.dhtRebalancer;
import static org.pragmatica.dht.DHTTopologyListener.dhtTopologyListener;
import static org.pragmatica.dht.DistributedDHTClient.distributedDHTClient;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// #4457, a rolling restart: `first` drains and its departure push is cut with the key owed, so `newcomer` got no copy and is catching
/// up. Then `second`, the only remaining replica with the acknowledged write, drains normally and leaves. `stale` missed the write.
/// The push of `second` must reach `newcomer`, and once `newcomer` serves, every remaining node answers what was written.
class DHTDrainAfterCutPushTest {
    private static final Logger log = LoggerFactory.getLogger(DHTDrainAfterCutPushTest.class);
    private static final String REFUSED = "refused";
    private static final String ABSENT = "absent";
    private static final TimeSpan SHORT_WINDOW = timeSpan(1).seconds();

    /// What the stale replica missed, and so what it holds.
    enum Missed {
        OVERWRITE("old", "new"),
        FIRST_PUT(ABSENT, "new"),
        REMOVE("old", ABSENT);
        final String staleHolds;
        final String acknowledged;
        Missed(String staleHolds, String acknowledged) {
            this.staleHolds = staleHolds;
            this.acknowledged = acknowledged;
        }
    }

    /// Whether `second` is on its own ring when its push starts. The departing edge fires in the leader's membership view only: a
    /// leader that drains has pruned itself by then, any other node has not.
    enum Drainer {
        LEADER,
        NOT_LEADER
    }

    /// When what `newcomer` pulled from `stale` arrives, relative to the push of `second`.
    enum StalePull {
        BEFORE_THE_PUSH,
        AFTER_THE_PUSH,
        AFTER_THE_REMOVAL
    }

    /// Which of the two nodes that hold no serving copy hears first that `second` was removed. `last` gains the key by that removal
    /// and catches up from then on; until then it counts itself as serving. In the third order what `last` pulls from `stale` is
    /// slow, so `last` is still catching up when the newcomer asks it.
    enum RemovalHeardFirstBy {
        NEWCOMER,
        LAST,
        LAST_WHOSE_ROUND_STAYS_OPEN
    }

    @Test
    void push_nonLeaderDrains_missedOverwrite_reachesTheNodeCatchingUp() {
        pushReachesTheNewcomer(Drainer.NOT_LEADER, Missed.OVERWRITE);
    }

    @Test
    void push_nonLeaderDrains_missedFirstPut_reachesTheNodeCatchingUp() {
        pushReachesTheNewcomer(Drainer.NOT_LEADER, Missed.FIRST_PUT);
    }

    @Test
    void push_nonLeaderDrains_missedRemove_reachesTheNodeCatchingUp() {
        pushReachesTheNewcomer(Drainer.NOT_LEADER, Missed.REMOVE);
    }

    @Test
    void push_leaderDrains_missedOverwrite_reachesTheNodeCatchingUp() {
        pushReachesTheNewcomer(Drainer.LEADER, Missed.OVERWRITE);
    }

    @Test
    void push_leaderDrains_missedFirstPut_reachesTheNodeCatchingUp() {
        pushReachesTheNewcomer(Drainer.LEADER, Missed.FIRST_PUT);
    }

    @Test
    void push_leaderDrains_missedRemove_reachesTheNodeCatchingUp() {
        pushReachesTheNewcomer(Drainer.LEADER, Missed.REMOVE);
    }

    @Test
    void read_nonLeaderDrained_missedOverwrite_newcomerHearsFirst_isTheAcknowledgedWrite() {
        readsAfterTheSecondDrain(Drainer.NOT_LEADER, Missed.OVERWRITE, RemovalHeardFirstBy.NEWCOMER);
    }

    @Test
    void read_nonLeaderDrained_missedOverwrite_lastHearsFirst_isTheAcknowledgedWrite() {
        readsAfterTheSecondDrain(Drainer.NOT_LEADER, Missed.OVERWRITE, RemovalHeardFirstBy.LAST);
    }

    @Test
    void read_nonLeaderDrained_missedOverwrite_lastStillCatchingUp_isTheAcknowledgedWrite() {
        readsAfterTheSecondDrain(Drainer.NOT_LEADER, Missed.OVERWRITE, RemovalHeardFirstBy.LAST_WHOSE_ROUND_STAYS_OPEN);
    }

    @Test
    void read_nonLeaderDrained_missedFirstPut_newcomerHearsFirst_isTheAcknowledgedWrite() {
        readsAfterTheSecondDrain(Drainer.NOT_LEADER, Missed.FIRST_PUT, RemovalHeardFirstBy.NEWCOMER);
    }

    @Test
    void read_nonLeaderDrained_missedFirstPut_lastHearsFirst_isTheAcknowledgedWrite() {
        readsAfterTheSecondDrain(Drainer.NOT_LEADER, Missed.FIRST_PUT, RemovalHeardFirstBy.LAST);
    }

    @Test
    void read_nonLeaderDrained_missedFirstPut_lastStillCatchingUp_isTheAcknowledgedWrite() {
        readsAfterTheSecondDrain(Drainer.NOT_LEADER, Missed.FIRST_PUT, RemovalHeardFirstBy.LAST_WHOSE_ROUND_STAYS_OPEN);
    }

    @Test
    void read_nonLeaderDrained_missedRemove_newcomerHearsFirst_isTheAcknowledgedWrite() {
        readsAfterTheSecondDrain(Drainer.NOT_LEADER, Missed.REMOVE, RemovalHeardFirstBy.NEWCOMER);
    }

    @Test
    void read_nonLeaderDrained_missedRemove_lastHearsFirst_isTheAcknowledgedWrite() {
        readsAfterTheSecondDrain(Drainer.NOT_LEADER, Missed.REMOVE, RemovalHeardFirstBy.LAST);
    }

    @Test
    void read_nonLeaderDrained_missedRemove_lastStillCatchingUp_isTheAcknowledgedWrite() {
        readsAfterTheSecondDrain(Drainer.NOT_LEADER, Missed.REMOVE, RemovalHeardFirstBy.LAST_WHOSE_ROUND_STAYS_OPEN);
    }

    @Test
    void read_leaderDrained_missedOverwrite_newcomerHearsFirst_isTheAcknowledgedWrite() {
        readsAfterTheSecondDrain(Drainer.LEADER, Missed.OVERWRITE, RemovalHeardFirstBy.NEWCOMER);
    }

    @Test
    void read_leaderDrained_missedOverwrite_lastHearsFirst_isTheAcknowledgedWrite() {
        readsAfterTheSecondDrain(Drainer.LEADER, Missed.OVERWRITE, RemovalHeardFirstBy.LAST);
    }

    @Test
    void read_leaderDrained_missedOverwrite_lastStillCatchingUp_isTheAcknowledgedWrite() {
        readsAfterTheSecondDrain(Drainer.LEADER, Missed.OVERWRITE, RemovalHeardFirstBy.LAST_WHOSE_ROUND_STAYS_OPEN);
    }

    @Test
    void read_leaderDrained_missedFirstPut_newcomerHearsFirst_isTheAcknowledgedWrite() {
        readsAfterTheSecondDrain(Drainer.LEADER, Missed.FIRST_PUT, RemovalHeardFirstBy.NEWCOMER);
    }

    @Test
    void read_leaderDrained_missedFirstPut_lastHearsFirst_isTheAcknowledgedWrite() {
        readsAfterTheSecondDrain(Drainer.LEADER, Missed.FIRST_PUT, RemovalHeardFirstBy.LAST);
    }

    @Test
    void read_leaderDrained_missedFirstPut_lastStillCatchingUp_isTheAcknowledgedWrite() {
        readsAfterTheSecondDrain(Drainer.LEADER, Missed.FIRST_PUT, RemovalHeardFirstBy.LAST_WHOSE_ROUND_STAYS_OPEN);
    }

    @Test
    void read_leaderDrained_missedRemove_newcomerHearsFirst_isTheAcknowledgedWrite() {
        readsAfterTheSecondDrain(Drainer.LEADER, Missed.REMOVE, RemovalHeardFirstBy.NEWCOMER);
    }

    @Test
    void read_leaderDrained_missedRemove_lastHearsFirst_isTheAcknowledgedWrite() {
        readsAfterTheSecondDrain(Drainer.LEADER, Missed.REMOVE, RemovalHeardFirstBy.LAST);
    }

    @Test
    void read_leaderDrained_missedRemove_lastStillCatchingUp_isTheAcknowledgedWrite() {
        readsAfterTheSecondDrain(Drainer.LEADER, Missed.REMOVE, RemovalHeardFirstBy.LAST_WHOSE_ROUND_STAYS_OPEN);
    }

    @Test
    void push_nonLeaderDrains_gainingNodeSilent_theFormerReplicasGetTheKeyBeforeTheWindowEnds() {
        silentGainingNode(Drainer.NOT_LEADER);
    }

    @Test
    void push_leaderDrains_gainingNodeSilent_theFormerReplicasGetTheKeyBeforeTheWindowEnds() {
        silentGainingNode(Drainer.LEADER);
    }

    @Test
    void read_nonLeaderDrained_pushCutAfterTheGainingNode_isTheAcknowledgedWrite() {
        cutAfterTheFirstPart(Drainer.NOT_LEADER);
    }

    @Test
    void read_leaderDrained_pushCutAfterTheGainingNode_isTheAcknowledgedWrite() {
        cutAfterTheFirstPart(Drainer.LEADER);
    }

    @Test
    void read_nonLeaderDrained_gainingNodeSilentInTheNewcomersRound_isNeverTheStaleValue() {
        silentInTheNewcomersRound(Drainer.NOT_LEADER);
    }

    @Test
    void read_leaderDrained_gainingNodeSilentInTheNewcomersRound_isNeverTheStaleValue() {
        silentInTheNewcomersRound(Drainer.LEADER);
    }

    /// `last`, the only node that gains the key, never answers the push. The key stays owed to it alone, and the newcomer, a replica
    /// before, gets the key all the same.
    private static void silentGainingNode(Drainer drainer) {
        var softly = new SoftAssertions();

        for (var missed : Missed.values()) {
            var scenario = new Scenario(missed);

            scenario.firstDrainIsCut();
            scenario.newcomerCatchesUp(StalePull.BEFORE_THE_PUSH);
            scenario.cut(scenario.second, scenario.last);
            softly.assertThat(scenario.secondDrainsWithin(drainer, SHORT_WINDOW).owed())
                  .as("%s: owed to the silent node", missed)
                  .isEqualTo(1);
            softly.assertThat(scenario.versionHeldBy(scenario.newcomer))
                  .as("%s: version on the newcomer after the push", missed)
                  .isEqualTo(scenario.versionHeldBy(scenario.second));
            scenario.secondLeaves(RemovalHeardFirstBy.NEWCOMER);
            readsAnswerTheAcknowledgedWrite(scenario, missed, softly);
        }

        softly.assertAll();
    }

    /// The first part arrives, nothing of the second does. The push owes nothing, the newcomer is still behind, and it catches up from
    /// `last`, which serves the key.
    private static void cutAfterTheFirstPart(Drainer drainer) {
        var softly = new SoftAssertions();

        for (var missed : Missed.values()) {
            var scenario = new Scenario(missed);

            scenario.firstDrainIsCut();
            scenario.newcomerCatchesUp(StalePull.BEFORE_THE_PUSH);
            scenario.cut(scenario.second, scenario.newcomer);
            softly.assertThat(scenario.secondDrainsWithin(drainer, SHORT_WINDOW).owed())
                  .as("%s: owed after the first part", missed)
                  .isZero();
            assertThat(scenario.versionHeldBy(scenario.last)).as("instrument: the gaining node holds the write")
                      .isEqualTo(scenario.versionHeldBy(scenario.second));
            assertThat(scenario.versionHeldBy(scenario.newcomer)).as("instrument: the newcomer is still behind")
                      .isLessThan(scenario.versionHeldBy(scenario.second));
            scenario.secondLeaves(RemovalHeardFirstBy.NEWCOMER);
            readsAnswerTheAcknowledgedWrite(scenario, missed, softly);
        }

        softly.assertAll();
    }

    /// The push is whole, then `last` and the newcomer cannot hear each other. One serving source is not enough for the newcomer's round
    /// to decide without the silent one, so reads may refuse for as long as the silence lasts; they never answer what `stale` holds.
    /// Once the two hear each other the rounds decide and every read answers the acknowledged write.
    private static void silentInTheNewcomersRound(Drainer drainer) {
        var softly = new SoftAssertions();

        for (var missed : Missed.values()) {
            var scenario = new Scenario(missed);

            scenario.firstDrainIsCut();
            scenario.newcomerCatchesUp(StalePull.BEFORE_THE_PUSH);
            scenario.secondDrains(drainer);
            scenario.isolate(scenario.last, scenario.newcomer);
            scenario.secondLeaves(RemovalHeardFirstBy.NEWCOMER);
            scenario.catchUpTicks();
            softly.assertThat(scenario.newcomerReadiness())
                  .as("%s: the newcomer's round without the silent node", missed)
                  .isEqualTo(Readiness.CATCHING_UP);
            var silent = scenario.answers();

            log.info("{}: answers while the gaining node is silent {}", missed, silent);
            softly.assertThat(silent.values())
                  .as("%s, the gaining node silent: %s", missed, silent)
                  .isSubsetOf(missed.acknowledged,
                              presence(missed.acknowledged),
                              REFUSED);
            scenario.heal(scenario.last, scenario.newcomer);
            scenario.heal(scenario.newcomer, scenario.last);
            readsAnswerTheAcknowledgedWrite(scenario, missed, softly);
        }

        softly.assertAll();
    }

    /// `get` and `exists` through every remaining node: before the rounds have decided the acknowledged write or a refusal, after them
    /// the acknowledged write.
    private static void readsAnswerTheAcknowledgedWrite(Scenario scenario, Missed missed, SoftAssertions softly) {
        var before = scenario.answers();

        scenario.roundsDecide();
        var after = scenario.answers();

        log.info("{}: answers before the rounds decide {}, after {}", missed, before, after);
        softly.assertThat(before.values())
              .as("%s, before the rounds decide: %s", missed, before)
              .isSubsetOf(missed.acknowledged,
                          presence(missed.acknowledged),
                          REFUSED);
        softly.assertThat(after.values())
              .as("%s, every round decided: %s", missed, after)
              .isSubsetOf(missed.acknowledged,
                          presence(missed.acknowledged));
    }

    /// The entry itself is compared by version, so a tombstone that did not arrive is not taken for one that did.
    private static void pushReachesTheNewcomer(Drainer drainer, Missed missed) {
        var softly = new SoftAssertions();

        for (var stalePull : StalePull.values()) {
            var scenario = new Scenario(missed);

            scenario.firstDrainIsCut();
            scenario.newcomerCatchesUp(stalePull);
            scenario.secondDrains(drainer);
            softly.assertThat(scenario.versionHeldBy(scenario.newcomer))
                  .as("%s, stale pull %s: version on the newcomer after the push", missed, stalePull)
                  .isEqualTo(scenario.versionHeldBy(scenario.second));
            scenario.stalePullArrives();
            softly.assertThat(scenario.versionHeldBy(scenario.newcomer))
                  .as("%s, stale pull %s: version on the newcomer after the stale pull", missed, stalePull)
                  .isEqualTo(scenario.versionHeldBy(scenario.second));
        }

        softly.assertAll();
    }

    /// Before the rounds on the new replica set have decided, a read may refuse; it never answers what `stale` holds. After them it
    /// answers the acknowledged write.
    private static void readsAfterTheSecondDrain(Drainer drainer, Missed missed, RemovalHeardFirstBy heardFirst) {
        var softly = new SoftAssertions();

        for (var stalePull : StalePull.values()) {
            var scenario = new Scenario(missed);

            scenario.firstDrainIsCut();
            scenario.newcomerCatchesUp(stalePull);
            scenario.secondDrains(drainer);
            if (stalePull == StalePull.AFTER_THE_PUSH) {
                scenario.stalePullArrives();
            }

            scenario.secondLeaves(heardFirst);
            var before = scenario.answers();
            var readiness = scenario.newcomerReadiness();

            log.info("{}, {}, {} hears first, stale pull {}: newcomer {} answers {}",
                     drainer,
                     missed,
                     heardFirst,
                     stalePull,
                     readiness,
                     before);
            softly.assertThat(before.values())
                  .as("%s, stale pull %s, newcomer %s: %s", missed, stalePull, readiness, before)
                  .isSubsetOf(missed.acknowledged,
                              presence(missed.acknowledged),
                              REFUSED);
            scenario.stalePullArrives();
            scenario.roundsDecide();
            var after = scenario.answers();

            log.info("{}, {}, {} hears first, stale pull {}, rounds decided: answers {}",
                     drainer,
                     missed,
                     heardFirst,
                     stalePull,
                     after);
            softly.assertThat(after.values())
                  .as("%s, stale pull %s, every round decided: %s", missed, stalePull, after)
                  .isSubsetOf(missed.acknowledged,
                              presence(missed.acknowledged));
        }

        softly.assertAll();
    }

    private static String presence(String value) {
        return value.equals(ABSENT)
               ? ABSENT
               : "present";
    }

    /// Five nodes on a synchronous network whose links can be cut one direction at a time. The key's walk is, in order: `stale`,
    /// `first`, `second`, `newcomer`, `last`. Catch-up rounds read their age from a clock the test moves.
    private static final class Scenario {
        private static final DHTConfig RF3 = new DHTConfig(3, 2, 2, timeSpan(500).millis());
        private static final byte[] KEY = "owed-at-the-deadline".getBytes(StandardCharsets.UTF_8);

        private static final DeparturePushTuning TUNING = new DeparturePushTuning(timeSpan(50).millis(),
                                                                                  timeSpan(50).millis(),
                                                                                  timeSpan(15).seconds(),
                                                                                  timeSpan(50).millis());

        private record Member(DHTNode node,
                              MemoryStorageEngine storage,
                              DHTRebalancer rebalancer,
                              DHTAntiEntropy antiEntropy,
                              DHTTopologyListener listener,
                              DistributedDHTClient client) {}

        private record Link(NodeId from, NodeId to) {}

        final NodeId stale;
        final NodeId first;
        final NodeId second;
        final NodeId newcomer;
        final NodeId last;
        private final Missed missed;
        private final Map<NodeId, Member> members = new LinkedHashMap<>();
        private final Set<Link> cuts = ConcurrentHashMap.newKeySet();
        /// Migrated entries on these links wait here instead of arriving; every other message passes.
        private final Map<Link, List<ProtocolMessage>> heldEntries = new ConcurrentHashMap<>();
        private final AtomicLong roundClock = new AtomicLong();

        Scenario(Missed missed) {
            var ids = IntStream.range(0, 5).mapToObj(i -> new NodeId("node-" + i)).toList();

            ids.forEach(id -> members.put(id, member(id, ids)));
            var walk = members.get(ids.getFirst()).node().ring().nodesFor(KEY, 5);

            this.missed = missed;
            stale = walk.get(0);
            first = walk.get(1);
            second = walk.get(2);
            newcomer = walk.get(3);
            last = walk.get(4);
            writeMissedByTheStaleReplica();
        }

        private Member member(NodeId id, List<NodeId> ids) {
            var ring = ConsistentHashRing.<NodeId> consistentHashRing();

            ids.forEach(ring::addNode);
            var storage = memoryStorageEngine();
            var node = dhtNode(id, storage, ring, RF3);
            var network = AcceptingNetwork.accepting((target, message) -> deliver(id, target, message));
            var rebalancer = dhtRebalancer(node, network, RF3);
            var antiEntropy = dhtAntiEntropy(node,
                                             network,
                                             RF3,
                                             DHTAntiEntropy.DEFAULT_ANTI_ENTROPY_INTERVAL,
                                             DHTAntiEntropy.CATCH_UP_ROUND_TIMEOUT,
                                             roundClock::get);

            return new Member(node,
                              storage,
                              rebalancer,
                              antiEntropy,
                              dhtTopologyListener(node, rebalancer, antiEntropy),
                              distributedDHTClient(node, network, RF3));
        }

        private void writeMissedByTheStaleReplica() {
            var writer = members.get(last).client();

            if (missed != Missed.FIRST_PUT) {
                assertThat(writer.put(KEY,
                                      bytes("old")).await().isSuccess()).as("setup: the first value is acknowledged")
                          .isTrue();
            }

            cut(last, stale);
            assertThat(missed == Missed.REMOVE
                       ? writer.remove(KEY).await().isSuccess()
                       : writer.put(KEY,
                                    bytes("new")).await().isSuccess()).as("setup: the write is acknowledged")
                      .isTrue();
            heal(last, stale);
            assertThat(heldBy(stale)).as("setup: the stale replica missed the write").isEqualTo(missed.staleHolds);
            assertThat(versionHeldBy(stale)).as("setup: the stale replica is behind").isLessThan(versionHeldBy(second));
            assertThat(List.of(heldBy(first),
                               heldBy(second))).as("setup: the two others have it")
                      .containsOnly(missed.acknowledged);
        }

        /// The first drain: its push reaches neither the newcomer nor, in its second part, the replica that is behind, until the
        /// deadline has passed. Then the node halts and is removed on every node but the newcomer, whose removal starts its round
        /// ([#newcomerCatchesUp]).
        void firstDrainIsCut() {
            cut(first, newcomer);
            cut(first, stale);
            assertThat(push(first,
                            timeSpan(300).millis().nanos()).owed()).as("instrument: the push ended with the key owed")
                      .isEqualTo(1);
            halt(first);
            removedOn(first, stale, second, last);
        }

        /// The newcomer's round hears from both replicas and pulls from both. What `second` sends is lost, so the round stays open.
        void newcomerCatchesUp(StalePull stalePull) {
            hold(second, newcomer);
            if (stalePull != StalePull.BEFORE_THE_PUSH) {
                hold(stale, newcomer);
            }

            removedOn(first, newcomer);
            assertThat(heldEntries.remove(new Link(second, newcomer))).as("instrument: the pull from the current replica was asked")
                      .isNotEmpty();
            assertThat(newcomerReadiness()).as("instrument: the newcomer is catching up")
                      .isEqualTo(Readiness.CATCHING_UP);
            assertThat(heldBy(newcomer)).as("instrument: what the newcomer holds before the second drain")
                      .isEqualTo(stalePull == StalePull.BEFORE_THE_PUSH
                                 ? missed.staleHolds
                                 : ABSENT);
        }

        /// The second drain is a normal one: every link of the node works and its push ends on its own, long before the deadline.
        void secondDrains(Drainer drainer) {
            assertThat(secondDrainsWithin(drainer,
                                          timeSpan(5).seconds()).owed()).as("instrument: the second push owes nothing")
                      .isZero();
        }

        DeparturePushReport secondDrainsWithin(Drainer drainer, TimeSpan window) {
            if (drainer == Drainer.LEADER) {
                members.get(second).listener().onNodeDeparting(second);
            }

            return push(second, window.nanos());
        }

        void secondLeaves(RemovalHeardFirstBy heardFirst) {
            halt(second);
            if (heardFirst == RemovalHeardFirstBy.LAST_WHOSE_ROUND_STAYS_OPEN) {
                hold(stale, last);
            }

            if (heardFirst == RemovalHeardFirstBy.NEWCOMER) {
                removedOn(second, newcomer, stale, last);
            } else {
                removedOn(second, last, stale, newcomer);
            }

            assertThat(members.get(last).node().ring().nodesFor(KEY, 3)).as("instrument: the replicas left")
                      .containsExactly(stale, newcomer, last);
        }

        void stalePullArrives() {
            release(stale, newcomer);
        }

        private void release(NodeId from, NodeId to) {
            Option.option(heldEntries.remove(new Link(from, to)))
                  .or(List.of())
                  .forEach(message -> deliver(from, to, message));
        }

        /// Catch-up ticks until both nodes that gained the key serve it.
        void roundsDecide() {
            release(stale, last);
            catchUpTicks();
            assertThat(List.of(readiness(newcomer),
                               readiness(last))).as("instrument: every round has decided")
                      .containsOnly(Readiness.SERVING);
        }

        /// Four ticks, each later than the round timeout after the previous one.
        void catchUpTicks() {
            for (var tick = 0; tick < 4; tick++) {
                roundClock.addAndGet(DHTAntiEntropy.CATCH_UP_ROUND_TIMEOUT.nanos() + 1);
                members.get(newcomer).antiEntropy().catchUpNow();
                members.get(last).antiEntropy().catchUpNow();
            }
        }

        private DeparturePushReport push(NodeId leaving, long windowNanos) {
            return members.get(leaving)
                          .rebalancer()
                          .pushOnDeparture(DepartureWindow.departureWindow(Time.nanos() + windowNanos),
                                           TUNING,
                                           () -> Set.of(leaving),
                                           new SilentObserver())
                          .await(timeSpan(10).seconds())
                          .or(DeparturePushReport.NOT_ENUMERATED);
        }

        private void halt(NodeId leaving) {
            members.get(leaving).node().closeToReadsAt(Time.nanos());
            members.keySet().forEach(other -> isolate(leaving, other));
        }

        /// The removal reaches exactly `observers`, in this order, each through its real listener.
        private void removedOn(NodeId leaving, NodeId... observers) {
            for (var observer : observers) {
                members.get(observer).listener().onNodeRemoved(DurableDeleteCluster.removed(leaving));
            }
        }

        private void cut(NodeId from, NodeId to) {
            cuts.add(new Link(from, to));
        }

        private void heal(NodeId from, NodeId to) {
            cuts.remove(new Link(from, to));
        }

        private void isolate(NodeId node, NodeId other) {
            cut(node, other);
            cut(other, node);
        }

        private void hold(NodeId from, NodeId to) {
            heldEntries.put(new Link(from, to), new ArrayList<>());
        }

        Readiness newcomerReadiness() {
            return readiness(newcomer);
        }

        private Readiness readiness(NodeId id) {
            return members.get(id)
                          .node()
                          .readinessFor(KEY);
        }

        /// What `get` and `exists` answer through every remaining node.
        Map<String, String> answers() {
            var answers = new LinkedHashMap<String, String>();

            Stream.of(Map.entry("stale", stale),
                      Map.entry("newcomer", newcomer),
                      Map.entry("last", last))
                  .forEach(reader -> answersThrough(reader.getKey(),
                                                    members.get(reader.getValue()).client(),
                                                    answers));

            return answers;
        }

        private static void answersThrough(String reader, DistributedDHTClient client, Map<String, String> answers) {
            answers.put(reader + " get",
                        client.get(KEY).await().fold(_ -> REFUSED, Scenario::text));
            answers.put(reader + " exists",
                        client.exists(KEY).await().fold(_ -> REFUSED, Scenario::existence));
        }

        private static String existence(boolean exists) {
            return exists
                   ? "present"
                   : ABSENT;
        }

        private Option<DHTMessage.KeyValue> entryOn(NodeId id) {
            return members.get(id)
                          .storage()
                          .getEntry(KEY)
                          .await()
                          .or(Option.none());
        }

        private String heldBy(NodeId id) {
            return text(entryOn(id).filter(entry -> !entry.tombstone()).map(DHTMessage.KeyValue::value));
        }

        /// The version of the entry, tombstones included; the unstamped one, older than every write, when there is none.
        WriteVersion versionHeldBy(NodeId id) {
            return entryOn(id).map(DHTMessage.KeyValue::version)
                          .or(WriteVersion.UNSTAMPED);
        }

        private static byte[] bytes(String value) {
            return value.getBytes(StandardCharsets.UTF_8);
        }

        private static String text(Option<byte[]> value) {
            return value.map(found -> new String(found, StandardCharsets.UTF_8))
                        .or(ABSENT);
        }

        private void deliver(NodeId from, NodeId to, ProtocolMessage message) {
            var link = new Link(from, to);

            if (cuts.contains(link)) {
                return;
            }

            if (carriesEntries(message) && heldEntries.containsKey(link)) {
                heldEntries.get(link).add(message);
            } else {
                route(to, members.get(to), message);
            }
        }

        private static boolean carriesEntries(ProtocolMessage message) {
            return message instanceof DHTMessage.MigrationDataResponse || message instanceof DHTMessage.MigrationPageResponse;
        }

        private void route(NodeId self, Member member, ProtocolMessage message) {
            var node = member.node();

            switch (message) {
                case DHTMessage.GetRequest r -> node.handleGetRequest(r, answer -> deliver(self, r.sender(), answer));
                case DHTMessage.GetResponse r -> member.client().onGetResponse(r);
                case DHTMessage.ExistsRequest r -> node.handleExistsRequest(r,
                                                                            answer -> deliver(self, r.sender(), answer));
                case DHTMessage.ExistsResponse r -> member.client().onExistsResponse(r);
                case DHTMessage.PutRequest r -> node.handlePutRequest(r, answer -> deliver(self, r.sender(), answer));
                case DHTMessage.PutResponse r -> member.client().onPutResponse(r);
                case DHTMessage.RemoveRequest r -> node.handleRemoveRequest(r,
                                                                            answer -> deliver(self, r.sender(), answer));
                case DHTMessage.RemoveResponse r -> member.client().onRemoveResponse(r);
                case DHTMessage.DigestRequest r -> node.handleDigestRequest(r,
                                                                            answer -> deliver(self, r.sender(), answer));
                case DHTMessage.StampDigestRequest r -> node.handleStampDigestRequest(r,
                                                                                      answer -> deliver(self,
                                                                                                        r.sender(),
                                                                                                        answer));
                case DHTMessage.DigestResponse r -> member.antiEntropy().onDigestResponse(r);
                case DHTMessage.MigrationDataRequest r -> node.handleMigrationDataRequest(r,
                                                                                          answer -> deliver(self,
                                                                                                            r.sender(),
                                                                                                            answer));
                case DHTMessage.MigrationPageRequest r -> node.handleMigrationPageRequest(r,
                                                                                          answer -> deliver(self,
                                                                                                            r.sender(),
                                                                                                            answer));
                case DHTMessage.MigrationDataResponse r -> member.antiEntropy().onMigrationDataResponse(r);
                case DHTMessage.MigrationPageResponse r -> member.antiEntropy().onMigrationPageResponse(r);
                case DHTMessage.MigrationDataAck r -> member.rebalancer().onMigrationDataAck(r);
                default -> {}
            }
        }
    }

    private static final class SilentObserver implements DeparturePushObserver {
        @Override
        public void onIncomplete(int keysAtRisk, List<String> sampleKeys) {}

        @Override
        public Promise<Unit> onSoleCopyAtRisk(int count, List<String> sampleKeys) {
            return Promise.unitPromise();
        }
    }
}
