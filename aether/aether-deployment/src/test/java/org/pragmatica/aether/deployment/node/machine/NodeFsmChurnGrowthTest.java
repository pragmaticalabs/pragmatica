// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.node.machine;

import java.util.Arrays;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.node.machine.NodeHarness.G1;
import static org.pragmatica.aether.deployment.node.machine.NodeHarness.G2;
import static org.pragmatica.aether.deployment.node.machine.NodeHarness.PEER;
import static org.pragmatica.aether.deployment.node.machine.NodeHarness.PEER_TOKEN;


/// #4049: the node's model does not grow under deployment churn. A new version of one slice is deployed and removed [#ROUNDS] times, some
/// rounds failing to load or to activate, with a replica on another node; afterwards every collection of [NodeFsmModel] is empty.
class NodeFsmChurnGrowthTest {
    private static final int ROUNDS = 500;
    private static final long HOUR_MS = 3_600_000L;
    private static final Version PREVIOUS = Version.version("0.9.0").unwrap();
    /// Every collection of the model. A new one must be named here and measured in [#sizes].
    private static final Set<String> COLLECTIONS = Set.of("instances", "replicas", "targets", "routings", "loaded");

    private final NodeHarness h = new NodeHarness();

    @Test
    void churn_leavesEveryCollectionOfTheModelEmpty() {
        h.establish();
        var active = 0;

        for (var round = 0; round < ROUNDS; round++) {
            active += churn(round, Artifact.artifact("org.example:orders:1.0." + round).unwrap());
        }

        assertThat(active).as("the rounds with no fault reached ACTIVE, the others did not").isEqualTo(ROUNDS - ROUNDS / 5);
        assertThat(sizes(h.model)).isEqualTo(COLLECTIONS.stream().collect(Collectors.toMap(name -> name, _ -> 0)));
    }

    @Test
    void everyCollectionOfTheModelIsMeasured() {
        var declared = Arrays.stream(NodeFsmModel.class.getRecordComponents())
                             .filter(component -> Map.class.isAssignableFrom(component.getType()) || Collection.class.isAssignableFrom(component.getType()))
                             .map(component -> component.getName())
                             .collect(Collectors.toSet());

        assertThat(declared).isEqualTo(COLLECTIONS);
        assertThat(sizes(NodeFsmModel.nodeFsmModel()).keySet()).isEqualTo(COLLECTIONS);
    }

    /// One deploy and removal; 1 when the slice reached ACTIVE.
    private int churn(int round, Artifact artifact) {
        h.script.clear();
        switch (round % 10) {
            case 3 -> h.script(LocalStep.LOAD, LocalOutcome.failed(Causes.cause("disk full")));
            case 7 -> h.script(LocalStep.ACTIVATE, LocalOutcome.failed(Causes.cause("no connection")));
            default -> {}
        }

        h.permit(artifact);
        h.feed(new NodeFsmInput.RoutingPut(artifact.base(), PREVIOUS, artifact.version()));
        h.goal(artifact, SliceGoal.LOADED, G1);
        h.goal(artifact, SliceGoal.ACTIVE, G1);
        h.peerRow(PEER, artifact, SliceObservedState.ACTIVE, PEER_TOKEN, PEER_TOKEN);
        h.advance(1_000L);
        var reached = h.state(artifact).filter(state -> state == SliceObservedState.ACTIVE).map(_ -> 1).or(0);

        h.feed(new NodeFsmInput.TargetRemove(artifact.base()));
        h.feed(new NodeFsmInput.RoutingRemove(artifact.base()));
        h.goal(artifact, SliceGoal.UNLOADED, G2);
        h.advance(1_000L);
        h.removeGoal(artifact);
        h.feed(new NodeFsmInput.ObservedRemove(PEER, artifact));
        h.advance(HOUR_MS);
        h.clearEffects();

        return reached;
    }

    private static Map<String, Integer> sizes(NodeFsmModel model) {
        return Map.of("instances", model.instances().size(),
                      "replicas", model.replicas().size(),
                      "targets", model.targets().size(),
                      "routings", model.routings().size(),
                      "loaded", model.loaded().size());
    }
}
