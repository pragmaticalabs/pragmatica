// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.pragmatica.aether.metrics.fsm.ClusterSyncContext;
import org.pragmatica.aether.worker.metrics.CommunityMetricsSnapshot;
import org.pragmatica.aether.metrics.fsm.ClusterSyncEvents;
import org.pragmatica.aether.metrics.fsm.ClusterSyncState;
import org.pragmatica.aether.metrics.observation.PeerObservationStore;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.cluster.state.kvstore.KVStore.RevisionedSnapshot;
import org.pragmatica.consensus.drain.DrainViewHolder;
import org.pragmatica.cluster.metrics.ClusterDirectory.DhtReplication;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.cluster.metrics.PeerConnectivityObservation;
import org.pragmatica.cluster.metrics.PeerHealthObservation;
import org.pragmatica.cluster.metrics.PeerObservationBuffer;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.consensus.topology.MembershipDecision.NodeDecommissioned;
import org.pragmatica.consensus.topology.MembershipDecision.NodeJoined;
import org.pragmatica.consensus.topology.MembershipDecision.NodeJoining;
import org.pragmatica.consensus.topology.MembershipDecision.NodeRemoved;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageReceiver;
import org.pragmatica.statemachine.Fsm;


public interface ClusterSyncScheduler extends PeerObservationBuffer {
    int DEFAULT_PING_TIMEOUT_THRESHOLD = 3;
    Promise<Unit> activate();
    Promise<Unit> deactivate();
    boolean isActive();

    @MessageReceiver
    @Contract
    void onMembershipDecision(MembershipDecision decision);

    @MessageReceiver
    @Contract
    void onQuorumStateChange(ClusterStateNotification notification);

    @Contract
    void stop();

    @Contract
    void recordObservedEpoch(NodeId nodeId, Epoch epoch);

    Map<NodeId, Epoch> observedEpochs();

    @Contract
    void onPongReceived(NodeId nodeId);

    /// #1061 R-a — the transport link to `nodeId` was (re)established. Misses counted against the
    /// previous link are discarded: the next ping tick counts this peer from zero. `AetherNode` wires
    /// it from the QUIC peer-state listener's join and reconnect callbacks.
    @Contract
    void onLinkEstablished(NodeId nodeId);

    @Contract
    void sendPingsNow();

    default Unit publishObservationsNow() {
        return Unit.unit();
    }

    /// Membership v2 (B5b) — inject the leader-local drain pins and the node's current leadership term. `AetherNode` wires this
    /// to `DrainCommandRegistry::pins` and the drain ledger writer's tenure after constructing the scheduler so leader pings
    /// carry the global `drainNodes` map (node -> boot token) for registered targets. Forwarded into the `ClusterSyncContext`.
    /// Default no-op for test doubles that don't drive drains.
    @Contract
    default void setDrainPins(Supplier<DrainPins> pins, LongSupplier term) {}

    /// #3413 P10b — inject the leader's drain-view stamp inputs: the store's labelled snapshot of the drain ledger and the node's one
    /// holder. `AetherNode` wires them next to `setDrainTargets` so leader pings carry the stamped `drainView` and the leader offers the same
    /// view to its own holder. Forwarded into the `ClusterSyncContext`. Default no-op for test doubles that don't drive drains.
    @Contract
    default void setDrainViewStamp(Supplier<RevisionedSnapshot<AetherKey, AetherValue>> snapshot,
                                   DrainViewHolder holder) {}

    /// Provisioning-stickiness fix — inject the leader-local IN-FLIGHT provisioning supplier.
    /// `AetherNode` wires this to `LeaderReconciler::inFlightProvisioningKeys` after constructing the
    /// reconciler so leader pings carry the global `dispatchedNodes` set. Forwarded into the
    /// `ClusterSyncContext`. Default no-op for test doubles that don't drive provisioning.
    @Contract
    default void setDispatchedNodesSupplier(Supplier<Set<NodeId>> supplier) {}

    /// W-OBS: wires the leader's cluster directory content (the addressed nodes and the DHT replication). Forwarded into the
    /// `ClusterSyncContext`. Default no-op for test doubles that carry no directory.
    @Contract
    default void setDirectorySources(Supplier<List<NodeInfo>> nodes,
                                     Supplier<Result<DhtReplication>> dhtReplication,
                                     Supplier<Option<VoterConfiguration>> voters) {}

    /// Full cluster metrics are delivered only to eligible core consumers.
    @Contract
    default Unit setPingTargetEligibility(Predicate<NodeId> predicate) {
        return Unit.unit();
    }

