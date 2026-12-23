// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.node;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.pragmatica.cluster.node.forward.ForwardApplyResponse;
import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.consensus.Command;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderManager;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaderCommitted;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.NetworkMessage;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.net.quic.QuicClusterNetwork;
import org.pragmatica.consensus.net.quic.QuicTlsProvider;
import org.pragmatica.consensus.rabia.ClusterConfig;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.consensus.rabia.ReconfigurationError;
import org.pragmatica.consensus.rabia.SubmissionIds;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter.DelegateRouter;
import org.pragmatica.messaging.MessageRouter.Entry;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import io.netty.handler.codec.quic.QuicSslContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.messaging.MessageRouter.Entry.route;


/// A worker's node: transport, topology, leader discovery and forwarded writes, with no consensus engine behind them.
///
/// It votes on nothing and holds no committed frontier of its own. What it knows about the electorate is what a core reported
/// ([#installVoters]), and every `apply` is forwarded to a core ([ForwardingClusterNode], which defines what a failed one says).
public final class WorkerClusterNode<C extends Command> implements WorkerNode<C> {
    private static final Logger log = LoggerFactory.getLogger(WorkerClusterNode.class);
    private static final long NO_EPOCH = -1L;

    private final ClusterNetwork network;
    private final LeaderManager leaderManager;
    private final ForwardingClusterNode<C> forwarding;
    private final List<Consumer<VoterConfiguration>> voterListeners = new CopyOnWriteArrayList<>();
    private final List<Runnable> restoreListeners = new CopyOnWriteArrayList<>();
    private volatile Option<VoterConfiguration> voters = Option.none();

    private WorkerClusterNode(ClusterNetwork network,
                              LeaderManager leaderManager,
                              ForwardingClusterNode<C> forwarding) {
        this.network = network;
        this.leaderManager = leaderManager;
        this.forwarding = forwarding;
    }

    /// Package-private: tests assemble a node over a recording network, production goes through [#assemble].
    static <C extends Command> WorkerClusterNode<C> workerClusterNode(TopologyManager topologyManager,
                                                                      ClusterNetwork network,
                                                                      LeaderManager leaderManager,
                                                                      Set<NodeId> corePeers,
                                                                      Supplier<IncarnationTag> contentTag) {
        var transport = TransportNode.<C> transportNode(topologyManager, network);
        var node = new WorkerClusterNode<C>(network,
                                            leaderManager,
                                            ForwardingClusterNode.forwardingClusterNode(transport,
                                                                                        network,
                                                                                        corePeers,
                                                                                        contentTag));

        node.onVoterConfiguration(leaderManager::installVoterConfiguration);
        network.setProposalRelayMembership(node::isVoter);

        return node;
    }

    /// The node and the routes its owner adds to the router behind `delegateRouter`. No route carries an engine message.
    public record Assembled<C extends Command>(WorkerClusterNode<C> node, List<Entry<?>> routes) {
        static <C extends Command> Assembled<C> assembled(WorkerClusterNode<C> node, List<Entry<?>> routes) {
            return new Assembled<>(node, List.copyOf(routes));
        }
    }

    /// Builds the node over the production QUIC transport. Refused with [WorkerNodeError#NO_CORE_NODES] when the configuration names no core
    /// but this node: such a worker could forward nothing. `contentTag` is that of [ForwardingClusterNode#forwardingClusterNode]. The leader suppliers are those of
    /// [LeaderManager#leaderManager(NodeId, org.pragmatica.messaging.MessageRouter, LeaderManager.LeaderProposalHandler, List, Supplier, Supplier, Supplier, Predicate)].
    public static <C extends Command> Result<Assembled<C>> assemble(TopologyConfig topology,
                                                                    DelegateRouter delegateRouter,
                                                                    Serializer serializer,
                                                                    Deserializer deserializer,
                                                                    TlsConfig tlsConfig,
                                                                    Supplier<Long> rabiaTermSupplier,
                                                                    Predicate<NodeId> isDecommissioned,
                                                                    Supplier<Option<LeaderCommitted>> currentLeaderFromKvSupplier,
                                                                    Predicate<NodeId> leaderPingFreshFn,
                                                                    GenerationSnapshotSource snapshotSource,
                                                                    Supplier<IncarnationTag> contentTag) {
        var cores = bootstrapCores(topology);

        return cores.isEmpty()
               ? WorkerNodeError.NO_CORE_NODES.result()
               : transport(topology,
                           delegateRouter,
                           serializer,
                           deserializer,
                           tlsConfig,
                           isDecommissioned,
                           snapshotSource).map(transport -> assembled(transport,
                                                                      delegateRouter,
                                                                      rabiaTermSupplier,
                                                                      currentLeaderFromKvSupplier,
                                                                      leaderPingFreshFn,
                                                                      cores,
                                                                      contentTag));
    }

