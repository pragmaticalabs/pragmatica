// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.OperatingSystemMXBean;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.DoubleAdder;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.pragmatica.lang.Unit;
import org.pragmatica.aether.metrics.invocation.InvocationMetricsCollector;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.cluster.metrics.ClusterDirectory;
import org.pragmatica.cluster.metrics.CommunityReport;
import org.pragmatica.cluster.metrics.DirectoryVersion;
import org.pragmatica.cluster.metrics.MetricObservation;
import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPing;
import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPong;
import org.pragmatica.cluster.metrics.ConnectivityState;
import org.pragmatica.cluster.metrics.PeerConnectivityObservation;
import org.pragmatica.cluster.metrics.PeerObservationBuffer;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.DrainView;
import org.pragmatica.consensus.drain.DrainViewHolder;
import org.pragmatica.consensus.drain.TokenCompare;
import org.pragmatica.consensus.drain.ReportedInstance;
import org.pragmatica.consensus.leader.LeaderManager;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageReceiver;
import org.pragmatica.utility.RingBuffer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


public interface ClusterSyncCollector {
    String CPU_USAGE = "cpu.usage";
    String HEAP_USED = "heap.used";
    String HEAP_MAX = "heap.max";
    String HEAP_USAGE = "heap.usage";
    Map<String, Double> collectLocal();

    @Contract
    void recordCall(MethodName method, long durationMs);

    @Contract
    void recordCustom(String name, double value);

    @Contract
    void setInvocationMetricsProvider(InvocationMetricsCollector provider);

    Map<NodeId, Map<String, Double>> allMetrics();

    /// Producer-stamped observations, suitable for forwarding without changing freshness.
    default Map<NodeId, MetricObservation> allObservations() {
        return Map.of();
    }

    Map<String, Double> metricsFor(NodeId nodeId);
    Map<NodeId, List<MetricsSnapshot>> historicalMetrics();

    /// Temporal point-sampling resolution of the bounded operational history.
    default TimeSpan historyResolution() {
        return TimeSpan.timeSpan(1).seconds();
    }

    /// Membership-v2: per-node `NodeReportedState` (SYNCING / READY / DRAINING) as last reported
    /// on the metrics pong. This is the real, node-authoritative work-state that replaced the
    /// synthetic per-node lifecycle enum. Sourced from the wired `ClusterSyncPongSignalFan`
    /// readiness view. Default empty for test doubles that wire no fan.
    /// Supplemental fresh governor evidence, read on demand without extending source freshness.
    default org.pragmatica.lang.Unit setCommunityReadinessSupplier(Supplier<Map<NodeId, NodeReportedState>> supplier) {
        return org.pragmatica.lang.Unit.unit();
    }

    default Map<NodeId, NodeReportedState> reportedStates() {
        return Map.of();
    }

    /// Readiness-broadcast (failover-readability): the LEADER's authoritative `NodeId →
    /// lifecycle-state-name` view, read straight from the pong-signal-fan snapshot (NOT through
    /// the follower-cache fallback in [reportedStates], so there is no feedback loop). Stamped
    /// onto the outgoing `ClusterSyncPing.readinessView` by the leader's `broadcastPing`. Empty on
    /// followers (their fan holds no readiness) and for test doubles. The values are the plain
    /// `NodeReportedState` names, matching the pong's `lifecycleState` wire encoding.
    default Map<NodeId, String> authoritativeReadinessView() {
        return Map.of();
    }

    /// Readiness-broadcast (failover-readability): TRUE when this node can serve an
    /// authoritative-or-fresh readiness view — i.e. it is the leader (authoritative fan view) or a
    /// follower whose cached leader view is still fresh (cached-leader matches the current leader
    /// and the entry is within TTL). The read routes turn FALSE into HTTP 503 + leader hint rather
    /// than a misleading `200 []`. Default FALSE for test doubles that wire no leader manager.
    default boolean hasAuthoritativeReadiness() {
        return false;
    }

    /// Provisioning-stickiness fix — the STICKILY-retained set of node ids the most-recent (highest
    /// rabia-term) leader reported as IN-FLIGHT provisioning on its broadcast `ClusterSyncPing`. A
    /// new leader seeds its in-flight provisioning set from this on leadership gain (via
    /// `LeaderReconciler::setRetainedDispatchedSupplier`) so it does NOT re-dispatch replacements the
    /// prior leader already provisioned. Unlike the readiness cache this is term-fenced but NOT
    /// TTL-gated — it must survive a leaderless gap. Default `Set.of()` (no retained set; test
    /// doubles inherit, fresh collectors before any leader ping).
    default Set<NodeId> retainedDispatchedNodes() {
        return Set.of();
    }

    /// Readiness-broadcast (failover-readability): wire the leader manager, monotonic clock, and
    /// ping interval used by the follower readiness cache. After this is wired, [reportedStates]
    /// falls back to the cached leader view on followers and [hasAuthoritativeReadiness] reflects
    /// leader-or-fresh-cache. Default no-op so the many test doubles that implement this interface
    /// need no override. Production wires it in `AetherNode`.
    @Contract
    default void setReadinessViewContext(LeaderManager leaderManager, LongSupplier nowNanos, TimeSpan pingInterval) {}

    record MetricsSnapshot(long timestamp, Map<String, Double> metrics) {}

    /// Test-only synthetic-history injection. Appends `snapshot` to the
    /// historical ring buffer for `nodeId` without going through the normal
    /// `collectLocal()` → `addToHistory(self, ...)` path. Used by the
    /// `/api/metrics/backfill` dev-mode endpoint (P-NEW-D, 2026-05-21) to
    /// seed deterministic historical samples for TC-11-H1-historical-metrics-range
    /// without waiting hours for the sliding window to populate organically.
    /// Default no-op so the dozens of test stubs that implement this
    /// interface don't all need an override.
    @Contract
    default void injectHistoricalSnapshot(NodeId nodeId, MetricsSnapshot snapshot) {}

    @Contract
    void removeNode(NodeId nodeId);

    @MessageReceiver
    @Contract
    void onMembershipDecision(MembershipDecision decision);

    @MessageReceiver
    @Contract
    void onClusterSyncPing(ClusterSyncPing ping);

    @MessageReceiver
    @Contract
    void onClusterSyncPong(ClusterSyncPong pong);

    long observedRabiaTerm();
    Epoch observedEpoch();
    List<CommunityReport> collectCommunityReports();

    @Contract
    void setCommunityReportSupplier(Supplier<List<CommunityReport>> supplier);

    @Contract
    void addPongListener(Consumer<ClusterSyncPong> listener);

    long DEFAULT_slidingWindowMs = 2 * 60 * 60 * 1000L;

    @Contract
    void setPongSignalFan(ClusterSyncPongSignalFan fan);

    @Contract
    void setPeerObservationBuffer(PeerObservationBuffer buffer);

    /// RC1 (S01 fix) — wire the SWIM-backed predicate that answers "is this peer
    /// observed as ALIVE in our local SWIM membership view?". Used to verify owner-
    /// broadcast eviction hints (`ClusterSyncPing.evictionHints`) — when SWIM says
    /// ALIVE, the follower REFUSES the owner's hint, preserving the independent-
    /// observers property. Default no-op (test doubles inherit; production wires
    /// in `AetherNode` to consult `CoreSwimHealthDetector.healthOf`).
    @Contract
    default void setPeerLocallyAlive(java.util.function.Predicate<NodeId> predicate) {}

    /// RC1 (S01 fix, owner-side symmetry) — query the SWIM-backed predicate wired via
    /// [setPeerLocallyAlive]. Returns whether `peer` is observed ALIVE (SWIM HEALTHY) in
    /// the local membership view. Default `true` (no SWIM info → behave as before).
    /// `ClusterSyncContext.emitPingTimeoutIfExceeded` consults this BEFORE soft-evicting a
    /// peer on ping-timeout, so the owner refuses to evict a SWIM-HEALTHY peer — the same
    /// guard `processEvictionHints` already applies follower-side. Reuses the single
    /// predicate wired in `AetherNode` (no second wiring path).
    default boolean peerLocallyAlive(NodeId peer) {
        return true;
    }

