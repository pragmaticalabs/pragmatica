// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.fsm;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.statemachine.FsmObserver;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// The DEPARTING expiry of a drain the target acknowledged (#4457). Until its drain grace has passed the node may still answer and
/// push, so the timer must not declare it dead before that: the expiry is the grace plus the departure timeout, counted from
/// the FIRST acknowledgement. An unacknowledged drain is still withdrawn at the departure timeout, and death evidence still ends
/// either at once.
class MembershipFsmAcknowledgedDrainTest {
    private static final NodeId A = new NodeId("node-a");
    /// Cannot fire during a test.
    private static final TimeSpan NEVER = TimeSpan.timeSpan(10).minutes();
    private static final TimeSpan SHORT = TimeSpan.timeSpan(80).millis();
    private static final long CEILING_SECONDS = 10;

    @Test
    void acknowledgedDrain_pastTheDepartureTimeout_isStillDeparting() {
        var fsm = joined(SHORT, NEVER);

        fsm.onDrainRequested(A);
        fsm.onDrainAcknowledged(A);
        staysDeparting(fsm);
    }

    @Test
    void acknowledgedDrain_expiresAtGracePlusDepartureTimeout_countedFromTheAcknowledgement() {
        var departureTimeout = TimeSpan.timeSpan(1).seconds();
        var drainGrace = TimeSpan.timeSpan(500).millis();
        var fsm = joined(departureTimeout, drainGrace);
        var diedAt = deathClock(fsm);

        fsm.onDrainRequested(A);
        pause(200);
        var acknowledgedAt = System.nanoTime();

        fsm.onDrainAcknowledged(A);
        awaitState(fsm, "Dead");
        await().atMost(CEILING_SECONDS, TimeUnit.SECONDS).until(() -> diedAt.get() != 0);
        assertThat(diedAt.get() - acknowledgedAt).as("nanoseconds from the first acknowledgement to the death")
                  .isGreaterThanOrEqualTo(drainGrace.plus(departureTimeout).nanos());
    }

    @Test
    void unacknowledgedDrain_isWithdrawnAtTheDepartureTimeout_whateverTheGrace() {
        var fsm = joined(SHORT, NEVER);

        fsm.onDrainRequested(A);
        awaitState(fsm, "Member");
    }

    /// SWIM reports a death as the pair FAULTY, DEPARTED (`SwimProtocol`), and a graceful leave as DEPARTED.
    @Test
    void deathEvidence_endsAnAcknowledgedDrainAtOnce() {
        var fsm = joined(NEVER, NEVER);

        fsm.onDrainRequested(A);
        fsm.onDrainAcknowledged(A);
        fsm.onSwimFaulty(A, 1L);
        fsm.onSwimDeparted(A, 1L);
        assertThat(fsm.memberStates()).containsEntry(A, "Dead");
    }

    /// The node repeats its acknowledgement on every pong, faster than the expiry: were each one to move the expiry, a node that never
    /// halts would never expire.
    @Test
    void repeatedAcknowledgement_doesNotExtendTheExpiry() {
        var fsm = joined(TimeSpan.timeSpan(1).seconds(),
                         SHORT);

        fsm.onDrainRequested(A);
        await().pollInterval(20, TimeUnit.MILLISECONDS)
             .atMost(CEILING_SECONDS, TimeUnit.SECONDS)
             .until(() -> acknowledgeAndReadState(fsm).equals("Dead"));
    }

    /// The first timeout fires while the acknowledgement holds the member's transition guard: its task is already running, so the
    /// re-arming cannot cancel it. It must not end the drain that was just acknowledged. The departing hook runs under that guard.
    @Test
    void timeoutFiredWhileTheAcknowledgementIsApplied_doesNotEndTheDrain() {
        var fsm = joined(SHORT, NEVER);

        fsm.onEnteredDeparting((id, _) -> acknowledgeAfterTheTimeoutFired(fsm, id));
        fsm.onDrainRequested(A);
        staysDeparting(fsm);
    }

    private static void acknowledgeAfterTheTimeoutFired(MembershipFsm fsm, NodeId id) {
        pause(SHORT.millis() * 4);
        fsm.onDrainAcknowledged(id);
    }

    private static String acknowledgeAndReadState(MembershipFsm fsm) {
        fsm.onDrainAcknowledged(A);

        return fsm.memberStates()
                  .get(A);
    }

    private static void staysDeparting(MembershipFsm fsm) {
        pause(SHORT.millis() * 5);
        assertThat(fsm.memberStates()).as("five departure timeouts later").containsEntry(A, "Departing");
    }

    private static AtomicLong deathClock(MembershipFsm fsm) {
        var diedAt = new AtomicLong();

        fsm.onConfirmedDeparture(_ -> diedAt.set(System.nanoTime()));

        return diedAt;
    }

    private static void awaitState(MembershipFsm fsm, String state) {
        await().atMost(CEILING_SECONDS, TimeUnit.SECONDS)
             .untilAsserted(() -> assertThat(fsm.memberStates()).containsEntry(A, state));
    }

    private static void pause(long millis) {
        await().pollDelay(millis, TimeUnit.MILLISECONDS).atMost(CEILING_SECONDS, TimeUnit.SECONDS).until(() -> true);
    }

    private static MembershipFsm joined(TimeSpan departureTimeout, TimeSpan drainGrace) {
        var fsm = MembershipFsm.membershipFsm(FsmObserver.noop(),
                                              System::currentTimeMillis,
                                              Long.MAX_VALUE,
                                              NEVER,
                                              departureTimeout,
                                              drainGrace,
                                              NEVER);

        fsm.onSwimHealthy(A, 1L);
        fsm.onMemberDescriptor(NodeInfo.nodeInfo(A,
                                                 NodeAddress.nodeAddress("host-a", 6000).unwrap(),
                                                 Map.of(NodeInfo.LABEL_ROLE, "core")));
        assertThat(fsm.memberStates()).as("instrument: joined").containsEntry(A, "Member");

        return fsm;
    }
}
