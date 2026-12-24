// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.update;

import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.update.CanaryStage.CanaryStageError;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Cause;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.update.CanaryRollouts.activeManager;
import static org.pragmatica.aether.update.CanaryRollouts.clusterStore;
import static org.pragmatica.aether.update.CanaryRollouts.stage;
import static org.pragmatica.aether.update.CanaryRollouts.startCanary;
import static org.pragmatica.aether.update.CanaryRollouts.succeeded;
import static org.pragmatica.aether.update.CanaryRollouts.trafficPercent;
import static org.assertj.core.api.Assertions.assertThat;


/// #4411: a canary starts with no traffic on the new version and every promote takes the first stage above the current share, so no
/// stage is skipped or taken twice. Stages that cannot be walked this way are refused when the canary is started.
class CanaryStageAdvanceTest {
    private KVStore<AetherKey, AetherValue> store;
    private DeploymentManager manager;

    @BeforeEach
    void cluster() {
        store = clusterStore();
        manager = activeManager(store);
    }

    @Test
    void promote_oneStageOfFivePercent_stepsFromZeroThroughFiveToAll() {
        assertThat(shares(2, stage(5, 1))).containsExactly(0, 5, 100);
    }

    @Test
    void promote_stagesEndingAtAllTraffic_takesEachStageOnce() {
        assertThat(shares(5, stage(1, 1), stage(5, 1), stage(25, 1), stage(50, 1), stage(100, 0))).containsExactly(0,
                                                                                                                   1,
                                                                                                                   5,
                                                                                                                   25,
                                                                                                                   50,
                                                                                                                   100);
    }

    /// 29 and 57 percent, among others, are not exact as floating-point shares.
    @Test
    void isAbove_everyWholePercent_isFalseForTheShareTheStageItselfSets() {
        assertThat(IntStream.rangeClosed(1, 100).filter(percent -> stage(percent, 1).isAbove(stage(percent, 1).toRouting()))).isEmpty();
        assertThat(IntStream.rangeClosed(2, 100).filter(percent -> !stage(percent, 1).isAbove(stage(percent - 1, 1).toRouting()))).isEmpty();
    }

    @Test
    void start_noStages_isRefusedAndCommitsNothing() {
        assertRefused(CanaryStageError.NO_STAGES);
    }

    @Test
    void start_repeatedStage_isRefusedAndCommitsNothing() {
        assertRefused(CanaryStageError.STAGES_NOT_RISING, stage(5, 1), stage(5, 1));
    }

    @Test
    void start_fallingStage_isRefusedAndCommitsNothing() {
        assertRefused(CanaryStageError.STAGES_NOT_RISING, stage(5, 1), stage(50, 1), stage(25, 1));
    }

    @Test
    void start_stageOutOfRange_isRefusedAndCommitsNothing() {
        assertRefused(CanaryStageError.INVALID_TRAFFIC, new CanaryStage(0, 1), stage(5, 1));
        assertRefused(CanaryStageError.INVALID_TRAFFIC, stage(5, 1), new CanaryStage(101, 1));
        assertRefused(CanaryStageError.NEGATIVE_OBSERVATION, new CanaryStage(5, -1));
    }

    @Test
    void start_canaryWithTheConfigOfAnotherStrategy_isRefused() {
        startCanary(manager,
                    new StrategyConfig.RollingConfig(false)).onSuccess(deployment -> Assertions.fail("started " + deployment))
                   .onFailure(cause -> assertThat(cause).isEqualTo(DeploymentError.General.INVALID_STRATEGY_CONFIG));
    }

    private void assertRefused(Cause expected, CanaryStage... stages) {
        var before = store.snapshot();
        var result = startCanary(manager,
                                 new StrategyConfig.CanaryConfig(List.of(stages), CanaryAnalysisConfig.DEFAULT));

        result.onSuccess(deployment -> Assertions.fail("started " + deployment))
              .onFailure(cause -> assertThat(cause).isEqualTo(expected));
        assertThat(store.snapshot()).isEqualTo(before);
        assertThat(manager.list()).isEmpty();
    }

    /// The share at the start and after each of `promotes`.
    private List<Integer> shares(int promotes, CanaryStage... stages) {
        var id = succeeded(startCanary(manager,
                                       new StrategyConfig.CanaryConfig(List.of(stages), CanaryAnalysisConfig.DEFAULT))).deploymentId();

        return Stream.concat(Stream.of(trafficPercent(store)),
                             IntStream.range(0, promotes).mapToObj(_ -> shareAfterPromote(id)))
                     .toList();
    }

    private int shareAfterPromote(String deploymentId) {
        succeeded(manager.promote(deploymentId));

        return trafficPercent(store);
    }
}
