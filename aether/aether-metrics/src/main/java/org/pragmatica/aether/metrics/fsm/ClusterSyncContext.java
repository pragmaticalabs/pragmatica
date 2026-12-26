// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics.fsm;

import java.util.HashSet;
import java.util.HashMap;
import java.util.Comparator;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.function.Predicate;

import org.pragmatica.lang.Unit;
import org.pragmatica.aether.metrics.ClusterSyncCollector;
import org.pragmatica.aether.metrics.DrainPins;
import org.pragmatica.aether.metrics.DrainViewStamp;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.cluster.state.kvstore.KVStore.RevisionedSnapshot;
import org.pragmatica.consensus.drain.DrainView;
import org.pragmatica.consensus.drain.DrainViewHolder;
import org.pragmatica.aether.worker.metrics.CommunityMetricsSnapshot;
import org.pragmatica.aether.worker.metrics.SourceMetricsBatch;
import org.pragmatica.aether.metrics.PeriodicObservationConfig;
import org.pragmatica.aether.metrics.observation.PeerObservationStore;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.cluster.metrics.ClusterDirectory;
import org.pragmatica.cluster.metrics.ClusterDirectory.DhtReplication;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPing;
import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPong;
import org.pragmatica.cluster.metrics.DirectoryVersion;
import org.pragmatica.cluster.metrics.MetricObservation;
import org.pragmatica.cluster.metrics.PeerConnectivityObservation;
import org.pragmatica.cluster.metrics.PeerHealthObservation;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.statemachine.Fsm;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


public final class ClusterSyncContext {
    private static final Logger log = LoggerFactory.getLogger(ClusterSyncContext.class);
    private static final int PER_PEER_BURST = 4;
    public static final int MAX_METRIC_PRODUCERS_PER_PING = 128;
    private static final int MIN_BUFFER_CAP = 8;

    private final Fsm<ClusterSyncState, ClusterFsmEvent> fsm;
    private final NodeId self;
    private final ClusterNetwork network;
    private final ClusterSyncCollector collector;
    private final TimeSpan interval;
    private final Supplier<Long> rabiaTermSupplier;
    private final int pingTimeoutThreshold;
    private final Supplier<Epoch> epochSupplier;
    /// #231 regression fix — ping DISPATCH is leader-only. Sourced from the SAME leader signal as
    /// the other leader-gated AetherNode wiring (`clusterNode.leaderManager()::isLeader`). When this
    /// returns false the Pinging tick is a no-op (no dispatch, no missedPings, no eviction emission);
    /// the node still RESPONDS to inbound pings. Defaults to always-leader for callers that don't
    /// supply it (single-pinger tests / standalone use), preserving prior behavior.
    private final BooleanSupplier isLeader;
    /// Membership v2 (B5a/B5b) — leader-local supplier of the drain pins: the nodes to command DRAIN, each with the boot token of the process the
    /// pin is bound to, and the leadership term they were projected in (#3980 D1 round 3, I2/I3). `broadcastPing` takes the value ONCE
    /// ([#shippedPins]) and stamps its map into the single uniform `ClusterSyncPing.drainNodes` BROADCAST to every QUIC-connected peer; each
    /// receiver acts only on an entry naming itself with its own boot token. Sourced from `DrainCommandRegistry::pins` in production.
    /// Defaults to no pins (no drain ever) so existing construction / tests keep working with no behavior change. Mutable holder so `AetherNode`
    /// can inject the real supplier AFTER scheduler construction (`ClusterSyncScheduler.setDrainPins`) once the `DrainCommandRegistry` exists,
    /// without a constructor-signature change to the wiring path.
    private final AtomicReference<Supplier<DrainPins>> drainPins = new AtomicReference<>(DrainPins::none);

    /// This node's CURRENT leadership term (the drain ledger writer's tenure; `DrainPins.NO_TERM` when it holds none). The pins are shipped only
    /// while the value's own term is this one (I3): a leader change leaves the previous pins unshipped until the activation projects again.
    private final AtomicReference<LongSupplier> leadershipTerm = new AtomicReference<>(() -> DrainPins.NO_TERM);

