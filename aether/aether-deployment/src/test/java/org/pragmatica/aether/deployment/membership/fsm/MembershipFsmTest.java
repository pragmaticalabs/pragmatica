// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.fsm;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.pragmatica.aether.slice.generation.HealthHint;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.statemachine.FsmObserver;
import org.pragmatica.testing.ControlledTime;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// Verifies the LIVE membership manager ([`MembershipFsm`]) drives the per-member FSM faithfully from
/// tapped events, computes the cluster aggregate (spec §3.4 effective / would-provision / would-drain),
/// AND — as the authoritative death decision-maker (Wave 7: the SOLE membership authority; the
/// legacy FSM→PresenceSampler eviction is gone) — fires the confirmed-departure listener on every
/// fresh transition into DEAD. Promotion is edge-driven (a single SWIM
/// HealthyObserved edge promotes OBSERVED→MEMBER, up-hysteresis = 1) with a one-time formation seed;
/// confirmed eviction requires co-confirmation (SWIM-FAULTY ∧ liveness-gone) and is never undone by a
/// later seed.
class MembershipFsmTest {
    private static final NodeId A = new NodeId("node-a");
    private static final NodeId B = new NodeId("node-b");
    private static final NodeId C = new NodeId("node-c");
    /// Short terminal-eviction backstop (#131 Model C) for the existing co-confirmation tests that
    /// assert the TERMINAL DEAD outcome: with a near-zero window the deferred backstop fires almost
    /// immediately, so a co-confirmed-dead member reaches DEAD quickly and those tests poll for it via
    /// [`#awaitDead`]. The Model C nested tests use their own explicit windows (LONG to prove the
    /// SUSPECT hold, SHORT to prove the backstop fires / a recovery cancels it).
    private static final TimeSpan SHORT_BACKSTOP = TimeSpan.timeSpan(40).millis();
    /// Default suspect-hint TTL for the short-backstop factory used by [`#activeManager`] — never
    /// decay (byte-identical to the default factory), matching the pre-#131 behaviour for every hint
    /// assertion.
    private static final long NO_HINT_DECAY = Long.MAX_VALUE;

    /// Manager wired with the short Model C backstop so co-confirmed death reaches terminal DEAD
    /// promptly (polled via [`#awaitDead`]). Used by every legacy co-confirmation test; the deferral
    /// itself (the SUSPECT hold) is exercised separately by the [`ModelCBackstop`] nested tests with a
    /// LONG window. The Wave-7 DEPARTING-timeout / join-grace windows ride the production defaults
    /// (15s) — far beyond any test's lifetime, so they never interfere; [`DepartingTimeoutH2`] /
    /// [`JoinGraceReaper`] drive them explicitly with short windows.
    private static MembershipFsm activeManager() {
        return MembershipFsm.membershipFsm(FsmObserver.noop(), System::currentTimeMillis, NO_HINT_DECAY, SHORT_BACKSTOP);
    }

    /// Poll until `id` has reached terminal DEAD in `manager` (the Model C backstop has fired). Real
    /// SharedScheduler time drives the backstop, so the terminal outcome is asynchronous — every
    /// legacy co-confirmation assertion that previously read DEAD synchronously now awaits it here. The
    /// 2s ceiling is comfortably above the 40ms [`#SHORT_BACKSTOP`]; widen the ceiling (not the
    /// backstop) if real-time scheduling ever makes it flaky.
    private static void awaitDead(MembershipFsm manager, NodeId id) {
        await().atMost(2, TimeUnit.SECONDS)
             .untilAsserted(() -> assertThat(manager.memberStates()).containsEntry(id, "Dead"));
        // listeners fire after Dead, under the member transition guard; this call takes it, so emissions are delivered
        manager.onDrainAcknowledged(id);
    }

    @Nested
    class Promotion {
        @Test
        void onSwimHealthy_firstEdge_promotesToMember() {
            var manager = activeManager();

            manager.onSwimHealthy(A, 1L);
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            assertThat(manager.effective()).isEqualTo(1);
        }
    }

    @Nested
    class SuspectStillCounts {
        @Test
        void onSwimSuspect_afterMember_staysCountedThenRecovers() {
            var manager = activeManager();

            promoteToMember(manager, A);
            assertThat(manager.effective()).isEqualTo(1);
            manager.onSwimSuspect(A, 2L);
            assertThat(manager.memberStates()).containsEntry(A, "Suspect");
            assertThat(manager.effective()).isEqualTo(1);
            manager.onSwimHealthy(A, 3L);
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            assertThat(manager.effective()).isEqualTo(1);
        }
    }

    /// #275: `reachableMembers` is the source of the invoker's endpoint liveness filter. Its deliberate
    /// reading of "reachable" is NOT co-confirmed DEAD — a DEPARTING drainer and a SUSPECT member are
    /// still selectable targets (they are up and serving their in-flight work; the caller carries a
    /// per-op timeout), and only terminal DEAD is excluded. A reviewer will ask; this is the answer.
    @Nested
    class ReachableMembersForEndpointSelection {
        @Test
        void departingMember_isStillReachable() {
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onDrainRequested(A);
            assertThat(manager.memberStates()).containsEntry(A, "Departing");
            assertThat(manager.reachableMembers(List.of(A))).as("#275: a DEPARTING node is deliberately still selectable")
                      .containsExactly(A);
        }

        @Test
        void suspectMember_isStillReachable() {
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onSwimSuspect(A, 2L);
            assertThat(manager.memberStates()).containsEntry(A, "Suspect");
            assertThat(manager.reachableMembers(List.of(A))).containsExactly(A);
        }

        @Test
        void deadMember_isNotReachable() {
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onSwimFaulty(A, 4L);
            manager.onLivenessGone(A);
            awaitDead(manager, A);
            assertThat(manager.reachableMembers(List.of(A))).as("#275: only a co-confirmed DEAD node drops out of endpoint selection")
                      .isEmpty();
        }
    }

    @Nested
    class CoConfirmedEviction {
        @Test
        void onSwimFaultyPlusLivenessGone_drivesMemberToDead() {
            var manager = activeManager();

            promoteToMember(manager, A);
            assertThat(manager.effective()).isEqualTo(1);
            manager.onSwimFaulty(A, 4L);
            assertThat(manager.memberStates()).containsEntry(A, "Suspect");
            assertThat(manager.effective()).isEqualTo(1);
            manager.onLivenessGone(A);
            awaitDead(manager, A);
            assertThat(manager.memberStates()).containsEntry(A, "Dead");
            assertThat(manager.effective()).isZero();
            assertThat(manager.wouldProvision(5)).isEqualTo(5);
        }

        @Test
        void onSwimFaultyAlone_staysSuspectAndCounted() {
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onSwimFaulty(A, 4L);
            assertThat(manager.memberStates()).containsEntry(A, "Suspect");
            assertThat(manager.effective()).isEqualTo(1);
        }

        @Test
        void onLivenessGoneAlone_staysSuspectAndCounted() {
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onLivenessGone(A);
            assertThat(manager.memberStates()).containsEntry(A, "Suspect");
            assertThat(manager.effective()).isEqualTo(1);
        }
    }

    /// H2 (Wave 7) — DEPARTING is no longer an inescapable trap: a drainer that goes SILENT past the
    /// departure-timeout window terminalizes to DEAD (the REMOVED delta fires exactly once), a
    /// `SwimHealthy` carrying a STRICTLY HIGHER incarnation recovers it to MEMBER (cancelling the
    /// timeout — the delayed `Stopped` must never kill the recovered member), and mere liveness at
    /// an already-seen incarnation does NOT cancel a drain.
    @Nested
    class DepartingTimeoutH2 {
        /// The window the tests let expire.
        private static final TimeSpan FIRING_TIMEOUT = TimeSpan.timeSpan(80).millis();
        /// The grace an acknowledged drain adds to its timeout; its timing is pinned by `MembershipFsmAcknowledgedDrainTest`.
        private static final TimeSpan FIRING_DRAIN_GRACE = TimeSpan.timeSpan(80).millis();
        /// Well past [#FIRING_TIMEOUT] plus [#FIRING_DRAIN_GRACE], and the outer short backstop.
        private static final TimeSpan PAST_TIMEOUT = TimeSpan.timeSpan(240).millis();
        /// Longer than every advance a test makes.
        private static final TimeSpan LONG_TIMEOUT = TimeSpan.timeSpan(30).seconds();

        /// The test owns the clock of both timers: a stalled JVM cannot expire a drain between two of its steps.
        @RegisterExtension
        final ControlledTime time = ControlledTime.controlledTime();

        /// Runs whatever the departing timeout and the backstop decide.
        private void expire() {
            time.advance(PAST_TIMEOUT);
        }

        private static MembershipFsm departureTimeoutManager(TimeSpan departureTimeout) {
            return MembershipFsm.membershipFsm(FsmObserver.noop(),
                                               System::currentTimeMillis,
                                               NO_HINT_DECAY,
                                               SHORT_BACKSTOP,
                                               departureTimeout,
                                               FIRING_DRAIN_GRACE,
                                               LONG_TIMEOUT);
        }

        /// A drainer that went SILENT: the liveness plane reported it gone while it was DEPARTING.
        /// #1054 corrected this fixture — it used to drain and then feed NO silence evidence at all,
        /// so it specified that a target nobody had heard from was dead, which is the defect itself.
        @Test
        void departingSilence_pastTimeout_terminalizesToDeadWithSingleRemovedDelta() {
            var manager = departureTimeoutManager(FIRING_TIMEOUT);
            var deltas = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(deltas::add);
            promoteCoreMember(manager, A);
            manager.onDrainRequested(A);
            manager.onLivenessGone(A);
            assertThat(manager.memberStates()).containsEntry(A, "Departing");
            expire();
            awaitDead(manager, A);
            var removed = deltas.stream().filter(edge -> edge.kind() == MembershipDeltaEdge.Kind.REMOVED).toList();

            assertThat(removed).as("the DEPARTING-timeout death emits the REMOVED edge exactly once").hasSize(1);
            assertThat(removed.getFirst().node()).isEqualTo(A);
        }

        @Test
        void departingRecovery_newerIncarnation_returnsToMemberAndCancelsTimeout() {
            var manager = departureTimeoutManager(FIRING_TIMEOUT);

            departSilently(manager, A);
            manager.onSwimHealthy(A, 2L);
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            // Past the (cancelled) window the recovered member must still be MEMBER — the
            // delayed Stopped must never fire on a recovered member.
            expire();
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            assertThat(manager.countedMembers()).contains(A);
        }

        @Test
        void departingLiveness_sameIncarnation_staysDeparting() {
            var manager = departureTimeoutManager(LONG_TIMEOUT);

            promoteToMember(manager, A);
            manager.onDrainRequested(A);
            manager.onSwimHealthy(A, 1L);
            assertThat(manager.memberStates()).as("mere liveness at the known incarnation does not cancel a drain")
                      .containsEntry(A, "Departing");
            assertThat(manager.countedMembers()).doesNotContain(A);
        }

        /// #1054 — THE acceptance pin. The DRAIN was issued (target DEPARTING on the issuer's FSM) but
        /// never reached the target: the leader never recorded it reporting DRAINING and no death
        /// evidence arrived, so the target is a live, serving node. Expiry must withdraw the drain
        /// from the membership view — back to MEMBER, still counted — and must emit NO REMOVED edge,
        /// because REMOVED is what becomes `NodeRemoved` and the active CTM's container reap.
        @Test
        void undeliveredDrain_pastTimeoutWithNoDeathEvidence_returnsToMemberWithoutRemovedDelta() {
            var manager = departureTimeoutManager(FIRING_TIMEOUT);
            var deltas = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(deltas::add);
            promoteCoreMember(manager, A);
            manager.onDrainRequested(A);
            assertThat(manager.memberStates()).containsEntry(A, "Departing");
            expire();
            assertThat(manager.memberStates()).as("an unacknowledged drain on a target with no death evidence is withdrawn, never terminalized")
                      .containsEntry(A, "Member");
            assertThat(deltas.stream().filter(edge -> edge.kind() == MembershipDeltaEdge.Kind.REMOVED).toList()).as("no REMOVED edge — so no NodeRemoved and no container reap for a live target")
                      .isEmpty();
            assertThat(manager.countedMembers()).contains(A);
        }

        /// #1054 no-regression: a DELIVERED drain (the target acknowledged it) still terminalizes at
        /// expiry with exactly one REMOVED edge — and the halted target's later SWIM FAULTY pair lands
        /// on DEAD and adds nothing, so the departure is reaped once.
        @Test
        void acknowledgedDrain_pastTimeout_terminalizesOnceEvenAfterSwimDeathPair() {
            var manager = departureTimeoutManager(FIRING_TIMEOUT);
            var deltas = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(deltas::add);
            promoteCoreMember(manager, A);
            manager.onDrainRequested(A);
            manager.onDrainAcknowledged(A);
            expire();
            awaitDead(manager, A);
            manager.onSwimFaulty(A, 1L);
            manager.onSwimDeparted(A, 1L);
            assertThat(removedEdges(deltas)).as("an acknowledged drain is reaped exactly once").hasSize(1);
        }

        /// H2 spec pin, restored (#1054 round 2, review S6): "a node that started draining but went silent still
        /// terminalizes". The drainee acknowledged the DRAIN once and then went silent — no further pong, no
        /// liveness loss, no SWIM verdict, exactly what a halted drainee looks like to the leader before death
        /// evidence lands. The latched acknowledgement is what separates it from a DRAIN that never arrived.
        @Test
        void acknowledgedThenSilentDrainer_pastTimeout_terminalizesToDeadWithSingleRemovedDelta() {
            var manager = departureTimeoutManager(FIRING_TIMEOUT);
            var deltas = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(deltas::add);
            promoteCoreMember(manager, A);
            manager.onDrainRequested(A);
            manager.onDrainAcknowledged(A);
            expire();
            awaitDead(manager, A);
            assertThat(removedEdges(deltas)).as("an acknowledged, silent drainer is removed exactly once").hasSize(1);
        }

        /// #3374: the end of an acknowledged drain is the one death the leader does not have to wait out.
        @Test
        void acknowledgedDrain_thenDead_removedEdgeIsCommanded() {
            var manager = departureTimeoutManager(FIRING_TIMEOUT);
            var deltas = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(deltas::add);
            promoteCoreMember(manager, A);
            manager.onDrainRequested(A);
            manager.onDrainAcknowledged(A);
            expire();
            awaitDead(manager, A);
            assertThat(removedEdges(deltas)).extracting(MembershipDeltaEdge::commanded).containsExactly(true);
        }

        /// #3374: a member nobody saw acknowledge its drain may still run, so its death reads as Dead.
        @Test
        void unacknowledgedDrain_thenDead_removedEdgeIsNotCommanded() {
            var manager = departureTimeoutManager(LONG_TIMEOUT);
            var deltas = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(deltas::add);
            promoteCoreMember(manager, A);
            manager.onDrainRequested(A);
            manager.onSwimDeparted(A, 2L);
            awaitDead(manager, A);
            assertThat(removedEdges(deltas)).extracting(MembershipDeltaEdge::commanded).containsExactly(false);
        }

        /// #4648 with #3374: a sign of life after the acknowledgement does not reopen the drain, so the death that follows carries no
        /// hold: the edge is commanded and the record stays closed.
        @Test
        void acknowledgedDrain_signOfLifeThenDead_recordStaysClosedAndRemovedEdgeIsCommanded() {
            var manager = departureTimeoutManager(FIRING_TIMEOUT);
            var deltas = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(deltas::add);
            promoteCoreMember(manager, A);
            manager.onDrainRequested(A);
            manager.onDrainAcknowledged(A);
            manager.onSwimHealthy(A, 2L);
            manager.onSwimFaulty(A, 3L);
            manager.onLivenessGone(A);
            assertThat(manager.memberStates()).as("the acknowledged drain goes on").containsEntry(A, "Departing");
            expire();
            awaitDead(manager, A);
            manager.onSwimHealthy(A, 4L);
            assertThat(manager.memberStates()).as("the record stays closed").containsEntry(A, "Dead");
            assertThat(removedEdges(deltas)).extracting(MembershipDeltaEdge::commanded).containsExactly(true);
        }

