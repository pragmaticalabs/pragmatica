// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.fsm;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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
import org.pragmatica.aether.deployment.membership.MembershipConfig;
import org.pragmatica.aether.deployment.membership.ntt.DrainProcedure;
import org.pragmatica.aether.slice.generation.HealthHint;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.statemachine.Fsm;
import org.pragmatica.statemachine.FsmObserver;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// Per-member membership FSM manager (membership v2, **Phase 2 LIVE** — the authoritative
/// membership-death decision-maker). It is no longer a passive shadow: it drives one
/// [`MembershipState`] FSM per [`NodeId`] from tapped SWIM / transport / liveness edges. Wave 7
/// (cluster-topology-overhaul spec): the FSM is the SOLE membership authority — the legacy
/// FSM→`PresenceSampler` eviction call is GONE (the sampler is a pure debounce sensor that only
/// feeds `Up/DownHysteresisMet` edges INTO this FSM; nothing flows back out). Wave 4: the FSM
/// emits a typed [`MembershipDeltaEdge`] on its own counted-set lifecycle
/// edges (first OBSERVED→MEMBER promotion = JOINED; fresh edge into DEAD of a previously-JOINED
/// member = REMOVED), consumed by the pure [`MembershipDeltaProjector`] projection — the sole
/// emitter of `MembershipDecision`. The `ClusterEventAggregator` `NODE_FAILED` / `NODE_LEFT`
/// events derive from that decision stream; this FSM's death edge is a pure notification whose
/// only fan-out is the [`#onConfirmedDeparture`] listener.
///
/// **Always-on per-node, consensus-independent, SWIM/liveness-driven.** The FSM is armed from
/// construction on EVERY node (not only the leader): each node drives its OWN per-member FSMs from its
/// tapped SWIM gossip + composite liveness, independent of consensus health — so a dead member is
/// removed even when the death decision must not
/// wait on a consensus round, and even on a follower. Only scaling (`LeaderReconciler`) stays
/// leader-gated; membership tracking and eviction are unconditional.
///
/// **Promotion is edge-driven (up-hysteresis = `UP_HYSTERESIS` = 1).** A member is promoted
/// OBSERVED→MEMBER on the FIRST `onSwimHealthy` observation. This consumes SWIM *edges* — SWIM emits
/// `HealthyObserved` exactly once, on the transition into ALIVE, not as a periodic sample — so a
/// single HealthyObserved IS the promotion signal: it means the node is healthy now. presence sampler's 2-sample
/// consecutive hysteresis ([`PresenceSampler#K_UP_DEFAULT`]) models periodic samples and does
/// NOT apply to an edge consumer; a 2-sample requirement here would never be met because the edge
/// never fires twice. The healthy streak is still tracked (any doubt event resets it) but the
/// promotion threshold is 1. On reaching the threshold the manager dispatches [`UpHysteresisMet`] to
/// the member's FSM (OBSERVED→MEMBER).
///
/// **One-time seed at boot.** Although the always-on FSM has its SWIM observation taps attached at
/// construction (before SWIM begins emitting), [`#seed`] is kept as a belt-and-suspenders boot
/// bootstrap from the initially-known members (e.g. the configured topology member set): each untracked
/// or still-OBSERVED id is promoted straight to MEMBER. It NEVER touches an id already in
/// MEMBER/SUSPECT/DEPARTING/DEAD — death stays the manager's own SWIM/liveness decision and is never
/// resurrected from the seed snapshot. After the seed, members promote independently via their first
/// `HealthyObserved` edge.
///
/// **Eviction co-confirmation gate (`swimFaulty ∧ livenessGone`).** A member is driven
/// Suspect→Departing→Dead only when BOTH planes confirm death: SWIM has declared it FAULTY
/// (`swimFaultySeen`) AND it is liveness-confirmed-gone (`livenessGoneSeen`). A single plane (bare
/// SWIM-FAULTY, bare liveness-gone) moves the member to SUSPECT (which STILL counts toward effective —
/// the churn cure) but never to DEAD. When the gate is satisfied the manager dispatches
/// [`DownHysteresisMet`] then [`Stopped`] (Suspect→Departing→Dead). A graceful `onSwimDeparted` and an
/// `onJoinGraceExpired` reach DEAD directly without the co-confirmation gate.
///
/// **DEAD edge fan-out.** Entry into DEAD is detected CENTRALLY in [`MemberTracking#dispatch`]:
/// after every dispatch it compares the FSM's pre/post state and, on a fresh edge INTO `Dead` (was
/// not Dead before, is Dead after), invokes the manager's death hook. This covers ALL DEAD
/// paths uniformly (co-confirmed death, graceful departure, join-grace expiry, DEPARTING timeout)
/// without scattering the call across the ingress methods. The hook is idempotent — the fresh-edge
/// guard fires once per death. Wave 7: the legacy `presenceSampler.evict` side effect is REMOVED;
/// the hook now only notifies the [`#onConfirmedDeparture`] listener.
///
/// **DEAD retention + rejoin.** DEAD FSM entries are KEPT in the map (never removed on death) so a
/// higher-incarnation [`SwimHealthy`] re-arms the same identity (DEAD→OBSERVED, fenced by the
/// incarnation high-water mark in [`MembershipContext`]); a stale (same-or-lower) incarnation leaves
/// it DEAD.
///
/// **Concurrency.** Ingress may be called from the SWIM / transport / liveness tap threads. The FSM
/// map is concurrent; per-member bookkeeping ([`MemberTracking`]) is mutated only under the per-member
/// monitor so the streak / co-confirmation flags stay internally consistent.
public final class MembershipFsm {
    private static final Logger log = LoggerFactory.getLogger(MembershipFsm.class);

    /// Process evidence (governor report / worker admission) refused because it came from a
    /// different process (boot token) or reached a DEAD/DEPARTING identity. Read by tests/diagnostics.
    private final AtomicLong refusedProcessEvidence = new AtomicLong();

    /// FSM kind tag — groups all per-member FSMs under one name for observer dashboards.
    private static final String FSM_KIND = "membership";
    /// #3028 S3: how often a rejoin refused for quorum loss is re-offered to a DEAD member [guess: 2 s, a few SWIM periods].
    private static final TimeSpan REJOIN_REOFFER = TimeSpan.timeSpan(2).seconds();
    /// Up-hysteresis promotion threshold for this **edge-driven** manager (= 1). SWIM emits
    /// `HealthyObserved` once, on the edge into ALIVE — not as a periodic sample — so the first
    /// observation is the promotion signal. presence sampler's 2-sample
    /// [`PresenceSampler#K_UP_DEFAULT`] models periodic sampling and does NOT apply here: a
    /// 2-sample requirement would never be met because the edge never fires twice for the same
    /// transition.
    public static final int UP_HYSTERESIS = 1;
    /// M4 not-yet-wired sentinel (cluster-topology-overhaul Wave 9 item 5). The CDM
    /// `coreCountedMembers` supplier returns THIS identity-distinguished set during the boot
    /// window between CDM construction and `MembershipFsm` wiring (the holder is null). It is
    /// distinct (by reference identity) from a genuinely-empty core set, so a stale-entry
    /// cleanup that runs in that window can no-op instead of mass-classifying every
    /// KV-known member as departed (the M4 mass-cleanup hazard). Consumers test it with
    /// `set == MembershipFsm.MEMBERSHIP_NOT_WIRED` (reference identity), never `isEmpty()`.
    public static final Set<NodeId> MEMBERSHIP_NOT_WIRED = Collections.unmodifiableSet(new HashSet<>());
    /// Default terminal-eviction backstop window (#131 Model C) for the legacy factory overloads that
    /// predate the configured value: the membership-config `splitTimeout` (default 15s) — the SAME
    /// value the minority's quorum-loss self-drain uses, kept as a single source of truth. AetherNode
    /// wires the live `MembershipConfig.splitTimeout()` through the dedicated overload.
    private static final TimeSpan DEFAULT_EVICTION_BACKSTOP = MembershipConfig.membershipConfig().splitTimeout();
    /// Default DEPARTING timeout window (H2, cluster-topology-overhaul Wave 7): a member that
    /// entered DEPARTING (drain / down-hysteresis / graceful-leave intent) and then went SILENT
    /// still terminalizes to DEAD after this window. Sourced from
    /// `MembershipConfig.splitTimeout` (default 15s) — THE membership departure-debounce constant
    /// (the same one presence sampler derives its down-hysteresis from), deliberately reused
    /// instead of introducing a new knob: "silent in DEPARTING for as long as a sustained absence
    /// needs to be confirmed" is the same epistemic budget. AetherNode wires the live configured
    /// value through the dedicated overload.
    private static final TimeSpan DEFAULT_DEPARTURE_TIMEOUT = MembershipConfig.membershipConfig().splitTimeout();
    /// Default drain grace: how long a node that received the DRAIN may still answer and push before its grace deadline
    /// halts it ([`DrainProcedure#DEFAULT_DRAIN_TIMEOUT`], the grace every node drains with). An acknowledged drain is
    /// not expired before it has passed, see [`#drainGrace`].
    private static final TimeSpan DEFAULT_DRAIN_GRACE = DrainProcedure.DEFAULT_DRAIN_TIMEOUT;
    /// The least [`#drainWindow`] of a node in production, however short its split timeout is: the drain grace of 30 s and 15 s for the command to
    /// reach the node and for its halt. The queue of drains and the deletion of a drained machine both wait [`#drainWindow`], so neither has a
    /// bound of its own. [taste, marked: the 15 s are the default split timeout, not measured]
    public static final TimeSpan MIN_DRAIN_WINDOW = TimeSpan.timeSpan(45).seconds();
    /// Default join-grace window (M10, cluster-topology-overhaul Wave 7): a tracked member that
    /// NEVER reaches MEMBER within this window of its first observation is reaped OBSERVED→DEAD
    /// via [`JoinGraceExpiredNeverHealthy`] (never silently counted, never a permanent ghost in
    /// `broadcastEligibleMembers`). Sourced from `MembershipConfig.splitTimeout` (default 15s) —
    /// the single membership timing constant, comfortably above SWIM's own ~12s join grace so
    /// SWIM gets first say. Boot-seeded configured members are promoted to MEMBER immediately
    /// (the seed), so the reaper only ever fires for a discovered joiner that never went healthy.
    private static final TimeSpan DEFAULT_JOIN_GRACE = MembershipConfig.membershipConfig().splitTimeout();

    private final FsmObserver<MembershipState, MembershipEvent> observer;
    private final Map<NodeId, MemberTracking> members = new ConcurrentHashMap<>();
    /// Dispatches in flight per node (#3858 round 2): counted by [`MemberTracking#dispatch`] from before it changes the state until
    /// every staged hook has run, so a node's DEAD edge is in flight exactly while its count is positive, even after a scope change
    /// removed its tracking from [`#members`].
    private final Map<NodeId, Integer> activeDispatches = new ConcurrentHashMap<>();
    /// Raised by [`#close`]; read by [`#retireIfClosed`] so a tracking created after the close is retired at birth.
    private volatile boolean closed = false;
    private final Object scopeGuard = new Object();
    private volatile Predicate<NodeId> trackingEligibility = _ -> true;
    private volatile Predicate<NodeId> joinGraceReapEligibility = _ -> true;
    /// Wall-clock source (ms) used to stamp every fresh SUSPECT-inducing doubt and to age the
    /// quiesce SUSPECTED health-hint out after [`#suspectHintTtlMs`]. Injectable so tests can drive a
    /// controllable clock; production defaults to `System::currentTimeMillis`.
    private final LongSupplier wallClockMs;
    /// TTL (ms) after which a stale one-shot SWIM-suspect decays OUT of the quiesce health-hint
    /// (#68 — restores the parity the FSM migration dropped vs the legacy
    /// [`org.pragmatica.aether.deployment.generation.SwimHintsRegistry#currentTtlFiltered`]). The
    /// member STAYS in FSM SUSPECT and in [`#countedMembers`] — only the quiesce HINT decays.
    /// `Long.MAX_VALUE` (the default-factory value) means NEVER decay, byte-identical to the
    /// pre-#68 behaviour; AetherNode wires the real auto-heal SWIM-hints TTL.
    private final long suspectHintTtlMs;

    /// Confirmed-departure listener invoked ONCE per fresh edge into DEAD — at the central
    /// chokepoint ([`MemberTracking#dispatch`]), for ALL DEAD
    /// paths (co-confirmed death, graceful departure, join-grace expiry, DEPARTING timeout). Default no-op
    /// (production-inert): AetherNode wires it to the transport executor's `departurePermanent` so the
    /// dead peer's QUIC link is dropped promptly on the death edge instead of waiting ~14s for SWIM to
    /// time the link out, and chains its heal/quorum nudge (Wave 7 — the prompt nudge the deleted
    /// sampler eviction used to provide). Reset to the no-op by passing `null` to [`#onConfirmedDeparture`].
    private volatile Consumer<NodeId> onConfirmedDeparture = ignored -> {};

    /// Join-grace-reap actuation listener invoked ONCE per the SPECIFIC never-healthy join-grace
    /// reap edge — a tracked joiner driven OBSERVED→DEAD by [`JoinGraceExpiredNeverHealthy`] because
    /// it booted but never reached SWIM-healthy within the M10 join-grace window (see
    /// [`#joinGrace`]). Fired from the central death-edge chokepoint ([`MemberTracking#enteredDead`])
    /// but ONLY for this edge — NOT for the other DEAD paths (graceful `SwimDeparted`, co-confirmed
    /// `swimFaulty ∧ livenessGone` eviction, DEPARTING timeout), whose containers are already gone or
    /// handled elsewhere. By the state table `JoinGraceExpiredNeverHealthy` reaches DEAD only from
    /// OBSERVED (every other state ignores it), so this edge is uniquely the never-healthy reap.
    ///
    /// Default no-op (production-inert): AetherNode wires it to a LEADER-GATED
    /// `ClusterTopologyManager.drainNode(nodeId, DrainReason.JOIN_GRACE_REAP)` (routed through the
    /// `LeaderReconciler`) so the leader terminates the reaped joiner's still-running container/JVM
    /// via the existing `drainNode` grace-terminate backstop — closing the leak where a never-healthy
    /// CTM replacement is removed from MEMBERSHIP but its process runs on forever as a non-member
    /// zombie (paid cloud orphan / Docker count drift). ADDITIVE to [`#onConfirmedDeparture`], which
    /// still fires for ALL DEAD paths. Reset to the no-op by passing `null` to [`#onJoinGraceReap`].
    private volatile Consumer<NodeId> onJoinGraceReap = ignored -> {};

    /// Never-joined-death listener (#588) invoked ONCE per fresh edge into DEAD for a member that
    /// NEVER reached MEMBER — exactly the complement of the REMOVED delta edge, which `everJoined`
    /// confines to members that did. The cluster-status rosters do NOT wait for promotion: a peer
    /// enters `TopologyObserver.nodeStatesById` on the SWIM `JoinAnnounced`/`MemberDiscovered` →
    /// `addNode` edge and `ClusterSyncCollector.remoteMetrics` on the first ping or pong carrying
    /// it, both of which precede it. A member reaped OBSERVED→DEAD (join-grace expiry, or any other
    /// pre-promotion death) therefore left a row in both that no edge could remove — the #588 ghost
    /// by a path the REMOVED arm structurally cannot reach. Role-blind, because those rosters are.
    /// Default no-op (production-inert): AetherNode wires it to the same two prunes the REMOVED arm
    /// drives. Reset to the no-op by passing `null` to [`#onNeverJoinedDeath`].
    private volatile Consumer<NodeId> onNeverJoinedDeath = ignored -> {};

    /// Reachable-death listener (#1835) invoked ONCE per fresh edge into DEAD for a member whose
    /// [`MemberTracking#everReachable`] latch was set AT THAT EDGE — this node's FSM saw reachability
    /// evidence (QUIC handshake, SWIM ALIVE, governor / worker-admission health) before the death. SWIM ALIVE
    /// includes gossip-relayed ALIVE (`SwimProtocol.notifyAlive` / `applyNewAliveMember`), so the evidence is
    /// not necessarily first-hand. This is the only identity-established subject a "failed" verdict is
    /// about, so it is the edge the user-facing NODE_FAILED event and CRITICAL alert ride.
    /// ADDITIVE to [`#onConfirmedDeparture`], which still fires for every DEAD path.
    /// The latch is read inside the per-member monitor at the edge
    /// and carried into the emission, so a later retirement of the tracking cannot change the verdict.
    /// Default no-op. Reset to the no-op by passing `null` to [`#onReachableDeath`].
    private volatile Consumer<NodeId> onReachableDeath = ignored -> {};

    /// Never-reachable-death listener (#1835): the complement of [`#onReachableDeath`] — a fresh edge into
    /// DEAD for a member this node's FSM NEVER observed reachable. A configured core promoted by [`#seed`]
    /// that was never reached (slow JVM boot, phantom seed) dies here, and "failed" would be a verdict about
    /// a subject whose identity was never established. Exactly one of the two listeners fires per DEAD edge.
    /// Default no-op. Reset to the no-op by passing `null` to [`#onNeverReachableDeath`].
    private volatile Consumer<NodeId> onNeverReachableDeath = ignored -> {};

    /// Departing-edge listener (seed-500 part 2) invoked ONCE per fresh edge INTO `Departing` —
    /// at the SAME central dispatch chokepoint ([`MemberTracking#dispatch`]) that arms the H2
    /// DEPARTING timeout — for the THREE deliberate-departure ingresses that reach DEPARTING:
    /// `DrainRequested` (the leader-coordinated scale-down drain command), graceful `SwimDeparted`,
    /// and `DownHysteresisMet` (sustained-absence crossing out of SUSPECT). NONE of these is a
    /// transient flap: the transport doubt edges (`PeerDisconnected` / `LivenessGone` /
    /// `SwimSuspect` / `SwimFaulty`) only ever reach SUSPECT in the [`MembershipState`] table —
    /// they never transition INTO `Departing` — so wiring a side effect here can NEVER fire per
    /// QUIC flap (the landmine that reverted commit `d3e54717e` re-introduced on `PeerDisconnected`).
    ///
    /// The listener receives the event that caused the edge, because the causes differ in what the member still does. A drained
    /// member (`DrainRequested`) keeps answering until it halts, and only the leader sees that edge; a member that left
    /// (`SwimDeparted`) or stayed absent (`DownHysteresisMet`) answers no more.
    ///
    /// Default no-op (production-inert): AetherNode wires it to the DHT topology listener. A drain is only recorded there
    /// (`DHTTopologyListener.onNodeDraining`): the ring keeps the member until its DEAD edge
    /// (`MembershipDecision.NodeRemoved`), so the leader and every other node compute the same replica set while it drains.
    /// The other two causes prune the ring at this edge (`DHTTopologyListener.onNodeDeparting`), idempotently with the later
    /// DEAD-edge prune. Reset to the no-op by passing `null` to [`#onEnteredDeparting`].
    private volatile BiConsumer<NodeId, MembershipEvent> onEnteredDeparting = (_, _) -> {};

