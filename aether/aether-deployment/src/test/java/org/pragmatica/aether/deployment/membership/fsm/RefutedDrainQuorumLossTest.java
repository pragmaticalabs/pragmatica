// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.fsm;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Time;
import org.pragmatica.statemachine.FsmObserver;
import org.pragmatica.testing.ControlledTime;

import static org.assertj.core.api.Assertions.assertThat;

/// #2936 — a node that cannot write to the quorum (it says so on its SWIM self-ALIVE) is not re-admitted
/// DEPARTING→MEMBER by a refuted drain (nor reopened from DEAD by a newer incarnation) and does not pass the forward filter ([`MembershipFsm#forwardableMembers`]),
/// while a healthy node with a briefly refuted drain is re-admitted, and a reporting node is re-admitted as soon as
/// its report clears (bounded by its next strictly-newer `SwimHealthy`, which the clearing carries).
///
/// The r6 timeline (E11, 2026-11-08) is replayed on three survivors' FSMs: the future leader saw the suspect DEAD
/// before the election; the other two still held it DEPARTING (FAULTY contradicted by a live transport link) when the
/// heal let its refutation through while it reported quorum loss.
class RefutedDrainQuorumLossTest {
    private static final NodeId SUSPECT = new NodeId("f4f-1");
    private static final TimeSpan SHORT_BACKSTOP = TimeSpan.timeSpan(40).millis();
    private static final TimeSpan SHORT_DEPARTURE = TimeSpan.timeSpan(80).millis();
    private static final TimeSpan LONG_WINDOW = TimeSpan.timeSpan(30).seconds();
    private static final long NO_HINT_DECAY = Long.MAX_VALUE;

    private final Set<NodeId> reporting = ConcurrentHashMap.newKeySet();

    private final List<MembershipFsm> survivors = new ArrayList<>();

    @RegisterExtension
    final ControlledTime time = ControlledTime.controlledTime();

    /// Before the clock is released: a survivor's timers were armed on the held clock.
    @AfterEach
    void closeSurvivors() {
        survivors.forEach(MembershipFsm::close);
    }

    @Test
    void r6Timeline_quorumlessRefutation_isNotReadmittedOnAnySurvivor_norForwardable() {
        var futureLeader = survivor(LONG_WINDOW);
        var survivorThree = survivor(LONG_WINDOW);
        var survivorFour = survivor(LONG_WINDOW);
        var readmitted = new ArrayList<NodeId>();

        survivorThree.onDepartingRecovery(readmitted::add);
        survivorFour.onDepartingRecovery(readmitted::add);
        // Blackhole: the future leader co-confirms death before the election ...
        futureLeader.onSwimHealthy(SUSPECT, 1L);
        futureLeader.onSwimFaulty(SUSPECT, 1L);
        futureLeader.onLivenessGone(SUSPECT);
        time.until(() -> "Dead".equals(futureLeader.memberStates().get(SUSPECT)), TimeSpan.timeSpan(2).seconds());
        assertThat(futureLeader.memberStates()).containsEntry(SUSPECT, "Dead");
        // ... the other two only reach DEPARTING (FAULTY contradicted by a live transport link).
        enterDepartingWithoutDeath(survivorThree);
        enterDepartingWithoutDeath(survivorFour);
        // The suspect lost quorum during the blackhole; the heal lets its refutation through, carrying the report.
        reporting.add(SUSPECT);
        List.of(futureLeader, survivorThree, survivorFour).forEach(fsm -> fsm.onSwimHealthy(SUSPECT, 2L));

        assertThat(futureLeader.memberStates()).as("a quorumless refutation does not reopen a DEAD identity")
                                               .containsEntry(SUSPECT, "Dead");
        assertThat(survivorThree.memberStates()).as("refuted drain of a quorumless node: stays DEPARTING")
                                                .containsEntry(SUSPECT, "Departing");
        assertThat(survivorFour.memberStates()).containsEntry(SUSPECT, "Departing");
        assertThat(readmitted).as("no DEPARTING->MEMBER recovery edge, no DHT ring re-add").isEmpty();
        assertThat(List.of(futureLeader, survivorThree, survivorFour))
            .as("no survivor forwards to a node that cannot write to the quorum")
            .allSatisfy(fsm -> assertThat(fsm.forwardableMembers(List.of(SUSPECT))).isEmpty());
    }

