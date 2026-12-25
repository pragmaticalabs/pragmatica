// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.ntt;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.config.cluster.NodeRole;
import org.pragmatica.aether.config.cluster.SourceProfile;
import org.pragmatica.aether.deployment.cluster.CapacityControlledLifecycle;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager;
import org.pragmatica.aether.deployment.cluster.DrainReason;
import org.pragmatica.aether.deployment.cluster.ProvisionDisposition;
import org.pragmatica.aether.deployment.cluster.ReplacementInstanceState;
import org.pragmatica.aether.deployment.cluster.SliceOwnershipQuery.DrainRefusal;
import org.pragmatica.aether.deployment.membership.MembershipConfig;
import org.pragmatica.aether.deployment.membership.fsm.CoreHealth;
import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.ProvisionContext;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.utility.warning.OperatorWarnings;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.OwnerLifetime;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.lang.utils.TimeSource;
import org.pragmatica.utility.ULID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.lang.utils.OwnerLifetime.ownerLifetime;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// Leader-pinned reconciler (membership v2 spec §7.4 — E2 Phase 1.6: state-derived
/// reconciliation). All trigger paths converge on a
/// single CAS-debounced `triggerReconcile(trigger)` entry point; the periodic tick
/// has been removed (the previous tick existed only because surplus had no event
/// signal — now SWIM `HealthyObserved` provides it symmetrically with presence sampler for
/// shortage). `clusterMembershipCount` and the current member set are both sourced
/// from the authoritative [`CoreMembershipSource#coreMembers`] (MEMBER + SUSPECT, CORE-role
/// only — cluster-topology-overhaul spec Wave 2 / W2; see the [`#coreMembership`] field doc).
/// The member set always includes `self`.
///
/// **Five external trigger paths** (plus the internal deficit-convergence self-trigger
/// [`ReconcileTrigger#DEFICIT_FOLLOW_UP`] — see the dedicated paragraph below).
/// 1. [`#activate()`] on leader gain — schedules a single one-shot delayed
///    [`ReconcileTrigger#LEADER_ACTIVATION`] reconcile at
///    `nttDepartureTimeout × 1.5`. Reasoning: leader churn is invasive; let SWIM gossip
///    + QUIC connections quiesce before reconciling. No immediate reconcile is emitted.
/// 2. [`#onTopologyUnhealthy()`] — wired from presence sampler's timer-fire callback while leader.
///    Non-leader nodes ignore. Trigger: [`ReconcileTrigger#NTT_FIRE`].
/// 3. [`#onQuorumLossIntent(QuorumLossIntent)`] — wired from
///    [`QuorumLossDetector`]. Emitted on every node. Trigger:
///    [`ReconcileTrigger#QUORUM_LOSS`].
/// 4. [`#onSwimMemberHealthy(NodeId, long)`] — wired from SWIM `HealthyObserved`. Catches
///    the "surplus appeared" case (a peer became reachable; the leader may need to
///    drain excess). Trigger: [`ReconcileTrigger#MEMBER_APPEARED`].
/// 5. [`#onConfigChange()`] — wired from the `ClusterConfigKey` KV-change notification
///    (`AetherNode`'s KV-notification router; H1 / #257). A committed config-driven target
///    change (scale up/down, restore-to-N) triggers a reconcile within the debounce window
///    instead of waiting for unrelated SWIM churn. Trigger:
///    [`ReconcileTrigger#CONFIG_CHANGE`]. Leader-gated like the other ingress points.
///
/// **CAS-debounce.** A burst of trigger events collapses to at most two reconcile
/// passes via the standard "in-flight + reschedule-requested" pair of [`AtomicBoolean`]s.
/// First event sets `reconcileInFlight=true` and schedules the reconcile; subsequent
/// events while reconcile is in flight set `rescheduleRequested=true`; when the in-flight
/// reconcile completes, the flag is cleared and if `rescheduleRequested` was set, one
/// follow-up reconcile is scheduled.
///
/// **In-flight provisioning bookkeeping — tracked by provider instance state, not a timer (#1049).**
/// A dispatched replacement stays in-flight (counted toward effective capacity, so its deficit is not
/// dispatched twice) for as long as the compute provider reports its instance existing or booting. A
/// self-rescheduling status poll asks the provider through
/// [`ClusterTopologyManager#replacementInstanceState`] — one listing per entry per `nttDepartureTimeout`,
/// single-flight per entry, leader-only, never from a reconcile pass — and drops the entry on a
/// provider-reported failure, or on the deletion of an instance: one it has already seen, or one it has
/// never seen once enough successful listings have omitted it for long enough (see
/// [`#computeRequiredAbsentListings`]). Every entry is bounded by a hard per-source ceiling
/// ([`ClusterTopologyManager#replacementCeiling`], ten minutes by default), which is also the only bound
/// on an entry whose provider cannot answer. The former `nttDepartureTimeout × 3` expiry (45s at the
/// default) is gone: cloud replacements take 50–63s from mint to membership, so it expired first and
/// the leader minted a duplicate it then drained as surplus. A new leader inherits the prior leader's
/// entries and asks the provider about them the same way; their ceiling keeps running from the mint time
/// each node id's ULID carries, so a leader change does not restart it, while their absence count starts
/// afresh at inheritance (see [`#inheritedEntry`]). The map is internal — exposed only via observability
/// accessors.
///
/// **Join grace (#1783).** An entry the provider has CONFIRMED (listed) that has still not joined membership
/// once [`#joinGraceWindow`] has passed since its mint stops counting toward effective capacity, so the
/// deficit it was masking re-opens and the next pass re-dispatches, well before the ceiling. The entry itself
/// is kept (polled, bounded by the ceiling): if the late node then joins, the identity-match clear removes it
/// and the existing surplus path ([`#computePeersToDrain`], the surplus follow-up) converges the cluster back
/// to the configured count. A provision dispatched while a discounted entry exists is a substitute (generation 1)
/// and is never itself discounted, so one missing slot has at most two in flight per ceiling window (#1786). The
/// generation survives a leader handover by inference from the inherited ids' mint times (see
/// [`#inheritedGeneration`]). The grace runs from the entry's
/// `sinceNanos` — dispatch, or the ULID mint time for an inherited entry — so a leader change neither restarts
/// nor shortens it.
///
/// **Reached-full-membership latch (safety-critical — Bug C).** The reconciler must NEVER
/// provision a replacement for a configured core peer that has not yet joined (initial
/// cluster formation / slow join). Provisioning is identity-aware, not count-aware: a
/// deficit (`effective < configuredCoreCount`) is ambiguous on its own. The correct signal
/// for "cold-start is over" is a FACT, not a timer: the cluster has been OBSERVED at full
/// configured size. Before that, a deficit means "configured peers are still climbing" →
/// the reconciler must WAIT (provision nothing). Once `clusterMembershipCount >=
/// configuredCoreCount` is observed (with `configuredCoreCount >= 1`), `reachedFullMembership`
/// latches to `true` (one-way, never reset); thereafter a deficit means "a node that WAS
/// present departed" → provision a replacement (auto-heal), gated ONLY by the deficit-debounce
/// + quorum-safety + the `armedForProvisioning` arm-latch. The previous timer-anchored
/// cold-start grace (`armedAtNanos + nttDepartureTimeout × 1.5`) is GONE as the provisioning
/// suppressor: it was the auto-heal bug — its window was anchored at the FIRST reconcile pass
/// (a node's death, not formation), so it suppressed forever once the deficit was observed and
/// no further pass re-evaluated. Without the latch the count-only reconciler spawns PHANTOM
/// replacement containers for still-joining peers during formation, driving a host-OOM
/// death-spiral (cite membership-unification-spec P5 — identity-aware reconciler). The latch
/// gates provisioning ONLY; draining excess is always safe and is never gated (during formation
/// `effective <= configured` so the drain set is naturally empty).
///
/// **Re-election variant.** A freshly-promoted leader inheriting an already-formed, now-deficient
/// cluster (e.g. 4/5) starts with `reachedFullMembership=false` and would never observe full
/// membership again (the dead peers never return under restart:"no") — wedging in cold-start
/// suppression. To break this, when leadership is gained via RE-ELECTION (the leader term > 1,
/// meaning a prior leader existed and the cluster formed under it), `reachedFullMembership` is set
/// `true` on activation: this is not initial formation, so a sub-full count is a departure, not a
/// slow join. The term is read from the injected `leaderTermSupplier`.
///
/// **Deficit-convergence follow-up (H1 / #257 completion; generalizes Fix 2).** Any pass that
/// ends with an UNRESOLVED confirmed-member deficit — whatever the suppression reason
/// (`WITHIN_DEBOUNCE`, `NOT_QUORUM_SAFE`, the cold-start latches) and INCLUDING passes where
/// in-flight placeholders mask the raw deficit — arms a single deduped follow-up reconcile
/// ([`ReconcileTrigger#DEFICIT_FOLLOW_UP`]) after the remaining debounce window (full window
/// once elapsed). The follow-up self-rearms from each still-deficient pass until the
/// confirmed count converges to the configured target: a bounded convergence loop, not a
/// periodic tick. At most one is pending at a time (deduped via
/// [`#deficitFollowUpHandleRef`]); it does not busy-loop (delay floor = [`#DEBOUNCE_DELAY`],
/// steady spacing = the deficit-debounce window).
///
/// **Concurrency.** `isLeader`, `reconcileInFlight`, `rescheduleRequested` are
/// [`AtomicBoolean`]s; `activationFutureRef` is an [`AtomicReference`];
/// `inFlightProvisioning` is a [`ConcurrentHashMap`]. The listener reference is
/// `volatile`. `activate` and `deactivate` are guarded by CAS on `isLeader`.
// JBCT-RET-08: AtomicReference clear — null is the JDK sentinel, not Option-wrappable
@SuppressWarnings("JBCT-RET-08")
public final class LeaderReconciler {
    private static final Logger log = LoggerFactory.getLogger(LeaderReconciler.class);
    /// The reason of every surplus drain, asked of the choke point at selection and given to it at dispatch: a refusal can depend on the reason.
    private static final DrainReason SURPLUS_DRAIN_REASON = DrainReason.OVERPROVISION_PARTITION_HEAL;
    /// One availability-guard refusal as rendered in the deferred-surplus-drain WARN.
    private static final String REFUSAL_FORMAT = "owner=%s, artifact=%s, remainingActive=%d, minAvailable=%d";

    private static final Consumer<ReconcileIntent> NOOP_LISTENER = intent -> {};

    private static final Consumer<Window> NOOP_PROBE = _ -> {};

    private static final TimeSpan DEBOUNCE_DELAY = timeSpan(100L).millis();
    /// Sentinel for "not yet recorded" on the two single-shot/edge-triggered nanosecond
    /// timestamps below. `Long.MIN_VALUE` is unreachable by any real `timeSource.nanoTime()`
    /// observation, so a sentinel comparison can never alias a legitimate time.
    private static final long UNSET_NANOS = Long.MIN_VALUE;
    /// Three deficit-time leadership losses inside one debounce window: one or two are an ordinary
    /// failover, the third is the first count that cannot be a single hand-over plus one retry, and it is
    /// still early enough to warn while a tenure (~4-10s in the observed flap) fits the window several times.
    private static final int LEADERSHIP_LOSS_WARN_THRESHOLD = 3;
    /// Fixed, deliberately NOT the debounce window: the observed flap loses leadership every 4-10s per
    /// node, so three losses span up to ~20s and a 15s debounce window would stay silent at a 10s
    /// cadence. Sixty seconds covers that cadence with margin while still separating churn from an
    /// isolated failover.
    private static final long LEADERSHIP_LOSS_WARN_WINDOW_NANOS = timeSpan(60).seconds().nanos();

    private final MembershipConfig membershipConfig;
    private final TimeSpan leaderActivationDelay;
    private final TimeSpan provisioningGraceWindow;
    private final TimeSpan deficitDebounceWindow;
    /// Drain-safety grace window = `nttDepartureTimeout × 2` (30s at the 15s default; Wave 2
    /// defense in depth at the drain authority). A surplus-drain victim whose membership is
    /// YOUNGER than this window is NEVER selected: a freshly-joined node's self-asserted role
    /// may still be propagating (it travels in the join ANNOUNCE, the QUIC Hello descriptor and the
    /// labels of a gossiped `MembershipUpdate`, each arriving at its own time), so a just-joined worker can
    /// transiently read as a blank-role core and open a phantom core-surplus that drains the
    /// joiner. AGE-based and deliberately role-agnostic — an all-blank-role (all-core) cluster
    /// stays drainable once members age past the window. Sizing: ≥ the deficit debounce (×1, the
    /// other reconciler decision gate) and comfortably above the worst-case role-propagation
    /// time (ANNOUNCE → gossip → Hello descriptor, seconds); ×2 keeps it tied to the single
    /// membership timing constant (`nttDepartureTimeout`) rather than introducing a new literal.
    /// Age source: [`CoreMembershipSource#memberAgeMs`] (time since first reachability evidence on the FSM's wall clock; 0 before it).
    private final TimeSpan drainSafetyGraceWindow;
    /// Status-poll cadence for in-flight replacements (#1049) — see [`#computeInFlightPollInterval`].
    private final TimeSpan inFlightPollInterval;
    /// How long after its mint a provider-CONFIRMED in-flight replacement may stay unjoined and still count
    /// toward effective capacity (#1783) — see [`#computeJoinGrace`].
    private final TimeSpan joinGraceWindow;
    /// Wall floor a never-listed in-flight replacement must stay absent for, since it became pollable,
    /// before it counts as deleted (#1049) — [`SourceProfile#REPLACEMENT_FIRST_LISTING_FLOOR`].
    private final TimeSpan firstListingFloor;
    /// Consecutive successful listings that must omit a never-listed replacement before it counts as
    /// deleted (#1049) — see [`#computeRequiredAbsentListings`].
    private final int requiredAbsentListings;
    private final PresenceSampler presenceSampler;
    /// Authoritative membership-count source (membership v2 cutover, #68/#94; role-scoped per
    /// cluster-topology-overhaul Wave 2 / W2). The reconciler COUNTS this seam's
    /// [`CoreMembershipSource#coreMembers`] (MEMBER + SUSPECT, CORE-role only — a worker never
    /// fills a core deficit, never trips the quorum-safety gate, and is never a core-surplus
    /// drain victim) as its base membership set — NOT presence sampler's presence set. A SUSPECT
    /// member still counts here, so a single-plane false positive no longer opens a phantom
    /// deficit that over-provisions; a genuinely-gone node drops from the count via co-confirmed
    /// death or the routed down-hysteresis crossing. presence sampler is retained for its
    /// monotonic [`PresenceSampler#peakMembershipCount`] cold-start latch and trigger wiring.
    /// Configured peer discovery now creates OBSERVED identities, not counted members. A current
    /// role-verified counted CORE set is therefore formation evidence alongside sampled history.
    /// Keeping both avoids losing a full-membership interval before a departure or a target increase.
    private final CoreMembershipSource coreMembership;
    private final IntSupplier configuredCoreCountSupplier;
    /// Leader-term supplier: the committed `viewSequence` of the election that named this node
    /// (`LeaderTerm.committedTerm()`, #1559 — readable at activation, before the leader-gain edge
    /// adopts it). A fresh cluster's first election commits 1; a value `> 1` on activation means a
    /// prior leader existed → this leadership was gained via RE-ELECTION
    /// (the cluster formed under a prior leader), so [`#reachedFullMembership`] is pre-latched
    /// on activation to avoid wedging in cold-start suppression on an already-formed cluster.
    private final Supplier<Long> leaderTermSupplier;
    private final ClusterTopologyManager ctm;
    /// Cluster-name supplier (config-derived; empty string when not yet readable pre-formation).
    /// Used only to scope auto-heal replacement node ids to the cluster (`aether-<cluster>-node-<ulid>`)
    /// so a replacement is shape-identical to its compose-seeded siblings (NodeId == container name). The
    /// wiring hands it EMPTY when the core is cloud-backed: cloud ids are `aether-node-<ulid>` (G1 flag day).
    private final Supplier<Option<ClusterName>> clusterNameSupplier;
    /// Slice-ownership predicate (narrow injected seam — drain-victim slice-owner demotion).
    /// `true` when the given node currently OWNS / is serving active deployed slices, so it is
    /// selected as a scale-down / over-provision drain victim only after every eligible non-owner
    /// (#1488 — ownership lowers preference, never excludes; see [`#selectDrainVictims`]). Preferring
    /// non-owners avoids moving slices a scale-down need not move (the 7→5 scale-down-under-load
    /// 96%-error incident).
    /// The reconciler lives in the MEMBERSHIP layer and must not hard-depend on the deployment FSM
    /// where the authoritative `NodeId → slices` map lives ([`ClusterDeploymentState.Active#sliceStates`]),
    /// so ownership is consulted through this narrow [`Predicate`] rather than a concrete deployment
    /// type. Defaults to `() -> false` ("owns nothing") so existing construction / tests keep working
    /// and a node is only ever demoted when production wires the real source via
    /// [`#setOwnsActiveSlices`]. A predicate (not a snapshot set) is intentional: ownership is read
    /// fresh per drain pass, never staged stale.
    private final AtomicReference<Predicate<NodeId>> ownsActiveSlices = new AtomicReference<>(id -> false);

    /// #1543 E: replacements that are SURGE capacity (a live pairing's replacement before its original retires), not surplus.
    private final AtomicReference<Supplier<Set<NodeId>>> surgeReplacements = new AtomicReference<>(Set::of);

    /// Drain-availability guard (#1488 owner ruling), consulted for SLICE-OWNER candidates only:
    /// `apply(candidate, remainingNodes)` returns the [`DrainRefusal`] naming the first hosted slice
    /// that draining `candidate` would drop below its `minAvailable`, counting only ACTIVE instances on
    /// `remainingNodes` ([`#remainingNodes`]), or `none()` when the drain keeps every hosted slice
    /// available. A candidate it refuses is skipped, never drained, and the refusal is carried into the
    /// deferral WARN. Same layering as [`#ownsActiveSlices`]: the KV-backed source lives in the
    /// deployment layer and is wired by `AetherNode` via [`#setSliceDrainGuard`]; defaults to "always
    /// permits" so construction without it keeps the ownership ordering alone.
    private final AtomicReference<BiFunction<NodeId, Set<NodeId>, Option<DrainRefusal>>> sliceDrainGuard = new AtomicReference<>(LeaderReconciler::permitsEveryDrain);

    /// #3439: the surplus-drain candidates the drain choke point refuses, told once per transition — see [`DrainRefusals`].
    private final DrainRefusals drainRefusals = DrainRefusals.drainRefusals(this::warnDrainRefused);

    /// #1055: the blocked episode of the core surplus drain, shared with the voter-excluded core retirement — see [`SurplusDrainBlocks`].
    private final SurplusDrainBlocks surplusDrainBlocks = SurplusDrainBlocks.surplusDrainBlocks(log, this::warningSink);

