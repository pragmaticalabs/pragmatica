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
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.pragmatica.consensus.NodeId;

import static org.assertj.core.api.Assertions.assertThat;

/// #4798: node 0 loses its link to node 1 and its transport says so. Whether node 1 is dead takes a second node whose own
/// probe failed. Each scene is played with 30 seeds: the phases of the nodes and the moment of the cut differ.
class SwimOneLinkLostTest {
    /// Printed at the end: the ticket keeps only the tail of the log.
    private static final List<String> TRACES = new ArrayList<>();
    private static final long PERIOD = SwimManualNetwork.PERIOD_MS;
    private static final long SUSPECT_MS = 10 * PERIOD;
    private static final int BASE_PORT = 9000;
    private static final int ROUNDS = 30;
    private static final long WATCHED_MS = 60 * PERIOD;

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

    /// The other nodes miss node 1 for less than two periods: one relayed probe may fail, no node completes an own cycle twice.
    @ParameterizedTest
    @ValueSource(ints = {3, 4, 5, 7})
    void oneLinkLost_shortSilenceToAll_isNotDeclaredDead(int size) {
        var rounds = play("silence 1.7 s", size, SwimOneLinkLostTest::cutLeader, 1_700);

        assertThat(rounds).filteredOn(Round::droppedAlone).isEmpty();
        assertThat(rounds).filteredOn(Round::gossipedAlone).isEmpty();
        assertThat(rounds).filteredOn(Round::dropped).isEmpty();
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

    @ParameterizedTest
    @ValueSource(ints = {3, 4, 5, 7})
    void linksOpen_hungNode_isDeclaredDead(int size) {
        var rounds = play("gone, links open", size, scene -> scene.network().hang(BASE_PORT + 1), 0);

        assertThat(rounds).allMatch(Round::dropped);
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

    private record Scene(SwimManualNetwork network, Map<NodeId, SwimProtocol> nodes) {
        void loseAllLinks() {
            others().forEach(i -> network.cut(BASE_PORT + 1, BASE_PORT + i));
            others().forEach(i -> SwimManualNetwork.reportLinkLost(nodes.get(id(i)), id(1)));
        }

        IntStream others() {
            return IntStream.range(0, nodes.size()).filter(i -> i != 1);
        }
    }

    private static void cutLeader(Scene scene) {
        scene.network().cut(BASE_PORT, BASE_PORT + 1);
        SwimManualNetwork.reportLinkLost(scene.nodes().get(id(0)), id(1));
    }

    private static List<Round> play(String name, int size, Consumer<Scene> cut, long silenceMs) {
        var rounds = LongStream.range(0, ROUNDS).mapToObj(seed -> round(size, cut, silenceMs, seed)).toList();
        var times = rounds.stream().filter(Round::dropped).map(Round::declaredAt).sorted().toList();

        TRACES.add("TRACE " + name + " size=" + size + " declared=" + times.size() + "/" + ROUNDS
                           + " alone=" + rounds.stream().filter(Round::droppedAlone).count()
                           + (times.isEmpty() ? "" : " min=" + times.getFirst() + " median=" + times.get(times.size() / 2) + " max=" + times.getLast()));

        return rounds;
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
            scene.others().forEach(i -> network.cut(BASE_PORT + 1, BASE_PORT + i));
        }

        cut.accept(scene);

        if (silenceMs != 0) {
            network.run(Math.abs(silenceMs));
            network.healAll();
        }

        if (silenceMs > 0) {
            network.cut(BASE_PORT, BASE_PORT + 1);
        }

        network.run(WATCHED_MS);

        var history = network.historyOf(id(1), since);

        return new Round(declaredAt.get(), firstAt(history, " tells n000 ", " SUSPECT"), history);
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

        IntStream.range(0, size).forEach(i -> ports.put(id(i), BASE_PORT + i));

        for (int i = 0; i < size; i++) {
            var peers = new HashMap<>(ports);

            peers.remove(id(i));
            nodes.put(id(i), network.node(id(i), BASE_PORT + i, 1, SUSPECT_MS, random.nextInt(size * (int) PERIOD), peers));
        }

        return nodes;
    }

    private static NodeId id(int index) {
        return new NodeId("n%03d".formatted(index));
    }
}