    /// #3413 P10b — the leader's view of the drain ledger on the wire, beside `drainNodes` until P10c deletes it.
    /// `ledgerSnapshot` reads the node's store (the drain ledger key and the labelled revision) and `drainViewHolder` is the node's one
    /// holder, shared with the collector. `broadcastPing` stamps ONE view per broadcast, only on the leader and only from an
    /// exact snapshot (INV-L4, [DrainViewStamp]), offers it to the leader's own holder (the leader never receives its own ping)
    /// and carries it on every authority ping. Defaults: a snapshot that is never exact, so no view is stamped until the assembly wires one.
    private final AtomicReference<Supplier<RevisionedSnapshot<AetherKey, AetherValue>>> ledgerSnapshot = new AtomicReference<>(ClusterSyncContext::neverExact);

    private final AtomicReference<DrainViewHolder> drainViewHolder = new AtomicReference<>(DrainViewHolder.drainViewHolder());

    /// Provisioning-stickiness fix — leader-local supplier of the GLOBAL set of node ids the leader
    /// currently tracks as IN-FLIGHT provisioning (dispatched-but-not-yet-joined replacements).
    /// `broadcastPing` snapshots it via `dispatchedNodesSupplier.get().get()` and stamps the set into
    /// the single uniform `ClusterSyncPing.dispatchedNodes` BROADCAST to every QUIC-connected peer.
    /// Followers retain it stickily (term-fenced) so a NEW leader seeds its in-flight set from the
    /// retained set instead of starting empty (preventing re-dispatch / over-provisioning). Sourced
    /// from `LeaderReconciler::inFlightProvisioningKeys` in production. Defaults to `() -> Set.of()`
    /// (no in-flight ever) so existing construction / tests keep working with no behavior change.
    /// Mutable holder so `AetherNode` can inject the real supplier AFTER scheduler construction
    /// (`ClusterSyncScheduler.setDispatchedNodesSupplier`) once the `LeaderReconciler` exists.
    private final AtomicReference<Supplier<Set<NodeId>>> dispatchedNodesSupplier = new AtomicReference<>(Set::of);

    private final AtomicReference<Supplier<List<CommunityMetricsSnapshot>>> sourceMetrics = new AtomicReference<>(List::of);

    private final AtomicReference<Predicate<NodeId>> metricsRecipient = new AtomicReference<>(_ -> false);
    private final AtomicReference<List<NodeId>> topology = new AtomicReference<>(List.of());
    private final AtomicLong quorumSequence = new AtomicLong();
    private final Map<NodeId, Epoch> observedEpoch = new ConcurrentHashMap<>();
    private final PeerObservationStore observationStore;
    /// RC1 (S01 fix) — peers this node has locally evicted via ping-timeout, with the
    /// nanos timestamp at which the eviction was recorded. Snapshotted into each outbound
    /// `ClusterSyncPing.evictionHints` as a suggestion to followers. Entries older than
    /// `EVICTION_HINT_TTL` are pruned on read. ConcurrentHashMap so the periodic
    /// ping tick (read) and `emitPingTimeoutIfExceeded` (write) don't race.
    private final Map<NodeId, Long> evictionHints = new ConcurrentHashMap<>();

    private static final TimeSpan EVICTION_HINT_TTL = TimeSpan.timeSpan(15).seconds();

    /// #1061 R-a — per-peer missed-pong epoch, advanced when the transport link to the peer is
    /// (re)established and when a pong from it arrives ([#startMissedPongEpoch]). The ping tick
    /// counts misses only within the current epoch (`Pinging.missesInEpoch`). A plain concurrent
    /// write rather than an FSM event, because an FSM transition that loses its CAS to a
    /// concurrent tick is dropped (`transitionToOrDrop`), and a dropped reset would re-admit the
    /// stale count behind a PING_TIMEOUT hint. Values are drawn from `missedPongEpochSequence`,
    /// one process-wide counter, so an epoch is never reused for any peer: `forgetPeer` can drop
    /// the entry, and a peer that re-joins gets a value no earlier count was recorded against.
    private final Map<NodeId, Long> missedPongEpochs = new ConcurrentHashMap<>();
    private final AtomicLong missedPongEpochSequence = new AtomicLong();

