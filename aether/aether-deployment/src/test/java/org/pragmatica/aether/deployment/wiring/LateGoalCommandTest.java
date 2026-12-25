// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.pragmatica.aether.deployment.node.machine.LocalStep;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Generation;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceDesiredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.StaleSubmission;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.BOOT_INCARNATION;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.G1;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.LEADER;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.ORDERS;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.desired;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.desiredKey;

/// #4334: a goal step of the leader that times out and commits late, after newer steps made the slice live, must not touch the live slice.
/// The goal row holds the very value the late step expects, so only the stamp of the submission tells the step is old.
class LateGoalCommandTest {
    private static final AetherKey GOAL = desiredKey(ORDERS);

    private final NodeRig rig = new NodeRig();

    private enum LateStep {
        UNLOAD(Option.some(desired(SliceGoal.UNLOADED))),
        LOAD(Option.some(desired(SliceGoal.LOADED))),
        ACTIVATE(Option.some(new SliceDesiredValue(SliceGoal.ACTIVE, new Generation(G1.viewSequence(), G1.counter() + 1), BOOT_INCARNATION))),
        REMOVE(Option.none());

        private final Option<AetherValue> goal;

        LateStep(Option<? extends AetherValue> goal) {
            this.goal = goal.map(value -> (AetherValue) value);
        }

        private List<KVCommand<AetherKey>> commands() {
            var mutation = new KVCommand.Mutation<AetherKey, AetherValue>(GOAL, Option.some((AetherValue) desired(SliceGoal.ACTIVE)), goal);

            return List.of(new KVCommand.LeaderTransaction<AetherKey, AetherValue>(GOAL, "late-goal", LEADER, List.of(), List.of(mutation)));
        }
    }

    @AfterEach
    void stop() {
        rig.close();
    }

    @ParameterizedTest
    @EnumSource(LateStep.class)
    void aLateGoalStep_leavesTheLiveSliceAlone(LateStep step) {
        rig.permit(ORDERS).enter();
        var late = rig.submissionIds.next();

        makeTheSliceLive();
        var steps = sliceSteps();
        var submissions = rig.cluster.submissions.size();
        var slot = rig.applier.slot();

        var refusal = rig.applier.commitAs(late, step.commands());
        rig.settle();

        assertThat(rig.applier.slot()).as("control: the late step took its slot").isGreaterThan(slot);
        refusal.onSuccess(results -> assertThat(results).as("the late step was applied").isNull())
               .onFailure(cause -> assertThat(cause).isInstanceOf(StaleSubmission.class));
        assertThat(rig.store.get(GOAL)).as("the goal").isEqualTo(Option.some(desired(SliceGoal.ACTIVE)));
        assertThat(rig.stateOf(ORDERS)).as("the observed row").isEqualTo(Option.some(SliceObservedState.ACTIVE));
        assertThat(sliceSteps()).as("what the node did to the live slice").isEqualTo(steps);
        assertThat(rig.cluster.submissions).as("what the node wrote").hasSize(submissions);
    }

    /// Control: the same step under a new id passes its compare-and-set, so nothing but the stamp refused the late one.
    @Test
    void theSameStepUnderANewId_isApplied() {
        rig.permit(ORDERS).enter();
        makeTheSliceLive();

        rig.applier.commitAs(rig.submissionIds.next(), LateStep.UNLOAD.commands()).unwrap();

        rig.awaitState(ORDERS, SliceObservedState.UNLOADED);
    }

    /// The local steps without the config notices: every `settle` of the rig delivers one as its barrier.
    private List<LocalStep> sliceSteps() {
        return rig.localOps.steps()
                           .stream()
                           .filter(step -> step != LocalStep.NOTIFY_CONFIG)
                           .toList();
    }

    private void makeTheSliceLive() {
        var put = new KVCommand.Mutation<AetherKey, AetherValue>(GOAL, Option.none(), Option.some((AetherValue) desired(SliceGoal.ACTIVE)));

        rig.applier.commitAs(rig.submissionIds.next(),
                             List.of(new KVCommand.LeaderTransaction<AetherKey, AetherValue>(GOAL, "goal", LEADER, List.of(), List.of(put))))
                   .unwrap();
        rig.awaitState(ORDERS, SliceObservedState.ACTIVE);
        rig.settle();
    }
}