    /// Departing-RECOVERY listener (seed-500 part 2, symmetry fix) invoked ONCE per fresh
    /// DEPARTING→MEMBER recovery transition — at the SAME central dispatch chokepoint
    /// ([`MemberTracking#dispatch`]). Two edges take a member out of DEPARTING back to MEMBER: a
    /// `SwimHealthy` at a STRICTLY-NEWER incarnation when the departure was not ordered
    /// (`recoverFromDepartingIfNewer` in [`MembershipState`]), and the withdrawal of an unacknowledged drain. Because
    /// such a member was already JOINED (`everJoined` stays true across MEMBER→DEPARTING, cleared
    /// only on the DEAD edge), the Wave-4 JOINED `MembershipDeltaEdge` is suppressed on this
    /// recovery — so NO `MembershipDecision.NodeJoined` is emitted and the normal
    /// `DHTTopologyListener.onNodeJoined` ring RE-ADD never runs. Left unhandled, a member pruned
    /// from the ring by [`#onEnteredDeparting`] that then recovers stays MISSING from the ring →
    /// under-replication. This listener restores symmetry: AetherNode wires it to the DHT topology
    /// listener's ring RE-ADD (`DHTTopologyListener.onNodeRecovered`), mirroring the prune. That re-add restores
    /// only a node the listener pruned (#3415); a member that reaches MEMBER for the FIRST time through this
    /// recovery (drained while OBSERVED) was never JOINED, so this dispatch emits its JOINED edge and the join adds it.
    ///
    /// Scoped to the recovery edge ONLY (NOT every MEMBER entry): a normal OBSERVED→MEMBER join and
    /// a SUSPECT→MEMBER flap-recovery were never pruned, and the former already rides the
    /// JOINED→`NodeJoined`→`onNodeJoined` ring add. Idempotent with that path (`ConsistentHashRing.addNode`
    /// no-ops a node already in the ring), so it is harmless if a `NodeJoined` also fires. Reset to
    /// the no-op by passing `null` to [`#onDepartingRecovery`].
    private volatile Consumer<NodeId> onDepartingRecovery = ignored -> {};

    /// Reachability-evidence listener (#1853): invoked once per member, on the edge where its
    /// [`MemberTracking#everReachable`] latch flips false → true. That latch is an input of
    /// [`#strictCoreObservedMemberCount`] — the quorum-loss numerator — yet it flips on `PeerConnected` /
    /// `SwimHealthy` events that need not change the member's state, so no transition record names it. Without
    /// this edge a consumer re-evaluating the numerator on transitions alone could miss the one input change that
    /// makes a forming cluster quorate. Runs after the per-member monitor is released, exactly like
    /// [`#onTransition`] (#929), so it may read the member map. Reset to the no-op by passing `null` to
    /// [`#onReachabilityLatched`].
    private volatile Consumer<NodeId> onReachabilityLatched = ignored -> {};

    /// Wave-1 transition journal feed (cluster-topology-overhaul spec, Enrichment A): invoked
    /// with one [MembershipTransitionRecord] per ACTUAL per-member state change (dispatches that
    /// leave the state unchanged emit nothing), from the SAME central chokepoint
    /// ([`MemberTracking#dispatch`]) that detects the DEAD edge. Diagnostic-only — the default
    /// no-op keeps journaling opt-in at wiring time and emission has no control-flow effect.
    /// Reset to the no-op by passing `null` to [#onTransition].
    private volatile Consumer<MembershipTransitionRecord> onTransition = ignored -> {};

    /// Wave-4 membership-delta listener (cluster-topology-overhaul spec): invoked with one
    /// [`MembershipDeltaEdge`] per counted-set lifecycle edge — JOINED on the member's FIRST
    /// entry into MEMBER, REMOVED on a fresh edge into DEAD of a previously-JOINED member —
    /// from the SAME central chokepoint ([`MemberTracking#dispatch`]) as the journal feed and
    /// the confirmed-departure hook. Fired under the per-member monitor with a cheap payload;
    /// implementations must be cheap and non-blocking (the production
    /// [`MembershipDeltaProjector`] enqueues and returns). Default no-op; reset to the no-op
    /// by passing `null` to [#onMembershipDelta]. Per spec §3.1 (hard constraint) this edge is
    /// fully decoupled from `TopologyObserver.evaluateQuorumState` — nothing on it may route
    /// into the quorum evaluator.
    private volatile Consumer<MembershipDeltaEdge> onMembershipDelta = ignored -> {};

    /// Terminal-eviction backstop window (#131 Model C). When BOTH death planes confirm
    /// (`swimFaulty ∧ livenessGone`) the member is NO LONGER marched straight to DEAD; instead a
    /// per-member backstop timer is armed for this window and the member stays SUSPECT (counted,
    /// recoverable). Terminal DEAD is reached only when this backstop fires OR via the existing
    /// confirmed-departure paths (graceful `SwimDeparted`, join-grace expiry). A network partition
    /// shorter than this window heals while the node is SUSPECT (a `SwimHealthy` recovery edge cancels
    /// the backstop via `clearConfirmedDeath`), so the node rejoins via SUSPECT→MEMBER and is never
    /// fenced. Sourced from `MembershipConfig.splitTimeout` — the SAME value the minority's
    /// quorum-loss self-drain uses (single source of truth); defaults to 15s for the legacy factories.
    private final TimeSpan evictionBackstop;
    /// DEPARTING timeout window (H2, Wave 7) — see [`#DEFAULT_DEPARTURE_TIMEOUT`]. Armed centrally
    /// on every fresh edge INTO `Departing`, cancelled on every edge OUT of it; a firing timer
    /// re-checks the state under the per-member monitor before terminalizing (the
    /// `cancel(false)`-cannot-stop-a-running-task race, same discipline as the eviction backstop).
    private final TimeSpan departureTimeout;
    /// The drain grace of the draining node (#4457). From the first acknowledgement of a drain its DEPARTING timeout lasts
    /// this grace plus [`#departureTimeout`]: until the grace has passed the node may still answer and push, so the
    /// timer must not declare it dead, which would also let the leader command the next queued drain.
    private final TimeSpan drainGrace;
    /// Join-grace window (M10, Wave 7) — see [`#DEFAULT_JOIN_GRACE`]. Armed on tracking creation
    /// and re-armed on a fenced rejoin (DEAD→OBSERVED); cancelled on promotion to MEMBER and on
    /// death. A firing timer dispatches [`JoinGraceExpiredNeverHealthy`], which the state table
    /// makes a no-op in every state but OBSERVED — the reaper can never kill a promoted member.
    /// Gate RCA fix (2026-06-11): the reap is additionally TRANSPORT-VETOED — a never-healthy
    /// member whose transport connection is live is deferred (timer re-armed for the same
    /// window), never reaped on FSM state alone. See [`MemberTracking#expireJoinGrace`].
    private final TimeSpan joinGrace;

    private MembershipFsm(FsmObserver<MembershipState, MembershipEvent> observer,
                          LongSupplier wallClockMs,
                          long suspectHintTtlMs,
                          TimeSpan evictionBackstop,
                          TimeSpan departureTimeout,
                          TimeSpan drainGrace,
                          TimeSpan joinGrace) {
        this.observer = observer;
        this.wallClockMs = wallClockMs;
        this.suspectHintTtlMs = suspectHintTtlMs;
        this.evictionBackstop = evictionBackstop;
        this.departureTimeout = departureTimeout;
        this.drainGrace = drainGrace;
        this.joinGrace = joinGrace;
    }

    /// The time a commanded node may still be draining (#4457): its drain grace plus [`#departureTimeout`], the margin in which the command
    /// reaches the node (a drain the node has not acknowledged within it is withdrawn). The DEPARTING timeout of an acknowledged drain lasts this long,
    /// and the machine of a commanded node is not deleted before it has passed. In production never less than [`#MIN_DRAIN_WINDOW`].
    public TimeSpan drainWindow() {
        return drainGrace.plus(departureTimeout);
    }

    /// The default drain grace, or more where `departureTimeout` is so short that the window would fall below [`#MIN_DRAIN_WINDOW`].
    private static TimeSpan drainGraceBeside(TimeSpan departureTimeout) {
        var least = MIN_DRAIN_WINDOW.nanos() - departureTimeout.nanos();

        return least > DEFAULT_DRAIN_GRACE.nanos()
               ? TimeSpan.timeSpan(least).nanos()
               : DEFAULT_DRAIN_GRACE;
    }

    /// Factory with the default no-op transition observer, the system wall clock, and NO hint decay
    /// (TTL = `Long.MAX_VALUE`) — byte-identical to the pre-#68 behaviour for every existing
    /// caller/fixture.
    public static MembershipFsm membershipFsm() {
        return membershipFsm(FsmObserver.noop());
    }

    /// Factory with an explicit transition observer (transition logging / metrics), the system wall
    /// clock, and NO hint decay (TTL = `Long.MAX_VALUE`).
    public static MembershipFsm membershipFsm(FsmObserver<MembershipState, MembershipEvent> observer) {
        return new MembershipFsm(observer,
                                 System::currentTimeMillis,
                                 Long.MAX_VALUE,
                                 DEFAULT_EVICTION_BACKSTOP,
                                 DEFAULT_DEPARTURE_TIMEOUT,
                                 DEFAULT_DRAIN_GRACE,
                                 DEFAULT_JOIN_GRACE);
    }

    /// Factory with an explicit SUSPECTED-hint decay TTL (ms) on the system wall clock and the
    /// default no-op observer. Wires the auto-heal SWIM-hints TTL so
    /// a stale one-shot SWIM-suspect on a still-present node decays out of the quiesce gate (#68).
    public static MembershipFsm membershipFsm(long suspectHintTtlMs) {
        return new MembershipFsm(FsmObserver.noop(),
                                 System::currentTimeMillis,
                                 suspectHintTtlMs,
                                 DEFAULT_EVICTION_BACKSTOP,
                                 DEFAULT_DEPARTURE_TIMEOUT,
                                 DEFAULT_DRAIN_GRACE,
                                 DEFAULT_JOIN_GRACE);
    }

    /// Production factory (AetherNode): explicit SUSPECTED-hint decay TTL (ms), the terminal-eviction
    /// backstop window (#131 Model C, from `MembershipConfig.splitTimeout`), and the
    /// Wave-7 DEPARTING-timeout / join-grace windows (both from `MembershipConfig.splitTimeout`
    /// — the single membership timing constant, see [`#DEFAULT_DEPARTURE_TIMEOUT`] /
    /// [`#DEFAULT_JOIN_GRACE`]). System wall clock, no-op observer. The drain window is never less than [`#MIN_DRAIN_WINDOW`].
    public static MembershipFsm membershipFsm(long suspectHintTtlMs,
                                              TimeSpan evictionBackstop,
                                              TimeSpan departureTimeout,
                                              TimeSpan joinGrace) {
        return new MembershipFsm(FsmObserver.noop(),
                                 System::currentTimeMillis,
                                 suspectHintTtlMs,
                                 evictionBackstop,
                                 departureTimeout,
                                 drainGraceBeside(departureTimeout),
                                 joinGrace);
    }

    /// Full factory: explicit observer, injectable wall clock (ms), and SUSPECTED-hint decay TTL
    /// (ms). The clock injection lets tests advance time deterministically to exercise the #68 hint
    /// decay; a TTL of `Long.MAX_VALUE` disables decay. The terminal-eviction backstop (#131) defaults
    /// to `splitTimeout` (default 15s) — use [`#membershipFsm(FsmObserver,LongSupplier,long,TimeSpan)`]
    /// to override it.
    public static MembershipFsm membershipFsm(FsmObserver<MembershipState, MembershipEvent> observer,
                                              LongSupplier wallClockMs,
                                              long suspectHintTtlMs) {
        return new MembershipFsm(observer,
                                 wallClockMs,
                                 suspectHintTtlMs,
                                 DEFAULT_EVICTION_BACKSTOP,
                                 DEFAULT_DEPARTURE_TIMEOUT,
                                 DEFAULT_DRAIN_GRACE,
                                 DEFAULT_JOIN_GRACE);
    }

    /// Full factory with an explicit terminal-eviction backstop window (#131 Model C): explicit
    /// observer, injectable wall clock (ms), SUSPECTED-hint decay TTL (ms), and the co-confirmed-death
    /// backstop window. Lets tests drive the backstop deterministically alongside the injected clock.
    public static MembershipFsm membershipFsm(FsmObserver<MembershipState, MembershipEvent> observer,
                                              LongSupplier wallClockMs,
                                              long suspectHintTtlMs,
                                              TimeSpan evictionBackstop) {
        return new MembershipFsm(observer,
                                 wallClockMs,
                                 suspectHintTtlMs,
                                 evictionBackstop,
                                 DEFAULT_DEPARTURE_TIMEOUT,
                                 DEFAULT_DRAIN_GRACE,
                                 DEFAULT_JOIN_GRACE);
    }

    /// Factory with explicit DEPARTING-timeout and join-grace windows (Wave 7) and the default drain grace — lets the
    /// deterministic FSM-simulation tests drive the H2/M10 timers with near-zero windows.
    public static MembershipFsm membershipFsm(FsmObserver<MembershipState, MembershipEvent> observer,
                                              LongSupplier wallClockMs,
                                              long suspectHintTtlMs,
                                              TimeSpan evictionBackstop,
                                              TimeSpan departureTimeout,
                                              TimeSpan joinGrace) {
        return membershipFsm(observer,
                             wallClockMs,
                             suspectHintTtlMs,
                             evictionBackstop,
                             departureTimeout,
                             DEFAULT_DRAIN_GRACE,
                             joinGrace);
    }

    /// Deepest factory: everything explicit, including the drain grace that an acknowledged drain adds to its DEPARTING
    /// timeout (#4457).
    public static MembershipFsm membershipFsm(FsmObserver<MembershipState, MembershipEvent> observer,
                                              LongSupplier wallClockMs,
                                              long suspectHintTtlMs,
                                              TimeSpan evictionBackstop,
                                              TimeSpan departureTimeout,
                                              TimeSpan drainGrace,
                                              TimeSpan joinGrace) {
        return new MembershipFsm(observer,
                                 wallClockMs,
                                 suspectHintTtlMs,
                                 evictionBackstop,
                                 departureTimeout,
                                 drainGrace,
                                 joinGrace);
    }

    /// Register the confirmed-departure listener invoked ONCE per fresh edge into DEAD — at the
    /// central dispatch chokepoint, for ALL DEAD paths (co-confirmed
    /// death, graceful departure, join-grace expiry, DEPARTING timeout). AetherNode wires this to the transport
    /// executor's `departurePermanent` (plus the Wave-7 heal/quorum nudge) so the dead peer's QUIC link is dropped promptly on the death
    /// edge instead of waiting ~14s for SWIM to time the link out. A `null` argument resets it to the
    /// no-op.
    @Contract
    public void onConfirmedDeparture(Consumer<NodeId> listener) {
        this.onConfirmedDeparture = listener == null
                                    ? ignored -> {}
                                    : listener;
    }

    /// Register the reachable-death listener (#1835) — see [`#onReachableDeath`]. AetherNode wires this to
    /// `NodeDepartureNotifier`, the one unit that owns the NODE_FAILED event and CRITICAL alert pair.
    /// A `null` argument resets it to the no-op.
    @Contract
    public void onReachableDeath(Consumer<NodeId> listener) {
        this.onReachableDeath = listener == null
                                ? ignored -> {}
                                : listener;
    }

    /// Register the never-reachable-death listener (#1835) — see [`#onNeverReachableDeath`]. AetherNode wires
    /// this to a non-CRITICAL "never joined" operator warning. A `null` argument resets it to the no-op.
    @Contract
    public void onNeverReachableDeath(Consumer<NodeId> listener) {
        this.onNeverReachableDeath = listener == null
                                     ? ignored -> {}
                                     : listener;
    }

    /// Register the join-grace-reap actuation listener invoked ONCE per never-healthy join-grace
    /// reap edge (OBSERVED→DEAD via [`JoinGraceExpiredNeverHealthy`]) — see [`#onJoinGraceReap`].
    /// AetherNode wires this to a leader-gated `ClusterTopologyManager.drainNode(..,
    /// DrainReason.JOIN_GRACE_REAP)` (through the `LeaderReconciler`) so the reaped joiner's
    /// still-running container/JVM is terminated by the existing grace-terminate backstop. A `null`
    /// argument resets it to the no-op. Mirrors [`#onConfirmedDeparture`]'s nullable-reset semantics.
    @Contract
    public void onJoinGraceReap(Consumer<NodeId> listener) {
        this.onJoinGraceReap = listener == null
                               ? ignored -> {}
                               : listener;
    }

    /// Register the never-joined-death listener invoked ONCE per fresh DEAD edge for a member that
    /// never reached MEMBER (#588) — see [`#onNeverJoinedDeath`]. AetherNode wires this to
    /// `TopologyObserver.pruneDeparted` plus `ClusterSyncCollector.removeNode`, the same two rosters
    /// the projector's REMOVED arm prunes, because both admitted the member before promotion. A
    /// `null` argument resets it to the no-op.
    @Contract
    public void onNeverJoinedDeath(Consumer<NodeId> listener) {
        this.onNeverJoinedDeath = listener == null
                                  ? ignored -> {}
                                  : listener;
    }

    /// Register the departing-edge listener invoked ONCE per fresh edge INTO `Departing` (seed-500
    /// part 2) — at the central dispatch chokepoint, for the deliberate-departure ingresses only
    /// (`DrainRequested` / graceful `SwimDeparted` / `DownHysteresisMet`; never a transient
    /// transport-doubt flap, which only ever reaches SUSPECT). The second argument is that ingress event,
    /// the cause of the departure: AetherNode only records a drain in the DHT topology listener, and prunes the
    /// DHT ring for the other two. A `null` argument resets it to the no-op. Mirrors
    /// [`#onConfirmedDeparture`]'s nullable-reset semantics.
    @Contract
    public void onEnteredDeparting(BiConsumer<NodeId, MembershipEvent> listener) {
        this.onEnteredDeparting = listener == null
                                  ? (_, _) -> {}
                                  : listener;
    }

    /// Register the departing-RECOVERY listener invoked ONCE per fresh DEPARTING→MEMBER recovery
    /// transition (seed-500 part 2, symmetry fix) — at the central dispatch chokepoint. AetherNode
    /// wires this to `DHTTopologyListener.onNodeRecovered` so a node previously pruned from the DHT
    /// ring on its DEPARTING edge is RE-ADDED when it refutes the drain via a strictly-newer
    /// incarnation — closing the under-replication asymmetry, since this recovery emits no
    /// `NodeJoined` (the member was already JOINED). A `null` argument resets it to the no-op.
    /// Mirrors [`#onEnteredDeparting`]'s nullable-reset semantics.
    @Contract
    public void onDepartingRecovery(Consumer<NodeId> listener) {
        this.onDepartingRecovery = listener == null
                                   ? ignored -> {}
                                   : listener;
    }

    /// Register the reachability-latch listener (#1853) — see [`#onReachabilityLatched`]. A `null` argument
    /// resets it to the no-op.
    @Contract
    public void onReachabilityLatched(Consumer<NodeId> listener) {
        this.onReachabilityLatched = listener == null
                                     ? ignored -> {}
                                     : listener;
    }

    private void reachabilityLatchedEdge(NodeId id) {
        onReachabilityLatched.accept(id);
    }

    /// Register the Wave-1 transition-journal listener invoked once per ACTUAL per-member state
    /// change, at the central dispatch chokepoint. Since #929 the listener runs AFTER the
    /// per-member monitor is released (still serialised per member by
    /// [`MemberTracking#transitionGuard`], and still while that member's state is exactly what the
    /// record names) — it may therefore read the member map without deadlocking, which is what
    /// `MembershipAssembly.derivedMemberCount` does on the Member-boundary edge. Cheap and non-blocking
    /// is still the right shape: a slow listener stalls every further transition of THAT member.
    /// Diagnostic-only; a `null` argument resets it to the no-op.
    @Contract
    public void onTransition(Consumer<MembershipTransitionRecord> listener) {
        this.onTransition = listener == null
                            ? ignored -> {}
                            : listener;
    }

    /// Forwarding sink handed to each [`MemberTracking`] — reads the volatile listener at EACH
    /// invocation, so wiring installed after a member's tracking was created still observes its
    /// transitions.
    @Contract
    private void emitTransition(MembershipTransitionRecord record) {
        onTransition.accept(record);
    }

    /// Register the Wave-4 membership-delta listener invoked once per counted-set lifecycle
    /// edge (JOINED / REMOVED, see [`MembershipDeltaEdge`]) at the central dispatch chokepoint.
    /// Since #929 the listener runs AFTER the per-member monitor is released (still serialised per
    /// member by [`MemberTracking#transitionGuard`]); cheap and non-blocking remains the right
    /// shape (the production [`MembershipDeltaProjector`] enqueues into its FIFO and returns), but
    /// it is no longer load-bearing against deadlock. A `null` argument resets it to the no-op.
    @Contract
    public void onMembershipDelta(Consumer<MembershipDeltaEdge> listener) {
        this.onMembershipDelta = listener == null
                                 ? ignored -> {}
                                 : listener;
    }