    default Unit setPeerMetricsForwarding(Supplier<Boolean> predicate) {
        return Unit.unit();
    }

    default Unit setMetricsRecipient(Predicate<NodeId> isCore) {
        return Unit.unit();
    }

    @Contract
    default void setSourceMetricsSupplier(Supplier<List<CommunityMetricsSnapshot>> supplier) {}

    /// Drive one periodic `PeerConnectivityObservation` emission synchronously.
    /// Wired by the scheduled task at `PeriodicObservationConfig.period()` cadence
    /// and exposed for deterministic testing. NOT leader-gated.
    @Contract
    void emitPeriodicConnectivityNow();

    @Contract
    @Override
    void pushHealth(PeerHealthObservation observation);

    @Contract
    @Override
    void pushConnectivity(PeerConnectivityObservation observation);

    @Override
    List<PeerHealthObservation> drainHealth();

    @Override
    List<PeerConnectivityObservation> drainConnectivity();

    static ClusterSyncScheduler clusterSyncScheduler(NodeId self,
                                                     ClusterNetwork network,
                                                     ClusterSyncCollector clusterSyncCollector,
                                                     TimeSpan interval) {
        return clusterSyncScheduler(self,
                                    network,
                                    clusterSyncCollector,
                                    interval,
                                    () -> 0L,
                                    DEFAULT_PING_TIMEOUT_THRESHOLD,
                                    () -> Epoch.ZERO,
                                    PeerObservationStore.peerObservationStore());
    }

    static ClusterSyncScheduler clusterSyncScheduler(NodeId self,
                                                     ClusterNetwork network,
                                                     ClusterSyncCollector clusterSyncCollector,
                                                     TimeSpan interval,
                                                     Supplier<Long> rabiaTermSupplier) {
        return clusterSyncScheduler(self,
                                    network,
                                    clusterSyncCollector,
                                    interval,
                                    rabiaTermSupplier,
                                    DEFAULT_PING_TIMEOUT_THRESHOLD,
                                    () -> Epoch.ZERO,
                                    PeerObservationStore.peerObservationStore());
    }

    static ClusterSyncScheduler clusterSyncScheduler(NodeId self,
                                                     ClusterNetwork network,
                                                     ClusterSyncCollector clusterSyncCollector,
                                                     TimeSpan interval,
                                                     Supplier<Long> rabiaTermSupplier,
                                                     int pingTimeoutThreshold,
                                                     Supplier<Epoch> epochSupplier) {
        return clusterSyncScheduler(self,
                                    network,
                                    clusterSyncCollector,
                                    interval,
                                    rabiaTermSupplier,
                                    pingTimeoutThreshold,
                                    epochSupplier,
                                    PeerObservationStore.peerObservationStore());
    }

    static ClusterSyncScheduler clusterSyncScheduler(NodeId self,
                                                     ClusterNetwork network,
                                                     ClusterSyncCollector clusterSyncCollector,
                                                     TimeSpan interval,
                                                     Supplier<Long> rabiaTermSupplier,
                                                     int pingTimeoutThreshold,
                                                     Supplier<Epoch> epochSupplier,
                                                     PeerObservationStore observationStore) {
        return clusterSyncScheduler(self,
                                    network,
                                    clusterSyncCollector,
                                    interval,
                                    rabiaTermSupplier,
                                    pingTimeoutThreshold,
                                    epochSupplier,
                                    observationStore,
                                    PeriodicObservationConfig.defaultConfig());
    }

    static ClusterSyncScheduler clusterSyncScheduler(NodeId self,
                                                     ClusterNetwork network,
                                                     ClusterSyncCollector clusterSyncCollector,
                                                     TimeSpan interval,
                                                     Supplier<Long> rabiaTermSupplier,
                                                     int pingTimeoutThreshold,
                                                     Supplier<Epoch> epochSupplier,
                                                     PeerObservationStore observationStore,
                                                     PeriodicObservationConfig periodicConfig) {
        return clusterSyncScheduler(self,
                                    network,
                                    clusterSyncCollector,
                                    interval,
                                    rabiaTermSupplier,
                                    pingTimeoutThreshold,
                                    epochSupplier,
                                    observationStore,
                                    periodicConfig,
                                    () -> true);
    }

