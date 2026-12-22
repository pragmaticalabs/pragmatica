package org.pragmatica.cluster.node.rabia;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.function.Function;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.consensus.rabia.ClusterConfig;
import org.pragmatica.consensus.rabia.ReconfigurationError;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.consensus.Command;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.StateMachine;
import org.pragmatica.consensus.leader.LeaderManager;
import org.pragmatica.consensus.leader.fsm.LeaderElectionDefaults;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaderCommitted;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.JoinGenerationGuard;
import org.pragmatica.consensus.net.LabelAgreement;
import org.pragmatica.consensus.net.NetworkMessage;
import org.pragmatica.consensus.net.NetworkMessage.DiscoverNodes;
import org.pragmatica.consensus.net.NetworkMessage.DiscoveredNodes;
import org.pragmatica.consensus.net.NetworkMessage.Hello;
import org.pragmatica.consensus.net.NetworkMessage.KeepAlive;
import org.pragmatica.consensus.net.NetworkMessage.KVSyncRequest;
import org.pragmatica.consensus.net.NetworkMessage.LeaderPreVoteRequest;
import org.pragmatica.consensus.net.NetworkMessage.LeaderPreVoteResponse;
import org.pragmatica.consensus.net.NetworkMessage.KVSyncResponse;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.NetworkServiceMessage.Broadcast;
import org.pragmatica.consensus.net.NetworkServiceMessage.ConnectedNodesList;
import org.pragmatica.consensus.net.NetworkServiceMessage.ConnectNode;
import org.pragmatica.consensus.net.NetworkServiceMessage.ConnectionEstablished;
import org.pragmatica.consensus.net.NetworkServiceMessage.ConnectionFailed;
import org.pragmatica.consensus.net.NetworkServiceMessage.DisconnectNode;
import org.pragmatica.consensus.net.NetworkServiceMessage.ListConnectedNodes;
import org.pragmatica.consensus.net.NetworkServiceMessage.OfflineFramesExpired;
import org.pragmatica.consensus.net.NetworkServiceMessage.Send;
import org.pragmatica.consensus.net.quic.QuicClusterNetwork;
import org.pragmatica.consensus.net.quic.QuicTlsProvider;
import org.pragmatica.consensus.rabia.ConsensusMetrics;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.consensus.rabia.RabiaEngine;
import org.pragmatica.consensus.rabia.RabiaPersistence;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.BatchCommitted;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.NewBatch;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SyncRequest;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.RoundRequest;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SyncRejected;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.ReconfigurationRequest;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.GenesisAnnouncement;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SnapshotReq;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SnapshotResp;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SyncMetaReq;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SyncMetaResp;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.VoterHeartbeat;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Decision;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Propose;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.SyncResponse;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.VoteRound1;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.VoteRound2;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.consensus.topology.TransportObservation;
import org.pragmatica.consensus.topology.TransportObservation.PeerDisconnected;
import org.pragmatica.consensus.topology.TransportObservation.PeerJoined;
import org.pragmatica.consensus.topology.TransportObservation.PeerObservedFaulty;
import org.pragmatica.consensus.topology.TransportObservation.PeerReconnected;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn0;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Tuple.Tuple2;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.Message;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.messaging.MessageRouter.DelegateRouter;
import org.pragmatica.messaging.MessageRouter.Entry;
import org.pragmatica.messaging.MessageRouter.Entry.SealedBuilder;
import org.pragmatica.messaging.MessageRouter.ImmutableRouter;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import io.netty.handler.codec.quic.QuicSslContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.messaging.MessageRouter.Entry.route;


public interface RabiaNode<C extends Command> extends ClusterNode<C> {
    Logger log = LoggerFactory.getLogger(RabiaNode.class);
    ClusterNetwork network();
    LeaderManager leaderManager();
    /// Check if the consensus engine is active and ready for commands.
    boolean isActive();

    /// True once this node's consensus engine was asked to stop (the D1-react engine-alive gate, KVStore dispatcher
    /// design §3.5 R5). Default false for implementations without a Rabia engine.
    default boolean isEngineStopRequested() {
        return false;
    }

    /// Check if the consensus engine is still draining the consensus log — i.e. its
    /// locally-applied frontier trails the cluster's observed committed frontier. True for a
    /// freshly-elected replacement leader whose Rabia log has not yet caught up (distinct from
    /// [#isActive], which only reports protocol participation). Used by the leader-pinned
    /// task-group owner resolver (#329) to withhold ownership from a lagging leader so
    /// synchronous leader-local commits do not stall and 503. Default false for implementations
    /// without a Rabia engine.
    default boolean isPendingCatchUp() {
        return false;
    }

    /// Authorize a gated consensus engine to start participating.
    /// Only meaningful for non-seed nodes with activation gating enabled.
    @Contract
    void authorizeActivation();

    /// Authorize a gated consensus engine to enter observer mode.
    /// The node will receive and apply committed Decisions but won't propose or vote.
    @Contract
    void authorizeObservation();

    /// Check if the consensus engine is in observer mode.
    boolean isObserving();

    /// Wave-1 §6.4 detect-only boot future-history listener pass-through
    /// (cluster-topology-overhaul spec): installs the listener on the wrapped
    /// [RabiaEngine] (`RabiaEngine#onBootFutureHistory`), invoked with
    /// `(persistedPhaseValue, clusterReportedPhaseValue)` when the node's persisted
    /// Rabia phase exceeds what the joined cluster reports at first sync restore.
    /// Diagnostic-only; default no-op for implementations without a Rabia engine.
    @Contract
    default void onBootFutureHistory(BiConsumer<Long, Long> listener) {}

    /// Post-restore listener pass-through: installs the listener on the wrapped [RabiaEngine]
    /// (`RabiaEngine#onStateRestored`), invoked after every successful sync restore once the
    /// restored state has been applied and is queryable. Late-joiner seam for state derived
    /// from KV notifications (e.g. the cluster gossip-key rotation): a node that syncs after
    /// the originating `ValuePut` must re-read it from the restored store. Restore can run
    /// more than once per process, so listeners must be idempotent. Default no-op for
    /// implementations without a Rabia engine.
    @Contract
    default void onStateRestored(Runnable listener) {}

    /// Operator-warning pass-through (#1654): binds the wrapped [RabiaEngine]'s operator warnings
    /// (`RabiaEngine#useOperatorWarningSink`) to the node's event log. Default no-op for implementations
    /// without a Rabia engine.
    @Contract
    default void useOperatorWarningSink(OperatorWarningSink sink) {}

