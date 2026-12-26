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

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;

import static org.assertj.core.api.Assertions.assertThat;

/// #4761 trace: a node is cut off briefly, some peers suspect it, the links are whole again. It must hear of the suspicion
/// and refute it (raise its incarnation), and no node may declare it dead. Production ratio: period 1, suspicion window 10.
class SwimSuspectIsToldTest {
    private static final long SUSPECT_MS = 10 * SwimManualNetwork.PERIOD_MS;
    private static final long CUT_MS = 5 * SwimManualNetwork.PERIOD_MS / 2;
    private static final int BASE_PORT = 9000;

    private record Round(long seed, boolean suspected, boolean told, long raisedBy, boolean dead, long departures, String history) {}

    @Test
    void brieflyCutNode_hearsOfItsSuspicion_of3() {
        brieflyCutNodeHearsOfItsSuspicion(3, 30);
    }

    @Test
    void brieflyCutNode_hearsOfItsSuspicion_of5() {
        brieflyCutNodeHearsOfItsSuspicion(5, 30);
    }

    @Test
    void brieflyCutNode_hearsOfItsSuspicion_of20() {
        brieflyCutNodeHearsOfItsSuspicion(20, 40);
    }

    @Test
    void brieflyCutNode_hearsOfItsSuspicion_of50() {
        brieflyCutNodeHearsOfItsSuspicion(50, 6);
    }

    @Test
    void oneLinkCut_suspectHearsOfItsSuspicion_of3() {
        oneLinkCutSuspectHearsOfItsSuspicion(3);
    }

    @Test
    void oneLinkCut_suspectHearsOfItsSuspicion_of5() {
        oneLinkCutSuspectHearsOfItsSuspicion(5);
    }

    /// The Ember scene of #4761: one peer loses its link to the node and suspects it on the transport's word; every other
    /// link is whole, so the others can tell the suspect what that peer tells them.
    private static void oneLinkCutSuspectHearsOfItsSuspicion(int size) {
        var untold = new ArrayList<String>();
        var rounds = 30;

        for (int seed = 0; seed < rounds; seed++) {
            var random = new Random(seed);
            var network = new SwimManualNetwork();
            var nodes = start(network, size, random);
            var suspect = nodes.get(id(1));

            network.run(2L * size * SwimManualNetwork.PERIOD_MS + 2_000 + random.nextInt((int) SwimManualNetwork.PERIOD_MS));

            var before = suspect.selfIncarnation();
            var since = network.passedMs();

            network.cut(BASE_PORT, BASE_PORT + 1);
            SwimManualNetwork.reportLinkLost(nodes.get(id(0)), id(1));
            network.run(17 * SwimManualNetwork.PERIOD_MS);

            var history = network.historyOf(id(1), since);

            assertThat(history).as("scene, seed " + seed).contains("-> SUSPECT");

            if (suspect.selfIncarnation() == before) {
                untold.add("seed=" + seed + "\n" + head(history));
            }
        }

        System.out.println("TRACE oneLink size=" + size + " rounds=" + rounds + " unraised=" + untold.size());
        untold.stream().limit(1).forEach(round -> System.out.println("TRACE oneLink size=" + size + " " + round));
        assertThat(untold.size()).as("rounds in which the suspect never raised its incarnation, of " + rounds).isZero();
    }

    private static void brieflyCutNodeHearsOfItsSuspicion(int size, int rounds) {
        var played = new ArrayList<Round>();

        for (int seed = 0; seed < rounds; seed++) {
            played.add(play(size, seed));
        }

        var suspected = played.stream().filter(Round::suspected).toList();
        var untold = suspected.stream().filter(round -> !round.told()).toList();
        var unraised = suspected.stream().filter(round -> round.raisedBy() == 0).toList();
        var dead = suspected.stream().filter(Round::dead).toList();
        var summary = "TRACE size=" + size + " rounds=" + rounds + " suspected=" + suspected.size() + " untold=" + untold.size()
                      + " unraised=" + unraised.size() + " dead=" + dead.size() + " deadUntold="
                      + dead.stream().filter(round -> !round.told()).count()
                      + " roundsWithFaultyEvent=" + suspected.stream().filter(round -> round.departures() > 0).count();

        System.out.println(summary);
        (dead.isEmpty() ? untold : dead).stream().limit(1).forEach(round -> System.out.println("TRACE size=" + size + " seed=" + round.seed() + "\n" + head(round.history())));
        assertThat(suspected).as("scene").isNotEmpty();
        assertThat(untold.size() + dead.size()).as(summary).isZero();
    }

    private static String head(String history) {
        return String.join("\n", history.lines().limit(45).toList());
    }

    private static Round play(int size, long seed) {
        var random = new Random(seed);
        var network = new SwimManualNetwork();
        var nodes = start(network, size, random);
        var victim = random.nextInt(size);
        var departures = new AtomicLong();

        nodes.values().forEach(node -> node.addObservationListener(seen -> {
            if (seen instanceof SwimObservation.FaultyObserved faulty && faulty.peer().equals(id(victim))) {
                departures.incrementAndGet();
            }
        }));
        var protocol = nodes.get(id(victim));

        network.run(2L * size * SwimManualNetwork.PERIOD_MS + 2_000 + random.nextInt((int) SwimManualNetwork.PERIOD_MS));

        var before = protocol.selfIncarnation();
        var since = network.passedMs();

        others(size, victim).forEach(other -> network.cut(BASE_PORT + victim, BASE_PORT + other));
        network.run(CUT_MS);
        network.healAll();
        network.run(4 * SUSPECT_MS);

        var history = network.historyOf(id(victim), since);

        return new Round(seed,
                         history.contains("-> SUSPECT"),
                         history.contains("tells " + id(victim).id() + " SUSPECT") || history.contains("tells " + id(victim).id() + " FAULTY"),
                         protocol.selfIncarnation() - before,
                         history.contains("-> FAULTY"),
                         departures.get(),
                         history);
    }

    private static Map<NodeId, SwimProtocol> start(SwimManualNetwork network, int size, Random random) {
        var ports = new HashMap<NodeId, Integer>();
        var nodes = new HashMap<NodeId, SwimProtocol>();

        for (int i = 0; i < size; i++) {
            ports.put(id(i), BASE_PORT + i);
        }

        for (int i = 0; i < size; i++) {
            var peers = new HashMap<>(Map.copyOf(ports));

            peers.remove(id(i));
            nodes.put(id(i),
                      network.node(id(i), BASE_PORT + i, 1, SUSPECT_MS, random.nextInt(size * (int) SwimManualNetwork.PERIOD_MS), peers));
        }

        return nodes;
    }

    private static List<Integer> others(int size, int victim) {
        return java.util.stream.IntStream.range(0, size).filter(i -> i != victim).boxed().toList();
    }

    private static NodeId id(int index) {
        return new NodeId("n%03d".formatted(index));
    }
}
