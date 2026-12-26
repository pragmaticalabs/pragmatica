// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.fsm;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Contract;
import org.pragmatica.statemachine.Fsm;


/// Shared per-member context for the membership FSM ([`MembershipState`]). Mirrors the
/// `LeaderElectionContext` idiom: one instance per FSM, holds the `Fsm` reference (bound at
/// construction via the constructor-driven initial-state factory), the tracked member's `NodeId`,
/// the per-FSM data-free state singletons (OBSERVED / MEMBER / SUSPECT / DEPARTING), and the SWIM
/// incarnation high-water mark used to stamp [`MembershipState.Dead#terminalIncarnation`].
///
/// State identity is by reference (CAS). Data-free states are singletons so a flap that re-enters
/// MEMBER/SUSPECT resolves to the same object. [`MembershipState.Dead`] is data-carrying (it holds
/// the terminal incarnation) and is therefore constructed fresh on every entry via [`#dead`]; a
/// rejoin produces a fresh OBSERVED instance via [`#observedRejoin`].
///
/// Thread safety: both evidence high-water marks use `AtomicLong`. State singletons are `final`.
public final class MembershipContext {
    private final Fsm<MembershipState, MembershipEvent> fsm;
    private final NodeId member;
    // Per-FSM data-free state singletons — CAS comparisons against them are reference-stable.
    private final MembershipState.Observed observed;
    private final MembershipState.Member memberState;
    private final MembershipState.Suspect suspect;
    private final MembershipState.Departing departing;
    private final MembershipState.Departing orderedDeparting;
    private final MembershipState.Departing acknowledgedDeparting;
    /// Highest SWIM incarnation observed for this identity. Stamped onto [`MembershipState.Dead`] on
    /// entry, so the terminal DEAD edge records the last incarnation the cluster ever attributed to
    /// this identity — even when the DEAD-triggering event (`Stopped`, `JoinGraceExpiredNeverHealthy`,
    /// drain) carries no incarnation of its own.
    private final AtomicLong lastSeenIncarnation = new AtomicLong(0);
    /// The highest incarnation learned from a sign of life during an ordered, unacknowledged departure (#4648). It is not in the
    /// mark yet: if the departure ends in DEAD, the process may never have got the order, and this incarnation has to be able to
    /// reopen the record. The way back to MEMBER and the acknowledgement both move it into the mark ([`#adoptHeldIncarnation`]).
    private final AtomicLong heldIncarnation = new AtomicLong(0);
    /// The per-process random boot token this identity's process evidence carries; `0` until first
    /// sight. Governor reports and direct worker admission share this domain, never the SWIM mark.
    /// Compared by EQUALITY only (owner ruling, session 28): a different token for a known identity is
    /// a new process, and a dead identity never returns — recovery is a fresh NodeId.
    private final AtomicLong bootToken = new AtomicLong(0);
    /// #2936: the member's own live report that it cannot write to the quorum.
    private final BooleanSupplier quorumLossReported;
    /// #3119: the OBSERVER's own report that it cannot write to the quorum (this node's detector, not the member's).
    private final BooleanSupplier observerQuorumLost;

    MembershipContext(Fsm<MembershipState, MembershipEvent> fsm,
                      NodeId member,
                      BooleanSupplier quorumLossReported,
                      BooleanSupplier observerQuorumLost) {
        this.fsm = fsm;
        this.member = member;
        this.quorumLossReported = quorumLossReported;
        this.observerQuorumLost = observerQuorumLost;
        this.observed = new MembershipState.Observed(this);
        this.memberState = new MembershipState.Member(this);
        this.suspect = new MembershipState.Suspect(this);
        this.departing = new MembershipState.Departing(this, MembershipState.Departure.UNORDERED);
        this.orderedDeparting = new MembershipState.Departing(this, MembershipState.Departure.ORDERED);
        this.acknowledgedDeparting = new MembershipState.Departing(this, MembershipState.Departure.ACKNOWLEDGED);
    }