    /// Binds the remedy sentence of the genesis dead-seat warning (#1654) to a supplier read once, when the warning is raised.
    /// Default no-op for implementations without a Rabia engine.
    @Contract
    default void useGenesisSeatRemedy(Supplier<String> remedy) {}

    default Result<Unit> configurePassiveClient() {
        return ReconfigurationError.NOT_PASSIVE_CLIENT.result();
    }

    default boolean isPassiveClientReady() {
        return false;
    }

    /// Sets and clears the readiness [#isPassiveClientReady] reports (W-OBS W3); the replica readiness computation is the only caller.
    default org.pragmatica.lang.Unit setPassiveClientReady(boolean ready) {
        return org.pragmatica.lang.Unit.unit();
    }

    /// Fires the post-restore listeners ([#onStateRestored]) after a worker installed its replica snapshot (W-OBS W3).
    default org.pragmatica.lang.Unit completePassiveRestore() {
        return org.pragmatica.lang.Unit.unit();
    }

    default Result<Unit> installPassiveCoreDirectory(List<NodeId> members) {
        return ReconfigurationError.NOT_PASSIVE_CLIENT.result();
    }

    /// Installs the electorate a core reported to this passive client (#2543); refused on any other node.
    default Result<Unit> installPassiveVoters(VoterConfiguration configuration) {
        return ReconfigurationError.NOT_PASSIVE_CLIENT.result();
    }

    default java.util.Set<NodeId> verifiedVoterHistoryIds() {
        return Set.of();
    }

    default Result<Unit> initializeVoters(VoterConfiguration configuration) {
        return ReconfigurationError.AUTHORITY_PERSISTENCE_UNSUPPORTED.result();
    }

    /// Genesis wait-and-retry: withdraw the provisional roster until [#initializeVoters] supplies the
    /// complete one. Default refusal for implementations without a Rabia engine.
    default Result<Unit> deferGenesis() {
        return ReconfigurationError.BOOTSTRAP_ALREADY_STARTED.result();
    }

    default boolean isGenesisPending() {
        return false;
    }

    /// Genesis by view agreement: defer genesis and run agreement rounds over the cores `discovered`
    /// reports, or over `fixedView` (`cluster.genesis_voters`) when set. Default refusal for
    /// implementations without a Rabia engine.
    default Result<Unit> deferGenesis(Supplier<Set<NodeId>> discovered,
                                      int configuredCount,
                                      Option<ClusterConfig> fixedView,
                                      Set<NodeId> configuredCores) {
        return ReconfigurationError.BOOTSTRAP_ALREADY_STARTED.result();
    }

    default Option<VoterConfiguration> retirementSafeVoters() {
        return Option.none();
    }

    default Option<VoterConfiguration> genesisVoters() {
        return Option.none();
    }

    default org.pragmatica.consensus.rabia.VoterReconfigurationStatus voterReconfigurationStatus() {
        return org.pragmatica.consensus.rabia.VoterReconfigurationStatus.unavailable();
    }

    /// Why this node's own persisted consensus history could not be restored, while that keeps it from
    /// activating (#1468). Empty for a node that restored, never needed to, or whose engine is a test double.
    default Option<org.pragmatica.lang.Cause> ownRestoreFailure() {
        return Option.none();
    }

    /// Why the re-persist of a restored or adopted state failed, while that keeps the node from activating (#1516).
    /// Empty for a node whose restore was persisted, never needed to, or whose engine is a test double.
    default Option<org.pragmatica.lang.Cause> restoredStateSaveFailure() {
        return Option.none();
    }

    default Option<VoterConfiguration> voterConfiguration() {
        return Option.none();
    }

    /// Test seam (#1654 Ember): genesis members whose last two reports this pending node holds as consecutive rounds of its own view.
    /// Read-only diagnostic for tests: it is not a consensus decision input and nothing in the protocol reads it.
    /// Empty for a node that never ran a genesis agreement or whose engine is a test double. After genesis is installed the snapshot stays
    /// frozen at its last value: it does not turn empty.
    default Set<NodeId> genesisStableReporters() {
        return Set.of();
    }

    default org.pragmatica.lang.Unit onVoterConfiguration(Consumer<VoterConfiguration> listener) {
        return org.pragmatica.lang.Unit.unit();
    }

    /// #1533 — install the check every batch this node submits must pass before entering consensus. Default
    /// no-op for implementations without a Rabia engine.
    default Unit installSubmitGuard(Function<List<C>, Result<Unit>> guard) {
        return Unit.unit();
    }

    default Promise<Unit> reconfigure(ClusterConfig configuration) {
        return ReconfigurationError.AUTHORITY_PERSISTENCE_UNSUPPORTED.promise();
    }

    /// Get the route entries for RabiaNode's internal components.
    /// These should be combined with other entries when building the final router.
    List<Entry<?>> routeEntries();

    /// Phase 2 PR-B (cluster-convergence-reconciler) — leader-side `SyncHoldRegistry`
    /// tracking peers currently consuming a KV-sync snapshot. Phase 4's `LifecycleReconciler`
    /// consults this via `Supplier<Set<NodeId>>` (`registry::activeHolds`) to skip
    /// force-decommission for busy syncing nodes. Default returns an empty registry for
    /// legacy nodes constructed without convergence-reconciler wiring.
    default SyncHoldRegistry syncHoldRegistry() {
        return SyncHoldRegistry.syncHoldRegistry();
    }

    /// Creates a RabiaNode with full QUIC transport configuration.
    /// Requires explicit TLS config — QUIC has no plaintext mode.
    ///
    /// @param config                     Node configuration
    /// @param delegateRouter             DelegateRouter for message routing
    /// @param stateMachine               State machine for consensus
    /// @param serializer                 Message serializer
    /// @param deserializer               Message deserializer
    /// @param metrics                    Consensus metrics collector
    /// @param useConsensusLeaderElection Whether to use consensus-based leader election
    /// @param persistence                Persistence implementation for consensus state
    /// @param tlsConfig                  TLS configuration for QUIC cluster transport (required — no plaintext mode)
    /// @return Result containing RabiaNode instance, or failure if topology/TLS creation fails
    static <C extends Command> Result<RabiaNode<C>> rabiaNode(NodeConfig config,
                                                              DelegateRouter delegateRouter,
                                                              StateMachine<C> stateMachine,
                                                              Serializer serializer,
                                                              Deserializer deserializer,
                                                              ConsensusMetrics metrics,
                                                              boolean useConsensusLeaderElection,
                                                              RabiaPersistence<C> persistence,
                                                              TlsConfig tlsConfig) {
        return rabiaNode(config,
                         delegateRouter,
                         stateMachine,
                         serializer,
                         deserializer,
                         metrics,
                         useConsensusLeaderElection,
                         persistence,
                         tlsConfig,
                         () -> 0L,
                         TopologyObserver.NEVER_DECOMMISSIONED);
    }

