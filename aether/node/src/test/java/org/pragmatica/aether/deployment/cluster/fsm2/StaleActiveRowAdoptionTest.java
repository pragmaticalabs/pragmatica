// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.EnumSet;
import java.util.Set;

import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.SubmitKind;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureState;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceDesiredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.assertj.core.api.Assertions.assertThat;


/// #4509: the DEPARTURE transaction removes a core's goal and leaves its observed row, so a core that was only thought gone keeps an ACTIVE row
/// with no goal behind it. The core's own answer to the next leader's ping is enough to heal that: the core is joined, so it counts, and the row
/// is adopted. The node side, which loads the slice again for the adopted goal, is `NodeFsmChainTest`.
class StaleActiveRowAdoptionTest {
    private static final Set<NodeId> ALL_CORES = Set.of(CORE_1, CORE_2, CORE_3);
    private static final long TOKEN_3 = 0x3333L;
    private static final SliceDesiredKey GOAL = new SliceDesiredKey(CORE_3, ORDERS);
    private static final SliceObservedKey ROW = new SliceObservedKey(CORE_3, ORDERS);

    /// core-3 has a goal and an ACTIVE row. The leader takes it for gone and only its DEPARTURE transaction commits; the next leader, whose
    /// model is built from the store alone, lists core-3 again and has not heard from it.
    private static MbWorld departedAndListedAgain() {
        var w = MbWorld.world(CORE_1, CORE_2, CORE_3);

        admitWithInstance(w, CORE_1, 0x1111L);
        admitWithInstance(w, CORE_2, 0x2222L);
        admitWithInstance(w, CORE_3, TOKEN_3);
        w.target(ORDERS, 3, "CORE_ONLY")
         .seams(s -> s.withCoreView(Option.some(ALL_CORES)))
         .activate()
         .refreshSeams(s -> s.withCoreView(Option.some(Set.of(CORE_1, CORE_2))));

        var row = w.stored(ROW);

        w.h.loseKinds = EnumSet.complementOf(EnumSet.of(SubmitKind.DEPARTURE));
        w.h.deliver(new ClusterInput.NodeRemoved(CORE_3));
        w.h.deliver(new ClusterInput.Deactivate());
        w.h.loseKinds = Set.of();
        assertThat(w.recordOf(CORE_3).map(NodeDepartureValue::state)).isEqualTo(Option.some(DepartureState.DEPARTED));
        w.h.commitLeader(FsmHarness.SELF, 2L);
        w.seams(s -> s.withCoreView(Option.some(ALL_CORES))).activate();
        assertThat(w.h.isActive()).isTrue();
        assertThat(w.present(GOAL)).as("precondition: the departure removed the goal").isFalse();
        assertThat(w.stored(ROW)).as("precondition: and left the ACTIVE row").isEqualTo(row);
        assertThat(row.isPresent()).isTrue();
        w.h.clearLog();

        return w;
    }

    private static void admitWithInstance(MbWorld w, NodeId node, long token) {
        w.admit(node, token);
        w.directive(node,
                    ActivationDirectiveValue.core())
         .instance(node,
                   ORDERS,
                   SliceGoal.ACTIVE,
                   SliceObservedState.ACTIVE,
                   gen(1),
                   token);
    }

    private static long strays(MbWorld w, String action) {
        return w.h.metricTotal("aether_deployment_fsm_stray_total", tags -> action.equals(tags.get("action")));
    }

    // Red when: the answer of the core does not make it count, so its row stays ACTIVE with no goal; or the row is condemned; or the goal is
    // written at another generation than the row's.
    @Test
    void answerOfTheCore_adoptsTheRowThatTheDepartureLeft() {
        var w = departedAndListedAgain();
        var row = w.stored(ROW);

        w.h.deliver(new ClusterInput.CoreAnswered(CORE_3, TOKEN_3, w.h.model().incarnation(), w.h.seams));

        var goal = w.stored(GOAL).map(SliceDesiredValue.class::cast);

        assertThat(goal.map(SliceDesiredValue::goal)).as("the goal is back with no time elapsed").isEqualTo(Option.some(SliceGoal.ACTIVE));
        assertThat(goal.map(SliceDesiredValue::generation)).as("at the row's own generation").isEqualTo(Option.some(gen(1)));
        assertThat(w.stored(ROW)).as("the row is the node's to write").isEqualTo(row);
        assertThat(strays(w, "adopt")).as("adopted").isPositive();
        assertThat(strays(w, "condemn")).as("never condemned").isZero();
    }

    // Red when: something other than the core's answer adopts the row, so the test above does not show what the answer does.
    @Test
    void withoutTheAnswer_theRowKeepsNoGoal() {
        var w = departedAndListedAgain();

        w.h.advance(60_000L);
        assertThat(w.present(GOAL)).as("no goal after 60 s without an answer").isFalse();
        assertThat(w.present(ROW)).as("and the ACTIVE row is still there").isTrue();
    }
}
