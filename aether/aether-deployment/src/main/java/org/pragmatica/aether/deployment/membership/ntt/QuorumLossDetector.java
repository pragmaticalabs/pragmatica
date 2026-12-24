// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.ntt;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

import org.pragmatica.aether.deployment.membership.MembershipConfig;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.lang.utils.TimeSource;
import org.pragmatica.swim.QuorumReport;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// Per-node observer of cluster quorum visibility (membership v2 spec §4, §8.1 third bullet,
/// §12.5, I10). Unlike its predecessor `LocalQuorumWatcher` — which independently counted
/// QUIC-connected peers — this detector consumes the member count from the single SWIM-fed
/// membership source (the FSM's strict observed core count, narrowed to the installed voters, which
/// already includes self). It tracks
/// that count against the simple-majority threshold `coreCount / 2 + 1` (same formula as
/// `TopologyManager.quorumSize() = clusterSize() / 2 + 1`) and emits a [`QuorumLossIntent`]
/// when the count stays below threshold continuously for at least `quorumLossDrainThreshold`.
///
/// **Mechanism only.** Runs on every node, observation-only at E1. The feature flag's gating
/// is upstream; QuorumLossDetector itself does not check the flag. At E1 the listener just
/// logs — Stage 6 wires it to the actual §8 drain procedure.
///
/// **Inputs.**
/// - `memberCountSupplier` — the member count (includes self), DERIVED FROM CURRENT STATE on every read
///   (#1853). It is never stored here. Every consumer of the count — [`#currentMemberCount`], the arm latch,
///   the below-threshold window, both firing checks and the observability accessors — evaluates it at the
///   moment it needs it, so a value can never be stale because a trigger was missed.
/// - [`#reevaluate`] — the edge input. The derived count says what the world IS; the arm latch and the
///   below-threshold window are TRANSITIONS and can only be detected by evaluating at the moment an input
///   changes. The wiring layer calls it on every change of every input of the count (see below).
/// - `coreCountSupplier` — the configured core size, read on each recompute to derive the
///   threshold.
///
/// **Output.** Single registered [`Consumer<QuorumLossIntent>`] receives at most one intent
/// per below-threshold window. The window's start is the first below-edge after a contiguous
/// above-period; recovery (count returns to ≥ threshold) closes the window and resets the
/// "first below" timestamp for the next window.
///
/// **Quorum count semantics.** The member count already includes self — the detector never adds an
/// implicit `+1`. A repeated [`#reevaluate`] with an unchanged count simply re-evaluates the window (no edge
/// transition, so a no-op when the below/above state is unchanged).
///
/// **Why derived, not pushed (#1853).** The count used to be pushed in as an `int` by whoever noticed a
/// change. Its inputs are the FSM's strict core members, their observed reachability and the INSTALLED VOTER
/// SET; the push had three triggers and none for the voter install. When the last sampler edge preceded
/// genesis installing the voters, the pushed value was computed against an empty voter set (0) and nothing
/// ever recomputed it: quorum read false forever on a cluster with consensus, and — because the arm latch only
/// sets on an evaluation that sees a quorate count — the node would never have self-fenced on a later real
/// quorum loss. Deriving removes that class for every READ. The EDGE half (arm latch, window) still needs an
/// evaluation at each input change, so the wiring calls [`#reevaluate`] on all of: the presence-sampler edge,
/// an FSM Member-boundary crossing, an FSM death, a member's reachability latch, and a voter-configuration
/// install. `AetherNodeQuorumCountTriggersTest` pins that each of them arms the detector. A read is
/// deliberately pure (no arming, no scheduling): an HTTP health poll must not be able to start a drain window.
///
/// **Initial-state firing suppression.** `coreCountSupplier` returning `0` means "unknown — do
/// not fire". Until the wiring layer supplies a configured core size `≥ 1`, no intent will ever
/// be emitted regardless of the member count. This avoids a spurious fire during bootstrap
/// before cluster config is known.
///
/// **Concurrency.** All public methods are thread-safe. Mutation paths take a single intrinsic
/// lock around the transition-decision step (the compound update of the below-since timestamp
/// and the pending scheduled future is inherently coupled and far simpler to express as a
/// short critical section than as a multi-field CAS dance). The member count is a `volatile
/// int`, the timestamp is an [`AtomicLong`], and the pending future is an [`AtomicReference`];
/// these expose lock-free reads to the observability accessors ([`#currentMemberCount`],
/// [`#isBelowThreshold`], [`#belowThresholdSinceNanos`]) without taking the lock.
///
/// **Firing-check expiry guard.** When the scheduled task fires, it re-reads state under the
/// same lock and emits the intent only if (a) the detector is armed AND (b) still below
/// threshold AND (c) the `belowThresholdSinceNanos` timestamp is still the one captured when
/// the task was scheduled. A state change in the window between scheduling and firing makes
/// the task a no-op.
///
/// **Arm-after-first-quorum latch (safety-critical).** `armed` starts `false` and is set
/// `true` — permanently, never reset — the first time the member count reaches quorum
/// (`threshold > 0 && memberCount >= threshold`). The firing check is suppressed while
/// unarmed. Rationale: a node booting into a forming/minority cluster (never yet quorate)
/// must never self-drain — that is normal cold-start, not quorum loss. Only a node that WAS
/// quorate and then dropped below quorum should drain; `armed` captures exactly "has the
/// cluster ever been quorate from this node's view".
///
/// **Terminal stop latch (#642).** [`#stop`] latches the detector permanently off. It is required
/// rather than optional because the timers live on the process-wide [`SharedScheduler`] while the
/// detector's inputs die with its node: after `AetherNode.stop()` the member count is frozen at its
/// last below-threshold value and the #415 re-arm keeps retrying off it until the cold-boot window
/// expires, at which point a detector belonging to a node that no longer exists fires a drain. See
/// [`#stop`] for why the latch, not the future cancellation, is the part that closes this.
// JBCT-RET-08: AtomicReference clear — null is the JDK sentinel, not Option-wrappable
@SuppressWarnings("JBCT-RET-08")
public final class QuorumLossDetector {
    private static final Logger log = LoggerFactory.getLogger(QuorumLossDetector.class);
    /// Re-evaluation cadence while the co-confirmation gate suppresses a due drain (#1560). The `T`
    /// debounce has already elapsed by then; this only bounds how stale the suppression verdict may get.
    private static final TimeSpan SUPPRESSED_RECHECK_INTERVAL = timeSpan(1).seconds();

