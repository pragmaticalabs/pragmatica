// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;

/// What the owner knows of one replica: the durable offset it acknowledged, -1 for none, and its ISR lag clock. The clock starts when the
/// owner first waits for the replica, and starts again when the offset advances, when the owner appends to a log the
/// replica held whole, and when the owner begins to add the replica to the in-sync set.
public record ReplicaProgress(long durableOffset, long advancedAtMs) {
    public static ReplicaProgress replicaProgress(long durableOffset, long advancedAtMs) {
        return new ReplicaProgress(durableOffset, advancedAtMs);
    }
}