    /// Option 1 (S01) — wire the consumer that feeds a transport-unreachable HINT into SWIM when a
    /// peer misses `pingTimeoutThreshold` pongs. `ClusterSyncContext.emitPingTimeoutIfExceeded`
    /// invokes [reportUnreachable] (after the SWIM-HEALTHY early-skip) INSTEAD of the former
    /// destructive `network.disconnect` + eviction-hint broadcast. Mirrors the [setPeerLocallyAlive]
    /// injection pattern. Default no-op (test doubles inherit; production wires
    /// `SwimAssembly.pingTimeoutReporter`, which records a `PEER_UNRESPONSIVE` SWIM hint, #1061).
    @Contract
    default void setUnreachableReporter(Consumer<NodeId> reporter) {}

    /// Option 1 (S01) — report `peer` to SWIM as transport-unreachable evidence via the consumer
    /// wired through [setUnreachableReporter]. The hint floors SWIM's suspect window and corroborates a
    /// lone first-hand FAULTY even with the link CONNECTED. A later pong from the peer retracts it
    /// (`SwimAssembly.pongResponsiveReporter`, #1061); only a SWIM probe-ack ends the suspicion itself.
    /// Default no-op (no reporter wired → silently ignored, preserving prior test-double behavior).
    @Contract
    default void reportUnreachable(NodeId peer) {}

    /// Emit one `PeerConnectivityObservation` per topology peer (excluding `self`)
    /// into the wired `PeerObservationBuffer`. Peers in `connected` get state
    /// `CONNECTED`; peers in `topology` but absent from `connected` get state
    /// `DISCONNECTED`. Invoked periodically by `ClusterSyncScheduler` to keep
    /// the leader-side aggregator continuously fed (eliminates the
    /// transition-only buffer-decay race). See
    /// `reachability-aggregator-spec.md` "Periodic Observation Mode".
    @Contract
    void emitPeriodicConnectivity(Set<NodeId> topology, Set<NodeId> connected, NodeId self, long nowMs);

    /// Membership v2 (§7.5.3) — wire the node-reported readiness state supplier so
    /// `buildPong()` stamps `current().name()` (SYNCING|READY|DRAINING) onto
    /// `ClusterSyncPong.lifecycleState`. Default no-op leaves the field at the
    /// `NodeReportedState.SYNCING` default (test doubles inherit; production wires in `AetherNode`).
    @Contract
    default void setNodeReportedStateSupplier(Supplier<NodeReportedState> supplier) {}

    /// #3413 P7a — wire the supplier of the node's final `reported` answer so `buildPong()` stamps it onto
    /// `ClusterSyncPong.reported`. Default no-op leaves the field at `Option.none()`: a pong carries the node's final
    /// answer or none, never a default derived from the node id (test doubles inherit; production wires in `AetherNode`).
    @Contract
    default void setReportedInstanceSupplier(Supplier<Option<ReportedInstance>> supplier) {}

    /// Per-process random boot token stamped onto `ClusterSyncPong.incarnation`. Independent of SWIM
    /// refutation counters; compared by EQUALITY only — a restarted process carries a new, unordered token.
    default org.pragmatica.lang.Unit setMembershipIncarnationSupplier(LongSupplier supplier) {
        return org.pragmatica.lang.Unit.unit();
    }

    /// Per-process random boot token stamped onto every [MetricObservation]; equality only, never ordered.
    @Contract
    default void setIncarnationSupplier(java.util.function.LongSupplier supplier) {}

    /// Membership v2 (B5a) — wire the handler invoked whenever an inbound `ClusterSyncPing`
    /// carries THIS node in its global `drainNodes` set. Invoked AFTER the existing
    /// fencing/metrics/eviction-hint handling. Production wires it in `AetherNode` to
    /// `DrainProcedure.initiate(DrainReason.COMMANDED)` + `holder.onDrainStarted()`. The handler
    /// MUST be idempotent — it is invoked on every drain-targeted ping (DrainProcedure is CAS-guarded).
    /// Default no-op leaves pre-B5a behavior unchanged (test doubles inherit).
    @Contract
    default void setDrainCommandHandler(Runnable handler) {}

    /// #4715 — run each time this node has answered a ping of the leader with `SETTLED` and the transport took the frame. The drain waits
    /// for it before it halts, so that the leader can have the report.
    @Contract
    default void setSettledAnsweredListener(Runnable listener) {}

    /// #4715 — whether `nodeId` has said `SETTLED`. The answer outlives the eviction of the node from [#reportedStates], which
    /// follows its halt at once; a later report of another state from the same id withdraws it.
    default boolean reportedSettled(NodeId nodeId) {
        return reportedStates().get(nodeId) == NodeReportedState.SETTLED;
    }

    /// Observer for the leader's broadcast drain set (#2014). Invoked on every authoritative ping,
    /// an empty set included (absence is how a cancelled drain is noticed), on EVERY receiver and not only on the targets, so a follower
    /// learns of a planned departure while the leader is the only node that saw `DrainRequested`.
    /// Must be idempotent: pings repeat the set until the drain is cleared. Default no-op.
    @Contract
    default void setDrainSetObserver(java.util.function.Consumer<Set<NodeId>> observer) {}

    /// The leader's own feed of the observer above (#3413 P10b, G34 m1): the leader never receives its own ping, so its broadcast path
    /// offers the global drain set it just broadcast. Default no-op for test doubles.
    @Contract
    default void offerOwnDrainSet(Set<NodeId> targets) {}

    /// The holder the ping handler offers the leader's stamped drain view to (#3413 P10b). One holder per node, shared
    /// with the node's own leader stamp, so the leader and a follower read the ledger through the same type. Default no-op
    /// for test doubles; `null` resets an implementation to a private holder.
    @Contract
    default void setDrainViewHolder(DrainViewHolder holder) {}

    /// The boot token of THIS process, the identity the drain head's `processToken` is compared with before the node drains (#3980 D1, INV-P': the
    /// receiver is the process-identity enforcer). Read at each command; 0 is unknown. Default no-op for test doubles (the implementation reads 0).
    @Contract
    default void setSelfBootToken(LongSupplier token) {}

    /// The global `drainNodes` set carried by the latest authoritative `ClusterSyncPing` — every node
    /// the leader has commanded to drain, self included when targeted. Read by the departure push so a
    /// drainer excludes the nodes leaving WITH it (issue #1818): this ping is the only carrier of that
    /// knowledge at drain-command time, seconds ahead of any peer's DEPARTING edge. Empty until an
    /// authoritative ping arrives; default empty for test doubles.
    default Set<NodeId> commandedDrainNodes() {
        return Set.of();
    }

    /// Observation exchange is leader-independent. These predicates authorize only control
    /// effects and core-reachability evidence; unconfigured collectors fail closed.
    @Contract
    default void setPingAuthority(Predicate<NodeId> isCore, Predicate<NodeId> isCurrentLeader) {}

    /// The sender gate of the pong path (I-W14): a directory attached to a pong is installed only from a core, the current leader, or this
    /// node's own governor. `isOwnGovernor` is the governor lookup; unconfigured collectors accept a directory from no governor.
    @Contract
    default void setDirectoryGovernor(Predicate<NodeId> isOwnGovernor) {}

    /// The version of the directory this node holds, or [DirectoryVersion#NONE]. Reported on every ping and pong so a responder stops
    /// attaching a directory the asker already holds.
    default DirectoryVersion heldDirectoryVersion() {
        return DirectoryVersion.NONE;
    }

    /// The directory this node holds: cached from an authority ping or an accepted pong, or produced by this node as leader. Nothing on a
    /// worker reads it yet.
    default Option<ClusterDirectory> heldDirectory() {
        return Option.none();
    }