    private final MembershipConfig config;
    private final IntSupplier coreCountSupplier;
    private final IntSupplier memberCountSupplier;
    private final TimeSource timeSource;
    private final NttTimerScheduler scheduler;
    private final AtomicLong belowThresholdSinceNanos = new AtomicLong(Long.MIN_VALUE);
    private final AtomicReference<ScheduledFuture<?>> pendingFuture = new AtomicReference<>();
    private final AtomicReference<ScheduledFuture<?>> presenceFuture = new AtomicReference<>();
    private volatile boolean armed;
    private volatile boolean quorumPresenceLost;
    /// Terminal off-latch (#642). Set once by [`#stop`] and never cleared. Read at every point that
    /// could still produce an effect after the owning node is gone — both firing checks, the
    /// scheduling helpers, and [`#emitIntent`] — because cancelling the futures alone cannot stop a
    /// check that [`SharedScheduler`] has already dispatched to a virtual thread.
    private volatile boolean stopped;
    private volatile Consumer<QuorumLossIntent> listener = QuorumLossDetector::ignoreIntent;
    /// #2936 — receives this node's own [QuorumReport] on every change: `OBSERVER` while this node is passive BY ROLE
    /// ([#observerRole]); otherwise `LOST` while the detector is armed and either below threshold or consensus-PASSIVE,
    /// `HELD` otherwise. Unlike [#listener] it is not debounced by the split window: `LOST` says "a voter that cannot
    /// write to the quorum NOW", which peers use to keep this node out of their forward set and to hold a refuted
    /// drain. Guarded by this object's monitor, like [#reported].
    private volatile Consumer<QuorumReport> reportListener = QuorumLossDetector::ignoreReport;
    /// Written only under this object's monitor; volatile so [#reportsQuorumLoss] reads it without the monitor (#3119:
    /// the membership FSM reads it inside its own dispatch, while this detector reads that FSM's member count under
    /// its monitor, so a locking read here would invert the lock order).
    private volatile QuorumReport reported = QuorumReport.HELD;
    /// #2936 ruling: this node is an observer BY ROLE (a #1790 demotion, or an observer applying decisions), not a
    /// voter. Its PASSIVE is no quorum loss, so the report says `OBSERVER` and never `LOST` until consensus is ACTIVE
    /// again (a re-promoted voter). Guarded by this object's monitor.
    private boolean observerRole;
    /// Membership co-confirmation supplier (Fix C, split-brain safety). When present, the firing
    /// check consults it to decide whether a STRICT-count quorum loss is a genuine partition or a
    /// stuck-promotion artifact: SUPPRESS the drain iff the EFFECTIVE quorum count (strict count +
    /// the stuck members individually co-confirmed SWIM-alive) still meets quorum — per-member
    /// sufficiency, so one genuinely-dead stuck member contributes 0 rather than vetoing the whole
    /// suppression. Default yields [`QuorumCoConfirmation#absent`] — never suppresses (legacy
    /// behaviour) until the wiring layer injects the FSM-backed signal post-construction.
    ///
    /// **A suppression is re-evaluated, never final (#1560).** Its inputs are transient — stuck members
    /// age out of SUSPECT, SWIM moves SUSPECTED peers to FAULTY — and neither producer schedules a second
    /// check for the same edge. A bare return therefore stranded the fence on whatever the gate read at
    /// the single firing instant: an isolated core suppressed once at `T` and then waited for an
    /// unrelated PASSIVE edge. The suppressed check re-arms at [#SUPPRESSED_RECHECK_INTERVAL] instead and
    /// fires only when the detector is still below threshold AND the gate no longer suppresses;
    /// recovery cancels it through the same scheduling slot.
    private volatile Supplier<QuorumCoConfirmation> coConfirmationSupplier = QuorumCoConfirmation::absent;
    /// True while the gate is suppressing; limits the suppression WARN to the first check of an episode.
    private volatile boolean suppressing;
    /// A6 cold-boot self-fence gate (2026-06-28). While the cluster is still in its cold-boot
    /// convergence window (the shared `swimIsBootingSupplier`: COLD_BOOT phase OR within the bounded
    /// post-boot window) SWIM has not yet confirmed peers HEALTHY, so the detector's effective quorum
    /// count is artificially low — firing the self-drain here terminates live nodes that are merely
    /// still converging (the cold-restart 3/5-wedge root cause: on a simultaneous full-cluster restart
    /// the SWIM-alive count decays 4→3→2 before first probe-acks land, crossing threshold and
    /// self-fencing healthy nodes). Default never-suppresses (legacy) until the wiring layer injects the
    /// supplier. Symmetric with the SWIM cold-boot FAULTY-suppression; a genuine minority simply
    /// self-fences once the bounded window elapses. The deferral is NOT a drop (#415): both intent
    /// producers are one-shot (a single firing check per below-edge / PASSIVE edge), so [`#emitIntent`]
    /// re-arms the originating check at `splitTimeout` cadence while suppressed — the drain fires once
    /// the window closes (guaranteed within [`AetherNode#COLD_BOOT_CONVERGENCE_WINDOW_MS`] of boot,
    /// since a node that ever reached quorum reads RECOVERING — never COLD_BOOT — so only the bounded
    /// wall-clock arm stays live).
    private volatile BooleanSupplier coldBootSupplier = () -> false;

