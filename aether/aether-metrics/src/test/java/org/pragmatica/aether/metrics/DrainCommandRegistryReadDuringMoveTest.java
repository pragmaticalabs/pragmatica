// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;

import static org.assertj.core.api.Assertions.assertThat;

/// #3858 round 3 (inv2 E3): pins the registry's claim that a move writes the released slot before it removes the live one, so a lock-free
/// read (the ping tick's `isDrainRequested`) sees the command throughout a release. The registry exposes no seam between the two map
/// writes, so the pin is statistical: a reader spins on the node being released while the writer requests and releases it, one node per
/// cycle. A move that removed the live slot first (mutant g-swap-move-order) shows the reader a gap, because the read of a node with a
/// command can then find all four slots empty. A green run never proves the order, a red run is always a real gap: the reader only
/// asserts after the request returned. The writer starts its loop only after the reader has made a first read (`firstRead`), so a reader
/// scheduled late cannot leave the instrument assertion vacuous.
class DrainCommandRegistryReadDuringMoveTest {
    private static final int CYCLES = 300_000;
    private static final long DECIDE_SECONDS = 120;

    private final DrainCommandRegistry registry = boundRegistry();
    private final AtomicLong reads = new AtomicLong();
    private final AtomicLong gaps = new AtomicLong();
    private final CountDownLatch firstRead = new CountDownLatch(1);
    private final AtomicBoolean writerDone = new AtomicBoolean();
    private volatile NodeId requested;

    private static DrainCommandRegistry boundRegistry() {
        var created = DrainCommandRegistry.drainCommandRegistry();

        created.bindSubject(DrainSubject.drainSubject(_ -> 0L, _ -> 0L));
        return created;
    }

    @Test
    void releaseOfARequestedDrain_isNeverSeenAsAbsentByALockFreeRead() throws InterruptedException {
        var reader = CompletableFuture.runAsync(this::readUntilTheWriterIsDone);

        requestThenRelease(0);
        assertThat(firstRead.await(DECIDE_SECONDS, TimeUnit.SECONDS)).as("instrument: the reader made its first read before the writer loop").isTrue();
        IntStream.range(1, CYCLES).forEach(this::requestThenRelease);
        writerDone.set(true);
        reader.orTimeout(DECIDE_SECONDS, TimeUnit.SECONDS).join();

        assertThat(reads.get()).as("instrument: the reader read nodes with a command while the writer released them").isPositive();
        assertThat(gaps.get()).as("reads that found a requested, released node absent (the move removed the live slot first)").isZero();
    }

    private void requestThenRelease(int cycle) {
        var node = NodeId.nodeId("moved-" + cycle).unwrap();
        var id = registry.requestDrain(node).unwrap();

        requested = node;
        registry.release(id);
    }

    private void readUntilTheWriterIsDone() {
        while (!writerDone.get()) {
            readTheRequestedNode();
        }
    }

    private void readTheRequestedNode() {
        var node = requested;

        if (node == null) {
            return;
        }

        reads.incrementAndGet();
        firstRead.countDown();

        if (!registry.isDrainRequested(node)) {
            gaps.incrementAndGet();
        }
    }
}