    /// The directory this node produced as leader: held under the same acceptance rule as a received one, so a producer behind the
    /// directory it already holds installs nothing. Returns whether it was installed.
    @Contract
    default boolean installProducedDirectory(ClusterDirectory directory) {
        return false;
    }

    /// Authoritative live membership eligibility for observation producers; does not gate responses.
    default Unit setMetricsProducerEligibility(Predicate<NodeId> isEligible) {
        return Unit.unit();
    }

    /// Invoked only for identified core senders whose term is not older than observed authority.
    @Contract
    default void setCorePingObserver(Runnable observer) {}

    /// The departed workers this node neither pings nor answers (#4678). A worker keeps its instances while a core answers it, so an answer
    /// after its committed departure would leave them running beside their replacements. Unconfigured collectors know no departed worker.
    @Contract
    default void setDepartedWorkers(Predicate<NodeId> isDepartedWorker) {}

    /// Whether `peer` is a departed worker this node must stay silent to; see [#setDepartedWorkers]. A worker whose last report is `DRAINING`
    /// is not one yet, whatever its record says: it ends by its own drain timer, and the leader learns the end of the drain only from its
    /// answer to a ping (#4715). Its `SETTLED`, or any other report, ends the exception.
    default boolean isDepartedWorker(NodeId peer) {
        return false;
    }

    /// Monotonic elapsed time since this node directly received a pong from the peer.
    /// Absence means no direct evidence; it is neither a health assertion nor an inferred death.
    /// Hierarchical core polling covers cores and governors, while governor health reports cover workers.
    default Option<TimeSpan> sinceLastPong(NodeId peer) {
        return Option.none();
    }

    static ClusterSyncCollector clusterSyncCollector(NodeId self, ClusterNetwork network) {
        return new ClusterSyncCollectorImpl(self, network, DEFAULT_slidingWindowMs);
    }

    static ClusterSyncCollector clusterSyncCollector(NodeId self, ClusterNetwork network, long slidingWindowMs) {
        return new ClusterSyncCollectorImpl(self, network, slidingWindowMs);
    }
}

class ClusterSyncCollectorImpl implements ClusterSyncCollector {
    private final Map<NodeId, MetricObservation> observations = new ConcurrentHashMap<>();
    private final AtomicLong observationSequence = new AtomicLong();
    private Option<MetricObservation> localSample = Option.none();

    private static final Logger log = LoggerFactory.getLogger(ClusterSyncCollectorImpl.class);

    private final long slidingWindowMs;

    private static final int MAX_HISTORY_POINTS_PER_PRODUCER = 120;

    private final int ringBufferCapacity;
    private final TimeSpan historySamplePeriod;
    private final Map<NodeId, Long> lastHistoryBucket = new ConcurrentHashMap<>();
    private final NodeId self;
    private final ClusterNetwork network;
    private final OperatingSystemMXBean osMxBean;
    private final MemoryMXBean memoryMxBean;
    private final ConcurrentHashMap<MethodName, CallStats> callStats = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Double> customMetrics = new ConcurrentHashMap<>();
    private volatile InvocationMetricsCollector invocationMetricsProvider;
    private final ConcurrentHashMap<NodeId, Map<String, Double>> remoteMetrics = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<NodeId, RingBuffer<MetricsSnapshot>> historicalMetricsMap = new ConcurrentHashMap<>();

    /// The authority-ping fence (#1529): the highest `(cluster incarnation, rabiaTerm)` an accepted
    /// authority ping carried. A cold restart restarts the Rabia term, so a raw-term high-water would
    /// refuse every authority ping of the new run once #1533 advances the incarnation; ordering by
    /// incarnation first, a higher incarnation resets the term high-water.
    private final AtomicReference<PingFence> pingFence = new AtomicReference<>(PingFence.ZERO);
    private final AtomicReference<Epoch> observedEpoch = new AtomicReference<>(Epoch.ZERO);

    private final AtomicReference<Supplier<List<CommunityReport>>> communityReportSupplier = new AtomicReference<>(List::of);

    private final CopyOnWriteArrayList<Consumer<ClusterSyncPong>> pongListeners = new CopyOnWriteArrayList<>();

    private final AtomicReference<ClusterSyncPongSignalFan> pongSignalFan = new AtomicReference<>(ClusterSyncPongSignalFan.NOOP);

    private final AtomicReference<PeerObservationBuffer> peerObservationBuffer = new AtomicReference<>(PeerObservationBuffer.NOOP);

    /// RC1 (S01 fix) — SWIM-backed predicate "is this peer observed ALIVE locally". Used
    /// to verify owner-broadcast eviction hints (`ClusterSyncPing.evictionHints`). Default
    /// is "always alive" (safe — refuses all hints) until the wiring layer plugs in a real
    /// SWIM accessor. Set by `AetherNode` to `nodeId -> swimProtocol.healthOf(nodeId) ==
    /// SwimHealth.HEALTHY`. When this predicate returns TRUE for a peer, the follower
    /// IGNORES the owner's eviction hint for that peer — independence preserved.
    private final AtomicReference<java.util.function.Predicate<NodeId>> peerLocallyAlive = new AtomicReference<>(_ -> true);

    /// Option 1 (S01) — consumer that feeds a transport-unreachable HINT into SWIM on ping-timeout.
    /// Default no-op until `AetherNode` wires `SwimAssembly.pingTimeoutReporter` (a `PEER_UNRESPONSIVE`
    /// SWIM hint, #1061). Replaces the former destructive disconnect. A later pong retracts the hint
    /// (`SwimAssembly.pongResponsiveReporter`); the SWIM suspicion itself ends only on a SWIM probe-ack.
    private final AtomicReference<Consumer<NodeId>> unreachableReporter = new AtomicReference<>(_ -> {});

    /// Membership v2 (§7.5.3) — node-reported readiness state supplier. `buildPong()`
    /// stamps `current().name()` onto the pong's `lifecycleState` field, repurposing it
    /// to carry SYNCING|READY|DRAINING. Default `Option.none()` falls back to
    /// `NodeReportedState.SYNCING` until `setNodeReportedStateSupplier(...)` is wired.
    private final AtomicReference<Option<Supplier<NodeReportedState>>> nodeReportedStateSupplier = new AtomicReference<>(Option.none());

    /// #3413 P7a — supplier of the node's final `reported` answer. `buildPong()` reads it per pong; the default answers
    /// `Option.none()` until `setReportedInstanceSupplier(...)` is wired.
    private final AtomicReference<Supplier<Option<ReportedInstance>>> reportedInstanceSupplier = new AtomicReference<>(Option::none);

    /// Fresh governor readiness evaluated on every read, without caching or renewing evidence age.
    private final AtomicReference<Supplier<Map<NodeId, NodeReportedState>>> communityReadiness = new AtomicReference<>(Map::of);

    /// Membership/health incarnation is the per-process boot token, independent of SWIM refutation.
    private final AtomicReference<LongSupplier> membershipIncarnationSupplier = new AtomicReference<>(() -> 0L);

    /// Per-process boot token for raw producer samples; fixed throughout one process. Sequence orders
    /// samples within one token; a different token is a different process ([MetricObservation#isAfter]).
    private final AtomicReference<java.util.function.LongSupplier> incarnationSupplier = new AtomicReference<>(() -> 0L);

    /// Membership v2 (B5a) — handler invoked when an inbound DRAIN ping is received. Default
    /// no-op until `setDrainCommandHandler(...)` wires the local `DrainProcedure`. Invoked on
    /// every DRAIN ping; the handler must be idempotent (DrainProcedure is CAS-guarded).
    private final AtomicReference<java.util.function.Consumer<Set<NodeId>>> drainSetObserver = new AtomicReference<>(_ -> {});

    private final AtomicReference<Runnable> drainCommandHandler = new AtomicReference<>(() -> {});

    private final AtomicReference<Runnable> settledAnsweredListener = new AtomicReference<>(() -> {});

    private final Set<NodeId> settledSenders = ConcurrentHashMap.newKeySet();
    /// The nodes whose last report is `DRAINING`: they have acknowledged their drain and have not ended it.
    private final Set<NodeId> drainingSenders = ConcurrentHashMap.newKeySet();