    private final TimeSource timeSource;
    /// Every task of this reconciler is a one-shot scheduled through [`#lifetime`], over this seam.
    private final OwnerLifetime.Seam lifetimeSeam;
    /// The lifetime of the current term: every scheduled task goes through it, and [`#deactivate`] ends it and swaps in a fresh
    /// one (publish the new lifetime, then end the old one it got back). A non-leader keeps a live lifetime, so an ingress that
    /// reconciles without leadership (a quorum-loss intent) still schedules; what a stop ends is the tasks of the term that stopped.
    /// A body receives the lifetime it was scheduled on and re-arms and checks on that one, never on the field.
    private final AtomicReference<OwnerLifetime> lifetime;
    /// The term whose in-flight map has been seeded ([`#inFlightSeeded`]). Tied to the lifetime rather than a boolean, so a seeding that
    /// finishes after `deactivate` cannot vouch for the next term.
    private final AtomicReference<OwnerLifetime> seededLifetime = new AtomicReference<>();
    private final AtomicBoolean isLeader = new AtomicBoolean(false);
    /// The debounce state, carried per term: a pending debounce is owned by the lifetime that scheduled it, and every transition
    /// is a compare-and-set on the state that body read, so a body of an ended term can neither clear nor extend what the next
    /// term holds. A state whose owner has ended counts as idle: the next term takes it over.
    private final AtomicReference<Debounce> debounce = new AtomicReference<>(Debounce.IDLE);
    private final AtomicBoolean armedForProvisioning = new AtomicBoolean(false);
    /// One-way latch: `true` once the cluster has been OBSERVED at full configured membership
    /// (`clusterMembershipCount >= configuredCoreCount`, `configuredCoreCount >= 1`), or pre-set on
    /// a RE-ELECTION activation (leader term > 1). Provisioning is suppressed while this is `false`
    /// (still cold-starting / climbing — a deficit may be a slow-joining configured node; never
    /// spawn a phantom). Once `true` the cold-start grace NO LONGER applies — a deficit is a
    /// departure and provisioning is gated only by the deficit-debounce + quorum-safety +
    /// [`#armedForProvisioning`]. Replaces the buggy timer-anchored grace as the cold-start
    /// suppressor (Bug C; membership-unification-spec P5).
    private final AtomicBoolean reachedFullMembership = new AtomicBoolean(false);
    /// Nanosecond timestamp of the leading edge of the current deficit run (deficit debounce
    /// anchor). Set when a deficit (`effective < configuredCoreCount`) is first observed after a
    /// non-deficit pass; reset to `UNSET_NANOS` whenever `effective >= configuredCoreCount`. A
    /// transient reconnect dip resets it; a genuine departure lets it age past the debounce
    /// window so auto-heal fires.
    private volatile long deficitSinceNanos = UNSET_NANOS;

    private static final String DURABLE_STALL_SUBJECT = "core";

    private volatile long awaitingDurableSinceNanos = UNSET_NANOS;
    private volatile boolean durableStallRaised;
    /// #336 observability — the provisioning-decision snapshot captured at the END of the most
    /// recent reconcile pass (the same context [`#logProvisioningDecision`] traces). Empty (`null`)
    /// until the first pass runs; surfaced via [`#lastProvisioningDecision`] so the management API
    /// can expose WHY a deficit is or is not being filled without log-scraping. Pure observability —
    /// written once per pass, never read by the decision logic.
    /// Cleared by [`#deactivate`]: the decision belongs to the term that produced it, so a re-elected
    /// leader reports `reason="NOT_EVALUATED"` until its own first pass rather than the previous
    /// term's reason beside a live (reset) deficit age.
    private volatile ProvisioningDecisionSnapshot lastProvisioningDecision = null;
    /// Nanosecond stamps of leadership losses that happened while a core deficit existed, pruned to
    /// the last [`#LEADERSHIP_LOSS_WARN_WINDOW_NANOS`]. Feeds the churn WARN in [`#recordLeadershipLoss`]; guarded
    /// by its own monitor. Observability only — never read by the decision logic.
    private final ArrayDeque<Long> deficitLeadershipLossNanos = new ArrayDeque<>();

    private final AtomicReference<Option<OwnerLifetime.Handle>> inFlightSweepHandleRef = new AtomicReference<>(none());

    /// At most one pending deficit-convergence follow-up (H1 / #257 completion — generalizes
    /// the former Fix-2 `WITHIN_DEBOUNCE`-only re-evaluation). ANY reconcile pass that ends
    /// with an UNRESOLVED confirmed-member deficit (`coreCountedMembers().size() <
    /// configuredCoreCount` after dispatch decisions — including passes suppressed as
    /// `WITHIN_DEBOUNCE` / `NOT_QUORUM_SAFE` / `NOT_ARMED` / `COLD_START_NOT_FULL`, and
    /// passes where in-flight placeholders mask the raw deficit) arms one follow-up reconcile
    /// ([`ReconcileTrigger#DEFICIT_FOLLOW_UP`]), delayed by the remaining deficit-debounce
    /// window (the FULL window once elapsed / when no anchor is set). Self-rearming from each
    /// still-deficient pass until the confirmed count converges — a BOUNDED convergence loop,
    /// not a periodic tick: it arms only while a deficit exists, stops the moment membership
    /// converges, and is cancelled on deactivation. Live-gate motivation: a restore-after-kill
    /// with UNCHANGED configured size produced deaths during a post-churn lull — no external
    /// event ever re-poked the reconciler and the deficit sat past the 600s window. Deduped
    /// (a non-null ref short-circuits the schedule, CAS-arm cancels a lost race) with a hard
    /// delay floor of [`#DEBOUNCE_DELAY`], so the arm path can never loop hot.
    private final AtomicReference<Option<OwnerLifetime.Handle>> deficitFollowUpHandleRef = new AtomicReference<>(none());

    /// At most one pending drain-grace re-evaluation follow-up (drain-safety grace, Wave 2). A
    /// pass that DEFERS part of a surplus drain because every remaining candidate is younger than
    /// [`#drainSafetyGraceWindow`] schedules one follow-up reconcile after the oldest young
    /// candidate matures — surplus is stable-state (no SWIM edge re-fires the reconciler while
    /// membership sits unchanged in surplus), so without this the deferred drain would silently
    /// never re-evaluate. Same dedupe/CAS-arm discipline as [`#deficitFollowUpHandleRef`].
    private final AtomicReference<Option<OwnerLifetime.Handle>> drainGraceReEvalHandleRef = new AtomicReference<>(none());

    /// At most one pending surplus-convergence follow-up (#331 — the symmetric counterpart of
    /// [`#deficitFollowUpHandleRef`] for OVER-provisioning). ANY reconcile pass that ends with an
    /// UNRESOLVED surplus (`effectiveCapacity > configuredCoreCount` after the drain dispatch — a
    /// drain was dispatched but the victims have not yet left membership, OR the per-pass quorum
    /// floor capped the drainable count below the surplus) arms one follow-up reconcile
    /// ([`ReconcileTrigger#SURPLUS_FOLLOW_UP`]), debounce-window-spaced. Self-rearming from each
    /// still-surplus pass until the effective count converges DOWN to the configured target — a
    /// BOUNDED convergence loop, not a periodic tick: it arms only while a surplus exists, stops
    /// the moment membership converges, and is cancelled on deactivation. Live-gate motivation: a
    /// node sitting in surplus is HEALTHY and fires no SWIM edge, and its eventual departure on
    /// drain does not re-fire the surplus-detecting `MEMBER_APPEARED` ingress — so without this the
    /// leader drains a single batch and then never re-checks, leaving the cluster over-provisioned
    /// past the settle window (the 02-chaos 6-where-5-expected convergence gap). Distinct from
    /// [`#drainGraceReEvalHandleRef`], which fires only when a drain was DEFERRED (young
    /// candidates); this one fires whenever the surplus simply has not yet CLOSED, covering the
    /// dispatched-but-not-yet-departed and floor-capped cases that the deferral path misses. Same
    /// dedupe/CAS-arm discipline (a non-null ref short-circuits, CAS-arm cancels a lost race) with
    /// a hard delay floor of [`#DEBOUNCE_DELAY`], so the arm path can never loop hot.
    private final AtomicReference<Option<OwnerLifetime.Handle>> surplusFollowUpHandleRef = new AtomicReference<>(none());

    /// #3324: whether the last pass held the core surplus drain back (auto-heal disabled). The follow-up loop keeps running while held
    /// (re-enabling must take effect), so its pass line is logged only on the edges: the first held pass logs it, later held
    /// follow-ups stay silent, and the HELD / RESUMED operator warnings name the begin and the end. Per-leader memory, cleared on deactivate.
    private final AtomicBoolean surplusHoldNoted = new AtomicBoolean();

    /// Generation of a provision dispatched as a substitute for a discounted entry (#1786). Such an entry is
    /// never itself discounted, which bounds one missing slot to an original plus one substitute in flight.
    private static final int SUBSTITUTE_GENERATION = 1;

    private final ConcurrentHashMap<NodeId, InFlightEntry> inFlightProvisioning = new ConcurrentHashMap<>();
    /// #2115 — departed voters whose replacement has joined but that are still installed voters (the voter reconciler swaps them out serially, once the
    /// replacement is synced). They stay "already paired" until they leave the electorate or rejoin, so a later failure is not healed in their source.
    private final Set<NodeId> pairedDeparted = ConcurrentHashMap.newKeySet();

    /// #1404 — the committed capacity allocations a core replacement may still be riding on, supplied by the capacity
    /// ledger rather than by metrics gossip: an acknowledgement lost with the leader that issued the create is not
    /// absence of the VM. See [`#effectiveCapacity`] for what counts.
    private final AtomicReference<Supplier<Map<NodeId, DurableAllocation>>> durableProvisioning = new AtomicReference<>(Map::of);

    /// Local instant [`#timeSource`] first saw each CONFIRMED durable allocation: the join grace of an allocation the in-flight
    /// map does not track (a new leader, or an entry evicted by its ceiling) runs from here, or from the id's ULID mint time when
    /// that is older.
    private final ConcurrentHashMap<NodeId, Long> durableConfirmedSince = new ConcurrentHashMap<>();
    /// Node ids with a provider status query outstanding (#1049) — the single-flight guard, so a slow
    /// provider never accumulates stacked queries for the same replacement across poll ticks.
    private final Set<NodeId> statusQueriesOutstanding = ConcurrentHashMap.newKeySet();

    /// Provisioning-stickiness fix — supplier of the STICKILY-retained set of in-flight provisioning
    /// ids the prior leader broadcast (via the metrics ping's `dispatchedNodes`, retained term-fenced
    /// by `ClusterSyncCollector`). On leadership GAIN ([`#activate()`]) this set seeds
    /// `inFlightProvisioning` for ids not already members, so a new leader inherits the prior leader's
    /// dispatches instead of re-dispatching them (over-provisioning). Default `() -> Set.of()` (no
    /// seed) so existing construction / tests keep working unchanged; `AetherNode` wires it to
    /// `ClusterSyncCollector::retainedDispatchedNodes`.
    private final AtomicReference<Supplier<Set<NodeId>>> retainedDispatchedSupplier = new AtomicReference<>(Set::of);

    /// Verified installed electorate for formation evidence independent of desired provider capacity.
    /// Empty means unavailable evidence; it never establishes formation.
    private final AtomicReference<Option<Supplier<Set<NodeId>>>> installedVotersSupplier = new AtomicReference<>(none());

    private volatile Consumer<ReconcileIntent> reconcileListener = NOOP_LISTENER;
    private volatile Consumer<Window> windowProbe = NOOP_PROBE;

    private LeaderReconciler(MembershipConfig membershipConfig,
                             PresenceSampler presenceSampler,
                             CoreMembershipSource coreMembership,
                             IntSupplier configuredCoreCountSupplier,
                             Supplier<Long> leaderTermSupplier,
                             ClusterTopologyManager ctm,
                             Supplier<Option<ClusterName>> clusterNameSupplier,
                             TimeSource timeSource,
                             NttTimerScheduler scheduler) {
        this.membershipConfig = membershipConfig;
        this.leaderActivationDelay = computeQuiesceDelay(membershipConfig.splitTimeout());
        // Cold-start grace = nttDepartureTimeout × 1.5 (== leaderActivationDelay): the class doc
        // (arm-after-first-quorum latch) names this exact window as the bound by which formation
        // has completed. Reuse the already-computed quiesce delay so the two stay identical.
        this.provisioningGraceWindow = this.leaderActivationDelay;
        // Deficit debounce = nttDepartureTimeout (1×). A genuine departure's deficit persists well
        // beyond it (the dead peer never returns under restart:"no"), so auto-heal fires within
        // ~one departure-timeout; a cold-start reconnect dip resolves within it (QUIC view-change
        // reconnect is seconds, far below the 15s default), so the transient deficit is debounced
        // away. Reusing nttDepartureTimeout keeps the debounce consistent with the single
        // membership-timing constant rather than introducing a new literal.
        this.deficitDebounceWindow = membershipConfig.splitTimeout();
        // Drain-safety grace = nttDepartureTimeout × 2 — see the field doc for the full rationale
        // (role-propagation race window; ≥ deficit debounce; single timing constant).
        this.drainSafetyGraceWindow = computeDrainSafetyGrace(membershipConfig.splitTimeout());
        this.inFlightPollInterval = computeInFlightPollInterval(membershipConfig.splitTimeout());
        this.joinGraceWindow = computeJoinGrace(membershipConfig.splitTimeout());
        this.firstListingFloor = SourceProfile.REPLACEMENT_FIRST_LISTING_FLOOR;
        this.requiredAbsentListings = computeRequiredAbsentListings(firstListingFloor, inFlightPollInterval);
        this.presenceSampler = presenceSampler;
        this.coreMembership = coreMembership;
        this.configuredCoreCountSupplier = configuredCoreCountSupplier;
        this.leaderTermSupplier = leaderTermSupplier;
        this.ctm = ctm;
        this.clusterNameSupplier = clusterNameSupplier;
        this.timeSource = timeSource;
        this.lifetimeSeam = oneShotSeam(scheduler);
        this.lifetime = new AtomicReference<>(ownerLifetime(lifetimeSeam));
    }

    // Nothing here is periodic, so the seam drops the period and hands the one-shot to the injected scheduler.
    private static OwnerLifetime.Seam oneShotSeam(NttTimerScheduler scheduler) {
        return (wrapper, initialDelay, _) -> scheduler.schedule(wrapper, initialDelay);
    }

    /// Production factory bound to the process-wide [`SharedScheduler`] and the system clock.
    public static LeaderReconciler leaderReconciler(MembershipConfig membershipConfig,
                                                    PresenceSampler presenceSampler,
                                                    CoreMembershipSource coreMembership,
                                                    IntSupplier configuredCoreCountSupplier,
                                                    Supplier<Long> leaderTermSupplier,
                                                    ClusterTopologyManager ctm,
                                                    Supplier<Option<ClusterName>> clusterNameSupplier) {
        return new LeaderReconciler(membershipConfig,
                                    presenceSampler,
                                    coreMembership,
                                    configuredCoreCountSupplier,
                                    leaderTermSupplier,
                                    ctm,
                                    clusterNameSupplier,
                                    TimeSource.system(),
                                    SharedScheduler::schedule);
    }

    /// Test factory accepting explicit [`TimeSource`] and [`NttTimerScheduler`] —
    /// required for deterministic activation/debounce assertions.
    public static LeaderReconciler leaderReconciler(MembershipConfig membershipConfig,
                                                    PresenceSampler presenceSampler,
                                                    CoreMembershipSource coreMembership,
                                                    IntSupplier configuredCoreCountSupplier,
                                                    Supplier<Long> leaderTermSupplier,
                                                    ClusterTopologyManager ctm,
                                                    Supplier<Option<ClusterName>> clusterNameSupplier,
                                                    TimeSource timeSource,
                                                    NttTimerScheduler scheduler) {
        return new LeaderReconciler(membershipConfig,
                                    presenceSampler,
                                    coreMembership,
                                    configuredCoreCountSupplier,
                                    leaderTermSupplier,
                                    ctm,
                                    clusterNameSupplier,
                                    timeSource,
                                    scheduler);
    }

    /// Activate the leader-pinned reconciler. Idempotent — if already active, returns
    /// without altering state.
    ///
    /// On the leader-edge transition: if leadership was gained via RE-ELECTION (leader term > 1,
    /// meaning a prior leader existed and the cluster already formed under it), pre-latch
    /// [`#reachedFullMembership`] so a new leader inheriting an already-formed, now-deficient
    /// cluster (e.g. 4/5) is not wedged in cold-start suppression by never re-observing full
    /// membership. Then schedule a single one-shot delayed reconcile at `nttDepartureTimeout × 1.5`.
    /// No immediate reconcile is emitted — the delay lets SWIM gossip and QUIC connections quiesce
    /// before the first reconcile pass runs.
    @Contract
    public void activate() {
        if (!isLeader.compareAndSet(false, true)) {
            return;
        }

        var life = lifetime.get();
        // #1055: a retirement answer that raced the previous `deactivate` must not date this term's episode.
        surplusDrainBlocks.clear();
        probe(Window.ACTIVATE_BEFORE_LATCH);
        if (leaderTermSupplier.get() > 1L && mayAct(life)) {
            reachedFullMembership.set(true);
            log.info("LeaderReconciler re-election activation (leaderTerm={}) — reachedFullMembership pre-latched",
                     leaderTermSupplier.get());
        }

        seedInFlightFromRetainedDispatched(life);
        probe(Window.ACTIVATE_BEFORE_SCHEDULE);
        life.schedule(this::onActivationDelayFire, leaderActivationDelay);
    }

    /// Provisioning-stickiness fix — on leadership GAIN, seed `inFlightProvisioning` from the prior
    /// leader's STICKILY-retained dispatched set (the metrics-ping `dispatchedNodes`, retained
    /// term-fenced by `ClusterSyncCollector`). Each retained id that is NOT already a current member
    /// is recorded in-flight via `putIfAbsent` so a concurrent genuine dispatch is never clobbered. This
    /// makes the new leader INHERIT the prior leader's in-flight provisions instead of re-dispatching
    /// them (the over-provisioning / "6 cores instead of 5" bug). Ids that are already members are
    /// skipped — the provision already fulfilled.
    ///
    /// #1049 — an inherited entry is UNCONFIRMED (the prior leader's create call has returned or never
    /// will; this leader has not yet seen the instance), carries the ceiling (#2811: the retained set holds ids only, so the departed
    /// node is unknown here and the ceiling is the one source's, or the longest over the sources declaring the role), and the status
    /// poll is armed so this leader keeps it by what the provider reports rather than by age. Its ceiling
    /// runs from the replacement's mint time where the node id carries one, so a leader change does not
    /// restart it; its absence count and first-listing floor start at inheritance — see [`#inheritedEntry`].
    @Contract
    private void seedInFlightFromRetainedDispatched(OwnerLifetime life) {
        var retained = retainedDispatchedSupplier.get().get();

        if (retained.isEmpty()) {
            seededLifetime.set(life);

            return;
        }

        var nowNanos = timeSource.nanoTime();
        var ceiling = ctm.replacementCeiling(NodeRole.CORE, none());
        // Core-scoped (Wave 2 / W2): a retained dispatch is fulfilled only by a CORE member —
        // matches the fulfillment-clear in runReconcileBody, which also reads coreCountedMembers().
        var currentMembers = coreMembership.coreMembers().get();
        var unjoinedMints = unjoinedMintTimes(retained, currentMembers);

        for (var id : retained) {
            if (currentMembers.contains(id) || !mayAct(life)) {
                continue;
            }

            inFlightProvisioning.putIfAbsent(id,
                                             inheritedEntry(id,
                                                            nowNanos,
                                                            ceiling,
                                                            inheritedGeneration(id, unjoinedMints)));
        }

        log.info("LeaderReconciler seeded in-flight provisioning from retained dispatched set (retained={}, inFlight={})",
                 retained.size(),
                 inFlightProvisioning.size());
        if (!inFlightProvisioning.isEmpty()) {
            armInFlightSweep(life);
        }

        seededLifetime.set(life);
    }

