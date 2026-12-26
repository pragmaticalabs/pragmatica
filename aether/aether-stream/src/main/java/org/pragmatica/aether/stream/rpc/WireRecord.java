// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.rpc;

import java.util.Arrays;

import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.serialization.Codec;


/// One log record on the stream wire: its offset, the owner epoch it was first written under, its timestamp and its payload.
@Codec
public record WireRecord(long offset, OwnerEpoch epoch, long timestamp, byte[] payload) {
    public WireRecord {
        payload = payload.clone();
    }

    public static WireRecord wireRecord(long offset, OwnerEpoch epoch, long timestamp, byte[] payload) {
        return new WireRecord(offset, epoch, timestamp, payload);
    }

    @Override
    public byte[] payload() {
        return payload.clone();
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof WireRecord other
               && offset == other.offset
               && timestamp == other.timestamp
               && epoch.equals(other.epoch)
               && Arrays.equals(payload, other.payload);
    }

    @Override
    public int hashCode() {
        int result = Long.hashCode(offset);

        result = 31 * result + epoch.hashCode();
        result = 31 * result + Long.hashCode(timestamp);
        result = 31 * result + Arrays.hashCode(payload);

        return result;
    }
}
