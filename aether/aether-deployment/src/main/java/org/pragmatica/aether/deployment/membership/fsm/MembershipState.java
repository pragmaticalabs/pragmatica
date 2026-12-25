// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.fsm;

import org.pragmatica.aether.deployment.membership.fsm.MembershipEvent.DownHysteresisMet;
import org.pragmatica.aether.deployment.membership.fsm.MembershipEvent.DrainAcknowledged;
import org.pragmatica.aether.deployment.membership.fsm.MembershipEvent.DrainRequested;
import org.pragmatica.aether.deployment.membership.fsm.MembershipEvent.DrainUnacknowledged;
import org.pragmatica.aether.deployment.membership.fsm.MembershipEvent.JoinGraceExpiredNeverHealthy;
import org.pragmatica.aether.deployment.membership.fsm.MembershipEvent.LivenessGone;
import org.pragmatica.aether.deployment.membership.fsm.MembershipEvent.PeerConnected;
import org.pragmatica.aether.deployment.membership.fsm.MembershipEvent.PeerDisconnected;
import org.pragmatica.aether.deployment.membership.fsm.MembershipEvent.Stopped;
import org.pragmatica.aether.deployment.membership.fsm.MembershipEvent.SwimDeparted;
import org.pragmatica.aether.deployment.membership.fsm.MembershipEvent.SwimFaulty;
import org.pragmatica.aether.deployment.membership.fsm.MembershipEvent.SwimHealthy;
import org.pragmatica.aether.deployment.membership.fsm.MembershipEvent.SwimSuspect;
import org.pragmatica.aether.deployment.membership.fsm.MembershipEvent.SwimUnknown;
import org.pragmatica.aether.deployment.membership.fsm.MembershipEvent.UpHysteresisMet;
import org.pragmatica.lang.Contract;
import org.pragmatica.statemachine.FsmState;
import org.pragmatica.statemachine.TransitionRequest;


/// Per-member shadow membership FSM (Phase 1, model only — no wiring, no behaviour change).
///
/// Each instance tracks the lifecycle of one peer identity as observed through SWIM gossip,
/// transport connectivity, hysteresis debouncing, and operator drain/stop signals. The cardinal
/// invariant is `countsTowardEffective()`: it answers "does this member contribute to the
/// effective on-duty count?" — and crucially a transient flap (MEMBER → SUSPECT) must NOT drop the
/// count, otherwise a momentary SWIM doubt collapses quorum/effective-size accounting (the churn
/// cure, spec §3.1).
///
/// States (spec §3.1):
/// - [`Observed`] — seen, not yet promoted. `countsTowardEffective() = false`.
/// - [`Member`] — promoted, on-duty core. `countsTowardEffective() = true`.
/// - [`Suspect`] — was MEMBER, transient doubt, debouncing. `countsTowardEffective() = true`.
/// - [`Departing`] — confirmed leaving. `false`.
/// - [`Dead`] — confirmed gone; terminal for this identity, carries the incarnation it died at.
///   `false`.
///
/// DEAD stamping: on entry to DEAD the FSM records `terminalIncarnation` from the highest SWIM
/// incarnation seen so far for this identity (tracked in [`MembershipContext#lastSeenIncarnation`]).
/// `SwimFaulty` / `SwimSuspect` / `SwimDeparted` update that high-water mark as they flow through.
/// The `Stopped` / `JoinGraceExpiredNeverHealthy` / drain-driven DEAD edges therefore stamp the
/// last incarnation the cluster ever attributed to this identity. Rejoin fencing (spec §4 bug #2):
/// a `SwimHealthy(inc)` arriving in DEAD reopens the identity (→ OBSERVED) only when
/// `inc > terminalIncarnation`; a same-or-lower incarnation is a stale gossip echo and is ignored. The
/// end of an acknowledged drain is not reopened by any incarnation (#4648).
/// Governor/admission evidence uses a separate durable process-epoch high-water and terminal
/// fence. A SWIM refutation cannot advance that epoch, and a process restart cannot rewrite SWIM
/// history. Each evidence path compares only values from its own domain.
public sealed interface MembershipState extends FsmState<MembershipState, MembershipEvent> permits MembershipState.Observed, MembershipState.Member, MembershipState.Suspect, MembershipState.Departing, MembershipState.Dead {
    MembershipContext ctx();
    /// Whether this member contributes to the effective on-duty count. The flap-resistant cure:
    /// SUSPECT still counts, so a transient SWIM doubt never drops the effective size.
    boolean countsTowardEffective();

