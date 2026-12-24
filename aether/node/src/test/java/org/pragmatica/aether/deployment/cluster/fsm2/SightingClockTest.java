// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;


/// #4049: the sighting clock of a (node, artifact version) pair lives as long as the pair has a key. `Divergence.ageMs` is its one reader,
/// and reads it only for a pair with a desired key; a desired key that comes back sets the clock again (`Indexer.indexDesired`).
class SightingClockTest {
    private static final SlicePair PAIR = SlicePair.slicePair(CORE_1, ORDERS);

    private final FsmHarness h = LcSupport.active();
    private final ClusterModel m = h.model();

    /// Red when: removing the last key of the pair leaves its sighting behind (one entry per artifact version ever deployed).
    @Test
    void removeObserved_lastKeyOfThePair_dropsTheSighting() {
        desiredAt(1L);
        observedAt(2L);
        Indexer.removeDesired(m, PAIR);
        assertThat(m.seenAt.get(PAIR)).as("a row is left").isEqualTo(Option.some(2L));
        Indexer.removeObserved(m, PAIR);
        assertThat(m.seenAt.containsKey(PAIR)).isFalse();
    }

    /// Red when: the sighting of a pair whose goal is still committed goes with its row (its age would restart from the incarnation).
    @Test
    void removeObserved_whileTheGoalStays_keepsTheSighting() {
        desiredAt(1L);
        observedAt(2L);
        Indexer.removeObserved(m, PAIR);
        assertThat(m.seenAt.get(PAIR)).isEqualTo(Option.some(2L));
        Indexer.removeDesired(m, PAIR);
        assertThat(m.seenAt.containsKey(PAIR)).as("no key is left").isFalse();
    }

    /// Red when: a pair that comes back is aged from anything but its new goal.
    @Test
    void indexDesired_afterThePairLeft_startsANewSighting() {
        desiredAt(1L);
        Indexer.removeDesired(m, PAIR);
        desiredAt(7L);
        assertThat(m.seenAt.get(PAIR)).isEqualTo(Option.some(7L));
    }

    /// Red when: a late row of a removed version is not sighted at its arrival, or its sighting outlives it.
    @Test
    void indexObserved_lateRowOfARemovedPair_isSightedUntilItGoes() {
        desiredAt(1L);
        observedAt(2L);
        Indexer.removeDesired(m, PAIR);
        Indexer.removeObserved(m, PAIR);
        observedAt(5L);
        assertThat(m.seenAt.get(PAIR)).isEqualTo(Option.some(5L));
        Indexer.removeObserved(m, PAIR);
        assertThat(m.seenAt.containsKey(PAIR)).isFalse();
    }

    private void desiredAt(long monoNs) {
        Indexer.indexDesired(m, at(monoNs), PAIR, desired(SliceGoal.LOADED, SlFixtures.G1));
    }

    private void observedAt(long monoNs) {
        Indexer.indexObserved(m, at(monoNs), PAIR, row(SliceObservedState.LOADING, 1L, SlFixtures.G1, process(11L)));
    }

    private Ctx at(long monoNs) {
        return new Ctx(h.settings, h.wallMs, monoNs);
    }
}