    private QuorumLossDetector(MembershipConfig config,
                               IntSupplier coreCountSupplier,
                               IntSupplier memberCountSupplier,
                               TimeSource timeSource,
                               NttTimerScheduler scheduler) {
        this.config = config;
        this.coreCountSupplier = coreCountSupplier;
        this.memberCountSupplier = memberCountSupplier;
        this.timeSource = timeSource;
        this.scheduler = scheduler;
    }

    /// Production factory bound to the process-wide [`SharedScheduler`] and the system clock.
    public static QuorumLossDetector quorumLossDetector(MembershipConfig config,
                                                        IntSupplier coreCountSupplier,
                                                        IntSupplier memberCountSupplier) {
        return new QuorumLossDetector(config,
                                      coreCountSupplier,
                                      memberCountSupplier,
                                      TimeSource.system(),
                                      SharedScheduler::schedule);
    }

    /// Production factory with an explicit [`TimeSource`] (e.g. the node-wide HLC physical
    /// source).
    public static QuorumLossDetector quorumLossDetector(MembershipConfig config,
                                                        IntSupplier coreCountSupplier,
                                                        IntSupplier memberCountSupplier,
                                                        TimeSource timeSource) {
        return new QuorumLossDetector(config,
                                      coreCountSupplier,
                                      memberCountSupplier,
                                      timeSource,
                                      SharedScheduler::schedule);
    }