    /// The configured nodes labelled core, without this node. A node without a role label counts as core.
    private static Set<NodeId> bootstrapCores(TopologyConfig topology) {
        return topology.coreNodes()
                       .stream()
                       .filter(WorkerClusterNode::isCore)
                       .map(NodeInfo::id)
                       .filter(id -> !id.equals(topology.self()))
                       .collect(Collectors.toUnmodifiableSet());
    }

    private static boolean isCore(NodeInfo info) {
        return "core".equalsIgnoreCase(info.labels().getOrDefault(NodeInfo.LABEL_ROLE, "core"));
    }

    /// The topology observer and the network built over it.
    private record WorkerTransport(TopologyObserver observer, ClusterNetwork network) {
        static WorkerTransport workerTransport(TopologyObserver observer, ClusterNetwork network) {
            return new WorkerTransport(observer, network);
        }
    }

    private static Result<WorkerTransport> transport(TopologyConfig topology,
                                                     DelegateRouter delegateRouter,
                                                     Serializer serializer,
                                                     Deserializer deserializer,
                                                     TlsConfig tlsConfig,
                                                     Predicate<NodeId> isDecommissioned,
                                                     GenerationSnapshotSource snapshotSource) {
        return Result.all(observer(topology, delegateRouter, snapshotSource, isDecommissioned),
                          QuicTlsProvider.serverContext(tlsConfig),
                          QuicTlsProvider.clientContext(tlsConfig))
                     .map((observer, serverSsl, clientSsl) -> quicTransport(observer,
                                                                            delegateRouter,
                                                                            serializer,
                                                                            deserializer,
                                                                            serverSsl,
                                                                            clientSsl));
    }

    private static WorkerTransport quicTransport(TopologyObserver observer,
                                                 DelegateRouter delegateRouter,
                                                 Serializer serializer,
                                                 Deserializer deserializer,
                                                 QuicSslContext serverSsl,
                                                 QuicSslContext clientSsl) {
        return WorkerTransport.workerTransport(observer,
                                               new QuicClusterNetwork(observer,
                                                                      serializer,
                                                                      deserializer,
                                                                      delegateRouter,
                                                                      serverSsl,
                                                                      clientSsl));
    }

    /// The observer's quorum established/lost edge drives an engine's activation. A worker has none, so the edge ends here; an unwired router
    /// would log an error for each one.
    private static Result<TopologyObserver> observer(TopologyConfig topology,
                                                     DelegateRouter delegateRouter,
                                                     GenerationSnapshotSource snapshotSource,
                                                     Predicate<NodeId> isDecommissioned) {
        var quorumPresenceRouter = DelegateRouter.delegate();

        return RabiaNode.buildAndWireRouter(quorumPresenceRouter,
                                            List.of(route(ClusterStateNotification.class,
                                                          _ -> {})))
                        .flatMap(_ -> TopologyObserver.topologyObserver(topology,
                                                                        delegateRouter,
                                                                        snapshotSource,
                                                                        isDecommissioned,
                                                                        quorumPresenceRouter));
    }