    /// Overload that accepts a `rabiaTermSupplier` plumbed into the [`LeaderManager`] so
    /// [`LeaderManager#currentLeaderEpoch`] returns the live cluster-side term. Legacy
    /// callers without a KV-backed lifecycle predicate use this overload.
    static <C extends Command> Result<RabiaNode<C>> rabiaNode(NodeConfig config,
                                                              DelegateRouter delegateRouter,
                                                              StateMachine<C> stateMachine,
                                                              Serializer serializer,
                                                              Deserializer deserializer,
                                                              ConsensusMetrics metrics,
                                                              boolean useConsensusLeaderElection,
                                                              RabiaPersistence<C> persistence,
                                                              TlsConfig tlsConfig,
                                                              Supplier<Long> rabiaTermSupplier) {
        return rabiaNode(config,
                         delegateRouter,
                         stateMachine,
                         serializer,
                         deserializer,
                         metrics,
                         useConsensusLeaderElection,
                         persistence,
                         tlsConfig,
                         rabiaTermSupplier,
                         TopologyObserver.NEVER_DECOMMISSIONED);
    }

    /// Production overload: accepts an `isDecommissioned` predicate that consults the
    /// local KV-Store for `NodeLifecycleValue` atoms in DECOMMISSIONED state. The
    /// predicate is forwarded to [`TopologyObserver`] as the cross-restart persisted-tombstone
    /// hook: it covers nodes the cluster has durably retired across a process restart, which
    /// the in-memory membership state cannot (Wave 7 retired the observer's inert in-memory
    /// tombstone set; same-session resurrect protection lives in the aether FSM incarnation fence).
    static <C extends Command> Result<RabiaNode<C>> rabiaNode(NodeConfig config,
                                                              DelegateRouter delegateRouter,
                                                              StateMachine<C> stateMachine,
                                                              Serializer serializer,
                                                              Deserializer deserializer,
                                                              ConsensusMetrics metrics,
                                                              boolean useConsensusLeaderElection,
                                                              RabiaPersistence<C> persistence,
                                                              TlsConfig tlsConfig,
                                                              Supplier<Long> rabiaTermSupplier,
                                                              Predicate<NodeId> isDecommissioned) {
        return rabiaNode(config,
                         delegateRouter,
                         stateMachine,
                         serializer,
                         deserializer,
                         metrics,
                         useConsensusLeaderElection,
                         persistence,
                         tlsConfig,
                         rabiaTermSupplier,
                         isDecommissioned,
                         Option::none,
                         GenerationSnapshotSource.noop(),
                         () -> HlcTimestamp.ZERO);
    }

    /// Full-arity overload accepting a `currentLeaderFromKvSupplier` — pull-side complement
    /// to the push-based `KVStoreNotification.ValuePut<LeaderKey>` listener. Production wiring
    /// (Aether's `AetherNode`) plumbs `LeaderKey` read as the committed `LeaderCommitted(leader, viewSequence)`
    /// so the leader-election FSM can adopt the cluster-committed leader on entry to
    /// `Electing` / `ReElecting`, even when the rejoining node missed the notification path.
    ///
    /// Also accepts a `snapshotSource` and `hlcSupplier` that are forwarded to
    /// [`TopologyObserver`] so `MembershipDecision` emissions carry real HLC timestamps
    /// and are backed by the KV-Store generation snapshot rather than the legacy defaults.
    static <C extends Command> Result<RabiaNode<C>> rabiaNode(NodeConfig config,
                                                              DelegateRouter delegateRouter,
                                                              StateMachine<C> stateMachine,
                                                              Serializer serializer,
                                                              Deserializer deserializer,
                                                              ConsensusMetrics metrics,
                                                              boolean useConsensusLeaderElection,
                                                              RabiaPersistence<C> persistence,
                                                              TlsConfig tlsConfig,
                                                              Supplier<Long> rabiaTermSupplier,
                                                              Predicate<NodeId> isDecommissioned,
                                                              Supplier<Option<LeaderCommitted>> currentLeaderFromKvSupplier,
                                                              GenerationSnapshotSource snapshotSource,
                                                              Supplier<HlcTimestamp> hlcSupplier) {
        return rabiaNode(config,
                         delegateRouter,
                         stateMachine,
                         serializer,
                         deserializer,
                         metrics,
                         useConsensusLeaderElection,
                         persistence,
                         tlsConfig,
                         rabiaTermSupplier,
                         isDecommissioned,
                         currentLeaderFromKvSupplier,
                         snapshotSource,
                         hlcSupplier,
                         SyncHoldRegistry.syncHoldRegistry(),
                         SyncHoldConfig.defaults(),
                         () -> {});
    }

    /// Phase 2 PR-B overload accepting:
    /// - `syncHoldRegistry` — leader-side tracker of peers currently consuming a KV-sync
    ///   snapshot (Phase 4 reconciler consults `registry.activeHolds()`).
    /// - `syncHoldConfig` — configures the hold-duration formula `clamp(bytes/bps, min, max)`.
    /// - `onSyncResponseReceived` — invoked on the JOINING node when a `KVSyncResponse` lands;
    ///   typically wired to `() -> readinessTracker.markReady(self)`. Default in the legacy
    ///   overload is a no-op so embeddings that pre-date the convergence-reconciler keep working.
    static <C extends Command> Result<RabiaNode<C>> rabiaNode(NodeConfig config,
                                                              DelegateRouter delegateRouter,
                                                              StateMachine<C> stateMachine,
                                                              Serializer serializer,
                                                              Deserializer deserializer,
                                                              ConsensusMetrics metrics,
                                                              boolean useConsensusLeaderElection,
                                                              RabiaPersistence<C> persistence,
                                                              TlsConfig tlsConfig,
                                                              Supplier<Long> rabiaTermSupplier,
                                                              Predicate<NodeId> isDecommissioned,
                                                              Supplier<Option<LeaderCommitted>> currentLeaderFromKvSupplier,
                                                              GenerationSnapshotSource snapshotSource,
                                                              Supplier<HlcTimestamp> hlcSupplier,
                                                              SyncHoldRegistry syncHoldRegistry,
                                                              SyncHoldConfig syncHoldConfig,
                                                              Runnable onSyncResponseReceived) {
        return rabiaNode(config,
                         delegateRouter,
                         stateMachine,
                         serializer,
                         deserializer,
                         metrics,
                         useConsensusLeaderElection,
                         persistence,
                         tlsConfig,
                         rabiaTermSupplier,
                         isDecommissioned,
                         currentLeaderFromKvSupplier,
                         LeaderElectionDefaults.DEFAULT_LEADER_PING_FRESH_FN,
                         snapshotSource,
                         hlcSupplier,
                         syncHoldRegistry,
                         syncHoldConfig,
                         onSyncResponseReceived);
    }

