// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

/// C-4110-1 (#4110): an owner append stamps only the epoch its owner gate admitted under, so a test that appends AT a chosen
/// epoch wires the gate to admit under it and then publishes. The gate stays wired after the call.
public final class GateStampedPublish {
    private GateStampedPublish() {}

    /// Publish `payload` stamped with `epoch`: the gate admits under `epoch`, then the owner publish runs.
    public static Result<Long> publishAt(StreamPartitionManager manager,
                                         String stream,
                                         int partition,
                                         byte[] payload,
                                         long timestamp,
                                         Epoch epoch) {
        manager.ownerServeGate((_, _) -> Result.success(Option.some(epoch)));
        return manager.publishLocal(stream, partition, payload, timestamp);
    }
}
