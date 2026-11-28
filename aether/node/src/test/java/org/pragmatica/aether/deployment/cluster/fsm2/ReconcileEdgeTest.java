// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import org.pragmatica.consensus.NodeId;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;

/// #3884: an [Edge] exists only for a transition that happened. Each factory returns an Edge only when the set before and the set after differ at the
/// node; the pass that follows an unchanged set requests nothing.
class ReconcileEdgeTest {
    private static final NodeId NODE = node("edge-node-40");

    private static PSet<NodeId> setOf(ClusterModel m, NodeId... nodes) {
        var set = PSet.<NodeId> empty(m.scans);

        for (var n : nodes) {
            set = set.add(n);
        }

        return set;
    }

    private static PMap<NodeId, String> mapOf(ClusterModel m, NodeId... nodes) {
        var map = PMap.<NodeId, String> empty(m.scans);

        for (var n : nodes) {
            map = map.put(n, "v");
        }

        return map;
    }

    // Red when: Edge.left returns an Edge for a set that did not change.
    @Test
    void left_isAnEdgeOnlyWhenTheNodeLeftTheSet() {
        var m = MbWorld.world(CORE_1).activate().h.model();

        assertThat(Edge.left(setOf(m, NODE), setOf(m), NODE).isPresent()).as("present, then absent: left").isTrue();
        assertThat(Edge.left(setOf(m, NODE), setOf(m, NODE), NODE).isPresent()).as("present, still present: no edge").isFalse();
        assertThat(Edge.left(setOf(m), setOf(m), NODE).isPresent()).as("absent, still absent: no edge").isFalse();
        assertThat(Edge.left(setOf(m), setOf(m, NODE), NODE).isPresent()).as("absent, then present: the other direction, no edge").isFalse();
    }

    // Red when: Edge.entered returns an Edge for a map that did not change.
    @Test
    void entered_isAnEdgeOnlyWhenTheNodeEnteredTheMap() {
        var m = MbWorld.world(CORE_1).activate().h.model();

        assertThat(Edge.entered(mapOf(m), mapOf(m, NODE), NODE).isPresent()).as("absent, then present: entered").isTrue();
        assertThat(Edge.entered(mapOf(m, NODE), mapOf(m, NODE), NODE).isPresent()).as("present, still present: no edge").isFalse();
        assertThat(Edge.entered(mapOf(m), mapOf(m), NODE).isPresent()).as("absent, still absent: no edge").isFalse();
        assertThat(Edge.entered(mapOf(m, NODE), mapOf(m), NODE).isPresent()).as("present, then absent: the other direction, no edge").isFalse();
    }

    // Red when: Joins.markJoined requests a pass for a join that did not move the node out of `departed` (the Edge it holds is not checked
    // against the set), so a pass re-evaluating an in-flight join queues its own successor.
    @Test
    void aPassReEvaluatingAJoinInFlight_queuesNoSuccessor() {
        var core = node("inflight-core-41");
        var w = MbWorld.world(CORE_1, CORE_2, CORE_3).activate();

        w.h.step(new ClusterInput.NodeJoined(core, w.admit(core, 0x4141L)));

        assertThat(Directory.directiveInFlight(w.h.model(), core)).as("precondition: the core's directive is in flight, so its join is pending")
                                                                  .isTrue();
        assertThat(w.h.model().pendingJoins.containsKey(core)).as("precondition: the join is pending").isTrue();

        var before = w.h.effects(ClusterEffect.Enqueue.class)
                        .stream()
                        .filter(enqueue -> enqueue.input() instanceof ClusterInput.Reconcile)
                        .count();

        assertThatCode(() -> w.h.step(new ClusterInput.Reconcile())).doesNotThrowAnyException();
        assertThat(w.h.effects(ClusterEffect.Enqueue.class)
                    .stream()
                    .filter(enqueue -> enqueue.input() instanceof ClusterInput.Reconcile)
                    .count() - before).as("the pass re-evaluated the pending join and queued no pass of its own").isZero();
    }
}