    // --- State records ---
    /// Seen, not yet promoted. Does not count toward the effective set.
    record Observed(MembershipContext ctx) implements MembershipState {
        @Override
        public boolean countsTowardEffective() {
            return false;
        }

        @Contract
        @Override
        public void handle(MembershipEvent event, TransitionRequest<MembershipState, MembershipEvent> tx) {
            switch (event) {
                case SwimHealthy e -> tx.handle(() -> ctx.observeIncarnation(e.incarnation()));
                case MembershipEvent.GovernorHealthy _ -> tx.ignore();
                case MembershipEvent.WorkerAdmissionHealthy _ -> tx.ignore();
                case PeerConnected _ -> tx.ignore();
                case UpHysteresisMet _ -> tx.transitionTo(ctx.memberState());
                case SwimSuspect e -> tx.handle(() -> ctx.observeIncarnation(e.incarnation()));
                case SwimFaulty e -> tx.handle(() -> ctx.observeIncarnation(e.incarnation()));
                case PeerDisconnected _ -> tx.ignore();
                case LivenessGone _ -> tx.ignore();
                case DownHysteresisMet _ -> tx.ignore();
                case SwimDeparted e -> departViaSwim(ctx, e, tx);
                case SwimUnknown _ -> tx.ignore();
                case DrainRequested _ -> tx.transitionTo(ctx.orderedDeparting());
                case Stopped _ -> tx.transitionTo(ctx.dead());
                case DrainAcknowledged _, DrainUnacknowledged _ -> tx.ignore();
                case JoinGraceExpiredNeverHealthy _ -> tx.transitionTo(ctx.dead());
            }
        }
    }

    /// Promoted, on-duty core. Counts toward the effective set.
    record Member(MembershipContext ctx) implements MembershipState {
        @Override
        public boolean countsTowardEffective() {
            return true;
        }

        @Contract
        @Override
        public void handle(MembershipEvent event, TransitionRequest<MembershipState, MembershipEvent> tx) {
            switch (event) {
                case SwimHealthy e -> tx.handle(() -> ctx.observeIncarnation(e.incarnation()));
                case MembershipEvent.GovernorHealthy _ -> tx.ignore();
                case MembershipEvent.WorkerAdmissionHealthy _ -> tx.ignore();
                case PeerConnected _ -> tx.ignore();
                case UpHysteresisMet _ -> tx.ignore();
                case SwimSuspect e -> doubtToSuspect(ctx, e.incarnation(), tx);
                case SwimFaulty e -> doubtToSuspect(ctx, e.incarnation(), tx);
                case PeerDisconnected _ -> tx.transitionTo(ctx.suspect());
                case LivenessGone _ -> tx.transitionTo(ctx.suspect());
                case DownHysteresisMet _ -> tx.ignore();
                case SwimDeparted e -> departViaSwim(ctx, e, tx);
                case SwimUnknown _ -> tx.ignore();
                case DrainRequested _ -> tx.transitionTo(ctx.orderedDeparting());
                case Stopped _ -> tx.transitionTo(ctx.dead());
                case DrainAcknowledged _, DrainUnacknowledged _ -> tx.ignore();
                case JoinGraceExpiredNeverHealthy _ -> tx.ignore();
            }
        }
    }

    /// Was MEMBER, transient doubt, debouncing. STILL counts toward the effective set — a flap must
    /// not drop the count (spec §3.1 churn cure). Exits to MEMBER (recover) or DEPARTING (bounded,
    /// invariant I4).
    record Suspect(MembershipContext ctx) implements MembershipState {
        @Override
        public boolean countsTowardEffective() {
            return true;
        }