    /// Overload adding the leader-acting lease predicate (`leaderPingFreshFn`) — a node in
    /// `Led(X)` (X != self) re-elects when X's leader-stamped `ClusterSync` ping goes silent for
    /// the silence threshold. Production wiring (Aether's `AetherNode`) backs it with
    /// `ClusterSyncCollector::hasAuthoritativeReadiness` via a deferred holder (the collector is
    /// built after this node). Callers that don't wire a freshness signal stay on the prior
    /// overload (lease-neutral default).
    static <C extends Command> Result<RabiaNode<C>> rabiaNode(NodeConfig config,
                                                              DelegateRouter delegateRouter,
                                                              StateMachine<C> stateMachine,
                                                              Serializer serializer,
                                                              Deserializer deserializer,
                                                              ConsensusMetrics metrics,
                                                              boolean useConsensusLeaderElection,
                                                              RabiaPersistence<C> persistence,
                                                              TlsConfig tlsConfig,
                                                              Supplier<Long> rabiaTermSupplier,
                                                              Predicate<NodeId> isDecommissioned,
                                                              Supplier<Option<LeaderCommitted>> currentLeaderFromKvSupplier,
                                                              Predicate<NodeId> leaderPingFreshFn,
                                                              GenerationSnapshotSource snapshotSource,
                                                              Supplier<HlcTimestamp> hlcSupplier,
                                                              SyncHoldRegistry syncHoldRegistry,
                                                              SyncHoldConfig syncHoldConfig,
                                                              Runnable onSyncResponseReceived) {
        // Dedicated single-subscriber channel carrying the quorum established/lost
        // ClusterStateNotification edge from TopologyObserver to RabiaEngine ONLY. Its delegate
        // is wired AFTER `consensus` exists (in assembleNode) — TopologyObserver is built here,
        // before `consensus`, so it must receive a DelegateRouter whose delegate is replaced once
        // the single-route table { ClusterStateNotification -> consensus::clusterState } is known.
        var quorumPresenceRouter = DelegateRouter.delegate();

        return Result.all(TopologyObserver.topologyObserver(config.topology(),
                                                            delegateRouter,
                                                            snapshotSource,
                                                            isDecommissioned,
                                                            quorumPresenceRouter),
                          QuicTlsProvider.serverContext(tlsConfig),
                          QuicTlsProvider.clientContext(tlsConfig))
                     .map((topologyManager, serverSsl, clientSsl) -> assembleNode(config,
                                                                                  delegateRouter,
                                                                                  quorumPresenceRouter,
                                                                                  stateMachine,
                                                                                  serializer,
                                                                                  deserializer,
                                                                                  metrics,
                                                                                  topologyManager,
                                                                                  serverSsl,
                                                                                  clientSsl,
                                                                                  useConsensusLeaderElection,
                                                                                  persistence,
                                                                                  rabiaTermSupplier,
                                                                                  currentLeaderFromKvSupplier,
                                                                                  leaderPingFreshFn,
                                                                                  syncHoldRegistry,
                                                                                  syncHoldConfig,
                                                                                  onSyncResponseReceived));
    }