    private static <C extends Command> Assembled<C> assembled(WorkerTransport transport,
                                                              DelegateRouter delegateRouter,
                                                              Supplier<Long> rabiaTermSupplier,
                                                              Supplier<Option<LeaderCommitted>> currentLeaderFromKvSupplier,
                                                              Predicate<NodeId> leaderPingFreshFn,
                                                              Set<NodeId> cores,
                                                              Supplier<IncarnationTag> contentTag) {
        var observer = transport.observer();
        var network = transport.network();
        // The expected cluster is empty and consensus never ready: a worker follows the committed leader and elects none.
        var leaderManager = LeaderManager.leaderManager(observer.self().id(),
                                                        delegateRouter,
                                                        (_, _) -> WorkerNodeError.NO_CONSENSUS_ENGINE.promise(),
                                                        List.of(),
                                                        rabiaTermSupplier,
                                                        () -> false,
                                                        currentLeaderFromKvSupplier,
                                                        leaderPingFreshFn);

        leaderManager.enableLeaderPreVote();
        leaderManager.installTransportView(network::sequencedView);
        var node = WorkerClusterNode.<C> workerClusterNode(observer, network, leaderManager, cores, contentTag);

        return Assembled.assembled(node, node.routes(observer));
    }

    private List<Entry<?>> routes(TopologyObserver observer) {
        return List.of(TransportRoutes.networkMessages(observer,
                                                       leaderManager,
                                                       WorkerClusterNode::dropKvSync,
                                                       WorkerClusterNode::dropKvSync),
                       TransportRoutes.networkServiceMessages(observer, network),
                       TransportRoutes.transportObservations(leaderManager),
                       route(ClusterStateNotification.class, leaderManager::watchClusterState),
                       route(ForwardApplyResponse.class, this::onForwardApplyResponse));
    }

    /// A worker neither serves nor consumes a KV sync; the inbound policy refuses both messages before the router, so one that arrives here
    /// is a wiring fault.
    @Contract
    private static void dropKvSync(NetworkMessage message) {
        log.warn("Worker dropped a {}: it takes no part in KV sync",
                 message.getClass().getSimpleName());
    }

    @Override
    public NodeId self() {
        return forwarding.self();
    }

    @Override
    public TopologyManager topologyManager() {
        return forwarding.topologyManager();
    }

    @Override
    public ClusterNetwork network() {
        return network;
    }

    @Override
    public LeaderManager leaderManager() {
        return leaderManager;
    }

    @Override
    public Promise<Unit> start() {
        return forwarding.start();
    }

    @Override
    public Promise<Unit> stop() {
        leaderManager.stop();

        return forwarding.stop();
    }

    @Override
    public SubmissionIds submissionIds() {
        return forwarding.submissionIds();
    }

    @Override
    public <R> Promise<List<R>> apply(List<C> commands) {
        return forwarding.apply(commands);
    }

    @Override
    public <R> Promise<List<R>> apply(CorrelationId submissionId, List<C> commands) {
        return forwarding.apply(submissionId, commands);
    }

    /// Always false: a worker observes no committed frontier, so nothing local trails one. Readiness of its replica is the owner's signal.
    @Override
    public boolean isPendingCatchUp() {
        return false;
    }

    @Override
    @Contract
    public void onStateRestored(Runnable listener) {
        restoreListeners.add(listener);
    }

    /// Announces that restored state is applied and queryable. A listener that throws is logged and does not stop the next one.
    public Unit completeRestore() {
        restoreListeners.forEach(listener -> runIsolated("restore listener", listener));

        return Unit.unit();
    }

    @Override
    public Option<VoterConfiguration> voterConfiguration() {
        return voters;
    }

    /// Adds and replays under the lock [#installVoters] notifies under, so a listener sees the held roster exactly once and never an older
    /// one after a newer one.
    @Override
    public synchronized Unit onVoterConfiguration(Consumer<VoterConfiguration> listener) {
        voterListeners.add(listener);
        voters.onPresent(held -> notifyVoters(listener, held));

        return Unit.unit();
    }

