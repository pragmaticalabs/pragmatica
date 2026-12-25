// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.node.assembly.MembershipAssembly;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.swim.SwimManualNetwork;
import org.pragmatica.swim.SwimProtocol;

import static org.assertj.core.api.Assertions.assertThat;

/// #4713: two halves of five nodes, every pair across dead in SWIM and in the member records of both ends, count each
/// other again after the heal. No node holds both ends of such a pair alive, so nobody can relay a refutation (#4643,
/// [ReturnedNodeMembershipTest]). Real SWIM protocols on a manual clock and wire; the observations of each node reach
/// its own [MembershipFsm] through the production router.
class HealedHalvesMembershipTest {
    /// Node numbers; a number is also the node's address on the in-memory wire. No socket is opened.
    private static final Set<Integer> LEFT = Set.of(1, 2);
    private static final Set<Integer> RIGHT = Set.of(3, 4, 5);
    private static final long INCARNATION = 100;
    private static final long SUSPECT_MS = 5_000;
    private static final long CUT_LIMIT_MS = 4 * SUSPECT_MS;
    /// Shorter than the residency of a dead SWIM entry (3 x SUSPECT_MS), so the way back is not the sweep.
    private static final long REJOIN_MS = 15 * SwimManualNetwork.PERIOD_MS;

    private final SwimManualNetwork network = new SwimManualNetwork();
    private final Map<Integer, MembershipFsm> records = numbers().collect(Collectors.toMap(Function.identity(), _ -> MembershipFsm.membershipFsm()));
    private final Map<Integer, SwimProtocol> nodes = numbers().collect(Collectors.toMap(Function.identity(), this::startNode));

    private record Pair(int observer, int peer) {
        static Pair pair(int observer, int peer) {
            return new Pair(observer, peer);
        }
    }

    @Test
    void halvesDeadToEachOther_countEachOtherAgainBeforeTheSweep_whenTheirLinksAreUp() {
        network.run(REJOIN_MS);
        assertThat(uncounted()).as("precondition: every node counts every other").isEmpty();

        across().forEach(pair -> network.cut(pair.observer(), pair.peer()));
        across().forEach(pair -> SwimManualNetwork.reportLinkLost(nodes.get(pair.observer()), idOf(pair.peer())));
        runUntilDead();
        assertThat(across().map(this::recordOf)).as("precondition: both ends hold every pair across dead").containsOnly("Dead");
        assertThat(across().map(this::swimStateOf)).as("precondition: SWIM holds every pair across dead").containsOnly("FAULTY");

        network.healAll();
        across().forEach(pair -> SwimManualNetwork.reportReconnected(nodes.get(pair.observer()), idOf(pair.peer()), pair.peer()));
        network.run(REJOIN_MS);

        assertThat(uncounted()).as("pairs that do not count each other %d ms after the heal", REJOIN_MS).isEmpty();
    }

    private void runUntilDead() {
        var limit = network.passedMs() + CUT_LIMIT_MS;

        while (!across().map(this::recordOf).allMatch("Dead"::equals) && network.passedMs() < limit) {
            network.run(SwimManualNetwork.PERIOD_MS / 2);
        }
    }

    private List<String> uncounted() {
        return pairs().filter(pair -> !records.get(pair.observer()).isCountedMember(idOf(pair.peer())))
                      .map(pair -> pair + " record " + recordOf(pair) + ", SWIM " + swimStateOf(pair))
                      .toList();
    }

    private String recordOf(Pair pair) {
        return records.get(pair.observer()).memberStates().get(idOf(pair.peer()));
    }

    private String swimStateOf(Pair pair) {
        return SwimManualNetwork.stateOf(nodes.get(pair.observer()), idOf(pair.peer()));
    }

    private SwimProtocol startNode(int number) {
        var peers = numbers().filter(peer -> peer != number)
                             .collect(Collectors.toMap(HealedHalvesMembershipTest::idOf, Function.identity()));
        var record = records.get(number);

        record.seed(peers.keySet());
        var node = network.node(idOf(number), number, INCARNATION, SUSPECT_MS, number * 20L, peers);

        node.addObservationListener(observation -> MembershipAssembly.routeSwimEdgeToMembershipFsm(observation, record));

        return node;
    }

    private static Stream<Integer> numbers() {
        return IntStream.rangeClosed(1, LEFT.size() + RIGHT.size()).boxed();
    }

    private static Stream<Pair> pairs() {
        return numbers().flatMap(observer -> numbers().filter(peer -> !peer.equals(observer)).map(peer -> Pair.pair(observer, peer)));
    }

    private static Stream<Pair> across() {
        return pairs().filter(pair -> LEFT.contains(pair.observer()) != LEFT.contains(pair.peer()));
    }

    private static NodeId idOf(int number) {
        return new NodeId("core-" + number);
    }
}