    /// The holder the authoritative ping's drain view is offered to (#3413 P10b). Private until the assembly injects the node's one holder.
    private final AtomicReference<DrainViewHolder> drainViewHolder = new AtomicReference<>(DrainViewHolder.drainViewHolder());

    /// The senders whose view-less drain command was already logged at WARN in the current viewless streak (#3980 D1, F4); cleared when self leaves the set or a view arrives.
    private final Set<NodeId> viewlessWarned = ConcurrentHashMap.newKeySet();
    /// This process's boot token (0 until the assembly injects it: unknown, which never refuses a drain).
    private final AtomicReference<LongSupplier> selfBootToken = new AtomicReference<>(() -> 0L);
    /// The entries whose not-bound-to-this-process refusal was already logged at WARN (#3980 D1 round 3, I4): one WARN per entry (a view's head by its
    /// AcceptId, a viewless command by the process it names), not one per ping and not one per change of the last entry seen. Cleared with the
    /// streak: when a ping no longer names self.
    private final Set<String> unboundWarned = ConcurrentHashMap.newKeySet();
    /// Global drain set of the latest authoritative ping (issue #1818), recorded before the
    /// self-check so a drainer can see the nodes commanded to leave with it.
    private final AtomicReference<Set<NodeId>> commandedDrainNodes = new AtomicReference<>(Set.of());
    private final AtomicReference<Predicate<NodeId>> eligibleProducer = new AtomicReference<>(_ -> false);
    private final AtomicReference<Predicate<NodeId>> coreSender = new AtomicReference<>(_ -> false);
    private final AtomicReference<Predicate<NodeId>> authoritySender = new AtomicReference<>(_ -> false);
    private final AtomicReference<Predicate<NodeId>> ownGovernor = new AtomicReference<>(_ -> false);
    private final AtomicReference<Predicate<NodeId>> departedWorkers = new AtomicReference<>(_ -> false);

    private final AtomicReference<Option<ClusterDirectory>> heldDirectory = new AtomicReference<>(Option.none());

    private final AtomicReference<Runnable> corePingObserver = new AtomicReference<>(() -> {});

    private final ConcurrentHashMap<NodeId, Long> lastPongNanos = new ConcurrentHashMap<>();

    /// Readiness-broadcast (failover-readability) — the current leader signal, used both to decide
    /// whether `reportedStates()` serves the authoritative fan view (leader) or the follower cache
    /// (non-leader), and by the follower cache's freshness check. Default `Option.none()` (no leader
    /// manager wired) means "not leader" — test doubles fall back to the empty cache.
    private final AtomicReference<Option<LeaderManager>> leaderManager = new AtomicReference<>(Option.none());

    /// Readiness-broadcast (failover-readability) — the follower-side cache of the leader's
    /// broadcast readiness view. `Option.none()` until `setReadinessViewContext(...)` is wired;
    /// while absent the follower fallback yields the empty map (cold follower → 503 at the route).
    private final AtomicReference<Option<FollowerReadinessCache>> readinessCache = new AtomicReference<>(Option.none());

    /// Provisioning-stickiness fix — the term-fenced retained set of in-flight provisioning node ids
    /// the leader broadcasts on `ClusterSyncPing.dispatchedNodes`. SEPARATE from [readinessCache]:
    /// term-fenced (a higher-or-equal-term ping REPLACES, even with an empty set — empty-from-the-
    /// current-leader is the truth; a strictly-lower-term ping is rejected as a stale fence) but NOT
    /// TTL-gated, so it survives a leaderless re-election gap. `Option.none()` until the first
    /// accepted leader ping; read back via [retainedDispatchedNodes] by a new leader's seed path.
    private final AtomicReference<Option<RetainedDispatched>> retainedDispatched = new AtomicReference<>(Option.none());

    /// Term-tagged retained in-flight provisioning set. `term` is the broadcasting leader's
    /// `rabiaTerm`; `nodes` is the leader's in-flight provisioning id set at broadcast time.
    private record RetainedDispatched(PingFence fence, Set<NodeId> nodes) {}

    /// `(incarnation, term)` of an authority ping, ordered incarnation first (#1529). `incarnation` is the
    /// ping's epoch incarnation — the sender's committed `ClusterIncarnation` — and `term` its `rabiaTerm`.
    /// A leader that has not yet applied a newer incarnation is refused until it has, exactly as a lower
    /// term is.
    private record PingFence(long incarnation, long term) {
        static final PingFence ZERO = new PingFence(0L, 0L);

        static PingFence pingFence(ClusterSyncPing ping) {
            return new PingFence(ping.epochIncarnation(), ping.rabiaTerm());
        }

        boolean isStrictlyAfter(PingFence other) {
            return incarnation != other.incarnation
                   ? incarnation > other.incarnation
                   : term > other.term;
        }
    }

    ClusterSyncCollectorImpl(NodeId self, ClusterNetwork network, long slidingWindowMs) {
        this.self = self;
        this.network = network;
        this.slidingWindowMs = slidingWindowMs;
        this.historySamplePeriod = TimeSpan.timeSpan(Math.max(1000,
                                                              Math.ceilDiv(slidingWindowMs,
                                                                           MAX_HISTORY_POINTS_PER_PRODUCER))).millis();
        this.ringBufferCapacity = (int) Math.max(1,
                                                 Math.min(MAX_HISTORY_POINTS_PER_PRODUCER,
                                                          Math.ceilDiv(slidingWindowMs, historySamplePeriod.millis())));
        this.osMxBean = ManagementFactory.getOperatingSystemMXBean();
        this.memoryMxBean = ManagementFactory.getMemoryMXBean();
    }

    @Override
    public Map<String, Double> collectLocal() {
        var metrics = new HashMap<String, Double>();

        collectCpuMetrics(metrics);
        collectHeapMetrics(metrics);
        collectCallStatsMetrics(metrics);
        metrics.putAll(customMetrics);
        collectInvocationMetrics(metrics);

        return metrics;
    }

    @Override
    @Contract
    public void recordCall(MethodName method, long durationMs) {
        callStats.computeIfAbsent(method, _ -> CallStats.callStats()).record(durationMs);
    }

    @Override
    @Contract
    public void recordCustom(String name, double value) {
        customMetrics.put(name, value);
    }

    @Override
    @Contract
    public void setInvocationMetricsProvider(InvocationMetricsCollector provider) {
        this.invocationMetricsProvider = provider;
    }

    @Override
    public Map<NodeId, Map<String, Double>> allMetrics() {
        var local = localObservation().values();
        var result = new ConcurrentHashMap<>(remoteMetrics);

        observations.forEach((producer, observation) -> removeStaleView(result, producer, observation));
        result.put(self, local);

        return result;
    }

    @Override
    public Map<NodeId, MetricObservation> allObservations() {
        var result = new HashMap<NodeId, MetricObservation>();

        observations.forEach((producer, observation) -> addFreshObservation(result, producer, observation));
        result.put(self, localObservation());

        return Map.copyOf(result);
    }

    private void addFreshObservation(Map<NodeId, MetricObservation> target,
                                     NodeId producer,
                                     MetricObservation observation) {
        if (eligibleProducer.get().test(producer) && isFresh(observation)) {
            target.put(producer, observation);
        }
    }

    private void removeStaleView(Map<NodeId, Map<String, Double>> target,
                                 NodeId producer,
                                 MetricObservation observation) {
        if (!eligibleProducer.get().test(producer) || !isFresh(observation)) {
            target.remove(producer);
        }
    }

    private synchronized MetricObservation localObservation() {
        var incarnation = incarnationSupplier.get().getAsLong();
        var now = System.currentTimeMillis();

        return localSample.filter(sample -> sample.incarnation() == incarnation
                                            && now >= sample.observedAtMs()
                                            && now - sample.observedAtMs() < 1000)
                          .or(() -> captureObservation(incarnation, now));
    }