    @Test
    void healthyNode_briefRefutedDrain_isReadmittedAndForwardable() {
        var survivor = survivor(LONG_WINDOW);
        var readmitted = new ArrayList<NodeId>();

        survivor.onDepartingRecovery(readmitted::add);
        enterDepartingWithoutDeath(survivor);
        survivor.onSwimHealthy(SUSPECT, 2L);

        assertThat(survivor.memberStates()).as("no report: a refuted drain re-admits as before (no false exclusion)")
                                           .containsEntry(SUSPECT, "Member");
        assertThat(readmitted).containsExactly(SUSPECT);
        assertThat(survivor.forwardableMembers(List.of(SUSPECT))).containsExactly(SUSPECT);
    }

    @Test
    void heldNode_isReadmittedOnTheRefutationThatClearsItsReport() {
        var survivor = survivor(LONG_WINDOW);
        var readmitted = new ArrayList<NodeId>();

        survivor.onDepartingRecovery(readmitted::add);
        enterDepartingWithoutDeath(survivor);
        reporting.add(SUSPECT);
        survivor.onSwimHealthy(SUSPECT, 2L);
        assertThat(survivor.memberStates()).containsEntry(SUSPECT, "Departing");
        survivor.onSwimHealthy(SUSPECT, 2L);
        assertThat(survivor.memberStates()).as("the held refutation's incarnation was recorded; a repeat is stale")
                                           .containsEntry(SUSPECT, "Departing");

        reporting.remove(SUSPECT);
        survivor.onSwimHealthy(SUSPECT, 3L);

        assertThat(survivor.memberStates()).as("quorum regained: the clearing bump re-admits at once")
                                           .containsEntry(SUSPECT, "Member");
        assertThat(readmitted).containsExactly(SUSPECT);
        assertThat(survivor.forwardableMembers(List.of(SUSPECT))).containsExactly(SUSPECT);
    }

    @Test
    void heldNode_terminalizesAtTheDepartingTimeout_andRejoinsWhenItsReportClears() {
        var survivor = survivor(SHORT_DEPARTURE);

        enterDepartingWithoutDeath(survivor);
        reporting.add(SUSPECT);
        survivor.onSwimHealthy(SUSPECT, 2L);
        time.until(() -> "Dead".equals(survivor.memberStates().get(SUSPECT)), TimeSpan.timeSpan(2).seconds());
        assertThat(survivor.memberStates()).as("held DEPARTING is not a trap").containsEntry(SUSPECT, "Dead");

        survivor.onSwimHealthy(SUSPECT, 3L);
        assertThat(survivor.memberStates()).as("a quorumless refutation does not reopen the DEAD identity")
                                           .containsEntry(SUSPECT, "Dead");

        reporting.remove(SUSPECT);
        survivor.onSwimHealthy(SUSPECT, 2L);
        assertThat(survivor.memberStates()).as("the held refutation's incarnation was recorded: a relay of it is stale")
                                           .containsEntry(SUSPECT, "Dead");
        survivor.onSwimHealthy(SUSPECT, 4L);

        assertThat(survivor.memberStates()).as("the clearing bump reopens the identity and re-admits it")
                                           .containsEntry(SUSPECT, "Member");
        assertThat(survivor.forwardableMembers(List.of(SUSPECT))).containsExactly(SUSPECT);
    }

    /// #3028 S3: the refutation was refused while the member reported quorum loss, the report then clears WITHOUT a further
    /// incarnation bump, and nothing else offers the incarnation again. The FSM re-offers it itself.
    @Test
    void rejoinRefusedDuringQuorumLoss_retriedOnRegain() {
        var survivor = survivor(SHORT_DEPARTURE);

        enterDepartingWithoutDeath(survivor);
        reporting.add(SUSPECT);
        survivor.onSwimHealthy(SUSPECT, 2L);
        time.until(() -> "Dead".equals(survivor.memberStates().get(SUSPECT)), TimeSpan.timeSpan(2).seconds());
        assertThat(survivor.memberStates()).containsEntry(SUSPECT, "Dead");
        survivor.onSwimHealthy(SUSPECT, 3L);
        assertThat(survivor.memberStates()).as("refused while the member reports quorum loss").containsEntry(SUSPECT, "Dead");

        reporting.remove(SUSPECT);

        time.until(() -> "Member".equals(survivor.memberStates().get(SUSPECT)), TimeSpan.timeSpan(6).seconds());
        assertThat(survivor.memberStates()).as("quorum regained: the refused incarnation is re-offered").containsEntry(SUSPECT, "Member");
    }