        /// #4648: an acknowledged drain is not undone by the drainee's own refutation, neither while it departs nor after its
        /// record ended: the DEAD edge carries the incarnation learned meanwhile, and no later one reopens the record. The
        /// process is on its way out; a NEW process under this node id is refused by its boot token before it gets here.
        @Test
        void acknowledgedDrain_newerIncarnations_neverCountAgain() {
            var manager = departureTimeoutManager(FIRING_TIMEOUT);
            var deltas = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(deltas::add);
            promoteCoreMember(manager, A);
            manager.onDrainRequested(A);
            manager.onDrainAcknowledged(A);
            manager.onSwimHealthy(A, 2L);
            assertThat(manager.memberStates()).containsEntry(A, "Departing");
            assertThat(manager.countedMembers()).doesNotContain(A);
            expire();
            awaitDead(manager, A);
            assertThat(manager.deadLifeOf(A)).isEqualTo(Option.some(2L));
            manager.onSwimHealthy(A, 3L);
            assertThat(manager.memberStates()).as("an ordered, acknowledged end is final").containsEntry(A, "Dead");
            assertThat(manager.pendingTimerCount()).as("a final record re-offers no refused rejoin").isZero();
            assertThat(removedEdges(deltas)).hasSize(1);
        }

        /// #4648: SWIM peers can still relay a refutation of the drained process after it exited. The incarnation is newer than the one
        /// it died at, but the drain was acknowledged, so the record stays DEAD.
        @Test
        void acknowledgedDrain_refutationRelayedAfterTheProcessExited_doesNotReopenTheDeadRecord() {
            var manager = departureTimeoutManager(LONG_TIMEOUT);
            var deltas = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(deltas::add);
            promoteCoreMember(manager, A);
            manager.onDrainRequested(A);
            manager.onDrainAcknowledged(A);
            manager.onLivenessGone(A);
            manager.onSwimFaulty(A, 1L);
            expire();
            awaitDead(manager, A);
            assertThat(manager.deadLifeOf(A)).as("arming: the relayed incarnation is a newer one")
                      .isEqualTo(Option.some(1L));
            manager.onSwimHealthy(A, 2L);
            assertThat(manager.memberStates()).containsEntry(A, "Dead");
            assertThat(manager.countedMembers()).doesNotContain(A);
            assertThat(removedEdges(deltas)).hasSize(1);
        }

        /// #4648: the way back of a drain that never reached its target is the withdrawal at expiry, not the refutation.
        @Test
        void unacknowledgedDrain_newerIncarnation_returnsToMemberOnlyAtTheTimeout() {
            var manager = departureTimeoutManager(FIRING_TIMEOUT);
            var deltas = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(deltas::add);
            promoteCoreMember(manager, A);
            manager.onDrainRequested(A);
            manager.onSwimHealthy(A, 2L);
            assertThat(manager.countedMembers()).as("not counted while the order stands").doesNotContain(A);
            expire();
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            assertThat(removedEdges(deltas)).isEmpty();
        }

        /// #4648, the whole sequence of a cut link that heals AFTER the timeout: ordered, cut before the DRAIN arrived, dead on
        /// both planes, link back, suspicion refuted. The same process is not refused by its boot token and holds no order
        /// any more, so its newer incarnation brings it back: one removal, then a fresh join.
        @Test
        void unacknowledgedDrain_cutAndHealedAfterDeath_comesBack() {
            var manager = departureTimeoutManager(FIRING_TIMEOUT);
            var deltas = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(deltas::add);
            manager.onPeerConnected(A);
            promoteCoreMember(manager, A);
            manager.onDrainRequested(A);
            manager.onLivenessGone(A);
            manager.onSwimSuspect(A, 1L);
            manager.onSwimFaulty(A, 1L);
            expire();
            awaitDead(manager, A);
            manager.onPeerConnected(A);
            manager.onSwimHealthy(A, 2L);
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            assertThat(deltas).extracting(MembershipDeltaEdge::kind)
                      .containsExactly(MembershipDeltaEdge.Kind.JOINED,
                                       MembershipDeltaEdge.Kind.REMOVED,
                                       MembershipDeltaEdge.Kind.JOINED);
        }

        /// #4648, the whole sequence of a cut link that heals BEFORE the timeout: the newer incarnation contradicts the death
        /// evidence seen before it, so the expiry withdraws the drain that never arrived. The node is not counted until then,
        /// is never removed, and returns to the ring once.
        @Test
        void unacknowledgedDrain_cutAndHealedBeforeTimeout_isWithdrawnToMember() {
            var manager = departureTimeoutManager(FIRING_TIMEOUT);
            var deltas = new ArrayList<MembershipDeltaEdge>();
            var recovered = new ArrayList<NodeId>();

            manager.onMembershipDelta(deltas::add);
            manager.onDepartingRecovery(recovered::add);
            manager.onPeerConnected(A);
            promoteCoreMember(manager, A);
            manager.onDrainRequested(A);
            manager.onLivenessGone(A);
            manager.onSwimSuspect(A, 1L);
            manager.onSwimFaulty(A, 1L);
            manager.onPeerConnected(A);
            manager.onSwimHealthy(A, 2L);
            assertThat(manager.memberStates()).containsEntry(A, "Departing");
            assertThat(manager.countedMembers()).doesNotContain(A);
            expire();
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            assertThat(removedEdges(deltas)).isEmpty();
            assertThat(recovered).containsExactly(A);
        }

        /// #4648: a member whose drain was ordered before its first sighting never counted, so there is no MEMBER to go back
        /// to until it is seen alive. Seen alive and never having got the order, it joins at the expiry instead of dying.
        @Test
        void unacknowledgedDrainOfObserved_seenAliveWhileDeparting_joinsAtTheTimeout() {
            var manager = departureTimeoutManager(FIRING_TIMEOUT);
            var deltas = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(deltas::add);
            manager.onMemberDescriptor(coreNodeInfo(A));
            manager.onDrainRequested(A);
            manager.onSwimHealthy(A, 1L);
            assertThat(manager.memberStates()).containsEntry(A, "Departing");
            expire();
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            assertThat(deltas).extracting(MembershipDeltaEdge::kind).containsExactly(MembershipDeltaEdge.Kind.JOINED);
        }

        /// #4648: the finality belongs to the ordered departure alone. A member whose earlier drain was withdrawn and which
        /// is later declared dead by mistake still comes back, even if that drain was acknowledged late.
        @Test
        void withdrawnDrain_laterMistakenDeath_newerIncarnationComesBack() {
            var manager = departureTimeoutManager(FIRING_TIMEOUT);

            promoteCoreMember(manager, A);
            manager.onDrainRequested(A);
            expire();
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            manager.onDrainAcknowledged(A);
            manager.onSwimSuspect(A, 1L);
            manager.onDownHysteresisMet(A);
            expire();
            awaitDead(manager, A);
            manager.onSwimHealthy(A, 2L);
            assertThat(manager.memberStates()).containsEntry(A, "Member");
        }

        /// #4648: the DRAIN reached its target after the withdrawal, so the acknowledgement finds MEMBER and changes nothing. The
        /// drained process then exits, and the member ends once, on the death evidence of a stopped node.
        @Test
        void withdrawnDrain_lateAcknowledgement_endsOnceThroughFaulty() {
            var manager = departureTimeoutManager(FIRING_TIMEOUT);
            var deltas = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(deltas::add);
            promoteCoreMember(manager, A);
            manager.onDrainRequested(A);
            expire();
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            manager.onDrainAcknowledged(A);
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            manager.onLivenessGone(A);
            manager.onSwimFaulty(A, 1L);
            expire();
            awaitDead(manager, A);
            assertThat(removedEdges(deltas)).hasSize(1);
        }

        /// Latch reset rule, new episode: an acknowledgement observed BEFORE the drain (a target already
        /// reporting DRAINING for another reason, or a stale report) cannot pre-arm the episode that follows.
        @Test
        void drainAcknowledgement_observedBeforeTheDrain_doesNotPreArmTheEpisode() {
            var manager = departureTimeoutManager(FIRING_TIMEOUT);
            var deltas = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(deltas::add);
            promoteCoreMember(manager, A);
            manager.onDrainAcknowledged(A);
            manager.onDrainRequested(A);
            expire();
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            assertThat(removedEdges(deltas)).isEmpty();
        }

        /// A `DRAINING` pong alone is not membership evidence: acknowledging an id this FSM never observed must
        /// not create tracking for it (which would arm a join-grace reaper for a node nobody saw).
        @Test
        void onDrainAcknowledged_untrackedId_createsNoTracking() {
            var manager = departureTimeoutManager(FIRING_TIMEOUT);

            manager.onDrainAcknowledged(B);
            assertThat(manager.memberStates()).doesNotContainKey(B);
        }

        /// #1054 — a withdrawn drain whose DRAIN is delivered LATER (the link recovered): the target
        /// drains, halts, and SWIM's FAULTY pair takes it MEMBER → DEAD with exactly one REMOVED edge.
        /// Withdrawal moves the reap to SWIM's death edge; it never loses or duplicates it.
        @Test
        void withdrawnDrain_laterDeliveredAndHalted_reachesDeadWithSingleRemovedDelta() {
            var manager = departureTimeoutManager(FIRING_TIMEOUT);
            var deltas = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(deltas::add);
            promoteCoreMember(manager, A);
            manager.onDrainRequested(A);
            expire();
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            manager.onSwimFaulty(A, 1L);
            manager.onSwimDeparted(A, 1L);
            assertThat(manager.memberStates()).containsEntry(A, "Dead");
            assertThat(removedEdges(deltas)).as("the late SWIM death is the single removal").hasSize(1);
        }

        /// #1054 — SWIM FAULTY observed while DEPARTING is death evidence: the unacknowledged drain is
        /// terminalized, not withdrawn.
        @Test
        void unacknowledgedDrain_swimFaultyWhileDeparting_terminalizesToDead() {
            var manager = departureTimeoutManager(FIRING_TIMEOUT);

            promoteToMember(manager, A);
            manager.onDrainRequested(A);
            manager.onSwimFaulty(A, 2L);
            assertThat(manager.memberStates()).containsEntry(A, "Departing");
            expire();
            awaitDead(manager, A);
        }

        /// #1054 — transport may VETO a death, never promote (the join-grace reaper's rule): a
        /// liveness loss followed by a re-established link is NOT death evidence, so an
        /// unacknowledged drain on a reconnected target is still withdrawn.
        @Test
        void unacknowledgedDrain_livenessLostThenReconnected_returnsToMember() {
            var manager = departureTimeoutManager(FIRING_TIMEOUT);
            var deltas = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(deltas::add);
            promoteCoreMember(manager, A);
            manager.onDrainRequested(A);
            manager.onLivenessGone(A);
            manager.onPeerConnected(A);
            expire();
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            assertThat(removedEdges(deltas)).isEmpty();
        }

        /// #1054 scope: withdrawal returns a member to where it counted, so a drain issued BEFORE the
        /// member ever joined is never withdrawn into MEMBER — it terminalizes as before (and, never
        /// having joined, emits no REMOVED edge).
        @Test
        void drainBeforePromotion_pastTimeout_neverWithdrawnIntoMember() {
            var manager = departureTimeoutManager(FIRING_TIMEOUT);

            manager.onDrainRequested(A);
            assertThat(manager.memberStates()).containsEntry(A, "Departing");
            expire();
            awaitDead(manager, A);
            assertThat(manager.countedMembers()).doesNotContain(A);
        }

        /// #1054 scope: only a DRAIN-initiated departure can be withdrawn. A sustained-absence
        /// departure (SUSPECT → DEPARTING on `DownHysteresisMet`) carries no DRAIN to acknowledge and
        /// still terminalizes at expiry with exactly one REMOVED edge.
        @Test
        void sustainedAbsenceDeparture_pastTimeout_stillTerminalizesWithSingleRemovedDelta() {
            var manager = departureTimeoutManager(FIRING_TIMEOUT);
            var deltas = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(deltas::add);
            promoteCoreMember(manager, A);
            manager.onSwimSuspect(A, 2L);
            manager.onDownHysteresisMet(A);
            assertThat(manager.memberStates()).containsEntry(A, "Departing");
            expire();
            awaitDead(manager, A);
            assertThat(removedEdges(deltas)).hasSize(1);
        }

        private static List<MembershipDeltaEdge> removedEdges(List<MembershipDeltaEdge> deltas) {
            return deltas.stream()
                         .filter(edge -> edge.kind() == MembershipDeltaEdge.Kind.REMOVED)
                         .toList();
        }
    }

    /// #4648: a drain ordered while the member already departs from silence, on a clock the test owns.
    @Nested
    class OrderDuringSilentDeparture {
        private static final TimeSpan DEPARTURE_TIMEOUT = TimeSpan.timeSpan(1000).millis();
        private static final TimeSpan DRAIN_GRACE = TimeSpan.timeSpan(500).millis();
        private static final TimeSpan LONG = TimeSpan.timeSpan(1).hours();

        @RegisterExtension
        final ControlledTime time = ControlledTime.controlledTime();

        private MembershipFsm manager;

        @BeforeEach
        void departFromSilence() {
            manager = MembershipFsm.membershipFsm(FsmObserver.noop(),
                                                  System::currentTimeMillis,
                                                  NO_HINT_DECAY,
                                                  LONG,
                                                  DEPARTURE_TIMEOUT,
                                                  DRAIN_GRACE,
                                                  LONG);
            promoteCoreMember(manager, A);
            manager.onSwimSuspect(A, 1L);
            manager.onDownHysteresisMet(A);
            assertThat(manager.memberStates()).containsEntry(A, "Departing");
        }

        @Test
        void silenceThenOrder_newerIncarnation_staysDeparting() {
            manager.onDrainRequested(A);
            manager.onSwimHealthy(A, 2L);
            assertThat(manager.memberStates()).containsEntry(A, "Departing");
        }

        @Test
        void silenceThenOrder_restartsTheDepartingTimeout() {
            time.advance(TimeSpan.timeSpan(600).millis());
            manager.onDrainRequested(A);
            time.advance(TimeSpan.timeSpan(900).millis());
            assertThat(manager.memberStates()).as("past the deadline of the silence, before the one of the order")
                      .containsEntry(A, "Departing");
            time.advance(TimeSpan.timeSpan(200).millis());
            assertThat(manager.memberStates()).as("unacknowledged and without death evidence: withdrawn")
                      .containsEntry(A, "Member");
        }

        @Test
        void silenceThenRepeatedOrder_doesNotMoveTheDeadline() {
            manager.onDrainRequested(A);
            time.advance(TimeSpan.timeSpan(600).millis());
            manager.onDrainRequested(A);
            time.advance(TimeSpan.timeSpan(300).millis());
            manager.onDrainRequested(A);
            assertThat(manager.memberStates()).containsEntry(A, "Departing");
            time.advance(TimeSpan.timeSpan(200).millis());
            assertThat(manager.memberStates()).containsEntry(A, "Member");
        }

        @Test
        void silenceThenAcknowledgedOrder_isFinal() {
            manager.onDrainRequested(A);
            manager.onDrainAcknowledged(A);
            manager.onDrainRequested(A);
            time.advance(TimeSpan.timeSpan(1100).millis());
            assertThat(manager.memberStates()).as("the acknowledged drain still has its grace").containsEntry(A, "Departing");
            time.advance(TimeSpan.timeSpan(500).millis());
            manager.onSwimHealthy(A, 2L);
            assertThat(manager.memberStates()).containsEntry(A, "Dead");
        }
    }

