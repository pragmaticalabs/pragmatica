// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;

import org.pragmatica.aether.slice.kvstore.StorageId;


/// How a parked append ends. Every waiter ends in exactly one of these.
public sealed interface AckResolution {
    long offset();

    /// Every required replica holds the record durably, and the owner's applied in-sync set had at least `cf` members at that moment.
    record Published(long offset) implements AckResolution {
        public static Published published(long offset) {
            return new Published(offset);
        }
    }

    /// The owner cannot say whether the record will commit. It stays in the log, above the high watermark only until a later append publishes, so a retry may duplicate it.
    record OutcomeUnknown(long offset) implements AckResolution {
        public static OutcomeUnknown outcomeUnknown(long offset) {
            return new OutcomeUnknown(offset);
        }
    }

    /// Committed metadata appointed `newOwner` while the append was parked. The record may survive at the new owner, so a retry may duplicate it.
    record NotOwner(long offset, StorageId newOwner) implements AckResolution {
        public static NotOwner notOwner(long offset, StorageId newOwner) {
            return new NotOwner(offset, newOwner);
        }
    }
}