    /// Forwarding sink handed to each [`MemberTracking`] — reads the volatile listener at EACH
    /// invocation, so wiring installed after a member's tracking was created still observes its
    /// delta edges (the AetherNode projector wiring is installed before the boot seed, but a
    /// tap-created tracking may predate it).
    @Contract
    private void emitMembershipDelta(MembershipDeltaEdge edge) {
        onMembershipDelta.accept(edge);
    }

    // --- Boot seed ---
    /// One-time boot bootstrap: promote each id in the initially-known member snapshot (e.g. the
    /// configured topology member set) that the always-on FSM has not yet observed healthy. For every
    /// id that is UNTRACKED or currently OBSERVED, promote it straight to MEMBER (creating its FSM if
    /// needed and dispatching [`UpHysteresisMet`]). Ids already in MEMBER/SUSPECT/DEPARTING/DEAD are left
    /// untouched — a dead/suspect node is NEVER resurrected from the seed snapshot; death stays the
    /// manager's own SWIM/liveness decision. Idempotent (re-seeding a MEMBER touches nothing). Because
    /// the SWIM observation taps are attached at construction (before SWIM emits), members also promote
    /// naturally via their first `HealthyObserved` edge — the seed is belt-and-suspenders.
    @Contract
    public void seed(Set<NodeId> initialMembers) {
        initialMembers.forEach(this::seedMember);
    }

    // --- Ingress (live taps feed these; always-on) ---
    /// Upsert the network descriptor (address + role + source) for `info.id()` from a
    /// NodeInfo-bearing SWIM observation (JoinAnnounced / MemberDiscovered). Leader-gate-free and
    /// orthogonal to the lifecycle FSM: it lazily creates the member's tracking via [`#trackingFor`]
    /// (leaving its state in OBSERVED) and overwrites only the descriptor, so the address/role/source
    /// become known the moment the first NodeInfo lands. Field-level updates are guarded against
    /// blank-downgrade ([`MemberTracking#updateDescriptor`]): an information-less observation never
    /// erases a known address / role / source, and known role/source values remain immutable.
    @Contract
    public void onMemberDescriptor(NodeInfo info) {
        withMember(info.id(),
                   tracking -> tracking.updateDescriptor(MemberDescriptor.fromNodeInfo(info)));
    }

    /// SWIM reported `id` ALIVE at `incarnation`. Records the incarnation, bumps the consecutive-
    /// healthy streak, and promotes OBSERVED→MEMBER once the streak reaches [`#UP_HYSTERESIS`].
    /// Clears the co-confirmation flags (a healthy sample retracts both death signals).
    @Contract
    public void onSwimHealthy(NodeId id, long incarnation) {
        withMember(id, tracking -> healthy(tracking, incarnation));
    }

    /// The caller supplies already validated, fresh, term-fenced governor evidence and the
    /// committed worker descriptor. This ingress never manufactures a negative membership event.
    @Contract
    public void onGovernorHealthy(NodeId id,
                                  String community,
                                  NodeId governor,
                                  long governorTerm,
                                  long bootToken,
                                  MemberDescriptor admittedDescriptor) {
        onGovernorHealthy(id, community, governor, governorTerm, bootToken, admittedDescriptor, 0L);
    }

    /// `observedAgoMs` is how long before NOW the governor's first-hand observation (the member's last pong)
    /// was made: the report's own freshness window lets a report generated AFTER the member died still say
    /// "alive" for up to `communityAbsence`, so the evidence instant, not the report's arrival, is what can
    /// prove life. Evidence that is not NEWER than the death signal that armed the backstop is ignored
    /// entirely (#1717): it describes a member that was alive before the signal and proves nothing since.
    @Contract
    public void onGovernorHealthy(NodeId id,
                                  String community,
                                  NodeId governor,
                                  long governorTerm,
                                  long bootToken,
                                  MemberDescriptor admittedDescriptor,
                                  long observedAgoMs) {
        if (community.isBlank() || governorTerm < 0 || bootToken == 0 || !isWorkerRole(admittedDescriptor)) {
            log.warn("MembershipFsm ignored a malformed governor report for {} (community='{}', term={}, role='{}', bootToken set={})",
                     id,
                     community,
                     governorTerm,
                     admittedDescriptor.role(),
                     bootToken != 0);

            return;
        }

        withMember(id,
                   tracking -> tracking.inTransition(() -> applyGovernorEvidence(id,
                                                                                 tracking,
                                                                                 new GovernorReport(community,
                                                                                                    governor,
                                                                                                    governorTerm,
                                                                                                    bootToken,
                                                                                                    admittedDescriptor,
                                                                                                    observedAgoMs))));
    }

    private record GovernorReport(String community,
                                  NodeId governor,
                                  long governorTerm,
                                  long bootToken,
                                  MemberDescriptor descriptor,
                                  long observedAgoMs) {}

    private static boolean isWorkerRole(MemberDescriptor descriptor) {
        return "worker".equalsIgnoreCase(descriptor.role()) || "spot".equalsIgnoreCase(descriptor.role());
    }

    /// Every refusal below leaves the member's descriptor untouched (#1535): the descriptor is merged only
    /// once the report is admitted, so evidence that is refused, stale or aimed at a core cannot rewrite it.
    @Contract
    private void applyGovernorEvidence(NodeId id, MemberTracking tracking, GovernorReport report) {
        if (tracking.descriptor().isCore()) {
            log.debug("MembershipFsm ignored a governor report for core member {}", id);

            return;
        }

        if (tracking.deathSignalNotOlderThan(monotonicNanos.getAsLong() - java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.max(0L,
                                                                                                                                      report.observedAgoMs())))) {
            log.debug("MembershipFsm ignored a governor report for {}: the evidence is not newer than the armed death signal",
                      id);

            return;
        }

        if (!admitsProcessEvidence(id, tracking, report.bootToken(), "governor report")) {
            return;
        }

