// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.update;

import java.util.List;

import org.pragmatica.lang.Result;
import org.pragmatica.lang.io.TimeSpan;


public sealed interface StrategyConfig {
    record CanaryConfig(List<CanaryStage> stages, CanaryAnalysisConfig analysisConfig) implements StrategyConfig {
        public CanaryConfig {
            stages = List.copyOf(stages);
        }

        /// Refuses stages that [CanaryStage#risingStages] refuses.
        public static Result<CanaryConfig> canaryConfig(List<CanaryStage> stages, CanaryAnalysisConfig analysisConfig) {
            return CanaryStage.risingStages(stages).map(rising -> new CanaryConfig(rising, analysisConfig));
        }
    }

    record BlueGreenConfig(TimeSpan drainTimeout) implements StrategyConfig {}

    record RollingConfig(boolean requireManualApproval) implements StrategyConfig {}
}