    private MetricObservation captureObservation(long incarnation, long now) {
        var sample = new MetricObservation(incarnation, observationSequence.incrementAndGet(), now, collectLocal());

        localSample = Option.some(sample);
        recordHistory(self, sample);

        return sample;
    }

    private void recordHistory(NodeId producer, MetricObservation observation) {
        var bucket = Math.floorDiv(observation.observedAtMs(), historySamplePeriod.millis());

        lastHistoryBucket.compute(producer,
                                  (_, previous) -> appendHistoryBucket(producer,
                                                                       observation,
                                                                       bucket,
                                                                       Option.option(previous)));
    }

    private long appendHistoryBucket(NodeId producer,
                                     MetricObservation observation,
                                     long bucket,
                                     Option<Long> previous) {
        return previous.filter(prior -> bucket <= prior)
                       .or(() -> appendHistory(producer, observation, bucket));
    }

    private long appendHistory(NodeId producer, MetricObservation observation, long bucket) {
        var history = historicalMetricsMap.computeIfAbsent(producer, _ -> RingBuffer.ringBuffer(ringBufferCapacity));

        history.add(new MetricsSnapshot(observation.observedAtMs(), observation.values()));

        return bucket;
    }

    @Override
    public TimeSpan historyResolution() {
        return historySamplePeriod;
    }

    private boolean isFresh(MetricObservation observation) {
        return MetricObservation.isTimestampFresh(observation.observedAtMs(), System.currentTimeMillis());
    }

    private void acceptObservation(NodeId producer, MetricObservation observation) {
        if (producer.equals(self) || !eligibleProducer.get().test(producer) || !isFresh(observation)) {
            return;
        }

        observations.compute(producer,
                             (_, previous) -> storeNewObservation(producer, observation, Option.option(previous)));
    }

    private MetricObservation storeNewObservation(NodeId producer,
                                                  MetricObservation incoming,
                                                  Option<MetricObservation> previous) {
        return previous.filter(prior -> !incoming.isAfter(prior))
                       .or(() -> recordNewObservation(producer, incoming));
    }

    private MetricObservation recordNewObservation(NodeId producer, MetricObservation incoming) {
        remoteMetrics.put(producer, incoming.values());
        recordHistory(producer, incoming);

        return incoming;
    }

    @Override
    public Map<String, Double> metricsFor(NodeId nodeId) {
        if (nodeId.equals(self)) {
            return collectLocal();
        }

        return Option.option(observations.get(nodeId))
                     .filter(_ -> eligibleProducer.get()
                                                  .test(nodeId))
                     .filter(this::isFresh)
                     .map(MetricObservation::values)
                     .or(Map.of());
    }

    @Override
    public Map<NodeId, List<MetricsSnapshot>> historicalMetrics() {
        var cutoff = System.currentTimeMillis() - slidingWindowMs;
        var result = new ConcurrentHashMap<NodeId, List<MetricsSnapshot>>();

        historicalMetricsMap.forEach((nodeId, ringBuffer) -> addFilteredHistory(result, nodeId, ringBuffer, cutoff));

        return result;
    }

    @Override
    @Contract
    public void removeNode(NodeId nodeId) {
        observations.remove(nodeId);
        remoteMetrics.remove(nodeId);
        historicalMetricsMap.remove(nodeId);
        lastHistoryBucket.remove(nodeId);
    }

    @Override
    @Contract
    public void injectHistoricalSnapshot(NodeId nodeId, MetricsSnapshot snapshot) {
        var ringBuffer = historicalMetricsMap.computeIfAbsent(nodeId, _ -> RingBuffer.ringBuffer(ringBufferCapacity));

        ringBuffer.add(snapshot);
    }

    @Override
    @Contract
    public void onMembershipDecision(MembershipDecision decision) {
        switch (decision) {
            case MembershipDecision.NodeRemoved(var removedNode, _, _, _) -> removeNode(removedNode);
            case MembershipDecision.NodeDecommissioned(var decommissioned, _, _, _) -> removeNode(decommissioned);
            default -> {}
        }
    }

    @Override
    @Contract
    public void onClusterSyncPing(ClusterSyncPing ping) {
        log.debug("ClusterSync: received PING from {} (rabiaTerm={}, epoch={}:{}:{})",
                  ping.sender(),
                  ping.rabiaTerm(),
                  ping.epochIncarnation(),
                  ping.epochTerm(),
                  ping.epochCounter());
        recordCoreReachability(ping);
        // Direct observations and responses never depend on leadership or authority terms.
        ping.observations().forEach(this::acceptObservation);
        var authorized = ping.carriesAuthority() && authoritySender.get().test(ping.sender()) && acceptPingFencing(ping);

        if (authorized) {
            acceptAuthoritativeView(ping);
        }

        answerUnlessDeparted(ping, authorized);
        if (authorized) {
            handleDrainCommand(ping);
        }
    }

    /// #4678: a departed worker gets no pong. Its fence counts a core's pong as contact, so an answer would keep its instances running beside
    /// their replacements.
    @Contract
    private void answerUnlessDeparted(ClusterSyncPing ping, boolean fromLeader) {
        if (!isDepartedWorker(ping.sender())) {
            answerPing(ping, fromLeader);
        }
    }

    @Contract
    private void answerPing(ClusterSyncPing ping, boolean fromLeader) {
        var pong = buildPong(ping.observedDirectoryGeneration());
        var sent = network.send(ping.sender(), pong);
        // #4715: only the leader decides about this machine; a report another node took releases nothing.
        if (fromLeader && NodeReportedState.SETTLED.name().equals(pong.lifecycleState())) {
            sent.onSuccess(this::settledAnswered);
        }
    }

    private void settledAnswered(WriteOutcome outcome) {
        if (outcome.isSent()) {
            settledAnsweredListener.get().run();
        }
    }

    private void recordDrainReport(ClusterSyncPong pong) {
        recordReport(settledSenders, NodeReportedState.SETTLED, pong);
        recordReport(drainingSenders, NodeReportedState.DRAINING, pong);
    }

    private static void recordReport(Set<NodeId> senders, NodeReportedState state, ClusterSyncPong pong) {
        if (state.name().equals(pong.lifecycleState())) {
            senders.add(pong.sender());
        } else {
            senders.remove(pong.sender());
        }
    }

    /// An admission probe is no core contact (#4678): a core sends it to a worker it has recorded as departed, so counting it would renew that
    /// worker's fence for as long as the probes last.
    private void recordCoreReachability(ClusterSyncPing ping) {
        if (!ping.isObservationProbe() && coreSender.get().test(ping.sender())) {
            corePingObserver.get().run();
        }
    }

    private void acceptAuthoritativeView(ClusterSyncPing ping) {
        if (ping.completeMetricsRoster()) {
            retainPingRoster(ping.allMetrics().keySet());
        }

        advanceObservedEpoch(Epoch.epoch(ping.epochIncarnation(), ping.epochTerm(), ping.epochCounter()));
        processEvictionHints(ping);
        cacheReadinessView(ping);
        retainDispatchedNodes(ping);
        cacheDirectory(ping);
    }

    /// The leader-ping path: reached only past the authority and term fence, so any directory it carries is the leader's.
    private void cacheDirectory(ClusterSyncPing ping) {
        ping.directory().onPresent(this::acceptDirectory);
    }

    /// I-W14, the single acceptance rule for both paths: a directory is installed iff its `(epoch triple, generation)` is strictly after the
    /// version of the directory this node holds now (not after the observed epoch, which is zero on a member). The leader-ping path adds the
    /// authority and term fence before it gets here; the pong path adds the sender gate.
    private boolean acceptDirectory(ClusterDirectory incoming) {
        var installed = heldDirectory.updateAndGet(held -> isNewerThan(incoming, held)
                                                           ? Option.some(incoming)
                                                           : held);

        return installed.map(held -> held == incoming)
                        .or(false);
    }