    /// Test factory accepting an explicit scheduler — required for deterministic firing
    /// without wall-clock advancement.
    public static QuorumLossDetector quorumLossDetector(MembershipConfig config,
                                                        IntSupplier coreCountSupplier,
                                                        IntSupplier memberCountSupplier,
                                                        TimeSource timeSource,
                                                        NttTimerScheduler scheduler) {
        return new QuorumLossDetector(config, coreCountSupplier, memberCountSupplier, timeSource, scheduler);
    }

    /// Edge input (#1853): some input of the derived member count changed — evaluate NOW, so the arm latch and
    /// the below-threshold window see the transition. Carries no value: the count is read from current state
    /// here, so the caller cannot hand in a stale or partial one, and a trigger need not know which input moved.
    @Contract
    public void reevaluate() {
        recompute();
    }

    /// Quorum-presence edge input (cluster-topology-overhaul Wave 9 Fix A). The
    /// `ClusterStateNotification` PASSIVE/ACTIVE edge — consensus's own committed-quorum verdict —
    /// is debounced through the SAME split-timeout `T` window as the count-driven path, instead
    /// of triggering an IMMEDIATE process-exit drain (the post-partition-heal self-destruct: a
    /// transient false-FAULTY storm dropped counted-members below quorum, PASSIVE fired, and the
    /// old direct `initiate(QUORUM_LOSS)` exited all nodes before the storm could clear). On
    /// `present == false` (PASSIVE) this arms a one-shot firing check at `T`, measuring `T` from
    /// THIS node's local quorum-loss observation (the ratified Wave-9 item-2 design); on
    /// `present == true` (ACTIVE, quorum regained) it cancels the pending check. The drain fires
    /// only if quorum is STILL lost when the window elapses. Arm is gated on `armed` — a
    /// never-quorate node never self-drains (cold-start guard, shared with the count path).
    @Contract
    public synchronized void onQuorumPresence(boolean present) {
        if (present) {
            quorumPresenceLost = false;
            suppressing = false;
            cancelPresenceFuture();
            publishReport();

            return;
        }

        if (!armed || quorumPresenceLost) {
            return;
        }

        quorumPresenceLost = true;
        schedulePresenceCheck(timeSource.nanoTime());
        publishReport();
    }

    /// Consensus-state edge input carrying the ROLE the edge proves (#2936 ruling): a #1790 demotion proves
    /// [ConsensusRole#OBSERVER], an ACTIVE edge proves [ConsensusRole#VOTER], a plain PASSIVE proves nothing
    /// ([ConsensusRole#UNCHANGED]: an observer that lost track of the decisions is still an observer). The role is set
    /// BEFORE the presence edge under one monitor, so the report never passes through `LOST` on a demotion or on a
    /// re-promotion. The presence edge is handled exactly as [#onQuorumPresence] (the drain path does not read the
    /// role).
    @Contract
    public synchronized void onConsensusEdge(boolean present, ConsensusRole role) {
        observerRole = role.observerAfter(observerRole);
        onQuorumPresence(present);
        publishReport();
    }

    /// Observer-resumed input (#2936 ruling): an observer applies committed decisions again (`ConsensusObserving`), so
    /// it is passive BY ROLE — including a configured observer whose first published edge this is.
    @Contract
    public synchronized void onObserverResumed() {
        observerRole = true;
        publishReport();
    }

    /// The consensus role a state edge proves (#2936 ruling). See [#onConsensusEdge].
    public enum ConsensusRole {
        VOTER,
        OBSERVER,
        UNCHANGED;
        boolean observerAfter(boolean observerBefore) {
            return switch (this) {
                case VOTER -> false;
                case OBSERVER -> true;
                case UNCHANGED -> observerBefore;
            };
        }
    }

