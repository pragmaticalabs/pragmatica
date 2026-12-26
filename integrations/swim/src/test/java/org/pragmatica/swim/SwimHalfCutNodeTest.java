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
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;

import static org.assertj.core.api.Assertions.assertThat;

/// #4798: node 0 of 20 loses its links to all others but node 1, for five minutes, and nobody dies. Whether the others keep
/// it, and it them, hangs on answers through the single relay and on refutations that come back through it. The test records
/// the wrong verdicts in both directions without a limit; it promises only that the nodes with whole links stay out of it.
/// The counts vary from run to run although the seeds are fixed: they fix the start times only, while the protocol shuffles
/// the relays of its indirect probes with a random source of its own.
class SwimHalfCutNodeTest {
    private static final long PERIOD = SwimManualNetwork.PERIOD_MS;
    private static final int SIZE = 20;
    private static final int RELAY = 1;
    private static final int ROUNDS = 5;
    private static final long CUT_MS = 300 * PERIOD;

    private record Verdict(int observer, int peer, long atMs) {}

    private record Round(long seed, List<Verdict> verdicts, List<String> firstOfEachSide) {
        List<Verdict> matching(Predicate<Verdict> which) {
            return verdicts.stream().filter(which).toList();
        }
    }

    @Test
    void linkedToOneNodeOnly_forFiveMinutes_recordsWrongVerdicts() {
        var rounds = LongStream.range(0, ROUNDS).mapToObj(SwimHalfCutNodeTest::round).toList();

        rounds.forEach(SwimHalfCutNodeTest::print);

        assertThat(rounds).allSatisfy(round -> assertThat(round.matching(SwimHalfCutNodeTest::isAmongLinkedNodes)).isEmpty());
    }

    private static void print(Round round) {
        System.out.println("TRACE half-cut seed " + round.seed()
                           + ": others about node 0 " + round.matching(verdict -> verdict.peer() == 0)
                           + "; node 0 about others " + round.matching(verdict -> verdict.observer() == 0)
                           + "; among the others " + round.matching(SwimHalfCutNodeTest::isAmongLinkedNodes));
        round.firstOfEachSide().forEach(System.out::println);
    }

    private static boolean isAmongLinkedNodes(Verdict verdict) {
        return verdict.observer() != 0 && verdict.peer() != 0;
    }

    private static Round round(long seed) {
        var random = new Random(seed);
        var network = new SwimManualNetwork();
        var nodes = start(network, random);
        var verdicts = new ArrayList<Verdict>();

        network.run(2L * SIZE * PERIOD + 2_000 + random.nextInt((int) PERIOD));
        var since = network.passedMs();

        nodes.forEach((observer, node) -> node.addObservationListener(seen -> {
            if (seen instanceof SwimObservation.FaultyObserved faulty) {
                verdicts.add(new Verdict(observer, indexOf(faulty.peer()), network.passedMs() - since));
            }
        }));
        IntStream.range(RELAY + 1, SIZE).forEach(i -> loseLink(network, nodes, i));
        network.run(CUT_MS);

        var firstOfEachSide = verdicts.stream()
                                      .collect(Collectors.toMap(verdict -> verdict.peer() == 0, verdict -> verdict, (first, _) -> first))
                                      .values()
                                      .stream()
                                      .flatMap(verdict -> trace(network, verdict, since))
                                      .toList();

        return new Round(seed, List.copyOf(verdicts), firstOfEachSide);
    }

    /// What the observer heard and held about the peer until its verdict.
    private static Stream<String> trace(SwimManualNetwork network, Verdict verdict, long since) {
        var observer = id(verdict.observer()).id();

        return Stream.concat(Stream.of("TRACE  " + verdict),
                             network.historyOf(id(verdict.peer()), since)
                                    .lines()
                                    .filter(line -> line.contains(" tells " + observer + " ") || line.contains(" " + observer + " holds "))
                                    .takeWhile(line -> Long.parseLong(line.substring(1, line.indexOf(' '))) <= verdict.atMs())
                                    .map(line -> "TRACE    " + line));
    }

    private static void loseLink(SwimManualNetwork network, Map<Integer, SwimProtocol> nodes, int peer) {
        network.cut(wire(0), wire(peer));
        SwimManualNetwork.reportLinkLost(nodes.get(0), id(peer));
        SwimManualNetwork.reportLinkLost(nodes.get(peer), id(0));
    }

    private static Map<Integer, SwimProtocol> start(SwimManualNetwork network, Random random) {
        var ports = new HashMap<NodeId, Integer>();
        var nodes = new HashMap<Integer, SwimProtocol>();

        IntStream.range(0, SIZE).forEach(i -> ports.put(id(i), wire(i)));

        for (int i = 0; i < SIZE; i++) {
            var peers = new HashMap<>(ports);

            peers.remove(id(i));
            nodes.put(i, network.node(id(i), wire(i), 1, 10 * PERIOD, random.nextInt(SIZE * (int) PERIOD), peers));
        }

        return nodes;
    }

    private static int indexOf(NodeId node) {
        return IntStream.range(0, SIZE).filter(i -> id(i).equals(node)).findFirst().orElseThrow();
    }

    private static int wire(int index) {
        return index + 1;
    }

    private static NodeId id(int index) {
        return new NodeId("n%03d".formatted(index));
    }
}
