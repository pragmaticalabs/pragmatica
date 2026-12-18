// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.util.UUID;

import org.pragmatica.aether.slice.stream.StreamUid;


/// The names a partition's sealed blocks and anchor are stored under (streams spec 4.2). The uid is rendered as the
/// canonical 8-4-4-4-12 lowercase hex form of its 128 bits.
public final class StreamNames {
    private StreamNames() {}

    /// `stream/<streamUid>/p<partition>/b<baseOffset>-<endOffset>`
    public static String blockRefName(StreamUid streamUid, int partition, long baseOffset, long endOffset) {
        return partitionPrefix(streamUid, partition) + "/b" + baseOffset + "-" + endOffset;
    }

    /// `stream/<streamUid>/p<partition>/index`
    public static String anchorName(StreamUid streamUid, int partition) {
        return partitionPrefix(streamUid, partition) + "/index";
    }

    private static String partitionPrefix(StreamUid streamUid, int partition) {
        return "stream/" + new UUID(streamUid.high(), streamUid.low()) + "/p" + partition;
    }
}