    /// H3 (Wave 7) — symmetric death-flag clearing: ANY recovery to MEMBER clears the
    /// co-confirmation flags, so the next death path needs FRESH two-plane evidence — a stale
    /// single-plane flag from before the recovery can never pair with a later opposite-plane
    /// signal.
    @Nested
    class DeathFlagClearingH3 {
        @Test
        void suspectRecovery_clearsSwimFaultyFlag_nextDeathNeedsFreshEvidence() {
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onSwimFaulty(A, 2L);
            assertThat(manager.memberStates()).containsEntry(A, "Suspect");
            manager.onSwimHealthy(A, 3L);
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            manager.onLivenessGone(A);
            assertThat(manager.memberStates()).containsEntry(A, "Suspect");
            // Past the (short) backstop window: had the stale swimFaulty flag survived the
            // recovery, the pair would have armed the backstop and terminalized — it must not.
            await().pollDelay(SHORT_BACKSTOP.millis() * 3,
                              TimeUnit.MILLISECONDS)
                 .atMost(2, TimeUnit.SECONDS)
                 .untilAsserted(() -> assertThat(manager.memberStates()).containsEntry(A, "Suspect"));
            assertThat(manager.countedMembers()).contains(A);
        }

        @Test
        void departingRecovery_clearsFlags_nextDeathNeedsFreshEvidence() {
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onSwimFaulty(A, 2L);
            manager.onDownHysteresisMet(A);
            assertThat(manager.memberStates()).containsEntry(A, "Departing");
            manager.onSwimHealthy(A, 3L);
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            manager.onLivenessGone(A);
            await().pollDelay(SHORT_BACKSTOP.millis() * 3,
                              TimeUnit.MILLISECONDS)
                 .atMost(2, TimeUnit.SECONDS)
                 .untilAsserted(() -> assertThat(manager.memberStates()).containsEntry(A, "Suspect"));
            assertThat(manager.countedMembers()).contains(A);
        }
    }

    /// Death-ward boundary rule (Wave 7, ratified): transport may report DEATH, never LIFE — a
    /// `PeerConnected` on a SWIM-suspected member must NOT revive it; recovery goes only through
    /// the SWIM probe-ack authority (`SwimHealthy`) or presence hysteresis (`UpHysteresisMet`).
    @Nested
    class TransportDeathWard {
        @Test
        void onPeerConnected_suspectMember_staysSuspect() {
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onSwimSuspect(A, 2L);
            assertThat(manager.memberStates()).containsEntry(A, "Suspect");
            manager.onPeerConnected(A);
            assertThat(manager.memberStates()).containsEntry(A, "Suspect");
            assertThat(manager.countedMembers()).as("SUSPECT still counts — no count perturbation").contains(A);
        }

        @Test
        void onPeerConnected_thenSwimHealthy_recoversViaSwimAuthority() {
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onLivenessGone(A);
            manager.onPeerConnected(A);
            assertThat(manager.memberStates()).containsEntry(A, "Suspect");
            manager.onSwimHealthy(A, 2L);
            assertThat(manager.memberStates()).containsEntry(A, "Member");
        }
    }

    /// M10 (Wave 7) — operator/controller drain routed THROUGH the FSM: [`MembershipFsm#onDrainRequested`]
    /// drives OBSERVED/MEMBER/SUSPECT → DEPARTING (out of the counted set); DEAD ignores it.
    @Nested
    class DrainRequestIngress {
        @Test
        void onDrainRequested_member_transitionsToDepartingAndStopsCounting() {
            var manager = activeManager();

            promoteToMember(manager, A);
            assertThat(manager.effective()).isEqualTo(1);
            manager.onDrainRequested(A);
            assertThat(manager.memberStates()).containsEntry(A, "Departing");
            assertThat(manager.countedMembers()).doesNotContain(A);
            assertThat(manager.effective()).isZero();
        }

        @Test
        void onDrainRequested_thenGracefulDeparted_reachesDeadOnce() {
            var manager = activeManager();
            var fired = new ArrayList<NodeId>();

            manager.onConfirmedDeparture(fired::add);
            promoteToMember(manager, A);
            manager.onDrainRequested(A);
            manager.onSwimDeparted(A, 2L);
            assertThat(manager.memberStates()).containsEntry(A, "Dead");
            assertThat(fired).containsExactly(A);
        }

        @Test
        void onDrainRequested_deadMember_isIgnored() {
            var manager = activeManager();

            driveToDead(manager, A, 4L);
            manager.onDrainRequested(A);
            assertThat(manager.memberStates()).containsEntry(A, "Dead");
        }
    }

    /// seed-500 part 2 — the DEPARTING-edge listener ([`MembershipFsm#onEnteredDeparting`]) wired
    /// in AetherNode to the DHT ring-prune. It fires ONCE per fresh edge INTO DEPARTING, for the
    /// deliberate-departure ingresses (`DrainRequested` / graceful `SwimDeparted` /
    /// `DownHysteresisMet`) and NEVER for a transient transport-doubt flap — which only reaches
    /// SUSPECT in the [`MembershipState`] table, never DEPARTING. The fix that proves the SAFETY
    /// landmine (the reverted `d3e54717e` pruned on every `PeerDisconnected`): the prune side
    /// effect cannot be reached by a QUIC flap because the flap never enters DEPARTING.
    @Nested
    class DepartingEdgePrune {
        @Test
        void onDrainRequested_firesDepartingListenerOnceWithId() {
            var manager = activeManager();
            var pruned = new ArrayList<NodeId>();

            manager.onEnteredDeparting((id, _) -> pruned.add(id));
            promoteToMember(manager, A);
            manager.onDrainRequested(A);
            assertThat(manager.memberStates()).containsEntry(A, "Departing");
            assertThat(pruned).containsExactly(A);
        }

        /// #4457: the DHT only records a drain but prunes its ring for the other two, so the edge must carry its cause.
        @Test
        void departingListener_receivesTheEventThatCausedTheEdge() {
            var manager = activeManager();
            var causes = new HashMap<NodeId, MembershipEvent>();

            manager.onEnteredDeparting(causes::put);
            List.of(A, B, C).forEach(id -> promoteToMember(manager, id));
            manager.onDrainRequested(A);
            manager.onSwimDeparted(B, 2L);
            manager.onSwimSuspect(C, 2L);
            manager.onDownHysteresisMet(C);

            assertThat(causes.get(A)).isInstanceOf(MembershipEvent.DrainRequested.class);
            assertThat(causes.get(B)).isInstanceOf(MembershipEvent.SwimDeparted.class);
            assertThat(causes.get(C)).isInstanceOf(MembershipEvent.DownHysteresisMet.class);
        }

        @Test
        void gracefulSwimDeparted_firesDepartingListenerOnce() {
            var manager = activeManager();
            var pruned = new ArrayList<NodeId>();

            manager.onEnteredDeparting((id, _) -> pruned.add(id));
            promoteToMember(manager, A);
            manager.onSwimDeparted(A, 2L);
            assertThat(pruned).containsExactly(A);
        }

        @Test
        void sustainedAbsenceDownHysteresis_firesDepartingListenerOnce() {
            var manager = activeManager();
            var pruned = new ArrayList<NodeId>();

            manager.onEnteredDeparting((id, _) -> pruned.add(id));
            promoteToMember(manager, A);
            manager.onSwimSuspect(A, 2L);
            assertThat(manager.memberStates()).containsEntry(A, "Suspect");
            manager.onDownHysteresisMet(A);
            assertThat(manager.memberStates()).containsEntry(A, "Departing");
            assertThat(pruned).containsExactly(A);
        }

        @Test
        void drainThenDead_firesDepartingListenerExactlyOnce_idempotentWithDeadEdge() {
            var manager = activeManager();
            var pruned = new ArrayList<NodeId>();
            var dead = new ArrayList<NodeId>();

            manager.onEnteredDeparting((id, _) -> pruned.add(id));
            manager.onConfirmedDeparture(dead::add);
            promoteToMember(manager, A);
            manager.onDrainRequested(A);
            manager.onSwimDeparted(A, 2L);
            assertThat(manager.memberStates()).containsEntry(A, "Dead");
            assertThat(pruned).as("the DEPARTING prune fires once at the drain edge").containsExactly(A);
            assertThat(dead).as("the DEAD edge fires the death hook, not a second DEPARTING prune").containsExactly(A);
        }

        @Test
        void transientSwimSuspect_doesNotFireDepartingListener() {
            var manager = activeManager();
            var pruned = new ArrayList<NodeId>();

            manager.onEnteredDeparting((id, _) -> pruned.add(id));
            promoteToMember(manager, A);
            manager.onSwimSuspect(A, 2L);
            assertThat(manager.memberStates()).containsEntry(A, "Suspect");
            assertThat(pruned).as("a transient SWIM-suspect flap reaches SUSPECT, never DEPARTING").isEmpty();
        }

        @Test
        void transientPeerDisconnect_doesNotFireDepartingListener() {
            var manager = activeManager();
            var pruned = new ArrayList<NodeId>();

            manager.onEnteredDeparting((id, _) -> pruned.add(id));
            promoteToMember(manager, A);
            manager.onPeerDisconnected(A);
            assertThat(manager.memberStates()).containsEntry(A, "Suspect");
            assertThat(pruned).as("a transient QUIC drop reaches SUSPECT, never DEPARTING — no storm").isEmpty();
        }

        @Test
        void transientLivenessGone_doesNotFireDepartingListener() {
            var manager = activeManager();
            var pruned = new ArrayList<NodeId>();

            manager.onEnteredDeparting((id, _) -> pruned.add(id));
            promoteToMember(manager, A);
            manager.onLivenessGone(A);
            assertThat(manager.memberStates()).containsEntry(A, "Suspect");
            assertThat(pruned).as("a bare liveness-gone reaches SUSPECT, never DEPARTING").isEmpty();
        }

        @Test
        void suspectRecoversToMember_neverFiresDepartingListener() {
            var manager = activeManager();
            var pruned = new ArrayList<NodeId>();

            manager.onEnteredDeparting((id, _) -> pruned.add(id));
            promoteToMember(manager, A);
            manager.onSwimSuspect(A, 2L);
            manager.onSwimHealthy(A, 3L);
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            assertThat(pruned).as("a flap-then-recover never touches DEPARTING").isEmpty();
        }
    }

    /// seed-500 part 2 (symmetry fix) — the DEPARTING-RECOVERY listener
    /// ([`MembershipFsm#onDepartingRecovery`]) wired in AetherNode to the DHT ring RE-ADD. It fires
    /// ONCE per fresh DEPARTING→MEMBER recovery (`recoverFromDepartingIfNewer`: a strictly-newer
    /// incarnation refuting a departure from silence), undoing the [`#onEnteredDeparting`] ring prune. It is scoped
    /// to that recovery edge ONLY: a normal OBSERVED→MEMBER join (already covered by
    /// JOINED→`NodeJoined`→`onNodeJoined`) and a SUSPECT→MEMBER flap-recovery (never pruned) do NOT
    /// fire it, and a same-incarnation liveness in DEPARTING (no recovery) does not either.
    @Nested
    class DepartingRecoveryRingReadd {
        @Test
        void silentDepartureThenNewerIncarnation_firesRecoveryListenerOnceWithId() {
            var manager = activeManager();
            var recovered = new ArrayList<NodeId>();

            manager.onDepartingRecovery(recovered::add);
            departSilently(manager, A);
            manager.onSwimHealthy(A, 2L);
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            assertThat(recovered).as("the DEPARTING→MEMBER recovery re-adds to the ring once").containsExactly(A);
        }

        /// #4648: a refuted ORDERED drain does not recover, so the ring stays pruned of the drainer.
        @Test
        void orderedDrainThenNewerIncarnation_neverFiresRecoveryListener() {
            var manager = activeManager();
            var recovered = new ArrayList<NodeId>();

            manager.onDepartingRecovery(recovered::add);
            promoteToMember(manager, A);
            manager.onDrainRequested(A);
            manager.onSwimHealthy(A, 2L);
            assertThat(manager.memberStates()).containsEntry(A, "Departing");
            assertThat(recovered).isEmpty();
        }

        @Test
        void drainThenSameIncarnation_staysDeparting_neverFiresRecoveryListener() {
            var manager = activeManager();
            var recovered = new ArrayList<NodeId>();

            manager.onDepartingRecovery(recovered::add);
            promoteToMember(manager, A);
            manager.onDrainRequested(A);
            manager.onSwimHealthy(A, 1L);
            assertThat(manager.memberStates()).as("a same-incarnation liveness does not cancel the drain")
                      .containsEntry(A, "Departing");
            assertThat(recovered).as("no recovery edge, no ring re-add").isEmpty();
        }

        @Test
        void normalJoin_neverFiresRecoveryListener() {
            var manager = activeManager();
            var recovered = new ArrayList<NodeId>();

            manager.onDepartingRecovery(recovered::add);
            promoteToMember(manager, A);
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            assertThat(recovered).as("a normal OBSERVED→MEMBER join rides NodeJoined, not the recovery edge").isEmpty();
        }

        @Test
        void suspectFlapRecovery_neverFiresRecoveryListener() {
            var manager = activeManager();
            var recovered = new ArrayList<NodeId>();

            manager.onDepartingRecovery(recovered::add);
            promoteToMember(manager, A);
            manager.onSwimSuspect(A, 2L);
            manager.onSwimHealthy(A, 3L);
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            assertThat(recovered).as("a SUSPECT→MEMBER flap was never pruned, so no ring re-add").isEmpty();
        }

        @Test
        void prunedThenRecovered_pruneFiresOnce_recoveryFiresOnce_symmetric() {
            var manager = activeManager();
            var pruned = new ArrayList<NodeId>();
            var recovered = new ArrayList<NodeId>();

            manager.onEnteredDeparting((id, _) -> pruned.add(id));
            manager.onDepartingRecovery(recovered::add);
            departSilently(manager, A);
            manager.onSwimHealthy(A, 2L);
            assertThat(pruned).as("pruned once on the DEPARTING edge").containsExactly(A);
            assertThat(recovered).as("re-added once on the recovery edge — symmetric").containsExactly(A);
        }

        /// #4648: while the order stands, a core drained while still OBSERVED is not taken in by its first sighting: no MEMBER entry, so neither the
        /// JOINED edge that becomes `NodeJoined` nor the recovery that re-adds it to the ring (#3415).
        @Test
        void drainWhileObservedThenNewerIncarnation_doesNotJoinWhileOrdered() {
            var manager = activeManager();
            var edges = new ArrayList<MembershipDeltaEdge>();
            var recovered = new ArrayList<NodeId>();

            manager.onMembershipDelta(edges::add);
            manager.onDepartingRecovery(recovered::add);
            manager.onMemberDescriptor(labeledInfo(A, "host-a", 6001, Map.of(NodeInfo.LABEL_ROLE, "core")));
            manager.onDrainRequested(A);
            assertThat(manager.memberStates()).containsEntry(A, "Departing");
            assertThat(edges).as("never MEMBER yet, so no JOINED edge").isEmpty();
            manager.onSwimHealthy(A, 2L);
            assertThat(manager.memberStates()).containsEntry(A, "Departing");
            assertThat(recovered).isEmpty();
            assertThat(edges).isEmpty();
        }
    }

    /// M10 (Wave 7) + gate RCA fix (2026-06-11) — the join-grace reaper: a tracked member that
    /// never reaches MEMBER within the join-grace window is reaped OBSERVED→DEAD ONLY when it is
    /// a co-confirmed ghost (never-SWIM-healthy AND no live transport connection); a live
    /// transport connection VETOES the reap (the timer re-arms) until the link drops or the
    /// member turns healthy. Promotion within the window cancels the reaper.
    @Nested
    class JoinGraceReaper {
        private static final TimeSpan FIRING_GRACE = TimeSpan.timeSpan(80).millis();
        private static final TimeSpan LONG_WINDOW = TimeSpan.timeSpan(30).seconds();

        private static MembershipFsm joinGraceManager(TimeSpan joinGrace) {
            return MembershipFsm.membershipFsm(FsmObserver.noop(),
                                               System::currentTimeMillis,
                                               NO_HINT_DECAY,
                                               SHORT_BACKSTOP,
                                               LONG_WINDOW,
                                               joinGrace);
        }

