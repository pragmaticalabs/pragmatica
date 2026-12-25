// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Set;

import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.SubmitKind;
import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DirectiveReceiptKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeDepartureKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.consensus.NodeId;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.assertj.core.api.Assertions.assertThat;


/// #3374: the slot of a worker declared Dead gets no new goal before the worker's stop bound has passed, and the rows of a departed
/// worker always have a remover. The bound at the defaults is 17 s: core absence 10 s, one ping 1 s, one detector tick 1 s, drain grace 5 s.
class DepartureHoldTest {
    private static final long JUST_BEFORE_THE_BOUND_MS = 16_000L;
    private static final long PAST_THE_BOUND_MS = 6_000L;
    private static final String COMMUNITY = "c1";
    private final NodeId dead = node("worker-1");
    private final NodeId survivor = node("worker-2");
    private final SliceDesiredKey replacement = new SliceDesiredKey(survivor, ORDERS);
    private final SliceObservedKey row = new SliceObservedKey(dead, ORDERS);

    private MbWorld world() {
        return MbWorld.world(CORE_1)
                      .workers(COMMUNITY, 5, Set.of(dead, survivor), dead, survivor)
                      .target(ORDERS, 1, "WORKERS_ONLY")
                      .instance(dead, ORDERS, SliceGoal.ACTIVE, SliceObservedState.ACTIVE, gen(1L), MbWorld.tokenOf(dead))
                      .activate()
                      .announce(COMMUNITY, survivor, survivor, dead);
    }

    /// `ms` pass while the surviving worker's announcements keep flowing, so that it stays placeable.
    private void pass(MbWorld w, long ms) {
        w.h.drain();
        w.evolve(COMMUNITY, survivor, Set.of(survivor), List.of(survivor), ms);
        w.h.drain();
    }

    // Red when: the slot of the dead worker is refilled before its stop bound has passed, or never.
    @Test
    void deadWorker_slotGetsNoGoalBeforeTheStopBound_andOneAfter() {
        var w = world();

        w.h.drain();
        assertThat(w.present(replacement)).as("one instance is wanted and one runs").isFalse();

        w.h.deliver(new ClusterInput.WorkerLeave(dead));
        pass(w, JUST_BEFORE_THE_BOUND_MS);
        assertThat(w.present(replacement)).as("no new goal 16 s after the departure was taken").isFalse();

        pass(w, PAST_THE_BOUND_MS);
        assertThat(w.present(replacement)).as("one new goal once the stop bound has passed").isTrue();
    }

    // Red when: a retirement by another remover, landing after the departure and before C17b, leaves the ACTIVE row without a remover.
    @Test
    void retirementDuringTheHold_leavesNoRow() {
        var w = world();

        w.h.policy = FsmHarness.SettlePolicy.HOLD;
        w.h.deliver(new ClusterInput.WorkerLeave(dead));
        w.h.applyHeld(w.h.submits(SubmitKind.DEPARTURE).getFirst().correlationId());
        w.h.drain();
        List.of(new NodeDepartureKey(dead), new ActivationDirectiveKey(dead), new DirectiveReceiptKey(dead))
            .forEach(w.h::seedRemove);
        w.h.submits(SubmitKind.CLEANUP).forEach(cleanup -> w.h.applyHeld(cleanup.correlationId()));
        w.h.policy = FsmHarness.SettlePolicy.APPLY;
        pass(w, JUST_BEFORE_THE_BOUND_MS + PAST_THE_BOUND_MS);

        assertThat(w.recordOf(dead).isPresent()).as("the id is retired").isFalse();
        assertThat(w.present(row)).as("the row of the retired worker is removed").isFalse();
    }

    // Red when: a row the worker wrote after its record, directive and receipt were removed stays for ever.
    @Test
    void writeAfterTheRetirement_leavesNoRow() {
        var w = world();
        var late = w.stored(row).unwrap();

        w.h.deliver(new ClusterInput.WorkerLeave(dead));
        pass(w, JUST_BEFORE_THE_BOUND_MS + PAST_THE_BOUND_MS);
        assertThat(w.recordOf(dead).isPresent()).as("the id is retired").isFalse();
        assertThat(w.present(row)).as("its row went with it").isFalse();

        w.h.seed(row, late);
        pass(w, PAST_THE_BOUND_MS);
        assertThat(w.present(row)).as("the late row is swept").isFalse();
    }
}