    /// The leader's directory producer; absent until [#setDirectorySources] wires it, so a leader without one attaches nothing.
    private final AtomicReference<Option<DirectoryProducer>> directoryProducer = new AtomicReference<>(Option.none());

    /// The directory pair each peer last reported in a pong (C-5): the leader attaches its directory to a peer's authority ping until that peer
    /// reports the current pair. Updated from the collector's pong listener.
    private final Map<NodeId, DirectoryVersion> acknowledgedDirectory = new ConcurrentHashMap<>();
    private final PeriodicObservationConfig periodicConfig;
    private final ClusterSyncState dormant;
    private final ClusterSyncState stopped;

    public ClusterSyncContext(Fsm<ClusterSyncState, ClusterFsmEvent> fsm,
                              NodeId self,
                              ClusterNetwork network,
                              ClusterSyncCollector collector,
                              TimeSpan interval,
                              Supplier<Long> rabiaTermSupplier,
                              int pingTimeoutThreshold,
                              Supplier<Epoch> epochSupplier,
                              PeerObservationStore observationStore) {
        this(fsm,
             self,
             network,
             collector,
             interval,
             rabiaTermSupplier,
             pingTimeoutThreshold,
             epochSupplier,
             observationStore,
             PeriodicObservationConfig.defaultConfig(),
             () -> true);
    }

    public ClusterSyncContext(Fsm<ClusterSyncState, ClusterFsmEvent> fsm,
                              NodeId self,
                              ClusterNetwork network,
                              ClusterSyncCollector collector,
                              TimeSpan interval,
                              Supplier<Long> rabiaTermSupplier,
                              int pingTimeoutThreshold,
                              Supplier<Epoch> epochSupplier,
                              PeerObservationStore observationStore,
                              PeriodicObservationConfig periodicConfig) {
        this(fsm,
             self,
             network,
             collector,
             interval,
             rabiaTermSupplier,
             pingTimeoutThreshold,
             epochSupplier,
             observationStore,
             periodicConfig,
             () -> true);
    }

    public ClusterSyncContext(Fsm<ClusterSyncState, ClusterFsmEvent> fsm,
                              NodeId self,
                              ClusterNetwork network,
                              ClusterSyncCollector collector,
                              TimeSpan interval,
                              Supplier<Long> rabiaTermSupplier,
                              int pingTimeoutThreshold,
                              Supplier<Epoch> epochSupplier,
                              PeerObservationStore observationStore,
                              PeriodicObservationConfig periodicConfig,
                              BooleanSupplier isLeader) {
        this(fsm,
             self,
             network,
             collector,
             interval,
             rabiaTermSupplier,
             pingTimeoutThreshold,
             epochSupplier,
             observationStore,
             periodicConfig,
             isLeader,
             null,
             null);
    }

    public ClusterSyncContext(Fsm<ClusterSyncState, ClusterFsmEvent> fsm,
                              NodeId self,
                              ClusterNetwork network,
                              ClusterSyncCollector collector,
                              TimeSpan interval,
                              Supplier<Long> rabiaTermSupplier,
                              int pingTimeoutThreshold,
                              Supplier<Epoch> epochSupplier,
                              PeerObservationStore observationStore,
                              PeriodicObservationConfig periodicConfig,
                              BooleanSupplier isLeader,
                              Supplier<DrainPins> drainPins,
                              LongSupplier leadershipTerm) {
        this.fsm = fsm;
        this.self = self;
        this.network = network;
        this.collector = collector;
        this.interval = interval;
        this.rabiaTermSupplier = rabiaTermSupplier;
        this.pingTimeoutThreshold = pingTimeoutThreshold;
        this.epochSupplier = epochSupplier;
        this.observationStore = observationStore;
        this.isLeader = isLeader == null
                        ? () -> true
                        : isLeader;
        setDrainPins(drainPins, leadershipTerm);
        this.periodicConfig = periodicConfig == null
                              ? PeriodicObservationConfig.defaultConfig()
                              : periodicConfig;
        this.observationStore.setCapSupplier(this::bufferCap);
        this.dormant = new ClusterSyncState.Dormant(this);
        this.stopped = new ClusterSyncState.Stopped(this);
    }