        @Contract
        @Override
        public void handle(MembershipEvent event, TransitionRequest<MembershipState, MembershipEvent> tx) {
            switch (event) {
                case SwimHealthy e -> recoverToMember(ctx, e.incarnation(), tx);
                case MembershipEvent.GovernorHealthy _ -> tx.transitionTo(ctx.memberState());
                case MembershipEvent.WorkerAdmissionHealthy _ -> tx.transitionTo(ctx.memberState());
                // Death-ward boundary rule (Wave 7, ratified): transport may report DEATH, never
                // LIFE. A transport connection must not revive a SWIM-suspected member — recovery
                // goes ONLY through SwimHealthy (SWIM probe-ack authority) or UpHysteresisMet
                // (presence hysteresis). Observed live: a falsely-suspected node was
                // transport-revived seconds before SWIM killed it anyway.
                case PeerConnected _ -> tx.ignore();
                case UpHysteresisMet _ -> tx.transitionTo(ctx.memberState());
                case SwimSuspect e -> tx.handle(() -> ctx.observeIncarnation(e.incarnation()));
                case SwimFaulty e -> tx.handle(() -> ctx.observeIncarnation(e.incarnation()));
                case PeerDisconnected _ -> tx.ignore();
                case LivenessGone _ -> tx.ignore();
                case DownHysteresisMet _ -> tx.transitionTo(ctx.departing());
                case SwimDeparted e -> departViaSwim(ctx, e, tx);
                case SwimUnknown _ -> tx.ignore();
                case DrainRequested _ -> tx.transitionTo(ctx.orderedDeparting());
                case Stopped _ -> tx.transitionTo(ctx.dead());
                case DrainAcknowledged _, DrainUnacknowledged _ -> tx.ignore();
                case JoinGraceExpiredNeverHealthy _ -> tx.ignore();
            }
        }
    }

    /// Confirmed leaving — decision pending. Does not count toward the effective set. No longer an
    /// inescapable trap (H2, cluster-topology-overhaul Wave 7): besides the terminal `Stopped`
    /// edge, a `SwimHealthy` carrying a STRICTLY HIGHER incarnation than the high-water mark
    /// recovers a member whose departure was not ordered back to MEMBER (it refuted the suspicion),
    /// and the manager-armed DEPARTING timeout ([`MembershipFsm`]) terminalizes a drainer that goes silent via a delayed `Stopped`. When
    /// that timeout finds a drain-initiated departure the target never acknowledged and no death
    /// evidence corroborates, the manager dispatches `DrainUnacknowledged` instead, which withdraws
    /// the drain back to MEMBER (#1054 — the DRAIN never reached a live target). All other signals
    /// are absorbed.
    ///
    /// #4648: a sign of life never undoes an ORDERED departure, whatever its incarnation ([`#aliveWhileDeparting`]). The
    /// withdrawal at expiry is its only way back, and an acknowledged one has none. An order that finds a departure from silence
    /// makes it an ordered one, once; a repeated order changes nothing.
    record Departing(MembershipContext ctx, Departure departure) implements MembershipState {
        @Override
        public boolean countsTowardEffective() {
            return false;
        }

        @Contract
        @Override
        public void handle(MembershipEvent event, TransitionRequest<MembershipState, MembershipEvent> tx) {
            switch (event) {
                case Stopped _ -> tx.transitionTo(departure == Departure.ACKNOWLEDGED
                                                  ? ctx.drainedDead()
                                                  : ctx.dead());
                case DrainRequested _ -> orderWhileDeparting(ctx, departure, tx);
                case DrainAcknowledged _ -> acknowledgeDrain(ctx, departure, tx);
                case DrainUnacknowledged _ -> withdrawDrain(ctx, tx);
                case SwimDeparted e -> tx.handle(() -> ctx.observeIncarnation(e.incarnation()));
                case SwimFaulty e -> faultyWhileDeparting(ctx, departure, e.incarnation(), tx);
                case SwimHealthy e -> aliveWhileDeparting(ctx, departure, e.incarnation(), tx);
                // Process evidence never cancels a departure: a departing identity only goes forward.
                case MembershipEvent.GovernorHealthy _ -> tx.ignore();
                case MembershipEvent.WorkerAdmissionHealthy _ -> tx.ignore();
                case PeerConnected _, UpHysteresisMet _, SwimSuspect _, PeerDisconnected _, LivenessGone _, DownHysteresisMet _, SwimUnknown _, JoinGraceExpiredNeverHealthy _ -> tx.ignore();
            }
        }
    }

    /// What put a member into [`Departing`] (#4648).
    enum Departure {
        /// Sustained silence or a graceful SWIM leave.
        UNORDERED,
        /// A drain was ordered. The member may not have got the order.
        ORDERED,
        /// A drain was ordered and the member acknowledged it. From here its process only ends.
        ACKNOWLEDGED
    }

