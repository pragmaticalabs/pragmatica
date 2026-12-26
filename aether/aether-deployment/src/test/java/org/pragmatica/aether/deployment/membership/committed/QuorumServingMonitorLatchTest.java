// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import org.pragmatica.aether.slice.kvstore.AetherValue.QuorumHeartbeatValue;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;

import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.A;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.N;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.TIMEOUT;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.VOTERS;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.applied;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.fresh;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.monitorOver;
import static org.assertj.core.api.Assertions.assertThat;

/// #4271: the monitor's arm latch and its reversible serving gate. Armed is a one-way latch set by the first step that leaves the
/// node serving; the gate is `not armed OR serves(ORDINARY)`, and each edge of it is reported once, in order.
class QuorumServingMonitorLatchTest {
    /// e: an FSM2 core with no committed record never serves, so it never arms and its gate never closes.
    @Test
    void noCommittedRecord_quorumTimeoutTicks_neverArms_andTheGateStaysOpen() {
        var reads = new AtomicInteger();
        var monitor = QuorumServingMonitor.quorumServingMonitor(NodeSideHolder.nodeSideHolder(fresh()), () -> countedRead(reads), Runnable::run);
        var edges = edgesOf(monitor);

        tick(monitor, TIMEOUT.ticks() * 3);
        monitor.onDelivered(majority(1));
        tick(monitor, 1);

        assertThat(monitor.armed()).as("a core without a serving record never arms").isFalse();
        assertThat(monitor.gateOpen()).as("an unarmed gate is open").isTrue();
        assertThat(edges).isEmpty();
        assertThat(reads.get()).as("a gate that never closed submits no ordered read").isZero();
    }

    /// e: a committed ACTIVE record with no majority heartbeat yet is not serving: unarmed, so the boot gap stays open.
    @Test
    void activeRecordBeforeTheFirstMajorityHeartbeat_isUnarmed_andOpen() {
        var monitor = monitorOver(applied(NodePhase.ACTIVE, 2));

        tick(monitor, TIMEOUT.ticks());

        assertThat(monitor.armed()).isFalse();
        assertThat(monitor.gateOpen()).isTrue();
    }

    /// The latch is set by the first serving step and survives the halt; the gate closes on the QuorumTimeout tick and reopens
    /// on the next majority heartbeat; each edge is reported exactly once.
    @Test
    void armedMonitor_closesOnQuorumTimeout_andReopensOnTheNextMajorityHeartbeat_reportingEachEdgeOnce() {
        var monitor = monitorOver(applied(NodePhase.ACTIVE, 2));
        var edges = edgesOf(monitor);

        monitor.onDelivered(majority(1));
        assertThat(monitor.armed()).as("the first serving step arms").isTrue();
        tick(monitor, TIMEOUT.ticks() - 1);
        assertThat(monitor.gateOpen()).isTrue();
        tick(monitor, 1);
        assertThat(monitor.gateOpen()).as("QuorumTimeout ticks without a majority heartbeat close the armed gate").isFalse();
        assertThat(monitor.armed()).as("the latch survives the halt").isTrue();
        tick(monitor, TIMEOUT.ticks());
        monitor.onDelivered(majority(2));
        assertThat(monitor.gateOpen()).as("the next majority heartbeat reopens the gate").isTrue();

        assertThat(edges).as("one closing edge and one reopening edge, in order").containsExactly(false, true);
    }

    private static Promise<Option<NodePhase>> countedRead(AtomicInteger reads) {
        reads.incrementAndGet();
        return Promise.success(Option.none());
    }

    private static List<Boolean> edgesOf(QuorumServingMonitor monitor) {
        var edges = new CopyOnWriteArrayList<Boolean>();

        monitor.onGateEdge(edges::add);
        return edges;
    }

    private static QuorumHeartbeatValue majority(long slot) {
        return QuorumHeartbeatValue.quorumHeartbeatValue(slot, VOTERS, Set.of(N, A));
    }

    private static void tick(QuorumServingMonitor monitor, int count) {
        IntStream.range(0, count).forEach(_ -> monitor.onTick(TIMEOUT));
    }
}
