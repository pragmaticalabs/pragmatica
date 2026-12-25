// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;

import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.EPOCH_BELOW_FIRST_OFFSET;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.OFFSET_BELOW_ZERO;


/// Where an emptied log begins ([PartitionStorage#restartAt]): the offset its next append takes, and the epoch of the record
/// before it, none when the caller does not know one. Offset 0 has no record before it, so it takes no epoch.
record LogStart(long lowOffset, Option<OwnerEpoch> lastEpoch) {
    static Result<LogStart> logStart(long lowOffset, Option<OwnerEpoch> lastEpoch) {
        return Verify.ensure(lowOffset, Verify.Is::nonNegative, OFFSET_BELOW_ZERO)
                     .map(low -> new LogStart(low, lastEpoch))
                     .filter(EPOCH_BELOW_FIRST_OFFSET, LogStart::hasRoomForEpoch);
    }

    private boolean hasRoomForEpoch() {
        return lowOffset > 0 || lastEpoch.isEmpty();
    }
}
