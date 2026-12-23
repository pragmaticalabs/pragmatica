// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.Set;

import org.pragmatica.aether.deployment.cluster.DeploymentAtomicity;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.Settlement;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.SubmitKind;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceDesiredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.LcSupport.*;
import static org.assertj.core.api.Assertions.assertThat;


/// An undeploy whose UNLOADED goal lands late must not take down the slice of the redeploy that followed it, within one leader term and
/// across a leader change. Mechanism: goals are `LeaderTransaction`s fenced by the committed leader and by the goal they replace, and a
/// decision counts the goal still in flight (`ClusterModel.effectiveGoal`), so "already as wanted" is never concluded over an unload that
/// has not landed. One core, so a replacement on another node cannot hide a lost slice.
class HeldUnloadRedeployTest {
    private static final String APP = "org.example:app:1.0.0";
    private static final long TICK_SECONDS = Timing.DEFAULT.tick() / 1_000L;
    private static final int ROUNDS = 10;

    private static final AppBlueprintValue DEPLOYED = blueprint(APP, false, "attempt-1", slice(ORDERS, 1, 1, Set.of()));

    private static final AppBlueprintValue REDEPLOYED = blueprint(APP, false, "attempt-2", slice(ORDERS, 1, 1, Set.of()));

    private final FsmHarness h = leader(DeploymentAtomicity.ALL_OR_NOTHING, 0.5, CORE_1).activate();
    private final NodeSim node = node(h, CORE_1, 11);

    @Test
    void heldUnload_commitsAfterTheRedeploy_theSliceEndsActive() {
        deployAndSettle();
        var unload = undeployHoldingTheUnload();

        publish(h, REDEPLOYED);
        release(unload);
        assertStaysActive();
    }

    @Test
    void heldUnload_leaderChangesAfterTheRedeploy_theUnloadIsRefusedAndTheSliceStaysActive() {
        deployAndSettle();
        var unload = undeployHoldingTheUnload();

        publish(h, REDEPLOYED);
        changeLeader();
        assertThat(release(unload)).as("the deposed leader's unload").isInstanceOf(Settlement.Refused.class);
        assertThat(goal()).as("never unloaded").isEqualTo(Option.some(SliceGoal.ACTIVE));
        assertStaysActive();
    }

    @Test
    void heldUnload_leaderChangesBeforeTheRedeploy_theUnloadIsRefusedAndTheSliceEndsActive() {
        deployAndSettle();
        var unload = undeployHoldingTheUnload();

        changeLeader();
        publish(h, REDEPLOYED);
        assertThat(release(unload)).as("the deposed leader's unload").isInstanceOf(Settlement.Refused.class);
        assertStaysActive();
    }

    @Test
    void committedUnload_redeployWhileTheNodeIsUnloading_theSliceEndsActive() {
        deployAndSettle();
        undeploy();
        assertThat(goal()).as("control: the unload is committed").isEqualTo(Option.some(SliceGoal.UNLOADED));
        node.writes(ORDERS, SliceObservedState.UNLOADING);
        h.drain();
        publish(h, REDEPLOYED);
        assertStaysActive();
    }

    @Test
    void committedUnload_leaderChangesBeforeTheRedeploy_theSliceEndsActive() {
        deployAndSettle();
        undeploy();
        assertThat(goal()).as("control: the unload is committed").isEqualTo(Option.some(SliceGoal.UNLOADED));
        node.writes(ORDERS, SliceObservedState.UNLOADING);
        h.drain();
        changeLeader();
        publish(h, REDEPLOYED);
        assertStaysActive();
    }

    private void deployAndSettle() {
        publish(h, DEPLOYED);
        converge(ROUNDS);
        assertActive("control: deployed");
    }

    private void undeploy() {
        h.seedRemove(new AppBlueprintKey(blueprintId(APP)));
        h.drain();
        assertThat(h.store.get(new SliceTargetKey(ORDERS.base()))).as("control: the target is gone")
                  .isEqualTo(Option.none());
    }

    /// Only the goal write is held: the target removal commits, and everything after the undeploy is applied as usual.
    private ClusterEffect.Submit undeployHoldingTheUnload() {
        h.holdKinds = Set.of(SubmitKind.GOALS);
        undeploy();
        h.holdKinds = Set.of();
        assertThat(h.held.values()).as("control: one held goal write").hasSize(1);
        var unload = h.held.values().iterator().next();

        assertThat(unload.transaction().mutations()).as("control: it unloads the slice")
                  .anySatisfy(mutation -> assertThat(mutation.replacement()
                                                             .map(SliceDesiredValue.class::cast)
                                                             .map(SliceDesiredValue::goal)).isEqualTo(Option.some(SliceGoal.UNLOADED)));
        assertThat(goal()).as("control: the unload has not landed").isEqualTo(Option.some(SliceGoal.ACTIVE));

        return unload;
    }

    private Settlement release(ClusterEffect.Submit submit) {
        var verdict = h.applyHeld(submit.correlationId());

        h.settleHeld(submit, verdict);

        return verdict;
    }

    private void changeLeader() {
        h.deliver(new ClusterInput.Deactivate());
        h.commitLeader(CORE_1, 2L);
        h.commitLeader(FsmHarness.SELF, 3L);
        h.drain();
        h.activate();
    }

    private void converge(int rounds) {
        for (var round = 0; round < rounds; round++) {
            node.follows(ORDERS);
            h.drain();
            h.advanceBySeconds(TICK_SECONDS);
        }
    }

    /// Converged, and still so after as many rounds again: a late unload has no second chance.
    private void assertStaysActive() {
        converge(ROUNDS);
        assertActive("converged");
        converge(ROUNDS);
        assertActive("stable");
    }

    private void assertActive(String when) {
        assertThat(goal()).as(when + ": goal").isEqualTo(Option.some(SliceGoal.ACTIVE));
        assertThat(h.store.get(new SliceObservedKey(CORE_1, ORDERS))
                          .map(SliceObservedValue.class::cast)
                          .map(SliceObservedValue::state)).as(when + ": observed")
                  .isEqualTo(Option.some(SliceObservedState.ACTIVE));
    }

    private Option<SliceGoal> goal() {
        return h.store.get(new SliceDesiredKey(CORE_1, ORDERS))
                      .map(SliceDesiredValue.class::cast)
                      .map(SliceDesiredValue::goal);
    }
}