    private static boolean isNewerThan(ClusterDirectory incoming, Option<ClusterDirectory> held) {
        return held.map(ClusterDirectory::version)
                   .map(version -> incoming.version()
                                           .isStrictlyAfter(version))
                   .or(true);
    }

    private boolean isDirectorySender(NodeId sender) {
        return coreSender.get()
                         .test(sender) || authoritySender.get()
                                                         .test(sender) || ownGovernor.get()
                                                                                     .test(sender);
    }

    @Override
    @Contract
    public void setDirectoryGovernor(Predicate<NodeId> isOwnGovernor) {
        ownGovernor.set(isOwnGovernor);
    }

    @Override
    public DirectoryVersion heldDirectoryVersion() {
        return heldDirectory.get()
                            .map(ClusterDirectory::version)
                            .or(DirectoryVersion.NONE);
    }

    @Override
    public Option<ClusterDirectory> heldDirectory() {
        return heldDirectory.get();
    }

    @Override
    @Contract
    public boolean installProducedDirectory(ClusterDirectory directory) {
        return acceptDirectory(directory);
    }

    @Override
    @Contract
    public void setPingAuthority(Predicate<NodeId> isCore, Predicate<NodeId> isCurrentLeader) {
        coreSender.set(isCore);
        authoritySender.set(isCurrentLeader);
    }

    @Override
    public Unit setMetricsProducerEligibility(Predicate<NodeId> isEligible) {
        eligibleProducer.set(isEligible);

        return Unit.unit();
    }

    /// Membership v2 (B5a) — invoke the wired drain handler when the inbound ping's GLOBAL
    /// `drainNodes` map names THIS node. The leader broadcasts one uniform ping carrying the
    /// global drain map (node -> boot token of the process the command is bound to); each receiver self-checks `drainNodes.containsKey(self)`.
    ///
    /// #3980 D1 (INV-L1, INV-P', round 3 I1): every drain command names (node, processToken) and this receiver acts only on an entry that names ITSELF with a
    /// processToken that is not known to differ from its own boot token. One decision, [#commandsSelf], serves both paths, so a path cannot skip the
    /// compare. A ping WITH a view commands this node only when it is the head of that view (read, never recomputed; the view is the SECOND reader, against a
    /// deposed leader's stale ping) and the head's `processToken` is this process's. A ping WITHOUT a view (a leader whose store is not exact stamps none,
    /// INV-L4) is commanded by the pin: the entry of `drainNodes` naming self and the token it carries. The viewless drain STAYS: it is the INV-L4
    /// data-loss backstop, because withholding it would let the manager's grace-terminate backstop reap the node with no drain push, a worse harm than the
    /// one the compare guards. What it lost is the token-free self check: a new boot (a token that differs from the pin's) is not drained by a command
    /// naming its old life. The viewless WARN is logged once per sender per viewless streak (the run of such commands; a ping with a view, or one that does
    /// not name self, ends it). Only a KNOWN_DIFFERENT token refuses: an unknown token (`0` on either side) is not evidence of another process.
    private void handleDrainCommand(ClusterSyncPing ping) {
        ping.drainView().onPresent(view -> drainViewHolder.get()
                                                          .offer(view));
        commandedDrainNodes.set(ping.drainNodes().keySet());
        drainSetObserver.get().accept(ping.drainNodes().keySet());
        if (!ping.drainNodes().containsKey(self)) {
            viewlessWarned.clear();
            unboundWarned.clear();

            return;
        }

        if (!commandsSelf(ping)) {
            return;
        }

        log.info("ClusterSync: drainNodes from {} includes self — invoking local drain handler", ping.sender());
        drainCommandHandler.get().run();
    }

    /// The ONE decision whether an authoritative ping that names self commands this process to drain (round 3, I1): the entry of the path the ping
    /// carries (the view's head, or the viewless pin), through the same [#boundToThisProcess] compare.
    private boolean commandsSelf(ClusterSyncPing ping) {
        return ping.drainView()
                   .fold(() -> viewlessEntry(ping),
                         this::viewedEntry);
    }

    private boolean viewedEntry(DrainView view) {
        viewlessWarned.clear();

        return Option.from(view.queue().stream().findFirst())
                     .filter(head -> head.target()
                                         .equals(self))
                     .filter(head -> boundToThisProcess(head.processToken(),
                                                        "entry " + head.acceptId()))
                     .isPresent();
    }

    private boolean viewlessEntry(ClusterSyncPing ping) {
        var token = ping.drainNodes().get(self);

        if (viewlessWarned.add(ping.sender())) {
            log.warn("ClusterSync: drain view absent, receiver head check skipped (the command from {} names self, process {})",
                     ping.sender(),
                     token);
        }

        return boundToThisProcess(token, "viewless command for process " + token);
    }

    /// The entry names a process (its `processToken`: the target's boot token when the drain was accepted or pinned): this node drains only if that process is it.
    /// Only a KNOWN_DIFFERENT token refuses (a different boot of the same id: the entry names a process that is gone, and this one never was
    /// asked). An unknown token on either side (0, never a nonzero ACCEPT token and never this process's once injected) is not evidence of another
    /// process, so it drains: refusing on unknown would stall a drain the operator commanded, the same stance as `DrainView#plannedGone`.
    private boolean boundToThisProcess(long entryToken, String entry) {
        return TokenCompare.compare(entryToken,
                                    selfBootToken.get().getAsLong()) != TokenCompare.KNOWN_DIFFERENT || unboundRefused(entry);
    }

    private boolean unboundRefused(String entry) {
        if (unboundWarned.add(entry)) {
            log.warn("ClusterSync: drain command names self but is bound to another process ({}), no drain", entry);
        }

        return false;
    }

    /// RC1 (S01 fix) — when SWIM says the suggested-evicted peer is observed locally as
    /// ALIVE, the follower REFUSES the owner's eviction hint (preserves independent-
    /// observers property). When SWIM has no direct evidence (SUSPECT/FAULTY/UNKNOWN/
    /// never-seen), the follower agrees with owner and disconnects locally. SWIM's
    /// ALIVE state requires actual probe-ack within the last `suspectTimeout` window
    /// — strong enough evidence that the peer is genuinely reachable.
    private void processEvictionHints(ClusterSyncPing ping) {
        var hints = ping.evictionHints();

        if (hints.isEmpty()) {
            return;
        }

        var aliveCheck = peerLocallyAlive.get();

        for (var peer : hints) {
            if (peer.equals(self)) {
                continue;
            }

            if (aliveCheck.test(peer)) {
                log.debug("ClusterSync: ignored eviction hint for {} from {} — SWIM says ALIVE", peer, ping.sender());
                continue;
            }

            log.info("ClusterSync: acting on eviction hint for {} from {} (SWIM not ALIVE)", peer, ping.sender());
            network.disconnect(new NetworkServiceMessage.DisconnectNode(peer));
        }
    }

    @Override
    @Contract
    public void onClusterSyncPong(ClusterSyncPong pong) {
        log.debug("ClusterSync: received PONG from {} (epoch={}:{}:{})",
                  pong.sender(),
                  pong.observedEpochIncarnation(),
                  pong.observedEpochTerm(),
                  pong.observedEpochCounter());
        acceptObservation(pong.sender(), pong.observation());
        recordDrainReport(pong);
        if (coreSender.get().test(pong.sender())) {
            corePingObserver.get().run();
        }

        pong.directory().filter(_ -> isDirectorySender(pong.sender())).onPresent(this::acceptDirectory);
        // #590: a pong is the leader's direct evidence that this peer answered. Recorded for EVERY
        // sender including self (a self-pong is trivially fresh) so the community-liveness read never
        // has to special-case the leader's own membership of a community.
        lastPongNanos.put(pong.sender(), System.nanoTime());
        pongSignalFan.get().fan(pong);
        pongListeners.forEach(listener -> listener.accept(pong));
    }

    @Override
    @Contract
    public void setPongSignalFan(ClusterSyncPongSignalFan fan) {
        pongSignalFan.set(fan);
    }

