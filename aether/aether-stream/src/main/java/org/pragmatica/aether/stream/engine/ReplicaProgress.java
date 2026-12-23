// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;

/// What the owner knows of one replica: the durable offset it acknowledged, and when that last advanced (the ISR lag clock).
public record ReplicaProgress(long durableOffset, long advancedAtMs) {
    public static ReplicaProgress replicaProgress(long durableOffset, long advancedAtMs) {
        return new ReplicaProgress(durableOffset, advancedAtMs);
    }
}