        @Test
        void neverHealthyObserved_pastGrace_isReapedToDeadWithoutDelta() {
            var manager = joinGraceManager(FIRING_GRACE);
            var deltas = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(deltas::add);
            var fired = new ArrayList<NodeId>();

            manager.onConfirmedDeparture(fired::add);
            manager.onPeerDisconnected(A);
            assertThat(manager.memberStates()).containsEntry(A, "Observed");
            awaitDead(manager, A);
            assertThat(fired).as("the ghost reap fires the death hook exactly once").containsExactly(A);
            assertThat(deltas).as("a never-joined member emits no delta (Wave-4 JOINED/REMOVED pairing)").isEmpty();
        }

        /// Gate RCA fix (2026-06-11): a CONNECTED-but-never-healthy joiner is NOT a ghost — the
        /// reaper DEFERS (re-arms for the same window) while the transport connection is live,
        /// and reaps at the next firing after a `PeerDisconnected` (true ghost = never-healthy
        /// AND disconnected, the co-confirmation pattern).
        @Test
        void connectedNeverHealthy_pastGrace_deferred_thenReapedAfterDisconnect() {
            var manager = joinGraceManager(FIRING_GRACE);
            var fired = new ArrayList<NodeId>();

            manager.onConfirmedDeparture(fired::add);
            manager.onPeerConnected(A);
            assertThat(manager.memberStates()).containsEntry(A, "Observed");
            // Past several grace windows the connected joiner must still be tracked OBSERVED —
            // every firing defers (logged) and re-arms instead of reaping.
            await().pollDelay(FIRING_GRACE.millis() * 3,
                              TimeUnit.MILLISECONDS)
                 .atMost(2, TimeUnit.SECONDS)
                 .untilAsserted(() -> assertThat(manager.memberStates()).containsEntry(A, "Observed"));
            assertThat(fired).as("transport veto: a live connection defers the reap").isEmpty();
            manager.onPeerDisconnected(A);
            awaitDead(manager, A);
            assertThat(fired).containsExactly(A);
        }

        /// `SwimHealthy` before any (deferred) firing promotes the joiner and cancels the
        /// reaper — it is never reaped afterwards.
        @Test
        void connectedNeverHealthy_swimHealthyBeforeFiring_cancelsReaper() {
            var manager = joinGraceManager(FIRING_GRACE);
            var fired = new ArrayList<NodeId>();

            manager.onConfirmedDeparture(fired::add);
            manager.onPeerConnected(A);
            manager.onSwimHealthy(A, 1L);
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            await().pollDelay(FIRING_GRACE.millis() * 3,
                              TimeUnit.MILLISECONDS)
                 .atMost(2, TimeUnit.SECONDS)
                 .untilAsserted(() -> assertThat(manager.memberStates()).containsEntry(A, "Member"));
            assertThat(fired).isEmpty();
            assertThat(manager.countedMembers()).contains(A);
        }

        @Test
        void promotedWithinGrace_isNeverReaped() {
            var manager = joinGraceManager(FIRING_GRACE);

            promoteToMember(manager, A);
            await().pollDelay(FIRING_GRACE.millis() * 3,
                              TimeUnit.MILLISECONDS)
                 .atMost(2, TimeUnit.SECONDS)
                 .untilAsserted(() -> assertThat(manager.memberStates()).containsEntry(A, "Member"));
            assertThat(manager.countedMembers()).contains(A);
        }
    }

    /// Join-grace-reap ACTUATION edge ([`MembershipFsm#onJoinGraceReap`]): the dedicated leader-side
    /// callback that closes the never-healthy-zombie leak — a CTM-provisioned replacement reaped
    /// OBSERVED→DEAD by the join-grace reaper (it booted but never reached SWIM-healthy) must have its
    /// lingering container/JVM terminated. The callback fires ONLY for the
    /// `JoinGraceExpiredNeverHealthy` → DEAD edge (uniquely from OBSERVED per the state table), NEVER
    /// for the other DEAD paths (graceful `SwimDeparted`, co-confirmed eviction). It is ADDITIVE to
    /// [`MembershipFsm#onConfirmedDeparture`], which still fires for every DEAD path.
    @Nested
    class JoinGraceReapActuation {
        private static final TimeSpan FIRING_GRACE = TimeSpan.timeSpan(80).millis();
        private static final TimeSpan LONG_WINDOW = TimeSpan.timeSpan(30).seconds();

        private static MembershipFsm joinGraceManager(TimeSpan joinGrace) {
            return MembershipFsm.membershipFsm(FsmObserver.noop(),
                                               System::currentTimeMillis,
                                               NO_HINT_DECAY,
                                               SHORT_BACKSTOP,
                                               LONG_WINDOW,
                                               joinGrace);
        }

        /// The reap edge fires the dedicated actuation callback EXACTLY ONCE with the reaped id (a
        /// disconnected, never-healthy joiner is a true ghost → OBSERVED→DEAD via the reaper).
        @Test
        void onJoinGraceReap_neverHealthyReap_firesExactlyOnceWithReapedId() {
            var manager = joinGraceManager(FIRING_GRACE);
            var reaped = new ArrayList<NodeId>();

            manager.onJoinGraceReap(reaped::add);
            manager.onPeerDisconnected(A);
            assertThat(manager.memberStates()).containsEntry(A, "Observed");
            awaitDead(manager, A);
            assertThat(reaped).as("the never-healthy join-grace reap fires the actuation callback exactly once")
                      .containsExactly(A);
        }

        /// ADDITIVE guarantee: the SAME reap edge still fires the all-paths confirmed-departure hook —
        /// the new actuation callback does not displace it.
        @Test
        void onJoinGraceReap_neverHealthyReap_alsoFiresConfirmedDeparture() {
            var manager = joinGraceManager(FIRING_GRACE);
            var reaped = new ArrayList<NodeId>();
            var departed = new ArrayList<NodeId>();

            manager.onJoinGraceReap(reaped::add);
            manager.onConfirmedDeparture(departed::add);
            manager.onPeerDisconnected(A);
            awaitDead(manager, A);
            assertThat(reaped).containsExactly(A);
            assertThat(departed).as("the reap edge is additive — onConfirmedDeparture still fires for it")
                      .containsExactly(A);
        }

        /// NEGATIVE: a graceful `SwimDeparted` DEAD edge (clean leave — container already gone) must
        /// NOT fire the join-grace-reap actuation, while it DOES fire the all-paths departure hook.
        @Test
        void onJoinGraceReap_gracefulDeparture_doesNotFire() {
            var manager = joinGraceManager(FIRING_GRACE);
            var reaped = new ArrayList<NodeId>();
            var departed = new ArrayList<NodeId>();

            manager.onJoinGraceReap(reaped::add);
            manager.onConfirmedDeparture(departed::add);
            promoteToMember(manager, A);
            manager.onSwimDeparted(A, 5L);
            assertThat(manager.memberStates()).containsEntry(A, "Dead");
            assertThat(reaped).as("graceful departure is not a never-healthy reap").isEmpty();
            assertThat(departed).as("but the all-paths departure hook still fires").containsExactly(A);
        }

        /// NEGATIVE: a co-confirmed eviction (SWIM-FAULTY ∧ liveness-gone) DEAD edge must NOT fire the
        /// join-grace-reap actuation (that path is handled by the transport link drop, not container
        /// termination), while it DOES fire the all-paths departure hook.
        @Test
        void onJoinGraceReap_coConfirmedEviction_doesNotFire() {
            var manager = joinGraceManager(FIRING_GRACE);
            var reaped = new ArrayList<NodeId>();
            var departed = new ArrayList<NodeId>();

            manager.onJoinGraceReap(reaped::add);
            manager.onConfirmedDeparture(departed::add);
            promoteToMember(manager, A);
            manager.onSwimFaulty(A, 4L);
            manager.onLivenessGone(A);
            awaitDead(manager, A);
            assertThat(reaped).as("co-confirmed eviction is not a never-healthy reap").isEmpty();
            assertThat(departed).containsExactly(A);
        }

        /// Passing `null` resets the actuation listener to the no-op — a subsequent reap does not throw
        /// and does not invoke a stale listener.
        @Test
        void onJoinGraceReap_nullResetsToNoop() {
            var manager = joinGraceManager(FIRING_GRACE);
            var reaped = new ArrayList<NodeId>();

            manager.onJoinGraceReap(reaped::add);
            manager.onJoinGraceReap(null);
            manager.onPeerDisconnected(A);
            awaitDead(manager, A);
            assertThat(reaped).isEmpty();
        }
    }

    /// #588 — the NEVER-JOINED death arm ([`MembershipFsm#onNeverJoinedDeath`]): the complement of
    /// the REMOVED delta edge, which `everJoined` confines to members that reached MEMBER. Both
    /// cluster-status rosters admit a peer on the SWIM discovery edge, BEFORE promotion, so a member
    /// that dies still OBSERVED (join-grace reap, or any other pre-promotion death) left a row in
    /// each that no edge removed. The two arms are mutually exclusive by construction: exactly one
    /// of them fires per fresh DEAD edge.
    @Nested
    class NeverJoinedDeath {
        private static final TimeSpan FIRING_GRACE = TimeSpan.timeSpan(80).millis();
        private static final TimeSpan LONG_WINDOW = TimeSpan.timeSpan(30).seconds();

        private static MembershipFsm joinGraceManager(TimeSpan joinGrace) {
            return MembershipFsm.membershipFsm(FsmObserver.noop(),
                                               System::currentTimeMillis,
                                               NO_HINT_DECAY,
                                               SHORT_BACKSTOP,
                                               LONG_WINDOW,
                                               joinGrace);
        }

        /// THE PIN. A disconnected never-healthy joiner is reaped OBSERVED→DEAD by the join-grace
        /// reaper; the rosters that admitted it must be told, and the delta contract must not move.
        @Test
        void neverHealthyReap_firesTheRosterPruneOnceAndStillEmitsNoDelta() {
            var manager = joinGraceManager(FIRING_GRACE);
            var pruned = new ArrayList<NodeId>();
            var deltas = new ArrayList<MembershipDeltaEdge>();

            manager.onNeverJoinedDeath(pruned::add);
            manager.onMembershipDelta(deltas::add);
            manager.onPeerDisconnected(A);
            assertThat(manager.memberStates()).containsEntry(A, "Observed");
            awaitDead(manager, A);
            assertThat(pruned).as("the rosters admitted A before promotion, so its pre-promotion death must prune them")
                      .containsExactly(A);
            assertThat(deltas).as("still no REMOVED delta — the never-joined arm is the complement, not a widening")
                      .isEmpty();
        }

        /// Role-blind, as both rosters are: `TopologyObserver.addNode` has no role filter and
        /// `ClusterSyncCollector.remoteMetrics` is keyed by node alone. #588's own subject is a worker.
        @Test
        void neverHealthyReapOfAWorker_firesTheRosterPrune() {
            var manager = joinGraceManager(FIRING_GRACE);
            var pruned = new ArrayList<NodeId>();

            manager.onNeverJoinedDeath(pruned::add);
            manager.onMemberDescriptor(labeledInfo(A, "host-a", 6001, Map.of(NodeInfo.LABEL_ROLE, "worker")));
            manager.onPeerDisconnected(A);
            awaitDead(manager, A);
            assertThat(pruned).containsExactly(A);
        }

        /// MUTUAL EXCLUSION, the half that keeps this arm from silently taking over the joined path:
        /// a member that DID reach MEMBER emits the REMOVED delta on death and must NOT fire this arm
        /// — otherwise the projector's prune would be dead code and its mutation would stay green.
        @Test
        void joinedMemberDeath_emitsTheRemovedDeltaAndNotTheNeverJoinedArm() {
            var manager = joinGraceManager(FIRING_GRACE);
            var pruned = new ArrayList<NodeId>();
            var deltas = new ArrayList<MembershipDeltaEdge>();

            manager.onNeverJoinedDeath(pruned::add);
            manager.onMembershipDelta(deltas::add);
            promoteCoreMember(manager, A);
            manager.onSwimDeparted(A, 5L);
            assertThat(manager.memberStates()).containsEntry(A, "Dead");
            assertThat(deltas).extracting(MembershipDeltaEdge::kind)
                      .as("a joined member's death still rides the REMOVED delta")
                      .containsExactly(MembershipDeltaEdge.Kind.JOINED, MembershipDeltaEdge.Kind.REMOVED);
            assertThat(pruned).as("and must not also fire the never-joined arm — the two are exclusive").isEmpty();
        }

        /// Passing `null` resets the listener to the no-op — a later never-joined death neither throws
        /// nor reaches a stale listener.
        @Test
        void onNeverJoinedDeath_nullResetsToNoop() {
            var manager = joinGraceManager(FIRING_GRACE);
            var pruned = new ArrayList<NodeId>();

            manager.onNeverJoinedDeath(pruned::add);
            manager.onNeverJoinedDeath(null);
            manager.onPeerDisconnected(A);
            awaitDead(manager, A);
            assertThat(pruned).isEmpty();
        }
    }

    @Nested
    class ConfirmedDeparture {
        /// Co-confirmed death (SWIM-FAULTY ∧ liveness-gone) is a fresh edge into DEAD — the listener
        /// fires exactly once.
        @Test
        void onConfirmedDeparture_coConfirmedDeath_firesExactlyOnce() {
            var manager = activeManager();
            var fired = new ArrayList<NodeId>();

            manager.onConfirmedDeparture(fired::add);
            promoteToMember(manager, A);
            manager.onSwimFaulty(A, 4L);
            manager.onLivenessGone(A);
            awaitDead(manager, A);
            assertThat(manager.memberStates()).containsEntry(A, "Dead");
            assertThat(fired).containsExactly(A);
        }

        /// Graceful departure reaches DEAD without co-confirmation — the listener still fires once.
        @Test
        void onConfirmedDeparture_gracefulDeparted_firesExactlyOnce() {
            var manager = activeManager();
            var fired = new ArrayList<NodeId>();

            manager.onConfirmedDeparture(fired::add);
            promoteToMember(manager, A);
            manager.onSwimDeparted(A, 5L);
            assertThat(manager.memberStates()).containsEntry(A, "Dead");
            assertThat(fired).containsExactly(A);
        }

        /// Join-grace expiry on an OBSERVED member drives OBSERVED→DEAD — a fresh edge into DEAD, so the
        /// listener fires once.
        @Test
        void onConfirmedDeparture_joinGraceExpiryOnObserved_firesExactlyOnce() {
            var manager = activeManager();
            var fired = new ArrayList<NodeId>();

            manager.onConfirmedDeparture(fired::add);
            // Link the FSM in OBSERVED without promoting, then expire its join grace.
            manager.onPeerDisconnected(A);
            assertThat(manager.memberStates()).containsEntry(A, "Observed");
            manager.onJoinGraceExpired(A);
            assertThat(manager.memberStates()).containsEntry(A, "Dead");
            assertThat(fired).containsExactly(A);
        }

        /// A single-plane signal (bare SWIM-FAULTY) leaves the member in SUSPECT, never DEAD — the
        /// listener must NOT fire (gated on real DEAD, not doubt).
        @Test
        void onConfirmedDeparture_singlePlaneFaulty_doesNotFire() {
            var manager = activeManager();
            var fired = new ArrayList<NodeId>();

            manager.onConfirmedDeparture(fired::add);
            promoteToMember(manager, A);
            manager.onSwimFaulty(A, 4L);
            assertThat(manager.memberStates()).containsEntry(A, "Suspect");
            assertThat(fired).isEmpty();
        }

        /// A single-plane signal (bare liveness-gone) leaves the member in SUSPECT, never DEAD — the
        /// listener must NOT fire.
        @Test
        void onConfirmedDeparture_singlePlaneLivenessGone_doesNotFire() {
            var manager = activeManager();
            var fired = new ArrayList<NodeId>();

            manager.onConfirmedDeparture(fired::add);
            promoteToMember(manager, A);
            manager.onLivenessGone(A);
            assertThat(manager.memberStates()).containsEntry(A, "Suspect");
            assertThat(fired).isEmpty();
        }

