// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.pragmatica.aether.deployment.membership.fsm.MembershipDeltaProjector;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.deployment.membership.fsm.WorkerLeaveDecision;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureCause;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.statemachine.FsmObserver;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4678: a departed worker recorded as `SELF_SHUTDOWN` is the one a core keeps answering, so that cause may come only from a drain the worker
/// acknowledged. The real membership FSM and the real delta projector produce the decision; the cause is the one the cluster FSM records.
class WorkerDepartureCauseTest {
    private static final NodeId WORKER = new NodeId("worker-1");
    private static final HlcTimestamp HLC = new HlcTimestamp(HlcTimestamp.pack(12_345L, 0), new NodeId("node-self"));
    private static final TimeSpan DRAIN_TIMEOUT = timeSpan(80).millis();
    /// Cannot pass during a test, so only the death evidence can end the drain.
    private static final TimeSpan LONG_TIMEOUT = timeSpan(30).seconds();

    private final List<WorkerLeaveDecision> leaves = new CopyOnWriteArrayList<>();
    private MembershipDeltaProjector projector;

    @BeforeEach
    void setUp() {
        projector = MembershipDeltaProjector.membershipDeltaProjector(() -> true,
                                                                      () -> 42L,
                                                                      () -> HLC,
                                                                      _ -> {},
                                                                      _ -> {},
                                                                      leaves::add,
                                                                      _ -> {},
                                                                      Runnable::run,
                                                                      SharedScheduler::schedule);
    }

    @Test
    void acknowledgedDrain_isRecordedAsSelfShutdown() {
        var fsm = fsmWithWorker(DRAIN_TIMEOUT);

        fsm.onDrainRequested(WORKER);
        fsm.onDrainAcknowledged(WORKER);
        assertThat(recordedCause()).isEqualTo(DepartureCause.SELF_SHUTDOWN);
    }

    @Test
    void unacknowledgedDrain_thenDeath_isRecordedAsWorkerLeave() {
        var fsm = fsmWithWorker(LONG_TIMEOUT);

        fsm.onDrainRequested(WORKER);
        fsm.onSwimDeparted(WORKER, 2L);
        assertThat(recordedCause()).isEqualTo(DepartureCause.WORKER_LEAVE);
    }

    @Test
    void deathWithoutDrain_isRecordedAsWorkerLeave() {
        fsmWithWorker(LONG_TIMEOUT).onSwimDeparted(WORKER, 2L);
        assertThat(recordedCause()).isEqualTo(DepartureCause.WORKER_LEAVE);
    }

    /// The mapping of `MembershipInputs.onWorkerLeave`, which lives in `aether/node`.
    private DepartureCause recordedCause() {
        await().atMost(5, TimeUnit.SECONDS)
               .untilAsserted(() -> assertThat(leaves).hasSize(1));
        var leave = leaves.getFirst();

        assertThat(leave.nodeId()).isEqualTo(WORKER);

        return new ClusterInput.WorkerLeave(leave.nodeId(), leave.commanded()).cause();
    }

    private MembershipFsm fsmWithWorker(TimeSpan departureTimeout) {
        // The drain grace is as short: an acknowledged drain ends after both together, which is at least 45 s by default (#4457).
        var fsm = MembershipFsm.membershipFsm(FsmObserver.noop(),
                                              System::currentTimeMillis,
                                              Long.MAX_VALUE,
                                              LONG_TIMEOUT,
                                              departureTimeout,
                                              departureTimeout,
                                              LONG_TIMEOUT);

        fsm.onMembershipDelta(projector::onDelta);
        fsm.onMemberDescriptor(NodeInfo.nodeInfo(WORKER,
                                                 NodeAddress.nodeAddress("host-x", 6000).unwrap(),
                                                 Map.of(NodeInfo.LABEL_ROLE, "worker")));
        fsm.onSwimHealthy(WORKER, 1L);

        return fsm;
    }
}
