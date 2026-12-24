// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;

import java.util.List;


/// The outcome of [AckTracker#reevaluate]: the tracker without the appends that ended, and how each of them ended, in offset order.
public record AckReevaluation(AckTracker acks, List<AckResolution> resolutions) {
    public AckReevaluation {
        resolutions = List.copyOf(resolutions);
    }

    public static AckReevaluation ackReevaluation(AckTracker acks, List<AckResolution> resolutions) {
        return new AckReevaluation(acks, resolutions);
    }

    /// The high watermark after this step: `current`, raised to the highest published offset. An append whose outcome is unknown does not
    /// raise it.
    public long highWatermark(long current) {
        return resolutions.stream()
                          .filter(AckResolution.Published.class::isInstance)
                          .mapToLong(AckResolution::offset)
                          .reduce(current, Math::max);
    }
}