    /// #1049 — the in-flight entry a new leader stamps for the inherited replacement `id`. The ceiling's clock
    /// is backdated on [`#timeSource`] by how long ago the prior leader minted it: a CTM-minted id ends in a
    /// ULID ([`IdGenerator#generate`]) whose 48-bit timestamp is the wall-clock millisecond it was minted —
    /// and dispatched, since the reconciler mints an id only to dispatch it. Its absence count starts at zero
    /// and its first-listing floor at inheritance: this leader counts only listings it has seen itself, so no
    /// part of a prior leader's history can shorten the observation.
    private static InFlightEntry inheritedEntry(NodeId id, long nowNanos, TimeSpan ceiling, int generation) {
        return InFlightEntry.inFlightEntry(nowNanos - timeSpan(mintAgeMs(id)).millis().nanos(),
                                           ceiling,
                                           InFlightState.UNCONFIRMED,
                                           nowNanos,
                                           generation);
    }

    /// Mint times (ULID epoch milliseconds) of the retained ids that are not yet members; ids with no ULID
    /// carry no mint time and are left out.
    private static List<Long> unjoinedMintTimes(Set<NodeId> retained, Set<NodeId> currentMembers) {
        return retained.stream()
                       .filter(id -> !currentMembers.contains(id))
                       .map(id -> mintedUlid(id).map(ULID::timestamp)
                                            .or(-1L))
                       .filter(mint -> mint >= 0L)
                       .toList();
    }

    /// #1786 — the substitute generation survives a leader handover by inference, because what a leader
    /// inherits is a set of node ids: the retained-dispatch wire carries no per-entry attributes, and the
    /// provider's answer for an id is only a state (`ReplacementInstanceState`), never labels. A retained
    /// unjoined id minted more than [`#joinGraceWindow`] after another retained unjoined id's mint is treated
    /// as a substitute (generation 1) — a substitute is only ever dispatched once the entry it replaces has been
    /// unjoined for longer than the grace. MISCLASSIFICATION DIRECTION: a genuine second missing slot first
    /// dispatched more than the grace after another unjoined one is also read as a substitute, so it is never
    /// discounted and falls back to the pre-#1786 ceiling behaviour — slower to heal, never extra spend. The
    /// converse (a substitute read as generation 0) needs the original evicted by its ceiling first, which is
    /// the bound's own window. Ids without a ULID are generation 0.
    private int inheritedGeneration(NodeId id, List<Long> unjoinedMints) {
        return mintedUlid(id).map(ulid -> generationForMint(ulid.timestamp(),
                                                            unjoinedMints))
                         .or(0);
    }

    private int generationForMint(long mintMs, List<Long> unjoinedMints) {
        return unjoinedMints.stream()
                            .anyMatch(other -> mintMs - other > joinGraceWindow.millis())
               ? SUBSTITUTE_GENERATION
               : 0;
    }

    /// How long ago `id` was minted, in milliseconds, read from the wall clock `ULID#ulid` stamps with (an
    /// injected test clock here would compare a fake time against a real mint). Bounds:
    ///   - no parseable ULID suffix (a configured `<prefix>-<ordinal>` id) → 0: nothing says when it was
    ///     dispatched, so its ceiling restarts at inheritance;
    ///   - a mint time in the future — this node's clock behind the minter's — → 0, as if minted now.
    /// No upper bound is needed: a ULID timestamp is non-negative, so the age is at most the wall clock's
    /// milliseconds since the epoch (≈1.8e12 ms, ≈1.8e18 ns), and the ceiling check subtracts the backdated
    /// stamp from `nanoTime` modulo 2^64, which recovers exactly that age whatever `nanoTime`'s origin.
    /// Not guarded: this node's clock running AHEAD of the minter's makes the entry look older by the skew,
    /// so its ceiling ends early by that much.
    private static long mintAgeMs(NodeId id) {
        return mintedUlid(id).map(ulid -> Math.max(System.currentTimeMillis() - ulid.timestamp(),
                                                   0L))
                         .or(0L);
    }

    /// Deactivate the leader-pinned reconciler. Idempotent. Ends the term's lifetime (every pending
    /// task of the term is cancelled, and no body whose wrapper has not yet read the flag runs) and clears the in-flight
    /// provisioning map (the new leader will rebuild it from observed state). The lifetime ends BEFORE the clearing,
    /// so a body that finds the lifetime ended has nothing left to act on. The debounce state needs no reset: it is owned by
    /// the lifetime that ended, and the next term takes it over.
    @Contract
    public void deactivate() {
        if (!isLeader.compareAndSet(true, false)) {
            return;
        }

        lifetime.getAndSet(ownerLifetime(lifetimeSeam)).end();
        surplusHoldNoted.set(false);
        inFlightProvisioning.clear();
        pairedDeparted.clear();
        statusQueriesOutstanding.clear();
        recordLeadershipLoss();
        deficitSinceNanos = UNSET_NANOS;
        awaitingDurableSinceNanos = UNSET_NANOS;
        durableStallRaised = false;
        lastProvisioningDecision = null;
        reachedFullMembership.set(false);
        drainRefusals.clear();
        surplusDrainBlocks.clear();
    }

    /// Operator WARN for M1-class leadership churn: each loss suffered while a core deficit exists is
    /// stamped, and [`#LEADERSHIP_LOSS_WARN_THRESHOLD`] of them inside [`#LEADERSHIP_LOSS_WARN_WINDOW_NANOS`]
    /// means the debounce clock (reset on every loss) can never mature, so auto-heal cannot fire. A loss
    /// with no deficit clears the history — the churn is then not blocking a heal.
    @Contract
    private void recordLeadershipLoss() {
        var now = timeSource.nanoTime();
        var deficit = effectiveCapacity(coreMembership.coreMembers().get()) < configuredCoreCountSupplier.getAsInt();

        synchronized (deficitLeadershipLossNanos) {
            deficitLeadershipLossNanos.removeIf(stamp -> now - stamp > LEADERSHIP_LOSS_WARN_WINDOW_NANOS);
            if (!deficit) {
                deficitLeadershipLossNanos.clear();

                return;
            }

            deficitLeadershipLossNanos.addLast(now);
            if (deficitLeadershipLossNanos.size() >= LEADERSHIP_LOSS_WARN_THRESHOLD) {
                log.warn("LeaderReconciler: leadership lost {} times within {} ms while a core deficit exists — the debounce clock resets on every loss, so auto-heal cannot provision until leadership stabilises",
                         deficitLeadershipLossNanos.size(),
                         TimeUnit.NANOSECONDS.toMillis(LEADERSHIP_LOSS_WARN_WINDOW_NANOS));
            }
        }
    }

    /// Live-event ingress for presence sampler timer-expiry. Stage 6 wires this from the presence sampler
    /// reconcile-trigger callback. Non-leader nodes ignore.
    @Contract
    public void onTopologyUnhealthy() {
        if (!isLeader.get()) {
            return;
        }

        triggerReconcile(ReconcileTrigger.NTT_FIRE);
    }

    /// Live-event ingress for [`QuorumLossDetector`] [`QuorumLossIntent`]. At E1
    /// observation-only — every node emits the intent so the divergence-logger can
    /// compare across nodes; only the leader would trigger actual §8 drain action in
    /// later stages.
    @Contract
    public void onQuorumLossIntent(QuorumLossIntent intent) {
        triggerReconcile(ReconcileTrigger.QUORUM_LOSS);
    }

    /// Live-event ingress for SWIM `HealthyObserved`. Catches the "surplus appeared"
    /// case symmetrically with [`#onTopologyUnhealthy()`] catching shortage. Wired from
    /// the SWIM observation listener filter. Non-leader nodes ignore. The `incarnation` is
    /// threaded for wiring consistency with the other SWIM-edge ingress points; this entry
    /// fires an unconditional reconcile trigger and does not itself fence — a fenced
    /// (lower-incarnation) peer is not in stableMembers, so triggering a reconcile is harmless.
    @Contract
    public void onSwimMemberHealthy(NodeId peerId, long incarnation) {
        if (!isLeader.get()) {
            return;
        }

        triggerReconcile(ReconcileTrigger.MEMBER_APPEARED);
    }

    /// Live-event ingress for KV-subscribed config changes (`ClusterConfigKey` commits —
    /// scale up/down, restore-to-N). Wired from `AetherNode`'s KV-notification router (H1 /
    /// #257): without this wire a config-driven target change produced NO reconcile until
    /// unrelated SWIM churn — a 2-core deficit sat unhealed for minutes. Rides the standard
    /// CAS-debounced [`#triggerReconcile`] entry (the same machinery as
    /// [`ReconcileTrigger#NTT_FIRE`]), so a config commit yields a reconcile pass within the
    /// debounce window. Non-leader nodes ignore.
    @Contract
    public void onConfigChange() {
        if (!isLeader.get()) {
            return;
        }

        triggerReconcile(ReconcileTrigger.CONFIG_CHANGE);
    }

    /// Leader-gated actuation for the `MembershipFsm` never-healthy join-grace reap edge (M10):
    /// a CTM-provisioned replacement booted but never reached SWIM-healthy within the join-grace
    /// window, so the FSM drove it OBSERVED→DEAD. Membership is already correct (the
    /// `LeaderReconciler` deficit pass provisions a fresh replacement), but the wedged joiner's
    /// container/JVM is still running as a non-member zombie. This drains it through the standard
    /// [`ClusterTopologyManager#drainNode`] path so its `graceTerminate` backstop reaps the
    /// container/instance (prevents Docker count drift / paid cloud orphans). Wired from
    /// `AetherNode`'s `MembershipFsm#onJoinGraceReap` listener; non-leader nodes ignore (every
    /// node runs the FSM and reaps locally, but only the leader actuates termination — same
    /// leader-gate idiom as [`#onTopologyUnhealthy()`] / [`#onSwimMemberHealthy`]). `drainNode` is
    /// idempotent and safe on an already-exited target. This is a DIRECT actuation, not a reconcile
    /// trigger: the reaped id is already DEAD and out of the membership count, so there is no deficit
    /// to re-evaluate here — the deficit pass that re-provisions the slot runs off the death edge's
    /// reconcile nudge independently.
    @Contract
    public void onJoinGraceReap(NodeId reapedNodeId) {
        if (!isLeader.get()) {
            return;
        }

        log.info("LeaderReconciler: join-grace-reaped node {} — draining to terminate its lingering container/JVM",
                 reapedNodeId);
        ctm.drainNode(reapedNodeId, DrainReason.JOIN_GRACE_REAP);
    }

    /// TEST observation seam only (#1573): production registers no listener, and the reconciler
    /// dispatches provisioning / drain to the CTM directly — the intent is a record of a decision
    /// already acted on, never the trigger for one. Package-private so no production caller can
    /// mistake it for a wiring point.
    @Contract
    void setReconcileListener(Consumer<ReconcileIntent> newListener) {
        reconcileListener = newListener;
    }

    /// The windows between a read and the act that follows it, where a stop of the term can land concurrently.
    enum Window {
        /// `armOnce`: after the slot read and the schedule, before the compare-and-set of the slot.
        ARM_BEFORE_SLOT_CAS,
        /// `triggerReconcile`: after the lifetime check, before the first read of the debounce state.
        TRIGGER_BEFORE_DEBOUNCE,
        /// `activate`: after the lifetime read, before the activation task is scheduled on it.
        ACTIVATE_BEFORE_SCHEDULE,
        /// `activate`: after the lifetime read, before the re-election latch of a new term is written.
        ACTIVATE_BEFORE_LATCH,
        /// `triggerReconcile`: after the caller read its lifetime, before the check that the lifetime is live.
        TRIGGER_ENTRY,
        /// The first step of a scheduled body (activation, debounced pass, the four follow-up ticks), before its own gate: the body whose
        /// wrapper read of the lifetime preceded the stop.
        BODY_START,
        /// `pollInstanceStateIfDue`: after the sweep took the entry, before the gate of the provider query.
        POLL_START,
        /// `dispatchSingleDrain`: after the victims were chosen, before the gate of the drain.
        DRAIN_START
    }

    /// TEST window seam only: production registers no probe, so [`#probe`] is a no-op. A test registers one to end the term, or arm a
    /// competing task, between the two steps of a window, which a single-threaded fake scheduler cannot otherwise interleave.
    /// Package-private so no production caller can mistake it for a wiring point.
    @Contract
    void setWindowProbe(Consumer<Window> newProbe) {
        windowProbe = newProbe;
    }

    @Contract
    private void probe(Window window) {
        windowProbe.accept(window);
    }

    /// Verified consensus authority, independent of desired provider capacity. Empty means no evidence.
    public org.pragmatica.lang.Unit setInstalledVotersSupplier(Supplier<Set<NodeId>> supplier) {
        installedVotersSupplier.set(some(supplier));

        return org.pragmatica.lang.Unit.unit();
    }

    private record QuorumEvidence(boolean safe, boolean fullyObserved, int threshold) {}

    /// Unwired fixtures retain their legacy capacity model; a wired empty authority fails closed.
    private QuorumEvidence quorumEvidence(Set<NodeId> currentMembers, int desiredCapacity) {
        return installedVotersSupplier.get()
                                      .map(supplier -> installedQuorumEvidence(currentMembers,
                                                                               supplier.get()))
                                      .or(() -> new QuorumEvidence(currentMembers.size() >= quorumThreshold(desiredCapacity),
                                                                   false,
                                                                   quorumThreshold(desiredCapacity)));
    }

    private static QuorumEvidence installedQuorumEvidence(Set<NodeId> currentMembers, Set<NodeId> installed) {
        int threshold = quorumThreshold(installed.size());
        long present = installed.stream().filter(currentMembers::contains).count();

        return new QuorumEvidence(!installed.isEmpty() && present >= threshold,
                                  !installed.isEmpty() && present == installed.size(),
                                  threshold);
    }

    /// Observability — whether this instance currently holds the leader lease.
    public boolean isLeader() {
        return isLeader.get();
    }

    /// Observability — whether the provisioning latch has armed. Starts `false`; latches
    /// `true` the first reconcile pass that observes the cluster at configured quorum
    /// (a majority of verified installed voter identities is counted, `configuredCoreCount >=
    /// 1`); never resets within a leader term. While unarmed, provisioning is suppressed.
    public boolean isArmedForProvisioning() {
        return armedForProvisioning.get();
    }

    /// Observability — whether the reached-full-membership latch has set. Starts `false`; latches
    /// `true` the first reconcile pass that observes the cluster at FULL configured membership
    /// (`clusterMembershipCount >= configuredCoreCount`, `configuredCoreCount >= 1`), sampled
    /// full-membership history, or all members of a nonempty verified installed electorate. The
    /// installed electorate establishes formation independently of target changes. Also latches on a
    /// RE-ELECTION activation (leader term > 1); never resets within a leader term. While `false`
    /// provisioning is suppressed (Bug C cold-start guard — replaces the buggy timer-anchored
    /// grace; membership-unification-spec P5).
    public boolean isReachedFullMembership() {
        return reachedFullMembership.get();
    }

    /// TEST observation only: whether the last ask of the core scaling hold was held (read by the surplus follow-up to name its pass line once).
    boolean isSurplusHoldNoted() {
        return surplusHoldNoted.get();
    }

    /// TEST observation only: how many of the follow-up timers (sweep, deficit, drain grace, surplus) hold a pending handle.
    long pendingTimerCount() {
        return Stream.of(inFlightSweepHandleRef,
                         deficitFollowUpHandleRef,
                         drainGraceReEvalHandleRef,
                         surplusFollowUpHandleRef)
                     .filter(slot -> isPending(slot.get()))
                     .count();
    }

    /// Observability — number of in-flight provisioning records this leader is tracking.
    public int inFlightProvisioningCount() {
        return inFlightProvisioning.size();
    }

    /// #1055: whether [`#inFlightProvisioningCount`] already includes the replacements inherited from the prior leader. False before
    /// `activate` has seeded them and after `deactivate`; a zero count means "none in flight" only while this is true.
    public boolean inFlightSeeded() {
        return seededLifetime.get() == lifetime.get();
    }

    private OperatorWarningSink warningSink() {
        return ctm.operatorWarningSink();
    }

    /// #1055: `asker`'s answer for one pass of a surplus-drain site: what blocks the drain it wants, or none. Both sites answer here, so
    /// one blocked episode raises one operator warning ([`SurplusDrainBlocks`]). A node that does not lead has no surplus to judge, so its
    /// answer is dropped.
    public Unit noteSurplusDrainBlock(ClusterTopologyManager.ScalingAsker asker, Option<SurplusDrainBlock> block) {
        return isLeader.get()
               ? surplusDrainBlocks.answer(asker, block, timeSource.nanoTime())
               : unit();
    }

    /// Provisioning-stickiness fix — the set of in-flight provisioning ids this leader currently
    /// tracks. Fed to the metrics ping's `dispatchedNodes` (via
    /// `ClusterSyncContext.setDispatchedNodesSupplier`) so followers retain it and a new leader can
    /// seed from it. Read-only snapshot.
    public Set<NodeId> inFlightProvisioningKeys() {
        return Set.copyOf(inFlightProvisioning.keySet());
    }

    /// Provisioning-stickiness fix — inject the supplier of the prior leader's STICKILY-retained
    /// dispatched set, consulted on leadership gain ([`#activate()`]) to seed `inFlightProvisioning`.
    /// `AetherNode` wires this to `ClusterSyncCollector::retainedDispatchedNodes`. `null` resets to
    /// the empty-set default (no seed).
    @Contract
    public void setRetainedDispatchedSupplier(Supplier<Set<NodeId>> supplier) {
        retainedDispatchedSupplier.set(supplier == null
                                       ? Set::of
                                       : supplier);
    }

    /// Inject the slice-ownership predicate consulted during drain-victim selection (the
    /// slice-owner-demotion ordering). `AetherNode` wires this to the deployment layer's authoritative
    /// `NodeId → active slices` source so a node currently serving load is drained as scale-down /
    /// over-provision surplus only when non-owners cannot cover it (#1488). `null` resets to the
    /// "owns nothing" default (no node demoted) so the reconciler degrades to the
    /// ephemeral-preference half alone when no real source is wired. See the [`#ownsActiveSlices`] field doc for the layering rationale.
    @Contract
    public void setOwnsActiveSlices(Predicate<NodeId> predicate) {
        ownsActiveSlices.set(predicate == null
                             ? id -> false
                             : predicate);
    }

    /// Inject the surge set: members the surplus path must not count as surplus because a committed replacement pairing
    /// brought them in on purpose (#1543). `null` resets to "no surge".
    /// What the surge supplier reports now: the replacement pairings' nodes this reconciler counts as capacity. Read-only, for the
    /// boot test that pins the node's wiring.
    public Set<NodeId> surgeReplacementsView() {
        return surgeReplacements.get()
                                .get();
    }

    @Contract
    public void setSurgeReplacements(Supplier<Set<NodeId>> supplier) {
        surgeReplacements.set(supplier == null
                              ? Set::of
                              : supplier);
    }

