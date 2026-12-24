// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.rpc;

import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.lang.Option;
import org.pragmatica.serialization.Codec;


/// Where a replica's log ends when it could not accept an append: its highest offset and the epoch of the record there.
/// `lastEpoch` is empty when the log holds no record.
@Codec
public record MismatchHint(long highOffset, Option<OwnerEpoch> lastEpoch) {
    public static MismatchHint mismatchHint(long highOffset, Option<OwnerEpoch> lastEpoch) {
        return new MismatchHint(highOffset, lastEpoch);
    }
}