    public Fsm<ClusterSyncState, ClusterFsmEvent> fsm() {
        return fsm;
    }

    @Contract
    public void dispatch(ClusterFsmEvent event) {
        fsm.dispatch(event);
    }

    public ClusterSyncState dormant() {
        return dormant;
    }

    public ClusterSyncState stopped() {
        return stopped;
    }

    public NodeId self() {
        return self;
    }

    /// #231 regression fix — true only when this node is the current cluster leader. Gates the
    /// Pinging tick so ping DISPATCH (and the missedPings / ping-timeout / eviction-hint cycle) is
    /// leader-only. The pong-response path is independent and stays unconditional.
    public boolean isLeader() {
        return isLeader.getAsBoolean();
    }

    public Supplier<Epoch> epochSupplier() {
        return epochSupplier;
    }

    public int pingTimeoutThreshold() {
        return pingTimeoutThreshold;
    }

    public AtomicLong quorumSequence() {
        return quorumSequence;
    }

    public List<NodeId> topology() {
        return topology.get();
    }

    /// Live set of peers this node currently has a transport connection to. Same source the
    /// periodic connectivity emission reads (`emitPeriodicConnectivityNow`). Used by the ping
    /// tick as a fallback ping-target set when the membership-seeded `topology()` is still empty
    /// (Spike-1 finding: Pinging-but-unseeded → silently dormant ping/pong).
    private final AtomicReference<Predicate<NodeId>> pingTargetEligibility = new AtomicReference<>(_ -> true);

    private final AtomicReference<Supplier<Boolean>> peerMetricsForwarding = new AtomicReference<>(() -> true);