    /// Register the consumer that will receive emitted [`QuorumLossIntent`]s. At E1 the
    /// wiring layer's consumer just logs; a later stage replaces it with the §8 drain
    /// trigger.
    @Contract
    public void setQuorumLossListener(Consumer<QuorumLossIntent> newListener) {
        listener = newListener;
    }

    /// Register the consumer of this node's own quorum report (#2936, see [#reportListener]). It is called with the
    /// CURRENT report at once, so a listener registered after the first edge still starts from the truth.
    @Contract
    public synchronized void setQuorumReportListener(Consumer<QuorumReport> newListener) {
        reportListener = newListener;
        newListener.accept(reported);
    }

    /// #3119 — whether this node's own current report is `LOST` (the value last published to [#reportListener]). Read
    /// by this node's membership FSM: a quorumless observer cannot hold a quorumless peer out of re-admission, because
    /// its own report clears only through that re-admission. Lock-free (see [#reported]).
    public boolean reportsQuorumLoss() {
        return reported == QuorumReport.LOST;
    }

    /// Inject the membership co-confirmation supplier (Fix C). Sampled at firing time (NOT at
    /// schedule time) so the suppression decision reflects state at the moment the `T` window
    /// elapses — exactly when the drain would otherwise commit. A `null` argument restores the
    /// default (`QuorumCoConfirmation::absent`, never-suppress legacy behaviour).
    @Contract
    public void setCoConfirmationSupplier(Supplier<QuorumCoConfirmation> supplier) {
        coConfirmationSupplier = supplier == null
                                 ? QuorumCoConfirmation::absent
                                 : supplier;
    }

    /// Inject the shared cold-boot gate (the same `swimIsBootingSupplier` the SWIM FAULTY-suppression
    /// uses). While it returns `true` the quorum-loss self-drain is deferred (see [#coldBootSupplier]).
    /// A `null` argument restores the default (never-suppress).
    @Contract
    public void setColdBootSupplier(BooleanSupplier supplier) {
        coldBootSupplier = supplier == null
                           ? () -> false
                           : supplier;
    }

    /// Terminal quiesce (#642), called from `AetherNode.stop()`. Latches the detector permanently off
    /// and cancels both scheduled slots: no check ever re-arms after this, whatever the member count
    /// subsequently does.
    ///
    /// **The emission guarantee is bounded, not absolute.** `stop()` is deliberately NOT synchronized —
    /// the firing checks hold this object's monitor while they call `listener.accept`, and the listener
    /// IS the drain path, so taking the lock here would block node shutdown behind a drain in progress.
    /// The cost of that choice is a real window: a check that has already passed [`#emitIntent`]'s
    /// `stopped` read when `stop()` lands will still invoke the listener. So the honest claim is that
    /// **at most one already-in-flight intent may be emitted concurrently with `stop()`**, and none
    /// afterwards — not "none, ever". Callers needing the absolute property must order `stop()` before
    /// whatever the listener resolves against; `EmberCluster` does exactly that by removing the node
    /// from its registry.
    ///
    /// The latch, not the cancellation, is what closes the ghost. [`SharedScheduler`] is process-wide
    /// and hands each task body to a virtual thread, so `cancel(false)` cannot stop a check already
    /// dispatched. The latch is set BEFORE the cancels so a racing check sees it at whichever guarded
    /// point it reaches next.
    ///
    /// **Why a stopped detector is dangerous without this.** `presenceSampler.stop()` freezes the
    /// member count at its last value, which on a shutting-down node is below threshold. The #415
    /// re-arm then retries off that frozen count at `splitTimeout` cadence until the cold-boot window
    /// measured from the OLD boot expires — and then fires. Under a shared-JVM host (forge/Ember) the
    /// drain is resolved by node id against the LIVE registry, so the ghost intent terminates the
    /// node's NEXT incarnation rather than the dead one that armed it.
    @Contract
    public void stop() {
        stopped = true;
        cancelPendingFuture();
        cancelPresenceFuture();
    }

    /// The member count derived from current state (includes self). Evaluated on every call — this is the one
    /// place the supplier is read, so no consumer can hold a value older than its own evaluation. Pure.
    public int currentMemberCount() {
        return memberCountSupplier.getAsInt();
    }