    @Test
    void rejoinRefusedDuringQuorumLoss_staysDeadWhileTheReportHolds() {
        var survivor = survivor(SHORT_DEPARTURE);

        enterDepartingWithoutDeath(survivor);
        reporting.add(SUSPECT);
        survivor.onSwimHealthy(SUSPECT, 2L);
        time.until(() -> "Dead".equals(survivor.memberStates().get(SUSPECT)), TimeSpan.timeSpan(2).seconds());
        assertThat(survivor.memberStates()).containsEntry(SUSPECT, "Dead");
        survivor.onSwimHealthy(SUSPECT, 3L);
        time.advance(TimeSpan.timeSpan(4500).millis());

        assertThat(survivor.memberStates()).as("the re-offer is refused again while the report holds").containsEntry(SUSPECT, "Dead");
    }

    /// #3028 S3 pin (mutant f9): the pending flag is released when the timer fires, so a re-offer refused AGAIN schedules
    /// the next one; otherwise the first refused re-offer ends the chain and the regained quorum is never noticed.
    @Test
    void rejoinRefusedDuringQuorumLoss_chainSurvivesARefusedReoffer() {
        var survivor = deadWhileReporting(survivor(SHORT_DEPARTURE));

        survivor.onSwimHealthy(SUSPECT, 3L);
        time.advance(TimeSpan.timeSpan(2600).millis());
        assertThat(survivor.memberStates()).as("first re-offer refused: still reporting").containsEntry(SUSPECT, "Dead");

        reporting.remove(SUSPECT);

        time.until(() -> "Member".equals(survivor.memberStates().get(SUSPECT)), TimeSpan.timeSpan(6).seconds());
        assertThat(survivor.memberStates()).as("the chain continued after the refused re-offer").containsEntry(SUSPECT, "Member");
    }

    /// #3028 S3 pin (mutant f3): an offer at or below the incarnation the identity died at is stale gossip, not a refusal
    /// to re-offer. A stale offer must not start the timer: the refused newer offer 1.4s later owns it and fires 2s
    /// after ITS offer.
    @Test
    void staleOfferWhileReporting_doesNotStartTheReofferTimer() {
        var survivor = deadWhileReporting(survivor(SHORT_DEPARTURE));

        survivor.onSwimHealthy(SUSPECT, 2L);
        time.advance(TimeSpan.timeSpan(1400).millis());
        survivor.onSwimHealthy(SUSPECT, 3L);

        var refusedAt = Time.nanos();

        reporting.remove(SUSPECT);
        time.until(() -> "Member".equals(survivor.memberStates().get(SUSPECT)), TimeSpan.timeSpan(6).seconds());

        assertThat(TimeUnit.NANOSECONDS.toMillis(Time.nanos() - refusedAt))
            .as("the timer was started by the newer offer (2s), not by the stale one 1.4s earlier")
            .isGreaterThanOrEqualTo(1500);
    }

    /// #3028 S3 pin (mutant f5): one re-offer timer per member. A second refused offer while one is pending must not
    /// start a second chain; with two chains offset by 1.4s the regained quorum would be noticed at the earlier phase.
    @Test
    void secondRefusedOffer_doesNotStartASecondChain() {
        var survivor = deadWhileReporting(survivor(SHORT_DEPARTURE));
        var start = Time.nanos();

        survivor.onSwimHealthy(SUSPECT, 3L);
        time.advance(TimeSpan.timeSpan(1400).millis());
        survivor.onSwimHealthy(SUSPECT, 4L);
        advanceUntilMillisAfter(start, 2500);
        reporting.remove(SUSPECT);
        time.until(() -> "Member".equals(survivor.memberStates().get(SUSPECT)), TimeSpan.timeSpan(8).seconds());

        assertThat(TimeUnit.NANOSECONDS.toMillis(Time.nanos() - start))
            .as("only the first chain (fires at 2s, 4s) exists: the 3.4s phase of a second chain would admit earlier")
            .isGreaterThanOrEqualTo(3800);
    }

    /// #3028 S3 pin (mutant f6): the re-offer carries the HIGHEST refused incarnation. After re-admission the
    /// member's high-water mark is that incarnation, so a DEPARTING refutation at the highest refused incarnation is
    /// not newer and does not recover it; had the lower one been kept, it would.
    @Test
    void reoffer_carriesTheHighestRefusedIncarnation() {
        var survivor = survivor(SHORT_DEPARTURE);

        deadWhileReporting(survivor);
        survivor.onSwimHealthy(SUSPECT, 4L);
        survivor.onSwimHealthy(SUSPECT, 3L);
        reporting.remove(SUSPECT);
        time.until(() -> "Member".equals(survivor.memberStates().get(SUSPECT)), TimeSpan.timeSpan(6).seconds());
        assertThat(survivor.memberStates()).containsEntry(SUSPECT, "Member");

        survivor.onSwimSuspect(SUSPECT, 1L);
        survivor.onDownHysteresisMet(SUSPECT);
        survivor.onSwimHealthy(SUSPECT, 4L);

        assertThat(survivor.memberStates().get(SUSPECT)).as("4 is not newer than the re-admitted high-water mark")
                                                        .isNotEqualTo("Member");
    }