    /// #231 regression fix entry point — ping DISPATCH is leader-only. `isLeader` MUST be the same
    /// leader signal as the rest of AetherNode's leader-gated wiring
    /// (`clusterNode.leaderManager()::isLeader`). Every node still enters Pinging on
    /// QuorumEstablished (stays responsive + resumes promptly on becoming leader), but only the
    /// leader runs the ping cycle. Followers respond to inbound pings unconditionally.
    static ClusterSyncScheduler clusterSyncScheduler(NodeId self,
                                                     ClusterNetwork network,
                                                     ClusterSyncCollector clusterSyncCollector,
                                                     TimeSpan interval,
                                                     Supplier<Long> rabiaTermSupplier,
                                                     int pingTimeoutThreshold,
                                                     Supplier<Epoch> epochSupplier,
                                                     PeerObservationStore observationStore,
                                                     PeriodicObservationConfig periodicConfig,
                                                     BooleanSupplier isLeader) {
        var ctxHolder = new AtomicReference<ClusterSyncContext>();
        Function<Fsm<ClusterSyncState, ClusterFsmEvent>, ClusterSyncState> initialStateFactory = fsm -> buildContextAndDormant(fsm,
                                                                                                                               ctxHolder,
                                                                                                                               self,
                                                                                                                               network,
                                                                                                                               clusterSyncCollector,
                                                                                                                               interval,
                                                                                                                               rabiaTermSupplier,
                                                                                                                               pingTimeoutThreshold,
                                                                                                                               epochSupplier,
                                                                                                                               observationStore,
                                                                                                                               periodicConfig,
                                                                                                                               isLeader);
        var _fsm = Fsm.fsm("cluster-sync", self.id(), initialStateFactory);

        return new ClusterSyncSchedulerAdapter(ctxHolder.get());
    }

    static ClusterSyncScheduler clusterSyncScheduler(NodeId self,
                                                     ClusterNetwork network,
                                                     ClusterSyncCollector clusterSyncCollector) {
        return clusterSyncScheduler(self,
                                    network,
                                    clusterSyncCollector,
                                    TimeSpan.timeSpan(1).seconds());
    }

    private static ClusterSyncState buildContextAndDormant(Fsm<ClusterSyncState, ClusterFsmEvent> fsm,
                                                           AtomicReference<ClusterSyncContext> ctxHolder,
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
        var ctx = new ClusterSyncContext(fsm,
                                         self,
                                         network,
                                         collector,
                                         interval,
                                         rabiaTermSupplier,
                                         pingTimeoutThreshold,
                                         epochSupplier,
                                         observationStore,
                                         periodicConfig,
                                         isLeader);

        ctxHolder.set(ctx);

        return ctx.dormant();
    }
}

final class ClusterSyncSchedulerAdapter implements ClusterSyncScheduler {
    private final ClusterSyncContext context;

    ClusterSyncSchedulerAdapter(ClusterSyncContext context) {
        this.context = context;
    }

    @Override
    public Promise<Unit> activate() {
        context.dispatch(new ClusterFsmEvent.QuorumEstablished());

        return Promise.unitPromise();
    }

    @Override
    public Promise<Unit> deactivate() {
        context.dispatch(new ClusterFsmEvent.QuorumDisappeared());

        return Promise.unitPromise();
    }

    @Override
    public boolean isActive() {
        return context.fsm()
                      .current() instanceof ClusterSyncState.Pinging;
    }

    @Override
    @Contract
    public void onMembershipDecision(MembershipDecision decision) {
        switch (decision) {
            case NodeJoined(_, List<NodeId> newTopology, _, _) -> context.setTopology(newTopology);
            case NodeRemoved(NodeId removed, List<NodeId> newTopology, _, _) -> handleNodeRemoved(removed, newTopology);
            case NodeDecommissioned(NodeId removed, List<NodeId> newTopology, _, _) -> handleNodeRemoved(removed,
                                                                                                         newTopology);
            // RC1 resilience: JOINING peers are pre-commit replacement candidates not yet in
            // `coreMemberIds`. Add the joining nodeId to the metrics-emission topology so the
            // periodic `PeerConnectivityObservation` stream covers them — keeping the
            // connectivity-observation stream complete for crashed JOINING peers.
            case NodeJoining(NodeId joining, List<NodeId> newTopology, _, _) -> context.setTopology(augmentWith(newTopology,
                                                                                                                joining));
            // DRAINING / FAILED_DRAIN / SHUTTING_DOWN nodes are still in `coreMemberIds` so the
            // accompanying `topology` field already covers them — no augmentation needed.
            case MembershipDecision.NodeDraining _, MembershipDecision.NodeFailedDrain _, MembershipDecision.NodeShuttingDown _ -> {}
        }
    }