    @SuppressWarnings("unchecked")
    private static <C extends Command> RabiaNode<C> assembleNode(NodeConfig config,
                                                                 DelegateRouter delegateRouter,
                                                                 DelegateRouter quorumPresenceRouter,
                                                                 StateMachine<C> stateMachine,
                                                                 Serializer serializer,
                                                                 Deserializer deserializer,
                                                                 ConsensusMetrics metrics,
                                                                 TopologyObserver topologyManager,
                                                                 QuicSslContext serverSsl,
                                                                 QuicSslContext clientSsl,
                                                                 boolean useConsensusLeaderElection,
                                                                 RabiaPersistence<C> persistence,
                                                                 Supplier<Long> rabiaTermSupplier,
                                                                 Supplier<Option<LeaderCommitted>> currentLeaderFromKvSupplier,
                                                                 Predicate<NodeId> leaderPingFreshFn,
                                                                 SyncHoldRegistry syncHoldRegistry,
                                                                 SyncHoldConfig syncHoldConfig,
                                                                 Runnable onSyncResponseReceived) {
        var network = new QuicClusterNetwork(topologyManager,
                                             serializer,
                                             deserializer,
                                             delegateRouter,
                                             serverSsl,
                                             clientSsl);
        var activationGated = config.activationGated();
        var consensusBridge = org.pragmatica.consensus.rabia.ConsensusBridge.consensusBridge(delegateRouter);
        var consensus = new RabiaEngine<>(topologyManager,
                                          network,
                                          stateMachine,
                                          config.protocol(),
                                          metrics,
                                          activationGated,
                                          persistence,
                                          RabiaEngine.DEFAULT_PHASE_STALL_CHECK,
                                          consensusBridge);

        consensus.preSyncCheck(joinGuard(topologyManager,
                                         network,
                                         config.joinGenerationWait(),
                                         config.agreeingLabels(),
                                         consensus::raiseJoinQuorumIncomplete,
                                         consensus::raiseJoinQuorumComplete,
                                         consensus::isStopRequested));
        network.setProposalRelayMembership(id -> consensus.voterConfiguration()
                                                          .map(voters -> voters.contains(id))
                                                          .or(false));
        // Wire the dedicated quorum-presence channel: TopologyObserver delivers the quorum
        // established/lost ClusterStateNotification edge to RabiaEngine ONLY, via this private
        // single-subscriber router (NOT the shared bus). Built here because `consensus` only
        // now exists. A one-entry table cannot have a duplicate-route conflict, but the Result
        // is handled (not swallowed) per the codebase idiom — a validation failure is logged.
        buildAndWireRouter(quorumPresenceRouter, List.of(route(ClusterStateNotification.class, consensus::clusterState))).onFailure(cause -> log.error("Failed to wire quorum-presence channel: {}",
                                                                                                                                                       cause));
        // Create leader manager - for consensus mode, we wire the proposal handler
        // Extract expected cluster members for deterministic leader selection
        var expectedCluster = config.topology().coreNodes().stream().map(info -> info.id()).toList();
        LeaderManager leaderManager;

        if (useConsensusLeaderElection) {
            // Consensus-based leader election: submit proposals through consensus.
            // `consensus::isActive` is the push-side SSOT for "consensus engine is ready" — the
            // FSM consults it on entry to `QuorumWaiting` to decide whether to immediately
            // advance to electing.
            // `currentLeaderFromKvSupplier` is the pull-side SSOT for "cluster has elected a
            // leader" — the FSM consults it on entry to `Electing` / `ReElecting` (and on each
            // election tick) to short-circuit to `Led(leader)` whenever the local KV-Store
            // already records a committed leader. Closes the gap where the
            // `KVStoreNotification.ValuePut<LeaderKey>` push notification didn't fire (e.g.
            // snapshot-restored state didn't include LeaderKey, or listener wired late).
            LeaderManager.LeaderProposalHandler proposalHandler = (candidate, viewSequence) -> submitLeaderProposal(consensus,
                                                                                                                    candidate,
                                                                                                                    viewSequence,
                                                                                                                    DEFAULT_PROPOSAL_TIMEOUT);

            leaderManager = LeaderManager.leaderManager(config.topology().self(),
                                                        delegateRouter,
                                                        proposalHandler,
                                                        expectedCluster,
                                                        rabiaTermSupplier,
                                                        consensus::isActive,
                                                        currentLeaderFromKvSupplier,
                                                        leaderPingFreshFn);
        } else {
            // Local election mode: backward compatible
            leaderManager = LeaderManager.leaderManager(config.topology().self(),
                                                        delegateRouter);
        }

        consensus.onVoterConfiguration(leaderManager::installVoterConfiguration);
        // #1803: a node that joined a running cluster waits for its KV state to catch up before electing, so it
        // cannot depose a live leader it has not yet read. "Joined" means it adopted an already-formed electorate
        // (a genesis latecomer counts); a node that forms genesis itself or restarts from its own state does not.
        leaderManager.installKvSyncProgress(() -> consensus.joinedFormedElectorate() && consensus.isPendingCatchUp());
        // #1748: a follower that loses its leader asks the electorate before electing; consensus mode only, since
        // local election has no network to ask over.
        if (useConsensusLeaderElection) {
            leaderManager.enableLeaderPreVote();
            // #3047: a node SWIM removed while its transport link stayed up returns via the transport's own view.
            leaderManager.installTransportView(network::sequencedView);
        }
        // Collect sealed hierarchy entries
        var networkMsgRoutes = SealedBuilder.from(NetworkMessage.class).route(route(DiscoverNodes.class,
                                                                                    topologyManager::handleDiscoverNodes),
                                                                              route(DiscoveredNodes.class,
                                                                                    topologyManager::handleDiscoveredNodes),
                                                                              route(Hello.class,
                                                                                    _ -> {}),
        // HelloRefused answers a refused handshake on the CONTROL stream and is consumed by the
        // dialer's Hello handler, never routed; the route satisfies sealed-hierarchy completeness.
                                                                              route(NetworkMessage.HelloRefused.class,
                                                                                    _ -> {}),
        // Transport-internal liveness beacon (Wave 5): swallowed by the
        // QuicClusterNetwork inbound funnel BEFORE routing (it only refreshes
        // the per-peer receipt clock). This route exists solely to satisfy
        // sealed-hierarchy startup completeness — it must never receive traffic.
                                                                              route(KeepAlive.class,
                                                                                    _ -> {}),
                                                                              route(KVSyncRequest.class,
                                                                                    request -> handleKVSyncRequest(stateMachine,
                                                                                                                   delegateRouter,
                                                                                                                   config,
                                                                                                                   request,
                                                                                                                   syncHoldRegistry,
                                                                                                                   syncHoldConfig)),
                                                                              route(KVSyncResponse.class,
                                                                                    _ -> onSyncResponseReceived.run()),
                                                                              route(LeaderPreVoteRequest.class,
                                                                                    leaderManager::leaderPreVoteRequest),
                                                                              route(LeaderPreVoteResponse.class,
                                                                                    leaderManager::leaderPreVoteResponse));
        var networkServiceRoutes = SealedBuilder.from(NetworkServiceMessage.class).route(route(ConnectedNodesList.class,
                                                                                               topologyManager::reconcile),
                                                                                         route(ConnectNode.class,
                                                                                               network::connect),
                                                                                         route(DisconnectNode.class,
                                                                                               network::disconnect),
                                                                                         route(ListConnectedNodes.class,
                                                                                               network::listNodes),
        // R5: transport never mutates topology projection. ConnectionFailed/Established
        // are forwarded to SWIM via QuicClusterNetwork's peer-state listener
        // (MembershipAssembly.attachQuicPeerStateListener -> swimDetector.recordTransportHint).
        // The router routes are retained only to satisfy sealed-hierarchy coverage.
                                                                                         route(ConnectionFailed.class,
                                                                                               _ -> {}),
        // #1996: a dropped-frame notification is an operator event, delivered by the node's own route to its event
        // aggregator; here the route only satisfies sealed-hierarchy coverage.
                                                                                         route(OfflineFramesExpired.class,
                                                                                               _ -> {}),
                                                                                         route(ConnectionEstablished.class,
                                                                                               _ -> {}),
                                                                                         route(Send.class,
                                                                                               network::handleSend),
                                                                                         route(Broadcast.class,
                                                                                               network::handleBroadcast));
        // Audit item 5 (cluster-topology-overhaul §Wave 8.5) — NAMED DEFERRAL: leader election
        // stays fed from raw TransportObservation rather than the MembershipDecision delta
        // stream. The MembershipDecision TYPE lives in the consensus module, but its only
        // producer (aether-deployment's MembershipDeltaProjector) lives a layer above — rewiring
        // here would make this module's election liveness depend on an upper-layer feed that
        // does not exist for non-Aether users of integrations/cluster, and would couple
        // election-after-leader-kill latency to membership-decision convergence. The
        // minority-flap WRITE path that rewiring targeted is closed at the applier instead:
        // H4 fences LeaderKey writes by viewSequence (KVStore.handlePut + LeaderValue).
        var transportObservationRoutes = SealedBuilder.from(TransportObservation.class).route(route(PeerJoined.class,
                                                                                                    leaderManager::peerJoined),
                                                                                              route(PeerDisconnected.class,
                                                                                                    leaderManager::peerDisconnected),
                                                                                              route(PeerObservedFaulty.class,
                                                                                                    leaderManager::peerObservedFaulty),
                                                                                              route(PeerReconnected.class,
                                                                                                    leaderManager::peerReconnected));
        var syncRoutes = SealedBuilder.from(Synchronous.class).route(route(Propose.class, consensus::processPropose),
                                                                     route(VoteRound1.class,
                                                                           consensus::processVoteRound1),
                                                                     route(VoteRound2.class,
                                                                           consensus::processVoteRound2),
                                                                     route(Decision.class, consensus::processDecision),
                                                                     route(SyncResponse.class,
                                                                           (SyncResponse r) -> consensus.processSyncResponse(r)));
        var asyncRoutes = SealedBuilder.from(Asynchronous.class).route(route(SyncRejected.class,
                                                                             consensus::handleSyncRejected),
                                                                       route(RoundRequest.class,
                                                                             consensus::handleRoundRequest),
                                                                       route(ReconfigurationRequest.class,
                                                                             consensus::reconfigurationRequest),
                                                                       route(GenesisAnnouncement.class,
                                                                             consensus::genesisAnnouncement),
                                                                       route(SyncRequest.class,
                                                                             consensus::handleSyncRequest),
                                                                       route(NewBatch.class,
                                                                             (NewBatch b) -> consensus.handleNewBatch(b)),
                                                                       route(BatchCommitted.class,
                                                                             consensus::handleBatchCommitted),
                                                                       route(VoterHeartbeat.class,
                                                                             RabiaNode::dropUnconsumedW1Record),
                                                                       route(SyncMetaReq.class,
                                                                             RabiaNode::dropUnconsumedW1Record),
                                                                       route(SyncMetaResp.class,
                                                                             RabiaNode::dropUnconsumedW1Record),
                                                                       route(SnapshotReq.class,
                                                                             RabiaNode::dropUnconsumedW1Record),
                                                                       route(SnapshotResp.class,
                                                                             RabiaNode::dropUnconsumedW1Record));
        // Collect all entries
        var allEntries = new ArrayList<Entry<?>>();

        allEntries.add(networkMsgRoutes);
        allEntries.add(networkServiceRoutes);
        allEntries.add(transportObservationRoutes);
        allEntries.add(syncRoutes);
        allEntries.add(asyncRoutes);
        // Quorum-signal flow is now strictly unidirectional:
        //   TopologyObserver --(private quorumPresenceRouter)--> RabiaEngine
        //   RabiaEngine --> ConsensusBridge --(shared bus ClusterStateNotification)--> consumers.
        // RabiaEngine is NO LONGER on the shared-bus ClusterStateNotification route — it receives
        // its established/lost activation trigger via the private quorumPresenceRouter wired above.
        // LeaderManager stays on the shared bus and receives ConsensusBridge's ACTIVE there. The
        // old "consensus must activate before LeaderManager emits LeaderChange" ordering invariant
        // is now structurally guaranteed by that chain (TopologyObserver -> Rabia -> ConsensusBridge
        // -> LeaderManager), not by route-registration order.
        allEntries.add(route(ClusterStateNotification.class, leaderManager::watchClusterState));
        // NOTE: Leader election commit handling (ValuePut<LeaderKey, LeaderValue> -> onLeaderCommitted)
        // is done by AetherNode.handleLeaderCommit(), not here. RabiaNode only provides the consensus
        // infrastructure; the application layer (AetherNode) wires the leader commit notifications.
        record rabiaNode <C extends Command>(NodeConfig config,
                                             StateMachine<C> stateMachine,
                                             ClusterNetwork network,
                                             TopologyManager topologyManager,
                                             RabiaEngine<C> consensus,
                                             LeaderManager leaderManager,
                                             List<Entry<?>> routeEntries,
                                             SyncHoldRegistry syncHoldRegistry) implements RabiaNode<C> {
            @Override
            public NodeId self() {
                return config().topology()
                             .self();
            }

            @Override
            public Promise<Unit> start() {
                return RabiaNodeLifecycle.start(network()::start, topologyManager()::start, consensus()::start);
            }

            @Override
            public Promise<Unit> stop() {
                leaderManager().stop();

                return RabiaNodeLifecycle.stop(consensus()::stop, topologyManager()::stop, network()::stop);
            }

            @Override
            public boolean isActive() {
                return consensus().isActive();
            }

            @Override
            public boolean isEngineStopRequested() {
                return consensus().isStopRequested();
            }

            @Override
            public boolean isPendingCatchUp() {
                return consensus().isPendingCatchUp();
            }

            @Override
            @Contract
            public void authorizeActivation() {
                consensus().authorizeActivation();
            }

            @Override
            @Contract
            public void authorizeObservation() {
                consensus().authorizeObservation();
            }

            @Override
            public boolean isObserving() {
                return consensus().isObserving();
            }

            @Override
            @Contract
            public void onBootFutureHistory(BiConsumer<Long, Long> listener) {
                consensus().onBootFutureHistory(listener);
            }

            @Override
            @Contract
            public void onStateRestored(Runnable listener) {
                consensus().onStateRestored(listener);
            }

            @Override
            @Contract
            public void useOperatorWarningSink(OperatorWarningSink sink) {
                consensus().useOperatorWarningSink(sink);
            }

            @Override
            @Contract
            public void useGenesisSeatRemedy(Supplier<String> remedy) {
                consensus().useGenesisSeatRemedy(remedy);
            }

            @Override
            public Result<Unit> configurePassiveClient() {
                return consensus().configurePassiveClient();
            }

            @Override
            public boolean isPassiveClientReady() {
                return consensus().isPassiveClientReady();
            }

            @Override
            public org.pragmatica.lang.Unit setPassiveClientReady(boolean ready) {
                return consensus().setPassiveClientReady(ready);
            }

            @Override
            public org.pragmatica.lang.Unit completePassiveRestore() {
                return consensus().completePassiveRestore();
            }

            @Override
            public Result<Unit> installPassiveCoreDirectory(List<NodeId> members) {
                return consensus().installPassiveCoreDirectory(members, leaderManager()::installPassiveCoreDirectory);
            }

            @Override
            public Result<Unit> installPassiveVoters(VoterConfiguration configuration) {
                return consensus().installPassiveVoters(configuration);
            }

            @Override
            public java.util.Set<NodeId> verifiedVoterHistoryIds() {
                return consensus().verifiedVoterHistoryIds();
            }

            @Override
            public Result<Unit> initializeVoters(VoterConfiguration configuration) {
                return consensus().initializeVoters(configuration);
            }

            @Override
            public Result<Unit> deferGenesis() {
                return consensus().deferGenesis();
            }

            @Override
            public boolean isGenesisPending() {
                return consensus().isGenesisPending();
            }

            @Override
            public Result<Unit> deferGenesis(Supplier<Set<NodeId>> discovered,
                                             int configuredCount,
                                             Option<ClusterConfig> fixedView,
                                             Set<NodeId> configuredCores) {
                return consensus().deferGenesis(discovered, configuredCount, fixedView, configuredCores);
            }

            @Override
            public Option<VoterConfiguration> retirementSafeVoters() {
                return consensus().retirementSafeVoters();
            }

            @Override
            public Option<VoterConfiguration> genesisVoters() {
                return consensus().genesisVoters();
            }

            @Override
            public org.pragmatica.consensus.rabia.VoterReconfigurationStatus voterReconfigurationStatus() {
                return consensus().voterReconfigurationStatus();
            }

            @Override
            public Option<org.pragmatica.lang.Cause> ownRestoreFailure() {
                return consensus().ownRestoreFailure();
            }

            @Override
            public Option<org.pragmatica.lang.Cause> restoredStateSaveFailure() {
                return consensus().restoredStateSaveFailure();
            }

            @Override
            public Option<VoterConfiguration> voterConfiguration() {
                return consensus().voterConfiguration();
            }

            @Override
            public Set<NodeId> genesisStableReporters() {
                return consensus().genesisStableReporters();
            }

            @Override
            public org.pragmatica.lang.Unit onVoterConfiguration(Consumer<VoterConfiguration> listener) {
                consensus().onVoterConfiguration(listener);

                return org.pragmatica.lang.Unit.unit();
            }

            @Override
            public Promise<Unit> reconfigure(ClusterConfig configuration) {
                return consensus().reconfigure(configuration);
            }

            @Override
            public <R> Promise<List<R>> apply(List<C> commands) {
                return consensus().apply(commands);
            }

            @Override
            public <R> Promise<List<R>> apply(CorrelationId submissionId, List<C> commands) {
                return consensus().apply(submissionId, commands);
            }

            @Override
            public Unit installSubmitGuard(Function<List<C>, Result<Unit>> guard) {
                return consensus().installSubmitGuard(guard);
            }
        }

        return new rabiaNode <>(config,
                                stateMachine,
                                network,
                                topologyManager,
                                consensus,
                                leaderManager,
                                List.copyOf(allEntries),
                                syncHoldRegistry);
    }