    @Override
    public org.pragmatica.lang.Unit setCommunityReadinessSupplier(Supplier<Map<NodeId, NodeReportedState>> supplier) {
        communityReadiness.set(supplier);

        return org.pragmatica.lang.Unit.unit();
    }

    @Override
    @Contract
    public void setSettledAnsweredListener(Runnable listener) {
        settledAnsweredListener.set(listener);
    }

    @Override
    public boolean reportedSettled(NodeId nodeId) {
        return settledSenders.contains(nodeId) || reportedStates().get(nodeId) == NodeReportedState.SETTLED;
    }

    @Override
    public Map<NodeId, NodeReportedState> reportedStates() {
        var direct = isLeader()
                     ? pongSignalFan.get().readinessSnapshot()
                     : readinessCache.get().map(FollowerReadinessCache::freshView).or(Map.of());

        return ReadinessProjection.merge(communityReadiness.get().get(),
                                         direct);
    }

    @Override
    public Map<NodeId, String> authoritativeReadinessView() {
        return stringifyView(pongSignalFan.get().readinessSnapshot());
    }

    @Override
    public boolean hasAuthoritativeReadiness() {
        return isLeader() || readinessCache.get()
                                           .map(FollowerReadinessCache::isFresh)
                                           .or(false);
    }

    @Override
    @Contract
    public void setReadinessViewContext(LeaderManager leaderManager, LongSupplier nowNanos, TimeSpan pingInterval) {
        this.leaderManager.set(Option.option(leaderManager));
        this.readinessCache.set(buildReadinessCache(leaderManager, nowNanos, pingInterval));
    }

    private static Option<FollowerReadinessCache> buildReadinessCache(LeaderManager leaderManager,
                                                                      LongSupplier nowNanos,
                                                                      TimeSpan pingInterval) {
        return Option.all(Option.option(leaderManager),
                          Option.option(nowNanos),
                          Option.option(pingInterval))
                     .map(ClusterSyncCollectorImpl::newReadinessCache);
    }

    private static FollowerReadinessCache newReadinessCache(LeaderManager leaderManager,
                                                            LongSupplier nowNanos,
                                                            TimeSpan pingInterval) {
        return new FollowerReadinessCache(leaderManager,
                                          nowNanos,
                                          pingInterval.nanos() * FollowerReadinessCache.TTL_PING_INTERVALS);
    }

    private boolean isLeader() {
        return leaderManager.get()
                            .map(LeaderManager::isLeader)
                            .or(false);
    }

    private void cacheReadinessView(ClusterSyncPing ping) {
        readinessCache.get().onPresent(cache -> cache.maybeStore(ping.sender(), ping.rabiaTerm(), ping.readinessView()));
    }

    /// Provisioning-stickiness fix — term-fenced sticky store of the leader's broadcast in-flight
    /// provisioning set. A ping at a fence (incarnation, term) >= the retained one REPLACES the retained set
    /// UNCONDITIONALLY (including with an empty set — empty-from-the-current-leader means the leader
    /// has nothing in flight, which is the truth). A strictly-lower-fence ping is rejected (stale
    /// fence). No TTL: the retained set survives a leaderless gap so a freshly-elected leader can seed
    /// from it. Lock-free CAS so concurrent ping handling never clobbers a higher-term retention.
    private void retainDispatchedNodes(ClusterSyncPing ping) {
        var incoming = PingFence.pingFence(ping);

        retainedDispatched.updateAndGet(current -> current.filter(retained -> retained.fence()
                                                                                      .isStrictlyAfter(incoming))
                                                          .orElse(Option.some(new RetainedDispatched(incoming,
                                                                                                     Set.copyOf(ping.dispatchedNodes())))));
    }

    @Override
    public Set<NodeId> retainedDispatchedNodes() {
        return retainedDispatched.get()
                                 .map(RetainedDispatched::nodes)
                                 .or(Set.of());
    }