    private static List<NodeId> augmentWith(List<NodeId> topology, NodeId extra) {
        if (topology.contains(extra)) {
            return topology;
        }

        var merged = new ArrayList<NodeId>(topology.size() + 1);

        merged.addAll(topology);
        merged.add(extra);

        return List.copyOf(merged);
    }

    private void handleNodeRemoved(NodeId removed, List<NodeId> newTopology) {
        context.setTopology(newTopology);
        context.forgetPeer(removed);
        context.dispatch(new ClusterFsmEvent.NodeGone(removed, newTopology));
    }

    @Override
    @Contract
    public void onQuorumStateChange(ClusterStateNotification notification) {
        if (!notification.advanceSequence(context.quorumSequence())) {
            return;
        }

        switch (notification.state()) {
            case ACTIVE -> context.dispatch(new ClusterFsmEvent.QuorumEstablished());
            case PASSIVE -> context.dispatch(new ClusterFsmEvent.QuorumDisappeared());
        }
    }

    @Override
    @Contract
    public void stop() {
        context.dispatch(new ClusterFsmEvent.Shutdown());
    }

    @Override
    @Contract
    public void recordObservedEpoch(NodeId nodeId, Epoch epoch) {
        context.recordObservedEpoch(nodeId, epoch);
    }

    @Override
    public Map<NodeId, Epoch> observedEpochs() {
        return context.observedEpochs();
    }

    @Override
    @Contract
    public void onPongReceived(NodeId nodeId) {
        context.startMissedPongEpoch(nodeId);
        context.dispatch(new ClusterSyncEvents.PongReceived(nodeId));
    }

    @Override
    @Contract
    public void onLinkEstablished(NodeId nodeId) {
        context.startMissedPongEpoch(nodeId);
    }

    @Override
    public Unit publishObservationsNow() {
        if (!context.isLeader()) {
            context.broadcastPing(context.epochSupplier().get(),
                                  context.currentRabiaTerm());
        }

        return Unit.unit();
    }

    @Override
    @Contract
    public void sendPingsNow() {
        context.dispatch(new ClusterSyncEvents.PingTick(context.epochSupplier().get()));
    }

    @Override
    @Contract
    public void setDrainPins(Supplier<DrainPins> pins, LongSupplier term) {
        context.setDrainPins(pins, term);
    }

    @Override
    @Contract
    public void setDrainViewStamp(Supplier<RevisionedSnapshot<AetherKey, AetherValue>> snapshot,
                                  DrainViewHolder holder) {
        context.setDrainViewStamp(snapshot, holder);
    }

    @Override
    @Contract
    public void setDispatchedNodesSupplier(Supplier<Set<NodeId>> supplier) {
        context.setDispatchedNodesSupplier(supplier);
    }

    @Override
    @Contract
    public void setDirectorySources(Supplier<List<NodeInfo>> nodes,
                                    Supplier<Result<DhtReplication>> dhtReplication,
                                    Supplier<Option<VoterConfiguration>> voters) {
        context.setDirectorySources(nodes, dhtReplication, voters);
    }

    @Override
    public Unit setPingTargetEligibility(Predicate<NodeId> predicate) {
        context.setPingTargetEligibility(predicate);

        return Unit.unit();
    }

    @Override
    public Unit setPeerMetricsForwarding(Supplier<Boolean> predicate) {
        context.setPeerMetricsForwarding(predicate);

        return Unit.unit();
    }

    @Override
    @Contract
    public Unit setMetricsRecipient(Predicate<NodeId> isCore) {
        context.setMetricsRecipient(isCore);

        return Unit.unit();
    }

    @Override
    @Contract
    public void setSourceMetricsSupplier(Supplier<List<CommunityMetricsSnapshot>> supplier) {
        context.setSourceMetricsSupplier(supplier);
    }

    @Override
    @Contract
    public void emitPeriodicConnectivityNow() {
        context.emitPeriodicConnectivityNow();
    }

    @Override
    @Contract
    public void pushHealth(PeerHealthObservation observation) {
        context.pushHealth(observation);
    }

    @Override
    @Contract
    public void pushConnectivity(PeerConnectivityObservation observation) {
        context.pushConnectivity(observation);
    }

    @Override
    public List<PeerHealthObservation> drainHealth() {
        return context.drainHealth();
    }

    @Override
    public List<PeerConnectivityObservation> drainConnectivity() {
        return context.drainConnectivity();
    }
}
