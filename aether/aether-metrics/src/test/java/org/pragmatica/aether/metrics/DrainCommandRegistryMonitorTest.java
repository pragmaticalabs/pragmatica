// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics;

import java.lang.management.ManagementFactory;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.metrics.DrainCommandRegistry.Head;
import org.pragmatica.aether.metrics.DrainCommandRegistry.Requester;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;

/// #3858 invariant 2: every write runs under the registry's one monitor. Since #3980 D1 the one write is `projectExactly`, and since round 3b it
/// reads nothing outside the registry (a pin's token is the head's, I1'), so no read can be paused inside it. The probe holds the monitor itself:
/// a thread owns it on purpose, and a write of another node that finishes meanwhile did not take the monitor. A write that is excluded finishes
/// after the holder lets go.
/// The detector asks whose monitor the writer is blocked on (`ThreadInfo.getLockInfo()`, compared with the registry's own identity), not
/// merely that it is BLOCKED: a writer parked on a `ConcurrentHashMap` bin lock is BLOCKED too (#3858 round 3, inv2 E2).
class DrainCommandRegistryMonitorTest {
    private static final NodeId OTHER = NodeId.nodeId("other").unwrap();
    private static final long DECIDE_NANOS = TimeUnit.SECONDS.toNanos(5);

    private final CompletableFuture<Void> entered = new CompletableFuture<>();
    private final CompletableFuture<Void> letGo = new CompletableFuture<>();
    private final DrainCommandRegistry registry = DrainCommandRegistry.drainCommandRegistry();

    @AfterEach
    void tearDown() {
        letGo.complete(null);
    }

    private void assertExcludedWhileTheMonitorIsHeld(Consumer<DrainCommandRegistry> write) {
        var holder = CompletableFuture.runAsync(this::holdTheMonitor);
        entered.orTimeout(5, TimeUnit.SECONDS).join();
        var writer = new AtomicReference<Thread>();
        var other = CompletableFuture.runAsync(() -> runRecording(write, writer));

        assertThat(blocksOnTheRegistryMonitor(other, writer)).as("the write ran while a projection held the registry's monitor").isTrue();

        letGo.complete(null);
        other.orTimeout(5, TimeUnit.SECONDS).join();
        holder.orTimeout(5, TimeUnit.SECONDS).join();
    }

    private void holdTheMonitor() {
        synchronized (registry) {
            entered.complete(null);
            letGo.join();
        }
    }

    private void runRecording(Consumer<DrainCommandRegistry> write, AtomicReference<Thread> writer) {
        writer.set(Thread.currentThread());
        write.accept(registry);
    }

    /// Decided by the writer's own state, never by a pause: `true` once it is blocked on the registry's monitor, `false` once it
    /// finished without blocking. A slow host cannot turn an unexcluded write into a pass.
    private boolean blocksOnTheRegistryMonitor(CompletableFuture<Void> write, AtomicReference<Thread> writer) {
        var deadline = System.nanoTime() + DECIDE_NANOS;

        while (!write.isDone() && System.nanoTime() < deadline) {
            if (isBlockedOnTheRegistry(writer.get())) {
                return true;
            }
            Thread.onSpinWait();
        }
        return false;
    }

    private boolean isBlockedOnTheRegistry(Thread thread) {
        return Option.option(thread)
                     .map(Thread::threadId)
                     .flatMap(id -> Option.option(ManagementFactory.getThreadMXBean().getThreadInfo(id)))
                     .filter(info -> info.getThreadState() == Thread.State.BLOCKED)
                     .flatMap(info -> Option.option(info.getLockInfo()))
                     .filter(lock -> lock.getIdentityHashCode() == System.identityHashCode(registry))
                     .isPresent();
    }

    @Test
    void projectExactly_isExcludedWhileAnotherThreadHoldsTheRegistryMonitor() {
        assertExcludedWhileTheMonitorIsHeld(r -> r.projectExactly(head(OTHER), 1L));
    }

    private static Option<Head> head(NodeId node) {
        return Option.some(Head.head(node, Requester.OPERATOR, 0L, 1L));
    }
}
