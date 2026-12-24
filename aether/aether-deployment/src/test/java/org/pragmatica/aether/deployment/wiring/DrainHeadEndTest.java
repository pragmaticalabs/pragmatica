// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.util.Set;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput;
import org.pragmatica.aether.deployment.cluster.fsm2.Timing;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.RingStateValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.DrainCause;
import org.pragmatica.aether.slice.kvstore.DrainOutcome;
import org.pragmatica.aether.slice.kvstore.DrainOutcome.AtRisk;
import org.pragmatica.aether.slice.kvstore.DrainSpec;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.aether.slice.kvstore.RingFence;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.RingId;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.GLOBAL_RING_STATE;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.active;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.commit;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.commitRing;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.SELF;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// How a ring's drain head leaves `DRAINING` without its own report, through the production cluster FSM and its timers: a
/// confirmed failure is recorded `AT_RISK(HEAD_CRASHED)`, a passed deadline `AT_RISK(DRAIN_TIMEOUT)`, neither ever
/// `SAFE_HALT`. No test hands the FSM a head timeout: the leader has to produce it from what is committed. Each names its
/// failing input.
class DrainHeadEndTest {
    private static final NodeId HEAD = NodeId.nodeId("member-a").unwrap();
    private static final NodeId B = NodeId.nodeId("member-b").unwrap();
    private static final NodeId C = NodeId.nodeId("member-c").unwrap();
    private static final long HEAD_BOOT = 21L;
    private static final long HEAD_SEQ = 1L;
    /// Shorter than `Timing.drainTimeout`, so a deadline restarted from "now" instead of read from the record is told apart.
    private static final long TO_DEADLINE = 60_000L;
    private static final long DEADLINE = ClusterRig.START_WALL + TO_DEADLINE;
    private static final DrainOutcome HEAD_CRASHED = AtRisk.atRisk("HEAD_CRASHED");
    private static final DrainOutcome DRAIN_TIMEOUT = AtRisk.atRisk("DRAIN_TIMEOUT");

    /// Failing input: a majority of the voters reports the drain head failed long before its deadline, and the failure is
    /// dropped because the node is a head, or is recorded as a timeout (the two reasons swapped).
    @Test
    void confirmedFailure_ofTheDrainHead_departsItAtRiskHeadCrashed() {
        try (var rig = drainingRig()) {
            rig.activate();

            assertThat(rig.drainCommands()).as("control: the leader projects the node as the commanded head")
                                           .isNotEmpty();

            reportFailed(rig, B);
            reportFailed(rig, C);
            reportFailed(rig, SELF);

            assertThat(rig.countOf("SuspicionReported")).as("control: the leader stepped every report")
                                                        .isEqualTo(3);
            awaitHeadEnded(rig, HEAD_CRASHED, "the confirmed failure of the head ends its drain");
        }
    }

    /// Failing input: the deadline passes with the head alive and silent, and the end is recorded with another reason (the
    /// two reasons swapped, or the drain's cause and sequence).
    @Test
    void passedDeadline_ofTheDrainHead_departsItAtRiskDrainTimeout() {
        try (var rig = drainingRig()) {
            rig.activate();
            advanceWallTo(rig, DEADLINE + 1);

            awaitHeadEnded(rig, DRAIN_TIMEOUT, "the passed deadline ends the head's drain");
        }
    }

    /// Failing input: a `DRAINING` record commits while the leader is active and no timer is scheduled for its deadline.
    @Test
    void drainCommittedUnderAnActiveLeader_schedulesItsDeadlineAndFencesTheRing() {
        try (var rig = new ClusterRig()) {
            commitVoters(rig);
            rig.activate();
            commitDrain(rig);
            rig.settle();
            advanceWallTo(rig, DEADLINE - 1);

            assertThat(phaseOf(rig)).as("not ended 1 ms before the committed deadline")
                                    .isEqualTo(some(NodePhase.DRAINING));

            advanceWallTo(rig, DEADLINE + 1);

            await().untilAsserted(() -> assertThat(phaseOf(rig)).as("the leader's own timer fired at the committed deadline")
                                                                .isEqualTo(some(NodePhase.DEPARTED)));
            assertThat(fenceOf(rig)).as("the ring is fenced on the deposed head")
                                    .isEqualTo(some(RingFence.ringFence(HEAD, BootToken.bootToken(HEAD_BOOT), HEAD_SEQ)));
        }
    }

