// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.benchmark;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.utils.Causes;


/// Stops the run when a benchmark cannot vouch for what it measured: a harness has no error channel to return, so the
/// failure is unwrapped at once, which throws.
final class Require {
    private Require() {}

    @Contract
    static void require(boolean holds, String message) {
        if (!holds) {
            fail(message);
        }
    }

    static <T> T fail(String message) {
        return Causes.cause(message)
                     .<T> result()
                     .unwrap();
    }
}