    /// Builds an ImmutableRouter from route entries and wires it to a DelegateRouter.
    /// Validates all sealed hierarchies and merges entries into a single routing table.
    ///
    /// @param delegateRouter Router to wire
    /// @param entries        All route entries to include
    /// @return Result containing the ImmutableRouter, or failure if validation fails
    @SuppressWarnings({"rawtypes", "unchecked"})
    static Result<MessageRouter> buildAndWireRouter(DelegateRouter delegateRouter, List<Entry<?>> entries) {
        // Validate all sealed hierarchies
        Set<Class<?>> validationErrors = new HashSet<>();

        for (var entry : entries) {
            validationErrors.addAll(entry.validate());
        }

        if (!validationErrors.isEmpty()) {
            var missing = validationErrors.stream().map(Class::getSimpleName).collect(Collectors.joining(", "));

            return new MessageRouter.InvalidMessageRouterConfiguration("Missing routes: " + missing).result();
        }
        // Collect all entries into routing table
        Map<Class, List<Consumer>> routingTable = new HashMap<>();

        for (var entry : entries) {
            entry.entries().forEach(tuple -> addToTable(routingTable, tuple));
        }
        // Create ImmutableRouter
        record immutableRouter(Map<Class, List<Consumer>> routingTable) implements ImmutableRouter {
            @Override
            @Contract
            public void route(Message message) {
                var handlers = routingTable.get(message.getClass());

                if (handlers != null) {
                    handlers.forEach(h -> dispatchLoudly(h, message));
                }
            }

            /// This override BYPASSES `MessageRouter.dispatchOne` and its try/catch + slow-handler
            /// logging, so a handler throw here previously escaped to the transport's dispatch thread
            /// with no log — the same silence class as the #492 encode swallow, one hop later.
            /// Adapter-boundary lift: log with the message class named, never let one handler's throw
            /// kill the dispatch of the rest.
            @SuppressWarnings({"rawtypes", "unchecked"})
            @Contract
            private static void dispatchLoudly(Consumer handler, Message message) {
                try {
                    handler.accept(message);
                } catch (RuntimeException e) {
                    log.error("Handler for {} threw — message dropped by this handler: {}",
                              message.getClass().getName(),
                              e.toString(),
                              e);
                }
            }
        }
        var router = new immutableRouter(Map.copyOf(routingTable));

        delegateRouter.replaceDelegate(router);

        return Result.success(router);
    }

