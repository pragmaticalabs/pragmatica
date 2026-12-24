// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.kvstore.AetherKey.FsmWarningKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.cluster.fsm2.Fixtures.*;
import static org.pragmatica.aether.deployment.cluster.fsm2.SlFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;


/// Core load levelling (B-061): one move per tick, after the hysteresis, from the most-loaded core hosting the artifact to the
/// least-loaded core not hosting it.
class GapRebalanceTest {
    private static final Artifact A = artifact("org.example:a:1.0.0");
    private static final Artifact B = artifact("org.example:b:1.0.0");
    private static final Artifact C = artifact("org.example:c:1.0.0");

    /// Core-1 hosts all three one-instance artifacts; cores 2 and 3 host nothing. Every row is settled.
    private FsmHarness lopsided() {
        var h = threeCores();

        for (var artifact : new Artifact[]{A, B, C}) {
            seedTarget(h, artifact, 1, 1);
            seedGoal(h, CORE_1, artifact, SliceGoal.ACTIVE, G1);
            seedRow(h, CORE_1, artifact, SliceObservedState.ACTIVE, G1, 11L);
        }

        return h;
    }

    /// Red when: a move is made on the first imbalanced tick (no hysteresis), more than one move is made in one tick (no budget),
    /// or the move is not "load the target, unload the donor" for the same artifact (B-061).
    @Test
    void imbalance_movesOneArtifactPerPass_afterTheHysteresis() {
        var h = lopsided();

        h.activate();
        h.advance(h.settings.timing().tick());
        assertThat(h.submitsBesides(ClusterModel.SubmitKind.WARNINGS)).as("first imbalanced tick: hysteresis, no move")
                  .isEmpty();
        assertThat(h.warningPuts()).as("the worker-absence-unjudgeable warning of the core class is persisted: one write carries the open row (#3274: no marker clear follows)")
                  .containsExactly(new FsmWarningKey("worker-absence-unjudgeable", "core"));
        assertThat(h.model().imbalancedTicks.size()).isEqualTo(3);
        h.advance(h.settings.timing().tick());
        assertThat(h.submitsBesides(ClusterModel.SubmitKind.WARNINGS)).as("the second tick moves exactly one artifact: a load and an unload")
                  .hasSize(2);
        assertThat(goalOf(h, CORE_1, A)).isEqualTo(Option.some(SliceGoal.UNLOADED));
        assertThat(goalOf(h, CORE_2, A)).as("the least-loaded core, ties by id")
                  .isEqualTo(Option.some(SliceGoal.LOADED));
        assertThat(goalOf(h, CORE_1, B)).as("B waits for a later tick (budget)")
                  .isEqualTo(Option.some(SliceGoal.ACTIVE));
    }

    /// Red when: a reconcile pass between two ticks (the activation's, the post-activation timer's, one an event queued) advances the
    /// hysteresis, so the move is made before the imbalance was seen on two ticks (#4049, ruling C-4049-REBUILD).
    @Test
    void extraPassWithinOneTick_doesNotAdvanceTheHysteresis() {
        var h = lopsided();

        h.activate();
        h.advance(h.settings.timing().tick());
        h.deliver(new ClusterInput.Reconcile());
        assertThat(h.submitsBesides(ClusterModel.SubmitKind.WARNINGS)).as("one tick and three other passes: no move")
                  .isEmpty();
        h.advance(h.settings.timing().tick());
        assertThat(goalOf(h, CORE_1, A)).as("control: the second tick moves A")
                  .isEqualTo(Option.some(SliceGoal.UNLOADED));
    }

    /// Red when: a balanced cluster (spread within one) is moved.
    @Test
    void balanced_neverMoves() {
        var h = threeCores();

        for (var artifact : new Artifact[]{A, B, C}) {
            seedTarget(h, artifact, 1, 1);
        }

        seedGoal(h, CORE_1, A, SliceGoal.ACTIVE, G1);
        seedRow(h, CORE_1, A, SliceObservedState.ACTIVE, G1, 11L);
        seedGoal(h, CORE_2, B, SliceGoal.ACTIVE, G1);
        seedRow(h, CORE_2, B, SliceObservedState.ACTIVE, G1, 12L);
        seedGoal(h, CORE_3, C, SliceGoal.ACTIVE, G1);
        seedRow(h, CORE_3, C, SliceObservedState.ACTIVE, G1, 13L);
        h.activate();
        h.advance(h.settings.timing().tick());
        h.advance(h.settings.timing().tick());
        assertThat(h.submitsBesides(ClusterModel.SubmitKind.WARNINGS)).isEmpty();
        assertThat(h.warningPuts()).as("the worker-absence-unjudgeable warning of the core class is persisted: one write carries the open row (#3274: no marker clear follows)")
                  .containsExactly(new FsmWarningKey("worker-absence-unjudgeable", "core"));
    }

    /// Red when: the donor is chosen among all allocatable cores instead of the cores that host the artifact, so a move names a
    /// node that holds no instance of it (an UNLOADED goal for a pair that does not exist, a load without an unload).
    @Test
    void theDonor_isAlwaysAHostOfTheArtifact() {
        var h = threeCores();

        for (var artifact : new Artifact[]{A, B, C}) {
            seedTarget(h, artifact, 1, 1);
        }

        seedGoal(h, CORE_2, A, SliceGoal.ACTIVE, G1);
        seedRow(h, CORE_2, A, SliceObservedState.ACTIVE, G1, 12L);
        for (var artifact : new Artifact[]{B, C}) {
            seedGoal(h, CORE_1, artifact, SliceGoal.ACTIVE, G1);
            seedRow(h, CORE_1, artifact, SliceObservedState.ACTIVE, G1, 11L);
        }

        h.activate();
        h.advance(h.settings.timing().tick());
        h.advance(h.settings.timing().tick());
        assertThat(goalOf(h, CORE_1, A)).as("core-1 holds no instance of A: nothing is written for it")
                  .isEqualTo(Option.none());
        assertThat(goalOf(h, CORE_2, A)).as("A, hosted by the one core with a single instance, stays")
                  .isEqualTo(Option.some(SliceGoal.ACTIVE));
        assertThat(goalOf(h, CORE_1, B)).as("control: the move that does happen is B, off core-1")
                  .isEqualTo(Option.some(SliceGoal.UNLOADED));
    }
}