    /// Installs the electorate a core reported. A report without a roster, or one older than or equal to the held one, changes nothing; a
    /// different roster at the held epoch is refused with [ReconfigurationError#INCOMPATIBLE_EPOCH]; a newer epoch is installed and the voter
    /// listeners are notified.
    public synchronized Result<Unit> installVoters(Option<VoterConfiguration> reported) {
        return reported.filter(configuration -> !configuration.members()
                                                              .isEmpty())
                       .map(this::installReported)
                       .or(Result.unitResult());
    }

    private Result<Unit> installReported(VoterConfiguration configuration) {
        return configuration.epoch() > heldEpoch()
               ? installNewer(configuration)
               : checkAgainstHeld(configuration);
    }

    private Result<Unit> installNewer(VoterConfiguration configuration) {
        voters = Option.some(configuration);
        voterListeners.forEach(listener -> notifyVoters(listener, configuration));

        return Result.unitResult();
    }

    private Result<Unit> checkAgainstHeld(VoterConfiguration configuration) {
        return configuration.epoch() == heldEpoch() && !voters.map(configuration::equals)
                                                              .or(false)
               ? ReconfigurationError.INCOMPATIBLE_EPOCH.result()
               : Result.unitResult();
    }

    private long heldEpoch() {
        return voters.map(VoterConfiguration::epoch)
                     .or(NO_EPOCH);
    }

    private boolean isVoter(NodeId id) {
        return voters.map(held -> held.contains(id))
                     .or(false);
    }

    private void notifyVoters(Consumer<VoterConfiguration> listener, VoterConfiguration configuration) {
        runIsolated("voter configuration listener", () -> listener.accept(configuration));
    }

    /// Replaces the cores this worker finds its leader among and forwards to. Never installs voters.
    public Result<Unit> installCoreDirectory(List<NodeId> members) {
        return members.contains(self())
               ? ReconfigurationError.NOT_PASSIVE_CLIENT.result()
               : ClusterConfig.clusterConfig(members)
                              .map(ClusterConfig::members)
                              .map(this::installCores);
    }

    private Unit installCores(List<NodeId> cores) {
        leaderManager.installPassiveCoreDirectory(cores);
        forwarding.updateCorePeers(Set.copyOf(cores));

        return Unit.unit();
    }

    @Contract
    public void onForwardApplyResponse(ForwardApplyResponse<?> response) {
        forwarding.onForwardApplyResponse(response);
    }

    /// Containment, not recovery (FER): the failed listener is logged and skipped so that the next one still runs. It is not called again for
    /// this event.
    @Contract
    private void runIsolated(String what, Runnable step) {
        Result.lift(Causes::fromThrowable, step::run).onFailure(cause -> log.error("Node {} {} failed and was skipped: {}",
                                                                                   self(),
                                                                                   what,
                                                                                   cause.message()));
    }

    /// What the forwarder sits on: the transport's lifecycle. Its `apply` is never reached, because the forwarder sends every command to a core.
    private record TransportNode<C extends Command>(TopologyManager topologyManager,
                                                    ClusterNetwork network,
                                                    SubmissionIds submissionIds) implements ClusterNode<C> {
        static <C extends Command> TransportNode<C> transportNode(TopologyManager topologyManager,
                                                                  ClusterNetwork network) {
            return new TransportNode<>(topologyManager, network, SubmissionIds.submissionIds());
        }

        @Override
        public NodeId self() {
            return topologyManager.self()
                                  .id();
        }

        @Override
        public Promise<Unit> start() {
            return network.start()
                          .flatMap(topologyManager::start);
        }

        /// The network is stopped whether or not the topology manager stopped cleanly, and a failure of either is what the promise carries.
        @Override
        public Promise<Unit> stop() {
            return topologyManager.stop()
                                  .fold(this::stopNetworkAfter);
        }

        private Promise<Unit> stopNetworkAfter(Result<Unit> topologyStopped) {
            return network.stop()
                          .flatMap(_ -> topologyStopped.async());
        }

        @Override
        public <R> Promise<List<R>> apply(List<C> commands) {
            return WorkerNodeError.NO_CONSENSUS_ENGINE.promise();
        }
    }
}
