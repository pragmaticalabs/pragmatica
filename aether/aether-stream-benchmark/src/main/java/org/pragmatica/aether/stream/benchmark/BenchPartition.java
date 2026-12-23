// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.benchmark;

import java.util.List;

import org.pragmatica.lang.Contract;


/// One partition of one engine as the append benchmarks drive it. An append is split in two so that a copy-count of 2 can
/// have both writes in flight before either is awaited; with one copy it is the publish path's write then commit.
/// A failed step throws: a refused or failed append must never be measured as a fast one.
interface BenchPartition extends AutoCloseable {
    /// Writes one event; the result is complete only after [Commit#await].
    Commit append(byte[] payload, long timestamp);
    /// Writes `payloads` as one run; [Commit#await] covers all of it and returns the last offset.
    Commit appendBatch(List<byte[]> payloads, long[] timestamps);

    @Contract
    @Override
    void close();

    /// Waits for the engine's durable point (none for a memory engine) and returns the offset.
    @FunctionalInterface
    interface Commit {
        long await();
    }
}