    /// Observability — whether the detector has ever observed a quorate member count. Once
    /// armed it never resets; the firing check is suppressed while unarmed (cold-start guard).
    public boolean isArmed() {
        return armed;
    }

    /// Observability — current required threshold derived from the configured core count.
    /// Returns `0` while the core count is unknown (firing suppressed).
    public int currentRequiredThreshold() {
        return requiredThresholdFor(coreCountSupplier.getAsInt());
    }

    /// Observability — whether the detector is currently below threshold. Returns `false`
    /// while the core count is unknown (no threshold to compare against yet).
    public boolean isBelowThreshold() {
        var threshold = currentRequiredThreshold();

        return threshold > 0 && currentMemberCount() < threshold;
    }

    /// Observability — `some(timestamp)` if currently below threshold (giving the monotonic
    /// nanos at which the current below-window started); `none()` otherwise.
    public Option<Long> belowThresholdSinceNanos() {
        var since = belowThresholdSinceNanos.get();

        return since == Long.MIN_VALUE
               ? none()
               : some(since);
    }

    /// Synchronized so the count read and the window edge it implies are one step: unsynchronized, a stale
    /// quorate read applied after a fresh below-threshold one closes the window with nothing left to reopen it.
    private synchronized void recompute() {
        var threshold = requiredThresholdFor(coreCountSupplier.getAsInt());
        var quorumCount = currentMemberCount();
        var nowBelow = threshold > 0 && quorumCount < threshold;
        var now = timeSource.nanoTime();

        if (threshold > 0 && quorumCount >= threshold) {
            armed = true;
        }

        reconcileWindow(nowBelow, now);
        publishReport();
    }

    /// Push the quorum-loss report to [#reportListener] when it changed (#2936). A never-armed node reports nothing:
    /// at cold boot every node is below threshold, and reporting it would make peers hold each other out while the
    /// cluster forms [taste, marked: mirrors the drain's own arm gate]. Callers hold this object's monitor.
    @Contract
    private void publishReport() {
        var report = currentReport();

        if (report != reported) {
            log.info("Quorum report (#2936): {} -> {}",
                     reported,
                     report);
            reported = report;
            reportListener.accept(report);
        }
    }

    /// Role first (#2936 ruling): a passive-by-role node is never quorum-less, whatever its count or presence says.
    /// Read by the node's suspicion reports at every sample; synchronized so it never sees a half-applied window or presence edge.
    public synchronized QuorumReport currentReport() {
        if (observerRole) {
            return QuorumReport.OBSERVER;
        }

        return armed && (belowThresholdSinceNanos.get() != Long.MIN_VALUE || quorumPresenceLost)
               ? QuorumReport.LOST
               : QuorumReport.HELD;
    }

    private synchronized void reconcileWindow(boolean nowBelow, long now) {
        var wasBelow = belowThresholdSinceNanos.get() != Long.MIN_VALUE;

        if (nowBelow && !wasBelow) {
            enterBelowWindow(now);
        } else if (!nowBelow && wasBelow) {
            exitBelowWindow();
        }
    }

    private void enterBelowWindow(long now) {
        belowThresholdSinceNanos.set(now);
        scheduleFiringCheck(now);
    }

    private void exitBelowWindow() {
        belowThresholdSinceNanos.set(Long.MIN_VALUE);
        suppressing = false;
        cancelPendingFuture();
    }

    private void scheduleFiringCheck(long windowStartNanos) {
        scheduleFiringCheck(windowStartNanos, config.splitTimeout());
    }

    private void scheduleFiringCheck(long windowStartNanos, TimeSpan delay) {
        if (stopped) {
            return;
        }

        cancelPendingFuture();
        var future = scheduler.schedule(() -> onFiringCheck(windowStartNanos), delay);

        pendingFuture.set(future);
    }

    private void cancelPendingFuture() {
        var prev = pendingFuture.getAndSet(null);

        if (prev != null) {
            prev.cancel(false);
        }
    }

    private void schedulePresenceCheck(long armedAtNanos) {
        schedulePresenceCheck(armedAtNanos, config.splitTimeout());
    }

