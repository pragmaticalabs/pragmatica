// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamCursorCheckpointKey;
import org.pragmatica.aether.slice.kvstore.ReplicaFilter;
import org.pragmatica.lang.io.TimeSpan;

import static org.assertj.core.api.Assertions.assertThat;

/// #3285 (R4): the projection's committed-cursor pull is scheduled on a worker and on no other node. A core receives the put
/// notification, so a tick there would be a second way to learn the same cursor.
class StreamAssemblyCursorFollowTickTest {
    private static final TimeSpan INTERVAL = TimeSpan.timeSpan(20).millis();

    private final List<Supplier<ScheduledFuture<?>>> deferred = new ArrayList<>();
    private final AtomicInteger follows = new AtomicInteger();

    /// The worker role is the one whose replica excludes the checkpoint, so the notification never reaches it. Mutation: stop
    /// excluding `StreamCursorCheckpointKey` from the replica (the reason for the tick, and for its absence on a core, goes).
    @Test
    void theRoleTheTickServes_isTheOneWhoseReplicaExcludesTheCheckpoint() {
        var key = StreamCursorCheckpointKey.streamCursorCheckpointKey("orders-0", 0, "group");

        assertThat(ReplicaFilter.replicaFilter().excludes(key)).isTrue();
    }

    /// A core schedules no follow, and no tick body ever runs. Mutation: schedule regardless of `workerRole`.
    @Test
    void core_schedulesNoFollow() throws InterruptedException {
        StreamAssembly.cursorFollowTick(false, follows::incrementAndGet, INTERVAL, deferred::add);
        var armed = arm();

        TimeUnit.MILLISECONDS.sleep(200);

        assertThat(deferred).as("a core hands nothing to defer").isEmpty();
        assertThat(follows.get()).as("a core never follows").isZero();
        assertThat(armed).isEmpty();
    }

    /// A worker schedules exactly one follow, through `defer` (nothing runs until it is armed), and it runs. Mutation: drop the
    /// scheduling, schedule it twice, or schedule it outside `defer`.
    @Test
    void worker_schedulesExactlyOneFollow_throughDefer_andItRuns() throws InterruptedException {
        StreamAssembly.cursorFollowTick(true, follows::incrementAndGet, INTERVAL, deferred::add);

        assertThat(deferred).as("a worker hands exactly one tick to defer").hasSize(1);
        TimeUnit.MILLISECONDS.sleep(100);
        assertThat(follows.get()).as("control: nothing runs before defer is armed").isZero();

        var armed = arm();

        awaitFollows(3);
        armed.forEach(tick -> tick.cancel(false));
    }

    /// The handle `defer` receives is the tick's own: cancelling it, as the node's stop does for every deferred task, ends the
    /// follows. Mutation: return another future from the supplier (the tick keeps running after the cancel).
    @Test
    void worker_followStopsWhenTheDeferredHandleIsCancelled() throws InterruptedException {
        StreamAssembly.cursorFollowTick(true, follows::incrementAndGet, INTERVAL, deferred::add);
        var armed = arm();

        awaitFollows(2);
        armed.forEach(tick -> tick.cancel(false));
        TimeUnit.MILLISECONDS.sleep(100);
        var afterCancel = follows.get();
        TimeUnit.MILLISECONDS.sleep(200);

        assertThat(follows.get()).as("no follow after the cancel").isEqualTo(afterCancel);
    }

    private List<ScheduledFuture<?>> arm() {
        var armed = new ArrayList<ScheduledFuture<?>>();

        deferred.forEach(armer -> armed.add(armer.get()));
        return armed;
    }

    private void awaitFollows(int atLeast) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);

        while (follows.get() < atLeast && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(10);
        }

        assertThat(follows.get()).as("the tick ran").isGreaterThanOrEqualTo(atLeast);
    }
}
