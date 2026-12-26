/*
 *  Copyright (c) 2020-2026 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.pragmatica.swim;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.swim.SwimMember.MemberState;

import static org.assertj.core.api.Assertions.assertThat;

/// #4798: node 0 loses its link to node 1 and its transport says so. Whether node 1 is dead takes a second node whose own
/// probe failed. Each scene is played with 30 seeds: the phases of the nodes and the moment of the cut differ.
class SwimOneLinkLostTest {
    /// Printed at the end: the ticket keeps only the tail of the log.
    private static final List<String> TRACES = new ArrayList<>();
    private static final long PERIOD = SwimManualNetwork.PERIOD_MS;
    private static final long SUSPECT_MS = 10 * PERIOD;
    private static final int ROUNDS = 30;
    private static final long WATCHED_MS = 60 * PERIOD;
    private static final long OWN_WATCHED_MS = 180 * PERIOD;
    private static final long STEP_MS = 50;
    private static final List<Integer> DEAD = List.of(1, 2);

    private record Death(int observer, int peer) {}

    /// When node 0 declared node 1 dead, when another node first accused node 1 to it (-1: never), and what was said.
    private record Round(long declaredAt, long accusedAt, String history) {
        boolean dropped() {
            return declaredAt >= 0;
        }

        boolean droppedAlone() {
            return dropped() && (accusedAt < 0 || accusedAt > declaredAt);
        }

        boolean gossipedAlone() {
            var toldAt = firstAt(history, " n000 tells ", " FAULTY");

            return toldAt >= 0 && (accusedAt < 0 || accusedAt > toldAt);
        }

        /// Without the history: thirty of them in one failure message push the table out of the kept log.
        @Override
        public String toString() {
            return "declared at " + declaredAt + ", accused at " + accusedAt;
        }
    }

    /// Node 0 is the one cut off: when it held each peer FAULTY (in the order of time), when itself and the peers it
    /// counts became less than a majority, when they were a majority again after that, when it would have been without
    /// one by FAULTY alone (the rule before #4798), and when it called itself isolated (-1: never).
    private record OwnRound(List<Long> faultyAt,
                            long minorityAt,
                            long majorityBackAt,
                            long minorityByFaultyAt,
                            long isolatedAt,
                            boolean allSuspectAtEnd) {
        boolean allHeldSuspect() {
            return faultyAt.isEmpty() && allSuspectAtEnd;
        }

        long faultyAt(int rank) {
            return rank < faultyAt.size() ? faultyAt.get(rank) : -1;
        }
    }

    /// Looks at the majority of node 0 after every step and at each of its observations, that is also inside a tick:
    /// another thread of a real node can ask at that moment.
    private static final class MajorityWatch {
        private final Scene scene;
        private final long sinceMs;
        private long lostAt = -1;
        private long backAt = -1;

        private MajorityWatch(Scene scene) {
            this.scene = scene;
            this.sinceMs = scene.network().passedMs();
            scene.cutNode().addObservationListener(_ -> look());
        }

        void look() {
            var minority = scene.isMinority();
            var now = scene.network().passedMs() - sinceMs;

            backAt = firstMoment(backAt, lostAt >= 0 && !minority, now);
            lostAt = firstMoment(lostAt, minority, now);
        }
    }

    @AfterAll
    static void printTraces() {
        TRACES.forEach(System.out::println);
    }

    @ParameterizedTest
    @ValueSource(ints = {3, 4, 5, 7})
    void oneLinkLost_nodeOthersReach_isNotDeclaredDead(int size) {
        var rounds = play("oneLink", size, SwimOneLinkLostTest::cutLeader, 0);

        assertThat(rounds).filteredOn(Round::dropped).isEmpty();
    }

    /// The other nodes miss node 1 for less than two periods. The own probe of a second node may fail in that time as well:
    /// then two nodes accuse, and a drop is allowed. The rule promises only that one accuser gives no verdict; how
    /// often two do is recorded, without a limit.
    @ParameterizedTest
    @ValueSource(ints = {3, 4, 5, 7})
    void oneLinkLost_shortSilenceToAll_isNeverDeclaredDeadByOneAccuser(int size) {
        var rounds = play("silence 1.7 s", size, SwimOneLinkLostTest::cutLeader, 1_700);

        assertThat(rounds).filteredOn(Round::droppedAlone).isEmpty();
        assertThat(rounds).filteredOn(Round::gossipedAlone).isEmpty();
    }

    /// Four seconds without a word are longer than the short window: a drop is allowed, but only with a second accuser.
    @ParameterizedTest
    @ValueSource(ints = {3, 4, 5, 7})
    void oneLinkLost_longSilenceToAll_isNeverDeclaredDeadByOneAccuser(int size) {
        var rounds = play("silence 4 s", size, SwimOneLinkLostTest::cutLeader, 4_000);

        assertThat(rounds).filteredOn(Round::droppedAlone).isEmpty();
        assertThat(rounds).filteredOn(Round::gossipedAlone).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(ints = {3, 4, 5, 7})
    void allLinksLost_deadNode_isDeclaredDead(int size) {
        var rounds = play("gone, links lost", size, scene -> scene.loseAllLinks(), 0);

        assertThat(rounds).allMatch(Round::dropped);
    }

    /// Nodes 1 and 2 die at the same moment, and every link to them is lost: each survivor declares both, and nobody else.
    @ParameterizedTest
    @ValueSource(ints = {5, 7})
    void twoNodesDieAtOnce_everySurvivorDeclaresBothAndNobodyElse(int size) {
        var rounds = LongStream.range(0, ROUNDS).mapToObj(seed -> twoDeaths(size, seed)).toList();
        var times = rounds.stream().flatMap(deaths -> deaths.values().stream()).sorted().toList();
        var expected = IntStream.range(0, size)
                                .filter(i -> !DEAD.contains(i))
                                .boxed()
                                .flatMap(survivor -> DEAD.stream().map(dead -> new Death(survivor, dead)))
                                .collect(Collectors.toSet());

        TRACES.add("TRACE two of " + size + " gone, links lost: declared=" + times.size() + "/" + ROUNDS * expected.size()
                           + (times.isEmpty() ? "" : " min=" + times.getFirst() + " median=" + times.get(times.size() / 2) + " max=" + times.getLast()));

        assertThat(rounds).allSatisfy(deaths -> assertThat(deaths.keySet()).isEqualTo(expected));
    }

    /// Node 1 hangs while its links stay open. The transports of the others drop such a silent link after 8 to 13 s and
    /// say LINK_LOST; without that hint the scene does not exist in production. The times count from the hang.
    @ParameterizedTest
    @CsvSource({"3, 8", "4, 8", "5, 8", "7, 8", "3, 13", "4, 13", "5, 13", "7, 13"})
    void linksOpen_hungNode_isDeclaredDead(int size, int hintAfterSeconds) {
        var rounds = play("hung, links lost at " + hintAfterSeconds + " s",
                          size,
                          scene -> hangThenLoseLinks(scene, hintAfterSeconds * 1_000L),
                          0);

        assertThat(rounds).allMatch(round -> round.dropped() && round.declaredAt() <= WATCHED_MS);
    }

    @Test
    void twoNodes_linkLost_shortSilence_isNotDeclaredDead() {
        var rounds = play("silence 4 s", 2, SwimOneLinkLostTest::cutLeader, -4_000);

        assertThat(rounds).filteredOn(Round::dropped).isEmpty();
    }

    @Test
    void twoNodes_linkLost_deadNode_isDeclaredDead() {
        var rounds = play("gone, links lost", 2, scene -> scene.loseAllLinks(), 0);

        assertThat(rounds).allMatch(Round::dropped);
    }

    /// One link of node 0 is gone, the others work: it keeps its majority.
    @ParameterizedTest
    @ValueSource(ints = {3, 4, 5, 7})
    void oneOwnLinkLost_neverLosesTheMajority(int size) {
        var rounds = playOwn("self, one link lost", size, SwimOneLinkLostTest::cutLeader, 0);

        assertThat(rounds).allMatch(round -> round.minorityAt() < 0);
    }

    /// Eight seconds are shorter than any window for FAULTY: the peers were only set aside, and the first step after the
    /// links are back counts all of them again.
    @ParameterizedTest
    @ValueSource(ints = {3, 4, 5, 7})
    void ownLinksHealedAfter8s_majorityIsBackAndNobodyIsSetAside(int size) {
        var lostRounds = LongStream.range(0, ROUNDS).filter(seed -> losesMajorityUntilHealed(size, seed)).count();

        TRACES.add("TRACE self, healed after 8 s size=" + size + " had lost the majority=" + lostRounds + "/" + ROUNDS);
        assertThat(lostRounds).as("control: the majority was lost before the heal").isPositive();
    }

    private static boolean losesMajorityUntilHealed(int size, long seed) {
        var scene = settledScene(size, seed);

        scene.loseOwnLinks();
        scene.network().run(8_000);

        var lost = scene.isMinority();

        scene.healOwnLinks();
        scene.network().run(STEP_MS);
        assertThat(scene.setAside()).as("set aside after the heal, seed %d", seed).isEmpty();

        var watch = new MajorityWatch(scene);

        for (long passed = 0; passed < WATCHED_MS; passed += STEP_MS) {
            watch.look();
            scene.network().run(STEP_MS);
        }

        assertThat(watch.lostAt).as("majority lost after the heal, seed %d", seed).isNegative();
        assertThat(scene.setAside()).as("set aside at the end, seed %d", seed).isEmpty();

        return lost;
    }

    /// Setting a peer aside is no verdict about it: the node has stopped counting a majority and has still told nobody
    /// FAULTY. Every suspicion began after the cut, so no window has ended after [#SUSPECT_MS].
    @ParameterizedTest
    @ValueSource(ints = {3, 4, 5, 7})
    void ownLinksLost_nodeStopsCounting_withoutTellingAnybodyFaulty(int size) {
        for (long seed = 0; seed < ROUNDS; seed++) {
            var scene = settledScene(size, seed);

            scene.loseOwnLinks();
            scene.network().run(SUSPECT_MS);

            assertThat(scene.isMinority()).as("without majority, seed %d", seed).isTrue();
            assertThat(scene.toldFaultyByCutNode()).as("told FAULTY, seed %d", seed).isEmpty();
        }
    }

    /// The links of node 0 are gone and its transport says so: it must find out by itself, nobody can tell it. Later each
    /// peer goes from set aside to FAULTY; no moment of majority may show in between.
    @ParameterizedTest
    @ValueSource(ints = {2, 3, 4, 5, 7})
    void ownLinksLost_nodeCutOff_findsItselfInMinority(int size) {
        var rounds = playOwn("self, links lost", size, Scene::loseOwnLinks, 0);

        assertThat(rounds).allMatch(round -> round.minorityAt() >= 0);
        assertThat(rounds).as("control: every peer became FAULTY").allMatch(round -> round.faultyAt().size() == size - 1);
        assertThat(rounds).as("majority again before a heal").allMatch(round -> round.majorityBackAt() < 0);
    }

    /// Only the SWIM port of node 0 is blocked: its links work and its transport has nothing to say against anybody. Its
    /// own failed probes are one accuser, so it keeps every peer SUSPECT and calls none FAULTY.
    @ParameterizedTest
    @ValueSource(ints = {2, 3, 4, 5, 7})
    void onlySwimBlocked_linksWork_keepsEveryPeerSuspect(int size) {
        var rounds = playOwn("self, only SWIM blocked", size, scene -> scene.network().silence(wire(0)), 0);

        assertThat(rounds).allMatch(OwnRound::allHeldSuspect);
        assertThat(rounds).as("without a hint the node never leaves the majority").allMatch(round -> round.minorityAt() < 0);
    }

    /// The links are open but silent: a real transport drops such a link after 8 to 13 s and only then gives the hint.
    /// The times are recorded for every size; the limit is asserted for 5 nodes below.
    @ParameterizedTest
    @CsvSource({"2, 8", "3, 8", "4, 8", "5, 8", "7, 8", "2, 13", "3, 13", "4, 13", "5, 13", "7, 13"})
    void linksOpenButSilent_lateHint_findsItselfInMinority(int size, int hintAfterSeconds) {
        var rounds = playOwn("self, links silent, hint at " + hintAfterSeconds + " s",
                             size,
                             scene -> scene.network().silence(wire(0)),
                             hintAfterSeconds * 1_000L);

        assertThat(rounds).allMatch(round -> round.minorityAt() >= 0);
        assertThat(rounds).as("majority again before a heal").allMatch(round -> round.majorityBackAt() < 0);
    }

    /// The bound is the time before the two-witness rule (at most 1 s after the hint, temper h1lci4rge2ns) plus 1 s.
    @ParameterizedTest
    @ValueSource(ints = {8, 13})
    void linksOpenButSilent_lateHint_losesMajorityWithin2sOfTheHint(int hintAfterSeconds) {
        var hintAfterMs = hintAfterSeconds * 1_000L;
        var rounds = playOwn("self, bound, links silent, hint at " + hintAfterSeconds + " s",
                             5,
                             scene -> scene.network().silence(wire(0)),
                             hintAfterMs);

        assertThat(rounds).as("ms from the cut until the node counts fewer than a majority")
                          .extracting(OwnRound::minorityAt)
                          .allMatch(at -> at >= hintAfterMs && at <= hintAfterMs + 2_000);
    }

    private record Scene(SwimManualNetwork network, Map<NodeId, SwimProtocol> nodes) {
        void loseOwnLinks() {
            peersOfCutNode().forEach(i -> network.cut(wire(0), wire(i)));
            peersOfCutNode().forEach(i -> SwimManualNetwork.reportLinkLost(nodes.get(id(0)), id(i)));
        }

        void reportAllUnresponsive() {
            peersOfCutNode().forEach(i -> SwimManualNetwork.reportUnresponsive(nodes.get(id(0)), id(i)));
        }

        boolean holdsFaulty(int peer) {
            return "FAULTY".equals(SwimManualNetwork.stateOf(nodes.get(id(0)), id(peer)));
        }

        boolean holdsAllSuspect() {
            return peersOfCutNode().allMatch(i -> "SUSPECT".equals(SwimManualNetwork.stateOf(nodes.get(id(0)), id(i))));
        }

        SwimProtocol cutNode() {
            return nodes.get(id(0));
        }

        /// As the quorum question of a node counts since #4798: a peer it cannot reach itself does not count.
        boolean isMinority() {
            return isLessThanMajority(countedByState().filter(i -> !cutNode().isUnreachableForMe(id(i))));
        }

        boolean isMinorityByFaulty() {
            return isLessThanMajority(countedByState());
        }

        private IntStream countedByState() {
            return peersOfCutNode().filter(i -> !holdsFaulty(i))
                                   .filter(i -> !"ABSENT".equals(SwimManualNetwork.stateOf(cutNode(), id(i))));
        }

        private boolean isLessThanMajority(IntStream countedPeers) {
            return 1 + countedPeers.count() <= nodes.size() / 2;
        }

        List<Integer> setAside() {
            return peersOfCutNode().filter(i -> cutNode().isUnreachableForMe(id(i))).boxed().toList();
        }

        List<Integer> toldFaultyByCutNode() {
            return peersOfCutNode().filter(i -> network.toldBy(wire(0), id(i))
                                                       .stream()
                                                       .anyMatch(update -> update.state() == MemberState.FAULTY))
                                   .boxed()
                                   .toList();
        }

        void healOwnLinks() {
            network.healAll();
            peersOfCutNode().forEach(i -> SwimManualNetwork.reportReconnected(cutNode(), id(i), wire(i)));
            peersOfCutNode().forEach(i -> SwimManualNetwork.reportReconnected(nodes.get(id(i)), id(0), wire(0)));
        }

        IntStream peersOfCutNode() {
            return IntStream.range(1, nodes.size());
        }

        void loseAllLinks() {
            others().forEach(i -> network.cut(wire(1), wire(i)));
            others().forEach(i -> SwimManualNetwork.reportLinkLost(nodes.get(id(i)), id(1)));
        }

        IntStream others() {
            return IntStream.range(0, nodes.size()).filter(i -> i != 1);
        }
    }

    private static void cutLeader(Scene scene) {
        scene.network().cut(wire(0), wire(1));
        SwimManualNetwork.reportLinkLost(scene.nodes().get(id(0)), id(1));
    }

    private static void hangThenLoseLinks(Scene scene, long hintAfterMs) {
        scene.network().hang(wire(1));
        scene.network().run(hintAfterMs);
        scene.loseAllLinks();
    }

    private static List<Round> play(String name, int size, Consumer<Scene> cut, long silenceMs) {
        var rounds = LongStream.range(0, ROUNDS).mapToObj(seed -> round(size, cut, silenceMs, seed)).toList();
        var times = rounds.stream().filter(Round::dropped).map(Round::declaredAt).sorted().toList();

        TRACES.add("TRACE " + name + " size=" + size + " declared=" + times.size() + "/" + ROUNDS
                           + " alone=" + rounds.stream().filter(Round::droppedAlone).count()
                           + (times.isEmpty() ? "" : " min=" + times.getFirst() + " median=" + times.get(times.size() / 2) + " max=" + times.getLast()));

        return rounds;
    }

    private static List<OwnRound> playOwn(String name, int size, Consumer<Scene> cut, long hintAfterMs) {
        var rounds = LongStream.range(0, ROUNDS).mapToObj(seed -> ownRound(size, cut, hintAfterMs, seed)).toList();

        var perPeer = IntStream.range(0, size - 1)
                               .mapToObj(rank -> " faulty" + (rank + 1) + spread(rounds, round -> round.faultyAt(rank)))
                               .collect(Collectors.joining());

        TRACES.add("TRACE " + name + " size=" + size + perPeer
                           + " minority" + spread(rounds, OwnRound::minorityAt)
                           + " minorityByFaulty" + spread(rounds, OwnRound::minorityByFaultyAt)
                           + " isolated" + spread(rounds, OwnRound::isolatedAt));

        return rounds;
    }

    private static String spread(List<OwnRound> rounds, ToLongFunction<OwnRound> moment) {
        var times = rounds.stream().mapToLong(moment).filter(at -> at >= 0).sorted().toArray();

        return "=" + times.length + "/" + ROUNDS
               + (times.length == 0 ? "" : " (" + times[0] + ", " + times[times.length / 2] + ", " + times[times.length - 1] + ")");
    }

    /// `hintAfterMs`: when the transport of node 0 reports every peer as unresponsive (0: never).
    private static OwnRound ownRound(int size, Consumer<Scene> cut, long hintAfterMs, long seed) {
        var scene = settledScene(size, seed);
        var watch = new MajorityWatch(scene);

        cut.accept(scene);

        var faultyAt = new HashMap<Integer, Long>();
        long minorityByFaultyAt = -1;
        long isolatedAt = -1;

        for (long passed = STEP_MS; passed <= OWN_WATCHED_MS; passed += STEP_MS) {
            scene.network().run(STEP_MS);

            if (passed == hintAfterMs) {
                scene.reportAllUnresponsive();
            }

            var now = passed;

            scene.peersOfCutNode().filter(scene::holdsFaulty).forEach(i -> faultyAt.putIfAbsent(i, now));
            watch.look();
            minorityByFaultyAt = firstMoment(minorityByFaultyAt, scene.isMinorityByFaulty(), now);
            isolatedAt = firstMoment(isolatedAt, scene.cutNode().selfIsolatedForTest(), now);
        }

        return new OwnRound(faultyAt.values().stream().sorted().toList(),
                            watch.lostAt,
                            watch.backAt,
                            minorityByFaultyAt,
                            isolatedAt,
                            scene.holdsAllSuspect());
    }

    /// A cluster of `size` that has run long enough for every node to know every other as healthy.
    /// When each survivor first declared each peer dead, counted from the moment both nodes died.
    private static Map<Death, Long> twoDeaths(int size, long seed) {
        var scene = settledScene(size, seed);
        var network = scene.network();
        var since = network.passedMs();
        var deaths = new HashMap<Death, Long>();
        var survivors = IntStream.range(0, size).filter(i -> !DEAD.contains(i)).boxed().toList();

        survivors.forEach(survivor -> scene.nodes().get(id(survivor)).addObservationListener(seen -> {
            if (seen instanceof SwimObservation.FaultyObserved faulty) {
                deaths.putIfAbsent(new Death(survivor, indexOf(faulty.peer(), size)), network.passedMs() - since);
            }
        }));
        DEAD.forEach(dead -> network.silence(wire(dead)));
        survivors.forEach(survivor -> DEAD.forEach(dead -> loseLink(scene, survivor, dead)));
        network.run(WATCHED_MS);

        return deaths;
    }

    private static void loseLink(Scene scene, int observer, int peer) {
        scene.network().cut(wire(observer), wire(peer));
        SwimManualNetwork.reportLinkLost(scene.nodes().get(id(observer)), id(peer));
    }

    private static int indexOf(NodeId node, int size) {
        return IntStream.range(0, size).filter(i -> id(i).equals(node)).findFirst().orElseThrow();
    }

    private static Scene settledScene(int size, long seed) {
        var random = new Random(seed);
        var network = new SwimManualNetwork();
        var scene = new Scene(network, start(network, size, random));

        network.run(2L * size * PERIOD + 2_000 + random.nextInt((int) PERIOD));

        return scene;
    }

    private static long firstMoment(long known, boolean now, long at) {
        return known < 0 && now ? at : known;
    }

    /// `silenceMs`: how long node 1 is cut from everyone; negative: after it the link of node 0 is back as well.
    private static Round round(int size, Consumer<Scene> cut, long silenceMs, long seed) {
        var random = new Random(seed);
        var network = new SwimManualNetwork();
        var scene = new Scene(network, start(network, size, random));
        var declaredAt = new AtomicLong(-1);

        network.run(2L * size * PERIOD + 2_000 + random.nextInt((int) PERIOD));
        var since = network.passedMs();

        scene.nodes().get(id(0)).addObservationListener(seen -> {
            if (seen instanceof SwimObservation.FaultyObserved faulty && faulty.peer().equals(id(1))) {
                declaredAt.compareAndSet(-1, network.passedMs() - since);
            }
        });

        if (silenceMs != 0) {
            scene.others().forEach(i -> network.cut(wire(1), wire(i)));
        }

        cut.accept(scene);

        if (silenceMs != 0) {
            network.run(Math.abs(silenceMs));
            network.healAll();
        }

        if (silenceMs > 0) {
            network.cut(wire(0), wire(1));
        }

        network.run(WATCHED_MS);

        var history = network.historyOf(id(1), since);

        return new Round(declaredAt.get(), accusedAt(history), history);
    }

    /// When node 0 first heard of an accuser other than itself: its own accusation relayed back is none.
    private static long accusedAt(String history) {
        return firstAt(history.lines()
                              .filter(line -> !line.contains(" accused by n000"))
                              .collect(Collectors.joining("\n")),
                       " tells n000 ",
                       " accused by ");
    }

    /// The time of the first line of `history` with both texts, or -1.
    private static long firstAt(String history, String first, String second) {
        return history.lines()
                      .filter(line -> line.contains(first) && line.contains(second))
                      .mapToLong(line -> Long.parseLong(line.substring(1, line.indexOf(' '))))
                      .findFirst()
                      .orElse(-1);
    }

    private static Map<NodeId, SwimProtocol> start(SwimManualNetwork network, int size, Random random) {
        var ports = new HashMap<NodeId, Integer>();
        var nodes = new HashMap<NodeId, SwimProtocol>();

        IntStream.range(0, size).forEach(i -> ports.put(id(i), wire(i)));

        for (int i = 0; i < size; i++) {
            var peers = new HashMap<>(ports);

            peers.remove(id(i));
            nodes.put(id(i), network.node(id(i), wire(i), 1, SUSPECT_MS, random.nextInt(size * (int) PERIOD), peers));
        }

        return nodes;
    }

    /// The node's number on the simulated wire; no socket is ever bound.
    private static int wire(int index) {
        return index + 1;
    }

    private static NodeId id(int index) {
        return new NodeId("n%03d".formatted(index));
    }
}