    @SuppressWarnings({"rawtypes"})
    private static void addToTable(Map<Class, List<Consumer>> table, Tuple2 tuple) {
        table.computeIfAbsent((Class) tuple.first(), _ -> new ArrayList<>()).add((Consumer) tuple.last());
    }

    /// Rabia Wave 1 records (RG, C-RAB-RG-1) are pinned on the wire and routed here, but no engine consumes them yet: the router
    /// validates that every sealed `Asynchronous` subtype has a route, so each record lands here and is dropped loudly, never silently.
    @Contract
    private static void dropUnconsumedW1Record(Asynchronous message) {
        log.warn("Rabia W1 record {} has no consumer yet",
                 message.getClass().getSimpleName());
    }

    /// Leader-side KV-sync request handler. On arrival, computes a deadline-based hold via
    /// `SyncHoldConfig.holdMs(snapshotBytes)` and registers `request.sender()` in
    /// `syncHoldRegistry`. The Phase 4 reconciler (`activeHolds()` consumer) treats the peer
    /// as "actively syncing — do not force-decommission" while the deadline has not elapsed.
    ///
    /// Spec §5.4: the hold is cleared by either (a) deadline expiry (handled by
    /// `SyncHoldRegistry.activeHolds()` self-pruning) or (b) explicit `readyCandidate` arrival
    /// (wired in Phase 4 via `SyncHoldRegistry.clear`). The `makeSnapshot()` onFailure path
    /// also clears the hold so a failed snapshot doesn't leave a stale entry.
    private static <C extends Command> void handleKVSyncRequest(StateMachine<C> stateMachine,
                                                                DelegateRouter delegateRouter,
                                                                NodeConfig config,
                                                                KVSyncRequest request,
                                                                SyncHoldRegistry syncHoldRegistry,
                                                                SyncHoldConfig syncHoldConfig) {
        // Register hold BEFORE makeSnapshot — on large states snapshot construction itself can
        // take seconds, and the reconciler should treat the peer as protected throughout.
        // Initial deadline uses syncHoldConfig.minHold(); refined once we know snapshot size.
        var preliminaryDeadline = System.currentTimeMillis() + syncHoldConfig.minHold().millis();

        syncHoldRegistry.register(request.sender(), preliminaryDeadline);
        stateMachine.makeSnapshot()
                    .onSuccess(snapshot -> dispatchSnapshot(delegateRouter,
                                                            config,
                                                            request,
                                                            snapshot,
                                                            syncHoldRegistry,
                                                            syncHoldConfig))
                    .onFailure(cause -> clearHoldOnFailure(request, syncHoldRegistry, cause));
    }