    /// #3028 S3 pin (mutant f7): a pending re-offer is dropped when the identity left DEAD meanwhile. Here it reopens on
    /// a further bump, then turns SUSPECT; a stale re-offer of the refused incarnation would recover it to MEMBER.
    @Test
    void pendingReoffer_isDroppedWhenTheIdentityLeftDead() {
        var survivor = deadWhileReporting(survivor(SHORT_DEPARTURE));

        survivor.onSwimHealthy(SUSPECT, 3L);
        reporting.remove(SUSPECT);
        survivor.onSwimHealthy(SUSPECT, 5L);
        assertThat(survivor.memberStates()).containsEntry(SUSPECT, "Member");
        survivor.onSwimSuspect(SUSPECT, 5L);
        assertThat(survivor.memberStates()).containsEntry(SUSPECT, "Suspect");
        time.advance(TimeSpan.timeSpan(3000).millis());

        assertThat(survivor.memberStates()).as("the pending re-offer found the identity out of DEAD and did nothing")
                                           .containsEntry(SUSPECT, "Suspect");
    }

    /// v3107a F1 (design 3.6): the DEAD refusal saw the quorum-loss report, which then cleared before the arming check read it
    /// again. The refusal WAS for quorum loss and the quorum is now regained, so the refused incarnation must still be re-offered;
    /// nothing else will (the refutation is spent). At a07fe436fb nothing is armed and the identity stays DEAD for good.
    @Test
    void v3107a_reportClearsBetweenRefusalAndArming_isStillReadmitted() {
        var survivor = deadWhileReporting(survivor(SHORT_DEPARTURE));
        var firstQuery = new AtomicBoolean(true);

        reporting.clear();
        survivor.setQuorumLossReport(_ -> firstQuery.getAndSet(false));
        survivor.onSwimHealthy(SUSPECT, 3L);
        assertThat(survivor.memberStates()).as("refused at the DEAD check: the report held then").containsEntry(SUSPECT, "Dead");

        time.until(() -> "Member".equals(survivor.memberStates().get(SUSPECT)), TimeSpan.timeSpan(6).seconds());
        assertThat(survivor.memberStates()).as("quorum regained: the refused incarnation is re-offered").containsEntry(SUSPECT, "Member");
    }

    private MembershipFsm deadWhileReporting(MembershipFsm survivor) {
        enterDepartingWithoutDeath(survivor);
        reporting.add(SUSPECT);
        survivor.onSwimHealthy(SUSPECT, 2L);
        time.until(() -> "Dead".equals(survivor.memberStates().get(SUSPECT)), TimeSpan.timeSpan(2).seconds());
        assertThat(survivor.memberStates()).containsEntry(SUSPECT, "Dead");

        return survivor;
    }

    private void advanceUntilMillisAfter(long startNanos, long millis) {
        var remaining = millis - TimeUnit.NANOSECONDS.toMillis(Time.nanos() - startNanos);

        if (remaining > 0) {
            time.advance(TimeSpan.timeSpan(remaining).millis());
        }
    }

    @Test
    void reportingMember_staysReachable_butIsNotForwardable() {
        var survivor = survivor(LONG_WINDOW);

        survivor.onSwimHealthy(SUSPECT, 1L);
        reporting.add(SUSPECT);

        assertThat(survivor.reachableMembers(List.of(SUSPECT)))
            .as("reachableMembers also scopes SWIM observation: narrowing it could hide the report clearing")
            .containsExactly(SUSPECT);
        assertThat(survivor.forwardableMembers(List.of(SUSPECT))).isEmpty();
    }

    private MembershipFsm survivor(TimeSpan departureTimeout) {
        var fsm = MembershipFsm.membershipFsm(FsmObserver.noop(),
                                              Time::millis,
                                              NO_HINT_DECAY,
                                              SHORT_BACKSTOP,
                                              departureTimeout,
                                              LONG_WINDOW);

        fsm.setQuorumLossReport(reporting::contains);
        survivors.add(fsm);

        return fsm;
    }

    private static void enterDepartingWithoutDeath(MembershipFsm fsm) {
        fsm.onSwimHealthy(SUSPECT, 1L);
        fsm.onSwimSuspect(SUSPECT, 1L);
        fsm.onDownHysteresisMet(SUSPECT);
        assertThat(fsm.memberStates()).containsEntry(SUSPECT, "Departing");
    }
}