    private void schedulePresenceCheck(long armedAtNanos, TimeSpan delay) {
        if (stopped) {
            return;
        }

        cancelPresenceFuture();
        var future = scheduler.schedule(() -> onPresenceCheck(armedAtNanos), delay);

        presenceFuture.set(future);
    }

    private void cancelPresenceFuture() {
        var prev = presenceFuture.getAndSet(null);

        if (prev != null) {
            prev.cancel(false);
        }
    }

    /// Fires the quorum-loss drain intent iff quorum presence is STILL lost when the `T` window
    /// elapses (a re-ACTIVE within the window cleared `quorumPresenceLost` and cancelled this
    /// task). Mirrors the count-path firing check's arm + still-lost re-verification.
    @Contract
    private synchronized void onPresenceCheck(long armedAtNanos) {
        if (stopped || !armed || !quorumPresenceLost) {
            return;
        }

        presenceFuture.set(null);
        var threshold = requiredThresholdFor(coreCountSupplier.getAsInt());
        var quorumCount = currentMemberCount();

        if (suppressedByCoConfirmation(quorumCount, threshold)) {
            schedulePresenceCheck(armedAtNanos, SUPPRESSED_RECHECK_INTERVAL);

            return;
        }

        var intent = QuorumLossIntent.quorumLossIntent(armedAtNanos, quorumCount, threshold);

        emitIntent(intent, () -> schedulePresenceCheck(armedAtNanos));
    }

    private synchronized void onFiringCheck(long windowStartNanos) {
        if (stopped || belowThresholdSinceNanos.get() != windowStartNanos) {
            return;
        }

        var threshold = requiredThresholdFor(coreCountSupplier.getAsInt());
        var quorumCount = currentMemberCount();

        if (!armed || threshold <= 0 || quorumCount >= threshold) {
            return;
        }

        if (suppressedByCoConfirmation(quorumCount, threshold)) {
            scheduleFiringCheck(windowStartNanos, SUPPRESSED_RECHECK_INTERVAL);

            return;
        }

        pendingFuture.set(null);
        var intent = QuorumLossIntent.quorumLossIntent(timeSource.nanoTime(), quorumCount, threshold);

        emitIntent(intent, () -> scheduleFiringCheck(windowStartNanos));
    }

    /// Fix C co-confirmation gate (refined to per-member sufficiency). SUPPRESS the QUORUM_LOSS
    /// drain iff the EFFECTIVE quorum count meets `threshold`, where effective =
    /// `strictCount + (stuck members individually co-confirmed SWIM-alive)`. A stuck member is one
    /// present in the counted (MEMBER+SUSPECT) set but absent from the STRICT MEMBER-only count —
    /// a promotion that has not (yet) completed (the QUIC-link-gated MEMBER promotion wedged
    /// pre-MEMBER after a false-FAULTY storm, or a transient SLOW-APPLY stall).
    ///
    /// This is what makes the gate safe against split-brain: every member added to `strictCount`
    /// is one whose SWIM probe-acks reached THIS node, hence provably on OUR side of any genuine
    /// partition — counting it toward effective quorum can never mask a true split. A genuinely
    /// partitioned member is NOT SWIM-alive (FAULTY/UNKNOWN — no probe-acks), so it contributes
    /// `0` and a real minority partition keeps the effective count below threshold, letting the
    /// genuine self-fence proceed. The previous all-or-nothing rule was the false-fence bug: a
    /// single SWIM-dead stuck member vetoed suppression even when the remaining SWIM-alive stuck
    /// members alone restored effective quorum. Returns `false` (drain proceeds) whenever the
    /// supplier is unwired/absent or the effective count is still below threshold. On suppression
    /// logs WARN with the full per-member breakdown (effective vs threshold, which stuck members
    /// co-confirmed alive, which not) — audit-log-grade operator evidence — once per suppression
    /// episode; the #1560 re-checks that keep it suppressed log at DEBUG.
    private boolean suppressedByCoConfirmation(int strictCount, int threshold) {
        var coConfirmation = coConfirmationSupplier.get();

        if (!coConfirmation.suppresses(threshold)) {
            suppressing = false;

            return false;
        }

        if (suppressing) {
            log.debug("QUORUM_LOSS drain still SUPPRESSED by membership co-confirmation: effectiveQuorumCount={} >= "
                     + "threshold={} — re-checking in {}",
                      coConfirmation.effectiveQuorumCount(),
                      threshold,
                      SUPPRESSED_RECHECK_INTERVAL);

            return true;
        }

        suppressing = true;
        log.warn("QUORUM_LOSS drain SUPPRESSED by membership co-confirmation: detectorStrictCount={} < threshold={} "
                + "BUT effectiveQuorumCount={} (snapshot strict {} + {} SWIM-alive stuck) >= threshold — treating "
                + "as stuck-promotion artifact, NOT quorum loss. countedMembers={} swimAliveStuck={} swimDeadStuck={}",
                 strictCount,
                 threshold,
                 coConfirmation.effectiveQuorumCount(),
                 coConfirmation.strictCount(),
                 coConfirmation.swimAliveStuckCount(),
                 coConfirmation.countedCount(),
                 coConfirmation.swimAliveStuckMembers(),
                 coConfirmation.swimDeadStuckMembers());

        return true;
    }