    /// Confirmed gone; terminal for this identity. Carries the incarnation it died at. A
    /// higher-incarnation `SwimHealthy` reopens the identity (rejoin → OBSERVED); a same-or-lower
    /// incarnation is a stale echo and is ignored. Does not count toward the effective set.
    ///
    /// #4648: `drained` marks the end of an acknowledged drain. The process is on its way out, so no incarnation reopens the
    /// record. A new process under the same node id is refused by its boot token before its incarnation gets here.
    record Dead(MembershipContext ctx, long terminalIncarnation, boolean drained) implements MembershipState {
        @Override
        public boolean countsTowardEffective() {
            return false;
        }

        @Contract
        @Override
        public void handle(MembershipEvent event, TransitionRequest<MembershipState, MembershipEvent> tx) {
            switch (event) {
                case SwimHealthy e -> rejoinIfNewer(ctx, this, e.incarnation(), tx);
                // Terminal removal (owner ruling, session 28): process evidence never reopens a dead
                // identity. A recovered worker is a new node with a fresh NodeId.
                case MembershipEvent.GovernorHealthy _ -> tx.ignore();
                case MembershipEvent.WorkerAdmissionHealthy _ -> tx.ignore();
                case PeerConnected _ -> tx.ignore();
                case UpHysteresisMet _ -> tx.ignore();
                case SwimSuspect _ -> tx.ignore();
                case SwimFaulty _ -> tx.ignore();
                case PeerDisconnected _ -> tx.ignore();
                case LivenessGone _ -> tx.ignore();
                case DownHysteresisMet _ -> tx.ignore();
                case SwimDeparted _ -> tx.ignore();
                case SwimUnknown _ -> tx.ignore();
                case DrainRequested _ -> tx.ignore();
                case Stopped _ -> tx.ignore();
                case DrainAcknowledged _, DrainUnacknowledged _ -> tx.ignore();
                case JoinGraceExpiredNeverHealthy _ -> tx.ignore();
            }
        }
    }

    // --- Shared action helpers ---
    /// MEMBER/SUSPECT doubt path (`SwimSuspect` / `SwimFaulty`): record the incarnation for DEAD
    /// stamping, then move to SUSPECT (which still counts toward effective).
    private static void doubtToSuspect(MembershipContext ctx,
                                       long incarnation,
                                       TransitionRequest<MembershipState, MembershipEvent> tx) {
        ctx.observeIncarnation(incarnation);
        tx.transitionTo(ctx.suspect());
    }

    /// SUSPECT recovery (`SwimHealthy`): record the incarnation, then move back to MEMBER. The
    /// effective count was never dropped — SUSPECT counts — so this is a clean flap recovery.
    private static void recoverToMember(MembershipContext ctx,
                                        long incarnation,
                                        TransitionRequest<MembershipState, MembershipEvent> tx) {
        ctx.observeIncarnation(incarnation);
        tx.transitionTo(ctx.memberState());
    }

    /// Graceful SWIM-driven leave (`SwimDeparted`): record the incarnation, then move to DEPARTING.
    /// The terminal DEAD edge follows on a subsequent `Stopped`.
    private static void departViaSwim(MembershipContext ctx,
                                      SwimDeparted event,
                                      TransitionRequest<MembershipState, MembershipEvent> tx) {
        ctx.observeIncarnation(event.incarnation());
        tx.transitionTo(ctx.departing());
    }

    /// A drain was ordered for a member that already departs from silence (#4648): from here the rules of an ordered departure
    /// apply. The manager restarts the DEPARTING timeout on this transition, so a repeated order must not make it again.
    private static void orderWhileDeparting(MembershipContext ctx,
                                            Departure departure,
                                            TransitionRequest<MembershipState, MembershipEvent> tx) {
        if (departure == Departure.UNORDERED) {
            tx.transitionTo(ctx.orderedDeparting());
        } else {
            tx.ignore();
        }
    }

    /// The member acknowledged its drain. What it announced before is recorded: from here the departure only goes forward.
    private static void acknowledgeDrain(MembershipContext ctx,
                                         Departure departure,
                                         TransitionRequest<MembershipState, MembershipEvent> tx) {
        if (departure == Departure.ORDERED) {
            ctx.adoptHeldIncarnation();
            tx.transitionTo(ctx.acknowledgedDeparting());
        } else {
            tx.ignore();
        }
    }

