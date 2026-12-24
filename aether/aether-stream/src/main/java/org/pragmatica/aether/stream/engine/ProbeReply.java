// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;

import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.lang.Option;


/// What a probed in-sync member holds, aligned to the committed epoch starts. `lastEpoch` is none for a log without records.
public record ProbeReply(long durableOffset, Option<OwnerEpoch> lastEpoch, long highWatermark) {
    public static ProbeReply probeReply(long durableOffset, Option<OwnerEpoch> lastEpoch, long highWatermark) {
        return new ProbeReply(durableOffset, lastEpoch, highWatermark);
    }
}