    private static void dispatchSnapshot(DelegateRouter delegateRouter,
                                         NodeConfig config,
                                         KVSyncRequest request,
                                         byte[] snapshot,
                                         SyncHoldRegistry syncHoldRegistry,
                                         SyncHoldConfig syncHoldConfig) {
        // Refine hold deadline now that we know snapshot bytes. The peer needs at least
        // bytes/expectedSyncBps milliseconds (clamped) to ingest — extend the hold to cover.
        var refinedDeadline = System.currentTimeMillis() + syncHoldConfig.holdMs(snapshot.length);

        syncHoldRegistry.register(request.sender(), refinedDeadline);
        delegateRouter.route(new Send(request.sender(),
                                      new KVSyncResponse(config.topology().self(),
                                                         snapshot)));
    }

    private static void clearHoldOnFailure(KVSyncRequest request,
                                           SyncHoldRegistry syncHoldRegistry,
                                           org.pragmatica.lang.Cause cause) {
        syncHoldRegistry.clear(request.sender());
        log.error("Failed to create KV snapshot: {}", cause);
    }

    /// Default timeout for leader proposals. Must outlast QUIC reconcile (5s) so a
    /// proposal mid-reconnect doesn't time out before the link is rebuilt — otherwise
    /// election cascades retry-loops under chaos.
    TimeSpan DEFAULT_PROPOSAL_TIMEOUT = timeSpan(8).seconds();

    /// The pre-sync check the engine runs on a cluster ACTIVE edge: the wire-generation join guard (#2981 step 6), with no label
    /// agreement.
    static Supplier<Promise<Unit>> joinGuard(TopologyObserver topologyManager, ClusterNetwork network, TimeSpan wait) {
        return joinGuard(topologyManager, network, wait, Set.of(), _ -> Unit.unit(), Unit::unit, () -> false);
    }

    /// The pre-sync check with label agreement (#3525): also refuses on a handshaken core peer whose value of an `agreeingLabels`
    /// label differs from this node's, and passes only once a quorum of the core has handshaken. `onIncomplete` is told the
    /// peers still missing, once per wait episode, after `wait`; `onComplete` is told when an episode that did so ends with the quorum.
    /// `ended` is true once the engine that consumes the wait has stopped: the wait then cancels itself and tells neither.
    static Supplier<Promise<Unit>> joinGuard(TopologyObserver topologyManager,
                                             ClusterNetwork network,
                                             TimeSpan wait,
                                             Set<String> agreeingLabels,
                                             Fn1<Unit, Set<NodeId>> onIncomplete,
                                             Fn0<Unit> onComplete,
                                             Fn0<Boolean> ended) {
        return () -> JoinGenerationGuard.admit(joinDecisionSet(topologyManager),
                                               network::peerHelloLabels,
                                               wait,
                                               JoinGenerationGuard.ownGeneration(topologyManager.self().labels()),
                                               LabelAgreement.labelAgreement(topologyManager.self().labels(),
                                                                             agreeingLabels,
                                                                             quorumPeers(topologyManager),
                                                                             onIncomplete,
                                                                             onComplete),
                                               ended);
    }

    /// How many core peers must have handshaken for this node plus them to be a quorum of the core: this node is always a
    /// core member ([TopologyObserver.TopologyError]), so it is one of the quorum.
    static int quorumPeers(TopologyObserver topologyManager) {
        return topologyManager.coreNodes()
                              .size() / 2;
    }

    /// The wire-generation join guard decides over the core voters other than this node (#2981 step 6).
    static Set<NodeId> joinDecisionSet(TopologyObserver topologyManager) {
        var self = topologyManager.self().id();

        return topologyManager.coreNodes()
                              .stream()
                              .filter(id -> !id.equals(self))
                              .collect(Collectors.toUnmodifiableSet());
    }

    @SuppressWarnings("unchecked")
    private static <C extends Command> Promise<Unit> submitLeaderProposal(RabiaEngine<C> consensus,
                                                                          NodeId candidate,
                                                                          long viewSequence,
                                                                          TimeSpan proposalTimeout) {
        log.info("Submitting leader proposal: candidate={}, viewSequence={}", candidate, viewSequence);
        // H4 fence (cluster-topology-overhaul §Wave 8.2): the election FSM's viewSequence rides
        // the committed value. The KV applier (KVStore.handlePut) applies the write only when
        // this sequence is strictly greater than the stored one — a stale (minority-flapped)
        // election cannot overwrite the legitimate leader via last-write-wins.
        var command = new KVCommand.Put<>(LeaderKey.INSTANCE, LeaderValue.leaderValue(candidate, viewSequence));
        // Timeout for leader proposals - if consensus doesn't complete in this time, fail and retry.
        // This handles the case where other nodes are still syncing and ignoring proposals.
        return consensus.apply(List.of((C) command))
                        .timeout(proposalTimeout)
                        .mapToUnit();
    }
}
