// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.util.Arrays;


/// A record handed to [PartitionStorage#appendBatch]: the timestamp and the payload. The offset and the owner epoch are
/// the log's to assign, so they are not here. The payload may be empty; no timestamp is out of range, so there is
/// no invariant and the factory is total.
public record RawRecord(long timestampMs, byte[] payload) {
    public RawRecord {
        payload = payload.clone();
    }

    public static RawRecord rawRecord(long timestampMs, byte[] payload) {
        return new RawRecord(timestampMs, payload);
    }

    @Override
    public byte[] payload() {
        return payload.clone();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof RawRecord other
               && timestampMs == other.timestampMs
               && Arrays.equals(payload, other.payload);
    }

    @Override
    public int hashCode() {
        return 31 * Long.hashCode(timestampMs) + Arrays.hashCode(payload);
    }

    @Override
    public String toString() {
        return "RawRecord[timestampMs=" + timestampMs + ", payloadBytes=" + payload.length + "]";
    }
}