    /// Inject the drain-availability guard consulted for slice-owner drain candidates (#1488 owner
    /// ruling). `AetherNode` wires this to the KV-backed minAvailable check so an owner whose removal
    /// would drop a hosted slice below its `minAvailable` ACTIVE instances on the remaining nodes is
    /// never drained. `null` resets to the "always permits" default. See the [`#sliceDrainGuard`]
    /// field doc.
    @Contract
    public void setSliceDrainGuard(BiFunction<NodeId, Set<NodeId>, Option<DrainRefusal>> guard) {
        sliceDrainGuard.set(guard == null
                            ? LeaderReconciler::permitsEveryDrain
                            : guard);
    }

    /// What the slice-ownership predicate answers now, over the row source `AetherNode` wired. Read-only, for the boot test that pins which
    /// row source the drain-victim ordering reads (F5a, know `63ff3388bd`): under FSM2 the legacy scan sees no rows and answers `false`.
    public Predicate<NodeId> ownsActiveSlicesView() {
        return ownsActiveSlices.get();
    }

    /// What the drain-availability guard answers now, over the row source `AetherNode` wired. Read-only, for the same boot test as
    /// [`#ownsActiveSlicesView`]: under FSM2 the legacy scan sees no rows and the guard never refuses.
    public BiFunction<NodeId, Set<NodeId>, Option<DrainRefusal>> sliceDrainGuardView() {
        return sliceDrainGuard.get();
    }

    /// The surplus-drain candidates the drain choke point refuses now, with the cause each was last refused for. Read-only observable
    /// state (#3439): empty when every candidate may be drained.
    public Map<NodeId, String> drainRefusalsView() {
        return drainRefusals.view();
    }

    /// A refusal of a surplus-drain candidate, on its transition. The node is not drained and not dropped: the next pass asks again.
    private void warnDrainRefused(NodeId node, Cause cause) {
        log.warn("LeaderReconciler surplus drain of {} was refused: {}; it is not drained, and is asked again on the next pass",
                 node,
                 cause.message());
    }

    /// The default [`#sliceDrainGuard`]: no refusal, so ownership ordering alone decides.
    private static Option<DrainRefusal> permitsEveryDrain(NodeId candidate, Set<NodeId> remainingNodes) {
        return none();
    }

    /// Observability — the one-shot leader-activation delay, computed once as
    /// `nttDepartureTimeout × 1.5`.
    public TimeSpan leaderActivationDelay() {
        return leaderActivationDelay;
    }

    /// Observability — the cold-start provisioning grace window (`nttDepartureTimeout × 1.5`).
    /// Provisioning is suppressed until this long after the arm-latch first armed.
    public TimeSpan provisioningGraceWindow() {
        return provisioningGraceWindow;
    }

    /// Observability — the deficit debounce window (`nttDepartureTimeout`). A deficit must persist
    /// at least this long (past the grace window) before provisioning fires.
    public TimeSpan deficitDebounceWindow() {
        return deficitDebounceWindow;
    }

    /// Observability — the drain-safety grace window (`nttDepartureTimeout × 2`). A surplus-drain
    /// victim whose membership age ([`CoreMembershipSource#memberAgeMs`]) is below this window is never
    /// selected; an all-young candidate pool defers the drain (WARN + one follow-up reconcile).
    public TimeSpan drainSafetyGraceWindow() {
        return drainSafetyGraceWindow;
    }

