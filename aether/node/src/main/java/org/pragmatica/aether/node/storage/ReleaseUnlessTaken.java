// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.storage;

import java.util.function.Supplier;

import org.pragmatica.lang.Result;


/// #3923: what a step of a node's construction opened is given back on every way out of the step but its success.
public sealed interface ReleaseUnlessTaken {
    /// The result of `step`. BER: `release` runs when that is a failure, and when `step` throws, which goes on to the caller afterwards.
    /// It is a `finally`, because `Result.lift` rethrows a `VirtualMachineError`.
    static <T> Result<T> releaseUnlessTaken(Supplier<Result<T>> step, Runnable release) {
        var taken = false;

        try {
            var result = step.get();

            taken = result.isSuccess();

            return result;
        } finally {
            if (!taken) {
                release.run();
            }
        }
    }

    record unused() implements ReleaseUnlessTaken {}
}
