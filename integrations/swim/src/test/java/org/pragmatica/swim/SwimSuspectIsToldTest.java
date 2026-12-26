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
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;

import static org.assertj.core.api.Assertions.assertThat;

/// #4797: a node is cut off briefly, some peers suspect it, the links are whole again. It must hear of the suspicion and
/// refute it (raise its incarnation); in the 20-node case no node may declare it dead either, the one-link case does not
/// check that. Period 1 to suspicion window 10 is the production ratio, but the fixed 3 s window after a lost link is
/// 15 periods here and 3 in production, so the one-link case does not cover that window.
/// Simulated time only. 50 and 100 nodes were green in 6 rounds and 1 round; they take minutes, so they are not part of
/// the build.
class SwimSuspectIsToldTest {
    private static final long SUSPECT_MS = 10 * SwimManualNetwork.PERIOD_MS;
    private static final long CUT_MS = 5 * SwimManualNetwork.PERIOD_MS / 2;

    private record Round(long seed, boolean suspected, boolean told, boolean raised, boolean dead) {}

    @Test
    void brieflyCutNode_hearsOfItsSuspicion_of20() {
        brieflyCutNodeHearsOfItsSuspicion(20, 40);
    }

    @Test
    void oneLinkCut_suspectHearsOfItsSuspicion_of3() {
        oneLinkCutSuspectHearsOfItsSuspicion(3);
    }

    /// One peer loses its link to the node and suspects it on the transport's word; every other
    /// link is whole, so the others can tell the suspect what that peer tells them.
    private static void oneLinkCutSuspectHearsOfItsSuspicion(int size) {
        var untold = new ArrayList<Integer>();
        var rounds = 30;

        for (int seed = 0; seed < rounds; seed++) {
            var random = new Random(seed);
            var network = new SwimManualNetwork();
            var nodes = start(network, size, random);
            var suspect = nodes.get(id(1));

            network.run(2L * size * SwimManualNetwork.PERIOD_MS + 2_000 + random.nextInt((int) SwimManualNetwork.PERIOD_MS));

            var before = suspect.selfIncarnation();
            var since = network.passedMs();

            network.cut(wire(0), wire(1));
            SwimManualNetwork.reportLinkLost(nodes.get(id(0)), id(1));
            network.run(17 * SwimManualNetwork.PERIOD_MS);

            var history = network.historyOf(id(1), since);

            assertThat(history).as("scene, seed " + seed).contains("-> SUSPECT");

            if (suspect.selfIncarnation() == before) {
                untold.add(seed);
            }
        }

        assertThat(untold).as("seeds of " + rounds + " in which the suspect never raised its incarnation").isEmpty();
    }

    private static void brieflyCutNodeHearsOfItsSuspicion(int size, int rounds) {
        var played = new ArrayList<Round>();

        for (int seed = 0; seed < rounds; seed++) {
            played.add(play(size, seed));
        }

        var suspected = played.stream().filter(Round::suspected).toList();

        assertThat(suspected).as("scene").isNotEmpty();
        assertThat(suspected).as("suspected, but never told").allMatch(Round::told);
        assertThat(suspected).as("told, but the incarnation was not raised").allMatch(Round::raised);
        assertThat(suspected).as("declared dead by some node").noneMatch(Round::dead);
    }

    private static Round play(int size, long seed) {
        var random = new Random(seed);
        var network = new SwimManualNetwork();
        var nodes = start(network, size, random);
        var victim = random.nextInt(size);
        var protocol = nodes.get(id(victim));

        network.run(2L * size * SwimManualNetwork.PERIOD_MS + 2_000 + random.nextInt((int) SwimManualNetwork.PERIOD_MS));

        var before = protocol.selfIncarnation();
        var since = network.passedMs();

        others(size, victim).forEach(other -> network.cut(wire(victim), wire(other)));
        network.run(CUT_MS);
        network.healAll();
        network.run(4 * SUSPECT_MS);

        var history = network.historyOf(id(victim), since);

        return new Round(seed,
                         history.contains("-> SUSPECT"),
                         history.contains("tells " + id(victim).id() + " SUSPECT") || history.contains("tells " + id(victim).id() + " FAULTY"),
                         protocol.selfIncarnation() > before,
                         history.contains("-> FAULTY"));
    }

    private static Map<NodeId, SwimProtocol> start(SwimManualNetwork network, int size, Random random) {
        var ports = new HashMap<NodeId, Integer>();
        var nodes = new HashMap<NodeId, SwimProtocol>();

        for (int i = 0; i < size; i++) {
            ports.put(id(i), wire(i));
        }

        for (int i = 0; i < size; i++) {
            var peers = new HashMap<>(Map.copyOf(ports));

            peers.remove(id(i));
            nodes.put(id(i),
                      network.node(id(i), wire(i), 1, SUSPECT_MS, random.nextInt(size * (int) SwimManualNetwork.PERIOD_MS), peers));
        }

        return nodes;
    }

    private static List<Integer> others(int size, int victim) {
        return IntStream.range(0, size).filter(i -> i != victim).boxed().toList();
    }

    /// The node's number on the simulated wire; no socket is ever bound.
    private static int wire(int index) {
        return index + 1;
    }

    private static NodeId id(int index) {
        return new NodeId("n%03d".formatted(index));
    }
}
