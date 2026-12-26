// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.NodeAddress;

import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;

/// #4761: a drain waiting in the queue has no command yet. Its node is held while it is alive, and the drain bound counts from
/// the command, never from the order.
/// #4457: once the node has acknowledged the command, the bound counts from the acknowledgement, and it is the window the queue itself waits.
class OrderedDrainsQueueTest {
    private static final NodeId NODE = NodeId.nodeId("queued-1").unwrap();
    private static final long BOUND_NANOS = MembershipFsm.MIN_DRAIN_WINDOW.nanos();
    private static final long PAST_THE_ORDER_NANOS = TimeUnit.SECONDS.toNanos(60);
    private static final TimeSpan NEVER = TimeSpan.timeSpan(1).hours();

    private final AtomicLong nanos = new AtomicLong();
    private final DrainCommandRegistry registry = DrainCommandRegistry.drainCommandRegistry(nanos::get);
    private final Set<NodeId> queue = new HashSet<>();
    private final AtomicBoolean alive = new AtomicBoolean(true);
    private final AtomicReference<MembershipFsm> membership = new AtomicReference<>();

    private final TopologyAssembly.RegistryOrderedDrains drains = TopologyAssembly.RegistryOrderedDrains.registryOrderedDrains(registry,
                                                                                                                               _ -> false,
                                                                                                                               () -> queue,
                                                                                                                               _ -> alive.get(),
                                                                                                                               () -> TopologyAssembly.drainWindow(membership));

    private void command() {
        registry.projectExactly(some(DrainCommandRegistry.Head.head(NODE,
                                                                    DrainCommandRegistry.Requester.OPERATOR,
                                                                    0L,
                                                                    0L)),
                                1L);
    }

    /// A member of the production state machine, which gives the queue its window.
    private MembershipFsm joined(int splitTimeoutSeconds) {
        var fsm = MembershipFsm.membershipFsm(Long.MAX_VALUE, NEVER, TimeSpan.timeSpan(splitTimeoutSeconds).seconds(), NEVER);

        fsm.onSwimHealthy(NODE, 1L);
        fsm.onMemberDescriptor(NodeInfo.nodeInfo(NODE,
                                                 NodeAddress.nodeAddress("host-a", 6000).unwrap(),
                                                 Map.of(NodeInfo.LABEL_ROLE, "core")));
        assertThat(fsm.memberStates()).as("instrument: joined").containsEntry(NODE, "Member");
        membership.set(fsm);

        return fsm;
    }

    /// One DRAINING report, through the listener production binds to the pong fan.
    private void reported(MembershipFsm fsm) {
        DrainAssembly.drainReportListener(fsm,
                                          registry::commandAcknowledged,
                                          _ -> {}).accept(NODE);
    }

    private void pass(long seconds) {
        nanos.addAndGet(TimeUnit.SECONDS.toNanos(seconds));
    }

    private void heldForExactly(long seconds) {
        nanos.addAndGet(TimeUnit.SECONDS.toNanos(seconds) - 1);
        assertThat(drains.mayStillRun(NODE)).as("1 ns before %d s have passed", seconds).isTrue();
        nanos.incrementAndGet();
        assertThat(drains.mayStillRun(NODE)).as("%d s have passed", seconds).isFalse();
    }

    @Test
    void acknowledged_holdsForTheWindowOfTheQueueFromTheAcknowledgement_andARepeatedReportMovesNothing() {
        var fsm = joined(15);

        command();
        fsm.onDrainRequested(NODE);
        pass(14);
        reported(fsm);
        pass(20);
        reported(fsm);
        assertThat(fsm.drainWindow().nanos()).as("the wait of the queue").isEqualTo(TimeUnit.SECONDS.toNanos(45));
        heldForExactly(25);
    }

    /// The command is recorded before membership hears of the order. A report between the two starts no wait in the queue, so it starts none here.
    @Test
    void reportBeforeTheOrderReachedMembership_isNoAcknowledgement_theNextReportIs() {
        var fsm = joined(15);

        command();
        pass(14);
        reported(fsm);
        fsm.onDrainRequested(NODE);
        assertThat(fsm.holdsAcknowledgedDrain(NODE)).as("instrument: ordered, not acknowledged").isFalse();
        pass(6);
        reported(fsm);
        heldForExactly(45);
    }

    @Test
    void secondCommandOfTheNode_isAcknowledgedAnew() {
        var fsm = joined(15);

        command();
        fsm.onDrainRequested(NODE);
        reported(fsm);
        registry.projectExactly(none(), 1L);
        pass(60);
        command();
        pass(10);
        reported(fsm);
        heldForExactly(45);
    }

    @Test
    void acknowledgementWithoutACommand_holdsNothing() {
        var fsm = joined(15);

        fsm.onDrainRequested(NODE);
        reported(fsm);
        assertThat(fsm.holdsAcknowledgedDrain(NODE)).as("instrument: acknowledged in membership").isTrue();
        assertThat(drains.mayStillRun(NODE)).isFalse();
    }

    @Test
    void longSplitTimeout_holdsTheMachineAsLongAsTheQueueWaits() {
        var fsm = joined(25);

        assertThat(fsm.drainWindow().nanos()).as("the wait of the queue").isEqualTo(TimeUnit.SECONDS.toNanos(55));
        command();
        heldForExactly(55);
    }

    @Test
    void shortSplitTimeout_leavesBothWaitsAtTheLeastWindow() {
        var fsm = joined(5);

        assertThat(fsm.drainWindow().nanos()).as("the wait of the queue").isEqualTo(TimeUnit.SECONDS.toNanos(45));
        command();
        heldForExactly(45);
    }

    @Test
    void queuedAndAlive_holdsPastTheBoundCountedFromTheOrder_thenForTheBoundFromTheCommand() {
        queue.add(NODE);
        nanos.addAndGet(PAST_THE_ORDER_NANOS);
        assertThat(drains.mayStillRun(NODE)).as("queued and alive, 60 s after the order").isTrue();
        command();
        nanos.addAndGet(BOUND_NANOS - 1);
        assertThat(drains.mayStillRun(NODE)).as("within the bound of the command").isTrue();
        nanos.incrementAndGet();
        assertThat(drains.mayStillRun(NODE)).as("at the bound of the command, queued entry still open").isFalse();
    }

    /// The first drain of the id was withdrawn long ago and its time is still there: it says nothing about the drain now in the queue.
    @Test
    void queuedAgainAfterAWithdrawnDrain_isHeldWhileAlive_whateverOldTimeIsLeft() {
        command();
        registry.projectExactly(none(), 1L);
        nanos.addAndGet(BOUND_NANOS);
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