        /// Passing `null` resets the listener to the no-op — a subsequent death does not throw and does
        /// not invoke a stale listener.
        @Test
        void onConfirmedDeparture_nullResetsToNoop() {
            var manager = activeManager();
            var fired = new ArrayList<NodeId>();

            manager.onConfirmedDeparture(fired::add);
            manager.onConfirmedDeparture(null);
            driveToDead(manager, A, 4L);
            assertThat(manager.memberStates()).containsEntry(A, "Dead");
            assertThat(fired).isEmpty();
        }
    }

    /// #1835 — the user-facing "failed" verdict (NODE_FAILED + CRITICAL alert) is about a subject whose
    /// identity was established. The DEAD edge splits on the `everReachable` latch as read AT the edge:
    /// exactly one of [`MembershipFsm#onReachableDeath`] / [`MembershipFsm#onNeverReachableDeath`] fires,
    /// and the unconditional [`MembershipFsm#onConfirmedDeparture`] (auto-heal, link drop, quorum nudge)
    /// fires for both.
    @Nested
    class ReachabilitySplit {
        /// A seeded configured core is MEMBER with no packet received; it dies co-confirmed. It never
        /// joined — the phantom/slow-booting seed of #1835.
        @Test
        void seededCoreNeverReached_dies_isNeverReachable_notReachable() {
            var manager = activeManager();
            var reachable = new ArrayList<NodeId>();
            var never = new ArrayList<NodeId>();

            manager.onReachableDeath(reachable::add);
            manager.onNeverReachableDeath(never::add);
            manager.onMemberDescriptor(coreNodeInfo(A));
            manager.seed(java.util.Set.of(A));
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            manager.onSwimFaulty(A, 4L);
            manager.onLivenessGone(A);
            awaitDead(manager, A);
            assertThat(never).as("a seed no evidence ever reached gets the never-joined signal").containsExactly(A);
            assertThat(reachable).as("and no failed verdict").isEmpty();
        }

        /// OBSERVED→DEAD on join-grace expiry, a joiner that never became reachable.
        @Test
        void joinGraceExpiryOnNeverReachable_isNeverReachable() {
            var manager = activeManager();
            var reachable = new ArrayList<NodeId>();
            var never = new ArrayList<NodeId>();

            manager.onReachableDeath(reachable::add);
            manager.onNeverReachableDeath(never::add);
            manager.onPeerDisconnected(A);
            manager.onJoinGraceExpired(A);
            assertThat(manager.memberStates()).containsEntry(A, "Dead");
            assertThat(never).containsExactly(A);
            assertThat(reachable).isEmpty();
        }

        /// A member that was once observed reachable (SWIM ALIVE) and then dies is a real failure.
        @Test
        void onceReachableMember_dies_isReachable_notNeverReachable() {
            var manager = activeManager();
            var reachable = new ArrayList<NodeId>();
            var never = new ArrayList<NodeId>();

            manager.onReachableDeath(reachable::add);
            manager.onNeverReachableDeath(never::add);
            driveToDead(manager, A, 4L);
            assertThat(reachable).containsExactly(A);
            assertThat(never).isEmpty();
        }

        /// A QUIC handshake alone latches the evidence; the later join-grace death is a failure.
        @Test
        void peerConnectedThenJoinGraceDeath_isReachable() {
            var manager = activeManager();
            var reachable = new ArrayList<NodeId>();
            var never = new ArrayList<NodeId>();

            manager.onReachableDeath(reachable::add);
            manager.onNeverReachableDeath(never::add);
            manager.onPeerConnected(A);
            manager.onPeerDisconnected(A);
            manager.onJoinGraceExpired(A);
            assertThat(manager.memberStates()).containsEntry(A, "Dead");
            assertThat(reachable).containsExactly(A);
            assertThat(never).isEmpty();
        }

        /// The link-drop / auto-heal / quorum-nudge edge must NOT be gated: it fires for a never-reachable
        /// death exactly as it did before #1835.
        @Test
        void confirmedDeparture_stillFiresForNeverReachableDeath() {
            var manager = activeManager();
            var departed = new ArrayList<NodeId>();

            manager.onConfirmedDeparture(departed::add);
            manager.onPeerDisconnected(A);
            manager.onJoinGraceExpired(A);
            assertThat(departed).containsExactly(A);
        }

        @Test
        void nullResetsBothListenersToNoop() {
            var manager = activeManager();
            var reachable = new ArrayList<NodeId>();
            var never = new ArrayList<NodeId>();

            manager.onReachableDeath(reachable::add);
            manager.onNeverReachableDeath(never::add);
            manager.onReachableDeath(null);
            manager.onNeverReachableDeath(null);
            driveToDead(manager, A, 4L);
            manager.onPeerDisconnected(B);
            manager.onJoinGraceExpired(B);
            assertThat(reachable).isEmpty();
            assertThat(never).isEmpty();
        }
    }

    @Nested
    class Rejoin {
        @Test
        void onSwimHealthy_higherIncarnationAfterDead_reArmsAndPromotes() {
            var manager = activeManager();

            driveToDead(manager, A, 4L);
            assertThat(manager.memberStates()).containsEntry(A, "Dead");
            manager.onSwimHealthy(A, 9L);
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            assertThat(manager.effective()).isEqualTo(1);
        }

        @Test
        void onSwimHealthy_staleIncarnationAfterDead_staysDead() {
            var manager = activeManager();

            driveToDead(manager, A, 7L);
            manager.onSwimHealthy(A, 3L);
            assertThat(manager.memberStates()).containsEntry(A, "Dead");
            assertThat(manager.effective()).isZero();
        }
    }

    @Nested
    class GracefulDeparture {
        @Test
        void onSwimDeparted_drivesMemberToDead() {
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onSwimDeparted(A, 5L);
            assertThat(manager.memberStates()).containsEntry(A, "Dead");
            assertThat(manager.effective()).isZero();
        }
    }

    /// Wave-4 membership-delta edge (cluster-topology-overhaul spec): the FSM emits one typed
    /// [`MembershipDeltaEdge`] per counted-set lifecycle edge from the central dispatch
    /// chokepoint — JOINED on the first OBSERVED→MEMBER promotion, REMOVED on a fresh DEAD
    /// edge of a previously-JOINED member. `everJoined` semantics: an OBSERVED→DEAD member
    /// that never reached MEMBER emits NOTHING (the spec's tangential consideration); a
    /// fenced rejoin re-emits JOINED (the flag clears with the REMOVED emission).
    @Nested
    class DeltaEdge {
        @Test
        void onSwimHealthy_firstPromotion_emitsJoinedWithIncarnationAndRole() {
            var manager = activeManager();
            var edges = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(edges::add);
            manager.onMemberDescriptor(labeledInfo(A, "host-a", 6001, Map.of(NodeInfo.LABEL_ROLE, "core")));
            manager.onSwimHealthy(A, 7L);
            assertThat(edges).hasSize(1);
            assertThat(edges.getFirst().node()).isEqualTo(A);
            assertThat(edges.getFirst().kind()).isEqualTo(MembershipDeltaEdge.Kind.JOINED);
            assertThat(edges.getFirst().incarnation()).isEqualTo(7L);
            assertThat(edges.getFirst().role()).isEqualTo("core");
        }

        /// The boot seed promotes through the SAME chokepoint as a SWIM-driven promotion, so
        /// seeded members are baselined too — without this, an original core's later death
        /// would emit no REMOVED (the #245 gap re-opened for boot-seeded members).
        @Test
        void seed_promotion_emitsJoinedEdge() {
            var manager = activeManager();
            var edges = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(edges::add);
            manager.seed(Set.of(A));
            assertThat(edges).hasSize(1);
            assertThat(edges.getFirst().node()).isEqualTo(A);
            assertThat(edges.getFirst().kind()).isEqualTo(MembershipDeltaEdge.Kind.JOINED);
        }

        /// A worker-labelled join still fires the (role-agnostic) FSM edge with the worker
        /// role in the payload — the core-scoping filter lives in the projector.
        @Test
        void workerLabelledPromotion_emitsJoinedCarryingWorkerRole() {
            var manager = activeManager();
            var edges = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(edges::add);
            manager.onMemberDescriptor(labeledInfo(A, "host-a", 6001, Map.of(NodeInfo.LABEL_ROLE, "worker")));
            manager.onSwimHealthy(A, 3L);
            assertThat(edges).hasSize(1);
            assertThat(edges.getFirst().kind()).isEqualTo(MembershipDeltaEdge.Kind.JOINED);
            assertThat(edges.getFirst().role()).isEqualTo("worker");
        }

        /// Death of a previously-JOINED member emits REMOVED exactly once (graceful path —
        /// synchronous DEAD, no backstop timing).
        @Test
        void gracefulDeath_afterJoined_emitsJoinedThenRemoved() {
            var manager = activeManager();
            var edges = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(edges::add);
            promoteCoreMember(manager, A);
            manager.onSwimDeparted(A, 5L);
            assertThat(edges).hasSize(2);
            assertThat(edges.getFirst().kind()).isEqualTo(MembershipDeltaEdge.Kind.JOINED);
            assertThat(edges.getLast().kind()).isEqualTo(MembershipDeltaEdge.Kind.REMOVED);
            assertThat(edges.getLast().node()).isEqualTo(A);
            assertThat(edges.getLast().incarnation()).isEqualTo(5L);
        }

        /// Co-confirmed death (the backstop path) also emits REMOVED — all DEAD paths flow
        /// through the same chokepoint.
        @Test
        void coConfirmedDeath_afterJoined_emitsRemoved() {
            var manager = activeManager();
            var edges = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(edges::add);
            promoteCoreMember(manager, A);
            manager.onSwimFaulty(A, 4L);
            manager.onLivenessGone(A);
            awaitDead(manager, A);
            assertThat(edges).hasSize(2);
            assertThat(edges.getLast().kind()).isEqualTo(MembershipDeltaEdge.Kind.REMOVED);
        }

        /// `everJoined` semantics (the spec's tangential consideration): an OBSERVED member
        /// that never reached MEMBER emits NOTHING on its OBSERVED→DEAD join-grace expiry —
        /// it never counted, so its death is a no-op delta (while the confirmed-departure
        /// listener still fires, covered in [`ConfirmedDeparture`]).
        @Test
        void joinGraceExpiry_neverMember_emitsNoDelta() {
            var manager = activeManager();
            var edges = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(edges::add);
            manager.onPeerDisconnected(A);
            assertThat(manager.memberStates()).containsEntry(A, "Observed");
            manager.onJoinGraceExpired(A);
            assertThat(manager.memberStates()).containsEntry(A, "Dead");
            assertThat(edges).isEmpty();
        }

        /// No duplicate JOINED without an intervening REMOVED: repeated healthy edges and a
        /// SUSPECT→MEMBER recovery never re-fire the join.
        @Test
        void suspectRecovery_andRepeatedHealthy_emitNoDuplicateJoined() {
            var manager = activeManager();
            var edges = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(edges::add);
            promoteCoreMember(manager, A);
            manager.onSwimHealthy(A, 2L);
            manager.onSwimSuspect(A, 3L);
            manager.onSwimHealthy(A, 4L);
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            assertThat(edges).hasSize(1);
            assertThat(edges.getFirst().kind()).isEqualTo(MembershipDeltaEdge.Kind.JOINED);
        }

        /// A fenced rejoin (higher incarnation after DEAD) re-fires JOINED — the REMOVED
        /// emission cleared `everJoined`, so the sequence is JOINED / REMOVED / JOINED.
        @Test
        void rejoinAfterDeath_emitsFreshJoined() {
            var manager = activeManager();
            var edges = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(edges::add);
            promoteCoreMember(manager, A);
            manager.onSwimDeparted(A, 5L);
            manager.onSwimHealthy(A, 6L);
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            assertThat(edges).hasSize(3);
            assertThat(edges.get(0).kind()).isEqualTo(MembershipDeltaEdge.Kind.JOINED);
            assertThat(edges.get(1).kind()).isEqualTo(MembershipDeltaEdge.Kind.REMOVED);
            assertThat(edges.get(2).kind()).isEqualTo(MembershipDeltaEdge.Kind.JOINED);
            assertThat(edges.get(2).incarnation()).isEqualTo(6L);
        }

        /// A `null` listener resets to the no-op (API symmetry with `onConfirmedDeparture`).
        @Test
        void onMembershipDelta_nullResetsToNoop() {
            var manager = activeManager();
            var edges = new ArrayList<MembershipDeltaEdge>();

            manager.onMembershipDelta(edges::add);
            manager.onMembershipDelta(null);
            promoteToMember(manager, A);
            assertThat(edges).isEmpty();
        }
    }

    @Nested
    class Aggregate {
        @Test
        void effectiveAndWouldProvision_trackFiveMembersThenTwoKilled() {
            var manager = activeManager();
            var members = fivePromotedMembers(manager);

            assertThat(manager.effective()).isEqualTo(5);
            assertThat(manager.wouldProvision(5)).isZero();
            assertThat(manager.wouldDrain(5)).isZero();
            driveToDead(manager, members[0], 100L);
            driveToDead(manager, members[1], 100L);
            assertThat(manager.effective()).isEqualTo(3);
            assertThat(manager.wouldProvision(5)).isEqualTo(2);
        }

        @Test
        void wouldDrain_sixMembersConfiguredFive_reportsSurplusOfOne() {
            var manager = activeManager();

            for (var i = 0; i < 6; i++) {
                promoteToMember(manager, new NodeId("core-" + i));
            }

            assertThat(manager.effective()).isEqualTo(6);
            assertThat(manager.wouldDrain(5)).isEqualTo(1);
            assertThat(manager.wouldProvision(5)).isZero();
        }
    }

    @Nested
    class CountedMembers {
        @Test
        void countedMembers_memberAndSuspect_includesBoth() {
            var manager = activeManager();

            promoteToMember(manager, A);
            promoteToMember(manager, B);
            manager.onSwimFaulty(B, 4L);
            assertThat(manager.memberStates()).containsEntry(B, "Suspect");
            assertThat(manager.countedMembers()).containsExactlyInAnyOrder(A, B);
            assertThat(manager.countedMembers()).hasSize(2);
            assertThat(manager.countedMembers()).hasSize(manager.effective());
        }

        @Test
        void countedMembers_afterDead_excludesDeadMember() {
            var manager = activeManager();

            promoteToMember(manager, A);
            promoteToMember(manager, B);
            manager.onSwimFaulty(A, 4L);
            manager.onLivenessGone(A);
            awaitDead(manager, A);
            assertThat(manager.memberStates()).containsEntry(A, "Dead");
            assertThat(manager.countedMembers()).doesNotContain(A);
            assertThat(manager.countedMembers()).containsExactly(B);
        }
    }

    /// Fix-1 (scale-down zombie-write, 2026-06-12): the DHT routing projection
    /// [`MembershipFsm#dhtRoutableMembers`] is NOT-DEAD MINUS DEPARTING (OBSERVED + MEMBER +
    /// SUSPECT). It is strictly narrower than [`#broadcastEligibleMembers`] (which keeps DEPARTING
    /// reachable for consensus broadcast + forward-routing). A drained node — driven to DEPARTING
    /// by the operator/CTM drain command (`onDrainRequested`) the instant it is commanded, ~seconds
    /// before it halts — must drop out of the DHT routing view AT THE DRAIN EDGE, so a write
    /// arriving shortly after a scale-down never selects the about-to-halt drainer as a replica
    /// target. Driven deterministically by direct ingress events (no SWIM/clock wait).
    @Nested
    class DhtRoutableMembers {
        @Test
        void dhtRoutableMembers_memberAndSuspectAndObserved_areAllRoutable() {
            var manager = activeManager();

            promoteToMember(manager, A);
            promoteToMember(manager, B);
            manager.onSwimFaulty(B, 4L);
            assertThat(manager.memberStates()).containsEntry(B, "Suspect");
            manager.onPeerDisconnected(C);
            assertThat(manager.memberStates()).containsEntry(C, "Observed");
            assertThat(manager.dhtRoutableMembers()).containsExactlyInAnyOrder(A, B, C);
        }