    /// Failing input: a new activation inherits no timer and arms none, or starts the drain's clock again from its own "now".
    @Test
    void leaderChangeBeforeTheDeadline_keepsTheCommittedDeadline() {
        try (var rig = drainingRig()) {
            rig.activate();
            advanceWallTo(rig, ClusterRig.START_WALL + TO_DEADLINE / 3);
            rig.interpreter.deactivate();
            rig.settle();
            rig.activate();

            assertThat(rig.countOf("Rebuild")).as("control: the second activation rebuilt the model")
                                              .isEqualTo(2);
            assertThat(phaseOf(rig)).as("the leader change alone ends no drain")
                                    .isEqualTo(some(NodePhase.DRAINING));

            advanceWallTo(rig, DEADLINE + 1);

            awaitHeadEnded(rig, DRAIN_TIMEOUT, "the new activation timed the drain from the committed deadline");
        }
    }

    /// The deadline passed while no leader was active. The bound is one reconcile tick, so a short grace after activation is
    /// allowed. Failing input: a deadline already past at activation is never armed, and the head drains for ever.
    @Test
    void deadlinePassedWithNoActiveLeader_endsTheDrainAfterActivation() {
        try (var rig = drainingRig()) {
            rig.clock.advance(TO_DEADLINE + 1);
            rig.activate();
            advanceWallTo(rig, DEADLINE + 1 + Timing.DEFAULT.tick());

            awaitHeadEnded(rig, DRAIN_TIMEOUT, "a deadline already past at activation still ends the drain");
        }
    }

    // -- fixtures ------------------------------------------------------------------------------------------------------
    /// Three `ACTIVE` voters and the ring's drain head, all committed before any activation.
    private static ClusterRig drainingRig() {
        var rig = new ClusterRig();

        commitVoters(rig);
        commitDrain(rig);
        assertThat(phaseOf(rig)).as("control: the drain is committed")
                                .isEqualTo(some(NodePhase.DRAINING));

        return rig;
    }

    private static void commitVoters(ClusterRig rig) {
        commit(rig, SELF, none(), some(active(7L)));
        commit(rig, B, none(), some(active(22L)));
        commit(rig, C, none(), some(active(23L)));
    }

    private static void commitDrain(ClusterRig rig) {
        commitRing(rig, none(), RingStateValue.ringStateValue(RingId.Global.global(), none(), HEAD_SEQ, none()).unwrap());
        commit(rig, HEAD, none(), some(draining()));
    }

    private static NodeRecordValue draining() {
        return NodeRecordValue.nodeRecordValue(1L,
                                               NodePhase.DRAINING,
                                               NodeRecordRole.CORE,
                                               none(),
                                               none(),
                                               none(),
                                               some(BootToken.bootToken(HEAD_BOOT)),
                                               some(DrainSpec.drainSpec(RingId.Global.global(),
                                                                        HEAD_SEQ,
                                                                        DEADLINE,
                                                                        DrainCause.COMMANDED)),
                                               none(),
                                               none(),
                                               ClusterRig.START_WALL,
                                               0,
                                               none());
    }

    /// `voter`'s first report, naming the drain head, delivered as the leader's report route delivers it.
    private static void reportFailed(ClusterRig rig, NodeId voter) {
        rig.interpreter.deliver(ClusterInput.SuspicionReported.suspicionReported(voter, 1L, Set.of(HEAD)));
        rig.settle();
    }

    private static void advanceWallTo(ClusterRig rig, long wallMs) {
        rig.clock.advance(wallMs - ClusterRig.START_WALL - rig.clock.nowMs);
        rig.settle();
        rig.interpreter.deliver(new ClusterInput.Flush());
        rig.settle();
    }

    private static void awaitHeadEnded(ClusterRig rig, DrainOutcome outcome, String description) {
        await().untilAsserted(() -> assertThat(headRecord(rig).flatMap(NodeRecordValue::drainOutcome)).as(description)
                                                                                                      .isEqualTo(some(outcome)));
        assertThat(phaseOf(rig)).isEqualTo(some(NodePhase.DEPARTED));
    }

    private static Option<NodePhase> phaseOf(ClusterRig rig) {
        return headRecord(rig).map(NodeRecordValue::phase);
    }

    private static Option<NodeRecordValue> headRecord(ClusterRig rig) {
        return rig.store.get(NodeRecordKey.nodeRecordKey(HEAD))
                        .map(NodeRecordValue.class::cast);
    }

    private static Option<RingFence> fenceOf(ClusterRig rig) {
        return rig.store.get(GLOBAL_RING_STATE)
                        .map(RingStateValue.class::cast)
                        .flatMap(RingStateValue::fence);
    }
}
