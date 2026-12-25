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

import java.util.List;
import java.util.function.IntPredicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;

import static org.assertj.core.api.Assertions.assertThat;

/// #4713: after a heal, nodes that hold each other FAULTY meet again by a probe, also when no node holds both ends of
/// such a pair ALIVE. With such a node its relay (#4643) is enough; [SwimIncarnationRelayTest] covers that. Every
/// verdict here is SWIM's own: links are cut, time passes, suspicion runs out.
///
/// [#REJOIN_MS] is far below the FAULTY residency (three suspect timeouts), so the sweep of FAULTY members takes no part.
class SwimHealWithoutRelayTest {
    private static final int SIZE = 5;
    private static final long INCARNATION = 100;
    private static final long SUSPECT_MS = 5_000;
    /// Fifteen probe rounds: each node probes each of its four peers at least three times.
    private static final long REJOIN_MS = 15 * SwimManualNetwork.PERIOD_MS;
    private static final long VERDICT_LIMIT_MS = 4 * SUSPECT_MS;

    /// Both halves keep a live peer, so no node is latched self-isolated and none pings across by itself.
    @Test
    void twoHalves_everyPairAcrossFaulty_rejoinWhenTheirLinksAreUp() {
        var cluster = Cluster.cluster();

        cluster.cutUntilFaulty(SwimHealWithoutRelayTest::isAcrossHalves);
        cluster.heal();
        cluster.reportLinksUp(SwimHealWithoutRelayTest::isAcrossHalves);
        cluster.network().run(REJOIN_MS);

        assertThat(cluster.pairsNotAlive()).as("pairs that do not count each other %d ms after the heal", REJOIN_MS).isEmpty();
    }

    /// Every node is latched and pings one peer per round. Pairs that meet first end their own isolation, so the cluster
    /// can settle in groups that hold each other FAULTY. Which node pings whom first depends on the moment of the heal,
    /// so one whole rotation of the isolation ping is covered. No link event: the end of the isolation is on its own here.
    @Test
    void allLinksCut_healedAtOnce_rejoinWhateverTheMomentOfTheHeal() {
        var stuck = IntStream.range(0, 2 * (SIZE - 1))
                             .mapToLong(step -> step * SwimManualNetwork.PERIOD_MS / 2)
                             .mapToObj(SwimHealWithoutRelayTest::pairsNotAliveAfterFullCut)
                             .filter(result -> !result.endsWith("[]"))
                             .toList();

        assertThat(stuck).as("heal moments after which pairs do not count each other").isEmpty();
    }

    /// Control: the same cut, heal and rounds, with one node cut off. The other four hold each other ALIVE and relay.
    @Test
    void oneNodeCutOff_rejoinsInTheSameRounds() {
        var cluster = Cluster.cluster();

        cluster.cutUntilFaulty(SwimHealWithoutRelayTest::isWithFirstNode);
        cluster.heal();
        cluster.network().run(REJOIN_MS);

        assertThat(cluster.pairsNotAlive()).isEmpty();
    }

    private static String pairsNotAliveAfterFullCut(long extraMs) {
        var cluster = Cluster.cluster();

        cluster.cutUntilFaulty(_ -> true);
        cluster.network().run(extraMs);
        cluster.heal();
        cluster.network().run(REJOIN_MS);

        return "+" + extraMs + " ms: " + cluster.pairsNotAlive();
    }

    /// Nodes 0 and 1 against nodes 2, 3 and 4.
    private static boolean isAcrossHalves(int pair) {
        return observerOf(pair) < 2 != peerOf(pair) < 2;
    }

    private static boolean isWithFirstNode(int pair) {
        return observerOf(pair) == 0 || peerOf(pair) == 0;
    }

    private static int observerOf(int pair) {
        return pair / SIZE;
    }

    private static int peerOf(int pair) {
        return pair % SIZE;
    }

    /// Ordered pairs (observer, peer) of two different nodes, encoded as one number.
    private static IntStream pairs() {
        return IntStream.range(0, SIZE * SIZE)
                        .filter(pair -> observerOf(pair) != peerOf(pair));
    }

    private static NodeId idOf(int node) {
        return new NodeId("node-" + (node + 1));
    }

    /// The node's address on the in-memory wire; no socket is opened.
    private static int wireOf(int node) {
        return node + 1;
    }

    private record Cluster(SwimManualNetwork network, List<SwimProtocol> nodes) {
        static Cluster cluster() {
            var network = new SwimManualNetwork();
            var nodes = IntStream.range(0, SIZE)
                                 .mapToObj(node -> startNode(network, node))
                                 .toList();
            var cluster = new Cluster(network, nodes);

            network.run(REJOIN_MS);
            assertThat(cluster.pairsNotAlive()).as("precondition: all nodes know each other").isEmpty();

            return cluster;
        }

        private static SwimProtocol startNode(SwimManualNetwork network, int node) {
            var peers = IntStream.range(0, SIZE)
                                 .filter(peer -> peer != node)
                                 .boxed()
                                 .collect(Collectors.toMap(SwimHealWithoutRelayTest::idOf, SwimHealWithoutRelayTest::wireOf));

            return network.node(idOf(node), wireOf(node), INCARNATION, SUSPECT_MS, node * 20L, peers);
        }

        void cutUntilFaulty(IntPredicate isCut) {
            pairs().filter(isCut).forEach(pair -> network.cut(wireOf(observerOf(pair)), wireOf(peerOf(pair))));
            pairs().filter(isCut)
                   .forEach(pair -> SwimManualNetwork.reportLinkLost(nodes.get(observerOf(pair)), idOf(peerOf(pair))));

            var limit = network.passedMs() + VERDICT_LIMIT_MS;

            while (!cutPairsFaulty(isCut) && network.passedMs() < limit) {
                network.run(SwimManualNetwork.PERIOD_MS / 2);
            }

            assertThat(pairs().filter(isCut).mapToObj(this::stateOf)).as("precondition: each cut pair is held FAULTY").containsOnly("FAULTY");
            assertThat(pairs().filter(isCut.negate()).mapToObj(this::stateOf)).as("precondition: no other pair is affected")
                                                                              .allMatch("ALIVE"::equals);
        }

        void heal() {
            network.healAll();
        }

        void reportLinksUp(IntPredicate isUp) {
            pairs().filter(isUp)
                   .forEach(pair -> SwimManualNetwork.reportReconnected(nodes.get(observerOf(pair)),
                                                                        idOf(peerOf(pair)),
                                                                        wireOf(peerOf(pair))));
        }

        List<String> pairsNotAlive() {
            return pairs().filter(pair -> !"ALIVE".equals(stateOf(pair)))
                          .mapToObj(this::describe)
                          .toList();
        }

        private boolean cutPairsFaulty(IntPredicate isCut) {
            return pairs().filter(isCut)
                          .mapToObj(this::stateOf)
                          .allMatch("FAULTY"::equals);
        }

        private String stateOf(int pair) {
            return SwimManualNetwork.stateOf(nodes.get(observerOf(pair)), idOf(peerOf(pair)));
        }

        private String describe(int pair) {
            return idOf(observerOf(pair)).id() + " holds " + idOf(peerOf(pair)).id() + " " + stateOf(pair);
        }
    }
}
