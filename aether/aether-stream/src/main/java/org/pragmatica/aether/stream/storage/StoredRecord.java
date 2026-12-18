// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.util.Arrays;

import org.pragmatica.aether.slice.stream.OwnerEpoch;


/// A record as the log holds it and as a sealed block frames it: `(offset, OwnerEpoch, timestampMs, payload)`. The owner
/// epoch survives sealing, so a reader of a sealed block sees which ownership wrote each record.
///
/// The factory is total because no check belongs here: the offset's one enforcer is the consecutive-from-base check of
/// [StreamBlock#streamBlock] (whose base is at least 0), and the epoch is a validated [OwnerEpoch] already.
public record StoredRecord(long offset, OwnerEpoch epoch, long timestampMs, byte[] payload) {
    public StoredRecord {
        payload = payload.clone();
    }

    public static StoredRecord storedRecord(long offset, OwnerEpoch epoch, long timestampMs, byte[] payload) {
        return new StoredRecord(offset, epoch, timestampMs, payload);
    }

    /// The payload's length, without copying it.
    public int payloadLength() {
        return payload.length;
    }

    @Override
    public byte[] payload() {
        return payload.clone();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof StoredRecord other
               && offset == other.offset
               && timestampMs == other.timestampMs
               && epoch.equals(other.epoch)
               && Arrays.equals(payload, other.payload);
    }

    @Override
    public int hashCode() {
        return 31 * (31 * Long.hashCode(offset) + epoch.hashCode()) + Arrays.hashCode(payload);
    }

    @Override
    public String toString() {
        return "StoredRecord[offset=" + offset
             + ", epoch=" + epoch
             + ", timestampMs=" + timestampMs
             + ", payloadBytes=" + payload.length
             + "]";
    }
}
