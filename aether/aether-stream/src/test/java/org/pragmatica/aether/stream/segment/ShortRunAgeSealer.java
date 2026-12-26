// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.segment;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// Test support: the production sealer with the default thresholds but for the run age. The last, partial run of a stream
/// seals by age only, so a test that waits for it waits the whole age. Not for a test that counts runs or segments, or that
/// asserts something is not sealed yet: there the age is part of what is tested.
public final class ShortRunAgeSealer {
    private static final SealerThresholds SHORT_RUN_AGE = SealerThresholds.sealerThresholds(SealerThresholds.DEFAULT_RUN_BYTES,
                                                                                            SealerThresholds.DEFAULT_RUN_EVENTS,
                                                                                            timeSpan(50).millis(),
                                                                                            SealerThresholds.DEFAULT_MERGE_BYTES);

    private ShortRunAgeSealer() {}

    public static SegmentSealer shortRunAgeSealer(SegmentSink sink) {
        return SegmentSealer.segmentSealer(sink, SegmentSealer.DEFAULT_PENDING_CAP_BYTES, SHORT_RUN_AGE);
    }
}
