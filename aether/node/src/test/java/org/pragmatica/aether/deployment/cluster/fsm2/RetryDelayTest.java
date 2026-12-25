// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.Set;

import org.pragmatica.aether.deployment.cluster.DeploymentAtomicity;
import org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.LcSupport.ATTEMPT;
import static org.pragmatica.aether.deployment.cluster.fsm2.LcSupport.publish;


/// #4049: the retry delay of a (node, artifact version) pair is dropped when it is over, not before. `Placement.accepts` is its one
/// reader and treats an elapsed delay as no delay. The pair's keys leaving is NOT the point of removal: the same version deployed again
/// within the delay must still find it.
class RetryDelayTest {
    private static final SlicePair PAIR = SlicePair.slicePair(CORE_1, ORDERS);

    private final FsmHarness h = LcSupport.leader(DeploymentAtomicity.BEST_EFFORT, 0.5d, CORE_1);
    private final NodeSim node = new NodeSim(h, CORE_1, process(11L));

    /// Red when: the delay outlives its end (one entry per artifact version that ever failed on the node).
    @Test
    void retryTimer_dropsTheElapsedDelay() {
        failOnce();
        h.advance(2_000L);
        assertThat(h.model().retryAt.isEmpty()).isTrue();
    }

    /// Red when: deleting the application drops a delay that still runs.
    @Test
    void delete_keepsARunningDelay_untilItIsOver() {
        failOnce();
        h.seedRemove(new AppBlueprintKey(blueprintId("org.example:app:1.0.0")));
        h.drain();
        assertThat(h.model().retryAt.containsKey(PAIR)).as("the delay still runs").isTrue();
        h.advance(2_000L);
        assertThat(h.model().retryAt.isEmpty()).as("the delay is over").isTrue();
    }

    /// Red when: the version published again within the delay finds none (placement would load it on the node at once).
    @Test
    void republish_withinTheDelay_findsTheSameDelay() {
        failOnce();
        var delay = h.model().retryAt.get(PAIR);

        h.seedRemove(new AppBlueprintKey(blueprintId("org.example:app:1.0.0")));
        h.seedRemove(PAIR.observedKey());
        h.seedRemove(PAIR.desiredKey());
        h.drain();
        assertThat(h.model().observed.containsKey(PAIR) || h.model().desired.containsKey(PAIR)).as("a key is left").isFalse();
        publish(h, blueprint("org.example:app:1.0.0", false, "attempt-2", slice(ORDERS, 1, 1, Set.of())));
        h.drain();
        assertThat(h.model().retryAt.get(PAIR)).isEqualTo(delay);
    }

    /// Red when: a reconcile timer that fires before the end of the delay drops it.
    @Test
    void dropElapsedDelays_keepsTheDelayUntilItsEnd() {
        failOnce();
        var end = h.model().retryAt.get(PAIR).unwrap();

        Failures.dropElapsedDelays(h.model(), new Ctx(h.settings, h.wallMs, end - 1L));
        assertThat(h.model().retryAt.containsKey(PAIR)).as("still running").isTrue();
        Failures.dropElapsedDelays(h.model(), new Ctx(h.settings, h.wallMs, end));
        assertThat(h.model().retryAt.isEmpty()).as("over").isTrue();
    }

    /// Red when: a late failure of a deleted version leaves a delay that never goes.
    @Test
    void lateFailure_afterTheDelete_leavesNoDelayBehind() {
        failOnce();
        h.seedRemove(new AppBlueprintKey(blueprintId("org.example:app:1.0.0")));
        h.drain();
        node.writes(ORDERS, SliceObservedState.LOADING).fails(ORDERS, false);
        h.drain();
        h.advance(120_000L);
        assertThat(h.model().retryAt.isEmpty()).isTrue();
    }

    private void failOnce() {
        h.activate();
        publish(h, blueprint("org.example:app:1.0.0", false, ATTEMPT, slice(ORDERS, 1, 1, Set.of())));
        h.advance(30_000L);
        node.writes(ORDERS, SliceObservedState.LOADING).fails(ORDERS, false);
        h.drain();
        assertThat(h.model().retryAt.containsKey(PAIR)).as("the failure starts a delay").isTrue();
    }
}
