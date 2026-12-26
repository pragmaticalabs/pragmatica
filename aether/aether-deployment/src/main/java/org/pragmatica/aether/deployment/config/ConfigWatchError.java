// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.config;

import org.pragmatica.lang.Cause;


/// Why a `Watched` registration did not happen.
public sealed interface ConfigWatchError extends Cause {
    record WritesKeptOverlapping(String section) implements ConfigWatchError {
        @Override
        public String message() {
            return "Config watch on section " + section
                 + " could not read it: configuration writes kept overlapping the read; retry the slice creation";
        }
    }

    record ReleasedWhileRegistering(String section) implements ConfigWatchError {
        @Override
        public String message() {
            return "Config watch on section " + section + " was released while it was registering";
        }
    }

    static ConfigWatchError writesKeptOverlapping(String section) {
        return new WritesKeptOverlapping(section);
    }

    static ConfigWatchError releasedWhileRegistering(String section) {
        return new ReleasedWhileRegistering(section);
    }
}