        /// The crux: a member commanded to drain (DEPARTING) is EXCLUDED from the DHT routing view
        /// immediately on the drain edge — while it is still present in the broader
        /// broadcast-eligible set (consensus must keep reaching it as it drains in-flight work).
        @Test
        void dhtRoutableMembers_drainedMember_isExcludedButStaysBroadcastEligible() {
            var manager = activeManager();

            promoteToMember(manager, A);
            promoteToMember(manager, B);
            assertThat(manager.dhtRoutableMembers()).containsExactlyInAnyOrder(A, B);
            manager.onDrainRequested(B);
            assertThat(manager.memberStates()).containsEntry(B, "Departing");
            assertThat(manager.dhtRoutableMembers()).as("a DEPARTING drainer is shed from the DHT routing view at the drain edge")
                      .containsExactly(A);
            assertThat(manager.broadcastEligibleMembers()).as("but it stays broadcast-eligible so consensus + forward-routing still reach it while draining")
                      .containsExactlyInAnyOrder(A, B);
        }

        /// A terminally-DEAD member is excluded from BOTH projections.
        @Test
        void dhtRoutableMembers_deadMember_isExcluded() {
            var manager = activeManager();

            promoteToMember(manager, A);
            driveToDead(manager, B, 4L);
            assertThat(manager.memberStates()).containsEntry(B, "Dead");
            assertThat(manager.dhtRoutableMembers()).containsExactly(A);
            assertThat(manager.broadcastEligibleMembers()).containsExactly(A);
        }

        /// A silently departing member that RECOVERS (newer-incarnation SwimHealthy in DEPARTING → MEMBER) returns to
        /// the DHT routing view — the exclusion tracks live state, it is not a one-way latch.
        @Test
        void dhtRoutableMembers_departingMemberRecovers_returnsToRoutableSet() {
            var manager = activeManager();

            departSilently(manager, A);
            assertThat(manager.dhtRoutableMembers()).isEmpty();
            manager.onSwimHealthy(A, 2L);
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            assertThat(manager.dhtRoutableMembers()).as("a recovered member is routable again").containsExactly(A);
        }
    }

    @Nested
    class DownHysteresis {
        @Test
        void onDownHysteresisMet_suspectMember_transitionsToDeparting() {
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onSwimFaulty(A, 4L);
            assertThat(manager.memberStates()).containsEntry(A, "Suspect");
            assertThat(manager.effective()).isEqualTo(1);
            manager.onDownHysteresisMet(A);
            assertThat(manager.memberStates()).containsEntry(A, "Departing");
            assertThat(manager.countedMembers()).doesNotContain(A);
            assertThat(manager.effective()).isZero();
        }

        /// R1: a core that went Suspect and then received the sustained-absence crossing leaves the core set.
        @Test
        void onDownHysteresisMet_suspectCore_leavesCoreMembers() {
            var manager = activeManager();

            promoteCoreMember(manager, A);
            manager.onSwimFaulty(A, 4L);
            assertThat(manager.coreMembers()).containsExactly(A);
            manager.onDownHysteresisMet(A);
            assertThat(manager.memberStates()).containsEntry(A, "Departing");
            assertThat(manager.coreMembers()).doesNotContain(A);
        }

        /// The sampler re-delivers the crossing while absence continues: a crossing that lands on a Member is
        /// absorbed, and the next one, after the member has gone Suspect, still departs it.
        @Test
        void onDownHysteresisMet_repeatedCrossing_ignoredInMemberThenDepartsSuspect() {
            var manager = activeManager();

            promoteCoreMember(manager, A);
            manager.onDownHysteresisMet(A);
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            manager.onSwimFaulty(A, 4L);
            manager.onDownHysteresisMet(A);
            manager.onDownHysteresisMet(A);
            assertThat(manager.memberStates()).containsEntry(A, "Departing");
            assertThat(manager.coreMembers()).doesNotContain(A);
        }

        @Test
        void onDownHysteresisMet_onObservedId_isIgnored() {
            var manager = MembershipFsm.membershipFsm();

            manager.onDownHysteresisMet(A);
            assertThat(manager.memberStates()).containsEntry(A, "Observed");
            assertThat(manager.effective()).isZero();
        }
    }

    @Nested
    class Seeding {
        @Test
        void seed_promotesAllUntrackedToMember() {
            var manager = activeManager();

            manager.seed(Set.of(A, B, C));
            assertThat(manager.memberStates()).containsEntry(A, "Member")
                      .containsEntry(B, "Member")
                      .containsEntry(C, "Member");
            assertThat(manager.effective()).isEqualTo(3);
        }

        @Test
        void seed_calledTwice_isIdempotent() {
            var manager = activeManager();

            manager.seed(Set.of(A, B, C));
            manager.seed(Set.of(A, B, C));
            assertThat(manager.effective()).isEqualTo(3);
            assertThat(manager.memberStates()).containsEntry(A, "Member")
                      .containsEntry(B, "Member")
                      .containsEntry(C, "Member");
        }

        @Test
        void seed_promotesObservedButNotDead() {
            var manager = activeManager();

            manager.onPeerDisconnected(A);
            assertThat(manager.memberStates()).containsEntry(A, "Observed");
            driveToDead(manager, B, 4L);
            assertThat(manager.memberStates()).containsEntry(B, "Dead");
            manager.seed(Set.of(A, B));
            assertThat(manager.memberStates()).containsEntry(A, "Member").containsEntry(B, "Dead");
            assertThat(manager.effective()).isEqualTo(1);
        }

        @Test
        void seed_atConstruction_promotesInitialMembers() {
            var manager = MembershipFsm.membershipFsm();

            manager.seed(Set.of(A, B));
            assertThat(manager.effective()).isEqualTo(2);
            assertThat(manager.memberStates()).containsEntry(A, "Member").containsEntry(B, "Member");
        }

        @Test
        void seed_afterDeath_doesNotResurrect() {
            var manager = activeManager();

            manager.seed(Set.of(A, B));
            assertThat(manager.effective()).isEqualTo(2);
            manager.onSwimFaulty(A, 4L);
            manager.onLivenessGone(A);
            awaitDead(manager, A);
            assertThat(manager.memberStates()).containsEntry(A, "Dead");
            assertThat(manager.effective()).isEqualTo(1);
            manager.seed(Set.of(A, B));
            assertThat(manager.memberStates()).containsEntry(A, "Dead").containsEntry(B, "Member");
            assertThat(manager.effective()).isEqualTo(1);
        }
    }

    @Nested
    class AlwaysOn {
        /// Ingress is processed unconditionally from construction (no leader gate): a fresh manager that
        /// was never seeded still tracks and promotes a member on its first SWIM HealthyObserved edge.
        @Test
        void ingressFromConstruction_isTracked() {
            var manager = MembershipFsm.membershipFsm();

            manager.onSwimHealthy(A, 1L);
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            assertThat(manager.effective()).isEqualTo(1);
        }

        /// Eviction fires on every node (no leader gate): a co-confirmed-dead member is driven to DEAD
        /// and drops out of the count regardless of any leadership role.
        @Test
        void evictionFires_withoutAnyActivation() {
            var manager = activeManager();

            driveToDead(manager, A, 4L);
            assertThat(manager.memberStates()).containsEntry(A, "Dead");
            assertThat(manager.effective()).isZero();
        }
    }

    @Nested
    class IngressOnUnseenIds {
        @Test
        void ingressForNeverSeenId_linksFsmInObserved() {
            var manager = activeManager();

            manager.onPeerDisconnected(B);
            assertThat(manager.memberStates()).containsEntry(B, "Observed");
            assertThat(manager.effective()).isZero();
        }

        @Test
        void allIngressKindsOnFreshId_areHandled() {
            var manager = activeManager();

            manager.onSwimUnknown(new NodeId("u1"), 1L);
            manager.onPeerConnected(new NodeId("u2"));
            manager.onLivenessGone(new NodeId("u3"));
            manager.onSwimSuspect(new NodeId("u4"), 1L);
            manager.onSwimFaulty(new NodeId("u5"), 1L);
            manager.onSwimDeparted(new NodeId("u6"), 1L);
            manager.onJoinGraceExpired(new NodeId("u7"));
            assertThat(manager.memberStates()).containsKeys(new NodeId("u1"),
                                                            new NodeId("u2"),
                                                            new NodeId("u3"),
                                                            new NodeId("u4"),
                                                            new NodeId("u5"),
                                                            new NodeId("u6"));
            assertThat(manager.memberStates()).containsEntry(new NodeId("u7"), "Dead");
        }
    }

    @Nested
    class Descriptor {
        @Test
        void onMemberDescriptor_upsertsAddressRoleSource_withoutChangingLifecycleState() {
            var manager = activeManager();

            promoteToMember(manager, A);
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            manager.onMemberDescriptor(coreInfo(A, "10.0.0.1", 7000));
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            assertThat(manager.desiredConnections()).contains(new PeerTarget(A, address("10.0.0.1", 7000)));
        }

        @Test
        void onMemberDescriptor_onUnseenId_linksFsmInObservedAndDoesNotPromote() {
            var manager = activeManager();

            manager.onMemberDescriptor(coreInfo(A, "10.0.0.1", 7000));
            assertThat(manager.memberStates()).containsEntry(A, "Observed");
            assertThat(manager.effective()).isZero();
            assertThat(manager.desiredConnections()).isEmpty();
        }

        @Test
        void onMemberDescriptor_laterDescriptor_overwritesLastWins() {
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onMemberDescriptor(coreInfo(A, "10.0.0.1", 7000));
            manager.onMemberDescriptor(coreInfo(A, "10.0.0.9", 7100));
            assertThat(manager.desiredConnections()).containsExactly(new PeerTarget(A, address("10.0.0.9", 7100)));
        }

        @Test
        void onMemberDescriptor_emptyAddressUpdate_doesNotDowngradeKnownAddress() {
            // Step 3 guard: a descriptor update that would ERASE a known non-empty address to none must
            // be ignored for the address field — otherwise the member silently drops out of
            // desiredConnections (which skips address-unknown members) and is never dialed again.
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onMemberDescriptor(coreInfo(A, "10.0.0.1", 7000));
            // A degraded observation with NO resolved address arrives.
            manager.onMemberDescriptor(addresslessInfo(A));
            assertThat(manager.desiredConnections()).as("a known address must NOT be downgraded to none by an empty-address update")
                      .containsExactly(new PeerTarget(A,
                                                      address("10.0.0.1", 7000)));
        }

        @Test
        void onMemberDescriptor_emptyAddressUpdate_preservesImmutableRole() {
            // Neither an absent address nor a conflicting Hello label changes admitted identity.
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onMemberDescriptor(coreInfo(A, "10.0.0.1", 7000));
            manager.onMemberDescriptor(addresslessWorkerInfo(A));
            assertThat(manager.desiredConnections()).containsExactly(new PeerTarget(A, address("10.0.0.1", 7000)));
        }

        @Test
        void onMemberDescriptor_blankIncomingRole_keepsKnownRole() {
            // Wave 2 / audit M9: a label-less observation (e.g. a gossip-rebuilt peer NodeInfo) must
            // NOT wipe the member's established role to blank.
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onMemberDescriptor(workerInfo(A, "10.0.0.1", 7000));
            manager.onMemberDescriptor(unlabeledInfo(A, "10.0.0.1", 7000));
            assertThat(descriptorOf(manager, A).role()).as("a blank incoming role must not erase a known role")
                      .isEqualTo("worker");
        }

        @Test
        void onMemberDescriptor_conflictingRole_preservesAdmittedRole() {
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onMemberDescriptor(coreInfo(A, "10.0.0.1", 7000));
            manager.onMemberDescriptor(workerInfo(A, "10.0.0.1", 7000));
            assertThat(descriptorOf(manager, A).role()).as("admitted identity cannot switch node types")
                      .isEqualTo("core");
        }

        @Test
        void onMemberDescriptor_blankIncomingSource_keepsKnownSource() {
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onMemberDescriptor(sourcedInfo(A, "10.0.0.1", 7000, "core", "seed"));
            manager.onMemberDescriptor(unlabeledInfo(A, "10.0.0.1", 7000));
            assertThat(descriptorOf(manager, A).source()).as("a blank incoming source must not erase a known source")
                      .isEqualTo("seed");
        }

        @Test
        void onMemberDescriptor_conflictingSource_preservesAdmittedSource() {
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onMemberDescriptor(sourcedInfo(A, "10.0.0.1", 7000, "core", "seed"));
            manager.onMemberDescriptor(sourcedInfo(A, "10.0.0.1", 7000, "core", "replacement"));
            assertThat(descriptorOf(manager, A).source()).as("an observed label cannot replace source authority")
                      .isEqualTo("seed");
        }

        @Test
        void onMemberDescriptor_addresslessUnlabeledUpdate_keepsAddressRoleAndSource() {
            // Combined per-field guard: an observation carrying NO address and NO labels (the
            // degenerate gossip-rebuilt NodeInfo) erases NOTHING previously known.
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onMemberDescriptor(sourcedInfo(A, "10.0.0.1", 7000, "worker", "scale-up"));
            manager.onMemberDescriptor(addresslessUnlabeledInfo(A));
            var descriptor = descriptorOf(manager, A);

            assertThat(descriptor.address()).isEqualTo(Option.some(address("10.0.0.1", 7000)));
            assertThat(descriptor.role()).isEqualTo("worker");
            assertThat(descriptor.source()).isEqualTo("scale-up");
        }
    }

    /// Wave 2 role-reach (cluster-topology-overhaul): the `ConnectionEstablished`-driven descriptor
    /// feed. The QUIC transport now supplies the Hello NodeInfo for ALL peers (known + unknown) and
    /// AetherNode routes `connection.nodeInfo().onPresent(membershipFsm::onMemberDescriptor)`, so a
    /// directly-dialed peer's self-asserted role/source labels land in the member descriptor on the
    /// FIRST handshake — independent of SWIM seed lists or label-less gossip MembershipUpdate. These
    /// tests exercise that exact feed expression against the real FSM, including the
    /// blank-downgrade-guard interplay (a label-less Hello erases nothing).
    @Nested
    class HelloDescriptorReach {
        @Test
        void connectionEstablishedHello_withLabels_landsRoleSourceAndAddressInDescriptor() {
            var manager = activeManager();

            promoteToMember(manager, A);
            var hello = NetworkServiceMessage.ConnectionEstablished.connectionEstablished(A,
                                                                                          sourcedInfo(A,
                                                                                                      "10.0.0.7",
                                                                                                      7000,
                                                                                                      "worker",
                                                                                                      "docker"));

            hello.nodeInfo().onPresent(manager::onMemberDescriptor);
            var descriptor = descriptorOf(manager, A);

            assertThat(descriptor.role()).as("the Hello role label must land in the descriptor on first handshake")
                      .isEqualTo("worker");
            assertThat(descriptor.source()).isEqualTo("docker");
            assertThat(descriptor.address()).isEqualTo(Option.some(address("10.0.0.7", 7000)));
        }

        @Test
        void connectionEstablishedHello_labelLess_erasesNothing() {
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onMemberDescriptor(sourcedInfo(A, "10.0.0.7", 7000, "worker", "docker"));
            var labelLessHello = NetworkServiceMessage.ConnectionEstablished.connectionEstablished(A,
                                                                                                   unlabeledInfo(A,
                                                                                                                 "10.0.0.7",
                                                                                                                 7000));

            labelLessHello.nodeInfo().onPresent(manager::onMemberDescriptor);
            var descriptor = descriptorOf(manager, A);

            assertThat(descriptor.role()).as("a label-less Hello must not erase the known role (blank-downgrade guard)")
                      .isEqualTo("worker");
            assertThat(descriptor.source()).isEqualTo("docker");
        }

