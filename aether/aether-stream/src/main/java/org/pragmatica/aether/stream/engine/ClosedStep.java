// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;

import java.util.List;

import org.pragmatica.aether.stream.engine.PartitionEvent.AppendRequested;
import org.pragmatica.aether.stream.engine.PartitionState.Closed;

import static org.pragmatica.aether.stream.engine.PartitionEffect.RefuseAppend.refuseAppend;
import static org.pragmatica.aether.stream.engine.StepResult.stepResult;


/// The steps of [Closed]. It is final: no event leaves it, and none reaches the storage, which is closed. A client append is answered, so
/// that a request that raced the close does not wait for its deadline; every other event is dropped without an answer.
sealed interface ClosedStep {
    record unused() implements ClosedStep {}

    static StepResult step(Closed closed, PartitionEvent event) {
        return event instanceof AppendRequested request
               ? stepResult(closed,
                            List.of(refuseAppend(request.requestId(), AppendRefusal.CLOSED)))
               : stepResult(closed, List.of());
    }
}
