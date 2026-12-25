// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.update;

import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.HttpStatusAware;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;


public record CanaryStage(int trafficPercent, int observationMinutes) {
    /// 400 — both are out-of-range values in a caller-supplied canary stage (#569). They were bare
    /// `Causes.cause(...)` constants, which `ProblemResponses.resolveStatus` cannot distinguish from a
    /// node fault, so a canary deploy with `trafficPercent: 500` answered `500 Internal Server Error`.
    /// Status is stored per constant rather than returned as a shared literal so a future variant with
    /// different semantics has to state its own code instead of silently inheriting 400.
    enum CanaryStageError implements Cause, HttpStatusAware {
        INVALID_TRAFFIC("Traffic percent must be between 1 and 100", HttpStatus.BAD_REQUEST),
        NEGATIVE_OBSERVATION("Observation minutes must be non-negative", HttpStatus.BAD_REQUEST),
        NO_STAGES("A canary needs at least one stage", HttpStatus.BAD_REQUEST),
        STAGES_NOT_RISING("Each canary stage must have a higher traffic percent than the stage before it",
                          HttpStatus.BAD_REQUEST),
        STAGES_UNPAIRED("Each canary stage needs a traffic percent and observation minutes", HttpStatus.BAD_REQUEST);
        private final String msg;
        private final HttpStatus status;
        CanaryStageError(String msg, HttpStatus status) {
            this.msg = msg;
            this.status = status;
        }
        @Override
        public String message() {
            return msg;
        }
        @Override
        public HttpStatus httpStatus() {
            return status;
        }
    }

    private static final Cause INVALID_TRAFFIC = CanaryStageError.INVALID_TRAFFIC;
    private static final Cause NEGATIVE_OBSERVATION = CanaryStageError.NEGATIVE_OBSERVATION;

    public static Result<CanaryStage> canaryStage(int trafficPercent, int observationMinutes) {
        if (trafficPercent < 1 || trafficPercent > 100) {
            return INVALID_TRAFFIC.result();
        }

        if (observationMinutes < 0) {
            return NEGATIVE_OBSERVATION.result();
        }

        return Result.success(new CanaryStage(trafficPercent, observationMinutes));
    }

    /// The stages a canary may be started with: at least one, each in range, each above the one before it. The first violation is
    /// returned alone, because a composite cause has no HTTP status of its own.
    public static Result<List<CanaryStage>> risingStages(List<CanaryStage> stages) {
        if (stages.isEmpty()) {
            return CanaryStageError.NO_STAGES.result();
        }

        return stages.stream()
                     .reduce(Result.success(List.of()),
                             CanaryStage::withNext,
                             (first, _) -> first);
    }

    /// Stages from the form the deployment record keeps them in: one list per component, one entry per stage.
    static Result<List<CanaryStage>> risingStages(List<Integer> trafficPercents, List<Integer> observationMinutes) {
        if (trafficPercents.size() != observationMinutes.size()) {
            return CanaryStageError.STAGES_UNPAIRED.result();
        }

        return risingStages(IntStream.range(0,
                                            trafficPercents.size())
                                     .mapToObj(index -> new CanaryStage(trafficPercents.get(index),
                                                                        observationMinutes.get(index)))
                                     .toList());
    }

    private static Result<List<CanaryStage>> withNext(Result<List<CanaryStage>> accepted, CanaryStage next) {
        return accepted.flatMap(stages -> next.after(stages));
    }

    private Result<List<CanaryStage>> after(List<CanaryStage> stages) {
        return canaryStage(trafficPercent, observationMinutes).filter(CanaryStageError.STAGES_NOT_RISING,
                                                                      stage -> stage.isHigherThanAll(stages))
                          .map(stage -> appended(stages, stage));
    }

    private boolean isHigherThanAll(List<CanaryStage> stages) {
        return stages.stream()
                     .allMatch(stage -> stage.trafficPercent() < trafficPercent);
    }

    private static List<CanaryStage> appended(List<CanaryStage> stages, CanaryStage stage) {
        return Stream.concat(stages.stream(),
                             Stream.of(stage))
                     .toList();
    }

    /// Whether this stage sends more traffic to the new version than `current` does. Compared in whole numbers: as a floating-point
    /// percentage 29:71 is slightly less than 29, so a canary standing on that stage would be sent to it again.
    boolean isAbove(VersionRouting current) {
        return (long) trafficPercent * current.totalWeight() > 100L * current.newWeight();
    }

    public VersionRouting toRouting() {
        return trafficPercent == 100
               ? VersionRouting.ALL_NEW
               : new VersionRouting(trafficPercent, 100 - trafficPercent);
    }

    public static List<CanaryStage> defaultStages() {
        return List.of(new CanaryStage(1, 5),
                       new CanaryStage(5, 5),
                       new CanaryStage(25, 10),
                       new CanaryStage(50, 10),
                       new CanaryStage(100, 0));
    }
}