        @Test
        void connectionEstablishedWithoutInfo_feedsNothing() {
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onMemberDescriptor(sourcedInfo(A, "10.0.0.7", 7000, "worker", "docker"));
            var bare = NetworkServiceMessage.ConnectionEstablished.connectionEstablished(A);

            bare.nodeInfo().onPresent(manager::onMemberDescriptor);
            assertThat(descriptorOf(manager, A).role()).as("an info-less ConnectionEstablished feeds nothing — the descriptor is untouched")
                      .isEqualTo("worker");
        }
    }

    /// Drain-safety grace age source ([`MembershipFsm#memberAgeMs`], cluster-topology-overhaul
    /// Wave 2): wall-clock age since the member's FIRST reachability evidence (0 before it), on the
    /// manager's injected clock; `none()` for an untracked id; retained across DEAD/rejoin (the
    /// descriptor is retained too, so the role-propagation race the consumer guards against does
    /// not re-open on rejoin).
    @Nested
    class MemberAge {
        @Test
        void memberAgeMs_trackedMember_isClockDeltaFromFirstObservation() {
            var clock = new AtomicLong(1_000L);
            var manager = MembershipFsm.membershipFsm(FsmObserver.noop(), clock::get, NO_HINT_DECAY, SHORT_BACKSTOP);

            promoteToMember(manager, A);
            clock.set(31_000L);
            assertThat(manager.memberAgeMs(A)).isEqualTo(Option.some(30_000L));
        }

        @Test
        void memberAgeMs_seededThenJoinedLater_countsFromFirstReachability() {
            var clock = new AtomicLong(1_000L);
            var manager = MembershipFsm.membershipFsm(FsmObserver.noop(), clock::get, NO_HINT_DECAY, SHORT_BACKSTOP);

            manager.seed(Set.of(A));
            clock.set(101_000L);
            assertThat(manager.memberAgeMs(A)).as("seeded but never reached: it has not joined yet")
                      .isEqualTo(Option.some(0L));
            manager.onSwimHealthy(A, 1L);
            clock.set(106_000L);
            assertThat(manager.memberAgeMs(A)).as("age runs from the first reachability evidence, not from the seed")
                      .isEqualTo(Option.some(5_000L));
        }

        @Test
        void memberAgeMs_untrackedId_isNone() {
            var manager = activeManager();

            assertThat(manager.memberAgeMs(A).isEmpty()).isTrue();
        }

        @Test
        void memberAgeMs_retainedAcrossDeadRejoin_keepsOriginalStamp() {
            var clock = new AtomicLong(1_000L);
            var manager = MembershipFsm.membershipFsm(FsmObserver.noop(), clock::get, NO_HINT_DECAY, SHORT_BACKSTOP);

            promoteToMember(manager, A);
            manager.onSwimDeparted(A, 2L);
            clock.set(5_000L);
            // Higher-incarnation recovery re-arms the SAME tracking (DEAD entries are retained).
            manager.onSwimHealthy(A, 3L);
            assertThat(manager.memberAgeMs(A)).as("rejoin re-arms the same tracking — the first-observation stamp is retained")
                      .isEqualTo(Option.some(4_000L));
        }
    }

    @Nested
    class DesiredConnections {
        @Test
        void desiredConnections_keepsSuspectCore_soTransportStillReconcilesIt() {
            // Step 3 verify (no behavior change expected): a SWIM-SUSPECT core member counts toward
            // effective and MUST stay in the transport's desired dial-set, so the reconciler keeps a
            // momentarily-suspected peer's link converging rather than tearing it down.
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onMemberDescriptor(coreInfo(A, "10.0.0.1", 7000));
            manager.onSwimSuspect(A, 5L);
            assertThat(manager.memberStates()).containsEntry(A, "Suspect");
            assertThat(manager.desiredConnections()).as("a SWIM-SUSPECT core member stays in the desired dial-set")
                      .containsExactly(new PeerTarget(A,
                                                      address("10.0.0.1", 7000)));
        }

        @Test
        void desiredConnections_includesMemberAndSuspect_withKnownAddress() {
            var manager = activeManager();

            promoteToMember(manager, A);
            promoteToMember(manager, B);
            manager.onMemberDescriptor(coreInfo(A, "10.0.0.1", 7000));
            manager.onMemberDescriptor(coreInfo(B, "10.0.0.2", 7000));
            manager.onSwimFaulty(B, 4L);
            assertThat(manager.memberStates()).containsEntry(B, "Suspect");
            assertThat(manager.desiredConnections()).containsExactlyInAnyOrder(new PeerTarget(A,
                                                                                              address("10.0.0.1", 7000)),
                                                                               new PeerTarget(B,
                                                                                              address("10.0.0.2", 7000)));
        }

        @Test
        void desiredConnections_excludesDeadDepartingObserved() {
            var manager = activeManager();

            manager.onMemberDescriptor(coreInfo(A, "10.0.0.1", 7000));
            assertThat(manager.memberStates()).containsEntry(A, "Observed");
            promoteToMember(manager, B);
            manager.onMemberDescriptor(coreInfo(B, "10.0.0.2", 7000));
            manager.onSwimFaulty(B, 4L);
            manager.onDownHysteresisMet(B);
            assertThat(manager.memberStates()).containsEntry(B, "Departing");
            promoteToMember(manager, C);
            manager.onMemberDescriptor(coreInfo(C, "10.0.0.3", 7000));
            manager.onSwimFaulty(C, 4L);
            manager.onLivenessGone(C);
            awaitDead(manager, C);
            assertThat(manager.memberStates()).containsEntry(C, "Dead");
            assertThat(manager.desiredConnections()).isEmpty();
        }

        @Test
        void desiredConnections_excludesExplicitWorkerRole() {
            var manager = activeManager();

            promoteToMember(manager, A);
            promoteToMember(manager, B);
            manager.onMemberDescriptor(coreInfo(A, "10.0.0.1", 7000));
            manager.onMemberDescriptor(workerInfo(B, "10.0.0.2", 7000));
            assertThat(manager.desiredConnections()).containsExactly(new PeerTarget(A, address("10.0.0.1", 7000)));
        }

        @Test
        void desiredConnections_excludesUnknownRole() {
            var manager = activeManager();

            promoteToMember(manager, A);
            promoteToMember(manager, B);
            manager.onMemberDescriptor(unlabeledInfo(A, "10.0.0.1", 7000));
            manager.onMemberDescriptor(unlabeledInfo(B, "10.0.0.2", 7000));
            assertThat(manager.desiredConnections()).isEmpty();
        }

        @Test
        void desiredConnections_excludesUnknownAddress() {
            var manager = activeManager();

            promoteToMember(manager, A);
            promoteToMember(manager, B);
            manager.onMemberDescriptor(coreInfo(B, "10.0.0.2", 7000));
            assertThat(manager.desiredConnections()).containsExactly(new PeerTarget(B, address("10.0.0.2", 7000)));
        }
    }

    @Nested
    class CoreMembers {
        @Test
        void coreMembers_includesExplicitCore_excludesWorkerAndUnknown() {
            var manager = activeManager();

            promoteToMember(manager, A);
            promoteToMember(manager, B);
            promoteToMember(manager, C);
            manager.onMemberDescriptor(coreInfo(A, "10.0.0.1", 7000));
            manager.onMemberDescriptor(workerInfo(B, "10.0.0.2", 7000));
            assertThat(manager.coreMembers()).containsExactly(A);
        }

        @Test
        void coreMembers_excludesDeadMember() {
            var manager = activeManager();

            promoteCoreMember(manager, A);
            driveToDead(manager, B, 4L);
            assertThat(manager.coreMembers()).containsExactly(A);
        }
    }

    @Nested
    class BroadcastEligibleMembers {
        @Test
        void broadcastEligibleMembers_includesObservedMemberSuspect_excludesDead() {
            var manager = activeManager();
            // A: bare OBSERVED (descriptor links the FSM without promoting).
            manager.onMemberDescriptor(coreInfo(A, "10.0.0.1", 7000));
            assertThat(manager.memberStates()).containsEntry(A, "Observed");
            // B: MEMBER.
            promoteToMember(manager, B);
            assertThat(manager.memberStates()).containsEntry(B, "Member");
            // C: SUSPECT (still in the lifecycle).
            promoteToMember(manager, C);
            manager.onSwimSuspect(C, 2L);
            assertThat(manager.memberStates()).containsEntry(C, "Suspect");
            // D: terminally DEAD — the storm's zombie, the only exclusion.
            var d = new NodeId("node-d");

            driveToDead(manager, d, 4L);
            assertThat(manager.memberStates()).containsEntry(d, "Dead");
            assertThat(manager.broadcastEligibleMembers()).as("OBSERVED + MEMBER + SUSPECT stay broadcast targets; only DEAD is excluded")
                      .containsExactlyInAnyOrder(A, B, C);
        }

        @Test
        void broadcastEligibleMembers_includesDeparting() {
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onSwimFaulty(A, 4L);
            manager.onDownHysteresisMet(A);
            assertThat(manager.memberStates()).containsEntry(A, "Departing");
            assertThat(manager.broadcastEligibleMembers()).as("a DEPARTING member is still draining and must keep receiving consensus")
                      .containsExactly(A);
        }

        @Test
        void broadcastEligibleMembers_includesWorkerRole_noRoleFilter() {
            var manager = activeManager();

            promoteToMember(manager, A);
            promoteToMember(manager, B);
            manager.onMemberDescriptor(coreInfo(A, "10.0.0.1", 7000));
            manager.onMemberDescriptor(workerInfo(B, "10.0.0.2", 7000));
            assertThat(manager.broadcastEligibleMembers()).as("broadcast carries more than consensus — NO worker/role filter (#241 later)")
                      .containsExactlyInAnyOrder(A, B);
        }

        @Test
        void broadcastEligibleMembers_excludesDeadMember() {
            var manager = activeManager();

            promoteToMember(manager, A);
            driveToDead(manager, B, 4L);
            assertThat(manager.broadcastEligibleMembers()).containsExactly(A);
        }
    }

    @Nested
    class ReachableMembers {
        @Test
        void reachableMembers_filtersToCountedMembers_preservingOrder() {
            var manager = activeManager();

            promoteToMember(manager, A);
            promoteToMember(manager, B);
            driveToDead(manager, C, 4L);
            assertThat(manager.reachableMembers(List.of(C, B, A))).containsExactly(B, A);
        }

        @Test
        void reachableMembers_emptyWhenNoCandidatesCount() {
            var manager = activeManager();

            driveToDead(manager, A, 4L);
            assertThat(manager.reachableMembers(List.of(A))).isEmpty();
        }

        @Test
        void reachableMembers_includesObservedAndDeparting_excludesOnlyDead() {
            var manager = activeManager();
            // observed: bare descriptor links the FSM in OBSERVED without promoting.
            var observed = new NodeId("observed");

            manager.onMemberDescriptor(coreInfo(observed, "10.0.0.9", 7000));
            assertThat(manager.memberStates()).containsEntry(observed, "Observed");
            // member: promoted MEMBER.
            var member = new NodeId("member");

            promoteToMember(manager, member);
            // suspect: MEMBER then a bare SWIM-suspect.
            var suspect = new NodeId("suspect");

            promoteToMember(manager, suspect);
            manager.onSwimSuspect(suspect, 2L);
            assertThat(manager.memberStates()).containsEntry(suspect, "Suspect");
            // departing: MEMBER then SWIM-faulty + down-hysteresis → DEPARTING (still UP, draining).
            var departing = new NodeId("departing");

            promoteToMember(manager, departing);
            manager.onSwimFaulty(departing, 3L);
            manager.onDownHysteresisMet(departing);
            assertThat(manager.memberStates()).containsEntry(departing, "Departing");
            // dead: co-confirmed.
            var dead = new NodeId("dead");

            driveToDead(manager, dead, 4L);
            assertThat(manager.memberStates()).containsEntry(dead, "Dead");
            assertThat(manager.reachableMembers(List.of(observed, member, suspect, departing, dead))).as("best-effort serving set is NOT-DEAD: OBSERVED + DEPARTING serve too, only DEAD is excluded")
                      .containsExactly(observed, member, suspect, departing);
        }
    }

    @Nested
    class MemberDescriptors {
        @Test
        void memberDescriptor_returnsStoredAddressRoleSource() {
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onMemberDescriptor(sourcedInfo(A, "10.0.0.1", 7000, "core", "seed"));
            var descriptor = descriptorOf(manager, A);

            assertThat(descriptor.address()).isEqualTo(Option.some(address("10.0.0.1", 7000)));
            assertThat(descriptor.role()).isEqualTo("core");
            assertThat(descriptor.source()).isEqualTo("seed");
        }

        @Test
        void memberDescriptor_untrackedId_returnsNone() {
            var manager = activeManager();

            assertThat(manager.memberDescriptor(A).isEmpty()).isTrue();
        }

        @Test
        void memberDescriptor_survivesIntoDead_sourceStillQueryable() {
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onMemberDescriptor(sourcedInfo(A, "10.0.0.1", 7000, "core", "replacement"));
            manager.onSwimFaulty(A, 4L);
            manager.onLivenessGone(A);
            awaitDead(manager, A);
            assertThat(manager.memberStates()).containsEntry(A, "Dead");
            assertThat(descriptorOf(manager, A).source()).isEqualTo("replacement");
        }

        @Test
        void memberDescriptors_snapshotsAllTrackedMembers() {
            var manager = activeManager();

            promoteToMember(manager, A);
            promoteToMember(manager, B);
            manager.onMemberDescriptor(sourcedInfo(A, "10.0.0.1", 7000, "core", "seed"));
            manager.onMemberDescriptor(sourcedInfo(B, "10.0.0.2", 7000, "worker", "scale-up"));
            var snapshot = manager.memberDescriptors();

            assertThat(snapshot).containsOnlyKeys(A, B);
            assertThat(snapshot.get(A).source()).isEqualTo("seed");
            assertThat(snapshot.get(B).role()).isEqualTo("worker");
        }

        @Test
        void memberDescriptors_unobservedMember_carriesUnknownDescriptor() {
            var manager = activeManager();

            promoteToMember(manager, A);
            var snapshot = manager.memberDescriptors();

            assertThat(snapshot).containsKey(A);
            assertThat(snapshot.get(A).address().isEmpty()).isTrue();
            assertThat(snapshot.get(A).role()).isEmpty();
        }
    }

    // --- helpers ---
    private static MemberDescriptor descriptorOf(MembershipFsm manager, NodeId id) {
        return manager.memberDescriptor(id)
                      .or(MemberDescriptor.UNKNOWN);
    }

    private static NodeAddress address(String host, int port) {
        return NodeAddress.nodeAddress(host, port).unwrap();
    }

    private static NodeInfo sourcedInfo(NodeId id, String host, int port, String role, String source) {
        return labeledInfo(id, host, port, Map.of(NodeInfo.LABEL_ROLE, role, NodeInfo.LABEL_SOURCE, source));
    }

    private static NodeInfo coreInfo(NodeId id, String host, int port) {
        return labeledInfo(id, host, port, Map.of(NodeInfo.LABEL_ROLE, "core"));
    }

    private static NodeInfo workerInfo(NodeId id, String host, int port) {
        return labeledInfo(id, host, port, Map.of(NodeInfo.LABEL_ROLE, "worker"));
    }

    private static NodeInfo unlabeledInfo(NodeId id, String host, int port) {
        return labeledInfo(id, host, port, Map.of());
    }

    private static NodeInfo labeledInfo(NodeId id, String host, int port, Map<String, String> labels) {
        return NodeInfo.nodeInfo(id, address(host, port), labels);
    }

    /// A NodeInfo whose dial-preferred (resolved) address is ABSENT (null) — its derived
    /// MemberDescriptor has an empty address. Used to exercise the address-downgrade guard.
    private static NodeInfo addresslessInfo(NodeId id) {
        return NodeInfo.nodeInfo(id, address("0.0.0.0", 1), Map.of(NodeInfo.LABEL_ROLE, "core"), null);
    }

    /// Address-less observation carrying a conflicting worker label; admitted role remains immutable.
    private static NodeInfo addresslessWorkerInfo(NodeId id) {
        return NodeInfo.nodeInfo(id, address("0.0.0.0", 1), Map.of(NodeInfo.LABEL_ROLE, "worker"), null);
    }

