// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.benchmark;

import java.util.List;

import org.pragmatica.aether.stream.OffHeapRingBuffer;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Result;


/// The legacy path of a memory-only stream: the ring alone, no log, so there is nothing to wait for. The baseline of
/// the memory storage; it is not a durable append.
final class LegacyRingPartition implements BenchPartition {
    private final OffHeapRingBuffer ring;

    private LegacyRingPartition(OffHeapRingBuffer ring) {
        this.ring = ring;
    }

    static LegacyRingPartition legacyRingPartition(int partition) {
        return new LegacyRingPartition(LegacyPartition.newRing(partition));
    }

    @Override
    public Commit append(byte[] payload, long timestamp) {
        var offset = ring.appendOrdered(payload, timestamp, Result::success).unwrap();

        return () -> published(offset);
    }

    @Override
    public Commit appendBatch(List<byte[]> payloads, long[] timestamps) {
        var offset = ring.appendBatchOrdered(payloads, timestamps, Result::success).unwrap();

        return () -> published(offset);
    }

    private long published(long offset) {
        ring.markDurable(offset);
        ring.advanceVisible(offset);

        return offset;
    }

    OffHeapRingBuffer ring() {
        return ring;
    }

    @Override
    @Contract
    public void close() {
        ring.close();
    }
}
