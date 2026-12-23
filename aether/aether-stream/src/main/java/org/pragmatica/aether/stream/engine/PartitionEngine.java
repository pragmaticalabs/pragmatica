// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;

import java.util.List;

import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.aether.stream.engine.StepResult.stepResult;


/// The transition function of one partition replica (streams spec 5.1).
public record PartitionEngine(StorageId self, long leaseMarginMs) {
    private static final Cause NEGATIVE_LEASE_MARGIN = Causes.cause("The lease margin must not be negative");

    public static Result<PartitionEngine> partitionEngine(StorageId self, long leaseMarginMs) {
        return Verify.ensure(leaseMarginMs, Verify.Is::greaterThanOrEqualTo, 0L, NEGATIVE_LEASE_MARGIN).map(margin -> new PartitionEngine(self,
                                                                                                                                          margin));
    }

    public StepResult step(PartitionState state, PartitionEvent event) {
        return stepResult(state, List.of());
    }
}