    public Fsm<MembershipState, MembershipEvent> fsm() {
        return fsm;
    }

    public NodeId member() {
        return member;
    }

    /// Whether the member currently reports it cannot write to the quorum (#2936); read at transition time.
    public boolean reportsQuorumLoss() {
        return quorumLossReported.getAsBoolean();
    }

    /// Whether the member's quorum-loss report holds it out of re-admission (#2936), read at transition time: only
    /// while the observer itself holds quorum (#3119). A quorumless observer cannot exclude a quorumless member: when a
    /// partition leaves every node without quorum, each node's report clears only after it re-admits its peers, so
    /// holding them out on the report is a circular wait and the cluster never re-forms quorum.
    public boolean quorumLossHoldsOut() {
        return reportsQuorumLoss() && !observerQuorumLost.getAsBoolean();
    }

    /// Record a SWIM incarnation, advancing the high-water mark monotonically. Stale (lower)
    /// incarnations never lower the mark.
    @Contract
    public void observeIncarnation(long incarnation) {
        lastSeenIncarnation.accumulateAndGet(incarnation, Math::max);
    }

    public long lastSeenIncarnation() {
        return lastSeenIncarnation.get();
    }

    /// Keep a newer incarnation out of the mark for now; see [`#heldIncarnation`].
    @Contract
    public void holdIncarnation(long incarnation) {
        heldIncarnation.accumulateAndGet(incarnation, Math::max);
    }

    /// Move the held incarnation into the mark. One held in an earlier departure is never above the mark, so nothing is reset.
    @Contract
    public void adoptHeldIncarnation() {
        observeIncarnation(heldIncarnation.get());
    }

    /// Whether the member was seen alive, at an incarnation above the mark, since its departure was ordered.
    public boolean aliveSinceOrder() {
        return heldIncarnation.get() > lastSeenIncarnation.get();
    }

    /// Accept process evidence carrying `token` when it is the first token seen for this identity
    /// (recording it) or equals the recorded one. A different token is a different process.
    public boolean acceptBootToken(long token) {
        return bootToken.compareAndSet(0, token) || bootToken.get() == token;
    }

    public long bootToken() {
        return bootToken.get();
    }

    // --- Per-FSM state instances ---
    public MembershipState.Observed observed() {
        return observed;
    }

    /// Fresh OBSERVED instance for a rejoin: resets the incarnation high-water mark to the rejoining
    /// incarnation so a subsequent DEAD edge stamps the new tenure correctly. Returns the shared
    /// OBSERVED singleton (data-free) after re-seeding the mark.
    public MembershipState.Observed observedRejoin(long incarnation) {
        lastSeenIncarnation.set(incarnation);

        return observed;
    }

    public MembershipState.Member memberState() {
        return memberState;
    }

    public MembershipState.Suspect suspect() {
        return suspect;
    }

    /// DEPARTING from silence or a graceful leave.
    public MembershipState.Departing departing() {
        return departing;
    }

    /// DEPARTING because a drain was ordered, which the member has not acknowledged.
    public MembershipState.Departing orderedDeparting() {
        return orderedDeparting;
    }

    /// DEPARTING because a drain was ordered, and the member acknowledged it.
    public MembershipState.Departing acknowledgedDeparting() {
        return acknowledgedDeparting;
    }

    /// Fresh DEAD instance per entry, stamped with the SWIM incarnation high-water mark. A newer incarnation reopens it.
    public MembershipState.Dead dead() {
        return new MembershipState.Dead(this, lastSeenIncarnation.get(), false);
    }

    /// Fresh DEAD instance for the end of an acknowledged drain, which no incarnation reopens (#4648).
    public MembershipState.Dead drainedDead() {
        return new MembershipState.Dead(this, lastSeenIncarnation.get(), true);
    }
}
