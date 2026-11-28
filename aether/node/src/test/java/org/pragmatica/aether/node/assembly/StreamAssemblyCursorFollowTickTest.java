// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamCursorCheckpointKey;
import org.pragmatica.aether.slice.kvstore.ReplicaFilter;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.testing.PollUntil;

import static org.assertj.core.api.Assertions.assertThat;

/// #3285 (R4): the projection's committed-cursor pull is scheduled on a worker and on no other node. A core receives the put
/// notification, so a tick there would be a second way to learn the same cursor.
class StreamAssemblyCursorFollowTickTest {
    private static final TimeSpan INTERVAL = TimeSpan.timeSpan(20).millis();

    private final List<Supplier<ScheduledFuture<?>>> deferred = new ArrayList<>();
    private final AtomicInteger follows = new AtomicInteger();

    /// The role the tick serves is the one whose replica excludes the checkpoint, so the notification never reaches it. Mutation: stop
    /// excluding `StreamCursorCheckpointKey` from the replica (the reason for the tick, and for its absence on a core, goes).
    @Test
    void theRoleTheTickServes_isTheOneWhoseReplicaExcludesTheCheckpoint() {
        var key = StreamCursorCheckpointKey.streamCursorCheckpointKey("orders-0", 0, "group");

        assertThat(ReplicaFilter.replicaFilter().excludes(key)).isTrue();
    }

    /// A core hands nothing to `defer`, so no tick body can ever run. Mutation: schedule regardless of `workerRole`.
    @Test
    void core_schedulesNoFollow() {
        StreamAssembly.cursorFollowTick(false, follows::incrementAndGet, INTERVAL, deferred::add);

        assertThat(deferred).as("a core hands nothing to defer").isEmpty();
        assertThat(follows.get()).as("a core never follows").isZero();
    }

    /// A worker schedules exactly one follow, through `defer`: nothing runs until the supplier is armed, and then it runs. Mutation:
    /// drop the scheduling, schedule it twice, or schedule it outside `defer`.
    @Test
    void worker_schedulesExactlyOneFollow_throughDefer_andItRuns() {
        StreamAssembly.cursorFollowTick(true, follows::incrementAndGet, INTERVAL, deferred::add);

        assertThat(deferred).as("a worker hands exactly one tick to defer").hasSize(1);
        assertThat(follows.get()).as("control: nothing runs before defer is armed").isZero();

        var armed = deferred.getFirst().get();

        PollUntil.pollUntil(follows::get, count -> count >= 3, Duration.ofSeconds(5))
                 .assertMet("the armed tick runs repeatedly");
        armed.cancel(false);
    }

    /// The handle `defer` yields is cancellable, as the node's stop cancels every deferred task: after the cancel it reports
    /// cancelled. Mutation: hand `defer` a supplier that schedules nothing (the control poll then never sees a follow).
    @Test
    void worker_theDeferredHandleIsTheTicksOwn_andCancelEndsIt() {
        StreamAssembly.cursorFollowTick(true, follows::incrementAndGet, INTERVAL, deferred::add);
        var armed = deferred.getFirst().get();

        PollUntil.pollUntil(follows::get, count -> count >= 1, Duration.ofSeconds(5))
                 .assertMet("the armed tick ran");
        armed.cancel(false);

        assertThat(armed.isCancelled()).isTrue();
    }
}