    /// An observation with NO resolved address and NO labels — the degenerate gossip-rebuilt
    /// NodeInfo. Exercises the combined per-field downgrade guard (Wave 2 / audit M9).
    private static NodeInfo addresslessUnlabeledInfo(NodeId id) {
        return NodeInfo.nodeInfo(id, address("0.0.0.0", 1), Map.of(), null);
    }

    private static void promoteCoreMember(MembershipFsm manager, NodeId id) {
        manager.onMemberDescriptor(coreNodeInfo(id));
        promoteToMember(manager, id);
    }

    private static void promoteToMember(MembershipFsm manager, NodeId id) {
        manager.onSwimHealthy(id, 1L);
    }

    /// Membership-FSM unification (Wave D, consumer #4): the FSM-state → quiescence `HealthHint`
    /// projection that replaces the SWIM-hints map feeding `ClusterQuiescenceEvaluator`. Downgrade-only
    /// (DEAD → FAULTY, SUSPECT → SUSPECTED); every healthy-by-construction state is OMITTED so the
    /// projector defaults it to HEALTHY — reproducing the swimHints semantics exactly.
    @Nested
    class HealthHints {
        @Test
        void member_isOmitted_soProjectorDefaultsHealthy() {
            var manager = activeManager();

            promoteToMember(manager, A);
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            assertThat(manager.healthHints()).doesNotContainKey(A);
        }

        @Test
        void observed_isOmitted_soProjectorDefaultsHealthy() {
            var manager = activeManager();

            manager.onMemberDescriptor(unlabeledInfo(A, "host-a", 9001));
            assertThat(manager.memberStates()).containsEntry(A, "Observed");
            assertThat(manager.healthHints()).doesNotContainKey(A);
        }

        @Test
        void suspect_mapsToSuspected() {
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onSwimSuspect(A, 2L);
            assertThat(manager.memberStates()).containsEntry(A, "Suspect");
            assertThat(manager.healthHints()).containsEntry(A, HealthHint.SUSPECTED);
        }

        @Test
        void departing_isOmitted_soProjectorDefaultsHealthy() {
            var manager = activeManager();

            promoteToMember(manager, A);
            manager.onSwimSuspect(A, 2L);
            manager.onDownHysteresisMet(A);
            assertThat(manager.memberStates()).containsEntry(A, "Departing");
            assertThat(manager.healthHints()).doesNotContainKey(A);
        }

        @Test
        void dead_isOmitted_soTombstoneNeverPoisonsQuiescence() {
            var manager = activeManager();

            driveToDead(manager, A, 4L);
            assertThat(manager.memberStates()).as("the member is retained in the map as a DEAD tombstone for incarnation-fenced rejoin")
                      .containsEntry(A, "Dead");
            assertThat(manager.healthHints()).as("#68 — a terminally-DEAD tombstone must NOT emit a FAULTY quiesce hint")
                      .doesNotContainKey(A);
        }

        @Test
        void mixedCluster_carriesSuspectButNotDead() {
            var manager = activeManager();

            promoteToMember(manager, A);
            promoteToMember(manager, B);
            manager.onSwimSuspect(B, 2L);
            driveToDead(manager, C, 4L);
            var hints = manager.healthHints();

            assertThat(hints).as("a HEALTHY member is omitted (projector defaults it to HEALTHY)").doesNotContainKey(A);
            assertThat(hints).as("a SUSPECT member is carried — a real in-progress death still blocks quiescence")
                      .containsEntry(B, HealthHint.SUSPECTED);
            assertThat(hints).as("#68 — a co-confirmed-DEAD ghost is filtered out, so it cannot pin DEGRADED")
                      .doesNotContainKey(C);
        }

        /// #68 core regression: a SUSPECT (real in-progress death) STILL blocks quiescence while a
        /// terminally-DEAD ghost does NOT — only terminal DEAD is filtered, the SUSPECT window is
        /// preserved so genuine deaths are not masked.
        @Test
        void healthHints_suspectPresentDeadAbsent_onlyTerminalDeadIsFiltered() {
            var manager = activeManager();

            promoteToMember(manager, A);  // healthy MEMBER
            promoteToMember(manager, B);
            manager.onSwimSuspect(B, 2L);  // SUSPECT — real in-progress death
            driveToDead(manager, C, 4L);  // co-confirmed terminally DEAD ghost
            assertThat(manager.memberStates()).containsEntry(A, "Member")
                      .containsEntry(B, "Suspect")
                      .containsEntry(C, "Dead");
            var hints = manager.healthHints();

            assertThat(hints).as("a genuinely co-confirmed-DEAD member is absent (its FAULTY tombstone is filtered)")
                      .doesNotContainKey(C);
            assertThat(hints).as("a SUSPECT member is still present, so real deaths block quiescence during the SUSPECT window")
                      .containsEntry(B, HealthHint.SUSPECTED);
            assertThat(hints).as("the healthy MEMBER is omitted (projector defaults it to HEALTHY)")
                      .doesNotContainKey(A);
        }
    }

    /// #68 — the quiesce SUSPECTED health-hint ages out after a TTL of no fresh doubt (parity with the
    /// legacy `SwimHintsRegistry#currentTtlFiltered`), while the member STAYS in FSM SUSPECT and in
    /// `countedMembers` (membership unaffected). The default factory uses TTL = `Long.MAX_VALUE`
    /// (never decay), so this is exercised only via the clock-injecting factory overload.
    @Nested
    class SuspectHintTtlDecay {
        private static final long TTL_MS = 1000L;

        @Test
        void suspectHint_freshDoubt_isSuspected() {
            var clock = new long[]{10_000L};
            var manager = ttlManager(clock);

            promoteToMember(manager, A);
            manager.onSwimFaulty(A, 2L);
            assertThat(manager.memberStates()).containsEntry(A, "Suspect");
            assertThat(manager.healthHints()).containsEntry(A, HealthHint.SUSPECTED);
        }

        @Test
        void suspectHint_pastTtl_decaysToHealthyButStillCounts() {
            var clock = new long[]{10_000L};
            var manager = ttlManager(clock);

            promoteToMember(manager, A);
            manager.onSwimFaulty(A, 2L);
            clock[0] = 10_000L + TTL_MS + 1L;
            assertThat(manager.healthHints()).as("a stale one-shot SWIM-suspect decays OUT of the quiesce hint after the TTL")
                      .doesNotContainKey(A);
            assertThat(manager.memberStates()).as("membership is unaffected — the member stays in FSM SUSPECT")
                      .containsEntry(A, "Suspect");
            assertThat(manager.countedMembers()).as("a decayed-hint SUSPECT still counts toward effective membership")
                      .contains(A);
        }

        @Test
        void suspectHint_freshDoubtAfterDecay_reStampsToSuspected() {
            var clock = new long[]{10_000L};
            var manager = ttlManager(clock);

            promoteToMember(manager, A);
            manager.onSwimFaulty(A, 2L);
            clock[0] = 10_000L + TTL_MS + 1L;
            assertThat(manager.healthHints()).doesNotContainKey(A);
            // A fresh doubt re-stamps the doubt time → SUSPECTED again.
            manager.onSwimSuspect(A, 3L);
            assertThat(manager.healthHints()).containsEntry(A, HealthHint.SUSPECTED);
        }

        private static MembershipFsm ttlManager(long[] clock) {
            return MembershipFsm.membershipFsm(FsmObserver.noop(), () -> clock[0], TTL_MS);
        }
    }

    /// #131 Model C — DEFERRED terminal eviction. A node co-confirmed dead (SWIM-FAULTY ∧
    /// liveness-gone) during a brief network partition stays SUSPECT (counted, recoverable) instead of
    /// marching straight to DEAD. Terminal DEAD is reached only when the per-member backstop timer
    /// (= `quorumLossDrainThreshold`) fires OR via the existing confirmed-departure paths. A partition
    /// shorter than the backstop heals while the node is SUSPECT (a `SwimHealthy` recovery edge cancels
    /// the backstop) → it rejoins via SUSPECT→MEMBER and is never fenced. These tests drive the
    /// real-time backstop through the explicit-window factory overload: a LONG window proves the
    /// SUSPECT hold, a SHORT window proves the backstop fires and that a recovery cancels it.
    @Nested
    class ModelCBackstop {
        /// 30s window — long enough that the backstop CANNOT fire during the synchronous assertion, so
        /// the member is observed in its deferred SUSPECT hold.
        private static final TimeSpan LONG_BACKSTOP = TimeSpan.timeSpan(30).seconds();
        /// 150ms window — short enough to fire promptly when no recovery cancels it.
        private static final TimeSpan FIRING_BACKSTOP = TimeSpan.timeSpan(150).millis();

        /// Co-confirmed death (both planes) NO LONGER marches straight to DEAD: with a long backstop
        /// the member is held in SUSPECT and still counts immediately after co-confirmation.
        @Test
        void coConfirmedDead_dualSignal_staysSuspectAndCountedNotDead() {
            var manager = backstopManager(LONG_BACKSTOP);

            promoteToMember(manager, A);
            manager.onSwimFaulty(A, 4L);
            manager.onLivenessGone(A);
            assertThat(manager.memberStates()).as("co-confirmed death is DEFERRED — the member is held SUSPECT, not DEAD")
                      .containsEntry(A, "Suspect");
            assertThat(manager.countedMembers()).as("a held-SUSPECT co-confirmed member still counts (recoverable)")
                      .contains(A);
        }

        /// The core anti-#131 property: a `SwimHealthy` recovery within the backstop window cancels the
        /// pending terminal, recovers SUSPECT→MEMBER, and the member is STILL not DEAD after the window
        /// has comfortably elapsed (the timer was cancelled, not merely outrun).
        @Test
        void coConfirmedDead_recoveryBeforeBackstop_cancelsBackstopAndRecoversToMember() {
            var manager = backstopManager(FIRING_BACKSTOP);

            promoteToMember(manager, A);
            manager.onSwimFaulty(A, 4L);
            manager.onLivenessGone(A);
            // Recovery lands inside the window: higher incarnation drives SUSPECT→MEMBER and clears the
            // co-confirmation flags, cancelling the armed backstop.
            manager.onSwimHealthy(A, 5L);
            assertThat(manager.memberStates()).as("a recovery edge within the window recovers the member SUSPECT→MEMBER")
                      .containsEntry(A, "Member");
            assertThat(manager.countedMembers()).contains(A);
            // Wait WELL beyond the backstop window: a cancelled timer must never fire.
            await().pollDelay(FIRING_BACKSTOP.millis() * 3,
                              TimeUnit.MILLISECONDS)
                 .atMost(2, TimeUnit.SECONDS)
                 .untilAsserted(() -> assertThat(manager.memberStates()).as("the cancelled backstop must NOT later evict the recovered member")
                                                .containsEntry(A, "Member"));
        }

        /// No recovery: the backstop fires after the window and performs the original terminal march —
        /// the member reaches DEAD and drops out of the count.
        @Test
        void coConfirmedDead_backstopExpires_evictsToDead() {
            var manager = backstopManager(FIRING_BACKSTOP);

            promoteToMember(manager, A);
            manager.onSwimFaulty(A, 4L);
            manager.onLivenessGone(A);
            await().atMost(2, TimeUnit.SECONDS)
                 .untilAsserted(() -> assertThat(manager.memberStates()).containsEntry(A, "Dead"));
            assertThat(manager.countedMembers()).as("a backstop-evicted member is no longer counted").doesNotContain(A);
        }

        /// Regression guard: ONE plane alone (bare SWIM-FAULTY, no liveness-gone) never arms the
        /// backstop and never reaches DEAD — it stays SUSPECT and counted even after the window.
        @Test
        void singleSignal_swimFaultyOnly_staysSuspectNoBackstopTerminal() {
            var manager = backstopManager(FIRING_BACKSTOP);

            promoteToMember(manager, A);
            manager.onSwimFaulty(A, 4L);
            assertThat(manager.memberStates()).containsEntry(A, "Suspect");
            assertThat(manager.countedMembers()).contains(A);
            // Past the window a single-plane signal still must not have evicted.
            await().pollDelay(FIRING_BACKSTOP.millis() * 3,
                              TimeUnit.MILLISECONDS)
                 .atMost(2, TimeUnit.SECONDS)
                 .untilAsserted(() -> {
                                    assertThat(manager.memberStates()).as("a single death plane never arms the backstop, never evicts")
                                              .containsEntry(A, "Suspect");
                                    assertThat(manager.countedMembers()).contains(A);
                                });
        }

        private static MembershipFsm backstopManager(TimeSpan backstop) {
            return MembershipFsm.membershipFsm(FsmObserver.noop(), System::currentTimeMillis, NO_HINT_DECAY, backstop);
        }
    }

    /// Drive `id` to terminal DEAD via co-confirmation (SWIM-FAULTY ∧ liveness-gone) and AWAIT the
    /// Model C backstop firing. Callers built with [`#activeManager`] use
    /// the 40ms [`#SHORT_BACKSTOP`], so DEAD lands within the [`#awaitDead`] ceiling. The deferral
    /// behaviour itself (the SUSPECT hold before the backstop) is covered by [`ModelCBackstop`].
    /// MEMBER at incarnation 1, then DEPARTING from silence, not from an order.
    private static void departSilently(MembershipFsm manager, NodeId id) {
        promoteToMember(manager, id);
        manager.onSwimSuspect(id, 1L);
        manager.onDownHysteresisMet(id);
        assertThat(manager.memberStates()).containsEntry(id, "Departing");
    }

    private static void driveToDead(MembershipFsm manager, NodeId id, long incarnation) {
        promoteToMember(manager, id);
        manager.onSwimFaulty(id, incarnation);
        manager.onLivenessGone(id);
        awaitDead(manager, id);
    }

    private static NodeId[] fivePromotedMembers(MembershipFsm manager) {
        var ids = new NodeId[]{new NodeId("m0"), new NodeId("m1"), new NodeId("m2"), new NodeId("m3"), new NodeId("m4")};

        for (var id : ids) {
            promoteToMember(manager, id);
        }

        return ids;
    }

    /// FIX 2 (B5-facet-2): the leader-side dial-set MUST include EVERY FSM Member regardless of
    /// incarnation provenance. A freshly-joined replacement reaches MEMBER at incarnation=0 (the
    /// SWIM gossip-rebuilt incarnation, before any real-incarnation SwimHealthy lands); it is a
    /// counted member and the transport must reconcile to it. These tests pin the invariant
    /// against any future incarnation gate creeping into the dial-target computation.
    @Nested
    class DialSetIncarnationProvenance {
        @Test
        void desiredConnections_includesIncarnationZeroMember() {
            var manager = activeManager();

            manager.onMemberDescriptor(coreNodeInfo(A));
            manager.onSwimHealthy(A, 0L);
            assertThat(manager.memberStates()).containsEntry(A, "Member");
            assertThat(dialIds(manager)).as("an inc-0 FSM Member must appear in the dial set").contains(A);
        }

        @Test
        void desiredConnections_includesBothIncZeroAndRealIncarnationMembers() {
            var manager = activeManager();

            manager.onMemberDescriptor(coreNodeInfo(A));
            manager.onSwimHealthy(A, 0L);
            manager.onMemberDescriptor(coreNodeInfo(B));
            manager.onSwimHealthy(B, 1_781_178_206_970L);
            assertThat(dialIds(manager)).as("the inc-0 member is NOT excluded while its real-incarnation peer is dialed")
                      .contains(A, B);
        }
    }

    private static NodeInfo coreNodeInfo(NodeId id) {
        return NodeInfo.nodeInfo(id, new NodeAddress(id.id(), 6000), java.util.Map.of(NodeInfo.LABEL_ROLE, "core"));
    }

    private static java.util.Set<NodeId> dialIds(MembershipFsm manager) {
        return manager.desiredConnections()
                      .stream()
                      .map(org.pragmatica.aether.deployment.membership.fsm.PeerTarget::id)
                      .collect(java.util.stream.Collectors.toSet());
    }
}