    private static Map<NodeId, String> stringifyView(Map<NodeId, NodeReportedState> view) {
        return view.entrySet()
                   .stream()
                   .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,
                                                         e -> e.getValue()
                                                               .name()));
    }

    @Override
    @Contract
    public void setPeerObservationBuffer(PeerObservationBuffer buffer) {
        peerObservationBuffer.set(buffer == null
                                  ? PeerObservationBuffer.NOOP
                                  : buffer);
    }

    @Override
    @Contract
    public void setPeerLocallyAlive(java.util.function.Predicate<NodeId> predicate) {
        peerLocallyAlive.set(predicate == null
                             ? _ -> true
                             : predicate);
    }

    @Override
    public boolean peerLocallyAlive(NodeId peer) {
        return peerLocallyAlive.get()
                               .test(peer);
    }

    @Override
    @Contract
    public void setUnreachableReporter(Consumer<NodeId> reporter) {
        unreachableReporter.set(reporter == null
                                ? _ -> {}
                                : reporter);
    }

    @Override
    @Contract
    public void reportUnreachable(NodeId peer) {
        unreachableReporter.get().accept(peer);
    }

    @Override
    @Contract
    public void setNodeReportedStateSupplier(Supplier<NodeReportedState> supplier) {
        nodeReportedStateSupplier.set(Option.option(supplier));
    }

    @Override
    @Contract
    public void setReportedInstanceSupplier(Supplier<Option<ReportedInstance>> supplier) {
        // The invariant "the supplier is never null" is enforced HERE: the parameter type cannot exclude null and `buildPong` dereferences it
        // on the ping path. A null means "unwired" (as setNodeReportedStateSupplier does); pinned by ClusterSyncReportedInstanceTest.
        reportedInstanceSupplier.set(supplier == null
                                     ? Option::none
                                     : supplier);
    }

    @Override
    public org.pragmatica.lang.Unit setMembershipIncarnationSupplier(LongSupplier supplier) {
        membershipIncarnationSupplier.set(supplier);

        return org.pragmatica.lang.Unit.unit();
    }

    @Override
    @Contract
    public void setIncarnationSupplier(java.util.function.LongSupplier supplier) {
        incarnationSupplier.set(supplier == null
                                ? () -> 0L
                                : supplier);
    }

    @Override
    @Contract
    public void setDrainSetObserver(java.util.function.Consumer<Set<NodeId>> observer) {
        drainSetObserver.set(observer == null
                             ? _ -> {}
                             : observer);
    }

    @Override
    @Contract
    public void offerOwnDrainSet(Set<NodeId> targets) {
        drainSetObserver.get().accept(targets);
    }

    @Override
    @Contract
    public void setSelfBootToken(LongSupplier token) {
        selfBootToken.set(token);
    }

    @Override
    @Contract
    public void setDrainViewHolder(DrainViewHolder holder) {
        drainViewHolder.set(holder == null
                            ? DrainViewHolder.drainViewHolder()
                            : holder);
    }

    @Override
    @Contract
    public void setDrainCommandHandler(Runnable handler) {
        drainCommandHandler.set(handler == null
                                ? () -> {}
                                : handler);
    }

    @Override
    public Set<NodeId> commandedDrainNodes() {
        return commandedDrainNodes.get();
    }

    @Override
    @Contract
    public void setCorePingObserver(Runnable observer) {
        corePingObserver.set(observer);
    }

    @Override
    @Contract
    public void setDepartedWorkers(Predicate<NodeId> isDepartedWorker) {
        departedWorkers.set(isDepartedWorker);
    }

    @Override
    public boolean isDepartedWorker(NodeId peer) {
        return ! drainingSenders.contains(peer) && departedWorkers.get()
                                                                  .test(peer);
    }

    @Override
    public Option<TimeSpan> sinceLastPong(NodeId peer) {
        return Option.option(lastPongNanos.get(peer)).map(last -> TimeSpan.timeSpan(System.nanoTime() - last).nanos());
    }

    @Override
    @Contract
    public void emitPeriodicConnectivity(Set<NodeId> topology, Set<NodeId> connected, NodeId self, long nowMs) {
        var buffer = peerObservationBuffer.get();
        var epoch = observedEpoch.get();
        var epochIncarnation = epoch.incarnation();
        var epochTerm = epoch.rabiaTerm();
        var epochCounter = epoch.localCounter();

        topology.stream()
                .filter(peer -> !peer.equals(self))
                .map(peer -> new PeerConnectivityObservation(peer,
                                                             connected.contains(peer)
                                                             ? ConnectivityState.CONNECTED
                                                             : ConnectivityState.DISCONNECTED,
                                                             epochIncarnation,
                                                             epochTerm,
                                                             epochCounter,
                                                             nowMs))
                .forEach(buffer::pushConnectivity);
    }

    @Override
    public long observedRabiaTerm() {
        return pingFence.get()
                        .term();
    }

    @Override
    public Epoch observedEpoch() {
        return observedEpoch.get();
    }

    @Override
    public List<CommunityReport> collectCommunityReports() {
        return communityReportSupplier.get()
                                      .get();
    }

    @Override
    @Contract
    public void setCommunityReportSupplier(Supplier<List<CommunityReport>> supplier) {
        communityReportSupplier.set(supplier);
    }

    @Override
    @Contract
    public void addPongListener(Consumer<ClusterSyncPong> listener) {
        pongListeners.add(listener);
    }

    private boolean acceptPingFencing(ClusterSyncPing ping) {
        var incoming = PingFence.pingFence(ping);

        return pingFence.updateAndGet(current -> current.isStrictlyAfter(incoming)
                                                 ? current
                                                 : incoming)
                        .equals(incoming);
    }

    private void advanceObservedEpoch(Epoch incomingEpoch) {
        observedEpoch.updateAndGet(prev -> incomingEpoch.isStrictlyAfter(prev)
                                           ? incomingEpoch
                                           : prev);
    }

    /// Reports the pair this node holds and attaches the directory iff it is strictly newer than the asker's, so a lagging responder never
    /// attaches an older one and an asker that holds the current pair is never sent it again.
    private ClusterSyncPong buildPong(DirectoryVersion askerHolds) {
        var epoch = observedEpoch.get();
        var buffer = peerObservationBuffer.get();
        var observation = localObservation();
        var held = heldDirectory.get();

        return new ClusterSyncPong(self,
                                   observation,
                                   membershipIncarnationSupplier.get().getAsLong(),
                                   observedRabiaTerm(),
                                   epoch.incarnation(),
                                   epoch.rabiaTerm(),
                                   epoch.localCounter(),
                                   reportedLifecycleState(),
                                   collectCommunityReports(),
                                   buffer.drainHealth(),
                                   buffer.drainConnectivity(),
                                   Option.none(),
                                   held.map(ClusterDirectory::version).or(DirectoryVersion.NONE),
                                   held.filter(directory -> directory.version()
                                                                     .isStrictlyAfter(askerHolds)),
                                   reportedInstanceSupplier.get().get());
    }

    /// Membership v2 (§7.5.3) — the string stamped onto the pong's `lifecycleState`
    /// field. When a node-reported-state supplier is wired, the field carries the
    /// `NodeReportedState` name (SYNCING|READY|DRAINING|SETTLED); otherwise it defaults to
    /// `NodeReportedState.SYNCING` (a freshly-booted node not yet wired is still syncing).
    private String reportedLifecycleState() {
        return nodeReportedStateSupplier.get()
                                        .map(Supplier::get)
                                        .or(NodeReportedState.SYNCING)
                                        .name();
    }

    private void collectCpuMetrics(Map<String, Double> metrics) {
        double systemLoad = osMxBean.getSystemLoadAverage();

        if (systemLoad >= 0) {
            int processors = osMxBean.getAvailableProcessors();

            metrics.put(CPU_USAGE, Math.min(1.0, systemLoad / processors));
        }
    }

    private void collectHeapMetrics(Map<String, Double> metrics) {
        var heapUsage = memoryMxBean.getHeapMemoryUsage();

        metrics.put(HEAP_USED, (double) heapUsage.getUsed());
        metrics.put(HEAP_MAX, (double) heapUsage.getMax());
        if (heapUsage.getMax() > 0) {
            metrics.put(HEAP_USAGE,
                        (double) heapUsage.getUsed() / heapUsage.getMax());
        }
    }

    private void collectCallStatsMetrics(Map<String, Double> metrics) {
        callStats.forEach((method, stats) -> addMethodStats(metrics, method, stats));
    }

    private void addMethodStats(Map<String, Double> metrics, MethodName method, CallStats stats) {
        var prefix = "method." + method.name() + ".";

        metrics.put(prefix + "calls", (double) stats.count.sum());
        metrics.put(prefix + "duration.total", stats.totalDuration.sum());
        if (stats.count.sum() > 0) {
            metrics.put(prefix + "duration.avg",
                        stats.totalDuration.sum() / stats.count.sum());
        }
    }

    private void collectInvocationMetrics(Map<String, Double> metrics) {
        var invMetrics = invocationMetricsProvider;

        if (invMetrics == null) {
            return;
        }

        invMetrics.snapshot().forEach(snapshot -> addInvocationSnapshot(metrics, snapshot));
        invMetrics.executionCounts().forEach(counts -> addExecutionCounts(metrics, counts));
    }

    /// #1573: cumulative execution outcomes under [ExecutionOutcomeKeys]; the leader's all-instances-failed
    /// detector takes per-window deltas of them per producer.
    private static void addExecutionCounts(Map<String, Double> metrics,
                                           InvocationMetricsCollector.ExecutionCounts counts) {
        metrics.put(ExecutionOutcomeKeys.successKey(counts.artifact(), counts.method()),
                    (double) counts.successes());
        metrics.put(ExecutionOutcomeKeys.defectKey(counts.artifact(), counts.method()),
                    (double) counts.defects());
    }

    private void addInvocationSnapshot(Map<String, Double> metrics,
                                       InvocationMetricsCollector.MethodSnapshot snapshot) {
        var prefix = "inv|" + snapshot.artifact().asString() + "|" + snapshot.methodName().name() + "|";
        var m = snapshot.metrics();

        metrics.put(prefix + "count", (double) m.count());
        metrics.put(prefix + "success", (double) m.successCount());
        metrics.put(prefix + "failure", (double) m.failureCount());
        metrics.put(prefix + "totalNs", (double) m.totalDurationNs());
        metrics.put(prefix + "p50ns", (double) m.estimatePercentileNs(50));
        metrics.put(prefix + "p95ns", (double) m.estimatePercentileNs(95));
    }

    /// Legacy complete-roster compatibility only: production sends bounded partial batches and
    /// never enables this flag. Freshness and committed producer eligibility govern normal pruning.
    /// Drop every node the accepted ping no longer carries, through the same [`#removeNode`] the
    /// leader itself ran for it (#588) — the follower forgets exactly what the leader forgot, and
    /// converges on the first ping after the leader's own prune whatever order the two verdicts
    /// landed in. `self` is never a key here (both writers skip it), so the follower's own row —
    /// which [`#allMetrics`] adds separately — is untouched whether or not the leader lists it.
    private void retainPingRoster(Set<NodeId> pingRoster) {
        remoteMetrics.keySet()
                     .stream()
                     .filter(nodeId -> !pingRoster.contains(nodeId))
                     .toList()
                     .forEach(this::removeNode);
    }

    private void addFilteredHistory(Map<NodeId, List<MetricsSnapshot>> result,
                                    NodeId nodeId,
                                    RingBuffer<MetricsSnapshot> ringBuffer,
                                    long cutoff) {
        var filtered = ringBuffer.filter(s -> s.timestamp() >= cutoff);

        if (!filtered.isEmpty()) {
            result.put(nodeId, filtered);
        }
    }

    private record CallStats(LongAdder count, DoubleAdder totalDuration) {
        static CallStats callStats() {
            return new CallStats(new LongAdder(), new DoubleAdder());
        }

        @Contract
        void record(long durationMs) {
            count.increment();
            totalDuration.add(durationMs);
        }
    }
}
