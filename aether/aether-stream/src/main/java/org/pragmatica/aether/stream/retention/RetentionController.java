// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.retention;

import java.util.List;
import java.util.Map;

import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.RetentionPolicy;
import org.pragmatica.aether.slice.stream.ConsumerGroupId;
import org.pragmatica.aether.stream.storage.BlockIndexEntry;
import org.pragmatica.lang.Option;


/// The retention reclaim floor of one partition (streams spec 4.3, `OQ-3(a)`): one pure function, not wired yet.
public sealed interface RetentionController {
    static long computeReclaimFloor(RetentionPolicy policy,
                                    List<BlockIndexEntry> blocks,
                                    Option<Long> entityCheckpointOffset,
                                    Map<ConsumerGroupId, Long> committedCursors,
                                    Map<ConsumerGroupId, Long> backedUpCursors,
                                    boolean backupEnabled,
                                    long sealedThrough,
                                    long currentLow,
                                    long now) {
        return currentLow;
    }

    record unused() implements RetentionController {}
}