    /// Observability — read-only snapshot of the in-flight provisioning map: each tracked id to the
    /// `timeSource.nanoTime()` it is aged from (dispatch; for an entry inherited from a prior leader, its
    /// mint time where the node id carries one, else inheritance — see [`#inheritedEntry`]).
    /// Stage 6 will surface this through metrics.
    public Map<NodeId, Long> inFlightProvisioningSnapshot() {
        return inFlightProvisioning.entrySet()
                                   .stream()
                                   .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, LeaderReconciler::stampOf));
    }

    private static long stampOf(Map.Entry<NodeId, InFlightEntry> entry) {
        return entry.getValue()
                    .sinceNanos();
    }

    /// CAS-debounce entry point for an ingress (an event, or a provider answer): schedules on the lifetime of the current term.
    @Contract
    private void triggerReconcile(ReconcileTrigger trigger) {
        triggerReconcile(lifetime.get(), trigger);
    }

    /// CAS-debounce entry point. First trigger schedules a short-debounced reconcile;
    /// concurrent triggers during reconcile-in-flight flag a single follow-up pass. A body re-arms on the lifetime it
    /// received, and a trigger of an ended lifetime does nothing: the check is immediately before the first write of the debounce
    /// state, which a stale body therefore never reaches. A stop that lands between the check and the schedule leaves a state owned by
    /// the ended lifetime, which counts as idle: the next term takes it over, so nothing has to release it.
    @Contract
    private void triggerReconcile(OwnerLifetime life, ReconcileTrigger trigger) {
        probe(Window.TRIGGER_ENTRY);
        if (life.isEnded()) {
            return;
        }

        probe(Window.TRIGGER_BEFORE_DEBOUNCE);
        var seen = debounce.get();

        switch (seen) {
            case Debounce.Pending pending when pending.isLive() -> requestFollowUp(life, trigger, pending);
            case Debounce.Pending _, Debounce.Idle _ -> startDebounce(life, trigger, seen);
        }
    }

    @Contract
    private void requestFollowUp(OwnerLifetime life, ReconcileTrigger trigger, Debounce.Pending seen) {
        if (!debounce.compareAndSet(seen, seen.withFollowUp())) {
            triggerReconcile(life, trigger);
        }
    }

    @Contract
    private void startDebounce(OwnerLifetime life, ReconcileTrigger trigger, Debounce seen) {
        var next = Debounce.Pending.pending(life, trigger);

        if (!debounce.compareAndSet(seen, next)) {
            triggerReconcile(life, trigger);

            return;
        }

        life.schedule(this::runDebouncedReconcile, DEBOUNCE_DELAY);
    }

    @Contract
    private void runDebouncedReconcile(OwnerLifetime life) {
        probe(Window.BODY_START);
        runReconcileBody(life, pendingTriggerOf(life));
        finishDebounce(life);
    }

    private ReconcileTrigger pendingTriggerOf(OwnerLifetime life) {
        return switch (debounce.get()) {
            case Debounce.Pending pending when pending.owner() == life -> pending.trigger();
            case Debounce.Pending _, Debounce.Idle _ -> ReconcileTrigger.NTT_FIRE;
        };
    }

    /// A body only releases the state its own lifetime owns: a state taken over by the next term is left alone, so no stale
    /// body clears the next term's flag. A follow-up requested during the pass starts the next debounce.
    @Contract
    private void finishDebounce(OwnerLifetime life) {
        var seen = debounce.get();

        if (! (seen instanceof Debounce.Pending pending) || pending.owner() != life) {
            return;
        }

        if (!debounce.compareAndSet(pending, Debounce.IDLE)) {
            finishDebounce(life);

            return;
        }

        if (pending.followUpRequested()) {
            triggerReconcile(life, ReconcileTrigger.NTT_FIRE);
        }
    }

    /// The one gate of an effect of a body (a write to a field another term reads, a call into the manager that writes, an arm of the
    /// scheduler, a dispatch): the body acts only while its OWN term is live and this node leads. Read immediately before the effect, with
    /// nothing effectful between the read and the effect. A body of an ended term finds its own lifetime ended whatever a later term
    /// has set; a body on the non-leader lifetime (a quorum-loss intent reconciles without leadership) finds no leadership. Effects
    /// that pass through this gate are refused to such a body. Three term-scoped writes do not pass through it yet (#3777): the
    /// `pairedDeparted` removal in `departedVoters`, the `durableConfirmedSince` stamps in `countedDurable` (written by the non-leader
    /// pass too), and the `armOnce` slot compare-and-set after the schedule.
    private boolean mayAct(OwnerLifetime life) {
        return ! life.isEnded() && isLeader.get();
    }

    @Contract
    private void onActivationDelayFire(OwnerLifetime life) {
        probe(Window.BODY_START);
        if (!mayAct(life)) {
            return;
        }

        log.info("LeaderReconciler activated (leadership gained) at nanoTime={}", timeSource.nanoTime());
        runReconcileBody(life, ReconcileTrigger.LEADER_ACTIVATION);
    }

    /// Single reconcile pass. Derives `clusterMembershipCount` and the current member set
    /// from [`PresenceSampler#currentMembers`], latches [`#reachedFullMembership`] on first
    /// observed full configured membership, then gates provisioning behind `quorumSafe &&
    /// armedForProvisioning && reachedFullMembership && deficitDebounced` (identity-aware rule —
    /// membership-unification-spec P5). Provisioning is suppressed until the latch reaches full
    /// membership so a deficit during initial formation / slow join never spawns phantom
    /// replacements for still-joining configured peers (Bug C); once full, the only remaining
    /// time-gate is the deficit-debounce. Draining is independently protected by a HARD FLOOR in
    /// [`#computePeersToDrain`]: it never drains confirmed members below `configuredCoreCount`
    /// in a single pass, so an `effective` count inflated by in-flight placeholders (a
    /// requested-but-not-joined replacement) can never trigger a quorum-dissolving drain of a
    /// healthy core node.
    @Contract
    private void runReconcileBody(OwnerLifetime life, ReconcileTrigger trigger) {
        var now = timeSource.nanoTime();

        evictInFlightPastCeiling(life, now);
        // #1055: read BEFORE the members: a suspect that dies between the two reads is still counted below, so its doubt must be known.
        var suspectedBeforeMembers = coreMembership.suspectedCores().get();
        // Core-scoped membership (Wave 2 / W2): only CORE-role counted members enter every
        // count below (deficit vs configuredCoreCount, quorum-safety, drain-victim pool,
        // in-flight fulfillment). A worker can neither fill a core deficit arithmetically nor
        // be drained to resolve a core surplus.
        var currentMembers = coreMembership.coreMembers().get();
        // Identity-match clear (provision-fulfillment signal). With the completed
        // "boot under the leader-supplied id" contract, the in-flight provisioning key is the
        // EXACT id the replacement boots under, so once that id appears in `currentMembers` the
        // provision is fulfilled — the node joined under its minted identity and is now a
        // confirmed member. Removing it here keeps the in-flight map promptly accurate (it no
        // longer lingers in the union), so membership presence is the authoritative fulfillment
        // signal; the provider-state poll and the per-source ceiling eviction above (#1049) remain the
        // backstop for provisions that never arrive (failed boot). This runs BEFORE computing `effective`/effectiveCapacity
        // so a fulfilled id is never double-counted in the union.
        currentMembers.forEach(member -> settleJoinedPlaceholder(life, member));
        var clusterMembershipCount = currentMembers.size();
        var configuredCoreCount = configuredCoreCountSupplier.getAsInt();
        var authorityEvidence = quorumEvidence(currentMembers, configuredCoreCount);
        // Effective capacity is the SIZE OF THE UNION of confirmed members and in-flight
        // provisioning placeholders — NOT their sum (safety-critical). The identity-match clear
        // above already removes any in-flight key that has become a confirmed member, so a
        // just-booted replacement no longer lingers in both buckets; the union-dedup remains as
        // belt-and-suspenders for the brief window between the membership view and this clear.
        // Summing the two sizes would double-count, inflating `effective` above the configured
        // core count and tricking the drain path into believing there is a surplus — which then
        // drains a healthy core node, drops the cluster below quorum, and dissolves it.
        // Deduplicating by NodeId counts each node exactly once.
        var effective = effectiveCapacity(currentMembers);
        // Arm-after-first-quorum latch (Bug C; membership-unification-spec P5 — identity-aware
        // reconciler, approximated by a quorum latch). Latch true the first time the cluster is
        // observed at installed-electorate QUORUM (not desired capacity); never resets. Arming at quorum
        // rather than full `configuredCoreCount` lets a quorum-holding leader auto-heal after a
        // multi-node kill where only the survivors remain and the dead peers (restart:"no") never
        // return — the process never re-observes full membership, so a full-count latch wedges
        // forever. A quorum-holding elected leader has by definition passed cold-start formation,
        // so a sustained sub-full deficit means departure, not slow-join. The cold-start phantom-
        // provisioning window is bounded by the leader-activation reconcile delay
        // (nttDepartureTimeout × 1.5), by which time formation has completed. configuredCoreCount
        // must be >= 1 to be armable.
        if (mayAct(life) && configuredCoreCount >= 1 && authorityEvidence.safe()) {
            if (armedForProvisioning.compareAndSet(false, true)) {
                log.info("Provisioning ARMED at nanoTime={} (clusterMembershipCount={}, configuredCoreCount={}, quorumThreshold={})",
                         now,
                         clusterMembershipCount,
                         configuredCoreCount,
                         authorityEvidence.threshold());
            }
        }
        // A current verified CORE set can reach the old target before the asynchronous sampler.
        // Latch that evidence now: a subsequent operator increase must not move the formation
        // threshold beyond an already-formed cluster. The installed electorate also establishes
        // formation when target updates coalesce before any pass observes the old desired count.
        // Sampled history still covers departure before
        // the first reconcile. OBSERVED/unknown-role peers contribute to neither current core count.
        if (mayAct(life) && configuredCoreCount >= 1 && (authorityEvidence.fullyObserved() || clusterMembershipCount >= configuredCoreCount || presenceSampler.peakMembershipCount() >= configuredCoreCount)) {
            if (reachedFullMembership.compareAndSet(false, true)) {
                log.info("Reached full membership at nanoTime={} (peakMembershipCount={}, configuredCoreCount={})",
                         now,
                         presenceSampler.peakMembershipCount(),
                         configuredCoreCount);
            }
        }
        // Quorum-safety guard (spec §7.2, §I5; sub-quorum-must-dissolve). A sub-quorum
        // leader cannot distinguish "the majority died" from "I am the isolated minority",
        // so it MUST NOT provision replacements — a partitioned minority that provisioned
        // would spawn a phantom split-brain cluster. Below confirmed quorum the leader does
        // nothing (no provision AND no drain); QuorumLossDetector's §8 self-drain dissolves
        // the minority. The observability intent is still emitted so operators see the
        // suppressed pass.
        // TODO(2c-α.3): tighten the quorum signal to the QUIC-confirmed
        //   QuorumLossDetector.isBelowThreshold() once ClusterConfigValue.coreCount is wired
        //   into the watcher (currently dormant — configuredCoreCount unset). The SWIM
        //   membership count used here has a brief stale window post-partition (spec §11
        //   residual edge, self-corrected by self-drain).
        // Deficit-edge tracking (debounce anchor). Update BEFORE the provisioning decision so the
        // gate sees the freshest run-length: set the leading-edge timestamp when a deficit first
        // appears, clear it the moment the deficit resolves. A transient reconnect dip clears the
        // anchor; a genuine departure lets it age.
        updateDeficitAnchor(life, now, effective, configuredCoreCount);
        // #578-review Issue 9: read the operator's kill switch ONCE per pass and thread it through —
        // it is the one flippable input to this decision (the two latches below are monotonic, so
        // re-reading them can't disagree with themselves mid-pass). Re-querying ctm.isAutoHealEnabled()
        // separately at each of the three sites below let a same-pass toggle make the decision, the
        // log line, and the #336 snapshot disagree about why a deficit went unfilled.
        var autoHealEnabled = ctm.isAutoHealEnabled();
        var quorumSafe = authorityEvidence.safe();
        var provisioningPermitted = quorumSafe && provisioningAllowed(now,
                                                                      effective,
                                                                      configuredCoreCount,
                                                                      autoHealEnabled);

        logProvisioningDecision(now,
                                trigger,
                                currentMembers,
                                effective,
                                configuredCoreCount,
                                quorumSafe,
                                provisioningPermitted,
                                autoHealEnabled);
        captureProvisioningDecision(life,
                                    now,
                                    trigger,
                                    effective,
                                    configuredCoreCount,
                                    quorumSafe,
                                    provisioningPermitted,
                                    autoHealEnabled);
        trackDurableStall(life, now, currentMembers, effective, configuredCoreCount, provisioningPermitted);
        var peersToProvision = provisioningPermitted
                               ? computePeersToProvision(configuredCoreCount, effective)
                               : Set.<NodeId> of();
        var peersToDrain = quorumSafe
                           ? computePeersToDrain(life,
                                                 currentMembers,
                                                 suspectedBeforeMembers,
                                                 configuredCoreCount,
                                                 effective)
                           : Set.<NodeId> of();

        dispatchProvisionActions(life, now, peersToProvision, currentMembers);
        dispatchDrainActions(life, peersToDrain);
        // Restart the debounce clock once we ACT on a deficit. The just-dispatched in-flight
        // placeholder makes `effective` meet target on the next pass (anchor would reset anyway),
        // but if the placeholder dies and the raw deficit re-opens with NO intervening at-target
        // pass to reset the anchor, a stale anchor would let the re-opened deficit provision
        // instantly — re-introducing the storm the debounce guards against. Resetting here forces
        // every fresh deficit run to re-age past the debounce window before the next provision.
        if (!peersToProvision.isEmpty() && mayAct(life)) {
            deficitSinceNanos = UNSET_NANOS;
        }
        // Deficit-convergence follow-up (H1 / #257 completion — generalizes Fix 2). Armed off the
        // RAW confirmed-member deficit, deliberately ignoring in-flight placeholders: a pass that
        // dispatched (or is masked by in-flight) is only PENDING-resolved, so the follow-up keeps
        // re-checking until the replacement actually JOINS (or its in-flight entry is dropped — a
        // provider-reported failure or deletion, or the ceiling — and the deficit re-provisions). This also covers WITHIN_DEBOUNCE / quorum-unsafe / cold-start
        // suppressed passes — without it, deaths during a post-churn lull with an UNCHANGED
        // configured size never re-poke the reconciler (live-gate: a deficit sat past the 600s
        // window, then healed in 13s once poked). Runs AFTER the anchor reset above so a
        // just-dispatched pass arms on the full-window branch.
        armDeficitFollowUpIfNeeded(life, now, currentMembers.size(), configuredCoreCount);
        // Surplus-convergence follow-up (#331 — symmetric with the deficit follow-up above). Armed
        // off the post-dispatch effective surplus: a pass that dispatched a drain is only
        // PENDING-resolved (the victims leave membership asynchronously via the DRAIN command +
        // grace-terminate backstop, and a drained node's departure fires no surplus-detecting SWIM
        // edge), and a floor-capped pass could only drain part of the surplus. Either way the
        // surplus is stable-state — nothing else re-pokes the reconciler — so this keeps
        // re-checking at debounce spacing until the effective count converges DOWN to the
        // configured target. Bounded: it arms only while a surplus persists and stops the moment it
        // closes. Runs alongside the deficit follow-up; the two are mutually exclusive per pass
        // (a cluster is either over- or under-target, never both).
        armSurplusFollowUpIfNeeded(life, effective, configuredCoreCount);
        var intent = ReconcileIntent.reconcileIntent(now,
                                                     trigger,
                                                     clusterMembershipCount,
                                                     configuredCoreCount,
                                                     peersToProvision.size(),
                                                     peersToDrain.size(),
                                                     inFlightProvisioning.size());

        reconcileListener.accept(intent);
    }

    /// Maintain the deficit-run leading-edge timestamp ([`#deficitSinceNanos`]). On the
    /// non-deficit→deficit edge, record `now` (start of a candidate deficit run). Whenever the
    /// deficit is absent (`effective >= configuredCoreCount`), reset to [`#UNSET_NANOS`] so a
    /// transient dip never accumulates debounce age across an intervening recovery.
    @Contract
    private void updateDeficitAnchor(OwnerLifetime life, long now, int effective, int configuredCoreCount) {
        if (!mayAct(life)) {
            return;
        }

        if (effective < configuredCoreCount) {
            if (deficitSinceNanos == UNSET_NANOS) {
                deficitSinceNanos = now;
            }
        } else {
            deficitSinceNanos = UNSET_NANOS;
        }
    }

    /// Provisioning gate (four AND-ed conditions; provisioning fires only when ALL hold):
    /// (0) the operator has not disabled auto-heal ([`ClusterTopologyManager#isAutoHealEnabled`]) —
    /// #603: this used to have exactly one reader (the status route), so `aether cluster topology
    /// auto-heal disable` reported success and changed nothing here. Checked first because it is
    /// the operator's explicit kill switch and should short-circuit ahead of the formation latches;
    /// (1) the arm-after-first-quorum latch has armed (Bug C — never provision for a configured
    /// peer still joining during formation); (2) the cluster has been OBSERVED at full configured
    /// membership ([`#reachedFullMembership`]) — the cold-start-over signal is a FACT, not a timer.
    /// While the cluster is still climbing to target during formation a deficit may be a
    /// slow-joining configured peer, so provisioning is suppressed; once full has been seen (or this
    /// leader was re-elected onto an already-formed cluster), a deficit is a departure;
    /// (3) the deficit has persisted past the debounce window (`now - deficitSinceNanos >=
    /// deficitDebounceWindow`, == nttDepartureTimeout) — a single transient pass below configured
    /// never provisions, only a sustained deficit (a real departure) does. The latch is one-time
    /// (never reset within a leader term); debounce is per-deficit-run (reset on recovery), so
    /// genuine later auto-heal is never permanently suppressed.
    private boolean provisioningAllowed(long now, int effective, int configuredCoreCount, boolean autoHealEnabled) {
        return autoHealEnabled
               && armedForProvisioning.get()
               && reachedFullMembership.get()
               && deficitDebounced(now, effective, configuredCoreCount);
    }

    private boolean deficitDebounced(long now, int effective, int configuredCoreCount) {
        return effective < configuredCoreCount
               && deficitSinceNanos != UNSET_NANOS
               && now - deficitSinceNanos >= deficitDebounceWindow.nanos();
    }

    /// Operator-facing INFO trace (one line per reconcile pass that has a deficit OR a permitted
    /// provision OR a `CONFIG_CHANGE` / `DEFICIT_FOLLOW_UP` / `SURPLUS_FOLLOW_UP` trigger; healthy
    /// at-target no-op passes are NOT logged, bounding volume — `CONFIG_CHANGE` passes are
    /// operator-rate and the `DEFICIT_FOLLOW_UP` / `SURPLUS_FOLLOW_UP` convergence passes are
    /// debounce-window-spaced and deficit-/surplus-bounded, all always logged so a config-driven
    /// scale and the two convergence loops leave `trigger=` evidence even when the pass resolves as
    /// a surplus drain, an in-flight-masked wait, or a no-op (H1 / #257, #331). Records the full
    /// provisioning-decision context so a Docker run can pin exactly why no replacement is
    /// provisioned after a kill: trigger, membership count + member ids, effective capacity,
    /// configured core count, the arm latch, the reached-full-membership latch, deficit age, quorum
    /// safety, and the precise suppression REASON. Pure logging — computes deficitAgeMs locally,
    /// mutates no state, alters no control flow.
    @Contract
    private void logProvisioningDecision(long now,
                                         ReconcileTrigger trigger,
                                         Set<NodeId> currentMembers,
                                         int effective,
                                         int configuredCoreCount,
                                         boolean quorumSafe,
                                         boolean provisioningPermitted,
                                         boolean autoHealEnabled) {
        var hasDeficit = effective < configuredCoreCount;
        var alwaysLoggedTrigger = trigger == ReconcileTrigger.CONFIG_CHANGE || trigger == ReconcileTrigger.DEFICIT_FOLLOW_UP || trigger == ReconcileTrigger.SURPLUS_FOLLOW_UP;

        if (!hasDeficit && !provisioningPermitted && !alwaysLoggedTrigger) {
            return;
        }
        // #3324: a held core surplus re-runs the follow-up pass indefinitely; the line was logged on the pass that began the hold.
        if (trigger == ReconcileTrigger.SURPLUS_FOLLOW_UP && surplusHoldNoted.get()) {
            return;
        }

        log.info("LeaderReconciler pass: trigger={} clusterMembershipCount={} peakMembershipCount={} members={} effective={} configuredCoreCount={} armedForProvisioning={} reachedFullMembership={} deficitAgeMs={} quorumSafe={} reason={}",
                 trigger,
                 currentMembers.size(),
                 presenceSampler.peakMembershipCount(),
                 currentMembers,
                 effective,
                 configuredCoreCount,
                 armedForProvisioning.get(),
                 reachedFullMembership.get(),
                 deficitAgeMs(now),
                 quorumSafe,
                 suppressionReason(effective, configuredCoreCount, quorumSafe, provisioningPermitted, autoHealEnabled));
    }

    /// A deficit held open only by committed allocations (AWAITING_DURABLE_CAPACITY) is an operator-attention situation once it outlasts the
    /// join grace: a provider-confirmed allocation stops counting then, so only an uncertain create can still hold it, and nothing but the
    /// operator resolves that one. Raised once per run and closed by the recovery when durable allocations no longer cover the deficit. The
    /// state is per reconciler instance: a new leader starts a new run, and re-raises if the stall is still there.
    /// The second check of the warning effect: a body already past its wrapper's read when the term ended raises nothing, and leaves
    /// the raised-state the stop reset alone (a warning raised after the reset would stay latched into the next term).
    @Contract
    private void trackDurableStall(OwnerLifetime life,
                                   long now,
                                   Set<NodeId> currentMembers,
                                   int effective,
                                   int configuredCoreCount,
                                   boolean provisioningPermitted) {
        if (!mayAct(life)) {
            return;
        }

        var awaiting = !provisioningPermitted && effective >= configuredCoreCount && durableCoversDeficit(currentMembers,
                                                                                                          configuredCoreCount);

        if (!awaiting) {
            closeDurableStall();

            return;
        }

        if (awaitingDurableSinceNanos == UNSET_NANOS) {
            awaitingDurableSinceNanos = now;
        }

        if (!durableStallRaised && now - awaitingDurableSinceNanos >= joinGraceWindow.nanos()) {
            durableStallRaised = true;
            OperatorWarnings.raise(log,
                                   ctm.operatorWarningSink(),
                                   OperatorWarningCode.CORE_CAPACITY_AWAITING_DURABLE,
                                   DURABLE_STALL_SUBJECT,
                                   "The core deficit is held open by committed allocations that never joined ({} configured, {} counted); no replacement is created while an uncertain create is unresolved: verify at the provider and resolve the allocation",
                                   configuredCoreCount,
                                   effective);
        }
    }

    @Contract
    private void closeDurableStall() {
        awaitingDurableSinceNanos = UNSET_NANOS;
        if (durableStallRaised) {
            durableStallRaised = false;
            OperatorWarnings.raise(log,
                                   ctm.operatorWarningSink(),
                                   OperatorWarningCode.CORE_CAPACITY_DURABLE_RESOLVED,
                                   DURABLE_STALL_SUBJECT,
                                   "Durable allocations no longer hold the core deficit open");
        }
    }

    /// Age in milliseconds of the current deficit run (`now - deficitSinceNanos`), or `-1` when no
    /// deficit run is in progress. Pure logging computation.
    private long deficitAgeMs(long now) {
        if (deficitSinceNanos == UNSET_NANOS) {
            return -1L;
        }

        return (now - deficitSinceNanos) / 1_000_000L;
    }

    /// Precise suppression reason for the decision log. `NONE_PROVISIONING` when a provision is
    /// permitted; otherwise the first failing gate in evaluation order. Pure logging computation.
    /// `autoHealEnabled` is the caller's single per-pass read of [`ClusterTopologyManager
    /// #isAutoHealEnabled`] (#578-review Issue 9) — never re-queried here, so this always agrees
    /// with the actual gate decision even if the operator flips the flag mid-pass.
    private String suppressionReason(int effective,
                                     int configuredCoreCount,
                                     boolean quorumSafe,
                                     boolean provisioningPermitted,
                                     boolean autoHealEnabled) {
        if (provisioningPermitted) {
            return "NONE_PROVISIONING";
        }

        if (effective >= configuredCoreCount) {
            return durableCoversDeficit(coreMembership.coreMembers().get(),
                                        configuredCoreCount)
                   ? "AWAITING_DURABLE_CAPACITY"
                   : "NO_DEFICIT";
        }

        if (!quorumSafe) {
            return "NOT_QUORUM_SAFE";
        }

        if (!autoHealEnabled) {
            return "AUTO_HEAL_DISABLED";
        }

        if (!armedForProvisioning.get()) {
            return "NOT_ARMED";
        }

        if (!reachedFullMembership.get()) {
            return "COLD_START_NOT_FULL";
        }

        return "WITHIN_DEBOUNCE";
    }

    /// #336 observability — capture the END-of-pass provisioning-decision context into
    /// [`#lastProvisioningDecision`] so the management API can answer "why is this deficit not
    /// being filled?" without log-scraping. Computes the SAME values [`#logProvisioningDecision`]
    /// traces — `countedCoreMembers` from [`CoreMembershipSource#coreMembers`], `reason` from
    /// [`#suppressionReason`], `deficitAgeMs` from [`#deficitAgeMs`], and the two one-way latches —
    /// reusing the existing helpers (no divergent re-derivation). Pure side-effect setter: written
    /// once per pass, read by no decision logic, alters no control flow.
    @Contract
    private void captureProvisioningDecision(OwnerLifetime life,
                                             long now,
                                             ReconcileTrigger trigger,
                                             int effective,
                                             int configuredCoreCount,
                                             boolean quorumSafe,
                                             boolean provisioningPermitted,
                                             boolean autoHealEnabled) {
        if (!mayAct(life)) {
            return;
        }

        lastProvisioningDecision = new ProvisioningDecisionSnapshot(trigger,
                                                                    configuredCoreCount,
                                                                    coreMembership.coreMembers().get().size(),
                                                                    effective,
                                                                    armedForProvisioning.get(),
                                                                    reachedFullMembership.get(),
                                                                    quorumSafe,
                                                                    deficitAgeMs(now),
                                                                    suppressionReason(effective,
                                                                                      configuredCoreCount,
                                                                                      quorumSafe,
                                                                                      provisioningPermitted,
                                                                                      autoHealEnabled));
    }

    /// Effective cluster capacity = the size of the UNION of confirmed members and in-flight
    /// provisioning placeholders, deduplicated by [`NodeId`]. A node that has joined SWIM but
    /// whose in-flight placeholder has not yet expired is present in both sets; counting it
    /// once (via the union) prevents the inflated-surplus → spurious-drain → quorum-loss
    /// dissolution. Never a sum.
    ///
    /// A provider-CONFIRMED entry still unjoined past [`#joinGraceWindow`] is left out of the union (#1783):
    /// it does not hide the deficit, though it stays in the map until it joins, fails or hits its ceiling.
    ///
    /// **Durable allocations (#1404).** The committed reservations of the capacity ledger join the union on the same terms
    /// (D1, owner ruling): an UNCERTAIN allocation (a create that may have happened) ALWAYS counts, so no second create is
    /// dispatched while the first is unresolved, whatever became of the local in-flight entry. A CONFIRMED allocation (the
    /// provider listed it) counts only while its node is within the join grace, so the #1783 deficit reappears once the grace
    /// has passed. A CONFIRMED allocation the in-flight map still tracks is governed by that entry alone.
    private int effectiveCapacity(Set<NodeId> currentMembers) {
        return capacityUnion(currentMembers, true).size();
    }

    private Set<NodeId> capacityUnion(Set<NodeId> currentMembers, boolean withDurable) {
        var union = new LinkedHashSet<>(currentMembers);
        var now = timeSource.nanoTime();

        inFlightProvisioning.entrySet()
                            .stream()
                            .filter(entry -> entry.getValue()
                                                  .countsTowardCapacity(now, joinGraceWindow))
                            .map(Map.Entry::getKey)
                            .forEach(union::add);
        // #1543: a committed replacement pairing's replacement is capacity on purpose, joined or not yet. Without it, an
        // original that dies before its replacement is a member reads as a deficit and auto-heal provisions a second
        // node for the same seat.
        union.addAll(surgeReplacements.get().get());
        if (withDurable) {
            union.addAll(countedDurable(now));
        }

        return union;
    }

    private Set<NodeId> countedDurable(long nowNanos) {
        var durable = durableProvisioning.get().get();

        durableConfirmedSince.keySet().removeIf(id -> durable.get(id) != DurableAllocation.CONFIRMED);

        return durable.entrySet()
                      .stream()
                      .filter(entry -> countsDurably(entry.getKey(),
                                                     entry.getValue(),
                                                     nowNanos))
                      .map(Map.Entry::getKey)
                      .collect(Collectors.toUnmodifiableSet());
    }

    private boolean countsDurably(NodeId id, DurableAllocation allocation, long nowNanos) {
        return switch (allocation) {
            case UNCERTAIN -> true;
            case CONFIRMED -> !inFlightProvisioning.containsKey(id) && withinJoinGrace(id, nowNanos);
        };
    }

    private boolean withinJoinGrace(NodeId id, long nowNanos) {
        var firstSeen = durableConfirmedSince.computeIfAbsent(id, _ -> nowNanos);
        var elapsedMs = Math.max(TimeUnit.NANOSECONDS.toMillis(nowNanos - firstSeen), mintAgeMs(id));

        return elapsedMs <= joinGraceWindow.millis();
    }

    /// True when durable allocations alone close an otherwise open deficit: the provisioning decision reports
    /// AWAITING_DURABLE_CAPACITY rather than NO_DEFICIT.
    private boolean durableCoversDeficit(Set<NodeId> currentMembers, int configuredCoreCount) {
        return capacityUnion(currentMembers, false).size() < configuredCoreCount;
    }

    /// How the capacity ledger stands behind a committed core allocation.
    public enum DurableAllocation {
        /// The create may have happened and was never confirmed.
        UNCERTAIN,
        /// The provider listed the instance.
        CONFIRMED
    }

    /// #1404 — inject the supplier of committed core allocations (the capacity ledger's, minus the installed electorate).
    /// `AetherNode` wires it to the lifecycle's `allocatedNodes`. `null` resets to the empty default.
    @Contract
    public void setDurableProvisioningSupplier(Supplier<Map<NodeId, DurableAllocation>> supplier) {
        durableProvisioning.set(supplier == null
                                ? Map::of
                                : supplier);
    }

    /// Simple-majority quorum threshold over the configured core size — same formula as
    /// [`QuorumLossDetector`] and `ClusterTopologyManagerRecord.quorumThreshold`
    /// (`configured / 2 + 1`). A configured count `< 1` is treated as `1` (a single-node
    /// cluster is its own quorum) so the guard never blocks the trivial bootstrap case.
    private static int quorumThreshold(int configuredCoreCount) {
        return configuredCoreCount < 1
               ? 1
               : configuredCoreCount / 2 + 1;
    }

    /// Compute the set of synthetic placeholder NodeIds representing each missing slot
    /// the reconciler should request a provision for. The reconciler owns peer selection
    /// — observers only see the count via [`ReconcileIntent#provisionCount`].
    private Set<NodeId> computePeersToProvision(int configuredCoreCount, int effective) {
        if (effective >= configuredCoreCount) {
            return Set.of();
        }

        var gap = configuredCoreCount - effective;
        var placeholders = new LinkedHashSet<NodeId>();

        for (var i = 0; i < gap; i++) {
            placeholders.add(NodeId.randomNodeId(replacementNodeIdPrefix()));
        }

        return Set.copyOf(placeholders);
    }

    /// Cluster-scoped prefix for DOCKER auto-heal replacement ids so a replacement carries the
    /// same `aether-<cluster>-node-` form as its compose-seeded siblings (NodeId ==
    /// container name); for a cloud-backed core the supplier is empty and the prefix is `aether-node`. Delegates unconditionally to
    /// [`ProvisionContext#coreNodeNamePrefix`], which collapses an ABSENT cluster name to the
    /// canonical `aether-node` prefix — never the bare `node` prefix, which would drop the
    /// replacement out of the `aether-<cluster>-node-` family the harness filters key on.
    private String replacementNodeIdPrefix() {
        return ProvisionContext.coreNodeNamePrefix(clusterNameSupplier.get());
    }

    /// Pick drain victims from the observed member set via the Approach-3 selection (slice-owner
    /// demotion + ephemeral-over-configured preference — see [`#selectDrainVictims`]), gated by a
    /// HARD FLOOR (safety-critical, symmetric with the provisioning arm-gate). The reconciler must
    /// NEVER drain a confirmed core member below
    /// `configuredCoreCount` in a single pass — doing so drops the cluster below quorum and
    /// dissolves it. The nominal surplus is `effective - configured`, but drain victims can
    /// only ever come from CONFIRMED members (`currentMembers`); the maximum number safely
    /// drainable is `currentMembers.size() - configuredCoreCount` (clamped at zero). When
    /// `effective` is inflated above the confirmed-member count by in-flight provisioning
    /// placeholders (a replacement that was requested but has not joined), the floor binds
    /// and the drain set shrinks — down to nothing if confirmed members are already at or
    /// below the configured floor.
    ///
    /// Drain-safety grace (Wave 2 defense in depth, #1055): NO victim whose membership age is below
    /// [`#drainSafetyGraceWindow`] is ever drained, whatever its shape (configured seed or EPHEMERAL
    /// CTM-provisioned) and slice ownership — one shield, applied in [`#selectDrainVictims`]. A
    /// just-joined node is in-flight churn (its role labels may still be propagating; a replacement
    /// may be the second of a duplicate mint, #1049), and a DRAIN cannot be undone once delivered.
    /// When the eligible pool cannot cover the surplus, the shortfall is DEFERRED (WARN with the
    /// young ages + one scheduled follow-up reconcile via [`#armDrainGraceReEval`]) rather than
    /// silently dropped. Internal — observers see only the count via
    /// [`ReconcileIntent#drainCount`].
    private Set<NodeId> computePeersToDrain(OwnerLifetime life,
                                            Set<NodeId> currentMembers,
                                            Map<NodeId, CoreHealth> suspectedBeforeMembers,
                                            int configuredCoreCount,
                                            int effectiveWithSurge) {
        var surge = surgeReplacements.get().get().size();
        var effective = effectiveWithSurge - surge;
        var nominalExcess = effective - configuredCoreCount;
        var floorHeadroom = Math.max(0, currentMembers.size() - configuredCoreCount);
        var drainCount = Math.max(0, Math.min(nominalExcess, floorHeadroom));
        // #3324: with auto-heal disabled a surplus core member is not drained on the cluster's own initiative. Asked through the accessor
        // the worker and community gates use, so the hold is raised as the same operator warning. #3358: asked on every quorum-safe pass,
        // with or without a surplus. This is the reconciler's own answer (drain room, surge replacements counted): the voter-excluded
        // retirement answers for its own victims, and `core` closes only when both say nothing is pending. A quorum-unsafe pass does
        // not reach here: it cannot judge a surplus, so its last answer stands until the next quorum-safe pass answers.
        if (!mayAct(life)) {
            return Set.of();
        }

        var held = ctm.scalingHeld(ClusterTopologyManager.coreSubject(),
                                   ClusterTopologyManager.ScalingAsker.RECONCILER,
                                   drainCount > 0);

        if (mayAct(life)) {
            surplusHoldNoted.set(held);
        }
        // #1055: judged AFTER the hold was asked with the real surplus, so a blocked surplus still answers "pending" there and does not
        // close the hold's warning. Commanded drains and the provisioning of a replacement never reach this method, so nothing here gates them.
        var blocked = surplusDrainBlocked(life, suspectedBeforeMembers, drainCount > 0 && !held);
        // #3439: the drain-refusal record lives while a surplus episode that asked is open. A pass with no surplus closes the episode and ends
        // the record; a held (#3324) or blocked (#1055) pass keeps the open episode's entries for the members that remain.
        if (drainCount == 0) {
            drainRefusals.clear();

            return Set.of();
        }

        if (held || blocked) {
            drainRefusals.retainOnly(currentMembers);

            return Set.of();
        }

        var refusals = new ArrayList<DrainRefusal>();
        var victims = selectDrainVictims(currentMembers, drainCount, refusals);

        if (!mayAct(life)) {
            // The term ended mid-pass: the selection may have written after `deactivate` emptied the record, so the record ends here too.
            drainRefusals.clear();

            return Set.of();
        }

        if (victims.size() < drainCount) {
            deferYoungSurplusDrain(life, currentMembers, drainCount - victims.size(), refusals);
        }

        return victims;
    }

    /// #1055: whether a replacement in flight or a suspected core stops the surplus drain this pass wants. `wanted` is false when there is
    /// nothing to drain or the auto-heal hold already stops it. Asked on every pass that judges a surplus, because the answer also ends a
    /// blocked episode; a blocked surplus is asked again by the surplus follow-up ([`#armSurplusFollowUpIfNeeded`]).
    private boolean surplusDrainBlocked(OwnerLifetime life,
                                        Map<NodeId, CoreHealth> suspectedBeforeMembers,
                                        boolean wanted) {
        var block = wanted
                    ? SurplusDrainBlock.surplusDrainBlock(inFlightProvisioning.size(),
                                                          SurplusDrainBlock.suspectedInEither(suspectedBeforeMembers,
                                                                                              coreMembership.suspectedCores()
                                                                                                            .get()))
                    : Option.<SurplusDrainBlock> none();

        if (mayAct(life)) {
            noteSurplusDrainBlock(ClusterTopologyManager.ScalingAsker.RECONCILER, block);
        }

        return block.isPresent();
    }

    /// Victim selection (Approach 3 — slice-owner demotion + ephemeral preference, leader never).
    /// Orderings applied in turn, then a stable cap at `drainCount`:
    ///
    /// 1. **Slice-owner demotion** ([`#ownsActiveSlices`], #1488): a node currently serving /
    ///    owning active deployed slices is drawn from ONLY after every eligible non-owner — slice
    ///    ownership LOWERS a node's preference, it never excludes it. Preferring non-owners keeps a
    ///    scale-down from moving slices it does not have to move (the 7→5 scale-down 96%-error
    ///    incident). Excluding owners outright was the #1488 defect: once every member hosted a
    ///    slice (an autoscaler scale-up under load puts an instance on each node) the pool was empty
    ///    on every pass and the surplus was deferred forever.
    /// 2. **Availability guard on owners** ([`#sliceDrainGuard`], #1488 owner ruling): draining an
    ///    owner is NOT make-before-break — the drained node stops accepting work and exits on its
    ///    own drain grace, independently of the deployment manager's eviction loop, so every slice it
    ///    hosts loses one instance until the deficit is re-placed. An owner is therefore taken only
    ///    if the guard confirms each hosted slice keeps at least its `minAvailable` ACTIVE instances
    ///    on the [`#remainingNodes`] — which excludes non-members, members already DEPARTING under an
    ///    earlier pass's DRAIN, and the victims already selected in this pass; a refused owner is
    ///    skipped and its refusal recorded in `refusals`.
    /// 3. **Ephemeral preference** ([`#isEphemeral`]): within each ownership tier the pool is
    ///    partitioned into EPHEMERAL (CTM-provisioned, id carries a ULID suffix) and CONFIGURED
    ///    (compose-seeded, `<prefix>-<ordinal>`) candidates. Victims are drawn from the ephemeral
    ///    partition FIRST (the nodes added for scale-up), falling back to configured seeds only when
    ///    ephemeral candidates cannot cover the surplus — so a scale-down drains the ephemeral fleet
    ///    and preserves the originally-configured cluster.
    /// 4. **Leader never** ([`PresenceSampler#self`], #1089): the local node — the leader, since
    ///    only the leader reconciles — is never a victim. A DRAIN is delivered by the leader's
    ///    broadcast and `ClusterSyncState` skips self, so a drained leader would never run its own
    ///    `DrainProcedure` and would oscillate DEPARTING→MEMBER. When the other members cannot cover
    ///    the surplus the scale-down stops short and the deferral WARN says the leader is excluded.
    ///
    /// Choke-point predicate (#3439) — the same pool filter, asked of [`ClusterTopologyManager#drainRefusal`]: a candidate the drain choke point
    /// would refuse now (a voter whose certified handoff is missing, a node a live replacement pairing protects) is never selected, so it cannot
    /// absorb a drain slot that a drainable member should take. Each refusal is told once and kept in [`#drainRefusalsView`]; a shortfall it causes
    /// is deferred with the same follow-up as a young candidate, so the surplus drains once the refusal lifts.
    ///
    /// Maturity shield (#1055) — the ONE age rule, applied to the candidate pool before any tier:
    /// a member younger than the drain-safety grace ([`#pastDrainSafetyGrace`]) is never a victim, in
    /// every partition (an ephemeral non-owner included: a replacement drained the moment it joined
    /// was the #1055 defect). The orderings above only rank the mature candidates. When every
    /// candidate is young the drain set is empty and the whole surplus is deferred and counted, never
    /// dropped ([`#deferYoungSurplusDrain`]: WARN with the deferred count and the young ages, one
    /// follow-up reconcile when the oldest young candidate matures). Within each partition the legacy
    /// stable reversed-id iteration order is preserved for determinism. A member with no readable age
    /// is treated as mature (legacy behaviour).
    private Set<NodeId> selectDrainVictims(Set<NodeId> currentMembers, int drainCount, List<DrainRefusal> refusals) {
        var self = presenceSampler.self();
        var others = currentMembers.stream()
                                   .filter(id -> !id.equals(self))
                                   .filter(this::pastDrainSafetyGrace)
                                   .sorted(Comparator.comparing(NodeId::id).reversed())
                                   .toList();
        var drainable = others.stream().filter(this::drainableNow).toList();
        var victims = new LinkedHashSet<NodeId>();

        drainRefusals.retainOnly(others);
        appendTieredVictims(victims, drainable, drainCount, refusals);

        return Set.copyOf(victims);
    }

    /// #3439: whether the drain choke point would accept `id` now, asked of its own predicate ([`ClusterTopologyManager#drainRefusal`]) for the
    /// reason dispatch uses ([`#SURPLUS_DRAIN_REASON`]), so a node it refuses is never selected. A refusal is told and recorded, never dropped.
    private boolean drainableNow(NodeId id) {
        return drainRefusals.permits(id, ctm.drainRefusal(id, SURPLUS_DRAIN_REASON));
    }

    /// Append victims from the mature `candidates` in tier order — ephemeral non-owners, configured
    /// non-owners, then the guarded owner tier (ephemeral, configured) — up to the `drainCount` cap.
    /// Owners the guard refuses are recorded in `refusals`.
    @Contract
    private void appendTieredVictims(Set<NodeId> victims,
                                     List<NodeId> candidates,
                                     int drainCount,
                                     List<DrainRefusal> refusals) {
        var nonOwners = nonSliceOwners(candidates);
        var owners = sliceOwners(candidates);

        appendVictims(victims, ephemeralCandidates(nonOwners), drainCount);
        appendVictims(victims, configuredCandidates(nonOwners), drainCount);
        appendGuardedVictims(victims, ephemeralCandidates(owners), drainCount, refusals);
        appendGuardedVictims(victims, configuredCandidates(owners), drainCount, refusals);
    }

    /// The members that own no active slices — the preferred victim tier.
    private List<NodeId> nonSliceOwners(List<NodeId> members) {
        return members.stream()
                      .filter(this::doesNotOwnActiveSlices)
                      .toList();
    }

    /// The members that own active slices — the fallback victim tier (#1488), drawn from only when
    /// the non-owners cannot cover the surplus.
    private List<NodeId> sliceOwners(List<NodeId> members) {
        return members.stream()
                      .filter(this::isSliceOwner)
                      .toList();
    }

    /// Append candidates to the accumulating victim set up to the `drainCount` cap, preserving the
    /// already-sorted iteration order of `candidates`. Idempotent on already-present ids.
    @Contract
    private void appendVictims(Set<NodeId> ordered, List<NodeId> candidates, int drainCount) {
        for (var id : candidates) {
            if (ordered.size() >= drainCount) {
                return;
            }

            ordered.add(id);
        }
    }

    /// Owner-tier counterpart of [`#appendVictims`]: each candidate is added only when the
    /// [`#sliceDrainGuard`] finds no hosted slice that draining it — on top of the victims accumulated
    /// so far — would drop below `minAvailable`; otherwise its refusal is appended to `refusals`.
    /// Order-sensitive by design: the remaining-node set shrinks with the growing victim set, so a
    /// second owner sharing a slice with an earlier victim is refused.
    @Contract
    private void appendGuardedVictims(Set<NodeId> victims,
                                      List<NodeId> candidates,
                                      int drainCount,
                                      List<DrainRefusal> refusals) {
        var liveNodes = coreMembership.allMembers().get();

        for (var id : candidates) {
            if (victims.size() >= drainCount) {
                return;
            }

            sliceDrainGuard.get()
                           .apply(id,
                                  remainingNodes(liveNodes, victims, id))
                           .apply(() -> victims.add(id),
                                  refusals::add);
        }
    }

    /// The nodes whose ACTIVE slice instances still count if `candidate` is drained: the FSM's
    /// counted members (MEMBER + SUSPECT, workers included — slices are placed on workers too), minus
    /// this pass's `victims` and `candidate`. The counted set is the reconciler's existing record of an
    /// outstanding drain: every DRAIN it dispatches reaches `MembershipFsm#onDrainRequested` through the
    /// CTM drain sink, which moves the target to DEPARTING, and DEPARTING does not count. So an earlier
    /// pass's victim that has not yet left — whose `NodeArtifact` entries survive until DECOMMISSIONED —
    /// is not counted as capacity, and neither is a node that has already left membership.
    private static Set<NodeId> remainingNodes(Set<NodeId> liveNodes, Set<NodeId> victims, NodeId candidate) {
        return liveNodes.stream()
                        .filter(id -> !id.equals(candidate))
                        .filter(id -> !victims.contains(id))
                        .collect(Collectors.toUnmodifiableSet());
    }

    /// The EPHEMERAL (CTM-provisioned) partition of a tier — the preferred victims within it. Age is
    /// already shielded upstream ([`#selectDrainVictims`]).
    private List<NodeId> ephemeralCandidates(List<NodeId> candidates) {
        return candidates.stream()
                         .filter(this::isEphemeral)
                         .toList();
    }

    /// The CONFIGURED-seed partition of a tier — the fallback victims when ephemeral candidates cannot
    /// cover the surplus. Age is already shielded upstream ([`#selectDrainVictims`]).
    private List<NodeId> configuredCandidates(List<NodeId> candidates) {
        return candidates.stream()
                         .filter(id -> !isEphemeral(id))
                         .toList();
    }

    /// Whether the node currently owns active slices, read fresh from the injected
    /// [`#ownsActiveSlices`] predicate — places it in the fallback victim tier.
    private boolean isSliceOwner(NodeId id) {
        return ownsActiveSlices.get()
                               .test(id);
    }

    /// Negation of [`#isSliceOwner`] for stream filtering — `true` when the node belongs to the
    /// preferred victim tier on the slice-ownership axis (owns no active slices).
    private boolean doesNotOwnActiveSlices(NodeId id) {
        return ! isSliceOwner(id);
    }

    /// Whether `id` is an EPHEMERAL (CTM-provisioned / bootstrap-minted) node rather than a
    /// statically configured compose seed. Detection rides the id-shape contract the codebase
    /// already relies on (see [`ProvisionContext#coreNodeNamePrefix`]): a minted id is
    /// `<prefix>-<ULID>` (the trailing `-`-delimited segment is a 26-char Crockford base32 ULID
    /// from [`IdGenerator#generate`]), whereas a compose seed is `<prefix>-<ordinal>` (a short
    /// numeric suffix). The trailing segment is parsed with [`ULID#parse`] — a valid ULID ⇒
    /// ephemeral; anything else (an ordinal, a hand-named id) ⇒ configured/keep-preferred. No new
    /// cross-layer dependency: `ULID` is the same utility `NodeId`/`IdGenerator` already use to
    /// MINT these ids.
    private boolean isEphemeral(NodeId id) {
        return mintedUlid(id).isPresent();
    }

    /// The ULID a minted id ends in (`<prefix>-<ULID>`), or empty for any other shape — the id-shape
    /// contract [`#isEphemeral`] describes. Its timestamp is the id's mint time ([`#mintAgeMs`]).
    private static Option<ULID> mintedUlid(NodeId id) {
        var raw = id.id();
        var lastDash = raw.lastIndexOf('-');

        if (lastDash < 0 || lastDash == raw.length() - 1) {
            return none();
        }

        return ULID.parse(raw.substring(lastDash + 1)).option();
    }

    /// Whether `id`'s membership age has reached the drain-safety grace window. Unknown age
    /// (untracked id) counts as mature — see [`#selectDrainVictims`].
    public boolean pastDrainSafetyGrace(NodeId id) {
        return coreMembership.memberAgeMs()
                             .apply(id)
                             .map(ageMs -> ageMs >= drainSafetyGraceWindow.millis())
                             .or(true);
    }

    /// Deferral of the un-covered surplus shortfall: WARN with the young candidates' ages (the
    /// operator-facing trace of WHY the surplus was not fully drained) and arm a single
    /// follow-up reconcile for when the oldest young candidate matures. The shortfall can arise
    /// from two eligibility filters — a remaining candidate (of any shape or ownership, #1055) still
    /// inside the drain-safety grace, OR a slice owner refused by the
    /// availability guard because draining it would drop a hosted slice below `minAvailable`
    /// (#1488) — and the surplus is stable-state (no SWIM edge re-fires the reconciler), so this
    /// never silently drops it: the follow-up re-evaluates after the oldest young candidate matures,
    /// or after the full grace window when none is young (when seeds mature and/or slice placement
    /// may have shifted), bounded and deduped exactly like the deficit follow-up.
    ///
    /// Each owner the availability guard refused is named in the WARN with the slice that held it
    /// back, the ACTIVE instances that slice would keep on the remaining nodes, and its `minAvailable`,
    /// so an operator can see which slice to add capacity to or lower `minAvailable` for.
    @Contract
    private void deferYoungSurplusDrain(OwnerLifetime life,
                                        Set<NodeId> currentMembers,
                                        int deferredCount,
                                        List<DrainRefusal> refusals) {
        log.warn("LeaderReconciler deferring surplus drain of {} member(s): remaining candidates are either younger than the drain-safety grace ({} ms — role propagation may still be in flight) or slice owners whose removal would drop a hosted slice below minAvailable, or only the leader remains (the leader is never a drain victim, #1089) or candidates the drain choke point refuses (#3439); youngAgesMs={}, minAvailableRefusals=[{}], drainRefusals={}",
                 deferredCount,
                 drainSafetyGraceWindow.millis(),
                 youngMemberAgesMs(currentMembers),
                 describeRefusals(refusals),
                 drainRefusals.view());
        armDrainGraceReEval(life, currentMembers);
    }

    /// One `owner=…, artifact=…, remainingActive=…, minAvailable=…` entry per refusal, `; `-separated,
    /// for the deferral WARN. Pure formatting.
    private static String describeRefusals(List<DrainRefusal> refusals) {
        return refusals.stream()
                       .map(LeaderReconciler::describeRefusal)
                       .collect(Collectors.joining("; "));
    }

    private static String describeRefusal(DrainRefusal refusal) {
        return REFUSAL_FORMAT.formatted(refusal.owner().id(),
                                        refusal.artifact().asString(),
                                        refusal.remainingActive(),
                                        refusal.minAvailable());
    }

    /// Ages (ms) of the still-young members in `currentMembers` (age readable AND below the
    /// drain-safety grace). Insertion-ordered for stable logging. Pure read.
    private Map<NodeId, Long> youngMemberAgesMs(Set<NodeId> currentMembers) {
        var ages = new LinkedHashMap<NodeId, Long>();

        currentMembers.forEach(id -> recordYoungAge(ages, id));

        return ages;
    }

    /// Accumulator step for [`#youngMemberAgesMs`]: record `id`'s age iff it is readable and
    /// below the drain-safety grace.
    @Contract
    private void recordYoungAge(Map<NodeId, Long> ages, NodeId id) {
        coreMembership.memberAgeMs()
                      .apply(id)
                      .filter(ageMs -> ageMs < drainSafetyGraceWindow.millis())
                      .onPresent(ageMs -> ages.put(id, ageMs));
    }

    /// Arm a single drain-grace re-evaluation follow-up (deferred-surplus re-trigger). Deduped:
    /// a non-null [`#drainGraceReEvalHandleRef`] short-circuits (at most one pending), the
    /// CAS-arm cancels a lost race — same discipline as [`#armDeficitFollowUpIfNeeded`] /
    /// [`#armInFlightSweep`]; no new timer machinery, the shared scheduler is reused.
    @Contract
    private void armDrainGraceReEval(OwnerLifetime life, Set<NodeId> currentMembers) {
        armOnce(life, drainGraceReEvalHandleRef, this::runDrainGraceReEval, drainGraceReEvalDelay(currentMembers));
    }

    /// The one dedupe-and-arm of the follow-up timers: a slot holding a pending (not cancelled) handle short-circuits, and a
    /// lost CAS cancels the handle it just scheduled. A cancelled handle left in the slot is a task its lifetime ended, so it
    /// counts as empty: the next term arms over it.
    private void armOnce(OwnerLifetime life,
                         AtomicReference<Option<OwnerLifetime.Handle>> slot,
                         Consumer<OwnerLifetime> body,
                         TimeSpan delay) {
        var current = slot.get();

        if (!mayAct(life) || isPending(current)) {
            return;
        }

        var handle = life.schedule(body, delay);

        probe(Window.ARM_BEFORE_SLOT_CAS);
        if (!slot.compareAndSet(current, some(handle))) {
            handle.cancel();
        }
    }

    private static boolean isPending(Option<OwnerLifetime.Handle> slot) {
        return slot.map(handle -> !handle.isCancelled())
                   .or(false);
    }

    /// Remaining grace for the OLDEST still-young candidate (it matures first, unblocking at
    /// least one deferred drain), plus the short debounce margin so the follow-up pass observes
    /// the gate already cleared. Falls back to the full grace window (+margin) when no young age
    /// is readable.
    private TimeSpan drainGraceReEvalDelay(Set<NodeId> currentMembers) {
        var oldestYoungAgeMs = youngMemberAgesMs(currentMembers).values().stream().reduce(0L, Math::max);
        var remainingMs = Math.max(drainSafetyGraceWindow.millis() - oldestYoungAgeMs, 0L);

        return timeSpan(remainingMs + DEBOUNCE_DELAY.millis()).millis();
    }

    /// Drain-grace follow-up tick: clear the pending ref and re-trigger a reconcile so the
    /// deferred surplus is re-evaluated now that the youngest victims have aged. Non-leader
    /// nodes no-op (a deposed leader's follow-up must not act).
    @Contract
    private void runDrainGraceReEval(OwnerLifetime life) {
        probe(Window.BODY_START);
        if (!mayAct(life)) {
            return;
        }

        drainGraceReEvalHandleRef.set(none());
        triggerReconcile(life, ReconcileTrigger.NTT_FIRE);
    }

    @Contract
    private void dispatchProvisionActions(OwnerLifetime life,
                                          long nowNanos,
                                          Set<NodeId> peersToProvision,
                                          Set<NodeId> currentMembers) {
        if (!peersToProvision.isEmpty()) {
            log.info("LeaderReconciler dispatching provision for {} peer(s): {}",
                     peersToProvision.size(),
                     peersToProvision);
        }

        var generation = substituteGeneration(nowNanos);
        var departed = departedVoters(currentMembers).iterator();

        peersToProvision.forEach(placeholder -> dispatchSingleProvision(life,
                                                                        nowNanos,
                                                                        placeholder,
                                                                        currentMembers,
                                                                        generation,
                                                                        nextDeparted(departed)));
    }

    /// #2115 — the voters of the verified installed electorate that are not members now: the nodes whose departure opened the deficit. A
    /// replacement is made in the source of the node it replaces, so each placeholder is paired with one of them in a stable order (a placeholder
    /// that has not joined is not a voter yet, so it is never one of them). The pairing is a best reading: a departed node the voter reconciler has not yet swapped
    /// out of the electorate can precede a newer one (a departed node whose replacement is in flight is excluded), and the unwired electorate (legacy fixtures) pairs nothing, so the manager then
    /// resolves the source as it does for a node that carries none.
    private List<NodeId> departedVoters(Set<NodeId> currentMembers) {
        var replaced = departedWithReplacementInFlight();

        return installedVotersSupplier.get()
                                      .map(supplier -> supplier.get())
                                      .map(voters -> pairedAndUnswapped(voters, currentMembers, replaced))
                                      .or(List.of());
    }

    private List<NodeId> pairedAndUnswapped(Set<NodeId> voters, Set<NodeId> currentMembers, Set<NodeId> replaced) {
        pairedDeparted.removeIf(id -> !voters.contains(id) || currentMembers.contains(id));

        return voters.stream()
                     .filter(voter -> !currentMembers.contains(voter))
                     .filter(voter -> !replaced.contains(voter))
                     .filter(voter -> !pairedDeparted.contains(voter))
                     .sorted(Comparator.comparing(NodeId::id))
                     .toList();
    }

    /// A joined placeholder leaves the in-flight map; the departed node it replaced stays "already paired" while it is an installed voter.
    @Contract
    private void settleJoinedPlaceholder(OwnerLifetime life, NodeId member) {
        if (!mayAct(life)) {
            return;
        }

        Option.option(inFlightProvisioning.remove(member)).onPresent(entry -> entry.departed()
                                                                                   .onPresent(pairedDeparted::add));
    }

    /// A departed node whose replacement is already in flight is still an installed voter until the voter reconciler swaps it out; it must not be
    /// paired again, or a later failure would be healed in its source.
    private Set<NodeId> departedWithReplacementInFlight() {
        return inFlightProvisioning.values()
                                   .stream()
                                   .flatMap(entry -> entry.departed()
                                                          .stream())
                                   .collect(Collectors.toSet());
    }

    private static Option<NodeId> nextDeparted(Iterator<NodeId> departed) {
        return departed.hasNext()
               ? some(departed.next())
               : none();
    }

    /// #1786 — a provision dispatched while a discounted (unjoined past the join grace) entry is still in flight
    /// is a SUBSTITUTE for it: generation 1. Every other dispatch — the first, or the re-dispatch after the
    /// ceiling evicted the stale entry — is generation 0.
    private int substituteGeneration(long nowNanos) {
        return inFlightProvisioning.values()
                                   .stream()
                                   .anyMatch(entry -> entry.isDiscounted(nowNanos, joinGraceWindow))
               ? SUBSTITUTE_GENERATION
               : 0;
    }

    @Contract
    private void dispatchSingleProvision(OwnerLifetime life,
                                         long nowNanos,
                                         NodeId placeholder,
                                         Set<NodeId> currentMembers,
                                         int generation,
                                         Option<NodeId> departed) {
        if (!mayAct(life)) {
            return;
        }
        // #2811: this ceiling only bounds the create call while it is in flight; once the provision is Dispatched the entry takes the
        // ceiling the disposition carries (markDispatched), so a placement or config commit between this read and the dispatch cannot
        // leave the entry with another source's ceiling.
        inFlightProvisioning.put(placeholder,
                                 InFlightEntry.inFlightEntry(nowNanos,
                                                             ctm.replacementCeiling(NodeRole.CORE, departed),
                                                             InFlightState.DISPATCHING,
                                                             nowNanos,
                                                             generation,
                                                             departed));
        armInFlightSweep(life);
        // Pass the SAME minted placeholder as the new node's intended identity: the provisioned
        // node boots under exactly this id (CTM threads it into ProvisionContext.nodeId()), so the
        // in-flight key equals the booted node's id and membership presence is the authoritative
        // fulfillment signal (cleared in runReconcileBody when the id appears in currentMembers).
        // Auto-heal replaces CORE members only, so the intended role is explicitly CORE
        // (Wave 2 / W4 — never inherited from the provisioning host's env).
        //
        // Disposition handling (auto-heal-wedge fix): the placeholder was stamped above BEFORE the
        // call, so effectiveCapacity already counts it. Keep it ONLY when a VM is genuinely coming.
        //   - Dispatched (success, real boot) → KEEP the placeholder; a VM is on its way. The create call
        //     has returned, so the entry leaves DISPATCHING and the status poll starts asking the
        //     provider about it (#1049). While DISPATCHING only the ceiling bounds it.
        //   - Deferred (success, NO boot: circuit-open or no-healthy-peers) → REMOVE it; nothing is
        //     coming, so the raw deficit must stay visible for the next tick to re-poke (a retained
        //     placeholder would mask the deficit and permanently wedge auto-heal once the breaker
        //     trips). A deferral is NOT a failure — no provisioning failure is recorded.
        //   - failure (genuine boot failure) → REMOVE it (the CTM already recorded the failure).
        provisionUnlessEnded(life, placeholder, departed, currentMembers);
    }

    /// The second check of the provisioning effect (cloud provisioning, money): a body already past its wrapper's read when the
    /// term ended asks the manager for nothing and takes its placeholder back. This narrows the window, it does not close it: the
    /// stop can still land between this check and the call, so a stale leader is refused only by a fence at the receiver.
    @Contract
    private void provisionUnlessEnded(OwnerLifetime life,
                                      NodeId placeholder,
                                      Option<NodeId> departed,
                                      Set<NodeId> currentMembers) {
        if (!mayAct(life)) {
            inFlightProvisioning.remove(placeholder);

            return;
        }

        ctm.provisionReplacement(placeholder, departed, currentMembers, NodeRole.CORE)
           .withSuccess(disposition -> reconcileInFlightForDisposition(placeholder, disposition))
           .withFailure(cause -> reapFailedProvision(placeholder, cause));
    }

    /// #1111 — a failed create is a drop like the other three, with one exception: a failure that PROVES no instance was made (a capacity
    /// refusal in every zone, the node cap, a refused fleet-capacity reservation) reaps nothing. Every other failure is AMBIGUOUS, because
    /// the providers report a readiness timeout, a 5xx after the provider accepted, a lost response and a failed tag as an ordinary provision
    /// failure while the instance exists and bills: the manager looks the instance up by its label and terminates it, or confirms it absent. Only
    /// the call that actually removes the entry acts, so a placeholder the ceiling already dropped is not reaped twice.
    @Contract
    private void reapFailedProvision(NodeId placeholder, Cause cause) {
        Option.option(inFlightProvisioning.remove(placeholder)).onPresent(entry -> settleFailedProvision(placeholder,
                                                                                                         cause));
    }

    private void settleFailedProvision(NodeId placeholder, Cause cause) {
        if (provesNoInstance(cause)) {
            log.warn("LeaderReconciler in-flight replacement {} dropped: the provider created no instance, so nothing is reaped: {}",
                     placeholder,
                     cause.message());

            return;
        }

        reapDropped(placeholder, "its create failed: " + cause.message(), ClusterTopologyManager.DroppedInstance.MAYBE);
    }

    private static ClusterTopologyManager.DroppedInstance knownInstance(boolean listed) {
        return listed
               ? ClusterTopologyManager.DroppedInstance.LISTED
               : ClusterTopologyManager.DroppedInstance.CREATED;
    }

    /// The causes that state no instance was made: `CapacityUnavailable` (Hetzner `resource_unavailable`, AWS `InsufficientInstanceCapacity`, and
    /// the manager's all-zones-exhausted refusal), `NodeCapExceeded` (the fleet cap, checked before the create call) and the fleet-capacity
    /// refusal of `CapacityControlledLifecycle` ("no provider create was dispatched").
    private static boolean provesNoInstance(Cause cause) {
        return cause instanceof EnvironmentError.CapacityUnavailable || cause instanceof EnvironmentError.NodeCapExceeded || cause == CapacityControlledLifecycle.AdmissionFailure.CAPACITY_UNAVAILABLE;
    }

    /// #1111 — every drop of an in-flight replacement hands its instance to the manager's confirmed reap (bounded, confirmed, operator-visible
    /// when unconfirmed), which never terminates a node that shows life. `knowledge` says what is known of the instance: listed by the provider, only created, or possibly never made.
    @Contract
    private void reapDropped(NodeId id, String reason, ClusterTopologyManager.DroppedInstance knowledge) {
        ctm.reapDroppedReplacement(id, reason, knowledge);
    }

    /// Keep the in-flight placeholder only for a real [`ProvisionDisposition.Dispatched`] boot; a
    /// no-boot [`ProvisionDisposition.Deferred`] removes it so the unmasked deficit re-pokes on the
    /// next reconcile tick (the auto-heal-wedge fix — see [`#dispatchSingleProvision`]).
    @Contract
    private void reconcileInFlightForDisposition(NodeId placeholder, ProvisionDisposition disposition) {
        switch (disposition) {
            case ProvisionDisposition.Deferred _ -> inFlightProvisioning.remove(placeholder);
            case ProvisionDisposition.Dispatched dispatched -> markDispatched(placeholder, dispatched.ceiling());
        }
    }

    /// #1049 — a Dispatched provision's create call has returned, so the provider can now be asked about
    /// the instance: DISPATCHING → UNCONFIRMED, pollable from now. Its first-listing floor starts here, never
    /// at dispatch: a slow create-and-readiness wait says nothing about how far the provider's listing lags.
    /// Guarded by `replace(key, expected, next)` so an entry the ceiling already evicted, or membership
    /// already fulfilled, is never resurrected. #2811: the entry takes the ceiling the dispatch carried (the dispatched source's,
    /// read in the call that dispatched it); the one it was stamped with only bounded the create call, and is replaced here.
    @Contract
    private void markDispatched(NodeId placeholder, TimeSpan ceiling) {
        Option.option(inFlightProvisioning.get(placeholder))
              .filter(InFlightEntry::isDispatching)
              .onPresent(entry -> inFlightProvisioning.replace(placeholder,
                                                               entry,
                                                               entry.dispatchedWith(ceiling,
                                                                                    timeSource.nanoTime())));
    }

    @Contract
    private void dispatchDrainActions(OwnerLifetime life, Set<NodeId> peersToDrain) {
        peersToDrain.forEach(peerId -> dispatchSingleDrain(life, peerId));
    }

    /// The second check of the drain effect (a drain cannot be undone once delivered): a body already past its wrapper's read when the
    /// term ended drains nothing. It narrows the window only; the receiver's fence is what refuses a stale leader.
    @Contract
    private void dispatchSingleDrain(OwnerLifetime life, NodeId peerId) {
        probe(Window.DRAIN_START);
        if (!mayAct(life)) {
            return;
        }

        ctm.drainNode(peerId, SURPLUS_DRAIN_REASON).onFailure(cause -> recordRefusal(life, peerId, cause));
    }

    /// #3439: a drain failure is recorded and told as a refusal only when it is one of the choke point's refusals ([`ClusterTopologyManager#isDrainRefusal`]),
    /// and only by the term that asked: the outcome completes on another thread, possibly after the term ended.
    @Contract
    private void recordRefusal(OwnerLifetime life, NodeId peerId, Cause cause) {
        if (mayAct(life) && ClusterTopologyManager.isDrainRefusal(cause)) {
            drainRefusals.refused(peerId, cause);
        }
    }

    /// #1049 — drop every in-flight entry older than its own per-source ceiling. The one time bound left,
    /// applied whatever the provider reports, so neither an instance stuck booting nor a provider that
    /// cannot answer holds a slot forever. Cheap (no provider call), so it runs on every reconcile pass
    /// as well as on the sweep tick.
    @Contract
    private void evictInFlightPastCeiling(OwnerLifetime life, long nowNanos) {
        if (!mayAct(life)) {
            return;
        }

        inFlightProvisioning.entrySet()
                            .removeIf(entry -> isPastCeilingLogged(nowNanos,
                                                                   entry.getKey(),
                                                                   entry.getValue()));
    }

    private boolean isPastCeilingLogged(long nowNanos, NodeId id, InFlightEntry entry) {
        if (!entry.isPastCeiling(nowNanos)) {
            return false;
        }

        log.info("LeaderReconciler dropping in-flight replacement {}: still unjoined after its {} ms replacement ceiling (state={}) — the deficit re-opens",
                 id,
                 entry.ceiling().millis(),
                 entry.state());
        reapDropped(id,
                    "still unjoined after its " + entry.ceiling().millis()
                   + " ms replacement ceiling (state=" + entry.state()
                   + ")",
                    knownInstance(entry.state() == InFlightState.CONFIRMED));

        return true;
    }

    /// Arm a single self-rescheduling one-shot sweep over the in-flight provisioning entries. The
    /// periodic full-reconcile tick was deliberately removed (it caused over-provisioning storms);
    /// this sweep is NOT that tick — it fires ONLY while in-flight entries exist and self-cancels once
    /// the map drains. It exists for the case where a provisioned replacement boots then dies before
    /// reaching READY: the SWIM/QUIC churn that would re-enter the event-triggered reconcile stops, so
    /// without this sweep the placeholder would never be re-examined and the deficit never re-seen.
    /// Each tick evicts entries past their ceiling and polls the provider (#1049), at
    /// [`#inFlightPollInterval`] spacing. Idempotent: at most one outstanding sweep future via the
    /// null-check + CAS guard, so a concurrent `dispatchSingleProvision` cannot orphan a timer.
    @Contract
    private void armInFlightSweep(OwnerLifetime life) {
        armOnce(life, inFlightSweepHandleRef, this::runInFlightSweep, inFlightPollInterval);
    }

    /// Sweep tick: evict entries past their ceiling (re-triggering reconcile if a slot was reclaimed,
    /// so the deficit is re-evaluated), poll the provider for the rest, and re-arm only while in-flight
    /// entries remain. Re-arms via [`#armInFlightSweep`] (NOT a bare ref set) so a concurrently-armed
    /// future is never orphaned — the ref is nulled at the top, then `armInFlightSweep` arms cleanly or
    /// no-ops if a concurrent dispatch already armed.
    @Contract
    private void runInFlightSweep(OwnerLifetime life) {
        probe(Window.BODY_START);
        if (!mayAct(life)) {
            return;
        }

        inFlightSweepHandleRef.set(none());
        var before = inFlightProvisioning.size();

        evictInFlightPastCeiling(life, timeSource.nanoTime());
        if (inFlightProvisioning.size() < before) {
            triggerReconcile(life, ReconcileTrigger.NTT_FIRE);
        }

        pollInFlightInstanceStates(life);
        if (!inFlightProvisioning.isEmpty()) {
            armInFlightSweep(life);
        }
    }

    /// #1049 — ask the provider about every in-flight entry whose create call has returned. A
    /// DISPATCHING entry is skipped (its create may not have happened yet, so an empty listing would
    /// say nothing), and so is an entry whose previous query is still outstanding (single-flight).
    @Contract
    private void pollInFlightInstanceStates(OwnerLifetime life) {
        inFlightProvisioning.forEach((id, entry) -> pollInstanceStateIfDue(life, id, entry));
    }

    /// The query's failure channel is not observed here: [`ClusterTopologyManager#replacementInstanceState`]
    /// answers an unanswerable query with UNKNOWN rather than failing, and UNKNOWN changes nothing —
    /// so a failure that escaped that contract leaves the entry exactly as UNKNOWN would, bounded by
    /// the ceiling.
    @Contract
    private void pollInstanceStateIfDue(OwnerLifetime life, NodeId id, InFlightEntry entry) {
        probe(Window.POLL_START);
        if (!mayAct(life) || entry.isDispatching() || !statusQueriesOutstanding.add(id)) {
            return;
        }

        ctm.replacementInstanceState(id)
           .withResult(_ -> statusQueriesOutstanding.remove(id))
           .withSuccess(state -> applyInstanceState(id, entry, state));
    }

    /// #1049 — act on one provider answer. Every transition is guarded against the entry the query was
    /// issued for (`replace`/`remove` with the expected value), so an answer arriving after the entry was
    /// fulfilled by membership, evicted by the ceiling, or cleared by deactivation changes nothing.
    ///   - PRESENT → keep, and mark CONFIRMED: the instance has now been seen.
    ///   - FAILED → drop and re-trigger: the provider reports the boot failed.
    ///   - ABSENT → drop and re-trigger when CONFIRMED (an instance already seen is gone). A never-seen
    ///     absence is counted, and is a deletion only once the count and the floor both say so — see
    ///     [`#computeRequiredAbsentListings`]. Until then it may be a listing that lags creation.
    ///   - UNKNOWN → keep, and do not count: a listing that failed, or a status the provider could not
    ///     state, is no evidence of absence. The ceiling is the only bound.
    /// A dropped entry re-opens the raw deficit, which re-ages past the normal deficit debounce before the
    /// next dispatch (the anchor was reset when this replacement was dispatched).
    @Contract
    private void applyInstanceState(NodeId id, InFlightEntry polled, ReplacementInstanceState state) {
        switch (state) {
            case PRESENT -> inFlightProvisioning.replace(id, polled, polled.withState(InFlightState.CONFIRMED));
            case FAILED -> dropInFlight(id, polled, state);
            case ABSENT -> recordAbsence(id, polled);
            case UNKNOWN -> {}
        }
    }

    /// An ABSENT answer is a deletion for an instance already listed. For a never-listed one it is counted —
    /// through a guarded `replace`, so two answers issued for the same polled entry count once — and it is a
    /// deletion only when the count reaches [`#requiredAbsentListings`] and [`#firstListingFloor`] has passed
    /// since the entry became pollable.
    @Contract
    private void recordAbsence(NodeId id, InFlightEntry polled) {
        if (polled.state() == InFlightState.CONFIRMED) {
            dropInFlight(id, polled, ReplacementInstanceState.ABSENT);

            return;
        }

        var counted = polled.withAbsentListing();

        if (isEstablishedDeletion(counted)) {
            dropInFlight(id, polled, ReplacementInstanceState.ABSENT);

            return;
        }

        inFlightProvisioning.replace(id, polled, counted);
    }

    private boolean isEstablishedDeletion(InFlightEntry counted) {
        return counted.absentListings() >= requiredAbsentListings && counted.isPollableFor(timeSource.nanoTime(),
                                                                                           firstListingFloor);
    }

    @Contract
    private void dropInFlight(NodeId id, InFlightEntry polled, ReplacementInstanceState state) {
        if (!inFlightProvisioning.remove(id, polled)) {
            return;
        }

        log.info("LeaderReconciler dropping in-flight replacement {}: provider reports {} — the deficit re-opens and re-dispatches after the deficit debounce",
                 id,
                 state);
        reapDropped(id,
                    "the provider reports " + state,
                    knownInstance(state == ReplacementInstanceState.FAILED || polled.state() == InFlightState.CONFIRMED));
        triggerReconcile(ReconcileTrigger.NTT_FIRE);
    }

    /// Arm the deficit-convergence follow-up (H1 / #257 completion) when this pass ended with
    /// an UNRESOLVED confirmed-member deficit (`confirmedCoreMembers < configuredCoreCount`),
    /// regardless of WHY it went unresolved — debounce-suppressed, quorum-unsafe, cold-start
    /// latched, or masked by in-flight placeholders. Converged passes
    /// (`confirmedCoreMembers >= configuredCoreCount`) arm NOTHING, terminating the loop.
    /// Hot-loop safety: deduped (a non-null [`#deficitFollowUpHandleRef`] short-circuits — at
    /// most one pending; the CAS-arm cancels a lost race) and delay-floored (see
    /// [`#deficitFollowUpDelay`]: never below [`#DEBOUNCE_DELAY`], full debounce window once
    /// the anchor has elapsed or is unset) — the same dedupe/CAS-arm discipline as
    /// [`#armDrainGraceReEval`] / [`#armInFlightSweep`]; no new timer machinery, the shared
    /// scheduler is reused.
    @Contract
    private void armDeficitFollowUpIfNeeded(OwnerLifetime life,
                                            long now,
                                            int confirmedCoreMembers,
                                            int configuredCoreCount) {
        var unresolvedDeficit = configuredCoreCount - confirmedCoreMembers > 0;

        if (!unresolvedDeficit) {
            return;
        }

        armOnce(life, deficitFollowUpHandleRef, this::runDeficitFollowUp, deficitFollowUpDelay(now));
    }

    /// Delay for the deficit-convergence follow-up. While the deficit-debounce anchor is set
    /// and the window has NOT yet elapsed: the remaining window plus the short margin, so a
    /// `WITHIN_DEBOUNCE` pass re-fires exactly when the gate clears (preserving the Fix-2
    /// timing). Once the window HAS elapsed — or when no anchor is set (in-flight-masked
    /// deficit, just-dispatched pass) — the FULL debounce window plus margin, so a deficit
    /// that stays unresolved for non-time reasons (quorum-unsafe, cold-start latches,
    /// awaiting a replacement's join) is re-checked at debounce-window spacing, never in a
    /// hot loop. Absolute floor: [`#DEBOUNCE_DELAY`].
    private TimeSpan deficitFollowUpDelay(long now) {
        if (deficitSinceNanos == UNSET_NANOS) {
            return timeSpan(deficitDebounceWindow.nanos() + DEBOUNCE_DELAY.nanos()).nanos();
        }

        var remaining = deficitDebounceWindow.nanos() - (now - deficitSinceNanos);

        if (remaining <= 0) {
            return timeSpan(deficitDebounceWindow.nanos() + DEBOUNCE_DELAY.nanos()).nanos();
        }

        return timeSpan(remaining + DEBOUNCE_DELAY.nanos()).nanos();
    }

    /// Deficit-convergence follow-up tick: clear the pending ref and re-trigger a reconcile
    /// ([`ReconcileTrigger#DEFICIT_FOLLOW_UP`] — carried into the provisioning-decision log)
    /// so the unresolved deficit is re-evaluated. The pass it triggers re-arms via
    /// [`#armDeficitFollowUpIfNeeded`] iff the deficit is STILL unresolved — the loop
    /// terminates on convergence. Non-leader nodes no-op (a deposed leader's follow-up must
    /// not act; [`#deactivate`] also cancels the pending future).
    @Contract
    private void runDeficitFollowUp(OwnerLifetime life) {
        probe(Window.BODY_START);
        if (!mayAct(life)) {
            return;
        }

        deficitFollowUpHandleRef.set(none());
        triggerReconcile(life, ReconcileTrigger.DEFICIT_FOLLOW_UP);
    }

    /// Arm a single surplus-convergence follow-up (#331) iff a surplus is unresolved
    /// (`effective > configuredCoreCount`). Deduped: a non-null [`#surplusFollowUpHandleRef`]
    /// short-circuits (at most one pending), the CAS-arm cancels a lost race — the same discipline
    /// as [`#armDeficitFollowUpIfNeeded`] / [`#armDrainGraceReEval`]; no new timer machinery, the
    /// shared scheduler is reused. Spaced at the deficit-debounce window plus the short margin so
    /// the loop never runs hot.
    @Contract
    private void armSurplusFollowUpIfNeeded(OwnerLifetime life, int effective, int configuredCoreCount) {
        var unresolvedSurplus = effective - configuredCoreCount > 0;

        if (!unresolvedSurplus) {
            return;
        }

        armOnce(life, surplusFollowUpHandleRef, this::runSurplusFollowUp, surplusFollowUpDelay());
    }

    /// Delay for the surplus-convergence follow-up: the full deficit-debounce window plus the
    /// short [`#DEBOUNCE_DELAY`] margin. A surplus has no per-run leading-edge anchor (unlike a
    /// deficit), so the spacing is a fixed debounce-window cadence — slow enough that a transient
    /// just-joined-then-leaving blip does not churn drains, fast enough that convergence lands well
    /// inside the integration settle window.
    private TimeSpan surplusFollowUpDelay() {
        return timeSpan(deficitDebounceWindow.nanos() + DEBOUNCE_DELAY.nanos()).nanos();
    }

    /// Surplus-convergence follow-up tick: clear the pending ref and re-trigger a reconcile
    /// ([`ReconcileTrigger#SURPLUS_FOLLOW_UP`]) so the unresolved surplus is re-evaluated. The pass
    /// it triggers re-arms via [`#armSurplusFollowUpIfNeeded`] iff the surplus is STILL unresolved
    /// — the loop terminates on convergence. Non-leader nodes no-op (a deposed leader's follow-up
    /// must not act; [`#deactivate`] also cancels the pending future).
    @Contract
    private void runSurplusFollowUp(OwnerLifetime life) {
        probe(Window.BODY_START);
        if (!mayAct(life)) {
            return;
        }

        surplusFollowUpHandleRef.set(none());
        triggerReconcile(life, ReconcileTrigger.SURPLUS_FOLLOW_UP);
    }

    private static TimeSpan computeQuiesceDelay(TimeSpan splitTimeout) {
        return timeSpan(splitTimeout.nanos() * 3 / 2).nanos();
    }

    /// Status-poll cadence for in-flight replacements (#1049) = `nttDepartureTimeout` (×1; 15s at the
    /// default). One provider listing per in-flight entry per interval, only while entries exist, only on
    /// the leader, single-flight per entry, and never from the reconcile pass — whose triggers can burst —
    /// so a heal of a few nodes costs a few listings a minute. Tied to the single membership timing
    /// constant: a provider-reported failure is seen within one interval and re-dispatched after one
    /// more (the deficit debounce). This is NOT a lifetime: an entry the provider reports booting is
    /// kept across any number of intervals, up to its ceiling. (It replaces the former `× 3` expiry,
    /// which was a lifetime and was shorter than a cloud replacement's time to join.)
    private static TimeSpan computeInFlightPollInterval(TimeSpan splitTimeout) {
        return splitTimeout;
    }

    /// Consecutive successful listings that must omit a never-listed replacement before it counts as deleted
    /// (#1049) = ⌈first-listing floor ÷ status-poll interval⌉, which is 12 at the default 3-minute floor
    /// ([`SourceProfile#REPLACEMENT_FIRST_LISTING_FLOOR`], where the floor is derived) and 15s interval.
    ///
    /// The guarantee, with the floor: a replacement the provider has never listed is re-dispatched only once
    /// BOTH at least this many successful listings since it became pollable (its create call resolved, or a
    /// new leader inherited it) have omitted it, AND the floor has passed since then. A listing that failed,
    /// or a status the provider could not state, counts toward neither and does not reset the count (it is
    /// not a successful listing, so it does not break a run of them); a listing that shows the instance ends
    /// the count for good. So a listing that lags a create by less than the floor never mints a duplicate,
    /// however long the create itself took, and a provider outage cannot shorten the observation: without
    /// successful listings only the ceiling bounds the entry. Deriving the count from the floor makes the two
    /// agree when every poll succeeds on the grid; the count binds when listings fail or run slower than the
    /// interval, the floor when they land off the grid. Always at least one, since both spans are positive.
    private static int computeRequiredAbsentListings(TimeSpan firstListingFloor, TimeSpan inFlightPollInterval) {
        return (int) Math.ceilDiv(firstListingFloor.nanos(), inFlightPollInterval.nanos());
    }

    /// Join grace = `nttDepartureTimeout × 6` (90s at the 15s default), configurable through `split_timeout` like
    /// its neighbours (#1783). A cloud replacement takes 50–63s from mint to membership, so the window must sit
    /// above that or a healthy boot would be discounted and re-minted; ×6 leaves about 1.4× headroom over the
    /// slowest observed boot, and is roughly 2× `nttDepartureTimeout` past the provider's confirmation of an
    /// instance created within the usual minute. Anchored on the mint so it survives a leader change. A
    /// discounted replacement that then joins is a surplus the drain path removes — it costs a spare node
    /// for a moment, not correctness — whereas a slot masked for the whole ceiling cost a run its budget.
    private static TimeSpan computeJoinGrace(TimeSpan splitTimeout) {
        return timeSpan(splitTimeout.nanos() * 6).nanos();
    }

    /// Drain-safety grace = `nttDepartureTimeout × 2` — see the [`#drainSafetyGraceWindow`]
    /// field doc for the sizing rationale (role-propagation race window; ≥ the ×1 deficit
    /// debounce; single membership timing constant).
    private static TimeSpan computeDrainSafetyGrace(TimeSpan splitTimeout) {
        return timeSpan(splitTimeout.nanos() * 2).nanos();
    }

    /// Observability — the [`MembershipConfig`] this reconciler was constructed with.
    public MembershipConfig membershipConfig() {
        return membershipConfig;
    }

    /// Observability — the [`PresenceSampler`] collaborator the reconciler reads the
    /// current member set from (unified SWIM-fed membership source; includes self).
    public PresenceSampler presenceSampler() {
        return presenceSampler;
    }

    /// #336 observability — the provisioning-decision context captured at the END of the most
    /// recent reconcile pass (the same context [`#logProvisioningDecision`] traces), or empty
    /// when no pass has run yet on this node. Lets the management API surface WHY a deficit is or
    /// is not being filled without log-scraping.
    public Option<ProvisioningDecisionSnapshot> lastProvisioningDecision() {
        return Option.option(lastProvisioningDecision);
    }

    /// #336 observability — a provisioning-decision snapshot built from CURRENT live values, NOT
    /// gated on a captured reconcile pass. The leader-activation pass is delayed by
    /// `nttDepartureTimeout × 1.5`, so [`#lastProvisioningDecision`] is empty during the window
    /// before the first pass even though this node IS the leader; the management API would then
    /// emit a non-leader (all-zeros) body for a freshly-settled leader. Every gate input is
    /// queryable live at any time: `configuredCoreCount` from [`#configuredCoreCountSupplier`],
    /// the counted core members and the [`#effectiveCapacity`] union from
    /// [`CoreMembershipSource#coreMembers`] (the same source the pass reads), the live
    /// [`#armedForProvisioning`] / [`#reachedFullMembership`] latches, [`#quorumThreshold`]-derived
    /// quorum safety, and the deficit run age via [`#deficitAgeMs`]. The pass-specific
    /// `reason`/`trigger` are taken from the most-recent captured decision when present; before the
    /// first pass they fall back to `reason="NOT_EVALUATED"` and `trigger=LEADER_ACTIVATION` (the
    /// trigger that WILL drive the first pass — `ReconcileTrigger` has no NONE value). Reuses the
    /// pass's own helpers (no divergent gate re-derivation), uses the injected [`#timeSource`], and
    /// mutates nothing — a pure read.
    public ProvisioningDecisionSnapshot currentProvisioningSnapshot() {
        var now = timeSource.nanoTime();
        var currentMembers = coreMembership.coreMembers().get();
        var configuredCoreCount = configuredCoreCountSupplier.getAsInt();
        var effective = effectiveCapacity(currentMembers);
        var quorumSafe = quorumEvidence(currentMembers, configuredCoreCount).safe();
        var captured = Option.option(lastProvisioningDecision);

        return new ProvisioningDecisionSnapshot(captured.map(ProvisioningDecisionSnapshot::trigger)
                                                        .or(ReconcileTrigger.LEADER_ACTIVATION),
                                                configuredCoreCount,
                                                currentMembers.size(),
                                                effective,
                                                armedForProvisioning.get(),
                                                reachedFullMembership.get(),
                                                quorumSafe,
                                                deficitAgeMs(now),
                                                captured.map(ProvisioningDecisionSnapshot::reason).or("NOT_EVALUATED"));
    }

    /// The debounce state of a term: nothing pending, or a pending debounce owned by the lifetime that scheduled it, with the trigger
    /// that started it and whether a follow-up pass was requested while it ran. Immutable, replaced by compare-and-set.
    private sealed interface Debounce {
        Debounce IDLE = Idle.IDLE;

        enum Idle implements Debounce {
            IDLE
        }

        record Pending(OwnerLifetime owner, ReconcileTrigger trigger, boolean followUpRequested) implements Debounce {
            static Pending pending(OwnerLifetime owner, ReconcileTrigger trigger) {
                return new Pending(owner, trigger, false);
            }

            Pending withFollowUp() {
                return new Pending(owner, trigger, true);
            }

            boolean isLive() {
                return ! owner.isEnded();
            }
        }
    }

    /// #1049 — lifecycle of one in-flight auto-heal replacement. Advanced only by guarded transitions
    /// (`replace`/`remove` against the expected entry), never by an overwrite.
    private enum InFlightState {
        /// The provision call has not resolved: the create may not have happened, so the provider is not
        /// asked. Bounded only by the ceiling.
        DISPATCHING,
        /// The create returned (or the entry was inherited from a prior leader) but the provider has not
        /// yet listed the instance — absences are counted, and are a deletion only once enough of them span
        /// the first-listing floor (see [`LeaderReconciler#computeRequiredAbsentListings`]).
        UNCONFIRMED,
        /// The provider has listed the instance at least once — a later absence IS a deletion.
        CONFIRMED
    }

    /// #1049 — one in-flight replacement: the [`#timeSource`] instant its ceiling runs from (dispatch, or for
    /// an inherited entry its mint time — see [`#inheritedEntry`]), the per-source ceiling, its
    /// [`InFlightState`], the instant it became pollable (meaningful once it has left DISPATCHING: its create
    /// call resolved, or a new leader inherited it), and how many successful listings have omitted it since.
    private record InFlightEntry(long sinceNanos,
                                 TimeSpan ceiling,
                                 InFlightState state,
                                 long pollableSinceNanos,
                                 int absentListings,
                                 int generation,
                                 Option<NodeId> departed) {
        static InFlightEntry inFlightEntry(long sinceNanos,
                                           TimeSpan ceiling,
                                           InFlightState state,
                                           long pollableSinceNanos) {
            return inFlightEntry(sinceNanos, ceiling, state, pollableSinceNanos, 0);
        }

        static InFlightEntry inFlightEntry(long sinceNanos,
                                           TimeSpan ceiling,
                                           InFlightState state,
                                           long pollableSinceNanos,
                                           int generation) {
            return inFlightEntry(sinceNanos, ceiling, state, pollableSinceNanos, generation, none());
        }

        /// #2115 — `departed` is the node this placeholder replaces, kept so a later pass does not pair it with a second placeholder.
        static InFlightEntry inFlightEntry(long sinceNanos,
                                           TimeSpan ceiling,
                                           InFlightState state,
                                           long pollableSinceNanos,
                                           int generation,
                                           Option<NodeId> departed) {
            return new InFlightEntry(sinceNanos, ceiling, state, pollableSinceNanos, 0, generation, departed);
        }

        InFlightEntry withState(InFlightState next) {
            return new InFlightEntry(sinceNanos, ceiling, next, pollableSinceNanos, absentListings, generation, departed);
        }

        InFlightEntry dispatchedWith(TimeSpan dispatchedCeiling, long nowNanos) {
            return new InFlightEntry(sinceNanos,
                                     dispatchedCeiling,
                                     InFlightState.UNCONFIRMED,
                                     nowNanos,
                                     0,
                                     generation,
                                     departed);
        }

        InFlightEntry withAbsentListing() {
            return new InFlightEntry(sinceNanos,
                                     ceiling,
                                     state,
                                     pollableSinceNanos,
                                     absentListings + 1,
                                     generation,
                                     departed);
        }

        boolean isDispatching() {
            return state == InFlightState.DISPATCHING;
        }

        /// Only a generation-0 entry can be discounted by the join grace: a substitute keeps counting until it
        /// joins, fails or hits its ceiling, so one missing slot has at most an original and one substitute in
        /// flight per ceiling window.
        boolean isDiscounted(long nowNanos, TimeSpan grace) {
            return generation < SUBSTITUTE_GENERATION
                   && state == InFlightState.CONFIRMED
                   && nowNanos - sinceNanos > grace.nanos();
        }

        boolean countsTowardCapacity(long nowNanos, TimeSpan grace) {
            return ! isDiscounted(nowNanos, grace);
        }

        boolean isPastCeiling(long nowNanos) {
            return nowNanos - sinceNanos > ceiling.nanos();
        }

        boolean isPollableFor(long nowNanos, TimeSpan span) {
            return nowNanos - pollableSinceNanos >= span.nanos();
        }
    }

    /// #336 observability — immutable snapshot of one reconcile pass's provisioning decision. The
    /// fields mirror the [`#logProvisioningDecision`] trace: the trigger that drove the pass, the
    /// configured vs counted-core membership, effective capacity, the arm + reached-full-membership
    /// latches, quorum safety, the current deficit run age (`-1` when no deficit), and the precise
    /// suppression `reason`.
    public record ProvisioningDecisionSnapshot(ReconcileTrigger trigger,
                                               int configuredCoreCount,
                                               int countedCoreMembers,
                                               int effective,
                                               boolean armedForProvisioning,
                                               boolean reachedFullMembership,
                                               boolean quorumSafe,
                                               long deficitAgeMs,
                                               String reason) {}
}
