// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.aether.node.NodeReplacementWiring;
import org.pragmatica.consensus.NodeId;

import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;

/// #4761: a drain waiting in the queue has no command yet. Its node is held while it is alive, and the drain bound counts from
/// the command, never from the order.
class OrderedDrainsQueueTest {
    private static final NodeId NODE = NodeId.nodeId("queued-1").unwrap();
    private static final long PAST_THE_ORDER_MS = 40_000L;

    private final DrainCommandRegistry registry = DrainCommandRegistry.drainCommandRegistry();
    private final Set<NodeId> queue = new HashSet<>();
    private final AtomicBoolean alive = new AtomicBoolean(true);
    private final AtomicLong elapsed = new AtomicLong();

    private final TopologyAssembly.RegistryOrderedDrains drains = TopologyAssembly.RegistryOrderedDrains.registryOrderedDrains(registry,
                                                                                                                               _ -> false,
                                                                                                                               () -> queue,
                                                                                                                               _ -> alive.get(),
                                                                                                                               () -> System.currentTimeMillis() + elapsed.get());

    private void command() {
        registry.projectExactly(some(DrainCommandRegistry.Head.head(NODE,
                                                                    DrainCommandRegistry.Requester.OPERATOR,
                                                                    0L,
                                                                    0L)),
                                1L);
    }

    @Test
    void queuedAndAlive_holdsPastTheBoundCountedFromTheOrder_thenForTheBoundFromTheCommand() {
        queue.add(NODE);
        elapsed.set(PAST_THE_ORDER_MS);
        assertThat(drains.mayStillRun(NODE)).as("queued and alive, 40 s after the order").isTrue();
        command();
        elapsed.set(NodeReplacementWiring.DRAIN_BOUND_MS - 1_000L);
        assertThat(drains.mayStillRun(NODE)).as("within the bound of the command").isTrue();
        elapsed.set(NodeReplacementWiring.DRAIN_BOUND_MS + 1_000L);
        assertThat(drains.mayStillRun(NODE)).as("past the bound of the command, queued entry still open").isFalse();
    }

    /// The first drain of the id was withdrawn long ago and its time is still there: it says nothing about the drain now in the queue.
    @Test
    void queuedAgainAfterAWithdrawnDrain_isHeldWhileAlive_whateverOldTimeIsLeft() {
        command();
        registry.projectExactly(none(), 1L);
        elapsed.set(NodeReplacementWiring.DRAIN_BOUND_MS + 1_000L);
        assertThat(drains.mayStillRun(NODE)).as("control: withdrawn, past the bound, not queued").isFalse();
        queue.add(NODE);
        assertThat(drains.mayStillRun(NODE)).as("queued again and alive").isTrue();
        alive.set(false);
        assertThat(drains.mayStillRun(NODE)).as("died in the queue: a crash").isFalse();
    }

    @Test
    void queuedAndDead_isNotHeld() {
        queue.add(NODE);
        alive.set(false);
        assertThat(drains.mayStillRun(NODE)).isFalse();
    }

    @Test
    void neitherCommandedNorQueued_isNotHeld() {
        assertThat(drains.mayStillRun(NODE)).isFalse();
    }
}