        tracking.updateDescriptor(report.descriptor());
        tracking.dispatch(new MembershipEvent.GovernorHealthy(report.bootToken(),
                                                              report.community(),
                                                              report.governor(),
                                                              report.governorTerm()));
        dispatchUpHysteresisIfMet(tracking);
    }

    @Contract
    private static void dispatchUpHysteresisIfMet(MemberTracking tracking) {
        if (tracking.bumpHealthyStreakReachedThreshold()) {
            tracking.dispatch(new UpHysteresisMet());
        }
    }

    /// Admission evidence is explicitly distinct from SWIM and committed-governor reports.
    @Contract
    public void onWorkerAdmissionHealthy(NodeId id, long bootToken, MemberDescriptor descriptor) {
        if (bootToken == 0 || !isWorkerRole(descriptor)) {
            log.warn("MembershipFsm ignored a malformed worker admission for {} (role='{}', bootToken set={})",
                     id,
                     descriptor.role(),
                     bootToken != 0);

            return;
        }

        withMember(id,
                   tracking -> tracking.inTransition(() -> applyAdmissionEvidence(id, tracking, bootToken, descriptor)));
    }

    /// As [#applyGovernorEvidence]: the descriptor is merged only after the admission is accepted.
    @Contract
    private void applyAdmissionEvidence(NodeId id,
                                        MemberTracking tracking,
                                        long bootToken,
                                        MemberDescriptor descriptor) {
        if (tracking.descriptor().isCore()) {
            log.debug("MembershipFsm ignored a worker admission for core member {}", id);

            return;
        }

        if (!admitsProcessEvidence(id, tracking, bootToken, "worker admission")) {
            return;
        }

        tracking.updateDescriptor(descriptor);
        tracking.dispatch(new MembershipEvent.WorkerAdmissionHealthy(bootToken));
        dispatchUpHysteresisIfMet(tracking);
    }

    /// Boot-token gate for process evidence (owner ruling, session 28). DEAD and DEPARTING refuse it
    /// unconditionally — terminal removal, a dead identity never returns. Other states accept the
    /// first token seen or an EQUAL one; a different token is a different process and is refused.
    /// Every refusal is counted and logged, never silently dropped.
    private boolean admitsProcessEvidence(NodeId id, MemberTracking tracking, long bootToken, String kind) {
        var refusal = tracking.processEvidenceRefusal(bootToken);

        refusal.onPresent(reason -> recordProcessEvidenceRefusal(id, kind, reason));

        return refusal.isEmpty();
    }

    private void recordProcessEvidenceRefusal(NodeId id, String kind, String reason) {
        refusedProcessEvidence.incrementAndGet();
        log.warn("MembershipFsm refused {} for {}: {}", kind, id, reason);
    }

    /// Count of refused process-evidence events (boot-token mismatch or DEAD/DEPARTING identity).
    public long refusedProcessEvidenceCount() {
        return refusedProcessEvidence.get();
    }

    /// SWIM reported `id` SUSPECT at `incarnation`. Moves MEMBER→SUSPECT (which still counts toward
    /// effective) and resets the healthy streak. A bare SUSPECT does not arm the co-confirmation gate.
    @Contract
    public void onSwimSuspect(NodeId id, long incarnation) {
        withMember(id, tracking -> suspect(tracking, incarnation));
    }

    /// SWIM reported `id` FAULTY at `incarnation`. Moves toward SUSPECT, resets the healthy streak,
    /// sets the SWIM-FAULTY co-confirmation flag, and confirms departure iff liveness is also gone.
    @Contract
    public void onSwimFaulty(NodeId id, long incarnation) {
        withMember(id, tracking -> faulty(tracking, incarnation));
    }

    /// SWIM reported `id` DEPARTED gracefully at `incarnation`. Drives Departing then Dead (clean
    /// leave): a graceful departure needs no co-confirmation.
    @Contract
    public void onSwimDeparted(NodeId id, long incarnation) {
        withMember(id, tracking -> departed(tracking, incarnation));
    }

    /// SWIM reported `id` in the UNKNOWN bucket at `incarnation`. The FSM ignores it; only the
    /// incarnation high-water mark is recorded.
    @Contract
    public void onSwimUnknown(NodeId id, long incarnation) {
        withMember(id, tracking -> tracking.dispatch(new SwimUnknown(incarnation)));
    }

    /// Transport reported a peer connection established for `id`.
    @Contract
    public void onPeerConnected(NodeId id) {
        withMember(id, tracking -> tracking.inTransition(() -> peerConnected(tracking)));
    }

    /// Call after `id` entered the tracked scope: applies the connection the transport's view `connected` shows, read inside the
    /// member's transition section so that a later disconnect is applied after it.
    public org.pragmatica.lang.Unit onPeerInScope(NodeId id, Predicate<NodeId> connected) {
        withMember(id, tracking -> tracking.inTransition(() -> takeConnection(tracking, connected)));

        return org.pragmatica.lang.Unit.unit();
    }

    @Contract
    private static void takeConnection(MemberTracking tracking, Predicate<NodeId> connected) {
        if (connected.test(tracking.id)) {
            peerConnected(tracking);
        }
    }

    @Contract
    private static void peerConnected(MemberTracking tracking) {
        tracking.dispatch(new PeerConnected());
        tracking.clearTransportDeath();
    }

    /// Transport reported a peer connection dropped for `id`. Drives MEMBER→SUSPECT, so it is also a
    /// fresh-doubt edge: stamp the doubt time so the resulting SUSPECT's quiesce hint ages out under
    /// the same TTL as the SWIM-driven doubts (#68 — no path into SUSPECT leaves an unstamped member).
    @Contract
    public void onPeerDisconnected(NodeId id) {
        withMember(id, this::peerDisconnected);
    }

    /// Composite liveness signal for `id` lost (no probe-ack within the liveness window). Moves toward
    /// SUSPECT, sets the liveness-gone co-confirmation flag, and confirms departure iff SWIM has also
    /// declared the peer FAULTY.
    ///
    /// **Doc-truth (cluster-topology-overhaul §6.3):** `onLivenessGone` is the composite-liveness
    /// signal CO-CONFIRMED with SWIM-FAULTY before DEAD — it is NOT a bare QUIC-disconnect death.
    /// Transport never promotes to ALIVE (death-ward A1); it may only bias toward death, and a
    /// transport-only blip without SWIM-FAULTY co-confirmation never terminalizes a member here.
    @Contract
    public void onLivenessGone(NodeId id) {
        withMember(id, this::livenessGone);
    }

    /// The join-grace window expired for `id` without it ever reaching healthy. Drives OBSERVED→DEAD
    /// (never silently counted); a no-op once the member has progressed past OBSERVED. Production
    /// caller (M10, Wave 7): the per-member join-grace timer armed on tracking creation; this public
    /// ingress is retained for tests and external grace sources.
    @Contract
    public void onJoinGraceExpired(NodeId id) {
        if (!joinGraceReapEligibility.test(id)) {
            return;
        }

        withMember(id, tracking -> tracking.dispatch(new JoinGraceExpiredNeverHealthy()));
    }

    /// The drain of `id`, an operator's or the controller's, is commanded (M10, cluster-topology-overhaul
    /// Wave 7 — the drain command is routed THROUGH the FSM instead of bypassing it). Called when the
    /// drain is commanded, never while it waits behind another one (#4457): a waiting node stays an
    /// ordinary member and its DEPARTING timeout has not started. Drives
    /// OBSERVED/MEMBER/SUSPECT → DEPARTING: the target stops counting toward effective and the
    /// DEPARTING timeout (H2) terminalizes it if it goes silent; a `SwimHealthy` does not take it back,
    /// whatever its incarnation (#4648). When the timeout finds the DRAIN unacknowledged and no
    /// death evidence, it withdraws the drain back to MEMBER instead (#1054). In a departure from silence it marks the
    /// departure as ordered and restarts the timeout, once. Ignored in an ordered departure and in DEAD.
    @Contract
    public void onDrainRequested(NodeId id) {
        withMember(id, tracking -> tracking.dispatch(new DrainRequested()));
    }

    /// The leader observed `id` reporting `DRAINING` on its pong: the target received the DRAIN and acted on it
    /// (#1054). LATCHED for the member's current drain episode ([`MembershipState.Departure#ACKNOWLEDGED`]): a drainee
    /// that acknowledged and then halted stops ponging, and the leader's readiness sweep forgets it within
    /// `pingInterval × 3` — long before the DEPARTING timeout — so the acknowledgement cannot be a live read at
    /// expiry. The FIRST acknowledgement of the episode also moves the expiry to the drain grace plus the DEPARTING timeout,
    /// counted from now (#4457); a repeated one moves nothing. An acknowledged drain terminalizes at expiry; only a
    /// never-acknowledged drain with no death evidence is withdrawn. Ignored outside an ordered departure, so a report seen before
    /// the order, or after its withdrawal, arms nothing: a target that got the DRAIN after the withdrawal ends through SWIM's
    /// FAULTY edge. Never creates tracking for an id this FSM has not observed: a pong alone is not membership
    /// evidence. Idempotent — production calls it on every `DRAINING` pong.
    @Contract
    public void onDrainAcknowledged(NodeId id) {
        Option.option(members.get(id)).onPresent(tracking -> tracking.dispatch(new DrainAcknowledged()));
    }

    /// Whether the node is in an ordered departure whose DRAIN it has acknowledged, so its DEPARTING timeout already lasts [`#drainWindow`].
    public boolean holdsAcknowledgedDrain(NodeId id) {
        return Option.option(members.get(id))
                     .map(MemberTracking::isDepartingAcknowledged)
                     .or(false);
    }

    /// Whether the node is DEPARTING without an order (#4457): it fell silent or left. The leader commands no drain of it. The state ends by a sign of
    /// life ([`#onDepartingRecovery`]) or, at the latest when the DEPARTING timeout expires, in DEAD.
    public boolean departsWithoutOrder(NodeId id) {
        return Option.option(members.get(id))
                     .map(MemberTracking::isDepartingUnordered)
                     .or(false);
    }

    /// The presence sampler down-hysteresis threshold was crossed for `id` (sustained absence over the
    /// down-hysteresis window). Routes that crossing INTO this FSM so a sustained-absence SUSPECT
    /// member is bounded by the FSM (SUSPECT→DEPARTING per spec §3.3 / invariant I4), rather than presence sampler
    /// independently removing the id from its own set. Always-on; ignored in any state but SUSPECT.
    @Contract
    public void onDownHysteresisMet(NodeId id) {
        withMember(id, tracking -> tracking.dispatch(new DownHysteresisMet()));
    }

    // --- Aggregate (spec §3.4) ---
    /// Effective on-duty count = number of tracked members whose current state
    /// [`MembershipState#countsTowardEffective`] is true (MEMBER + SUSPECT — SUSPECT still counts, the
    /// churn cure).
    public int effective() {
        return (int) members.values()
                            .stream()
                            .filter(MemberTracking::countsTowardEffective)
                            .count();
    }

    /// Set form of [`#effective`]: the NodeIds of every tracked member whose current state
    /// [`MembershipState#countsTowardEffective`] is true (MEMBER + SUSPECT). Insertion-ordered
    /// (a [`LinkedHashSet`], matching [`#memberStates`]) for stable iteration. Its size always
    /// equals [`#effective`].
    ///
    /// ROLE-BLIND (includes workers). Quorum / heal-deficit / role-assignment consumers must NOT
    /// count this set — they read the role-scoped [`#coreCountedMembers`] instead
    /// (cluster-topology-overhaul spec, Wave 2 / invariant A8: one core denominator).
    public boolean isCountedMember(NodeId node) {
        return Option.option(members.get(node))
                     .map(MemberTracking::countsTowardEffective)
                     .or(false);
    }

    public Set<NodeId> countedMembers() {
        return members.entrySet()
                      .stream()
                      .filter(entry -> entry.getValue()
                                            .countsTowardEffective())
                      .map(Map.Entry::getKey)
                      .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /// Provisioning deficit: `max(0, configuredCoreCount - effective())`. ROLE-BLIND aggregate —
    /// no production heal consumer reads it (the `LeaderReconciler` deficit reads
    /// [`#coreCountedMembers`], Wave 2 / W2); retained for FSM-level observability and tests.
    public int wouldProvision(int configuredCoreCount) {
        return Math.max(0, configuredCoreCount - effective());
    }

    /// Drain surplus: `max(0, effective() - configuredCoreCount)`. ROLE-BLIND aggregate — same
    /// status as [`#wouldProvision`] (observability/tests only).
    public int wouldDrain(int configuredCoreCount) {
        return Math.max(0, effective() - configuredCoreCount);
    }

    /// Snapshot of each tracked member's current state name. Insertion-ordered for stable logging.
    public Map<NodeId, String> memberStates() {
        var snapshot = new LinkedHashMap<NodeId, String>();

        members.forEach((id, tracking) -> snapshot.put(id, tracking.stateName()));

        return snapshot;
    }

    /// Whether this observer holds the node's life as DEAD or still has its DEAD edge in flight (#3858 round 2): the node is tracked
    /// and `Dead`, or a dispatch for it has not finished running its staged hooks. The state flips to `Dead` BEFORE those hooks run,
    /// and a scope change can remove the tracking inside that window, so neither the state nor the roster says whether the departure
    /// notification has been delivered; the dispatch count does. A node that is not held is in a later life, or has none.
    public boolean holdsDeadLife(NodeId id) {
        return activeDispatches.containsKey(id) || Option.option(members.get(id))
                                                         .map(MemberTracking::isDead)
                                                         .or(false);
    }

    /// Whether a dispatch for the node has not finished running its staged hooks: its state may already show an edge that the listeners
    /// have not been told of.
    public boolean dispatchInFlight(NodeId id) {
        return activeDispatches.containsKey(id);
    }

    /// Whether no DEAD edge can come for the node (#3858 round 2): it is not tracked, and no dispatch for it is in flight. A scope
    /// change retires a tracking under that tracking's own guard before it removes it, so a dispatch that did not start by then never
    /// will; absence from the roster read first, then a zero count, is therefore proof, and it is the only proof a transport handshake
    /// may use to end a planned-departure mark.
    public boolean noDeadEdgePending(NodeId id) {
        return ! members.containsKey(id) && !activeDispatches.containsKey(id);
    }

    /// FSM-derived health-hint projection for the cluster-quiescence gate
    /// ([`org.pragmatica.aether.deployment.generation.ClusterQuiescenceEvaluator#evaluateCluster`]).
    /// Mirrors the semantics of the SWIM-hints map it replaces: only a downgrade is carried, a
    /// HEALTHY member is OMITTED (the evaluator defaults an absent entry to
    /// HEALTHY). SUSPECT → [`HealthHint#SUSPECTED`] ONLY while the last doubt is within
    /// [`#suspectHintTtlMs`] — a stale one-shot SWIM-suspect decays to healthy after the TTL (#68
    /// parity with the legacy `SwimHintsRegistry#currentTtlFiltered`); every other live state
    /// (OBSERVED / MEMBER / DEPARTING) is healthy-by-construction and contributes no entry.
    ///
    /// Terminally-DEAD members are EXCLUDED from this projection (same [`MemberTracking#notDead`]
    /// predicate as [`#countedMembers`] / [`#broadcastEligibleMembers`]): a DEAD member is retained
    /// in the map only for incarnation-fenced rejoin, is already OUT of the membership count, and
    /// its unconditional DEAD → FAULTY per-member hint would otherwise pin cluster quiescence at
    /// DEGRADED forever once chaos-killed ghosts accumulate (#68). The per-member DEAD → FAULTY
    /// projection itself ([`MemberTracking#healthHint`]) is unchanged — only this iteration skips
    /// DEAD members. Insertion-ordered ([`LinkedHashMap`]) for stable iteration, matching
    /// [`#memberStates`].
    public Map<NodeId, HealthHint> healthHints() {
        var snapshot = new LinkedHashMap<NodeId, HealthHint>();
        var nowMs = wallClockMs.getAsLong();

        members.forEach((id, tracking) -> projectLiveHint(snapshot, id, tracking, nowMs));

        return snapshot;
    }

    /// Add `tracking`'s downgrade hint to `snapshot` iff it is still live (NOT terminally DEAD) and
    /// projects a present hint. A terminally-DEAD member contributes nothing — its retained
    /// (incarnation-fenced) tombstone must not poison cluster quiescence (#68). Side-effecting
    /// accumulator step for [`#healthHints`].
    @Contract
    private void projectLiveHint(Map<NodeId, HealthHint> snapshot, NodeId id, MemberTracking tracking, long nowMs) {
        tracking.liveHealthHint(nowMs, suspectHintTtlMs).onPresent(hint -> snapshot.put(id, hint));
    }

    /// The stored last-wins network descriptor (address + role + source) for `id`, or `none()` if the
    /// id is untracked. Works in ANY lifecycle state INCLUDING DEAD — DEAD members are retained in the
    /// map, and a dead node's `source` is needed to provision its same-source replacement, so this
    /// reads from the retained [`MemberTracking`] (not from [`#countedMembers`]).
    /// Constant-time eligibility lookup; does not allocate a cluster-wide membership snapshot.
    public boolean isTrackedAndNotDead(NodeId id) {
        return Option.option(members.get(id))
                     .map(tracking -> !tracking.isDead())
                     .or(false);
    }

    public Option<MemberDescriptor> memberDescriptor(NodeId id) {
        return Option.option(members.get(id)).map(MemberTracking::descriptor);
    }

    /// Insertion-ordered snapshot of every tracked member's descriptor (for status / observability
    /// surfaces). Matches the snapshot style of [`#memberStates`]; includes DEAD members.
    public Map<NodeId, MemberDescriptor> memberDescriptors() {
        var snapshot = new LinkedHashMap<NodeId, MemberDescriptor>();

        members.forEach((id, tracking) -> snapshot.put(id, tracking.descriptor()));

        return snapshot;
    }

    /// The current DEAD set (#2937, deployment-fsm-spec C17r): every tracked member whose state is terminally DEAD, i.e. a
    /// verdict this node reached and has not re-admitted (a fenced rejoin moves the member out of DEAD), with its retained
    /// descriptor. Read by the deployment engines on becoming leader, so a verdict reached as a follower is not lost.
    /// Insertion-ordered, matching [`#memberStates`]. Pure read.
    public Map<NodeId, MemberDescriptor> deadMembers() {
        var snapshot = new LinkedHashMap<NodeId, MemberDescriptor>();

        members.forEach((id, tracking) -> addIfDead(snapshot, id, tracking));

        return snapshot;
    }

    @Contract
    private static void addIfDead(Map<NodeId, MemberDescriptor> snapshot, NodeId id, MemberTracking tracking) {
        if (tracking.isDead()) {
            snapshot.put(id, tracking.descriptor());
        }
    }

    /// The life `id` ended at, while this observer holds it DEAD (#3413 G45, M3): the `terminalIncarnation` of the one Dead state object, read under
    /// the member's own monitor, as [`MemberTracking#armRejoinReoffer`] reads it. The state and the life are ONE read, so a rejoin cannot pair a
    /// Dead verdict with the live life that follows it; none when the member is not tracked or not DEAD.
    public Option<Long> deadLifeOf(NodeId id) {
        return Option.option(members.get(id)).flatMap(MemberTracking::deadLife);
    }

    /// Every DEAD member with the life it ended at (#3413 G45): [#deadLifeOf] over the tracked members, one Dead object per member. Insertion-ordered,
    /// matching [`#memberStates`]. Pure read.
    public Map<NodeId, Long> deadLives() {
        var snapshot = new LinkedHashMap<NodeId, Long>();

        members.forEach((id, tracking) -> tracking.deadLife()
                                                  .onPresent(life -> snapshot.put(id, life)));

        return snapshot;
    }

    /// Wave-1 diagnostic snapshot (cluster-topology-overhaul spec, item 6): each tracked
    /// member's SWIM-incarnation high-water mark ([`MembershipContext#lastSeenIncarnation`]).
    /// Insertion-ordered, matching [`#memberStates`] / [`#memberDescriptors`]; includes DEAD
    /// members (their terminal incarnation stays queryable). Pure read.
    public Map<NodeId, Long> memberIncarnations() {
        var snapshot = new LinkedHashMap<NodeId, Long>();

        members.forEach((id, tracking) -> snapshot.put(id, tracking.incarnation()));

        return snapshot;
    }

    /// Age (ms) of `id`'s membership: wall-clock time since this manager FIRST saw first-hand
    /// reachability evidence for the member ([`MemberTracking#everReachable`] latching), on the
    /// manager's injected wall clock — `none()` for an untracked id. A tracked member that has not
    /// been reached yet (a configured seed promoted at wiring, or a descriptor-only observation) has
    /// not joined: its age is 0, so a seed that joins long after wiring is young at its join (#1880).
    /// This node's own tracking is never reached by itself, so its age stays 0; the grace never reads it (self is never a victim).
    /// Member identity (tracking) and join age (the latch stamp) are set by the same latch, with no
    /// timer. The stamp is retained across DEAD/rejoin (the latch never clears), which is deliberate: the
    /// descriptor is retained too, so a rejoining member's role is already known and the
    /// role-propagation race this age guards against does not re-open. Consumer: the
    /// `LeaderReconciler` drain-safety grace (cluster-topology-overhaul Wave 2) — a surplus-drain
    /// victim younger than the grace window is never selected, closing the window where a
    /// just-joined worker whose role labels are still propagating reads as a blank-role core
    /// surplus and is drained.
    public Option<Long> memberAgeMs(NodeId id) {
        return Option.option(members.get(id)).map(tracking -> tracking.reachableAgeMs(wallClockMs.getAsLong()));
    }

    // --- Projections (desired connection-set for the transport executor) ---
    /// The core membership set the transport executor should keep mesh-connected: counted members
    /// (MEMBER + SUSPECT) that are NOT explicitly role=worker. An unknown / absent role counts as
    /// included, so an all-core cluster with no role labels yields every counted member. Insertion-
    /// ordered ([`LinkedHashSet`]) for stable iteration.
    public Set<NodeId> coreMembers() {
        return members.entrySet()
                      .stream()
                      .filter(entry -> entry.getValue()
                                            .isCoreCountedMember())
                      .map(Map.Entry::getKey)
                      .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /// The role-scoped COUNTING projection (cluster-topology-overhaul spec, Wave 2 / invariant
    /// A8 — one core denominator): counted members (MEMBER + SUSPECT) whose descriptor role is
    /// explicitly `core`. Unknown observations remain outside core accounting; configured
    /// legacy seed labels are normalized to CORE at the trusted bootstrap boundary.
    ///
    /// Built on — and today identical to — [`#coreMembers`], but deliberately a SEPARATE name:
    /// [`#coreMembers`] is the transport dial-set projection (what the executor keeps
    /// mesh-connected), this is the counting denominator for quorum / heal-deficit /
    /// role-assignment consumers. If the dial-set ever diverges (e.g. worker dial topology,
    /// #241), counting consumers stay pinned to this projection. Insertion-ordered.
    public Set<NodeId> coreCountedMembers() {
        return coreMembers();
    }

    /// The worker-tier counterpart of [`#coreCountedMembers`] (#2600): counted members (MEMBER + SUSPECT) whose
    /// descriptor role is explicitly `worker` or `spot`. An unknown role is in neither projection. A
    /// worker-hosted consumer's candidate set reads this: the declarative stream-consumer manager must see the live
    /// workers a slice is ACTIVE on, which the core-only ownership view cannot name. Insertion-ordered.
    public Set<NodeId> workerCountedMembers() {
        return members.entrySet()
                      .stream()
                      .filter(entry -> entry.getValue()
                                            .isWorkerCountedMember())
                      .map(Map.Entry::getKey)
                      .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /// The OBSERVED-REACHABILITY projection (#557 / #558): [`#coreCountedMembers`] narrowed to
    /// members for which first-hand reachability evidence was latched — a completed QUIC handshake
    /// or a SWIM ALIVE observation ([`MemberTracking#everReachable`]) — plus `self`, which is
    /// reachable by definition and never observes itself.
    ///
    /// **Why this exists.** [`#coreCountedMembers`] answers "who is configured to be here", because
    /// [`#seed`] promotes the whole configured core set to MEMBER at wiring time, before any packet
    /// moves. Wiring that set to quorum made boot-time quorum a statement about CONFIGURATION: on a
    /// 5-node cluster all five counted immediately, `PresenceGenerationSnapshotSource` latched its
    /// one-way quorum gate on the first call, `TopologyObserver` flipped BOOTING→NORMAL and declared
    /// quorum with zero connections — so `RabiaEngine.doClusterConnected` broadcast its `SyncRequest`
    /// into an empty network.
    ///
    /// That also made the BOOTING connectivity fallback UNREACHABLE in production: it runs only
    /// while `currentMembershipView()` is `none()`, which the seed made false before
    /// `TopologyObserver` had even started. Feeding THIS projection to the snapshot source restores
    /// that gate's documented intent — the view stays `none()` until members are genuinely reachable.
    ///
    /// Consumers that want "who is configured / who counts for placement and heal-deficit" must keep
    /// using [`#coreCountedMembers`]. This projection is for the QUORUM numerator only.
    public Set<NodeId> coreObservedMembers(NodeId self) {
        return members.entrySet()
                      .stream()
                      .filter(entry -> entry.getValue()
                                            .isCoreCountedMember())
                      .filter(entry -> entry.getKey()
                                            .equals(self) || entry.getValue()
                                                                  .everReachable())
                      .map(Map.Entry::getKey)
                      .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /// The strict quorum numerator for the `QuorumLossDetector` (membership-fsm-unification §6,
    /// adopted by cluster-topology-overhaul Wave 2 / W1): members whose current state is exactly
    /// MEMBER (SUSPECT excluded — strict) AND whose descriptor role is core (unknown / absent
    /// role counts as core, same conservative rule as [`#coreCountedMembers`]). The detector's
    /// `splitTimeout` window debounces a transient SUSPECT dip, so the strict
    /// numerator does not cause premature self-drain on a single flap.
    public int strictCoreMemberCount() {
        return (int) members.values()
                            .stream()
                            .filter(MemberTracking::isStrictCoreMember)
                            .count();
    }

    /// [`#strictCoreMemberCount`] narrowed to OBSERVED reachability (#557) — the `QuorumLossDetector`
    /// numerator. Same relationship to [`#strictCoreMemberCount`] that [`#coreObservedMembers`] has to
    /// [`#coreCountedMembers`]: `self` always counts, every other member must carry latched first-hand
    /// reachability evidence ([`MemberTracking#everReachable`]).
    ///
    /// **This restores the detector's arm-after-first-quorum latch.** That latch is documented as
    /// capturing "has this cluster ever been quorate", so that a node booting into a still-forming
    /// cluster never self-drains. Fed the seed-derived strict count, it armed on the CONFIGURED set
    /// during construction — before the cluster had formed at all — so the cold-start guard it exists
    /// to provide was already spent by the time formation started. Fed this projection it arms on
    /// genuine connectivity, which is what it was always specified to mean.
    ///
    /// Firing is unaffected at boot: while unarmed the detector suppresses the check entirely, so a
    /// count of 1 (self only) during formation cannot drain anything.
    public int strictCoreObservedMemberCount(NodeId self) {
        return (int) members.entrySet()
                            .stream()
                            .filter(entry -> entry.getValue()
                                                  .isStrictCoreMember())
                            .filter(entry -> entry.getKey()
                                                  .equals(self) || entry.getValue()
                                                                        .everReachable())
                            .count();
    }

    /// The quorum-loss numerator ([`#strictCoreObservedMemberCount`]) narrowed to `voter`s, in ONE pass over the
    /// member map (#1853). `AetherNode` derives the detector's count from this on every evaluation, so the
    /// read must not cost more than the push it replaces: the push built two member sets (a
    /// [`#coreObservedMembers`] walk and a [`#strictCoreMembers`] walk) and intersected them with the voters;
    /// this takes each member's monitor once for the strict predicate and once for the latch, builds nothing,
    /// and never holds two monitors at a time (each `synchronized` accessor releases before the next member).
    ///
    /// `isStrictCoreMember` implies `isCoreCountedMember` (MEMBER is a counting state), so filtering the strict
    /// set by observed reachability is identical to intersecting it with [`#coreObservedMembers`].
    public int strictCoreObservedVoterCount(NodeId self, Predicate<NodeId> voter) {
        return (int) members.entrySet()
                            .stream()
                            .filter(entry -> voter.test(entry.getKey()))
                            .filter(entry -> entry.getValue()
                                                  .isStrictCoreMember())
                            .filter(entry -> entry.getKey()
                                                  .equals(self) || entry.getValue()
                                                                        .everReachable())
                            .count();
    }

    /// The SET form of [`#strictCoreMemberCount`] — core members whose current state is exactly
    /// MEMBER (SUSPECT excluded). Consumed by the `QuorumLossDetector` co-confirmation gate (Fix C)
    /// to derive the STUCK set (members in [`#coreCountedMembers`] but absent here, i.e. SUSPECT
    /// core members whose QUIC-link-gated MEMBER promotion has not completed). Insertion-ordered
    /// ([`LinkedHashSet`]), matching the other member-set projections.
    public Set<NodeId> strictCoreMembers() {
        return members.entrySet()
                      .stream()
                      .filter(entry -> entry.getValue()
                                            .isStrictCoreMember())
                      .map(Map.Entry::getKey)
                      .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /// The consensus-broadcast target set: every tracked member whose current state is NOT
    /// terminally DEAD (i.e. OBSERVED + MEMBER + SUSPECT + DEPARTING). NO worker/role filter —
    /// broadcast carries more than consensus, so role-aware targeting is a later concern (#241);
    /// this projection only strips the storm's lingering zombie.
    ///
    /// Distinct from [`#coreMembers`] (MEMBER + SUSPECT, role-filtered): consensus must keep
    /// reaching joining/suspected peers — a replacement catching up is OBSERVED, not yet MEMBER,
    /// and excluding it would delay the #68 auto-heal recovery path. Only a co-confirmed-DEAD
    /// peer — the storm's lingering zombie still cached as a CONNECTED transport link — is
    /// excluded. Insertion-ordered ([`LinkedHashSet`]) for stable iteration, matching
    /// [`#coreMembers`]/[`#memberStates`].
    public Set<NodeId> broadcastEligibleMembers() {
        // HashSet, not LinkedHashSet: the result is consumed only for membership `contains()` on
        // the consensus broadcast hot path, so insertion ordering is unused — skip the linked overhead.
        return members.entrySet()
                      .stream()
                      .filter(entry -> entry.getValue()
                                            .notDead())
                      .map(Map.Entry::getKey)
                      .collect(Collectors.toCollection(HashSet::new));
    }

    /// The DHT data-path routing set: every tracked member that is ROUTABLE for a NEW replica
    /// read — NOT terminally DEAD AND NOT DEPARTING (i.e. OBSERVED + MEMBER + SUSPECT). This is
    /// strictly NARROWER than [`#broadcastEligibleMembers`], which keeps DEPARTING reachable so
    /// consensus broadcast and best-effort forward-routing ([`#reachableMembers`]) still flow to a
    /// drainer while it serves its in-flight work.
    ///
    /// A DEPARTING node has been commanded to drain and will `Runtime.halt` within the grace
    /// window; routing a NEW DHT read to it produces a silent zombie target (the
    /// QUIC send returns `Sent`, no synchronous refusal, so the [`QuorumCollector`] never sees a
    /// failure and stalls until the per-op timeout). Excluding DEPARTING here closes that window
    /// at drain-COMMAND time (the `DrainRequested` ingress, ~1s after a scale-down via the leader
    /// ping), well before the node halts and far ahead of the ~14s SWIM suspect-aging path — so a
    /// read arriving a few seconds after a scale-down never targets the drainer. DHT writes take
    /// [`#broadcastEligibleMembers`]: a leaving node takes them until it closes its store (#4457).
    ///
    /// This only governs NEW-op target SELECTION; in-flight ops (tracked by correlation id) and
    /// the drainer's own [`InFlightRequestTracker`] are untouched, so in-flight drain semantics are
    /// preserved. HashSet (same rationale as [`#broadcastEligibleMembers`]: consumed only for
    /// `contains()` membership on the DHT routing path).
    public Set<NodeId> dhtRoutableMembers() {
        return members.entrySet()
                      .stream()
                      .filter(entry -> entry.getValue()
                                            .routableForNewOp())
                      .map(Map.Entry::getKey)
                      .collect(Collectors.toCollection(HashSet::new));
    }

    /// The desired dial-set for the transport executor: [`#coreMembers`] intersected with members whose
    /// address is known, each mapped to a [`PeerTarget`] `(id, address)`. A member whose descriptor has
    /// not yet supplied an address is skipped — it reappears once a NodeInfo observation lands.
    ///
    /// The is-core decision AND the address read are captured ATOMICALLY under a single per-member
    /// monitor acquisition via [`MemberTracking#coreDialTarget`]: a concurrent tap thread can no longer
    /// interleave between the is-core filter and the address map and pair a stale is-core decision with a
    /// newer/inconsistent address. Insertion ordering is preserved ([`LinkedHashSet`]).
    public Set<PeerTarget> desiredConnections() {
        return members.entrySet()
                      .stream()
                      .flatMap(entry -> entry.getValue()
                                             .coreDialTarget(entry.getKey())
                                             .stream())
                      .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /// Filter `candidates` to the best-effort SERVING set: every candidate that is NOT terminally
    /// DEAD per [`#broadcastEligibleMembers`] (NOT-DEAD = OBSERVED + MEMBER + SUSPECT + DEPARTING).
    /// This answers "can this node hand a request to that target right now", which is DISTINCT from
    /// [`#countedMembers`] (the membership/quorum count, MEMBER + SUSPECT). An OBSERVED joining
    /// replacement or a DEPARTING drainer is still UP and may serve a forward/DHT op, and the
    /// best-effort callers retry on failure (forward-router) / carry a per-op timeout (DHT), so only
    /// a genuinely co-confirmed-DEAD target is excluded. Preserves the caller's candidate order.
    public List<NodeId> reachableMembers(List<NodeId> candidates) {
        var notDead = broadcastEligibleMembers();

        return candidates.stream()
                         .filter(notDead::contains)
                         .toList();
    }

    /// Filter `candidates` to the FORWARD set (#2936): [#reachableMembers] minus every member that reports it cannot
    /// write to the quorum. AccessibilityFilter uses this, so an HTTP route or slice invocation is never handed to a
    /// quorumless node a refuted drain or a stale route would otherwise keep reachable. Deliberately NOT folded into
    /// [#reachableMembers]: that set also scopes which cores SWIM observes, and narrowing it there could stop a survivor
    /// from hearing the report clear. Preserves the caller's candidate order.
    public List<NodeId> forwardableMembers(List<NodeId> candidates) {
        var predicate = quorumLossReported;

        return reachableMembers(candidates).stream()
                               .filter(predicate.negate())
                               .toList();
    }

    // --- Per-member transition drivers (presence sampler promotion + co-confirmation eviction) ---
    // Each driver below is ONE logical membership operation spanning several per-member steps.
    // Since #929 they run under the member's transition guard ([`MemberTracking#inTransition`]) so
    // the whole sequence is atomic against every other transition of that member — the atomicity
    // that `evictIfStillConfirmedDead` used to get from being `synchronized` on the monitor, and
    // which the drivers themselves never had (each step took the monitor separately).
    private void healthy(MemberTracking tracking, long incarnation) {
        tracking.inTransition(() -> {
            tracking.dispatch(new SwimHealthy(incarnation));
            tracking.clearConfirmedDeath();
            if (tracking.bumpHealthyStreakReachedThreshold()) {
                tracking.dispatch(new UpHysteresisMet());
            }
        });
        reofferIfRefusedForQuorumLoss(tracking, incarnation);
    }

    /// #3028 S3: a newer-incarnation `SwimHealthy` that [`MembershipState.Dead`] refused only because the member reports
    /// quorum loss is remembered and re-offered every [`#REJOIN_REOFFER`] until the report clears or the identity leaves
    /// DEAD. Nothing else re-offers it: the refutation is spent (holders already hold the refuted incarnation, so no
    /// further notice arrives) and the report's clearing carries a further bump only when the member's incarnation moves.
    @Contract
    private void reofferIfRefusedForQuorumLoss(MemberTracking tracking, long incarnation) {
        tracking.armRejoinReoffer(incarnation, () -> reofferRefusedRejoin(tracking));
    }

    @Contract
    private void reofferRefusedRejoin(MemberTracking tracking) {
        tracking.takeRefusedRejoin().onPresent(incarnation -> healthy(tracking, incarnation));
    }

    private void suspect(MemberTracking tracking, long incarnation) {
        tracking.inTransition(() -> {
            tracking.resetHealthyStreak();
            tracking.stampDoubt(wallClockMs.getAsLong());
            tracking.dispatch(new SwimSuspect(incarnation));
        });
    }

    private void faulty(MemberTracking tracking, long incarnation) {
        tracking.inTransition(() -> {
            tracking.resetHealthyStreak();
            tracking.stampDoubt(wallClockMs.getAsLong());
            tracking.dispatch(new SwimFaulty(incarnation));
            tracking.markSwimFaulty();
            tracking.noteDeathSignal(monotonicNanos.getAsLong());
            maybeConfirmDeparture(tracking);
        });
    }

    private void departed(MemberTracking tracking, long incarnation) {
        tracking.inTransition(() -> {
            tracking.resetHealthyStreak();
            tracking.dispatch(new SwimDeparted(incarnation));
            tracking.dispatch(new Stopped());
        });
    }

    private void livenessGone(MemberTracking tracking) {
        tracking.inTransition(() -> {
            tracking.stampDoubt(wallClockMs.getAsLong());
            tracking.dispatch(new LivenessGone());
            tracking.markLivenessGone();
            tracking.noteDeathSignal(monotonicNanos.getAsLong());
            maybeConfirmDeparture(tracking);
        });
    }

    /// Transport-disconnect doubt path (MEMBER→SUSPECT on [`PeerDisconnected`]): stamp the doubt
    /// time so the SUSPECT's quiesce hint decays under the #68 TTL, then dispatch. A no-op in any
    /// state with no MEMBER→SUSPECT edge — the stamp is harmless there (the hint stays `none()`).
    private void peerDisconnected(MemberTracking tracking) {
        tracking.inTransition(() -> {
            tracking.stampDoubt(wallClockMs.getAsLong());
            tracking.dispatch(new PeerDisconnected());
        });
    }

    /// Seed-promote a single id (the one-time formation bootstrap). The (lazily-created) tracking is
    /// promoted OBSERVED→MEMBER only while it is still OBSERVED; an id already past OBSERVED (MEMBER /
    /// SUSPECT / DEPARTING / DEAD) is left untouched, so a dead/suspect node is never resurrected by the
    /// live snapshot. `promoteIfObserved` performs the OBSERVED guard and the [`UpHysteresisMet`]
    /// dispatch atomically under the per-member monitor.
    private void seedMember(NodeId id) {
        withMember(id, MembershipFsm::promoteSeed);
    }

    private static void promoteSeed(MemberTracking tracking) {
        tracking.updateDescriptor(new MemberDescriptor(Option.none(), "core", ""));
        tracking.promoteIfObserved();
    }

    /// Co-confirmation gate (#131 Model C — DEFERRED terminal). When BOTH planes confirm death
    /// (SWIM-FAULTY ∧ liveness-gone) the member is NO LONGER marched straight to DEAD. Instead a
    /// per-member terminal-eviction backstop timer is armed for [`#evictionBackstop`]; the member stays
    /// SUSPECT (still counts toward effective, still recoverable) for the window. If a brief network
    /// partition heals within the window, a `SwimHealthy` recovery edge fires
    /// [`MemberTracking#clearConfirmedDeath`] which cancels the backstop and the node rejoins via
    /// SUSPECT→MEMBER — never fenced. Only if the backstop FIRES does the terminal march run, and even
    /// then only if the member is STILL co-confirmed dead at firing time
    /// ([`MemberTracking#evictIfStillConfirmedDead`], re-checked under the per-member monitor to close
    /// the `cancel(false)`-cannot-stop-a-running-task race). IDEMPOTENT: re-entered on every
    /// SwimFaulty/livenessGone while co-confirmed, but [`MemberTracking#armEvictionBackstop`] no-ops
    /// while a backstop is already armed.
    private void maybeConfirmDeparture(MemberTracking tracking) {
        if (tracking.coConfirmedDead()) {
            tracking.armEvictionBackstop(tracking::evictIfStillConfirmedDead, evictionBackstop);
        }
    }

    /// Death hook invoked CENTRALLY on every fresh edge into DEAD (detected in
    /// [`MemberTracking#dispatch`]). Idempotent — the fresh-edge guard fires once per death. Wave 7
    /// (cluster-topology-overhaul): the legacy `presenceSampler.evict` side effect is REMOVED — the
    /// FSM is the sole membership authority and nothing flows back into the debounce sensor. The
    /// hook notifies the [`#onConfirmedDeparture`] listener (default no-op) at this single
    /// chokepoint, so the transport executor drops the dead peer's link promptly and the node
    /// wiring can nudge heal/quorum consumers on the death edge.
    @Contract
    private void onEnteredDead(NodeId id) {
        log.info("MembershipFsm member {} reached terminal DEAD", id);
        onConfirmedDeparture.accept(id);
    }

    /// Reachability-split hooks invoked from [`MemberTracking#enteredDead`] with the latch value read AT
    /// the edge (#1835); see [`#onReachableDeath`] / [`#onNeverReachableDeath`].
    private void reachableDeathEdge(NodeId id) {
        onReachableDeath.accept(id);
    }

    private void neverReachableDeathEdge(NodeId id) {
        log.info("MembershipFsm member {} reached DEAD without ever being observed reachable — never joined, not failed",
                 id);
        onNeverReachableDeath.accept(id);
    }

    /// Reap-edge actuation hook invoked from [`MemberTracking#enteredDead`] ONLY when the fresh edge
    /// into DEAD was driven by [`JoinGraceExpiredNeverHealthy`] (never-healthy join-grace reap; by
    /// the state table this edge fires only from OBSERVED). ADDITIVE to [`#onEnteredDead`], which
    /// runs for every DEAD path. Notifies the [`#onJoinGraceReap`] listener (default no-op) so the
    /// leader can terminate the reaped joiner's still-running container/JVM — see [`#onJoinGraceReap`].
    @Contract
    private void onJoinGraceReaped(NodeId id) {
        log.info("MembershipFsm member {} reaped OBSERVED→DEAD by join-grace (never healthy) — actuating container termination",
                 id);
        onJoinGraceReap.accept(id);
    }

    /// Never-joined-death hook invoked from [`MemberTracking#enteredDead`] for a member whose
    /// `everJoined` is false — the arm the REMOVED delta edge cannot cover (#588). Notifies the
    /// [`#onNeverJoinedDeath`] listener (default no-op) so the rosters that admitted the member
    /// before promotion drop it on the same death edge that ends its tracking.
    private void neverJoinedDeathEdge(NodeId id) {
        log.debug("MembershipFsm member {} died without ever joining — pruning the pre-promotion rosters", id);
        onNeverJoinedDeath.accept(id);
    }

    /// Departing-edge hook invoked CENTRALLY on every fresh edge INTO `Departing` (detected in
    /// [`MemberTracking#dispatch`], the SAME branch that arms the H2 departure timeout). Fires the
    /// [`#onEnteredDeparting`] listener (default no-op) with the event that caused the edge, at this single
    /// chokepoint, so the DHT listener can tell a drain from a leave (seed-500 part 2). Reached only via the
    /// deliberate-departure transitions in [`MembershipState`] (`DrainRequested` / `SwimDeparted` /
    /// `DownHysteresisMet`) — never a transient transport flap — so this side effect cannot storm.
    @Contract
    private void onDepartingEdge(NodeId id, MembershipEvent cause) {
        log.info("MembershipFsm member {} entered DEPARTING on {}",
                 id,
                 cause.getClass().getSimpleName());
        onEnteredDeparting.accept(id, cause);
    }

    /// Departing-recovery hook invoked CENTRALLY on the fresh DEPARTING→MEMBER recovery transition
    /// (detected in [`MemberTracking#dispatch`]). Fires the [`#onDepartingRecovery`] listener
    /// (default no-op) so the DHT ring re-adds a node that refuted its suspicion or whose undelivered drain
    /// was withdrawn — the symmetric counterpart to [`#onDepartingEdge`]'s prune. Idempotent with the normal
    /// `onNodeJoined` ring-add path.
    @Contract
    private void onDepartingRecoveryEdge(NodeId id) {
        log.info("MembershipFsm member {} recovered DEPARTING→MEMBER — re-adding to DHT ring", id);
        onDepartingRecovery.accept(id);
    }

    // --- Dispatch frame ---
    /// Run `action` against the (lazily-created) tracking for `id`, dispatching to the member's FSM.
    /// JBCT code returns errors as values (`Result`/`Option`), never throws, so no try/catch is needed.
    @Contract
    private void withMember(NodeId id, Consumer<MemberTracking> action) {
        eligibleTracking(id).onPresent(action);
    }

    /// Monotonic source for the death-signal instant and the evidence instant it is compared with (#1717). Both are
    /// measured on THIS node, so a wall-clock step (NTP, VM resume) between the signal and a report cannot make fresh
    /// evidence look older than the signal. Remaining skew is cross-node: the evidence age carries the worker's own
    /// wall-clock term (governor clock minus worker `observedAtMs`, admitted up to `MAX_AGE_MS`), so a worker clock
    /// behind by more than ~15 s can still make fresh evidence look old. [unverified: cross-node skew > 15 s, bounded
    /// by MAX_AGE_MS]
    private volatile LongSupplier monotonicNanos = System::nanoTime;

    /// Test seam for the monotonic source; production keeps `System::nanoTime`.
    public org.pragmatica.lang.Unit setMonotonicClock(LongSupplier clock) {
        monotonicNanos = clock;

        return org.pragmatica.lang.Unit.unit();
    }

    private volatile boolean onePlaneWorkerEviction = true;
    /// #2936 — the member's own report that it cannot write to the quorum (its SWIM-gossiped quorum-loss label).
    /// Default: nobody reports (a host without SWIM, the legacy factories, tests that do not set it).
    private volatile Predicate<NodeId> quorumLossReported = _ -> false;

    /// #2936 — wire the per-member quorum-loss report. Read live at two sites: the DEPARTING->MEMBER refuted-drain
    /// recovery ([`MembershipState.Departing`] holds a reporting member in DEPARTING) and [#forwardableMembers]. A
    /// report that clears re-admits on the member's next strictly-newer `SwimHealthy`, which the clearing carries.
    public org.pragmatica.lang.Unit setQuorumLossReport(Predicate<NodeId> report) {
        quorumLossReported = report;

        return org.pragmatica.lang.Unit.unit();
    }

    /// #3119 — this node's OWN quorum-loss report (its detector's current `LOST`). Default: never lost (a host without
    /// a detector, the legacy factories, tests that do not set it), so the #2936 hold applies as before.
    private volatile BooleanSupplier selfQuorumLost = () -> false;

    /// #3119 — wire this node's own quorum-loss report. While it is lost, a member's report does not hold the member
    /// out of re-admission: a quorumless observer cannot exclude a quorumless member, since its own report clears only
    /// after it re-admits its peers. [#forwardableMembers] is unaffected (it does not feed the member count).
    public org.pragmatica.lang.Unit setSelfQuorumLoss(BooleanSupplier lost) {
        selfQuorumLost = lost;

        return org.pragmatica.lang.Unit.unit();
    }

    /// #1717 — whether THIS node may evict a worker or spot on a single death plane. A core holds evidence
    /// sources for a member (governor reports, worker admission) that veto a wrong signal inside the backstop
    /// window, so one plane is enough there. A worker node holds none of them for its peer workers (governor
    /// reports are consumed on cores only, and a SWIM-healthy edge does not re-fire), so a one-sided partition
    /// between two live workers lasting longer than the window would declare a live peer DEAD and raise a false
    /// CRITICAL. A worker node therefore keeps requiring BOTH planes. Default true (core behaviour); the node
    /// wiring switches it off on a worker.
    public org.pragmatica.lang.Unit setOnePlaneWorkerEviction(boolean enabled) {
        onePlaneWorkerEviction = enabled;

        return org.pragmatica.lang.Unit.unit();
    }

    /// Whether this node evicts a worker or spot on a single death plane (see [#setOnePlaneWorkerEviction]).
    public boolean onePlaneWorkerEviction() {
        return onePlaneWorkerEviction;
    }

    /// Indirectly observed assigned workers cannot be declared dead from missing direct probes.
    public org.pragmatica.lang.Unit setJoinGraceReapEligibility(Predicate<NodeId> eligibility) {
        joinGraceReapEligibility = eligibility;

        return org.pragmatica.lang.Unit.unit();
    }

    /// Restrict local observation state without declaring excluded peers dead. Directory scope
    /// changes revoke old tracking and its timers; later re-entry starts as a fresh observation.
    public org.pragmatica.lang.Unit setTrackingEligibility(Predicate<NodeId> eligibility) {
        List<MemberTracking> retired;

        synchronized (scopeGuard) {
            trackingEligibility = eligibility;
            retired = members.entrySet()
                             .stream()
                             .filter(entry -> !eligibility.test(entry.getKey()))
                             .map(Map.Entry::getValue)
                             .toList();
        }
        // #3858 round 2: retire BEFORE removing, under the tracking's own guard, outside `scopeGuard` (a dispatch holds its guard
        // and may read the scope). The roster never shows a node absent while a dispatch of it that began earlier is still running its
        // hooks on another thread, and a dispatch that has not begun finds the tracking retired.
        retired.forEach(tracking -> tracking.retireThen(() -> members.remove(tracking.id, tracking)));

        return org.pragmatica.lang.Unit.unit();
    }

    private Option<MemberTracking> eligibleTracking(NodeId id) {
        synchronized (scopeGuard) {
            return trackingEligibility.test(id)
                   ? Option.some(trackingFor(id))
                   : Option.none();
        }
    }

    /// Lazily create the per-member tracking on first observation. A DEAD entry is KEPT, so this
    /// returns the existing tracking and a higher-incarnation SwimHealthy re-arms it in place.
    private MemberTracking trackingFor(NodeId id) {
        var tracking = members.computeIfAbsent(id, this::newTracking);

        retireIfClosed(tracking);

        return tracking;
    }

    /// #3557: a tracking created while or after [`#close`] ran is retired at once. `close()` raises the flag before it
    /// walks the map, so a tracking inserted after the walk reads the raised flag here, and one inserted before it is
    /// retired by the walk. Either way no timer of it survives.
    private void retireIfClosed(MemberTracking tracking) {
        if (closed) {
            tracking.retire();
        }
    }

    /// Owner-lifecycle close (#3557): cancel every per-member timer of every tracked member — the join grace, the
    /// eviction backstop, the DEPARTING timeout and the rejoin re-offer — and make a task that fires or is already
    /// running afterwards a no-op. The timers live on the JVM-wide [`SharedScheduler`], so a node that stopped without
    /// this kept them firing against its torn-down state. Called from the node's stop path; idempotent. The FSM keeps
    /// answering reads after close; it only stops acting on timers and new observations of its members.
    @Contract
    public void close() {
        closed = true;
        members.values().forEach(MemberTracking::retire);
    }

    /// Timers currently armed across all tracked members (#3557 observability seam, package-private): the join grace, the
    /// eviction backstop, the DEPARTING timeout and the rejoin re-offer, each counted while its future has neither fired nor
    /// been cancelled. Zero after [`#close`]. Read-only snapshot, no hot-path cost. Public so a real-node test in the
    /// node module can observe it across the module boundary (#2721).
    public int pendingTimerCount() {
        return members.values()
                      .stream()
                      .mapToInt(MemberTracking::pendingTimers)
                      .sum();
    }

    /// Futures of the timers currently held across all tracked members (#3557 test seam, package-private). A test
    /// captures them before [`#close`] and reads `isCancelled()` after it: close clears the handles that
    /// [`#pendingTimerCount`] reads, so the count alone cannot tell a cancelled future from one whose handle was only
    /// dropped. Read-only snapshot, no hot-path cost.
    List<ScheduledFuture<?>> heldTimerFutures() {
        return members.values()
                      .stream()
                      .flatMap(tracking -> tracking.heldTimerFutures()
                                                   .stream())
                      .toList();
    }

    /// Runs, now, what an already-dequeued timer task would run (#3557 test seam, package-private): `cancel(false)` cannot stop
    /// a task the scheduler has handed to a thread, so the closed flag each task reads first is the only thing that keeps it
    /// from acting after [`#close`]. Lets a test exercise that flag without racing the scheduler.
    @Contract
    void runDequeuedTimerTasks() {
        members.values().forEach(this::runDequeuedTimerTasks);
    }

    private void runDequeuedTimerTasks(MemberTracking tracking) {
        tracking.runTimerTasks();
        reofferRefusedRejoin(tracking);
    }

    private MemberTracking newTracking(NodeId id) {
        var fsm = Fsm.fsm(FSM_KIND,
                          id.id(),
                          initialStateFactory(id, () -> quorumLossReported.test(id), () -> selfQuorumLost.getAsBoolean()),
                          observer);
        var tracking = new MemberTracking(id,
                                          fsm,
                                          this::onEnteredDead,
                                          this::reachableDeathEdge,
                                          this::neverReachableDeathEdge,
                                          this::onJoinGraceReaped,
                                          this::neverJoinedDeathEdge,
                                          this::onDepartingEdge,
                                          this::onDepartingRecoveryEdge,
                                          this::emitTransition,
                                          this::emitMembershipDelta,
                                          this::reachabilityLatchedEdge,
                                          wallClockMs,
                                          departureTimeout,
                                          drainWindow(),
                                          joinGrace,
                                          node -> joinGraceReapEligibility.test(node),
                                          () -> onePlaneWorkerEviction,
                                          activeDispatches);
        // M10 (Wave 7): the join-grace reaper — armed on first observation; cancelled on promotion
        // to MEMBER / on death; re-armed on a fenced rejoin (all inside the dispatch chokepoint).
        tracking.armJoinGrace();

        return tracking;
    }

    /// Explicitly-typed initial-state factory so the [`Fsm#fsm`] constructor-driven overload is
    /// selected unambiguously (the bare lambda is ambiguous against the plain `S initial` overload).
    /// Builds the per-member [`MembershipContext`] bound to the partially-constructed FSM and returns
    /// its OBSERVED initial state. `quorumLossReported` reads the member's quorum-loss report live (#2936);
    /// `observerQuorumLost` reads this node's own (#3119).
    private static Function<Fsm<MembershipState, MembershipEvent>, MembershipState> initialStateFactory(NodeId id,
                                                                                                        BooleanSupplier quorumLossReported,
                                                                                                        BooleanSupplier observerQuorumLost) {
        return holder -> new MembershipContext(holder, id, quorumLossReported, observerQuorumLost).observed();
    }

    /// Mutable per-member bookkeeping: the member's FSM plus the promotion streak counter and the two
    /// co-confirmation flags. All mutation is guarded by the instance monitor so the streak and flags
    /// stay internally consistent under concurrent tap threads. Every [`#dispatch`] detects a fresh
    /// edge into DEAD (was-not-Dead → is-Dead) and fires the eviction hook exactly once per death.
    private static final class MemberTracking {
        /// Closed flag of this tracking (#3557): once set, no timer of this member is armed, and a timer task that was
        /// already running reads it first and returns, because `cancel(false)` cannot stop a task in flight. Written
        /// under [`#transitionGuard`]; volatile so the arm methods, which hold only the monitor, read it.
        private volatile boolean retired;

        /// Retire this tracking: set the closed flag, then cancel every per-member timer — the eviction backstop, the
        /// DEPARTING timeout, the join grace and the rejoin re-offer. Called when the member leaves the tracked scope
        /// ([`MembershipFsm#setTrackingEligibility`]) and when the owner closes ([`MembershipFsm#close`]). Idempotent.
        private void retire() {
            synchronized (transitionGuard) {
                retired = true;
                cancelEvictionBackstop();
                cancelDepartureTimeout();
                cancelJoinGrace();
                cancelRejoinReoffer();
            }
        }

        /// [`#retire`], then `removal`, as one section of this tracking's guard: a dispatch of this member on another thread has
        /// finished (hooks included) before either runs, and one that starts later reads the closed flag.
        @Contract
        private void retireThen(Runnable removal) {
            synchronized (transitionGuard) {
                retire();
                removal.run();
            }
        }

        private final NodeId id;
        private final Fsm<MembershipState, MembershipEvent> fsm;
        private final Consumer<NodeId> onEnteredDead;
        /// Reachability-split sinks (#1835) — exactly one fires per fresh DEAD edge, chosen by
        /// [`#everReachable`] as read inside [`#enteredDead`]. ADDITIVE to [`#onEnteredDead`].
        private final Consumer<NodeId> onReachableDeath;
        private final Consumer<NodeId> onNeverReachableDeath;
        /// Join-grace-reap actuation sink — invoked from [`#enteredDead`] ONLY when the fresh DEAD
        /// edge was driven by [`JoinGraceExpiredNeverHealthy`] (the never-healthy reap, OBSERVED→DEAD
        /// by the state table). ADDITIVE to [`#onEnteredDead`], which fires for every DEAD path.
        private final Consumer<NodeId> onJoinGraceReaped;
        /// Never-joined-death sink — invoked from [`#enteredDead`] when the fresh DEAD edge belongs
        /// to a member that never reached MEMBER, the complement of the REMOVED delta below (#588).
        private final Consumer<NodeId> onNeverJoinedDeath;
        /// Departing-edge sink (seed-500 part 2) — invoked from [`#dispatch`] on the fresh edge
        /// INTO `Departing` (the same branch that arms the H2 departure timeout). Fires for the
        /// deliberate-departure ingresses only (`DrainRequested` / `SwimDeparted` /
        /// `DownHysteresisMet`); transport flaps never reach `Departing`. Wired to the DHT
        /// ring-prune; default no-op upstream.
        private final BiConsumer<NodeId, MembershipEvent> onEnteredDeparting;
        /// Departing-recovery sink (seed-500 part 2, symmetry fix) — invoked from [`#dispatch`] on
        /// the fresh DEPARTING→MEMBER recovery transition (a refuted silence or a withdrawn drain). Wired to the DHT ring
        /// RE-ADD; the symmetric counterpart to [`#onEnteredDeparting`]. Default no-op upstream.
        private final Consumer<NodeId> onDepartingRecovery;
        /// Reachability-latch sink (#1853) — invoked from [`#applyEvent`] on the one-way edge where
        /// [`#everReachable`] flips true, staged and run with the monitor released like every other sink.
        private final Consumer<NodeId> onReachabilityLatched;
        /// Wave-1 transition journal sink — receives one [`MembershipTransitionRecord`] per
        /// ACTUAL state change from [`#dispatch`]. Diagnostic-only (default no-op upstream).
        private final Consumer<MembershipTransitionRecord> transitionSink;
        /// Wave-4 membership-delta sink — receives one [`MembershipDeltaEdge`] per counted-set
        /// lifecycle edge from [`#dispatch`] (JOINED on first entry into MEMBER, REMOVED on a
        /// fresh DEAD edge of a previously-JOINED member). Cheap payload, fired under this
        /// monitor; the upstream listener must be non-blocking.
        private final Consumer<MembershipDeltaEdge> deltaSink;
        /// The manager's injected wall clock, read once when [`#everReachable`] latches.
        private final LongSupplier wallClockMs;
        /// Wall-clock stamp (ms) at which [`#everReachable`] first latched — the member's join instant
        /// for the drain-safety grace ([`MembershipFsm#memberAgeMs`], #1880); [`#NOT_REACHED`] until
        /// then. Written once, under the per-member monitor, by [`#latchReachable`]; volatile so the
        /// age read needs no monitor. Retained across DEAD/rejoin like the latch itself.
        private volatile long reachableSinceMs = NOT_REACHED;

        private static final long NOT_REACHED = -1L;

        /// Serialises one member's WHOLE logical transition — the state change AND the listener
        /// fan-out — without holding the per-member state monitor across the fan-out (#929).
        ///
        /// The state monitor is `this`, and it is what every projection acquires
        /// ([`#isStrictCoreMember`], [`#countsTowardEffective`], [`#notDead`], …). Publishing to a
        /// listener while holding it let `AetherNode`'s Member-boundary quorum re-feed — which
        /// walks `members` calling [`#isStrictCoreMember`] on EVERY member — hold one member's
        /// monitor while requesting all the others', in `ConcurrentHashMap` iteration order. Two of
        /// one node's event loops (SWIM `onSwimSuspect`, QUIC `onLivenessGone`) dispatching on two
        /// different members then wedged AB/BA. That order is a hash order, so no lock-ordering
        /// discipline can repair it; the nesting itself has to go.
        ///
        /// Holding this guard around [`#applyEvent`] plus the fan-out preserves BOTH properties the
        /// old `synchronized dispatch` gave: one member's transitions stay totally ordered, and a
        /// listener still observes that member in exactly the state its record names, because no
        /// other thread can advance the member until the fan-out returns. What it drops is the
        /// incidental blocking of READERS of this member's state — the deadlock's only edge.
        ///
        /// LOCK ORDER IS ALWAYS this guard, THEN the monitor. Never the reverse: every
        /// check-then-dispatch entry point ([`#promoteIfObserved`], [`#terminalizeIfStillDeparting`],
        /// [`#expireJoinGrace`], [`#evictIfStillConfirmedDead`]) takes the guard FIRST and reads
        /// state through a short `synchronized` accessor, rather than being `synchronized` itself.
        /// Their check-then-dispatch atomicity is preserved by the guard, since [`#dispatch`] is the
        /// only writer of `fsm` state and it requires the guard.
        ///
        /// **That lock order is true but it is NOT what earns the safety, and the distinction matters
        /// because the real invariant is the fragile one.** The fan-out still holds member X's guard
        /// while acquiring every OTHER member's monitor — that is exactly what
        /// `MembershipAssembly.derivedMemberCount` does. What makes that acyclic is that **the per-member
        /// monitor is a LEAF: nothing acquired under it acquires anything else.** [`#applyEvent`]
        /// reaches only the pure state table ([`MembershipState`] contains no `synchronized`), the
        /// timer arm/cancel helpers, and a list append.
        ///
        /// **The leaf property is therefore a precondition of this fix, not an incidental fact.** It
        /// can be broken from outside this class: the factories taking an explicit
        /// [`FsmObserver`] ([`MembershipFsm#membershipFsm`] overloads) run that observer INSIDE
        /// [`#applyEvent`], under the monitor. Production wires `FsmObserver.noop()`; an observer that
        /// touched another member — or anything that takes a lock — would reintroduce exactly the
        /// inversion this guard removes. Keep observers pure, or move them out of the monitor too.
        private final Object transitionGuard = new Object();
        private int healthyStreak = 0;
        private boolean swimFaultySeen = false;
        private boolean livenessGoneSeen = false;
        /// Wave-4 exactly-once JOINED/REMOVED pairing (the spec's tangential consideration):
        /// set on the JOINED edge (first entry into MEMBER), cleared when the REMOVED edge is
        /// emitted on death. A member whose `everJoined` is false emits NO delta on death (it
        /// never counted — OBSERVED→DEAD via join-grace expiry / drain-before-promotion); a
        /// fenced rejoin (DEAD→OBSERVED→MEMBER) re-fires JOINED because the flag was cleared.
        /// Mutated only under this monitor, like the co-confirmation flags.
        private boolean everJoined = false;
        /// Transport-connectivity flag for the join-grace reaper gate (gate RCA fix,
        /// 2026-06-11): flipped by the [`PeerConnected`] / [`PeerDisconnected`] events already
        /// dispatched into this FSM (the flag is bookkeeping ONLY — the state table's handling
        /// of those events is untouched; in particular the Suspect-state PeerConnected ignore,
        /// the ratified death-ward, stays as-is). Consulted at reaper fire time: a
        /// never-healthy member is reaped ONLY when this is `false` (true ghost = never
        /// SWIM-healthy AND no live transport connection — the co-confirmation pattern, same
        /// family as `swimFaultySeen ∧ livenessGoneSeen`). Transport may VETO a death; it
        /// never promotes anyone toward MEMBER. Mutated only under this monitor.
        private boolean transportConnected = false;
        /// LATCHING first-hand-reachability evidence (#557). Set by the two events that constitute
        /// direct evidence this node actually reached the member — a completed QUIC handshake
        /// ([`PeerConnected`]) or a SWIM ALIVE observation ([`SwimHealthy`]) — and NEVER cleared.
        ///
        /// Deliberately NOT set by [`UpHysteresisMet`], which [`MembershipFsm#seedMember`]
        /// dispatches directly from the CONFIGURED topology at wiring time with no observation
        /// behind it. That seed is why `coreCountedMembers()` reports the full core set before a
        /// single packet has moved, which made boot-time quorum a statement about configuration
        /// rather than about reachability.
        ///
        /// Latching (not live) on purpose: this gates FORMATION, not liveness. A live signal here
        /// would drop members out of the quorum numerator on any transient SUSPECT/flap and emit
        /// spurious PASSIVE edges — steady-state liveness is already owned by the counted-set
        /// projections and the SWIM health filter. Once observed, always observed; departure is
        /// handled by the member leaving [`#coreCountedMembers`] on death.
        private boolean everReachable = false;
        /// #3028 S3: highest incarnation a DEAD member's rejoin was refused at for quorum loss, and whether a re-offer is scheduled.
        /// Mutated only under the per-member monitor.
        private long refusedRejoin = 0L;
        private boolean rejoinReofferPending = false;
        private long lastDoubtAtMs = 0L;
        private MemberDescriptor descriptor = MemberDescriptor.UNKNOWN;
        /// Pending terminal-eviction backstop (#131 Model C). `Some(future)` while a co-confirmed-death
        /// backstop is armed and not yet fired/cancelled; `none()` otherwise. Held null-safe via
        /// [`Option`] and mutated only under the per-member monitor (consistent with the rest of this
        /// class). Cancelled on recovery ([`#clearConfirmedDeath`]) and on any fresh edge into DEAD
        /// ([`#dispatch`]).
        private Option<ScheduledFuture<?>> evictionBackstopHandle = Option.none();
        /// Pending DEPARTING timeout (H2, Wave 7). `Some(future)` while the member is in DEPARTING;
        /// armed on the fresh edge INTO `Departing`, restarted once by a drain ordered during a departure from
        /// silence and once by the drain's first acknowledgement, cancelled on any edge OUT of it (recovery or
        /// death via another path). The firing task re-checks the state under this monitor
        /// ([`#terminalizeIfStillDeparting`]) so a recovery racing the fired-but-not-yet-run task
        /// can never be killed. Mutated only under the per-member monitor.
        private Option<ScheduledFuture<?>> departureTimeoutHandle = Option.none();
        /// Number of the latest DEPARTING-timeout arming; a fired task of an earlier arming is void
        /// ([`#expireDeparture`]). Mutated only under the per-member monitor.
        private long departureArming = 0;
        /// Pending join-grace reaper (M10, Wave 7). Armed on tracking creation and on a fenced
        /// rejoin (DEAD→OBSERVED edge); cancelled on promotion to MEMBER and on death. The firing
        /// task dispatches [`JoinGraceExpiredNeverHealthy`], a state-table no-op everywhere but
        /// OBSERVED. Mutated only under the per-member monitor.
        private Option<ScheduledFuture<?>> joinGraceHandle = Option.none();
        /// Pending rejoin re-offer (#3028 S3, #3557). `Some(future)` from the re-offer's scheduling until the next one
        /// replaces it; cancelled by [`#retire`]. Mutated only under the per-member monitor.
        private Option<ScheduledFuture<?>> rejoinReofferHandle = Option.none();
        /// DEPARTING timeout window — the manager's [`MembershipFsm#departureTimeout`], captured at
        /// construction. Final → monitor-free read.
        private final TimeSpan departureTimeout;
        /// DEPARTING timeout window of an acknowledged drain, counted from its first acknowledgement: the manager's
        /// [`MembershipFsm#drainGrace`] plus [`#departureTimeout`]. Final → monitor-free read.
        private final TimeSpan acknowledgedDepartureTimeout;
        /// Join-grace window — the manager's [`MembershipFsm#joinGrace`], captured at construction.
        /// Final → monitor-free read.
        private final TimeSpan joinGrace;
        private final Predicate<NodeId> joinGraceReapEligibility;
        /// The owner's dispatch counts ([`MembershipFsm#activeDispatches`]); this tracking counts each dispatch it runs.
        private final Map<NodeId, Integer> activeDispatches;

        private MemberTracking(NodeId id,
                               Fsm<MembershipState, MembershipEvent> fsm,
                               Consumer<NodeId> onEnteredDead,
                               Consumer<NodeId> onReachableDeath,
                               Consumer<NodeId> onNeverReachableDeath,
                               Consumer<NodeId> onJoinGraceReaped,
                               Consumer<NodeId> onNeverJoinedDeath,
                               BiConsumer<NodeId, MembershipEvent> onEnteredDeparting,
                               Consumer<NodeId> onDepartingRecovery,
                               Consumer<MembershipTransitionRecord> transitionSink,
                               Consumer<MembershipDeltaEdge> deltaSink,
                               Consumer<NodeId> onReachabilityLatched,
                               LongSupplier wallClockMs,
                               TimeSpan departureTimeout,
                               TimeSpan acknowledgedDepartureTimeout,
                               TimeSpan joinGrace,
                               Predicate<NodeId> joinGraceReapEligibility,
                               BooleanSupplier onePlaneEviction,
                               Map<NodeId, Integer> activeDispatches) {
            this.activeDispatches = activeDispatches;
            this.onePlaneEviction = onePlaneEviction;
            this.id = id;
            this.fsm = fsm;
            this.onEnteredDead = onEnteredDead;
            this.onReachableDeath = onReachableDeath;
            this.onNeverReachableDeath = onNeverReachableDeath;
            this.onJoinGraceReaped = onJoinGraceReaped;
            this.onNeverJoinedDeath = onNeverJoinedDeath;
            this.onEnteredDeparting = onEnteredDeparting;
            this.onDepartingRecovery = onDepartingRecovery;
            this.transitionSink = transitionSink;
            this.deltaSink = deltaSink;
            this.onReachabilityLatched = onReachabilityLatched;
            this.wallClockMs = wallClockMs;
            this.departureTimeout = departureTimeout;
            this.acknowledgedDepartureTimeout = acknowledgedDepartureTimeout;
            this.joinGrace = joinGrace;
            this.joinGraceReapEligibility = joinGraceReapEligibility;
        }

        /// Age (ms) of the member at `nowMs`: time since first reachability evidence, or 0 while the
        /// member has not been reached (it has not joined). Monitor-free read.
        long reachableAgeMs(long nowMs) {
            var since = reachableSinceMs;

            return since == NOT_REACHED
                   ? 0L
                   : nowMs - since;
        }

        /// Run a MULTI-STEP driver operation with this member's [`#transitionGuard`] held (#929).
        /// The outer-class ingress drivers ([`MembershipFsm#faulty`], [`MembershipFsm#healthy`], …)
        /// are dispatch-plus-flag-mark-plus-co-confirmation sequences; before #929 each step took
        /// the per-member monitor SEPARATELY, so another thread could interleave between them.
        /// Wrapping them here makes each driver atomic against every other transition of the same
        /// member — strictly stronger than the pre-#929 behaviour, and what keeps
        /// [`#evictIfStillConfirmedDead`]'s check-march-clear sequence indivisible now that it
        /// holds the guard rather than the monitor. Reentrant: nested [`#dispatch`] calls re-enter
        /// the same guard on the same thread.
        private void inTransition(Runnable action) {
            synchronized (transitionGuard) {
                if (!retired) {
                    action.run();
                }
            }
        }

        /// Dispatch `event` to the FSM and, on a FRESH edge into DEAD (was not Dead before, is Dead
        /// after), fire the eviction hook exactly once. Centralized here so ALL DEAD paths (co-confirmed
        /// death, graceful departure, join-grace expiry) are covered uniformly without per-ingress
        /// scattering. Wave-1 Enrichment A: this same single chokepoint feeds the transition journal —
        /// when the dispatch produced an ACTUAL state change, one [`MembershipTransitionRecord`] is
        /// emitted (with the event type as cause and the post-dispatch incarnation/role) BEFORE the
        /// DEAD-edge side effects run, so the journal entry precedes the departure fan-out.
        ///
        /// Wave-4 membership-delta edges (cluster-topology-overhaul spec) fire from this same
        /// chokepoint:
        /// - JOINED on the member's FIRST entry into MEMBER (`!everJoined` + post-state MEMBER;
        ///   by FSM construction this is exactly the OBSERVED→MEMBER promotion — `Observed`
        ///   never moves to SUSPECT, and SUSPECT→MEMBER recovers an already-joined member, so
        ///   `everJoined` makes the JOINED edge exactly-once between REMOVALs).
        /// - REMOVED on the fresh DEAD edge, ONLY when `everJoined` (an OBSERVED→DEAD member
        ///   that never counted emits nothing — the spec's tangential consideration); the flag
        ///   is cleared so a fenced rejoin re-emits JOINED. Emitted AFTER `onEnteredDead`
        ///   (transport `departurePermanent` + node-wiring fan-out), mirroring the
        ///   pre-Wave-4 ordering where the link drop preceded the delta re-evaluation.
        ///
        /// Wave-7 edges fire from this same chokepoint:
        /// - H3 symmetric death-flag clearing: EVERY fresh entry into MEMBER (SwimHealthy recovery,
        ///   UpHysteresisMet recovery, H2 DEPARTING→MEMBER recovery) runs [`#clearConfirmedDeath`]
        ///   — a recovered member's next death needs FRESH co-confirmation evidence, never stale
        ///   `swimFaultySeen`/`livenessGoneSeen` flags — and cancels the join-grace reaper.
        /// - H2 DEPARTING timeout: armed on the fresh edge INTO `Departing`, restarted once when a drain is
        ///   ordered during a departure from silence (#4648), cancelled on any edge OUT of it.
        /// - M10 join-grace re-arm: a fenced rejoin (was DEAD, now OBSERVED) re-arms the reaper for
        ///   the new tenure; death cancels it.
        @Contract
        void dispatch(MembershipEvent event) {
            synchronized (transitionGuard) {
                if (!retired) {
                    dispatchCounted(event);
                }
            }
        }

        /// The dispatch under the guard, counted in the owner's [`#activeDispatches`] from before the state changes until every
        /// staged hook has run (#3858 round 2), so a reader of the count sees the DEAD edge in flight for its whole window.
        private void dispatchCounted(MembershipEvent event) {
            activeDispatches.merge(id, 1, Integer::sum);
            try {
                applyEvent(event).forEach(Runnable::run);
            } finally {
                activeDispatches.compute(id,
                                         (_, count) -> count == 1
                                                       ? null
                                                       : count - 1);
            }
        }

        /// State half of [`#dispatch`] (#929): mutate under the per-member monitor and STAGE the
        /// listener fan-out instead of running it, returning the staged calls in the exact order
        /// the pre-#929 inline code fired them (transition, JOINED delta, DEPARTING hook,
        /// DEPARTING-recovery hook, then the DEAD hooks). The caller runs them with the monitor
        /// released and the guard still held.
        ///
        /// Every branch's own bookkeeping — timer arm/cancel, death-flag clearing, `everJoined` —
        /// still runs HERE under the monitor, interleaved exactly as before. None of it touches
        /// `fsm.current()`, so hoisting the listener calls to the end is not observable to a
        /// listener: the state it reads is the same state it read before.
        private synchronized List<Runnable> applyEvent(MembershipEvent event) {
            var emissions = new ArrayList<Runnable>(4);

            trackTransportConnectivity(event);
            var wasReachable = everReachable;

            trackReachabilityEvidence(event);
            var wasDead = isDead();
            var wasDeparting = isDeparting();
            var wasUnordered = isDepartingUnordered();
            var wasAcknowledged = isDepartingAcknowledged();
            var from = stateName();

            fsm.dispatch(event);
            var to = stateName();

            if (!from.equals(to)) {
                var record = new MembershipTransitionRecord(id,
                                                            from,
                                                            to,
                                                            event.getClass().getSimpleName(),
                                                            incarnation(),
                                                            descriptor.role(),
                                                            System.currentTimeMillis());

                emissions.add(() -> transitionSink.accept(record));
            }

            if (!everJoined && hasKnownRole() && fsm.current() instanceof MembershipState.Member) {
                everJoined = true;
                var edge = new MembershipDeltaEdge(id, MembershipDeltaEdge.Kind.JOINED, incarnation(), descriptor.role());

                emissions.add(() -> deltaSink.accept(edge));
            }

            if (!from.equals(to) && fsm.current() instanceof MembershipState.Member) {
                enteredMember();
            }

            if (!wasDeparting && isDeparting()) {
                enteredDeparting(event, emissions);
            }

            if (wasUnordered && isDeparting() && !isDepartingUnordered()) {
                armDepartureTimeout(departureTimeout);
            }

            if (!wasAcknowledged && isDepartingAcknowledged()) {
                armDepartureTimeout(acknowledgedDepartureTimeout);
            }

            if (wasDeparting && !isDeparting()) {
                cancelDepartureTimeout();
            }

            if (wasDeparting && fsm.current() instanceof MembershipState.Member) {
                recoveredFromDeparting(emissions);
            }

            if (wasDead && fsm.current() instanceof MembershipState.Observed) {
                armJoinGrace();
            }

            if (!wasDead && isDead()) {
                enteredDead(event, isDrainedDead(), emissions);
            }

            if (!wasReachable && everReachable) {
                emissions.add(() -> onReachabilityLatched.accept(id));
            }

            return emissions;
        }

        /// Track per-member transport connectivity off the transport events flowing through this
        /// chokepoint (gate RCA fix, 2026-06-11). Pure bookkeeping for the join-grace reaper
        /// gate — no FSM state is touched here; the state table handles the same events
        /// independently (and unchanged). [`LivenessGone`] clears the flag too: production
        /// (AetherNode `nttDisconnectTap`) routes the QUIC link-drop tap into the FSM as
        /// `LivenessGone` (not `PeerDisconnected`), so without it a disconnected ghost would
        /// hold a stale `true` and defer its reap forever.
        private void trackTransportConnectivity(MembershipEvent event) {
            switch (event) {
                case PeerConnected _ -> transportConnected = true;
                case PeerDisconnected _, LivenessGone _ -> transportConnected = false;
                default -> {}
            }
        }

        /// Latch [`#everReachable`] on positive reachability evidence (#557). Governor evidence is
        /// restricted to worker descriptors; it cannot contribute to core formation. Kept separate from
        /// [`#trackTransportConnectivity`] because the two have opposite lifetimes: that flag is a
        /// LIVE transport state that clears on disconnect, this one is a ONE-WAY formation latch.
        /// Folding them together is the mistake that would reintroduce quorum flap.
        private void trackReachabilityEvidence(MembershipEvent event) {
            switch (event) {
                case PeerConnected _, SwimHealthy _, MembershipEvent.GovernorHealthy _, MembershipEvent.WorkerAdmissionHealthy _ -> latchReachable();
                default -> {}
            }
        }

        /// Latch [`#everReachable`] and stamp the join instant, once. Runs under the per-member monitor.
        @Contract
        private void latchReachable() {
            if (!everReachable) {
                everReachable = true;
                reachableSinceMs = wallClockMs.getAsLong();
            }
        }

        /// Whether first-hand reachability evidence was ever observed for this member — see
        /// [`#everReachable`]. Read by [`MembershipFsm#coreObservedMembers`].
        synchronized boolean everReachable() {
            return everReachable;
        }

        /// H3 (Wave 7) — symmetric death-flag clearing on EVERY fresh entry into MEMBER: clears
        /// `swimFaultySeen`/`livenessGoneSeen`, cancels the #131 backstop, and cancels the
        /// join-grace reaper (the member reached MEMBER — the reaper's premise is gone). Covers
        /// all recovery paths uniformly (SwimHealthy, UpHysteresisMet, DEPARTING→MEMBER) so no
        /// stale single-plane flag can co-confirm with a later fresh one.
        private synchronized void enteredMember() {
            clearConfirmedDeath();
            cancelJoinGrace();
        }

        /// Fresh-edge-into-DEPARTING fan-out (seed-500 part 2): arm the H2 departure timeout, then
        /// fire the manager's departing hook once with the triggering event, the cause of the
        /// departure. Reached only via the deliberate-departure transitions
        /// (`DrainRequested` / `SwimDeparted` / `DownHysteresisMet`) — the transport-doubt flaps
        /// never reach DEPARTING in the [`MembershipState`] table — so this can never storm per
        /// QUIC flap. A ring prune it actuates is idempotent with the later DEAD-edge prune.
        private synchronized void enteredDeparting(MembershipEvent triggeringEvent, List<Runnable> emissions) {
            armDepartureTimeout(departureTimeout);
            emissions.add(() -> onEnteredDeparting.accept(id, triggeringEvent));
        }

        /// Fresh DEPARTING→MEMBER recovery fan-out (seed-500 part 2, symmetry fix): fire the
        /// manager's recovery hook once so the DHT ring re-adds this member, undoing the
        /// [`#enteredDeparting`] prune. Reached via a refuted silence or a withdrawn drain
        /// ([`MembershipState.Departing`]).
        /// The departure-timeout cancellation is already done by the `wasDeparting && !isDeparting`
        /// branch in [`#dispatch`]; this branch is scoped to the MEMBER recovery target ONLY (the
        /// DEPARTING→DEAD timeout exit does not match), so it never re-adds a dying node. Idempotent
        /// with the normal `onNodeJoined` ring-add (`ConsistentHashRing.addNode` no-ops a present node).
        private void recoveredFromDeparting(List<Runnable> emissions) {
            emissions.add(() -> onDepartingRecovery.accept(id));
        }

        /// Fresh-edge-into-DEAD fan-out: cancel both pending timers, fire the manager's death hook
        /// once, fire the join-grace-reap actuation hook IFF this DEAD edge was driven by
        /// [`JoinGraceExpiredNeverHealthy`] (the never-healthy reap — by the state table this edge
        /// fires only from OBSERVED, so the event check uniquely identifies it; the other DEAD paths
        /// — graceful `SwimDeparted`, co-confirmed eviction, DEPARTING timeout — do NOT fire it), and
        /// emit the REMOVED delta for a previously-JOINED member (clearing `everJoined` so a fenced
        /// rejoin re-emits JOINED). `commanded` (#3374) says the member died in the DEPARTING tenure of a drain it had
        /// acknowledged ([`MembershipState.Dead#drained`]); a member that recovered and then died was not drained.
        private synchronized void enteredDead(MembershipEvent triggeringEvent,
                                              boolean commanded,
                                              List<Runnable> emissions) {
            cancelEvictionBackstop();
            cancelJoinGrace();
            emissions.add(() -> onEnteredDead.accept(id));
            // #1835: the latch is read HERE, under this monitor, and carried into the emission. The
            // tracking entry is KEPT on DEAD (`trackingFor` re-arms it in place) and is removed only by
            // `setTrackingEligibility`, which may retire it before the emission runs, so the verdict must
            // not be re-queried afterwards.
            emissions.add(everReachable
                          ? () -> onReachableDeath.accept(id)
                          : () -> onNeverReachableDeath.accept(id));
            if (triggeringEvent instanceof JoinGraceExpiredNeverHealthy) {
                emissions.add(() -> onJoinGraceReaped.accept(id));
            }

            if (everJoined) {
                everJoined = false;
                var edge = new MembershipDeltaEdge(id,
                                                   MembershipDeltaEdge.Kind.REMOVED,
                                                   incarnation(),
                                                   descriptor.role(),
                                                   commanded);

                emissions.add(() -> deltaSink.accept(edge));

                return;
            }
            // #588: a member that never JOINED still entered both cluster-status rosters — they admit
            // on the SWIM discovery edge, not on promotion — so its death needs its own prune. The
            // delta contract is deliberately untouched: no REMOVED edge is emitted here (it would have
            // no JOINED to pair with and the projector drops an unannounced removal anyway).
            emissions.add(() -> onNeverJoinedDeath.accept(id));
        }

        /// The life this member's Dead state ended at, or none when it is not DEAD: one read of the one state object under this monitor (#3413 G45).
        synchronized Option<Long> deadLife() {
            return fsm.current() instanceof MembershipState.Dead dead
                   ? Option.some(dead.terminalIncarnation())
                   : Option.none();
        }

        private synchronized boolean isDead() {
            return fsm.current() instanceof MembershipState.Dead;
        }

        /// #3028 S3: records `incarnation` as a rejoin refused for quorum loss when this member is DEAD, `incarnation`
        /// exceeds the incarnation it died at. The report is not re-read here: the DEAD refusal of a newer incarnation is for quorum loss
        /// alone, and a second read could see the report cleared and leave the refusal permanent (v3107a F1). Schedules
        /// `reoffer` after [`MembershipFsm#REJOIN_REOFFER`] when none is pending yet, so at most one re-offer timer exists
        /// per member, and retains its handle so [`#retire`] can cancel it.
        ///
        /// #3557: the retired check and the handle store are one monitor section. [`#retire`] raises the flag before its
        /// cancel takes this monitor, so a re-offer is either refused here or stored before that cancel runs; no
        /// interleaving leaves a re-offer scheduled on a retired tracking.
        @Contract
        synchronized void armRejoinReoffer(long incarnation, Runnable reoffer) {
            if (retired || !(fsm.current() instanceof MembershipState.Dead dead) || dead.drained() || incarnation <= dead.terminalIncarnation()) {
                return;
            }

            refusedRejoin = Math.max(refusedRejoin, incarnation);
            if (!rejoinReofferPending) {
                rejoinReofferPending = true;
                rejoinReofferHandle = Option.some(SharedScheduler.schedule(reoffer, REJOIN_REOFFER));
            }
        }

        /// #3028 S3: the pending re-offer fires. Returns the refused incarnation to re-feed, or empty when the member
        /// left DEAD meanwhile (a rejoin through another path needs no re-offer).
        synchronized Option<Long> takeRefusedRejoin() {
            rejoinReofferPending = false;
            rejoinReofferHandle = Option.none();

            return isDead()
                   ? Option.some(refusedRejoin)
                   : Option.none();
        }

        /// Armed timers of this member (#3557): the held handles whose future has neither fired nor been cancelled.
        synchronized int pendingTimers() {
            return (int) heldTimerFutures().stream()
                                         .filter(future -> !future.isDone())
                                         .count();
        }

        /// Futures of this member's held timer handles (#3557): the eviction backstop, the DEPARTING timeout, the join
        /// grace and the rejoin re-offer, whichever is held. The one enumeration of the handles, so [`#pendingTimers`]
        /// and [`MembershipFsm#heldTimerFutures`] cannot disagree about which timers exist.
        synchronized List<ScheduledFuture<?>> heldTimerFutures() {
            return Stream.of(evictionBackstopHandle, departureTimeoutHandle, joinGraceHandle, rejoinReofferHandle)
                         .flatMap(Option::stream)
                         .toList();
        }

        /// What the three handle-held timer tasks run when they fire (#3557 test seam, see [`MembershipFsm#runDequeuedTimerTasks`]).
        @Contract
        void runTimerTasks() {
            expireJoinGrace();
            terminalizeIfStillDeparting();
            evictIfStillConfirmedDead();
        }

        /// Cancel the pending rejoin re-offer if scheduled, and clear the handle. Idempotent; called by [`#retire`].
        private synchronized void cancelRejoinReoffer() {
            rejoinReofferHandle.onPresent(future -> future.cancel(false));
            rejoinReofferHandle = Option.none();
        }

        /// An acknowledged drain ran to its end (#4648): the member had stopped taking work before it left (#3374).
        private synchronized boolean isDrainedDead() {
            return fsm.current() instanceof MembershipState.Dead dead && dead.drained();
        }

        private synchronized boolean isDeparting() {
            return fsm.current() instanceof MembershipState.Departing;
        }

        private synchronized boolean isDepartingUnordered() {
            return fsm.current() instanceof MembershipState.Departing departing && departing.departure() == MembershipState.Departure.UNORDERED;
        }

        private synchronized boolean isDepartingAcknowledged() {
            return fsm.current() instanceof MembershipState.Departing departing && departing.departure() == MembershipState.Departure.ACKNOWLEDGED;
        }

        /// Seed-promotion guard: dispatch [`UpHysteresisMet`] (OBSERVED→MEMBER) only when the FSM is
        /// still in OBSERVED. An id already past OBSERVED (MEMBER / SUSPECT / DEPARTING / DEAD) is left
        /// untouched, so the live-snapshot seed never resurrects a dead/suspect node. Guard + dispatch
        /// are atomic under the per-member monitor. Routes through the central [`#dispatch`]
        /// chokepoint (NOT the raw `fsm.dispatch`) so a seed promotion feeds the Wave-1 journal
        /// and fires the Wave-4 JOINED delta edge exactly like a SWIM-driven promotion — without
        /// this, boot-seeded members would never be baselined by the [`MembershipDeltaProjector`]
        /// and their deaths would emit no `NodeRemoved` (the #245 gap, re-opened for original
        /// cores). Guard + dispatch are atomic under [`#transitionGuard`] (#929): [`#dispatch`] is
        /// the only writer of `fsm` state and it requires that guard, so no transition can slip
        /// between the OBSERVED check and the promotion.
        @Contract
        void promoteIfObserved() {
            synchronized (transitionGuard) {
                if (isObserved()) {
                    dispatch(new UpHysteresisMet());
                }
            }
        }

        private synchronized boolean isObserved() {
            return fsm.current() instanceof MembershipState.Observed;
        }

        synchronized boolean bumpHealthyStreakReachedThreshold() {
            healthyStreak++;

            return healthyStreak >= UP_HYSTERESIS;
        }

        @Contract
        synchronized void resetHealthyStreak() {
            healthyStreak = 0;
        }

        /// Stamp the wall-clock time (ms) of the latest fresh doubt that drives / keeps this member in
        /// SUSPECT. Every fresh doubt re-stamps (matching the legacy `observedAt` semantics), so the
        /// quiesce SUSPECTED hint ages out only after `suspectHintTtlMs` of NO new doubt.
        @Contract
        synchronized void stampDoubt(long nowMs) {
            lastDoubtAtMs = nowMs;
        }

        @Contract
        synchronized void markSwimFaulty() {
            swimFaultySeen = true;
        }

        @Contract
        synchronized void markLivenessGone() {
            livenessGoneSeen = true;
        }

        /// Monotonic nanos of the LATEST death signal of the current episode (nanoTime has an arbitrary origin and may be
        /// negative, so "armed" is a separate flag). Cleared with the flags.
        private final BooleanSupplier onePlaneEviction;
        private long deathSignalAtNanos;
        private boolean deathSignalArmed;

        /// The LATEST death signal wins: evidence is compared against the most recent signal, so a report observed
        /// between an early link drop and a later SWIM-FAULTY (the worker died in between) cannot veto the death.
        /// `nowNanos` is the node's MONOTONIC time (see [MembershipFsm#monotonicNanos]).
        @Contract
        synchronized void noteDeathSignal(long nowNanos) {
            deathSignalAtNanos = nowNanos;
            deathSignalArmed = true;
        }

        /// True when a death signal is armed and the proposed evidence instant is not newer than it.
        synchronized boolean deathSignalNotOlderThan(long evidenceAtNanos) {
            return deathSignalArmed && evidenceAtNanos - deathSignalAtNanos <= 0;
        }

        /// A re-established link vetoes the TRANSPORT plane of a death (the drain path's rule): the signal was a
        /// drop, and the link is back. SWIM-FAULTY is untouched.
        @Contract
        synchronized void clearTransportDeath() {
            livenessGoneSeen = false;
            if (!swimFaultySeen) {
                deathSignalArmed = false;
                cancelEvictionBackstop();
            }
        }

        /// Death is co-confirmed by two planes: SWIM-FAULTY and liveness-gone (the QUIC disconnect tap). For a core
        /// BOTH exist (every other core dials and probes it) and both are required.
        ///
        /// A worker or spot is observed differently per node (#1717): a core holds the worker's QUIC link and probes
        /// it through SWIM, but a worker killed young shows only one plane (SWIM never probed it, or the link
        /// dropped first), and requiring both left a killed worker SUSPECT forever: no DEAD edge, so no REMOVED
        /// delta, no worker leave, and its directive, roster entry and #731 footprint persisted. On a node that
        /// [`#onePlaneWorkerEviction`] allows (a core), EITHER plane for an EXPLICIT non-core role arms the eviction
        /// backstop; the window is the veto: governor / admission / SWIM-healthy evidence NEWER than the latest
        /// death signal, or a re-established link, cancels it. A worker observer does not have those evidence
        /// sources for its peer workers, so there both planes stay required. An unknown or blank role is never
        /// relaxed.
        ///
        /// Residual (v-2006, round 2): the evidence sources that veto a single signal exist only where a governor report
        /// or worker admission reaches the node. A NON-LEADER core has no admission source (it runs on the leader) and, for
        /// a worker not assigned to a community, no governor report, so it can still declare an UNASSIGNED worker DEAD after
        /// a one-sided partition longer than the backstop window. [unverified: not reproduced on a live cluster; read from
        /// the wiring]
        synchronized boolean coConfirmedDead() {
            return isNonCoreMember() && onePlaneEviction.getAsBoolean()
                   ? swimFaultySeen || livenessGoneSeen
                   : swimFaultySeen && livenessGoneSeen;
        }

        private boolean isNonCoreMember() {
            return ! descriptor.isCore() && ("worker".equalsIgnoreCase(descriptor.role()) || "spot".equalsIgnoreCase(descriptor.role()));
        }

        @Contract
        synchronized void clearConfirmedDeath() {
            swimFaultySeen = false;
            livenessGoneSeen = false;
            deathSignalArmed = false;
            cancelEvictionBackstop();
        }

        /// Arm the terminal-eviction backstop (#131 Model C). IDEMPOTENT: if a backstop is already
        /// armed and not yet fired, this is a no-op — so re-entry on every SwimFaulty/livenessGone
        /// while co-confirmed never re-schedules. Otherwise schedules `terminalAction` after `window`
        /// via [`SharedScheduler#schedule`] and retains the handle for later cancellation. Guarded by
        /// the per-member monitor, consistent with the rest of this class.
        @Contract
        synchronized void armEvictionBackstop(Runnable terminalAction, TimeSpan window) {
            if (evictionBackstopHandle.filter(future -> !future.isDone()).isPresent()) {
                return;
            }

            if (!retired) {
                evictionBackstopHandle = Option.some(SharedScheduler.schedule(terminalAction, window));
            }
        }

        /// Cancel the pending terminal-eviction backstop (#131 Model C) if armed, and clear the handle.
        /// Idempotent — a no-op when no backstop is armed, and harmless when the timer has already
        /// fired (cancelling a completed future is a no-op). Called on recovery
        /// ([`#clearConfirmedDeath`]) and on any fresh edge into DEAD ([`#dispatch`]) so a terminal
        /// reached via another path (graceful `SwimDeparted`, join-grace expiry) never leaks a pending
        /// backstop.
        @Contract
        synchronized void cancelEvictionBackstop() {
            evictionBackstopHandle.onPresent(future -> future.cancel(false));
            evictionBackstopHandle = Option.none();
        }

        /// Arm the DEPARTING timeout (H2, Wave 7): after `window` of remaining in
        /// DEPARTING the member terminalizes to DEAD via a delayed `Stopped` — a drainer that went
        /// silent must not wedge in DEPARTING forever (the pre-Wave-7 inescapable trap). Replaces
        /// the handle of an earlier arming. Armed by [`#dispatch`] with [`#departureTimeout`] on the fresh edge into
        /// DEPARTING, and once more when a drain is ordered during a departure from silence (#4648): the target gets the
        /// whole window to acknowledge. A repeated order does not extend it. The first acknowledgement of a drain arms it
        /// with [`#acknowledgedDepartureTimeout`] (#4457): the node drains from then on for at most its grace and may answer
        /// and push until then. A repeated acknowledgement does not extend it, or a node that never halts would never expire.
        private synchronized void armDepartureTimeout(TimeSpan window) {
            cancelDepartureTimeout();
            if (!retired) {
                var arming = ++departureArming;

                departureTimeoutHandle = Option.some(SharedScheduler.schedule(() -> expireDeparture(arming), window));
            }
        }

        /// The DEPARTING timeout of `arming` fired. A task that was already waiting for the transition guard when the
        /// acknowledgement re-armed the timeout cannot be cancelled; its arming is no longer the latest, so it does nothing.
        private void expireDeparture(long arming) {
            synchronized (transitionGuard) {
                if (isLatestDepartureArming(arming)) {
                    terminalizeIfStillDeparting();
                }
            }
        }

        private synchronized boolean isLatestDepartureArming(long arming) {
            return arming == departureArming;
        }

        /// Cancel the pending DEPARTING timeout if armed, and clear the handle. Idempotent; called
        /// on every edge OUT of DEPARTING (H2 recovery to MEMBER, or death via another path).
        private synchronized void cancelDepartureTimeout() {
            departureTimeoutHandle.onPresent(future -> future.cancel(false));
            departureTimeoutHandle = Option.none();
        }

        /// DEPARTING timeout firing under the per-member transition guard (H2, #929): terminalize
        /// ONLY if the member is STILL in DEPARTING. A recovery between timer-fire and guard-acquire has
        /// already moved the FSM to MEMBER (and cancelled the handle), so the re-check no-ops —
        /// closing the `cancel(false)`-cannot-stop-a-running-task race; without it the delayed
        /// `Stopped` would kill a recovered MEMBER. The `Stopped` dispatch routes through the
        /// central chokepoint, so the resulting DEAD edge journals, fires the death hook, and
        /// emits the REMOVED delta exactly like any other death.
        ///
        /// #1054: the firing first re-validates a drain-initiated departure. The DRAIN reaches the
        /// target only on the issuer's next ping, so a delayed or lost delivery leaves a live, serving
        /// target in DEPARTING here. When [`#isWithdrawableDrain`] holds — the target never acknowledged
        /// this episode's DRAIN and no death evidence arrived — the firing dispatches
        /// `DrainUnacknowledged` instead, which withdraws the member to MEMBER: no DEAD edge, no REMOVED
        /// delta, so no `NodeRemoved` and no container reap. An ACKNOWLEDGED drain terminalizes here
        /// whether or not the target still pongs: the acknowledgement is latched, never re-read, so a
        /// drainee that halted after acknowledging still dies at expiry, which its first acknowledgement moved past
        /// the end of its drain grace (#4457). A drain delivered after a
        /// withdrawal still ends in exactly one death, through SWIM's FAULTY edge.
        private void terminalizeIfStillDeparting() {
            synchronized (transitionGuard) {
                if (retired || !isDeparting()) {
                    return;
                }

                if (isWithdrawableDrain()) {
                    log.warn("DEPARTING timeout for {}: DRAIN never acknowledged and no death evidence — withdrawing the drain, member returns to MEMBER (window={})",
                             id,
                             departureTimeout);
                    dispatch(new DrainUnacknowledged());

                    return;
                }

                dispatch(new Stopped());
            }
        }

        /// The withdrawal predicate (#1054), all reads under ONE monitor acquisition: this DEPARTING
        /// tenure was ordered and its DRAIN never acknowledged ([`MembershipState.Departure#ORDERED`]), the
        /// member had joined or was seen alive since the order (a member never seen alive is
        /// never withdrawn INTO the counted set), and no death evidence arrived. Death evidence is
        /// SWIM-FAULTY, or a liveness loss the transport has not since contradicted: transport may VETO
        /// a death with a re-established link, exactly as in [`#joinGraceReapDeferred`], and never
        /// supplies life. A `SwimHealthy` clears the evidence seen before it in every state (#4648).
        private synchronized boolean isWithdrawableDrain() {
            return fsm.current() instanceof MembershipState.Departing departing
                   && departing.departure() == MembershipState.Departure.ORDERED
                   && (everJoined || departing.ctx()
                                              .aliveSinceOrder())
                   && !swimFaultySeen
                   && (!livenessGoneSeen || transportConnected);
        }

        /// Arm the join-grace reaper (M10, Wave 7): after [`#joinGrace`] the member is reaped
        /// OBSERVED→DEAD via [`JoinGraceExpiredNeverHealthy`] unless it reached MEMBER first (the
        /// dispatch is a state-table no-op everywhere but OBSERVED, and promotion/death cancel the
        /// handle). Armed on tracking creation and re-armed on a fenced rejoin.
        @Contract
        synchronized void armJoinGrace() {
            cancelJoinGrace();
            if (!retired) {
                joinGraceHandle = Option.some(SharedScheduler.schedule(this::expireJoinGrace, joinGrace));
            }
        }

        /// Cancel the pending join-grace reaper if armed, and clear the handle. Idempotent; called
        /// on every fresh entry into MEMBER and into DEAD.
        private synchronized void cancelJoinGrace() {
            joinGraceHandle.onPresent(future -> future.cancel(false));
            joinGraceHandle = Option.none();
        }

        /// Join-grace firing under the per-member transition guard (M10 + gate RCA fix, 2026-06-11;
        /// guard rather than monitor since #929):
        /// reap ONLY if the member is never-healthy (still OBSERVED) AND `transportConnected ==
        /// false` — a true ghost is co-confirmed by BOTH planes (never SWIM-healthy AND no live
        /// transport connection). A still-OBSERVED member with a LIVE transport connection is a
        /// busy-but-alive joiner (boot deploy-storm starving its first probe-ack): the reaper
        /// DEFERS — logs the deferral and RE-ARMS the timer for the same window — so the joiner
        /// either turns healthy (entry into MEMBER cancels the handle) or disconnects (the next
        /// firing reaps). When it does reap, the dispatch routes through the central chokepoint
        /// with the unchanged `JoinGraceExpiredNeverHealthy` journal cause; the state table
        /// confines the transition to OBSERVED→DEAD, so a racing promotion can never be killed
        /// by a fired-but-not-yet-run reaper.
        private void expireJoinGrace() {
            synchronized (transitionGuard) {
                if (retired || !joinGraceReapEligibility.test(id)) {
                    return;
                }

                if (joinGraceReapDeferred()) {
                    log.info("Join-grace reaper DEFERRED for {}: never-healthy but transport connection is LIVE — re-arming (window={})",
                             id,
                             joinGrace);
                    armJoinGrace();

                    return;
                }

                dispatch(new JoinGraceExpiredNeverHealthy());
            }
        }

        /// The reaper's deferral predicate, both reads under ONE monitor acquisition: never-healthy
        /// (still OBSERVED) but a LIVE transport connection contradicting the ghost verdict.
        private synchronized boolean joinGraceReapDeferred() {
            return transportConnected && fsm.current() instanceof MembershipState.Observed;
        }

        /// Backstop firing under the per-member transition guard (#131 Model C; guard rather than
        /// monitor since #929, and the co-confirmation drivers take the same guard via
        /// [`#inTransition`], so the whole check-march-clear sequence stays atomic against them):
        /// terminal-evict ONLY if the
        /// member is STILL co-confirmed dead. A `SwimHealthy` recovery between timer-fire and
        /// guard-acquire runs `clearConfirmedDeath` (flags false + cancel), so `coConfirmedDead()` is
        /// false here and we no-op — closing the `cancel(false)`-cannot-stop-a-running-task race. When
        /// it does proceed, the terminal march (Suspect→Departing→Dead via `DownHysteresisMet` then
        /// `Stopped`) runs through `dispatch` (already synchronized/reentrant on this monitor); the
        /// fresh-edge-into-DEAD branch there cancels the now-fired handle and fires `onEnteredDead`
        /// exactly once.
        @Contract
        void evictIfStillConfirmedDead() {
            synchronized (transitionGuard) {
                if (retired || !coConfirmedDead()) {
                    return;
                }

                dispatch(new DownHysteresisMet());
                dispatch(new Stopped());
                clearConfirmedDeath();
            }
        }

        /// Guarded upsert of the network descriptor from a NodeInfo observation. Orthogonal to the
        /// lifecycle FSM — never touches the FSM state.
        ///
        /// Per-field downgrade guard: a descriptor update never ERASES previously-known information.
        /// A KNOWN non-empty address is retained when the update carries none, and a KNOWN non-blank
        /// role / source is retained when the update carries a blank one (Wave 2 worker accounting /
        /// audit M9: a label-less observation — e.g. a gossip-rebuilt peer NodeInfo — must not wipe a
        /// member's self-asserted role to blank, silently re-classifying a worker as core). A
        /// known role/source is immutable for this instance; a later observation cannot re-label it.
        /// For the address, a degraded-but-present hostname is handled by dial-time re-resolution
        /// (transport Step 1); the hazard the address guard closes is a null/empty ERASE that would
        /// silently drop the member out of `desiredConnections` (which skips address-unknown
        /// members), wedging it in a never-dialed state.
        @Contract
        void updateDescriptor(MemberDescriptor next) {
            synchronized (transitionGuard) {
                if (!retired) {
                    mergeDescriptorAndJoin(next).onPresent(deltaSink::accept);
                }
            }
        }

        private synchronized Option<MembershipDeltaEdge> mergeDescriptorAndJoin(MemberDescriptor next) {
            descriptor = mergedDescriptor(descriptor, next);
            if (!everJoined && hasKnownRole() && fsm.current() instanceof MembershipState.Member) {
                everJoined = true;

                return Option.some(new MembershipDeltaEdge(id,
                                                           MembershipDeltaEdge.Kind.JOINED,
                                                           incarnation(),
                                                           descriptor.role()));
            }

            return Option.none();
        }

        private boolean hasKnownRole() {
            return descriptor.isCore() || "worker".equalsIgnoreCase(descriptor.role()) || "spot".equalsIgnoreCase(descriptor.role());
        }

        /// Per-field downgrade-guard merge: each field takes `next` when it carries information
        /// for an address; role/source accept only their first non-blank value.
        private static MemberDescriptor mergedDescriptor(MemberDescriptor prev, MemberDescriptor next) {
            return new MemberDescriptor(next.address().isEmpty()
                                        ? prev.address()
                                        : next.address(),
                                        prev.role().isBlank()
                                        ? next.role()
                                        : prev.role(),
                                        prev.source().isBlank()
                                        ? next.source()
                                        : prev.source(),
                                        prev.version().isBlank()
                                        ? next.version()
                                        : prev.version());
        }

        /// The stored last-wins descriptor (address + role + source). Retained across DEAD so a dead
        /// node's `source` stays queryable for same-source replacement provisioning.
        synchronized MemberDescriptor descriptor() {
            return descriptor;
        }

        synchronized boolean countsTowardEffective() {
            return fsm.current()
                      .countsTowardEffective();
        }

        /// Whether this member is still in the lifecycle (NOT terminally DEAD): true for
        /// OBSERVED / MEMBER / SUSPECT / DEPARTING, false only for DEAD. Used by
        /// [`#broadcastEligibleMembers`] — consensus must keep reaching joining/suspected
        /// peers, only a co-confirmed-DEAD zombie is excluded.
        synchronized boolean notDead() {
            return ! isDead();
        }

        /// Whether this member may receive a NEW DHT replica read: it is in the lifecycle (NOT DEAD)
        /// AND has NOT been commanded to drain (NOT DEPARTING). Used by
        /// [`#dhtRoutableMembers`] — a DEPARTING node is about to halt, so it must drop out of the
        /// DHT routing view immediately at the drain edge, before SWIM ages it out. Single monitor
        /// acquisition pairs the two state reads atomically.
        synchronized boolean routableForNewOp() {
            return ! isDead() && !isDeparting();
        }

        /// Whether this member belongs in the core dial-set: it currently counts (MEMBER + SUSPECT)
        /// AND its descriptor role is not the explicit literal `worker` (unknown role = included).
        synchronized boolean isCoreCountedMember() {
            return countsTowardEffective() && descriptor.isCore();
        }

        /// Whether this member counts (MEMBER + SUSPECT) AND its descriptor role is `worker` or `spot`.
        synchronized boolean isWorkerCountedMember() {
            return countsTowardEffective() && descriptor.isWorker();
        }

        /// Strict quorum-numerator predicate ([`MembershipFsm#strictCoreMemberCount`], Wave 2 /
        /// W1): current state is exactly MEMBER (SUSPECT excluded) AND the descriptor role is
        /// core (unknown role = included). Single monitor acquisition pairs the state read with
        /// the role read atomically.
        synchronized boolean isStrictCoreMember() {
            return fsm.current() instanceof MembershipState.Member && descriptor.isCore();
        }

        /// The [`PeerTarget`] for this member iff its descriptor has a known address; empty otherwise
        /// (the dial-set skips address-unknown members until a NodeInfo observation lands).
        synchronized Option<NodeAddress> address() {
            return descriptor.address();
        }

        Option<PeerTarget> peerTarget(NodeId memberId) {
            return address().map(addr -> PeerTarget.peerTarget(memberId, addr));
        }

        /// Atomic dial-target read for [`#desiredConnections`]: under ONE monitor acquisition, returns
        /// `Some(PeerTarget(id, addr))` iff this member currently counts toward effective (MEMBER +
        /// SUSPECT) AND its descriptor role is core (non-explicit-worker) AND its descriptor has a known
        /// address; `none()` otherwise. Folding the is-core decision and the address read into a single
        /// `synchronized` method closes the window where a concurrent tap thread could mutate the
        /// descriptor / FSM state between two separate acquisitions and pair a stale is-core decision with
        /// a newer/inconsistent address.
        synchronized Option<PeerTarget> coreDialTarget(NodeId memberId) {
            return isCoreCountedMember()
                   ? descriptor.address()
                               .map(addr -> PeerTarget.peerTarget(memberId, addr))
                   : Option.none();
        }

        synchronized String stateName() {
            return fsm.current()
                      .getClass()
                      .getSimpleName();
        }

        /// Wave-1 diagnostic read: this member's SWIM-incarnation high-water mark
        /// ([`MembershipContext#lastSeenIncarnation`], reachable through the current state's
        /// shared context). Pure read under the per-member monitor.
        synchronized long incarnation() {
            return fsm.current()
                      .ctx()
                      .lastSeenIncarnation();
        }

        /// Why process evidence carrying `bootToken` is refused, or empty when it is admitted (the
        /// first token is recorded). Refused evidence must not retract death confirmation or advance
        /// hysteresis.
        synchronized Option<String> processEvidenceRefusal(long bootToken) {
            if (isDead() || isDeparting()) {
                return Option.some("identity is " + stateName()
                                  + " (terminal removal: a new process needs a fresh NodeId)");
            }

            var context = fsm.current().ctx();

            return context.acceptBootToken(bootToken)
                   ? Option.none()
                   : Option.some("boot token " + bootToken
                                + " differs from this identity's process token " + context.bootToken());
        }

        /// FSM-state → quiescence health-hint projection. DEAD → FAULTY (unconditional); SUSPECT →
        /// SUSPECTED ONLY while the last doubt is within `ttlMs` (`nowMs - lastDoubtAtMs <= ttlMs`),
        /// else `none()` — the stale one-shot doubt has decayed to healthy (#68 parity with the
        /// legacy `SwimHintsRegistry#currentTtlFiltered`; the member STAYS in FSM SUSPECT and in
        /// `countedMembers`, only this quiesce HINT decays). Every other state is
        /// healthy-by-construction and yields `none()` (the projector defaults an absent entry to
        /// HEALTHY). Pure read of the current FSM state under the per-member monitor.
        synchronized Option<HealthHint> healthHint(long nowMs, long ttlMs) {
            return switch (fsm.current()) {
                case MembershipState.Dead _ -> Option.some(HealthHint.FAULTY);
                case MembershipState.Suspect _ -> suspectHint(nowMs, ttlMs);
                case MembershipState.Observed _, MembershipState.Member _, MembershipState.Departing _ -> Option.none();
            };
        }

        /// Quiescence-gate variant of [`#healthHint`]: a terminally-DEAD member projects `none()`
        /// (NOT FAULTY), so its retained incarnation-fenced tombstone never poisons cluster
        /// quiescence (#68). For every live state this is identical to [`#healthHint`]. The
        /// not-DEAD gate uses the same [`#notDead`] predicate as [`#countedMembers`] /
        /// [`#broadcastEligibleMembers`], keeping the projections consistent. Pure read under the
        /// per-member monitor.
        synchronized Option<HealthHint> liveHealthHint(long nowMs, long ttlMs) {
            return notDead()
                   ? healthHint(nowMs, ttlMs)
                   : Option.none();
        }

        /// SUSPECTED iff the last doubt is still fresh (within `ttlMs`); otherwise the doubt has aged
        /// out and the member projects healthy (omitted hint).
        private Option<HealthHint> suspectHint(long nowMs, long ttlMs) {
            return (nowMs - lastDoubtAtMs) <= ttlMs
                   ? Option.some(HealthHint.SUSPECTED)
                   : Option.none();
        }
    }
}