    /// The drain never reached a live target (#1054): back to MEMBER, at the incarnation learned meanwhile.
    private static void withdrawDrain(MembershipContext ctx, TransitionRequest<MembershipState, MembershipEvent> tx) {
        ctx.adoptHeldIncarnation();
        tx.transitionTo(ctx.memberState());
    }

    /// SWIM declared the member faulty at `incarnation` while its drain is unacknowledged: that incarnation is over, so a DEAD
    /// record that follows carries it. The other departures have no incarnation held outside the mark.
    private static void faultyWhileDeparting(MembershipContext ctx,
                                             Departure departure,
                                             long incarnation,
                                             TransitionRequest<MembershipState, MembershipEvent> tx) {
        if (departure == Departure.ORDERED) {
            tx.handle(() -> ctx.observeIncarnation(incarnation));
        } else {
            tx.ignore();
        }
    }

    /// A sign of life in DEPARTING, by what caused the departure (#4648). Only an unordered one is taken back by it.
    private static void aliveWhileDeparting(MembershipContext ctx,
                                            Departure departure,
                                            long incarnation,
                                            TransitionRequest<MembershipState, MembershipEvent> tx) {
        switch (departure) {
            case UNORDERED -> recoverFromDepartingIfNewer(ctx, incarnation, tx);
            case ORDERED -> tx.handle(() -> ctx.holdIncarnation(incarnation));
            case ACKNOWLEDGED -> tx.handle(() -> ctx.observeIncarnation(incarnation));
        }
    }

    /// DEPARTING recovery (H2, cluster-topology-overhaul Wave 7): a `SwimHealthy(inc)` recovers a
    /// member that departs without an order back to MEMBER ONLY when `inc` STRICTLY exceeds the
    /// incarnation high-water mark — the node refuted a suspicion, i.e. fresh evidence of life.
    /// Mirrors [`#rejoinIfNewer`]'s fencing.
    ///
    /// #2936: a refutation proves the node is alive, not that it can write to the quorum. While the member itself
    /// reports quorum loss ([`MembershipContext#reportsQuorumLoss`]) the newer incarnation is recorded but the member
    /// stays DEPARTING; the report's clearing arrives with a further incarnation bump and recovers it here, or the
    /// DEPARTING timeout terminalizes it first and the same bump reopens it through [`#rejoinIfNewer`].
    /// #3119: the hold applies only while this observer itself holds quorum ([`MembershipContext#quorumLossHoldsOut`]).
    private static void recoverFromDepartingIfNewer(MembershipContext ctx,
                                                    long incarnation,
                                                    TransitionRequest<MembershipState, MembershipEvent> tx) {
        if (incarnation <= ctx.lastSeenIncarnation()) {
            tx.ignore();
        } else if (ctx.quorumLossHoldsOut()) {
            tx.handle(() -> ctx.observeIncarnation(incarnation));
        } else {
            ctx.observeIncarnation(incarnation);
            tx.transitionTo(ctx.memberState());
        }
    }

    /// Rejoin fencing in DEAD: a `SwimHealthy(inc)` reopens the identity only when `inc` exceeds the
    /// incarnation this identity died at; otherwise the gossip is stale and is ignored. The end of an acknowledged drain
    /// ([`Dead#drained`]) is not reopened (#4648).
    ///
    /// #2936: while the member itself reports quorum loss ([`MembershipContext#reportsQuorumLoss`]) a newer
    /// incarnation does not reopen it either; the report's clearing arrives with a further incarnation bump, which
    /// still exceeds the terminal incarnation and reopens it then.
    /// #3119: the hold applies only while this observer itself holds quorum ([`MembershipContext#quorumLossHoldsOut`]).
    private static void rejoinIfNewer(MembershipContext ctx,
                                      Dead current,
                                      long incarnation,
                                      TransitionRequest<MembershipState, MembershipEvent> tx) {
        if (current.drained() || incarnation <= current.terminalIncarnation() || ctx.quorumLossHoldsOut()) {
            tx.ignore();
        } else {
            tx.transitionTo(ctx.observedRejoin(incarnation));
        }
    }
}