    /// The peers this tick pings and counts misses for. A departed worker is neither (#4678): a ping from a core renews its fence.
    public Set<NodeId> pingRecipients() {
        return connectedPeers().stream()
                             .filter(pingTargetEligibility.get())
                             .filter(peer -> !collector.isDepartedWorker(peer))
                             .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    public Unit setPingTargetEligibility(Predicate<NodeId> predicate) {
        pingTargetEligibility.set(predicate);

        return Unit.unit();
    }

    public Unit setPeerMetricsForwarding(Supplier<Boolean> predicate) {
        peerMetricsForwarding.set(predicate);

        return Unit.unit();
    }

    public Set<NodeId> connectedPeers() {
        return network.connectedPeers();
    }

    @Contract
    public void setTopology(List<NodeId> newTopology) {
        topology.set(newTopology);
    }

    @Contract
    public void recordObservedEpoch(NodeId nodeId, Epoch epoch) {
        observedEpoch.merge(nodeId, epoch, ClusterSyncContext::pickLater);
    }

    private static Epoch pickLater(Epoch prev, Epoch next) {
        return next.isStrictlyAfter(prev)
               ? next
               : prev;
    }

    public Map<NodeId, Epoch> observedEpochs() {
        return Map.copyOf(observedEpoch);
    }

    @Contract
    public void forgetPeer(NodeId peer) {
        observedEpoch.remove(peer);
        missedPongEpochs.remove(peer);
        acknowledgedDirectory.remove(peer);
    }

    /// Start a new missed-pong epoch for `peer` (#1061 R-a): misses counted before this call no
    /// longer count toward the ping-timeout threshold. Each call takes the next value of one
    /// process-wide sequence, so a peer that is forgotten and re-joins can never alias an old count
    /// even if the FSM's `NodeGone` transition for it was dropped.
    @Contract
    public void startMissedPongEpoch(NodeId peer) {
        missedPongEpochs.put(peer, missedPongEpochSequence.incrementAndGet());
    }

    public long missedPongEpoch(NodeId peer) {
        return missedPongEpochs.getOrDefault(peer, 0L);
    }

    public ScheduledFuture<?> schedulePingTimer(Runnable tick) {
        return SharedScheduler.scheduleAtFixedRate(tick, interval);
    }

    /// Schedule the periodic `PeerConnectivityObservation` emission task. Returns
    /// the future for cancellation on `Pinging.onExit`. The task fires at
    /// `periodicConfig.period()` cadence and invokes
    /// `emitPeriodicConnectivityNow()` on the context.
    public ScheduledFuture<?> schedulePeriodicEmission() {
        return SharedScheduler.scheduleAtFixedRate(this::emitPeriodicConnectivityNow,
                                                   periodicConfig.period(),
                                                   periodicConfig.period());
    }

    public PeriodicObservationConfig periodicConfig() {
        return periodicConfig;
    }

    /// Drive one periodic emission tick synchronously. Invoked by the periodic
    /// scheduler task and by `ClusterSyncScheduler.emitPeriodicConnectivityNow()`
    /// for deterministic testing. NOT leader-gated — every node emits its own
    /// view; leader gating happens at FSM consumption (Step 3).
    @Contract
    public void emitPeriodicConnectivityNow() {
        var currentTopology = topology.get();

        if (currentTopology == null || currentTopology.isEmpty()) {
            return;
        }

        var topologySet = Set.copyOf(currentTopology);
        var connected = new HashSet<>(network.connectedPeers());

        collector.emitPeriodicConnectivity(topologySet, connected, self, System.currentTimeMillis());
    }

    @Contract
    public void clearObservationBuffers() {
        observationStore.clear();
    }

    public PeerObservationStore observationStore() {
        return observationStore;
    }

    /// Build and BROADCAST one uniform `ClusterSyncPing` to every QUIC-connected peer. The single
    /// ping carries the leader's metrics, fencing terms, the global `evictionHints` snapshot, the
    /// global `drainNodes` map (node -> boot token, [#shippedPins]), and the leader's authoritative
    /// `readinessView` (so followers cache it and serve per-node readiness without a leader
    /// round-trip). `network.broadcast` skips self, so no per-peer dispatch or self-exclusion is
    /// needed here.
    @Contract
    public void broadcastPing(Epoch currentEpoch, long rabiaTerm) {
        var available = collector.allObservations();
        var observations = peerMetricsForwarding.get().get()
                           ? available
                           : available.containsKey(self)
                             ? Map.of(self, available.get(self))
                             : Map.<NodeId, MetricObservation> of();
        var batches = metricBatches(observations);
        var localObservations = observations.containsKey(self)
                                ? Map.of(self, observations.get(self))
                                : Map.<NodeId, MetricObservation> of();
        var directory = leaderDirectory(currentEpoch);
        var view = stampedView();
        var targets = shippedPins();

        offerOwnDrainSet(targets);
        var localPing = buildMetricsPing(localObservations,
                                         currentEpoch,
                                         rabiaTerm,
                                         false,
                                         isLeader(),
                                         Option.none(),
                                         targets);
        var targetPing = buildMetricsPing(localObservations, currentEpoch, rabiaTerm, false, isLeader(), view, targets);
        var corePings = new ArrayList<ClusterSyncPing>();

        for (var index = 0; index < batches.size(); index++) {
            corePings.add(buildMetricsPing(batches.get(index),
                                           currentEpoch,
                                           rabiaTerm,
                                           true,
                                           index == 0 && isLeader(),
                                           view,
                                           targets));
        }

        pingRecipients().forEach(peer -> sendScopedPings(peer,
                                                         corePings,
                                                         localPingFor(peer, targets, localPing, targetPing),
                                                         directory));
        publishSourceMetrics();
    }

    /// The view is attached per recipient (G34 m2): a non-core recipient receives it only as a drain target, so a governor that is not a
    /// target gets the ping without it. A core recipient is served from `corePings` and always receives it. `targets` is the broadcast's
    /// own snapshot of the leader-local set (not the ping's `drainNodes`, which P10c deletes).
    private static ClusterSyncPing localPingFor(NodeId peer,
                                                Map<NodeId, Long> targets,
                                                ClusterSyncPing localPing,
                                                ClusterSyncPing targetPing) {
        return targets.containsKey(peer)
               ? targetPing
               : localPing;
    }

    /// The directory the leader attaches to its authority pings: produced here, and held by this node under the same acceptance rule as a
    /// received one so the leader reports its own pair. A non-leader attaches none, so there is no second, unfenced path.
    private Option<ClusterDirectory> leaderDirectory(Epoch currentEpoch) {
        return isLeader()
               ? directoryProducer.get()
                                  .flatMap(producer -> producer.produce(currentEpoch))
                                  .map(this::held)
               : Option.none();
    }

    private ClusterDirectory held(ClusterDirectory produced) {
        collector.installProducedDirectory(produced);

        return produced;
    }

    /// The authority-bearing ping carries the directory to a peer that has not reported the current pair; any other ping is sent as built.
    private ClusterSyncPing withDirectoryFor(NodeId peer, ClusterSyncPing ping, Option<ClusterDirectory> directory) {
        return directory.filter(_ -> ping.carriesAuthority())
                        .filter(produced -> produced.version()
                                                    .isStrictlyAfter(acknowledgedDirectory.getOrDefault(peer,
                                                                                                        DirectoryVersion.NONE)))
                        .map(ping::withDirectory)
                        .or(ping);
    }

    /// Wires the leader's directory content: the node list (every addressed core and worker), the DHT replication and the leader's
    /// installed voter configuration. Also starts tracking the
    /// pair each peer reports, from the collector's pong listener.
    @Contract
    public void setDirectorySources(Supplier<List<NodeInfo>> nodes,
                                    Supplier<Result<DhtReplication>> dhtReplication,
                                    Supplier<Option<VoterConfiguration>> voters) {
        directoryProducer.set(Option.some(new DirectoryProducer(nodes, dhtReplication, voters)));
        collector.addPongListener(this::acknowledgeDirectory);
    }

    private void acknowledgeDirectory(ClusterSyncPong pong) {
        acknowledgedDirectory.put(pong.sender(), pong.observedDirectoryGeneration());
    }

    private ClusterSyncPing buildMetricsPing(Map<NodeId, MetricObservation> observations,
                                             Epoch epoch,
                                             long rabiaTerm,
                                             boolean coreRecipient,
                                             boolean carriesAuthority,
                                             Option<DrainView> view,
                                             Map<NodeId, Long> targets) {
        return new ClusterSyncPing(self,
                                   observations,
                                   rabiaTerm,
                                   epoch.incarnation(),
                                   epoch.rabiaTerm(),
                                   epoch.localCounter(),
                                   carriesAuthority
                                   ? currentEvictionHints()
                                   : Set.of(),
                                   carriesAuthority
                                   ? targets
                                   : Map.of(),
                                   coreRecipient && carriesAuthority
                                   ? collector.authoritativeReadinessView()
                                   : Map.of(),
                                   coreRecipient && carriesAuthority
                                   ? dispatchedNodesSupplier.get().get()
                                   : Set.of(),
                                   false,
                                   carriesAuthority,
                                   collector.heldDirectoryVersion(),
                                   Option.none(),
                                   carriesAuthority
                                   ? view
                                   : Option.none());
    }

    /// The leader's stamp for this broadcast: the view of the store's exact snapshot, offered to the leader's own holder through the
    /// same `offer` a follower's ping handler uses. None on a non-leader and on a store that is not exact (INV-L4).
    private Option<DrainView> stampedView() {
        return isLeader()
               ? DrainViewStamp.stamp(ledgerSnapshot.get().get()).onPresent(view -> drainViewHolder.get()
                                                                                                   .offer(view))
               : Option.none();
    }

    /// The leader never receives its own ping, so its collector's drain-set observer is fed here: the same global set the broadcast
    /// carries, offered on the path the receivers use (G34 m1, the feed the deleted `leaderOnlyDrainRecordTick` provided). A non-leader offers nothing.
    private void offerOwnDrainSet(Map<NodeId, Long> targets) {
        if (isLeader()) {
            collector.offerOwnDrainSet(targets.keySet());
        }
    }

    private static RevisionedSnapshot<AetherKey, AetherValue> neverExact() {
        return RevisionedSnapshot.revisionedSnapshot(DrainViewHolder.NO_REVISION, false, Map.of());
    }

    private List<Map<NodeId, MetricObservation>> metricBatches(Map<NodeId, MetricObservation> available) {
        var peers = available.keySet().stream().sorted(Comparator.comparing(NodeId::id)).toList();
        var batches = new ArrayList<Map<NodeId, MetricObservation>>();

        for (var start = 0; start < peers.size(); start += MAX_METRIC_PRODUCERS_PER_PING) {
            var batch = new HashMap<NodeId, MetricObservation>();

            for (var index = start; index < Math.min(start + MAX_METRIC_PRODUCERS_PER_PING, peers.size()); index++) {
                var peer = peers.get(index);

                batch.put(peer, available.get(peer));
            }

            batches.add(Map.copyOf(batch));
        }

        return batches.isEmpty()
               ? List.of(Map.of())
               : List.copyOf(batches);
    }

    private void sendScopedPings(NodeId peer,
                                 List<ClusterSyncPing> corePings,
                                 ClusterSyncPing localPing,
                                 Option<ClusterDirectory> directory) {
        if (peer.equals(self)) {
            return;
        }

        if (metricsRecipient.get().test(peer)) {
            corePings.forEach(ping -> network.send(peer, withDirectoryFor(peer, ping, directory)));
        } else {
            network.send(peer, withDirectoryFor(peer, localPing, directory));
        }
    }

    @Contract
    public void setSourceMetricsSupplier(Supplier<List<CommunityMetricsSnapshot>> supplier) {
        sourceMetrics.set(supplier);
    }

    private void publishSourceMetrics() {
        var now = System.currentTimeMillis();
        var snapshots = sourceMetrics.get()
                                     .get()
                                     .stream()
                                     .filter(snapshot -> MetricObservation.isTimestampFresh(snapshot.timestampMs(),
                                                                                            now))
                                     .toList();
        var recipients = pingRecipients().stream()
                                       .filter(peer -> !peer.equals(self))
                                       .filter(metricsRecipient.get())
                                       .toList();

        for (var start = 0; start < snapshots.size(); start += MAX_METRIC_PRODUCERS_PER_PING) {
            var batch = new SourceMetricsBatch(self,
                                               snapshots.subList(start,
                                                                 Math.min(start + MAX_METRIC_PRODUCERS_PER_PING,
                                                                          snapshots.size())));

            recipients.forEach(peer -> network.send(peer, batch));
        }
    }

    @Contract
    public Unit setMetricsRecipient(Predicate<NodeId> isCore) {
        metricsRecipient.set(isCore);

        return Unit.unit();
    }

    /// Membership v2 (B5b) — inject the leader-local drain pins and the node's current leadership term. `AetherNode` calls this (via
    /// `ClusterSyncScheduler.setDrainPins`) once the `DrainCommandRegistry` exists, wiring `DrainCommandRegistry::pins` and the drain ledger
    /// writer's tenure. `null` for either resets it to its default: no pins, and no term (nothing is shipped).
    @Contract
    public void setDrainPins(Supplier<DrainPins> pins, LongSupplier term) {
        drainPins.set(pins == null
                      ? DrainPins::none
                      : pins);
        leadershipTerm.set(term == null
                           ? () -> DrainPins.NO_TERM
                           : term);
    }

    /// The pins ONE broadcast ships (I2, I3): one read of the published value, and of the current term, so every ping of the broadcast and the
    /// leader's own observer carry the same (node -> boot token) map, which is empty unless it was projected in this node's current leadership term.
    private Map<NodeId, Long> shippedPins() {
        return drainPins.get()
                        .get()
                        .shippedAt(leadershipTerm.get().getAsLong());
    }

    /// #3413 P10b — inject the leader's drain-view stamp inputs: the supplier of the store's labelled snapshot of the ledger
    /// and the node's one holder. `null` for either resets it to its never-stamping default.
    @Contract
    public void setDrainViewStamp(Supplier<RevisionedSnapshot<AetherKey, AetherValue>> snapshot,
                                  DrainViewHolder holder) {
        ledgerSnapshot.set(snapshot == null
                           ? ClusterSyncContext::neverExact
                           : snapshot);
        drainViewHolder.set(holder == null
                            ? DrainViewHolder.drainViewHolder()
                            : holder);
    }

    /// Provisioning-stickiness fix — inject the leader-local IN-FLIGHT provisioning supplier after
    /// construction. `AetherNode` calls this (via `ClusterSyncScheduler.setDispatchedNodesSupplier`)
    /// once the `LeaderReconciler` exists, wiring `LeaderReconciler::inFlightProvisioningKeys`.
    /// `null` resets to the empty-set default.
    @Contract
    public void setDispatchedNodesSupplier(Supplier<Set<NodeId>> supplier) {
        dispatchedNodesSupplier.set(supplier == null
                                    ? Set::of
                                    : supplier);
    }

    /// RC1 (S01 fix) — snapshot of peers this node has locally evicted via
    /// `emitPingTimeoutIfExceeded` recently. Included in each outbound `ClusterSyncPing`
    /// as a SUGGESTION to followers ("I think these peers are dead — verify and act").
    /// Followers reconcile against their own `lastReceivedNanos` before evicting locally;
    /// owner is not authoritative. Entries age out after `evictionHintTtlNanos`.
    private Set<NodeId> currentEvictionHints() {
        var now = System.nanoTime();
        var ttl = EVICTION_HINT_TTL.nanos();

        evictionHints.entrySet().removeIf(e -> (now - e.getValue()) > ttl);

        return Set.copyOf(evictionHints.keySet());
    }

    public long currentRabiaTerm() {
        return rabiaTermSupplier.get();
    }

    @Contract
    public void emitPingTimeoutIfExceeded(NodeId peer, int missed) {
        if (missed < pingTimeoutThreshold) {
            return;
        }
        // RC1 (S01 fix, owner-side SWIM symmetry) + option 1: do NOT feed an unreachable hint for a
        // peer SWIM still observes as HEALTHY. Pong delivery is leader-coupled, so during a
        // leader-loss / re-election window a LIVE SWIM-HEALTHY peer can transiently miss
        // `pingTimeoutThreshold` pongs. SWIM already trusts that peer, so feeding a conflicting
        // unreachable hint would be self-defeating.
        if (collector.peerLocallyAlive(peer)) {
            log.debug("ClusterSync: skipping ping-timeout unreachable hint for {} — SWIM says ALIVE (missed={})",
                      peer,
                      missed);

            return;
        }
        // Option 1 (S01) — feed the missed-pong observation into SWIM as a transport-unreachable
        // HINT (origin PEER_UNRESPONSIVE) instead of manufacturing a destructive `network.disconnect`.
        // The hint counts even while the QUIC link is CONNECTED: it floors SWIM's suspect window only once
        // two nodes accuse the peer, and with one accuser it backs this node's own failed probe after the
        // full window (#4798). So `missed` counts only consecutive misses on the current link
        // since the last pong (#1061 R-a, `Pinging.missesInEpoch`), and a later pong from the peer
        // retracts the hint (#1061 R-b, `SwimAssembly.pongResponsiveReporter`). Neither moves SWIM
        // toward ALIVE: only a SWIM probe-ack or a higher-incarnation ALIVE ends the suspicion. The
        // reporter is wired in `SwimAssembly.pingTimeoutReporter`.
        collector.reportUnreachable(peer);
    }

    public int bufferCap() {
        var peers = Math.max(topology.get().size() - 1,
                             0);
        var floor = Math.max(periodicConfig.capFloor().getAsInt(),
                             MIN_BUFFER_CAP);

        return Math.max(peers * PER_PEER_BURST, floor);
    }

    @Contract
    public void pushHealth(PeerHealthObservation observation) {
        observationStore.pushHealth(observation);
    }

    @Contract
    public void pushConnectivity(PeerConnectivityObservation observation) {
        observationStore.pushConnectivity(observation);
    }

    public List<PeerHealthObservation> drainHealth() {
        return observationStore.drainHealth();
    }

    public List<PeerConnectivityObservation> drainConnectivity() {
        return observationStore.drainConnectivity();
    }
}