    /// Emit the intent (Fix D.2: log the strict quorum count actually used + the counted-members
    /// view and the per-member co-confirmation breakdown at the fire point, so any future firing —
    /// genuine or false — is one-grep diagnosable. The effective count printed here is what the
    /// gate computed: when it is `< threshold` the fence is genuine; a fire with effective `>=`
    /// threshold would be a co-confirmation/gate bug, made visible by this very line).
    @Contract
    private void emitIntent(QuorumLossIntent intent, Runnable coldBootRearm) {
        // #642 last gate before any effect: `stop()` may have landed after the caller's own check,
        // and neither the re-arm nor the listener call may outlive the owning node.
        if (stopped) {
            return;
        }

        if (coldBootSupplier.getAsBoolean()) {
            log.warn("QUORUM_LOSS drain SUPPRESSED (cold-boot convergence): observedStrictQuorumCount={} "
                    + "requiredThreshold={} — node is still forming and SWIM has not yet confirmed peers "
                    + "HEALTHY; deferring self-fence until the cold-boot window elapses (prevents healthy "
                    + "nodes self-draining on a simultaneous full-cluster restart)",
                     intent.observedLocalQuorumCount(),
                     intent.requiredThreshold());
            // #415: re-arm the originating check instead of dropping the intent. Both producers fire
            // once per edge and the latched window/presence state never re-schedules, so a bare return
            // strands the self-fence permanently. Re-arming at `splitTimeout` cadence retries the check
            // until the bounded cold-boot window elapses; recovery cancels the re-armed future through
            // the path's own scheduling slot (pendingFuture / presenceFuture), and the cancel-prior idiom
            // in those schedulers keeps exactly one re-check in flight (no pile-up under repeated ticks).
            coldBootRearm.run();

            return;
        }

        var coConfirmation = coConfirmationSupplier.get();

        log.warn("QUORUM_LOSS drain INTENT firing: observedStrictQuorumCount={} requiredThreshold={} "
                + "effectiveQuorumCount={} (snapshot strict {} + {} SWIM-alive stuck) countedMembers={} "
                + "swimAliveStuck={} swimDeadStuck={} — initiating self-drain (split-brain self-fence)",
                 intent.observedLocalQuorumCount(),
                 intent.requiredThreshold(),
                 coConfirmation.effectiveQuorumCount(),
                 coConfirmation.strictCount(),
                 coConfirmation.swimAliveStuckCount(),
                 coConfirmation.countedCount(),
                 coConfirmation.swimAliveStuckMembers(),
                 coConfirmation.swimDeadStuckMembers());
        listener.accept(intent);
    }

    /// Same shape as `ClusterTopologyManagerRecord.quorumThreshold(int)` — `configured / 2 + 1`.
    /// Returns `0` for unknown (`coreCount < 1`).
    private static int requiredThresholdFor(int coreCount) {
        return coreCount < 1
               ? 0
               : coreCount / 2 + 1;
    }

    @Contract
    private static void ignoreReport(QuorumReport report) {
    // intentionally empty — default report listener prior to wiring
    }

    @Contract
    private static void ignoreIntent(QuorumLossIntent intent) {
    // intentionally empty — default listener prior to wiring
    }
}
