// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamCursorCheckpointKey;
import org.pragmatica.aether.slice.kvstore.ReplicaFilter;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.testing.PollUntil;

import static org.assertj.core.api.Assertions.assertThat;

/// #3285 (R4): the projection's committed-cursor pull is scheduled on every node and follows exactly when the node is a worker at
/// that tick. The role is not fixed at assembly: an `ActivationDirective` WORKER switches a node assembled as a core to the
/// forwarding cluster at runtime. A core receives the put notification, so a read there would be a second way to learn the cursor.
class StreamAssemblyCursorFollowTickTest {
    private static final TimeSpan INTERVAL = TimeSpan.timeSpan(20).millis();

    private final List<Supplier<ScheduledFuture<?>>> deferred = new ArrayList<>();
    private final AtomicInteger follows = new AtomicInteger();
    private final AtomicInteger roleChecks = new AtomicInteger();
    private final AtomicBoolean worker = new AtomicBoolean(false);

    /// The role the tick serves is the one whose replica excludes the checkpoint, so the notification never reaches it. Mutation: stop
    /// excluding `StreamCursorCheckpointKey` from the replica (the reason for the tick, and for its absence on a core, goes).
    @Test
    void theRoleTheTickServes_isTheOneWhoseReplicaExcludesTheCheckpoint() {
        var key = StreamCursorCheckpointKey.streamCursorCheckpointKey("orders-0", 0, "group");

        assertThat(ReplicaFilter.replicaFilter().excludes(key)).isTrue();
    }

    /// A manual tick, no scheduler: a core runs no follow, the same tick follows once the node has become a worker, and stops following
    /// if it ever is not one. Mutation: decide the role once (a constant instead of asking `workerRole` on each tick), or ignore it.
    @Test
    void tick_followsExactlyWhileTheNodeIsAWorkerAtThatTick() {
        var tick = StreamAssembly.cursorFollow(worker::get, follows::incrementAndGet);

        tick.run();
        assertThat(follows.get()).as("assembled as a core: the tick runs no follow").isZero();

        worker.set(true);
        tick.run();
        assertThat(follows.get()).as("after the WORKER directive: the next tick follows").isEqualTo(1);

        worker.set(false);
        tick.run();
        assertThat(follows.get()).as("not a worker at that tick: no follow").isEqualTo(1);
    }

    /// One tick is handed to `defer` on a core as on a worker, and nothing runs until the supplier is armed. Mutation: schedule only
    /// when the role holds at assembly, schedule twice, or schedule outside `defer`.
    @Test
    void everyNode_handsExactlyOneTickToDefer_andNothingRunsBeforeItIsArmed() {
        StreamAssembly.cursorFollowTick(worker::get, follows::incrementAndGet, INTERVAL, deferred::add);

        assertThat(deferred).as("a node assembled as a core still hands one tick to defer").hasSize(1);
        assertThat(follows.get()).as("control: nothing runs before defer is armed").isZero();
    }

    /// The failure input: a node assembled as a core, armed, then given the WORKER directive. The armed tick keeps asking, issues no
    /// follow while the node is a core, and follows once it is a worker. Mutation: read the role once at assembly (the node never follows).
    @Test
    void nodeAssembledAsACore_thenGivenTheWorkerDirective_followsFromTheNextTick() {
        StreamAssembly.cursorFollowTick(() -> counted(worker), follows::incrementAndGet, INTERVAL, deferred::add);
        var armed = deferred.getFirst().get();

        PollUntil.pollUntil(roleChecks::get, count -> count >= 3, Duration.ofSeconds(5))
                 .assertMet("the armed tick asked for the role as a core");
        assertThat(follows.get()).as("a core never follows").isZero();

        worker.set(true);
        PollUntil.pollUntil(follows::get, count -> count >= 1, Duration.ofSeconds(5))
                 .assertMet("the next tick after the directive follows");
        armed.cancel(false);
    }

    /// The handle `defer` yields is cancellable, as the node's stop cancels every deferred task. Mutation: hand `defer` a supplier that
    /// schedules nothing (the poll for a role check then never succeeds).
    @Test
    void deferredHandle_isTheTicksOwn_andCancelEndsIt() {
        StreamAssembly.cursorFollowTick(() -> counted(worker), follows::incrementAndGet, INTERVAL, deferred::add);
        var armed = deferred.getFirst().get();

        PollUntil.pollUntil(roleChecks::get, count -> count >= 1, Duration.ofSeconds(5))
                 .assertMet("the armed tick ran");
        armed.cancel(false);

        assertThat(armed.isCancelled()).isTrue();
    }

    private boolean counted(AtomicBoolean role) {
        roleChecks.incrementAndGet();
        return role.get();
    }
}
