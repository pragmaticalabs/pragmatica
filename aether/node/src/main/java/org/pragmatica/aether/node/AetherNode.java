// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Collection;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.LongSupplier;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.worker.isolation.CoreAbsenceSnapshot;
import org.pragmatica.aether.api.AlertManager;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.api.ClusterEventAggregator;
import org.pragmatica.aether.api.LogLevelRegistry;
import org.pragmatica.aether.api.ManagementServer;
import org.pragmatica.aether.api.OperationalEvent;
import org.pragmatica.aether.api.DynamicConfigManager;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.config.DynamicConfigurationProvider;
import org.pragmatica.aether.controller.ClusterController;
import org.pragmatica.aether.controller.ControlLoop;
import org.pragmatica.aether.controller.DecisionTreeController;
import org.pragmatica.aether.controller.AllInstancesFailedDetector;
import org.pragmatica.aether.controller.RollbackEvent;
import org.pragmatica.aether.controller.RollbackManager;
import org.pragmatica.aether.controller.ScalingEvent;
import org.pragmatica.aether.deployment.config.DefaultConfigChangeFeed;
import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.deployment.cluster.ClusterReplication;
import org.pragmatica.aether.deployment.cluster.BlueprintService;
import org.pragmatica.aether.deployment.cluster.ClusterDeploymentManager;
import org.pragmatica.aether.deployment.config.ConfigNotificationManager;
import org.pragmatica.aether.deployment.wiring.FsmTimers;
import org.pragmatica.aether.deployment.wiring.SliceRuntimeAdapter;
import org.pragmatica.aether.node.deployment.AdmissionSeam;
import org.pragmatica.aether.node.deployment.DeploymentWiring;
import org.pragmatica.aether.node.deployment.EffectTranslator;
import org.pragmatica.aether.node.deployment.Fsm2System;
import org.pragmatica.aether.node.deployment.MembershipInputs;
import org.pragmatica.aether.node.deployment.SeamPoller;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager;
import org.pragmatica.aether.deployment.cluster.community.CommunityLiveMembers;
import org.pragmatica.aether.deployment.cluster.community.CommunityLivenessView;
import org.pragmatica.aether.deployment.cluster.TerminationRetirement;
import org.pragmatica.aether.deployment.cluster.NodeReplacementIndex;
import org.pragmatica.aether.deployment.cluster.NodeReplacementService;
import org.pragmatica.aether.deployment.cluster.UpgradeRunService;
import org.pragmatica.aether.node.backup.BackupGenesis;
import org.pragmatica.aether.node.backup.BackupPreflight;
import org.pragmatica.aether.node.backup.BackupRestoreCoordinator;
import org.pragmatica.aether.node.backup.KvBackupService;
import org.pragmatica.aether.node.backup.RestoreGate;
import org.pragmatica.aether.node.lifecycle.NodeLifecycle;
import org.pragmatica.aether.node.prefetch.PrefetchGossipStats;
import org.pragmatica.aether.node.prefetch.StoragePrefetchChannel;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.aether.deployment.drain.InFlightRequestTracker;
import org.pragmatica.aether.deployment.membership.fsm.MemberDescriptor;
import org.pragmatica.aether.deployment.membership.fsm.MembershipDeltaProjector;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.deployment.membership.fsm.WorkerJoinDecision;
import org.pragmatica.aether.deployment.membership.fsm.WorkerLeaveDecision;
import org.pragmatica.aether.deployment.membership.ntt.DrainProcedure;
import org.pragmatica.aether.deployment.membership.ntt.LeaderReconciler;
import org.pragmatica.aether.deployment.membership.ntt.QuorumCoConfirmation;
import org.pragmatica.aether.deployment.membership.ntt.QuorumLossDetector;
import org.pragmatica.aether.deployment.membership.ntt.QuorumLossSnapshot;
import org.pragmatica.aether.deployment.membership.ntt.PresenceSampler;
import org.pragmatica.aether.deployment.membership.view.MembershipView;
import org.pragmatica.aether.deployment.schema.AetherSchemaManager;
import org.pragmatica.aether.deployment.schema.SchemaOrchestratorService;
import org.pragmatica.aether.deployment.schema.SchemaPolicy;
import org.pragmatica.aether.resource.db.DatasourceConnectionProvider;
import org.pragmatica.aether.slice.delegation.TaskGroup;
import org.pragmatica.aether.deployment.loadbalancer.LoadBalancerManager;
import org.pragmatica.aether.deployment.node.NodeDeploymentManager;
import org.pragmatica.aether.dht.HighWaterOwnerEpochGate;
import org.pragmatica.aether.endpoint.EndpointRegistry;
import org.pragmatica.aether.endpoint.TopicSubscriptionRegistry;
import org.pragmatica.aether.http.AppHttpServer;
import org.pragmatica.aether.http.HttpRouteRegistry;
import org.pragmatica.aether.http.SecurityOverrideSynchronizer;
import org.pragmatica.aether.http.forward.HttpForwardMessage;
import org.pragmatica.aether.resource.SpiResourceProvider;
import org.pragmatica.aether.resource.artifact.ArtifactStore;
import org.pragmatica.aether.resource.artifact.MavenProtocolHandler;
import org.pragmatica.aether.api.ObservabilityBaseline;
import org.pragmatica.aether.api.ObservabilityConfigRegistry;
import org.pragmatica.aether.invoke.AdaptiveSampler;
import org.pragmatica.aether.invoke.InvocationHandler;
import org.pragmatica.aether.invoke.InvocationTraceStore;
import org.pragmatica.aether.invoke.InvocationMessage;
import org.pragmatica.aether.invoke.ScheduledTaskManager;
import org.pragmatica.aether.invoke.ScheduledTaskRegistry;
import org.pragmatica.aether.invoke.ScheduledTaskStateRegistry;
import org.pragmatica.aether.invoke.SliceFailureEvent;
import org.pragmatica.aether.invoke.SliceInvoker;
import org.pragmatica.aether.metrics.ComprehensiveSnapshotCollector;
import org.pragmatica.aether.deployment.generation.BootstrapModule;
import org.pragmatica.aether.deployment.generation.PresenceGenerationSnapshotSource;
import org.pragmatica.aether.metrics.ClusterSyncCollector;
import org.pragmatica.aether.metrics.ClusterSyncPongSignalFan;
import org.pragmatica.aether.metrics.ClusterSyncScheduler;
import org.pragmatica.aether.metrics.MinuteAggregator;
import org.pragmatica.aether.slice.fence.OwnershipEpochHighWater;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.metrics.artifact.ArtifactMetricsCollector;
import org.pragmatica.aether.metrics.consensus.RabiaMetricsCollector;
import org.pragmatica.aether.metrics.deployment.DeploymentEvent;
import org.pragmatica.aether.metrics.deployment.DeploymentMetricsCollector;
import org.pragmatica.aether.metrics.deployment.DeploymentMetricsScheduler;
import org.pragmatica.aether.metrics.deployment.ReconciliationAdjustment;
import org.pragmatica.aether.metrics.eventloop.EventLoopMetricsCollector;
import org.pragmatica.aether.metrics.gc.GCMetricsCollector;
import org.pragmatica.aether.metrics.invocation.InvocationMetricsCollector;
import org.pragmatica.aether.slice.*;
import org.pragmatica.storage.EncryptionKeyring;
import org.pragmatica.storage.StorageInstance;
import org.pragmatica.aether.slice.stream.StreamNamespacesService;
import org.pragmatica.aether.stream.CommittedStreamOwnerSource;
import org.pragmatica.aether.node.projection.ProjectionNodeSupport;
import org.pragmatica.aether.node.storage.StorageIdentityLock;
import org.pragmatica.aether.node.stream.ConsensusBatchCounters;
import org.pragmatica.aether.node.stream.StreamConsumerManager;
import org.pragmatica.aether.node.stream.StreamConsumerRegistry;
import org.pragmatica.aether.stream.StreamPartitionManager;
import org.pragmatica.aether.stream.StreamReadRouter;
import org.pragmatica.aether.stream.StreamWriteRouter;
import org.pragmatica.aether.stream.consumer.ConsumerGroupCoordinator;
import org.pragmatica.aether.stream.consumer.ConsumerGroupRegistry;
import org.pragmatica.aether.stream.consumer.StreamLives;
import org.pragmatica.aether.stream.replication.ReplicaRegistry;
import org.pragmatica.aether.stream.StreamConsumerRuntime;
import org.pragmatica.aether.stream.replication.ReplicaSetController;
import org.pragmatica.aether.stream.replication.StreamPartitionOwnershipWriter;
import org.pragmatica.aether.stream.replication.ReplicationState;
import org.pragmatica.aether.stream.segment.RetentionEnforcer;
import org.pragmatica.aether.stream.segment.SegmentIndex;
import org.pragmatica.aether.stream.segment.SegmentSealer;
import org.pragmatica.aether.slice.dependency.SliceRegistry;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DrainLedgerKey;
import org.pragmatica.aether.slice.stream.KvBackedStreamRegistry;
import org.pragmatica.aether.slice.stream.StreamRegistryHolderReconciler;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamPartitionOwnershipKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionOwnershipValue;
import org.pragmatica.aether.slice.kvstore.CoalescedRounds;
import org.pragmatica.aether.slice.kvstore.ReplicaFilter;
import org.pragmatica.aether.slice.kvstore.SliceRowSource;
import org.pragmatica.aether.slice.repository.CompositeRepository;
import org.pragmatica.aether.slice.repository.Repository;
import org.pragmatica.aether.update.DeploymentManager;
import org.pragmatica.aether.worker.governor.GovernorAnnouncer;
import org.pragmatica.aether.worker.isolation.CoreAbsenceDetector;
import org.pragmatica.aether.worker.metrics.CommunityMetricsSnapshot;
import org.pragmatica.aether.worker.metrics.SpokesmanPingLoop;
import org.pragmatica.aether.worker.metrics.WorkerMetricsAggregator;
import org.pragmatica.aether.config.AlertConfig;
import org.pragmatica.aether.config.BackupConfig;
import org.pragmatica.aether.config.BuildInfo;
import org.pragmatica.aether.config.ReplicationDefaultsConfig;
import org.pragmatica.aether.config.RollbackConfig;
import org.pragmatica.aether.config.StorageConfig;
import org.pragmatica.aether.config.cluster.RollbackPolicyParser;
import org.pragmatica.cluster.metrics.DeploymentMetricsMessage;
import org.pragmatica.cluster.metrics.ClusterSyncMessage;
import org.pragmatica.consensus.net.quic.PeerConnectivityReporter;
import org.pragmatica.cluster.node.SwitchableClusterNode;
import org.pragmatica.cluster.node.WorkerNode;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.consensus.rabia.RabiaPersistence;
import org.pragmatica.cluster.state.kvstore.*;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderManager;
import org.pragmatica.consensus.leader.LeaderNotification;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaderCommitted;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.consensus.topology.ObserverResumedNotification;
import org.pragmatica.aether.metrics.NodeReportedStateHolder;
import org.pragmatica.aether.metrics.NodeReportedState;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.dht.ConsistentHashRing;
import org.pragmatica.dht.DHTClient;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.dht.DHTNode;
import org.pragmatica.dht.storage.DhtPrefixAccounting;
import org.pragmatica.dht.storage.MemoryStorageEngine;
import org.pragmatica.consensus.net.quic.QuicClusterNetwork;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.FileOps;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.aether.environment.ComputeProvider;
import org.pragmatica.aether.environment.DiscoveryProvider;
import org.pragmatica.aether.environment.EnvironmentIntegration;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.PeerInfo;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.aether.node.assembly.DrainAssembly;
import org.pragmatica.aether.node.assembly.DrainLedgerWriter;
import org.pragmatica.aether.node.assembly.SwimAssembly;
import org.pragmatica.aether.node.assembly.StorageAssembly;
import org.pragmatica.aether.node.assembly.TopologyAssembly;
import org.pragmatica.aether.node.assembly.ManagementAssembly;
import org.pragmatica.aether.node.assembly.SliceRuntimeAssembly;
import org.pragmatica.aether.node.assembly.ClusterEventsAssembly;
import org.pragmatica.aether.node.assembly.MembershipAssembly;
import org.pragmatica.aether.node.assembly.WorkerHierarchyAssembly;
import org.pragmatica.aether.node.assembly.StreamAssembly;
import org.pragmatica.aether.node.assembly.EntityAssembly;
import org.pragmatica.aether.node.assembly.DhtAssembly;
import org.pragmatica.aether.node.assembly.ClusterSyncAssembly;
import org.pragmatica.aether.node.assembly.ClusterBootstrapAssembly;
import org.pragmatica.aether.node.health.CoreSwimHealthDetector;
import org.pragmatica.aether.node.journal.TransitionJournal;
import org.pragmatica.net.tcp.Server;
import org.pragmatica.net.tcp.security.CertificateRenewalScheduler;
import org.pragmatica.swim.RotatingGossipEncryptor;
import org.pragmatica.swim.SwimHealth;
import org.pragmatica.swim.TransportObservation;
import org.pragmatica.swim.HealthSnapshot;
import org.pragmatica.messaging.Message;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVNotificationRouter;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.utility.react.ReactExecutor;
import org.pragmatica.utility.warning.OperatorWarningSink;

import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


public interface AetherNode extends ManageableNode {
    Logger LOG = LoggerFactory.getLogger(AetherNode.class);
    /// How often a node evicts idle operator-warning throttle keys (#1617 R3): once per throttle window.
    TimeSpan OPERATOR_WARNING_EVICTION_INTERVAL = TimeSpan.timeSpan(60).seconds();
    /// Read-window upper bound for `events()` on the `system:cluster-events:1.0.0` stream
    /// (B5b — replicated partition transport). The stream's actual retention `maxCount` is now
    /// config-overridable (see [ClusterEventsLimits]); this constant is the read window the
    /// aggregator requests and must stay >= that maxCount so a single fetch covers the full retained
    /// window (the B5a/#239 fix). The default retention maxCount equals this value.
    long CLUSTER_EVENTS_MAX_RETAINED = org.pragmatica.aether.api.ClusterEventAggregator.MAX_RETAINED_EVENTS;
    /// How often a node re-sends cluster events whose publish has not landed yet (#1640).
    TimeSpan CLUSTER_EVENT_REDELIVERY_INTERVAL = TimeSpan.timeSpan(1).seconds();
    /// #336 — system property carrying the absolute path of the config file this node loaded
    /// (published by [org.pragmatica.aether.Main] where it resolves `--config=`). The CTM
    /// placeholder-resolution path reads it via [#parseOwnResolvedConfig] to source the leader's own
    /// resolved overlay. Unset on the forge / test paths, which then degrade to none() gracefully.
    String CONFIG_PATH_PROPERTY = "aether.config.path";
    String VERSION = BuildInfo.version();
    /// #774: the applied-listener names, in the order the node registers them: the config change feed ahead of the deployment FSM's push.
    String CONFIG_CHANGE_FEED_LISTENER = "config-change-feed";
    String DEPLOYMENT_CONFIG_LISTENER = "deployment-config-applied";
    NodeId self();
    /// This process's live boot token: the one its pongs carry and its genesis record names.
    long bootToken();
    Promise<Unit> start();
    /// Stops the node. Succeeds with a [StopReport] once every step has settled: clean, or completed with the failures of the steps that
    /// failed (the node is stopped either way, #3565). Fails only when the stop sequence itself could not complete.
    Promise<StopReport> stop();
    KVStore<AetherKey, AetherValue> kvStore();
    SliceStore sliceStore();
    ClusterSyncCollector metricsCollector();
    DeploymentMetricsCollector deploymentMetricsCollector();
    ControlLoop controlLoop();
    SliceInvoker sliceInvoker();
    /// The node's deferred/armed recurring work (#644) — the observation seam the never-started
    /// contract test reads (a created-but-unstarted node must hold zero armed tasks). Implemented by
    /// the node record's component accessor.
    PeriodicTasks periodicTasks();
    InvocationHandler invocationHandler();
    BlueprintService blueprintService();
    /// Phase-3 design 8.3: the one place the engine-dependent hooks are bound, with the FSM2 system when the engine is FSM2.
    DeploymentWiring deploymentWiring();

    /// The engine's slice-row source, from the wiring (deployment state machine spec 1.6.1).
    @Override
    default SliceRowSource sliceRows() {
        return deploymentWiring().sliceRows();
    }

    MavenProtocolHandler mavenProtocolHandler();
    ArtifactStore artifactStore();
    TopologyManager topologyManager();
    InvocationMetricsCollector invocationMetrics();
    ClusterController controller();
    DeploymentManager deploymentManager();
    EndpointRegistry endpointRegistry();
    AlertManager alertManager();
    InvocationTraceStore traceStore();
    LogLevelRegistry logLevelRegistry();
    Option<DynamicConfigManager> dynamicConfigManager();
    AppHttpServer appHttpServer();
    HttpRouteRegistry httpRouteRegistry();
    RollbackManager rollbackManager();
    ComprehensiveSnapshotCollector snapshotCollector();
    ArtifactMetricsCollector artifactMetricsCollector();
    DeploymentMap deploymentMap();
    ClusterEventAggregator eventAggregator();
    StreamPartitionManager streamPartitionManager();
    SegmentSealer streamSegmentSealer();
    StreamReadRouter streamReadRouter();
    ConsumerGroupCoordinator consumerGroupCoordinator();
    ConsumerGroupRegistry consumerGroupRegistry();
    StreamNamespacesService streamNamespacesService();
    /// #1543 E: begin, inspect and settle node replacements (the leader drives the phases).
    NodeReplacementService nodeReplacementService();
    /// #1543 F: start, inspect, pause, resume and abort the rolling upgrade (the leader drives it, one replacement at a time).
    UpgradeRunService upgradeRunService();
    Fn1<Result<NodeId>, TaskGroup> taskGroupOwnerResolver();
    Map<String, StorageFactory.StorageSetup> storageSetups();
    /// #4216, C-D6-1.am2: the post-formation DHT encryption-marker check that [#start] launches and does not await.
    /// Pending until the check ends: it succeeds once every DHT-backed instance is admitted, and fails only with a
    /// terminal cause, a refusal (C-D6-1.am4: the owner fail-stops on it) or `DhtMarkerCheckAbandoned` after a stop.
    /// Retryable causes never resolve it.
    Promise<Unit> dhtMarkerCheck();
    Option<CertificateRenewalScheduler> certRenewalScheduler();
    int connectedNodeCount();
    Map<String, Number> transportMetrics();

    default Map<String, Long> metadataResourceMetrics() {
        return Map.of();
    }

    Set<NodeId> connectedPeerIds();
    boolean isLeader();
    boolean isReady();
    Option<NodeId> leader();
    /// The KV backup service, present only when `[backup]` is enabled. Observation seam: a test holds the backup worker with it to stand in for a flush that never resolves (#4232).
    Option<KvBackupService> kvBackupService();
    <R> Promise<List<R>> apply(List<KVCommand<AetherKey>> commands);
    int managementPort();
    long uptimeSeconds();
    List<NodeId> initialTopology();
    TopologyConfig topologyConfig();

    @Contract
    void route(Message message);

    /// Test-only fault injection: silently drop all cluster transport traffic to/from this node
    /// without closing connections (peers keep seeing the link as connected). Reproduces a hard
    /// process kill with idle-timeout disabled. See [ClusterNetwork#blackhole(boolean)].
    @Contract
    default void blackhole(boolean enabled) {}

    /// The stop stages a test can hold (#4232), see [#holdStop(StopStage, CountDownLatch)].
    enum StopStage {
        /// The deployment wiring's close (the FSM2 interpreters' close), which blocks its caller until each interpreter reaches `Close`.
        DEPLOYMENT_WIRING,
        /// The cluster node's stop (consensus engine, topology, QUIC network).
        CLUSTER_NODE,
        /// The write of each storage instance's final metadata snapshot (#4419).
        FINAL_SNAPSHOT
    }

    /// Test-only fault injection (#4232): the stop's `stage` does not do its work until `release` is counted down, which stands in for the
    /// stage's own wait never returning (a stalled FSM consumer; a consensus engine whose stop never runs). Only the stage's bound ends the
    /// stop's wait for it. Not for production use; no hold is the default.
    default Unit holdStop(StopStage stage, CountDownLatch release) {
        return Unit.unit();
    }

    /// The start stages a test can hold (#4273), see [#holdStart(StartStage, CountDownLatch)].
    enum StartStage {
        /// After `start()` read the stop claim, before any component starts.
        COMPONENTS,
        /// The snapshot collector's start has run and its start step has not finished: the component is starting.
        SNAPSHOT_COLLECTOR,
        /// The certificate renewal scheduler's start has run and its start step has not finished: the component is starting.
        CERT_RENEWAL,
        /// The management server's bind was requested and its start step has not finished: the component is starting.
        MANAGEMENT_SERVER,
        /// The deployment wiring's start has run and its start step has not finished: the component is starting.
        DEPLOYMENT_WIRING,
        /// Cluster formation has resolved and no formation effect has run.
        FORMATION,
        /// The in-process formation effects are running and the election kick has not been triggered; a test holds it (released or
        /// not) to observe, through the "held" line, whether the kick runs at all.
        ELECTION_KICK,
        /// The formation effects are starting: the in-process ones have run, the detached ones (discovery registration, instance tag,
        /// startup banner) have not.
        FORMED
    }

    /// Test-only fault injection (#4273): the start does not go past `stage` until `release` is counted down, which opens the window in
    /// which a `stop()` races the start. Not for production use; no hold is the default.
    default Unit holdStart(StartStage stage, CountDownLatch release) {
        return Unit.unit();
    }

    /// Test-only per-peer network partition (#1730): drop QUIC messages from, and SWIM datagrams to and from,
    /// `unreachable`. Applied on both sides of a cut it is a symmetric partition; an empty set heals. Unlike
    /// [#blackhole(boolean)] it cuts only the named peers, so a minority keeps talking among itself.
    @Contract
    default void partitionFrom(java.util.Set<NodeId> unreachable) {}

    /// Additive test fault injection; production authenticated-message policy remains enforced.
    default Unit setInboundFaultFilter(java.util.function.BiPredicate<NodeId, Message.Wired> filter) {
        return Unit.unit();
    }

    /// Process exit code after a completed drain (`DrainProcedure`) and a failed SWIM start.
    int EXIT_DRAINED = 2;
    /// Process exit code when the cluster refused this process's identity (#1558, terminal removal): its
    /// NodeId belongs to a retired or different process, so it can never be admitted. Distinct from
    /// [#EXIT_DRAINED] so orchestration and the CTM can tell "refused — replace with a fresh NodeId" from
    /// "drained" by exit status alone. 78 is `EX_CONFIG` in sysexits(3): the node's configured identity is
    /// unusable, and restarting it unchanged cannot succeed.
    int EXIT_IDENTITY_REFUSED = 78;
    /// Process exit code when this node restored (or adopted) consensus state but could not persist it, and stayed
    /// fenced in `JOINING` for the whole bound (#1516, [OwnRestoreWatchdog]). 75 is `EX_TEMPFAIL` in sysexits(3).
    /// Rabia is in memory, so the failure is `KVStore.makeSnapshot` (an encode error or an out-of-memory), not a
    /// disk. Replace the node under a fresh NodeId: a restart draws a new boot token, which the peers refuse, and exits
    /// with [#EXIT_IDENTITY_REFUSED]. Kept by ruling C-RHa-2 (a) on #4115 and deleted with the re-persist fence in RHc.
    int EXIT_CONSENSUS_STATE_PERSIST_FAILED = 75;
    /// Process exit code when the SWIM gossip-key divergence gate refuses the boot (#683): gossip arrives
    /// under a key epoch this node does not hold and none has ever decrypted. Production reaches it through
    /// `System.exit` so the node's shutdown hooks run ([GossipKeyDivergenceGuard] measured that path); an
    /// in-JVM host records it and stops only that node (#1312).
    int EXIT_GOSSIP_KEY_DIVERGED = 1;
    /// Process exit code when this node's KV notification dispatcher failed (KVStore dispatcher design §3.2, owner
    /// ruling 1): a handler or the delivery loop threw an `Error`, or a replay was refused. The node holds committed state
    /// it can no longer deliver to its own components, so it stops instead of serving it. 70 is `EX_SOFTWARE` in
    /// sysexits(3): an internal software failure; the FATAL line and thread dump name the handler. Replace the node under
    /// a fresh NodeId: a restart draws a new boot token, which the peers refuse, and exits with [#EXIT_IDENTITY_REFUSED].
    /// An in-JVM host records it and stops only that node.
    int EXIT_KV_DISPATCHER_FAILED = 70;

    /// A production boot whose dispatcher failure halts after a FATAL line, without a log flush of its own: [Main] boots
    /// through [#aetherNode(AetherNodeConfig, DispatcherFailureSink, StorageIdentityLock.Mode)] with the sink that flushes first.
    static Result<AetherNode> aetherNode(AetherNodeConfig config) {
        return aetherNode(config, haltingDispatcherSink(Runtime.getRuntime()::halt));
    }

    /// A boot with the production exits: `dispatcherSink` stops the process when the KV notification dispatcher fails (design §3.2
    /// step 3). The storage identity is best effort, as for every caller but [Main].
    static Result<AetherNode> aetherNode(AetherNodeConfig config, DispatcherFailureSink dispatcherSink) {
        return aetherNode(config, dispatcherSink, StorageIdentityLock.Mode.BEST_EFFORT);
    }

    /// The production boot: [Main] passes the FATAL-then-bounded-flush-then-halt sink and `REQUIRED`, so a node whose stream volume
    /// gives it no storage id does not boot unless non-durable streams are explicitly allowed (#3923).
    static Result<AetherNode> aetherNode(AetherNodeConfig config,
                                         DispatcherFailureSink dispatcherSink,
                                         StorageIdentityLock.Mode storageMode) {
        return bootWithProductionExits(config,
                                       MessageRouter.DelegateRouter.delegate(),
                                       NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs()),
                                       dispatcherSink,
                                       storageMode);
    }

    /// `processExit` receives the node's exit code — [#EXIT_DRAINED] after a completed drain,
    /// [#EXIT_IDENTITY_REFUSED] when the cluster refuses this process's identity, [#EXIT_GOSSIP_KEY_DIVERGED]
    /// when the gossip-key divergence gate refuses the boot. An in-JVM host records it and stops the node;
    /// production enters through [#aetherNode(AetherNodeConfig)] instead.
    /// A KV dispatcher failure reaches it as [#EXIT_KV_DISPATCHER_FAILED].
    static Result<AetherNode> aetherNode(AetherNodeConfig config, IntConsumer processExit) {
        var delegateRouter = MessageRouter.DelegateRouter.delegate();
        var nodeCodec = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());

        return boot(config,
                    delegateRouter,
                    nodeCodec,
                    () -> processExit.accept(EXIT_DRAINED),
                    () -> processExit.accept(EXIT_IDENTITY_REFUSED),
                    () -> processExit.accept(EXIT_GOSSIP_KEY_DIVERGED),
                    variable -> Option.option(System.getenv(variable)),
                    BackupPreflight::requireGit,
                    inJvmDispatcherSink(() -> processExit.accept(EXIT_KV_DISPATCHER_FAILED)),
                    StorageIdentityLock.Mode.BEST_EFFORT);
    }

    /// Overload for single-JVM hosting (Forge / Ember). The `jvmExit` hook is invoked by
    /// the node's `DrainProcedure` (membership v2 spec §8.2) when the drain phase completes
    /// — production passes `Runtime.getRuntime().halt(2)`, in-JVM hosts pass a per-node
    /// callback that stops the node gracefully and removes it from the host's registry
    /// without taking down the JVM.
    static Result<AetherNode> aetherNode(AetherNodeConfig config, Runnable jvmExit) {
        var delegateRouter = MessageRouter.DelegateRouter.delegate();
        var nodeCodec = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());

        return aetherNode(config, delegateRouter, nodeCodec, jvmExit);
    }

    static Result<AetherNode> aetherNode(AetherNodeConfig config,
                                         MessageRouter.DelegateRouter delegateRouter,
                                         SliceCodec nodeCodec) {
        return aetherNode(config, delegateRouter, nodeCodec, haltingDispatcherSink(Runtime.getRuntime()::halt));
    }

    /// The production exits: halt after a drain or an identity refusal, `System.exit` on a gossip-key divergence, and
    /// `dispatcherSink` on a KV dispatcher failure.
    static Result<AetherNode> aetherNode(AetherNodeConfig config,
                                         MessageRouter.DelegateRouter delegateRouter,
                                         SliceCodec nodeCodec,
                                         DispatcherFailureSink dispatcherSink) {
        return bootWithProductionExits(config,
                                       delegateRouter,
                                       nodeCodec,
                                       dispatcherSink,
                                       StorageIdentityLock.Mode.BEST_EFFORT);
    }

    private static Result<AetherNode> bootWithProductionExits(AetherNodeConfig config,
                                                              MessageRouter.DelegateRouter delegateRouter,
                                                              SliceCodec nodeCodec,
                                                              DispatcherFailureSink dispatcherSink,
                                                              StorageIdentityLock.Mode storageMode) {
        return boot(config,
                    delegateRouter,
                    nodeCodec,
                    () -> Runtime.getRuntime().halt(EXIT_DRAINED),
                    () -> Runtime.getRuntime().halt(EXIT_IDENTITY_REFUSED),
                    () -> System.exit(EXIT_GOSSIP_KEY_DIVERGED),
                    variable -> Option.option(System.getenv(variable)),
                    BackupPreflight::requireGit,
                    dispatcherSink,
                    storageMode);
    }

    /// A production sink with no log flush of its own: the FATAL line, then `halt` in a `finally`.
    static DispatcherFailureSink haltingDispatcherSink(IntConsumer halt) {
        return (reason, cause) -> haltOnDispatcherFailure(reason, cause, halt);
    }

    private static Unit haltOnDispatcherFailure(String reason, Throwable cause, IntConsumer halt) {
        try {
            LoggerFactory.getLogger(AetherNode.class).error("FATAL: the KV notification dispatcher failed ({}); halting with code {}",
                                                            reason,
                                                            EXIT_KV_DISPATCHER_FAILED,
                                                            cause);
        } finally {
            halt.accept(EXIT_KV_DISPATCHER_FAILED);
        }

        return Unit.unit();
    }

    /// An in-JVM host's sink: one ERROR line, then `stopNode` on its own virtual thread. The sink is called on the failing
    /// dispatcher thread, and the node's stop closes the store, which joins that thread, so the stop must not run on it.
    static DispatcherFailureSink inJvmDispatcherSink(Runnable stopNode) {
        return (reason, cause) -> stopInJvm(reason, cause, stopNode);
    }

    private static Unit stopInJvm(String reason, Throwable cause, Runnable stopNode) {
        LoggerFactory.getLogger(AetherNode.class).error("KV notification dispatcher failed ({}); stopping this node only",
                                                        reason,
                                                        cause);
        Thread.ofVirtual().name("kv-dispatcher-failed-stop").start(stopNode);

        return Unit.unit();
    }

    /// In-JVM hosts: the one `jvmExit` hook serves the drain exit, an identity refusal and a gossip-key
    /// divergence refusal.
    static Result<AetherNode> aetherNode(AetherNodeConfig config,
                                         MessageRouter.DelegateRouter delegateRouter,
                                         SliceCodec nodeCodec,
                                         Runnable jvmExit) {
        return aetherNode(config, delegateRouter, nodeCodec, jvmExit, jvmExit, jvmExit);
    }

    /// `identityRefusedExit` runs when the cluster refuses this process's identity (production:
    /// `halt(EXIT_IDENTITY_REFUSED)`); `jvmExit` runs after a completed drain (production: `halt(EXIT_DRAINED)`);
    /// `gossipKeyDivergedExit` runs when the gossip-key divergence gate refuses the boot (production:
    /// `System.exit(EXIT_GOSSIP_KEY_DIVERGED)`, #1312).
    static Result<AetherNode> aetherNode(AetherNodeConfig config,
                                         MessageRouter.DelegateRouter delegateRouter,
                                         SliceCodec nodeCodec,
                                         Runnable jvmExit,
                                         Runnable identityRefusedExit,
                                         Runnable gossipKeyDivergedExit) {
        return aetherNode(config,
                          delegateRouter,
                          nodeCodec,
                          jvmExit,
                          identityRefusedExit,
                          gossipKeyDivergedExit,
                          variable -> Option.option(System.getenv(variable)));
    }

    /// The same boot with the process environment supplied as a function. Production passes `System.getenv`
    /// (the overload above); a boot test passes a map, so an environment-driven refusal such as
    /// `CLUSTER_EVENTS_MAX_COUNT` (#1571) can be exercised in-process without mutating the JVM's environment.
    static Result<AetherNode> aetherNode(AetherNodeConfig config,
                                         MessageRouter.DelegateRouter delegateRouter,
                                         SliceCodec nodeCodec,
                                         Runnable jvmExit,
                                         Runnable identityRefusedExit,
                                         Runnable gossipKeyDivergedExit,
                                         Fn1<Option<String>, String> environment) {
        return aetherNode(config,
                          delegateRouter,
                          nodeCodec,
                          jvmExit,
                          identityRefusedExit,
                          gossipKeyDivergedExit,
                          environment,
                          BackupPreflight::requireGit);
    }

    /// The same boot with the `[backup]` git probe supplied (#2007): production passes [BackupPreflight#requireGit]; a boot
    /// test passes a stand-in for a git that is missing, hangs or is fine, and counts whether it was asked.
    static Result<AetherNode> aetherNode(AetherNodeConfig config,
                                         MessageRouter.DelegateRouter delegateRouter,
                                         SliceCodec nodeCodec,
                                         Runnable jvmExit,
                                         Runnable identityRefusedExit,
                                         Runnable gossipKeyDivergedExit,
                                         Fn1<Option<String>, String> environment,
                                         Supplier<Result<Unit>> gitProbe) {
        return boot(config,
                    delegateRouter,
                    nodeCodec,
                    jvmExit,
                    identityRefusedExit,
                    gossipKeyDivergedExit,
                    environment,
                    gitProbe,
                    inJvmDispatcherSink(jvmExit),
                    StorageIdentityLock.Mode.BEST_EFFORT);
    }

    /// Every boot ends here. `dispatcherSink` stops the node when its KV notification dispatcher fails; the overloads
    /// that take only `jvmExit` (in-JVM hosts and boot tests) stop the node through it.
    private static Result<AetherNode> boot(AetherNodeConfig config,
                                           MessageRouter.DelegateRouter delegateRouter,
                                           SliceCodec nodeCodec,
                                           Runnable jvmExit,
                                           Runnable identityRefusedExit,
                                           Runnable gossipKeyDivergedExit,
                                           Fn1<Option<String>, String> environment,
                                           Supplier<Result<Unit>> gitProbe,
                                           DispatcherFailureSink dispatcherSink,
                                           StorageIdentityLock.Mode storageMode) {
        return config.validate()
                     .flatMap(_ -> createNode(config,
                                              delegateRouter,
                                              nodeCodec,
                                              jvmExit,
                                              identityRefusedExit,
                                              gossipKeyDivergedExit,
                                              environment,
                                              gitProbe,
                                              dispatcherSink,
                                              storageMode));
    }

    /// #1549: the `CLUSTER_EVENTS_MAX_*` overrides are checked before anything is built — an out-of-range
    /// value refuses the boot ([ClusterEventsLimits.InvalidLimit]) instead of reaching the stream engine.
    /// #2201 C-03: so is `STREAM_MAX_MEMORY_BYTES`, resolved with `[streaming] max_memory_bytes` and the host's memory into the
    /// stream memory budget ([StreamMemoryBudget]).
    private static Result<AetherNode> createNode(AetherNodeConfig config,
                                                 MessageRouter.DelegateRouter delegateRouter,
                                                 SliceCodec nodeCodec,
                                                 Runnable jvmExit,
                                                 Runnable identityRefusedExit,
                                                 Runnable gossipKeyDivergedExit,
                                                 Fn1<Option<String>, String> environment,
                                                 Supplier<Result<Unit>> gitProbe,
                                                 DispatcherFailureSink dispatcherSink,
                                                 StorageIdentityLock.Mode storageMode) {
        return requireBackupGit(config, gitProbe).flatMap(_ -> createNodeWithinBounds(config,
                                                                                      delegateRouter,
                                                                                      nodeCodec,
                                                                                      jvmExit,
                                                                                      identityRefusedExit,
                                                                                      gossipKeyDivergedExit,
                                                                                      environment,
                                                                                      dispatcherSink,
                                                                                      storageMode));
    }

    /// The environment-driven bounds, both checked before anything is built; each refusal names its variable.
    private static Result<AetherNode> createNodeWithinBounds(AetherNodeConfig config,
                                                             MessageRouter.DelegateRouter delegateRouter,
                                                             SliceCodec nodeCodec,
                                                             Runnable jvmExit,
                                                             Runnable identityRefusedExit,
                                                             Runnable gossipKeyDivergedExit,
                                                             Fn1<Option<String>, String> environment,
                                                             DispatcherFailureSink dispatcherSink,
                                                             StorageIdentityLock.Mode storageMode) {
        return Result.all(ClusterEventsLimits.clusterEventsLimits(environment),
                          StreamMemoryBudget.streamMemoryBudget(environment,
                                                                config.streaming(),
                                                                StreamMemoryBudget.physicalMemoryBytes()))
                     .flatMap((limits, budget) -> createNodeWithBootToken(config,
                                                                          delegateRouter,
                                                                          nodeCodec,
                                                                          jvmExit,
                                                                          identityRefusedExit,
                                                                          gossipKeyDivergedExit,
                                                                          BootToken.bootToken(),
                                                                          limits,
                                                                          budget,
                                                                          dispatcherSink,
                                                                          storageMode));
    }

    /// The node store's delivery: dispatched, named after the node, replaying in [#replayRank] order, stopping the node
    /// through `dispatcherSink` once (R4.4: the core fatal-escape hook and the store may both report the same failure), and
    /// raising its operator events through `events`, which the assembly binds to this node's operator-warning sink.
    static NotificationDelivery kvDelivery(AetherNodeConfig config,
                                           DispatcherFailureSink dispatcherSink,
                                           KvDispatchOperatorEvents events) {
        return NotificationDelivery.dispatched(config.self().id(),
                                               AetherNode::replayRank,
                                               DispatcherFailureSink.once(dispatcherSink),
                                               events);
    }

    /// The replay-burst rank (KVStore dispatcher design §3.7, exit (z), D0 PAIR-1 and PAIR-2): ascending, rank-major, so a
    /// replayed `VersionRouting` precedes the `SliceTarget` puts that read it, and an `AppBlueprint` (and `SchemaVersion`)
    /// precedes `SliceTarget` and the `NodeArtifact` LOADED puts. `ClusterIncarnationKey` goes first (D0's optional PAIR-4
    /// and PAIR-5 hardening, taste). Every other key is 0, the pre-D1 order.
    static int replayRank(StructuredKey key) {
        return switch (key) {
            case AetherKey.ClusterIncarnationKey _ -> - 1;
            case AetherKey.VersionRoutingKey _ -> 1;
            case AetherKey.AppBlueprintKey _, AetherKey.SchemaVersionKey _ -> 2;
            case AetherKey.SliceTargetKey _ -> 3;
            case AetherKey.NodeArtifactKey _ -> 4;
            default -> 0;
        };
    }

    /// #2007: `[backup]` shells out to git, so a node that has it enabled and cannot run git refuses to boot here, naming `[backup]` and
    /// git, instead of leaving the restore BLOCKED and cluster-state writes refused after the cluster is up.
    private static Result<Unit> requireBackupGit(AetherNodeConfig config, Supplier<Result<Unit>> gitProbe) {
        return enabledBackup(config).fold(() -> Result.success(Unit.unit()),
                                          _ -> gitProbe.get());
    }

    private static Result<AetherNode> createNodeWithBootToken(AetherNodeConfig config,
                                                              MessageRouter.DelegateRouter delegateRouter,
                                                              SliceCodec nodeCodec,
                                                              Runnable jvmExit,
                                                              Runnable identityRefusedExit,
                                                              Runnable gossipKeyDivergedExit,
                                                              long bootToken,
                                                              ClusterEventsLimits clusterEventsLimits,
                                                              StreamMemoryBudget streamMemoryBudget,
                                                              DispatcherFailureSink dispatcherSink,
                                                              StorageIdentityLock.Mode storageMode) {
        return resolveStorageEncryptionKeyring(config).flatMap(keyring -> createNodeWithStorageIdentity(config,
                                                                                                        delegateRouter,
                                                                                                        nodeCodec,
                                                                                                        jvmExit,
                                                                                                        identityRefusedExit,
                                                                                                        gossipKeyDivergedExit,
                                                                                                        keyring,
                                                                                                        bootToken,
                                                                                                        clusterEventsLimits,
                                                                                                        streamMemoryBudget,
                                                                                                        dispatcherSink,
                                                                                                        storageMode));
    }

    /// The volume is taken after the keyring resolved and before anything of the node is built, so a node that may not have the volume
    /// builds nothing over it (#3923).
    private static Result<AetherNode> createNodeWithStorageIdentity(AetherNodeConfig config,
                                                                    MessageRouter.DelegateRouter delegateRouter,
                                                                    SliceCodec nodeCodec,
                                                                    Runnable jvmExit,
                                                                    Runnable identityRefusedExit,
                                                                    Runnable gossipKeyDivergedExit,
                                                                    Option<EncryptionKeyring> storageKeyring,
                                                                    long bootToken,
                                                                    ClusterEventsLimits clusterEventsLimits,
                                                                    StreamMemoryBudget streamMemoryBudget,
                                                                    DispatcherFailureSink dispatcherSink,
                                                                    StorageIdentityLock.Mode storageMode) {
        return takeStorageIdentity(config, storageMode).flatMap(identity -> OpenedStorage.releasedUnlessBuilt(identity.lock(),
                                                                                                              () -> verifyStreamDirectories(config,
                                                                                                                                            identity.lock(),
                                                                                                                                            storageMode),
                                                                                                              opened -> createNodeWithStorage(config,
                                                                                                                                              delegateRouter,
                                                                                                                                              nodeCodec,
                                                                                                                                              jvmExit,
                                                                                                                                              identityRefusedExit,
                                                                                                                                              gossipKeyDivergedExit,
                                                                                                                                              storageKeyring,
                                                                                                                                              identity,
                                                                                                                                              opened,
                                                                                                                                              resolvePersistence(config),
                                                                                                                                              bootToken,
                                                                                                                                              clusterEventsLimits,
                                                                                                                                              streamMemoryBudget,
                                                                                                                                              dispatcherSink)));
    }

    /// The one place a node takes its stream volume (#3923): no node writes stream data to disk unless it holds the volume's claim and
    /// knows its id. The directory gates of a production boot run after it, because they create directories inside the volume, and inside
    /// [OpenedStorage#releasedUnlessBuilt], because their refusal must give the volume up.
    /// A storage section whose paths were never derived is refused first: its blank `disk_path` would put the volume under the process's
    /// working directory.
    private static Result<StorageIdentityLock.Outcome> takeStorageIdentity(AetherNodeConfig config,
                                                                           StorageIdentityLock.Mode storageMode) {
        return StorageFactory.requireDerivedPaths(config.storageConfig()).flatMap(_ -> StorageIdentityLock.acquire(storageIdentityRequest(config,
                                                                                                                                          storageMode)));
    }

    private static Result<Unit> verifyStreamDirectories(AetherNodeConfig config,
                                                        Option<StorageIdentityLock> identity,
                                                        StorageIdentityLock.Mode storageMode) {
        return switch (storageMode) {
            case REQUIRED -> verifyWalBootable(config, identity).flatMap(_ -> verifyStreamSegmentsBootable(config,
                                                                                                           identity));
            case BEST_EFFORT -> Result.unitResult();
        };
    }

    /// The volume is the directory the per-node stream directories are in. `disk_path` and `wal_path` are passed only when an operator
    /// wrote them: those must exist already, a derived one is created.
    private static StorageIdentityLock.Request storageIdentityRequest(AetherNodeConfig config,
                                                                      StorageIdentityLock.Mode storageMode) {
        var streamDir = streamDataDir(config);

        return StorageIdentityLock.Request.request(streamDir.getParent(),
                                                   config.self().id(),
                                                   storageSection(config, "artifacts").filter(StorageConfig::diskPathExplicit)
                                                                 .map(StorageConfig::diskPath)
                                                                 .map(Path::of),
                                                   storageSection(config, "streams").filter(StorageConfig::hasExplicitWalPath)
                                                                 .map(StorageConfig::walPath)
                                                                 .map(Path::of),
                                                   StorageFactory.sentinelFor(streamDir.resolve("snapshots")).option(),
                                                   storageMode,
                                                   nonDurableStreamsAllowed(),
                                                   STOP_BUDGET);
    }

    private static Option<StorageConfig> storageSection(AetherNodeConfig config, String name) {
        return Option.option(config.storageConfig().get(name));
    }

    private static Result<AetherNode> createNodeWithStorage(AetherNodeConfig config,
                                                            MessageRouter.DelegateRouter delegateRouter,
                                                            SliceCodec nodeCodec,
                                                            Runnable jvmExit,
                                                            Runnable identityRefusedExit,
                                                            Runnable gossipKeyDivergedExit,
                                                            Option<EncryptionKeyring> storageKeyring,
                                                            StorageIdentityLock.Outcome storageIdentity,
                                                            OpenedStorage opened,
                                                            RabiaPersistence<KVCommand<AetherKey>> persistence,
                                                            long bootToken,
                                                            ClusterEventsLimits clusterEventsLimits,
                                                            StreamMemoryBudget streamMemoryBudget,
                                                            DispatcherFailureSink dispatcherSink) {
        Serializer serializer = nodeCodec;
        Deserializer deserializer = nodeCodec;
        // W-OBS W2: the commit ring records and serves under the committed cluster incarnation (the production reader), filtered by the
        // exhaustive replica filter, at the default byte budget. D1: the node's store delivers its notifications on its own
        // dispatcher thread (KVStore dispatcher design §3.1); the KVStore constructors default to inline delivery, so this
        // opt-in is pinned by AetherNodeKvDispatcherWiringBootTest. Its operator events reach this node's sink once the
        // assembly has built it (kvDispatchEvents.operatorWarnings below).
        var kvDispatchEvents = KvDispatchOperatorEvents.kvDispatchOperatorEvents();
        var kvStore = new KVStore<AetherKey, AetherValue>(delegateRouter,
                                                          serializer,
                                                          deserializer,
                                                          ReplicaFilter.replicaFilter(),
                                                          ReplicaIncarnationSource.replicaIncarnationSource(),
                                                          CommitRing.DEFAULT_BUDGET_BYTES,
                                                          kvDelivery(config, dispatcherSink, kvDispatchEvents));
        // #345 1c: the per-ownership-domain epoch high-water (data-plane half of the ownership
        // fence) must exist BEFORE the DHT storage engine, because the engine's owner-epoch gate is
        // backed by it. The SAME instance is threaded into assembleNode for its KV-router
        // notification wiring and the ManageableNode accessor — one high-water per node.
        var ownershipEpochHighWater = OwnershipEpochHighWater.ownershipEpochHighWater(kvStore);
        // #2258: the engine counts its bytes per prefix and refuses client puts above `[streaming] dht_segment_max_bytes` on
        // `stream-segments`; the `<name>-blocks` of every configured instance join the registered prefixes
        var dhtAccounting = DhtPrefixAccounting.dhtPrefixAccounting(config.streaming()
                                                                          .effectiveDhtSegmentMaxBytes(Runtime.getRuntime().maxMemory()));

        config.storageConfig().keySet().forEach(name -> dhtAccounting.register(name + "-blocks"));
        var dhtStorage = MemoryStorageEngine.memoryStorageEngine(HighWaterOwnerEpochGate.highWaterOwnerEpochGate(ownershipEpochHighWater,
                                                                                                                 BootstrapModule.CORE_PARTITION_ID),
                                                                 dhtAccounting);
        var dhtRing = ConsistentHashRing.<NodeId> consistentHashRing();

        if (!configuredWorker(config)) {
            dhtRing.addNode(config.self());
        }

        config.topology()
              .coreNodes()
              .stream()
              .filter(peer -> !peer.id()
                                   .equals(config.self()) || !configuredWorker(config))
              .filter(peer -> "core".equalsIgnoreCase(peer.labels().getOrDefault(NodeInfo.LABEL_ROLE, "core")))
              .forEach(peer -> dhtRing.addNode(peer.id()));
        // #1777 track 1: the DHT's replication factors come from the cluster's COMMITTED `[replication]` section, which
        // this node can read only once its consensus state is restored. Until then the node places nothing and its
        // clients refuse (retryable); [#resolveDhtReplication] applies the factors. FULL replication (the Ember
        // harness) has no placement and needs none.
        var dhtNode = config.artifactRepo().isFullReplication()
                      ? DHTNode.dhtNode(config.self(), dhtStorage, dhtRing, config.artifactRepo())
                      : DHTNode.dhtNodeAwaitingReplication(config.self(),
                                                           dhtStorage,
                                                           dhtRing,
                                                           config.artifactRepo(),
                                                           HlcClock.hlcClock(config.self()));
        // #1777 track 2: the store starts empty, so every partition this core owns starts catching up — it
        // refuses rather than answers "absent" until anti-entropy has filled it from the nodes that may hold
        // its data (the 1 s catch-up tick armed below with the node's other periodic work).
        if (!configuredWorker(config)) {
            dhtNode.beginCatchUp();
        }

        var sliceRegistry = SliceRegistry.sliceRegistry();
        var deferredInvoker = DeferredSliceInvokerFacade.deferredSliceInvokerFacade();
        var nodeConfig = BackupAgreement.nodeConfig(config);
        var rabiaMetricsCollector = RabiaMetricsCollector.rabiaMetricsCollector();
        var leaderTerm = LeaderTerm.leaderTerm(config.self(),
                                               () -> kvStore.getTyped(LeaderKey.INSTANCE, LeaderValue.class));
        Supplier<Long> rabiaTermSupplier = leaderTerm::current;
        var epochSources = epochSources(kvStore, leaderTerm);
        // Membership v2: decommission is NTT/membership-driven, not a KV atom. A decommissioned
        // node's process is gone; a restart is a fresh NTT-gated join, so there is no stale KV
        // STOPPED record to refuse rejoin against.
        Predicate<NodeId> isDecommissioned = _ -> false;
        // #3581: the committed record, leader AND its own viewSequence, so the passive pull adopts what was committed.
        Supplier<Option<LeaderCommitted>> currentLeaderFromKvSupplier = () -> kvStore.getTyped(LeaderKey.INSTANCE,
                                                                                               LeaderValue.class)
                                                                                     .map(value -> LeaderCommitted.leaderCommitted(value.leader(),
                                                                                                                                   value.viewSequence()));
        // Leader-acting lease (zero-leader-wedge recovery edge): the leader-election FSM, while in
        // Led(X) where X != self, re-elects when X's leader-stamped ClusterSync ping goes silent
        // for the silence threshold. The freshness signal is the follower's observed leader-ping
        // freshness, read from the ClusterSyncCollector via a deferred holder — the collector is
        // built later (in assembleNode) than the leaderManager (in RabiaNode here), so the
        // predicate dereferences the holder at lease-tick time and degrades to "always fresh"
        // (lease-neutral) while the holder is still null. `hasAuthoritativeReadiness()` returns
        // true on the leader (self-tenure is FSM-exempt anyway) and, on a follower, true iff the
        // believed leader's ping is within the cache TTL — exactly the lease signal.
        var metricsCollectorRef = new AtomicReference<ClusterSyncCollector>();
        Predicate<NodeId> leaderPingFreshFn = _ -> Option.option(metricsCollectorRef.get())
                                                         .map(ClusterSyncCollector::hasAuthoritativeReadiness)
                                                         .or(true);
        var hlcClock = HlcClock.hlcClock(config.self());
        // Membership/placement split (spec §4.1–4.2, step 2), Wave-4 update: membership-delta
        // emission lives in the MembershipDeltaProjector (fed by the MembershipFsm delta edge,
        // wired in assembleNode); TopologyObserver's quorum eval reads the LOCAL FSM projection, not
        // the committed GenerationSnapshot — so NodeRemoved/NodeJoined fire decoupled from
        // consensus commits.
        // memberSupplier returns Set.of() until the FSM exists → PresenceGenerationSnapshotSource
        // yields none() → TopologyObserver falls back to its legacy BOOTING quorum path
        // (CRITICAL for cold-start formation). desiredCoreSize is supplied from
        // ClusterConfigKey.CURRENT (fallback: topology core count) — the FSM doesn't carry it.
        // ctmProvisioned + observedRabiaTerm delegate to the FSM-backed snapshotSource / leader term.
        // Membership-FSM unification (Wave D): deferred holder for the authoritative MembershipFsm.
        // The FSM is constructed later in createNode (after NTT), but several membership CONSUMERS are
        // wired before that point (the DHT livePeers() adapter, the forward-routing accessibility
        // filter, the NTT-reconcile quorum-count propagation). They deref this holder at request time
        // and degrade to their pre-FSM source while it is still null — populated at FSM construction.
        var membershipFsmRef = new AtomicReference<MembershipFsm>();
        // #110 + Wave 2 / W1 (cluster-topology-overhaul spec): generation-snapshot membership
        // source feeding PresenceGenerationSnapshotSource's BOOTING→NORMAL quorum latch + member
        // projection (PresenceMembershipView.coreMemberIds()/healthyOnDutyCount() →
        // TopologyObserver.haveQuorum). Sourced from the authoritative FSM's CORE-SCOPED counting
        // projection (MEMBER + SUSPECT, only explicitly admitted CORE identities) — a
        // worker must never inflate the quorum numerator (1 core + 2 workers is NOT quorum 2 of a
        // 3-core config; Rabia has no voter majority). Role filtering happens HERE, on the aether
        // side of the supplier seam: integrations/consensus cannot name aether roles, so the view
        // and TopologyObserver stay role-agnostic consumers of an already-scoped set. SUSPECT is
        // included and the latch stays edge-driven, as before. The `.or(Set.of())` guards the
        // pre-FSM-published boot window (lazy supplier; the FSM holder is populated before any
        // snapshot is taken).
        // #557 / #558: the quorum numerator reads the OBSERVED-REACHABILITY projection, not the
        // counting one. `coreCountedMembers` includes every member the boot seed promoted from the
        // CONFIGURED topology at wiring time (MembershipFsm.seed, below), so feeding it here made
        // boot-time quorum a statement about configuration rather than reachability: all cores
        // counted before a packet moved, the latch below flipped on its first call, TopologyObserver
        // went BOOTING→NORMAL and declared quorum with zero connections, and RabiaEngine broadcast
        // its SyncRequest into an empty network. It also made TopologyObserver's BOOTING
        // connectivity fallback dead code in production — that path runs only while this source
        // yields none(), which the seed made false before the observer had started.
        // `coreObservedMembers` narrows to members with latched first-hand reachability evidence
        // (QUIC handshake or SWIM ALIVE) plus self, restoring the none()-until-converged intent.
        // Placement / heal-deficit / role-assignment consumers keep reading coreCountedMembers.
        var installedVoters = new AtomicReference<>(configuredVoters(config));
        var presenceMemberSupplier = presenceMemberSupplier(membershipFsmRef::get, config.self(), installedVoters::get);
        IntSupplier presenceCoreSizeSupplier = () -> installedVoters.get()
                                                                    .size();
        // #114: ctmProvisioned = members whose FSM descriptor source label is "ctm" (CTM
        // auto-provisioned, as opposed to seed/manual). Read DIRECTLY from the FSM. The prior wiring
        // read it from snapshotSource, which itself consumes this supplier to build its membership
        // view — so the first call recursed infinitely (StackOverflowError at boot, no leader elected).
        Supplier<Set<NodeId>> ctmProvisionedSupplier = () -> Option.option(membershipFsmRef.get())
                                                                   .map(AetherNode::ctmProvisionedFromFsm)
                                                                   .or(Set.of());
        var snapshotSource = PresenceGenerationSnapshotSource.presenceGenerationSnapshotSource(presenceMemberSupplier,
                                                                                               presenceCoreSizeSupplier,
                                                                                               ctmProvisionedSupplier,
                                                                                               rabiaTermSupplier,
                                                                                               epochSources.incarnation()::current);
        // Membership v2 — `syncHoldRegistry` is consulted by the leader reconciler to skip nodes
        // that are legitimately syncing KV state. The KVSyncResponse signal no longer drives a
        // readiness candidate; the v2 control-heartbeat carries node-reported readiness instead.
        var syncHoldRegistry = org.pragmatica.cluster.node.rabia.SyncHoldRegistry.syncHoldRegistry();
        var syncHoldConfig = org.pragmatica.cluster.node.rabia.SyncHoldConfig.defaults();
        Runnable onSyncResponseReceived = () -> {};

        return RabiaNode.rabiaNode(nodeConfig,
                                   delegateRouter,
                                   kvStore,
                                   serializer,
                                   deserializer,
                                   rabiaMetricsCollector,
                                   true,
                                   persistence,
                                   config.quicTls(),
                                   rabiaTermSupplier,
                                   isDecommissioned,
                                   currentLeaderFromKvSupplier,
                                   leaderPingFreshFn,
                                   snapshotSource,
                                   hlcClock::now,
                                   syncHoldRegistry,
                                   syncHoldConfig,
                                   onSyncResponseReceived)
                        .flatMap(clusterNode -> initializeVoterConfiguration(clusterNode,
                                                                             config,
                                                                             installedVoters,
                                                                             membershipFsmRef))
                        .map(clusterNode -> installRestoreGate(clusterNode, config, kvStore))
                        .flatMap(clusterNode -> configuredWorker(config)
                                                ? clusterNode.configurePassiveClient()
                                                             .map(ignored -> clusterNode)
                                                : Result.success(clusterNode))
                        .flatMap(clusterNode -> assembleNode(config,
                                                             delegateRouter,
                                                             kvStore,
                                                             sliceRegistry,
                                                             deferredInvoker,
                                                             clusterNode,
                                                             rabiaMetricsCollector,
                                                             serializer,
                                                             deserializer,
                                                             nodeCodec,
                                                             dhtNode,
                                                             ownershipEpochHighWater,
                                                             leaderTerm,
                                                             epochSources,
                                                             hlcClock,
                                                             snapshotSource,
                                                             membershipFsmRef,
                                                             metricsCollectorRef,
                                                             syncHoldRegistry,
                                                             jvmExit,
                                                             identityRefusedExit,
                                                             gossipKeyDivergedExit,
                                                             storageKeyring,
                                                             storageIdentity,
                                                             opened,
                                                             bootToken,
                                                             clusterEventsLimits,
                                                             streamMemoryBudget,
                                                             NodeReactors.nodeReactors(dispatcherSink),
                                                             kvDispatchEvents));
    }

    /// #253 — resolves the boot-time storage-encryption keyring before any storage tier exists. No
    /// `[storage.encryption]` block at all is the common, unencrypted case and resolves to
    /// `Option.empty()` without touching `SecretsProvider`. A `[storage.encryption]` block with no
    /// `SecretsProvider` wired (`config.environment()` empty, or its `secrets()` empty) can never
    /// resolve any key, so it fails closed here instead of silently booting unencrypted.
    private static Result<Option<EncryptionKeyring>> resolveStorageEncryptionKeyring(AetherNodeConfig config) {
        return config.storageEncryption()
                     .fold(() -> Result.success(Option.empty()),
                           encryptionConfig -> config.environment()
                                                     .flatMap(EnvironmentIntegration::secrets)
                                                     .fold(() -> Result.<Option<EncryptionKeyring>> failure(new NoSecretsProviderForStorageEncryption()),
                                                           provider -> StorageEncryption.resolveKeyring(provider,
                                                                                                        encryptionConfig).map(Option::some)));
    }

    /// `[storage.encryption]` is configured but no `SecretsProvider` is wired -- every configured
    /// key reference would be unresolvable, so boot fails rather than silently starting unencrypted.
    record NoSecretsProviderForStorageEncryption() implements Cause {
        @Override
        public String message() {
            return "storage.encryption is configured but no SecretsProvider is available "
                 + "(environment integration is absent or does not provide secrets)";
        }
    }

    /// P1(ii), #4216: `start()` on a node whose stop was claimed; a stopped node is never restarted.
    record StartAfterStop(NodeId node) implements Cause {
        static StartAfterStop startAfterStop(NodeId node) {
            return new StartAfterStop(node);
        }

        @Override
        public String message() {
            return "node " + node.id() + " was stopped and is never restarted; build a new node";
        }
    }

    /// #957/#969 — the node's alert config, or the shipped defaults when no `[alerts]` section was
    /// loaded. Validation already happened at boot in `Main.resolveAlertConfig`, so anything arriving
    /// here has passed [org.pragmatica.aether.config.AlertConfig#check]; an absent section needs none.
    static AlertConfig resolveAlertConfig(AetherNodeConfig config) {
        return config.alerts()
                     .or(AlertConfig.alertConfig());
    }

    /// Cores AND workers run in-memory Rabia (owner ruling, session 28: #1390's durable control
    /// storage is removed; a dead NodeId never returns). A whole-cluster cold restart gets its state back
    /// from the change-triggered KV backup instead (#1532/#1533, [BackupRestoreCoordinator]), so own-snapshot
    /// adoption can only ever install state this same process saved.
    private static RabiaPersistence<KVCommand<AetherKey>> resolvePersistence(AetherNodeConfig config) {
        return RabiaPersistence.inMemory();
    }

    /// `[backup]` enabled with a path — the one condition for the backup service, its restore source, and
    /// the restore gate on this node's submit path.
    static Option<BackupConfig> enabledBackup(AetherNodeConfig config) {
        return BackupAgreement.enabled(config.backupConfig());
    }

    /// #1533 — the central restore gate: on a backup-enabled node every batch this node submits to
    /// consensus is checked by [RestoreGate] before it enters the log.
    private static RabiaNode<KVCommand<AetherKey>> installRestoreGate(RabiaNode<KVCommand<AetherKey>> clusterNode,
                                                                      AetherNodeConfig config,
                                                                      KVStore<AetherKey, AetherValue> kvStore) {
        enabledBackup(config).onPresent(_ -> clusterNode.installSubmitGuard(RestoreGate.restoreGate(kvStore)));

        return clusterNode;
    }

    /// Re-evaluate the quorum-loss detector on the two input changes that carry no FSM transition record
    /// (#1853): a voter-configuration INSTALL — genesis, a §4 command applied at its slot, or a sync adoption of
    /// a newer epoch; the electorate is both a filter of the count and the source of the threshold — and a
    /// member's reachability latch flipping true. Together with the presence-sampler edge, the Member-boundary
    /// crossing and the death edge these are every input change of the derived count. The voter source calls
    /// the listener immediately when a configuration is already installed, so wiring after genesis misses
    /// nothing.
    @Contract
    static void wireQuorumCountTriggers(QuorumLossDetector detector,
                                        MembershipFsm membershipFsm,
                                        Consumer<Consumer<VoterConfiguration>> voterInstallSource) {
        voterInstallSource.accept(_ -> detector.reevaluate());
        membershipFsm.onReachabilityLatched(_ -> detector.reevaluate());
    }

    /// Build the Fix C co-confirmation snapshot at the detector's firing instant. The counted
    /// denominator is the FSM's role-scoped MEMBER+SUSPECT set ([`MembershipFsm#coreCountedMembers`],
    /// includes self); the STUCK set is the counted members ABSENT from the strict MEMBER-only count
    /// ([`MembershipFsm#strictCoreMembers`]) — promotions that have not completed. The stuck set is
    /// PARTITIONED per-member by RAW SwimProtocol health (HEALTHY or SUSPECTED → alive) using the
    /// same non-FSM signal Fix A uses; the per-member sufficiency predicate counts only the alive
    /// stuck members toward effective quorum, so a genuinely partitioned member (FAULTY / UNKNOWN —
    /// no probe-acks reach this node) contributes 0 and the genuine self-fence proceeds, while a
    /// single dead member no longer vetoes suppression for the reachable rest.
    ///
    /// #1560: both sets are narrowed to the installed voters, but the counted set is NEVER the voter
    /// set itself. The voter set is health-blind, so counting it re-admitted every peer the FSM had
    /// already demoted (DEPARTING / DEAD) as a "stuck" member; on an isolated core SWIM still reads
    /// those peers SUSPECTED (Lifeguard stretches suspicion while every local probe fails), so the
    /// fence was suppressed with effective quorum 5 of 5 while the node could reach nobody.
    static QuorumCoConfirmation buildQuorumCoConfirmation(MembershipFsm membershipFsm,
                                                          Function<NodeId, SwimHealth> swimHealth,
                                                          Set<NodeId> voters) {
        var counted = membershipFsm.coreCountedMembers().stream().filter(voters::contains).collect(Collectors.toSet());
        var strict = membershipFsm.strictCoreMembers().stream().filter(voters::contains).collect(Collectors.toSet());
        var stuck = counted.stream().filter(id -> !strict.contains(id)).toList();
        var swimAliveStuck = stuck.stream().filter(id -> swimAliveForCoConfirmation(swimHealth, id)).toList();
        var swimDeadStuck = stuck.stream().filter(id -> !swimAliveForCoConfirmation(swimHealth, id)).toList();

        return QuorumCoConfirmation.quorumCoConfirmation(strict.size(), counted.size(), swimAliveStuck, swimDeadStuck);
    }

    /// Raw-SWIM aliveness for the Fix C stuck-member discrimination: a stuck (SUSPECT) member counts
    /// as alive when the SWIM protocol layer reports HEALTHY or SUSPECTED — distinguishing a wedged
    /// promotion (reachable, refuting) from a real partition (FAULTY / UNKNOWN).
    static boolean swimAliveForCoConfirmation(Function<NodeId, SwimHealth> swimHealth, NodeId id) {
        var health = swimHealth.apply(id);

        return health == SwimHealth.HEALTHY || health == SwimHealth.SUSPECTED;
    }

    long DEFAULT_STREAM_RETENTION_MS = 24 * 60 * 60 * 1000L;
    /// A4 catch-up: number of events pulled per forward-read page during partition backfill.
    int STREAM_CATCHUP_BATCH_SIZE = 256;
    /// A4 periodic backfill re-drive interval. `reconcilePartition` fires `onBecameReplica → backfill`
    /// ONCE per reconcile edge (no built-in retry), so a cold-start replica that observed NO_SOURCE on
    /// its first attempt would never re-attempt and stay SYNCING forever. This periodic re-drive
    /// re-invokes backfill for every partition where self is a registered, not-yet-CAUGHT_UP replica, so
    /// the owner-immediate / bounded-wait cold-start promotion is actually reached and non-owners
    /// re-attempt once the owner becomes CAUGHT_UP. Kept well under the backfill source-wait bound (20s)
    /// so several attempts occur within one wait window; CAUGHT_UP partitions are skipped (no-op).
    TimeSpan STREAM_BACKFILL_REDRIVE_INTERVAL = TimeSpan.timeSpan(5).seconds();
    /// #1339 residual: a FAILED stream-ownership batch write changes no placement input (the committed record stays
    /// where it was), so no trigger re-runs the pass, and with a steady leader and stable membership the partition stays
    /// write-refused. The failure is itself the edge: it re-arms the coalescing reconcile after a delay that doubles from
    /// this base up to [#STREAM_OWNERSHIP_RETRY_CAP] and resets on the next successful write. The re-armed pass derives
    /// from current state, so a write that a later trigger already superseded costs one no-op pass.
    TimeSpan STREAM_OWNERSHIP_RETRY_BASE = TimeSpan.timeSpan(500).millis();
    /// Upper bound of the [#STREAM_OWNERSHIP_RETRY_BASE] backoff: a persistently failing write retries at this cadence.
    TimeSpan STREAM_OWNERSHIP_RETRY_CAP = TimeSpan.timeSpan(30).seconds();
    /// Cadence for the metadata snapshot driver (A3b). Drives `SnapshotManager.maybeSnapshot()` across
    /// every storage setup; the manager self-gates on its mutation-count / time-interval trigger, so
    /// this tick only needs to be frequent enough to bound the post-trigger snapshot latency.
    TimeSpan METADATA_SNAPSHOT_INTERVAL = TimeSpan.timeSpan(10).seconds();
    /// How long a genesis-pending core with no connection to any configured core waits before it dials
    /// regardless of the single-dialer order (see `bootstrapInitiator`). Cold-start candidates connect
    /// through designated dials well inside it.
    TimeSpan PENDING_CORE_ISOLATION_GRACE = TimeSpan.timeSpan(2).seconds();
    /// Cadence for the WAL disk-reclamation driver (streaming-persistence W5). Periodically truncates
    /// every partition's write-ahead log up to its DURABLE last-sealed offset, dropping records already
    /// persisted in cold segments so the WAL does not grow unbounded. `truncate` is threshold-lazy
    /// (cheap when nothing new has sealed), so a modest 30s tick keeps the WAL bounded without contending
    /// with the publish fsync path.
    TimeSpan WAL_TRUNCATE_INTERVAL = TimeSpan.timeSpan(30).seconds();
    /// How long a forwarded entity command waits for its owner before failing (#596).
    /// Deliberately finite: the caller must learn the write did not land rather than hang, and
    /// the sender must NEVER fall back to applying locally — that is a second writer on the key.
    TimeSpan ENTITY_FORWARD_TIMEOUT = TimeSpan.timeSpan(30).seconds();

    /// Cadence for the NodeDeploymentManager activation level-heal. On a cold-start
    /// `restart_all_nodes` the single CAS-latched `ClusterStateNotification.ACTIVE` edge can be
    /// dropped while the message-router delegate is being rebuilt, leaving NDM stuck in `Dormant`
    /// (never runs `Active.onEntry` → self-ready → `subsystemsReady`) so the node reports `SYNCING`
    /// forever despite live consensus-active. A periodic tick gated on `clusterNode.isActive()`
    /// re-dispatches `QuorumEstablished` only while still Dormant; matches the 5s reconcile cadence
    /// and is a no-op on every healthy node thereafter.
    TimeSpan NDM_ACTIVATION_RECONCILE_INTERVAL = TimeSpan.timeSpan(5).seconds();

    /// Cadence for the #265 increment-5 reshuffle-lifecycle reconcile
    /// ({@link StreamPartitionManager#reconcileReshuffle}): frees reshuffle-concurrency slots for
    /// finished/lost partitions, evaluates release candidates (role-loss debounce → catch-up + owner gate →
    /// release), and drains the materialization queue. Matches the 5s reconcile cadence, so the
    /// {@code RELEASE_DEBOUNCE_TICKS = 2} flap-debounce window is ≈10s wall-clock (spec §5.4). A no-op tick is
    /// cheap (a sweep of the materialized partitions + empty queues) so a steady-state node pays almost nothing.
    TimeSpan STREAM_RESHUFFLE_RECONCILE_INTERVAL = TimeSpan.timeSpan(5).seconds();

    /// PR-0c: cadence of the ring age tick ({@link StreamPartitionManager#evictRingsByAge}), which evicts from each
    /// non-entity ring the events older than its stream's declared max age and hands them to the sealer. Age
    /// eviction only has to be much finer than the smallest sensible max-age; the tick is O(rings) and a ring
    /// with nothing past the cutoff does a few timestamp reads under its append lock.
    TimeSpan RING_AGE_TICK_INTERVAL = TimeSpan.timeSpan(60).seconds();
    /// #1730: how often an owner re-evaluates its partitions' in-sync replica sets. Lag itself is bounded by
    /// `[streaming] isr_lag_max`; this cadence only adds up to one interval to it.
    TimeSpan ISR_MONITOR_INTERVAL = TimeSpan.timeSpan(1).seconds();
    /// #903: bound on closing the shared resource scope during stop. A factory close that never resolves must
    /// not hold storage and the cluster node open behind it; past the bound the step is logged and skipped. #4232: 3 s (was 10 s), so
    /// the declared stop budget fits `Main`'s 30 s envelope (C-4232-1.am1); a close is a release (pool and client shutdown), not durable
    /// state. [guess: 3 s, nothing measured it]
    TimeSpan SHARED_SCOPE_CLOSE_BOUND = TimeSpan.timeSpan(3).seconds();
    /// Know 3b01e624f1: how long a graceful stop waits for the KV backup's final flush (commit and push) before it reports the
    /// failure and stops anyway. A local-only backup flushes in milliseconds; the bound is for an unreachable or slow remote. The
    /// flush is the crash-survival path (C-4232-1), so no fit of [#STOP_BUDGET] shortens it: it starts first of all and settles before
    /// the first release-only step, running beside the quorum leave and the sealer flush.
    TimeSpan BACKUP_STOP_FLUSH_BOUND = TimeSpan.timeSpan(10).seconds();
    /// #4232 (C-4232-STOP, M-2): how long the backup stop waits for the reap behind the flush, [#BACKUP_STOP_FLUSH_BOUND] excluded. After the flush the
    /// service closes the repository to git and kills the git trees still in flight (`GitProcesses.kill`), and that kill waits no
    /// longer than this bound (#4259); a tree not dead by then is reported and the stop goes on. The call site cuts the whole backup stop at flush plus
    /// reap as well, for a stop that is late for another reason. Paid for by [#CLUSTER_NODE_STOP_BOUND]. [guess: 1 s, nothing measured it]
    TimeSpan BACKUP_STOP_REAP_BOUND = TimeSpan.timeSpan(1).seconds();
    /// #4232 (C-4232-STOP, M-1): how long a stop waits for the deployment wiring's close (the FSM2 interpreters: the cluster interpreter's, then the node
    /// interpreter's). The close is synchronous, so it runs off the stop's thread and is cut here; it gets what is left of this bound for both
    /// interpreters, so a consumer stalled inside an input holds it no longer than the stop waits (#4259). It sits in the branch beside the backup stop (quorum
    /// leave, this, then the sealer flush), where it costs no budget while that branch stays within the backup's. [guess: 3 s, nothing measured it]
    TimeSpan DEPLOYMENT_WIRING_STOP_BOUND = TimeSpan.timeSpan(3).seconds();
    /// C-4259-DRAIN: how long the quorum leave waits for the node interpreter's `SUSPEND` drain (`Fsm2System.drainNode`), on the stop's caller, after the
    /// PASSIVE edge and before the router quiesce; past it the stop goes on with a warning. The leader deactivation's wait starts before it and runs
    /// beside it. It gets what the backup branch leaves: with [#DEPLOYMENT_WIRING_STOP_BOUND] and the sealer flush it fills the flush plus the reap
    /// exactly, so it costs the budget nothing and a longer one would. [guess: 3 s, that limit; nothing measured a drain]
    TimeSpan DEPLOYMENT_DRAIN_STOP_BOUND = TimeSpan.timeSpan(3).seconds();
    /// #4259: how long the quorum leave waits for the stream consumers' final cursor commits (`StreamConsumerRuntime.flushCursors`), after the PASSIVE
    /// edge and before the router quiesce, which is the last moment a consensus write leaves this node. It runs beside the node's drain and the
    /// leader deactivation and is no longer than [#DEPLOYMENT_DRAIN_STOP_BOUND], so it costs the budget nothing. At the bound every open
    /// commit is reported and the stop goes on. [guess: 3 s, that limit; nothing measured it]
    TimeSpan CONSUMER_CURSOR_STOP_FLUSH_BOUND = TimeSpan.timeSpan(3).seconds();
    /// Know 73fd8d9759: how long a graceful stop waits for the stream segment sealer to seal what it holds before it reports
    /// the unsealed ranges and stops anyway. It starts after the quorum leave and runs beside the backup flush ([#STOP_BUDGET]); one
    /// seal is one local write and one DHT put. [guess: 5 s, nothing measured it]
    TimeSpan SEALER_STOP_FLUSH_BOUND = TimeSpan.timeSpan(5).seconds();
    /// #2688: how long a stop waits for the leader deactivation (the `LeaderChange` the passive notification raises) to be
    /// delivered to the leader-toggled components before it warns and quiesces the router anyway. The reaction is in-memory
    /// toggling; the bound is for a wedged `LeaderManager` reaction, and the leave runs beside the backup flush, ahead of the
    /// sealer flush ([#STOP_BUDGET]). [guess: 2 s, nothing measured it]
    TimeSpan LEADER_DEACTIVATION_BOUND = TimeSpan.timeSpan(2).seconds();
    /// #4419: how long a stop waits for the final metadata snapshots of its storage instances, written beside each other, counted from their
    /// start. Past it the stop goes on and the instance whose write still runs keeps its volume until that write ends ([FinalSnapshots]).
    /// [guess: 5 s; a snapshot of 100k references took 320-435 ms]
    TimeSpan FINAL_SNAPSHOT_STOP_BOUND = TimeSpan.timeSpan(5).seconds();
    /// #4232: how long a stop waits for the config change feed to release its subscriptions, i.e. for a watch callback already
    /// running to return. The callback has its own timeout (`config.watch.callback.timeout`, default 30 s), a runtime value that is no
    /// stop-path bound; past this bound the step is reported and the deactivation behind it still runs. [guess: 2 s, nothing measured it]
    TimeSpan CONFIG_FEED_RELEASE_BOUND = TimeSpan.timeSpan(2).seconds();
    /// #4232 (C-4232-1.am2): how long a stop waits for each HTTP listener (the management server and the app HTTP server, each an HTTP/1.1
    /// and an HTTP/3 pair), which stop beside each other. A healthy stop takes milliseconds: the channels are closed at once and an
    /// in-flight request is cut, not drained (`ServerShutdown`: quiet period 0), so the bound only ends a wedged event loop, where
    /// `ServerShutdown` itself would wait up to 8 s. [guess: 3 s, nothing measured it]
    TimeSpan HTTP_LISTENER_STOP_BOUND = TimeSpan.timeSpan(3).seconds();
    /// #4232: how long a stop waits for the cluster node (consensus engine, topology, QUIC network) to stop. Its parts have no bound
    /// of their own (the engine's stop is queued on its apply worker, a peer connection's close is a blocking `sync`, the QUIC server's
    /// group shutdown has no caller-side bound), so a wedged one held the stop forever; past this bound the step is reported and the
    /// stop ends. Covers the groups' 2 s quiet period with a 2 s margin; tightened from 5 s to pay for [#BACKUP_STOP_REAP_BOUND] (C-4232-STOP), it is a
    /// release-only bound, which the backup flush is not. [guess: 4 s, nothing measured it]
    TimeSpan CLUSTER_NODE_STOP_BOUND = TimeSpan.timeSpan(4).seconds();
    /// C-LC-R1: how long the stop of the node's own components waits for each of them (they are waited for beside each other): a component a
    /// racing `start()` is still starting is torn down by that start, which may take longer; past this bound it is reported as torn down late.
    /// It runs beside the sealer flush and is no longer than [#SEALER_STOP_FLUSH_BOUND], so it costs the budget nothing. [guess: 5 s, that limit]
    TimeSpan COMPONENT_TEARDOWN_STOP_BOUND = TimeSpan.timeSpan(5).seconds();
    /// #4232: the KV store's close joins its dispatcher thread for at most this long, `NotificationDispatcher.JOIN_TIMEOUT_MILLIS`
    /// (pinned by `StopBudgetTest`).
    TimeSpan KV_STORE_CLOSE_BOUND = TimeSpan.timeSpan(5).seconds();

    /// #4232: the declared worst case of `stop()`, derived from the bounds above, never a literal of its own. Beside each other run the
    /// backup stop (the flush, then the reap behind it; started before the quorum is left) and the leave (the leader deactivation beside the node's drain, [#DEPLOYMENT_DRAIN_STOP_BOUND], and the consumers' cursor flush, [#CONSUMER_CURSOR_STOP_FLUSH_BOUND]) followed by the deployment wiring's
    /// close and the sealer flush, itself beside the components' teardowns (started one after the other, `stopNodeComponents`): the longer
    /// of the two counts once, and the step that waits for both ends after it. Every other bounded wait runs after the one before it (`NodeStopSequence`): the config feed release, the HTTP
    /// listeners (beside each other: their bound counts once), `closeShared`, the cluster node and the KV store's close. The final storage snapshots
    /// ([#FINAL_SNAPSHOT_STOP_BOUND]) run beside the first three of these. Only the synchronous
    /// parts of the prologue and of the leave are outside every bound (in-memory but for the drain, which is counted; the margin of each consumer covers the rest): the FSM2 close is NOT in-memory, it waits for
    /// a stalled consumer, for what is left of [#DEPLOYMENT_WIRING_STOP_BOUND] (#4259). What a cut wait was waiting for may
    /// outlive `stop()`, which does not wait for it: a backup git that cannot be killed (reported, #4259), and with it the daemon thread of an
    /// interrupted backup flush, for up to the 60 s git command bound. `Main`'s stop bound and Ember's
    /// per-node bound derive from this plus a margin, and `StopBudgetTest` pins both and that this fits `Main`'s 30 s envelope.
    TimeSpan STOP_BUDGET = StopBudget.oneAfterAnother(List.of(StopBudget.besideEachOther(List.of(StopBudget.oneAfterAnother(List.of(BACKUP_STOP_FLUSH_BOUND,
                                                                                                                                    BACKUP_STOP_REAP_BOUND)),
                                                                                                 StopBudget.oneAfterAnother(List.of(StopBudget.besideEachOther(List.of(LEADER_DEACTIVATION_BOUND,
                                                                                                                                                                       DEPLOYMENT_DRAIN_STOP_BOUND,
                                                                                                                                                                       CONSUMER_CURSOR_STOP_FLUSH_BOUND)),
                                                                                                                                    DEPLOYMENT_WIRING_STOP_BOUND,
                                                                                                                                    StopBudget.besideEachOther(List.of(SEALER_STOP_FLUSH_BOUND,
                                                                                                                                                                       COMPONENT_TEARDOWN_STOP_BOUND)))))),
                                                              StopBudget.besideEachOther(List.of(FINAL_SNAPSHOT_STOP_BOUND,
                                                                                                 StopBudget.oneAfterAnother(List.of(CONFIG_FEED_RELEASE_BOUND,
                                                                                                                                    StopBudget.besideEachOther(List.of(HTTP_LISTENER_STOP_BOUND,
                                                                                                                                                                       HTTP_LISTENER_STOP_BOUND)),
                                                                                                                                    SHARED_SCOPE_CLOSE_BOUND)))),
                                                              CLUSTER_NODE_STOP_BOUND,
                                                              KV_STORE_CLOSE_BOUND));

    /// #1730: how soon a refused (moved-record) ownership write is re-decided.
    TimeSpan OWNERSHIP_REDRIVE_DELAY = TimeSpan.timeSpan(1).seconds();
    /// Declarative stream-consumer ownership poll (#488). No role-change callback is available to a
    /// third party, so partition ownership is polled; matching the reshuffle cadence keeps the
    /// handover window (during which the old and new owner may both deliver) at one tick.
    TimeSpan STREAM_CONSUMER_RECONCILE_INTERVAL = TimeSpan.timeSpan(5).seconds();
    /// Durable-entity ownership reconcile (#345 I1, narrow C). Level-triggered, not event-triggered: a
    /// keyspace is declared when a slice is DEPLOYED, which is not a membership change, so the
    /// stream-side ownership pass (driven off `ReplicaSetController` reconciles) would not fire for it
    /// and the arcs would stay unowned — leaving every entity write refused — until some unrelated
    /// topology change happened to come along. Each tick makes this node's committed per-node keyspace
    /// records equal its locally-declared set (asserting declared keyspaces, pruning retracted or
    /// no-longer-hosted ones) and, on the leader only, mints the arcs' ownership records over each
    /// keyspace's registered hosts; both halves are idempotent, so a steady-state tick commits nothing.
    /// Matched to the reshuffle cadence so an entity arc's owner converges in the same window a stream
    /// partition's does.
    TimeSpan ENTITY_OWNERSHIP_RECONCILE_INTERVAL = TimeSpan.timeSpan(5).seconds();

    /// Where an EVENT-triggered entity reconcile runs (the retract of a keyspace on unload, a committed
    /// registration removal): the shared scheduler, off the caller's thread, with no delay. This is a hand-off
    /// to the same executor the periodic tick runs on, not a timer — the periodic tick stays as the
    /// level-triggered backstop that heals a kick lost to a failed apply.
    Executor ENTITY_RECONCILE_KICK = command -> SharedScheduler.schedule(command,
                                                                         TimeSpan.timeSpan(0).millis());

    /// How often each entity partition folds to a durable checkpoint (#345 I3).
    ///
    /// This is a safety bound, not a tuning knob. A new owner recovers from the checkpoint plus whatever
    /// of the log its own ring still holds, so the interval must stay comfortably INSIDE ring retention —
    /// if the checkpoint falls further behind than the ring reaches back, the records in between are on no
    /// reachable node and the fold refuses rather than serving state missing committed writes. Thirty
    /// seconds against a ring measured in minutes leaves a wide margin; raising it narrows the margin
    /// toward that refusal.
    TimeSpan ENTITY_CHECKPOINT_INTERVAL = TimeSpan.timeSpan(30).seconds();
    /// The entity-timer tick, and therefore the punctuality contract itself: a timer fires at the first
    /// tick at or after its due instant, so this value IS the worst-case lateness a scheduled timer can
    /// see, plus however long its partition goes without a live owner.
    ///
    /// **A constant, deliberately, not a config knob.** #351 promises no punctuality anywhere, so this
    /// choice CREATES the de-facto contract rather than implementing one — and a knob nobody reads would
    /// leave that contract undefined per deployment. It becomes configurable when a real consumer needs a
    /// different value, not before.
    ///
    /// One second is chosen against the consumers this mechanism is for — reservation expiry, saga
    /// timeouts, and similar minutes-scale due times, where a second of lateness is invisible and the
    /// thirty above would be sloppy. **Sub-second punctuality is explicitly not this mechanism's job**: a
    /// deadline measured in milliseconds wants in-memory scheduling, which buys that precision by giving
    /// up durability across an owner change.
    TimeSpan ENTITY_TIMER_INTERVAL = TimeSpan.timeSpan(1).seconds();
    /// #634-4 periodic invariant check — the tri-floor retention invariant is evaluated on every
    /// `/api/storage/retention` read, but a violation nobody polls for must still reach an operator, and
    /// it is not a metric the threshold evaluator (`AlertThresholdEvaluator`) could compare. Five minutes
    /// matches the RetentionEnforcer cadence — the only mover that can newly violate between checks.
    TimeSpan RETENTION_INVARIANT_CHECK_INTERVAL = TimeSpan.timeSpan(5).minutes();

    /// Per-node, restart-stable data dir for the disk-backed stream storage. Derived as a sibling of
    /// the node's artifact disk path (the artifacts/content convention, `StorageConfig.diskPath()`)
    /// suffixed with the node id, so that (a) it lives under the same durable `${data.dir}` mount in
    /// production, (b) it is distinct per node — critical for a multi-node `EmberCluster` running in a
    /// single JVM, which would otherwise share one segment dir and collide on the `latest` snapshot
    /// link and content-addressed blocks — and (c) it is stable across a same-node restart because the
    /// node id is stable, so sealed segments are reclaimed on reboot.
    static Path streamDataDir(AetherNodeConfig config) {
        return streamDataDir(config.storageConfig(), config.self());
    }

    /// #249: [#streamDataDir(AetherNodeConfig)] over the node's storage map, which is the DERIVED one
    /// ([StorageFactory#derivedStorage], applied once in `Main`): a shared-only `artifacts` reads its derived default
    /// path here, never the blank path of its raw configuration.
    static Path streamDataDir(Map<String, StorageConfig> storage, NodeId self) {
        var artifactsConfig = Option.option(storage.get("artifacts")).or(StorageConfig.storageConfig());

        return Path.of(artifactsConfig.diskPath())
                   .resolveSibling("stream-segments")
                   .resolve(self.id());
    }

    /// The per-node stream WAL BASE directory (#634-3): the `streams` storage instance's explicit
    /// `wal_path` when set, else the derived pre-#634-3 sibling (`<streamDataDir>/wal`). The node-id
    /// suffix on the explicit path keeps co-located nodes (EmberCluster, containers sharing a mount)
    /// from ever sharing one WAL dir — the same invariant `streamDataDir` enforces, independent of
    /// operator input.
    static Path streamWalBaseDir(AetherNodeConfig config) {
        return streamWalBaseDir(config.storageConfig(), config.self());
    }

    /// #249: [#streamWalBaseDir(AetherNodeConfig)] over the node's derived storage map, as [#streamDataDir(Map, NodeId)].
    static Path streamWalBaseDir(Map<String, StorageConfig> storage, NodeId self) {
        var streamsConfig = Option.option(storage.get("streams")).or(StorageConfig.storageConfig());

        return effectiveWalBase(streamsConfig, self, streamDataDir(storage, self).resolve("wal"));
    }

    /// The pure wal-path decision, package-visible so the SUFFIX invariant is pinned (review m10
    /// verdict: required): an explicit `wal_path` is ALWAYS suffixed with the node id — two co-located
    /// nodes sharing one WAL directory is corruption, and this is the one line keeping that
    /// independent of operator input. The derive branch passes the pre-#634-3 path through verbatim.
    static Path effectiveWalBase(StorageConfig streamsConfig, NodeId self, Path derivedWalDir) {
        return streamsConfig.hasExplicitWalPath()
               ? Path.of(streamsConfig.walPath()).resolve(self.id())
               : derivedWalDir;
    }

    /// #634 item 2 — the WAL boot gate of a production boot. An unwritable WAL dir
    /// without the explicit non-durable opt-in REFUSES BOOT: the old behaviour — one WARN, then every
    /// publish acks with no fsync — silently converted "durable entity" into "in-memory entity".
    ///
    /// It runs in [#takeStorageIdentity], after the volume is taken, because it creates the directory. Without an id the node keeps no
    /// WAL, so there is nothing to check and nothing is created (#3923).
    ///
    /// Enforced for a production boot only, deliberately: a node constructed directly
    /// (Forge, tests, embedded harnesses) keeps the degrade-with-WARN in
    /// [StorageAssembly#createStorageSetups] — those are exactly the explicitly-best-effort deployments the opt-in
    /// exists for.
    static Result<Unit> verifyWalBootable(AetherNodeConfig config, Option<StorageIdentityLock> identity) {
        return identity.fold(Result::unitResult, _ -> requireWalDirectory(streamWalBaseDir(config)));
    }

    private static Result<Unit> requireWalDirectory(Path walDir) {
        return decideWalAvailability(walDir, createStreamDirectory(walDir), nonDurableStreamsAllowed()).mapToUnit();
    }

    /// #1567 F12/N2 — the durable-block counterpart of [#verifyWalBootable], at the same point of a production boot, and likewise
    /// skipped without an id. The `streams` instance's local-disk tier lives in `<streamDataDir>/segments`; when it cannot be
    /// created the instance is built from memory and the in-memory DHT tier alone, where every seal refuses
    /// (`StorageError.NoDurableTier`) -- so nothing is ever "sealed" into RAM and the WAL is never truncated
    /// past it, but sealing stops and the WAL grows without bound. A node must not boot silently into that
    /// state: without the same explicit non-durable opt-in, boot is refused. Directly constructed nodes
    /// (Forge, Ember, tests) keep the loud degrade, exactly as the WAL gate does.
    static Result<Unit> verifyStreamSegmentsBootable(AetherNodeConfig config, Option<StorageIdentityLock> identity) {
        return identity.fold(Result::unitResult,
                             _ -> requireSegmentsDirectory(streamDataDir(config).resolve("segments")));
    }

    private static Result<Unit> requireSegmentsDirectory(Path segmentsDir) {
        return decideSegmentsAvailability(segmentsDir, createStreamDirectory(segmentsDir), nonDurableStreamsAllowed());
    }

    /// A node without a storage id writes nothing to the volume, so its scan leaves no marker there (#3923).
    @Contract
    private static void reportAbandonedStreamData(OperatorWarningSink sink,
                                                  AetherNodeConfig config,
                                                  StorageIdentityLock.Outcome storageIdentity) {
        var streamDir = streamDataDir(config);
        var walDir = streamWalBaseDir(config);
        var self = config.self().id();

        switch (storageIdentity) {
            case StorageIdentityLock.Outcome.Identified(var lock) -> AbandonedStreamData.check(sink,
                                                                                               streamDir,
                                                                                               walDir,
                                                                                               self,
                                                                                               lock.writerGate());
            case StorageIdentityLock.Outcome.WithoutId _ -> AbandonedStreamData.checkWithoutStorageId(sink,
                                                                                                      streamDir,
                                                                                                      walDir,
                                                                                                      self);
        }
    }

    /// Every stream directory a node creates -- the WAL base and `segments/` -- is created with its entry
    /// forced in its parent (#1602 N1): the files made durable inside it later are only as durable as the
    /// directory entry that names it. The gates run first, so they are the ones that create them.
    static Result<Unit> createStreamDirectory(Path dir) {
        return FileOps.createDirectoriesDurable(dir).mapToUnit();
    }

    /// The pure decision, package-visible for [#verifyStreamSegmentsBootable]'s test.
    static Result<Unit> decideSegmentsAvailability(Path segmentsDir, Result<Unit> probe, boolean allowNonDurable) {
        return probe.fold(cause -> allowNonDurable
                                   ? Result.unitResult()
                                   : StorageFactory.StreamDiskTierUnavailable.streamDiskTierUnavailable(segmentsDir,
                                                                                                        cause.message())
                                                                             .result(),
                          _ -> Result.unitResult());
    }

    /// The #492-class killer (#634 structural follow-up): every ROUTED `Message.Wired` type must have
    /// a codec at boot, or the node REFUSES to start — the alternative, lived twice, is a generated
    /// codec registry that exists but was never aggregated, so every message of that type silently
    /// vanishes at the transport (runs 2–5 burned on exactly this, with zero log lines until the
    /// encode path was made loud). `Message.Local` types are structurally exempt — the sealed
    /// hierarchy is the discriminator, so no exemption list can rot. The check accepts a
    /// supertype-fallback resolution (`hasCodecFor` semantics), so it proves "SOME codec resolves",
    /// not "this type's own generated codec is aggregated" — the realistic #492 shape (a whole
    /// unaggregated registry) is caught because the family's types vanish together, while a NEW
    /// subtype of an already-aggregated family would boot and encode through a registered supertype:
    /// a narrower residual, recorded here. Accumulates ALL missing types so
    /// one boot failure reports the whole set. Known limit, recorded deliberately: this covers types
    /// this node ROUTES (receives); a Wired type only ever SENT and never routed locally is not seen
    /// here — the transport-side loud encode failure is the net under that gap.
    static Result<Unit> verifyRoutedTypesEncodable(List<? extends MessageRouter.Entry<?>> entries, SliceCodec codec) {
        var missing = entries.stream()
                             .flatMap(AetherNode::routedClasses)
                             .distinct()
                             .filter(Message.Wired.class::isAssignableFrom)
                             .filter(type -> !codec.hasCodecFor(type))
                             .map(Class::getName)
                             .sorted()
                             .toList();

        return missing.isEmpty()
               ? Result.unitResult()
               : Causes.cause("routed wire type(s) have NO registered codec — messages of these types would"
                             + " silently vanish at the transport (the #492 class): " + String.join(", ", missing)
                             + ". A generated *CodecsNode registry probably exists but is not aggregated into"
                             + " NodeCodecs.").result();
    }

    /// Failed-boot-guard cleanup for single-JVM hosts: discard the periodic-task thunks this assembly
    /// deferred (#644 — nothing was scheduled yet at guard time, so a refused node leaves nothing
    /// ticking on the JVM-global scheduler; pre-#644 this raced to cancel timers already armed, the
    /// #499 zombie class), stop the started samplers, and cancel the two CONSTRUCTOR-armed cleanup
    /// ticks the deferral cannot reach (#644's outside-the-list finding): `SliceInvoker`'s
    /// stale-invocation sweep and `AdaptiveSampler`'s rate recalculation arm in their constructors,
    /// their stop hooks are reached on the NORMAL path by `stop()`, and before this line they leaked
    /// forever on exactly this failure path. (The third constructor-armed site, `RabiaEngine`'s
    /// phase cleanup, is reachable only through `clusterNode.stop()` — a never-started cluster stack
    /// teardown this guard deliberately does not attempt; recorded on #644.) Mirrors the head of
    /// `stop()`.
    @Contract
    private static void cancelArmedWork(PeriodicTasks periodicTasks,
                                        PresenceSampler presenceSampler,
                                        CoreAbsenceDetector coreAbsenceDetector,
                                        SliceInvoker sliceInvoker,
                                        ObservabilityBaseline observabilityBaseline) {
        periodicTasks.cancel();
        presenceSampler.stop();
        coreAbsenceDetector.stop();
        sliceInvoker.stop();
        observabilityBaseline.sampler().onPresent(AdaptiveSampler::stop);
    }

    /// Typed extraction (a raw `Entry` here erases `entries()` to a raw Stream and the tuple to
    /// `Object`): each route entry's registered message classes, widened to `Class<?>`.
    private static Stream<Class<?>> routedClasses(MessageRouter.Entry<?> entry) {
        return entry.entries()
                    .map(tuple -> (Class<?>) tuple.first());
    }

    /// The decision, separated from the probe and the abort so the gate is directly testable: the boot
    /// guard is the part most likely to be "simplified" into a silent-degrade regression.
    static Result<Option<Path>> decideWalAvailability(Path walDir, Result<Unit> probe, boolean allowNonDurable) {
        return probe.fold(cause -> allowNonDurable
                                   ? Result.success(walDisabled(walDir, cause))
                                   : walUnavailable(walDir, cause),
                          _ -> Result.success(Option.some(walDir)));
    }

    private static Result<Option<Path>> walUnavailable(Path walDir, Cause cause) {
        return Causes.cause("stream WAL directory " + walDir
                           + " is not writable (" + cause.message()
                           + ") — refusing to boot: streams on this node would ack writes with NO fsync,"
                           + " silently converting durable entities into in-memory ones. Fix the mount, or"
                           + " opt in to non-durable streams explicitly with -Daether.allowNonDurableStreams=true"
                           + " (env AETHER_ALLOW_NON_DURABLE_STREAMS=true) for best-effort dev/Forge profiles").result();
    }

    private static boolean nonDurableStreamsAllowed() {
        return Boolean.getBoolean("aether.allowNonDurableStreams") || "true".equalsIgnoreCase(System.getenv("AETHER_ALLOW_NON_DURABLE_STREAMS"));
    }

    static Option<Path> walDisabled(Path walDir, Cause cause) {
        LOG.warn("Stream WAL disabled ({} not writable): {} — streaming runs non-crash-durable (in-memory tail)"
                + " [explicitly allowed by aether.allowNonDurableStreams]",
                 walDir,
                 cause.message());

        return Option.none();
    }

    /// #1730: what the leader's ownership writer reads besides the committed record — the live placement members and
    /// the placement a first record's ISR is minted from — both from the stream controller.
    static StreamPartitionOwnershipWriter.IsrInputs streamIsrInputs(AtomicReference<ReplicaSetController> controllerRef) {
        return new StreamPartitionOwnershipWriter.IsrInputs() {
            @Override
            public List<NodeId> liveMembers() {
                return Option.option(controllerRef.get())
                             .map(ReplicaSetController::reconciledMembers)
                             .or(List.of());
            }

            @Override
            public List<NodeId> initialIsr(String stream, int partition, NodeId owner) {
                return Option.option(controllerRef.get())
                             .map(controller -> controller.placementWithOwner(stream, partition, owner))
                             .or(List.of(owner));
            }
        };
    }

    /// #265 increment 5: the live replica catch-up view for the release gate + slot completion, read from the
    /// [ReplicaRegistry]. `caughtUpReplicaCount` is the number of OTHER (non-self) replicas of the current
    /// registered replica set that have reached CAUGHT_UP (the release catch-up gate compares it against the
    /// effective, clamped RF); `selfCaughtUp` is whether THIS node has finished backfilling the partition (so
    /// its reshuffle slot may free). Self is excluded from the count so the "≥ RF caught-up remain AFTER I
    /// release" invariant holds regardless of whether the controller has already unregistered self.
    ///
    /// The OTHERS count goes through [ReplicaRegistry#freshPeersFor], which additionally requires each peer to
    /// be within the configured lag bound of the freshest peer watermark. `CAUGHT_UP` never downgrades, so a
    /// peer that stopped acking stays CAUGHT_UP forever; counting it raw let an owner release its ring
    /// believing enough replicas were caught up when they had frozen. That method is shared with
    /// `ForwardingReadRouter` on purpose — a guard applied at one reader and not the other is the same
    /// half-applied fix that left #590 live at the placement grain.
    ///
    /// `selfCaughtUp` stays on the RAW state: a node never acks itself, so its own descriptor keeps the
    /// `SYNCING` / `-1` seed (#593) and its `CAUGHT_UP` comes from backfill completion, not the ack path.
    /// Lag-checking a self row would report staleness on a healthy owner.
    static StreamPartitionManager.ReplicaCatchupSource.CatchupView streamCatchupView(ReplicaRegistry registry,
                                                                                     NodeId self,
                                                                                     String stream,
                                                                                     int partition) {
        var replicas = registry.replicasFor(stream, partition);
        var caughtUpOthers = registry.freshPeersFor(stream, partition, self).size();
        var selfCaughtUp = replicas.stream()
                                   .anyMatch(descriptor -> descriptor.nodeId()
                                                                     .equals(self) && descriptor.state() == ReplicationState.CAUGHT_UP);

        return new StreamPartitionManager.ReplicaCatchupSource.CatchupView(caughtUpOthers, selfCaughtUp);
    }

    /// #1230: the committed `StreamPartitionOwnershipValue.owner` of `(stream, partition)` when it names a node
    /// OTHER than self — the node an application append must go to instead. Empty when self is the committed
    /// owner or no ownership is committed.
    private static Option<NodeId> remoteCommittedOwner(CommittedStreamOwnerSource source,
                                                       NodeId self,
                                                       String stream,
                                                       int partition) {
        return source.committedOwner(stream, partition)
                     .map(CommittedStreamOwnerSource.CommittedOwner::owner)
                     .filter(owner -> !owner.equals(self));
    }

    /// The two views of committed stream-partition ownership, and which consumer gets which (#1230 ruling 3).
    ///
    /// `writeAuthority` is the RAW committed `StreamPartitionOwnershipValue`: it gates application appends
    /// ([#writeAdmission]) and validates replication senders. `routing` is the #568 liveness-filtered view
    /// ([#committedOwnerStillAlive]): it drives backfill self-election and the release guard, where treating a
    /// dead holder as absent is what unwedges the partition. Liveness is a local verdict, not a fence — fed to
    /// the write side, the filtered view would read an owner this node's SWIM view has marked DEPARTED (while
    /// it is in fact alive, e.g. partitioned away) or has not yet seen (a join or restart) as "absent", which
    /// admission admits, so a second writer would append while the first still writes. A merely SUSPECT owner
    /// is not dropped by the filter (`countedMembers` is MEMBER + SUSPECT). A dead owner's partition is
    /// unwedged for writes only when the leader commits a new ownership record; until then appends fail with
    /// the retryable `NotOwnerAppend`.
    record StreamOwnershipViews(CommittedStreamOwnerSource writeAuthority, CommittedStreamOwnerSource routing) {
        public static StreamOwnershipViews streamOwnershipViews(CommittedStreamOwnerSource committed,
                                                                MembershipFsm membershipFsm) {
            return new StreamOwnershipViews(committed, liveOnly(committed, membershipFsm));
        }

        /// Application-append admission over [#writeAuthority]: the committed owner when it is not `self`.
        public StreamPartitionManager.OwnerWriteAdmission writeAdmission(NodeId self) {
            return (stream, partition) -> remoteCommittedOwner(writeAuthority, self, stream, partition);
        }

        private static CommittedStreamOwnerSource liveOnly(CommittedStreamOwnerSource committed,
                                                           MembershipFsm membershipFsm) {
            return (stream, partition) -> liveOwner(committed.committedOwner(stream, partition), membershipFsm);
        }

        private static Option<CommittedStreamOwnerSource.CommittedOwner> liveOwner(Option<CommittedStreamOwnerSource.CommittedOwner> committed,
                                                                                   MembershipFsm membershipFsm) {
            return committed.filter(owner -> committedOwnerStillAlive(membershipFsm, owner.owner()));
        }
    }

    /// Whether a committed stream-partition owner is still a live cluster member (#568).
    ///
    /// Committed stream ownership has no relinquish path other than the owner releasing it, so a record
    /// whose holder has died outlives it indefinitely and wedges the partition — see the wiring comment on
    /// `streamCommittedOwnerSource`. Treating a dead holder's record as absent is what lets HRW ownership
    /// take effect, and it closes the class: any partition whose committed owner dies is otherwise exposed.
    ///
    /// [`MembershipFsm#countedMembers`] is the correct set on two counts. It is ROLE-BLIND — a stream owner
    /// may be a worker, so the core-scoped projection would wrongly evict worker-owned partitions. And it is
    /// MEMBER + SUSPECT — a transient SUSPECT keeps its ownership (ownership must not flap on a link
    /// wobble), while only a confirmed DEAD member, already removed from the counted set, releases it.
    ///
    /// **Empty membership means "cannot judge", not "nobody is alive".** During the boot window the FSM has
    /// no members; answering `false` there would reject every committed owner and reintroduce exactly the
    /// #491 F4 self-promote the gate exists to prevent. Absent evidence, the record stands.
    /// Package-private rather than private so the #568 semantics — including the boot-window guard — are
    /// directly testable; the boot guard is the part most likely to be "simplified" into a regression.
    static boolean committedOwnerStillAlive(MembershipFsm membershipFsm, NodeId owner) {
        var counted = membershipFsm.countedMembers();

        return counted.isEmpty() || counted.contains(owner);
    }

    /// The re-arm half of [#STREAM_OWNERSHIP_RETRY_BASE]: counts consecutive failed ownership batch writes and, on each
    /// failure, hands the reconcile trigger to `schedule` with the backed-off delay. One instance per node.
    record StreamOwnershipRetry(AtomicInteger consecutiveFailures,
                                BiConsumer<Runnable, TimeSpan> schedule,
                                Runnable reconcile) {
        public static StreamOwnershipRetry streamOwnershipRetry(BiConsumer<Runnable, TimeSpan> schedule,
                                                                Runnable reconcile) {
            return new StreamOwnershipRetry(new AtomicInteger(), schedule, reconcile);
        }

        /// Doubles from the base per consecutive failure, capped.
        static TimeSpan delayAfter(int consecutiveFailures) {
            var doubled = STREAM_OWNERSHIP_RETRY_BASE.millis() << Math.min(consecutiveFailures, 16);

            return TimeSpan.timeSpan(Math.min(doubled, STREAM_OWNERSHIP_RETRY_CAP.millis())).millis();
        }

        /// #1730: a write that applied may still be a REFUSED guarded transaction (an owner committed an ISR change
        /// first). That is not a failure to back off from: the decision is re-made against the record that won.
        @Contract
        public void settled(long refused) {
            consecutiveFailures.set(0);
            if (refused > 0) {
                LOG.debug("{} stream ownership write(s) refused on a moved record; re-deciding", refused);
                schedule.accept(reconcile, OWNERSHIP_REDRIVE_DELAY);
            }
        }

        /// #2654: the writer refused the pass before minting (the life's incarnation is not committed). Nothing else
        /// re-runs it once the commit lands, so the reconcile is re-armed, backed off like a failure.
        @Contract
        public void refused(Cause cause) {
            var delay = delayAfter(consecutiveFailures.getAndIncrement());

            LOG.debug("Stream ownership pass refused: {} — reconcile re-armed in {}", cause.message(), delay);
            schedule.accept(reconcile, delay);
        }

        @Contract
        public void failed(int moved, Cause cause) {
            var delay = delayAfter(consecutiveFailures.getAndIncrement());

            LOG.warn("Stream ownership batch write for {} moved partition(s) failed: {} — reconcile re-armed in {}",
                     moved,
                     cause.message(),
                     delay);
            schedule.accept(reconcile, delay);
        }
    }

    /// The one hook every stream-placement input trigger ends in. No-op until the controller is bound.
    @Contract
    static void reconcileReplicaSet(AtomicReference<ReplicaSetController> controllerRef) {
        Option.option(controllerRef.get()).onPresent(ReplicaSetController::reconcile);
    }

    /// Periodic activation level-heal tick (see [#NDM_ACTIVATION_RECONCILE_INTERVAL]). Gated on a
    /// LIVE consensus-active sample (`clusterNode::isActive`, the SAME accessor the readiness pong
    /// and leader election use) so it only acts when this node IS in quorum: a dropped ACTIVE edge
    /// then surfaces as NDM still Dormant, and `reconcileActivation()` re-dispatches the missing
    /// `QuorumEstablished`. No-op when consensus is not active (correctly Dormant) or once NDM has
    /// activated.
    @Contract
    static void reconcileNodeActivation(BooleanSupplier consensusActive, NodeDeploymentManager nodeDeploymentManager) {
        if (!consensusActive.getAsBoolean()) {
            return;
        }

        nodeDeploymentManager.reconcileActivation();
    }

    /// #1555: a partition whose owner promotion waits for an operator (a divergent peer, or members unreachable
    /// past the alarm window). The gate raises each distinct block once.
    ///
    /// #1431: a peer whose event exceeds its read cap is raised as its own CRITICAL operator warning (a log line plus
    /// a cluster event), naming the partition, the peer and the offset — never as an unreachable member.
    /// An owner-promotion block as an operator event, and its end as the recovery (#1937). The oversized-event refusal and the
    /// members-unreachable wait each raise on a transition and recover on the opposite one (flood-guarded by the sink); the other
    /// blocks stay a WARN and the partition status read until #1574 gives them a code.
    /// What `GET /api/v1/cluster/provisioning` reports for the leader: the decision snapshot with the manager's circuit, last failure
    /// and current inventory wait. Package-private so that the hand-off of each to the endpoint can be pinned.
    static ProvisioningDiagnostics provisioningDiagnosticsOf(LeaderReconciler.ProvisioningDecisionSnapshot decision,
                                                             ClusterTopologyManager manager) {
        return new ProvisioningDiagnostics(decision,
                                           manager.circuitBreakerState(),
                                           manager.circuitBreakerStates(),
                                           manager.lastProvisionFailure(),
                                           manager.inventoryWait(),
                                           manager.inventoryWaits());
    }

    private static Result<AetherNode> assembleNode(AetherNodeConfig config,
                                                   MessageRouter.DelegateRouter delegateRouter,
                                                   KVStore<AetherKey, AetherValue> kvStore,
                                                   SliceRegistry sliceRegistry,
                                                   DeferredSliceInvokerFacade deferredInvoker,
                                                   RabiaNode<KVCommand<AetherKey>> clusterNode,
                                                   RabiaMetricsCollector rabiaMetricsCollector,
                                                   Serializer serializer,
                                                   Deserializer deserializer,
                                                   SliceCodec nodeCodec,
                                                   DHTNode dhtNode,
                                                   OwnershipEpochHighWater ownershipEpochHighWater,
                                                   LeaderTerm leaderTerm,
                                                   EpochSources epochSources,
                                                   HlcClock hlcClock,
                                                   GenerationSnapshotSource snapshotSource,
                                                   AtomicReference<MembershipFsm> membershipFsmRef,
                                                   AtomicReference<ClusterSyncCollector> metricsCollectorRef,
                                                   org.pragmatica.cluster.node.rabia.SyncHoldRegistry syncHoldRegistry,
                                                   Runnable jvmExit,
                                                   Runnable identityRefusedExit,
                                                   Runnable gossipKeyDivergedExit,
                                                   Option<EncryptionKeyring> storageKeyring,
                                                   StorageIdentityLock.Outcome storageIdentity,
                                                   OpenedStorage opened,
                                                   long bootToken,
                                                   ClusterEventsLimits clusterEventsLimits,
                                                   StreamMemoryBudget streamMemoryBudget,
                                                   NodeReactors reactors,
                                                   KvDispatchOperatorEvents kvDispatchEvents) {
        // D1-react (KVStore dispatcher design §3.5 R5): the react gate reads this node's engine from here on.
        reactors.bindEngine(clusterNode::isEngineStopRequested);
        clusterNode.leaderManager().installReactExecutor(reactors.executor("LeaderManager"));
        // R3 (v-2653 F3): a LeaderChange raised inside a replay burst carries the replay bit across the react hand-off.
        clusterNode.leaderManager().installReplaySource(kvStore::isReplaying);
        // #329: leader-pinned task-group ownership is gated on consensus catch-up. A freshly
        // elected replacement leader whose Rabia log is still draining (isPendingCatchUp) is
        // isActive but not caught up; granting it ownership funnels every leader-pinned op
        // through a wedged node (synchronous node.apply().await stalls -> 503). The gate withholds
        // ownership (notAssigned -> HttpForwarder 3x200ms re-resolution retry) only while lagging
        // and only for a bounded window, so it can never become a permanent no-owner wedge.
        // Shared by both taskGroupOwnerResolver sites below (the AppHttpServer wiring var and the
        // ManageableNode.taskGroupOwnerResolver() override).
        var leaderCatchUpGate = LeaderCatchUpGate.leaderCatchUpGate(config.self(),
                                                                    () -> clusterNode.leaderManager()
                                                                                     .leader(),
                                                                    clusterNode::isPendingCatchUp);
        var dhtNetwork = DhtAssembly.dhtNetwork(new DhtAssembly.DhtNetworkInputs(config,
                                                                                 clusterNode,
                                                                                 dhtNode,
                                                                                 membershipFsmRef));
        // #499 zombie fix + #644 arming fix: every periodic SharedScheduler task this node wants is
        // DEFERRED here as an arming thunk, armed only once cluster formation resolves in start(),
        // and cancelled first in stop(). SharedScheduler is JVM-global, so an uncancelled fixed-rate
        // task outlives the node and keeps operating against torn-down state — the in-JVM killed-node
        // zombie backfill loop that mimicked the #499 RF-restoration deadlock in the forge harness.
        // And a task armed at ASSEMBLY runs on a node that was never started (#642's evidence run:
        // two held-back Ember nodes, 274 snapshot ticks each) — see PeriodicTasks for the contract.
        var periodicTasks = PeriodicTasks.periodicTasks();
        var dhtClientsOut = DhtAssembly.dhtClients(new DhtAssembly.DhtClientsInputs(config, kvStore, dhtNode, dhtNetwork));
        var baseDhtClient = dhtClientsOut.baseDhtClient();
        var dhtClient = dhtClientsOut.dhtClient();
        var cacheDhtConfig = dhtClientsOut.cacheDhtConfig();
        var cacheDhtClient = dhtClientsOut.cacheDhtClient();
        var dhtClientOption = dhtClientsOut.dhtClientOption();
        var storageSetupsResult = StorageAssembly.createStorageSetups(new StorageAssembly.CreateStorageSetupsInputs(config,
                                                                                                                    storageKeyring,
                                                                                                                    dhtClientOption,
                                                                                                                    storageIdentity));

        if (storageSetupsResult.isFailure()) {
            return storageSetupsResult.map(ignored -> null);
        }

        var storageSetups = storageSetupsResult.fold(_ -> null, setups -> setups);

        storageSetups.values().forEach(setup -> opened.storage(setup.instance()::shutdown));
        var artifactStorageOut = StorageAssembly.artifactStorage(new StorageAssembly.ArtifactStorageInputs(config,
                                                                                                           kvStore,
                                                                                                           clusterNode,
                                                                                                           dhtClient,
                                                                                                           storageSetups));
        var streamStorageSetup = artifactStorageOut.streamStorageSetup();
        var contentStorage = artifactStorageOut.contentStorage();
        var artifactStore = artifactStorageOut.artifactStore();
        var repositories = artifactStorageOut.repositories();
        var resourceProviderFacadeOut = SliceRuntimeAssembly.resourceProviderFacade(new SliceRuntimeAssembly.ResourceProviderFacadeInputs(config));
        var sharedLibraryLoader = resourceProviderFacadeOut.sharedLibraryLoader();
        var resourceProviderSetupResult = resourceProviderFacadeOut.resourceProviderSetupResult();

        if (resourceProviderSetupResult.isFailure()) {
            return resourceProviderSetupResult.map(ignored -> null);
        }

        var resourceProviderSetup = resourceProviderSetupResult.fold(_ -> null, setup -> setup);
        // #774: committed config changes reach `Watched`/`Live` subscriptions through this feed; the slice store
        // releases a slice's subscriptions when the slice is unloaded.
        var configChangeFeed = DefaultConfigChangeFeed.defaultConfigChangeFeed(kvStore::committedRevision,
                                                                               DefaultConfigChangeFeed.readProtocolOver(resourceProviderSetup.dynamicProvider()),
                                                                               DefaultConfigChangeFeed.callbackTimeoutFrom(resourceProviderSetup.nodeComposite()));
        var sliceStore = SliceRuntimeAssembly.sliceStore(new SliceRuntimeAssembly.SliceStoreInputs(config,
                                                                                                   sliceRegistry,
                                                                                                   deferredInvoker,
                                                                                                   nodeCodec,
                                                                                                   repositories,
                                                                                                   sharedLibraryLoader,
                                                                                                   resourceProviderSetup,
                                                                                                   Option.some(configChangeFeed)));
        var dhtRebalancingOut = DhtAssembly.dhtRebalancing(new DhtAssembly.DhtRebalancingInputs(dhtNode, dhtNetwork));
        var dhtRebalancer = dhtRebalancingOut.dhtRebalancer();
        var departingSendersRef = dhtRebalancingOut.departingSendersRef();
        var dhtAntiEntropy = dhtRebalancingOut.dhtAntiEntropy();
        var dhtTopologyListener = dhtRebalancingOut.dhtTopologyListener();
        var switchableCluster = SwitchableClusterNode.switchableClusterNode(clusterNode);
        var dhtSettlementOut = DhtAssembly.dhtSettlement(new DhtAssembly.DhtSettlementInputs(config,
                                                                                             delegateRouter,
                                                                                             kvStore,
                                                                                             clusterNode,
                                                                                             dhtNode,
                                                                                             membershipFsmRef,
                                                                                             switchableCluster));
        var dhtSettlement = dhtSettlementOut.dhtSettlement();
        var dhtWriterStaleWatch = dhtSettlementOut.dhtWriterStaleWatch();
        var corePeerIds = config.topology()
                                .coreNodes()
                                .stream()
                                .map(NodeInfo::id)
                                .filter(id -> !id.equals(config.self()))
                                .collect(Collectors.toSet());
        var forwardingClusterNode = WorkerHierarchyAssembly.workerSwitch(new WorkerHierarchyAssembly.WorkerSwitchInputs(config,
                                                                                                                        clusterNode,
                                                                                                                        switchableCluster,
                                                                                                                        corePeerIds));

        record aetherNode(org.pragmatica.aether.worker.metadata.WorkerMetadataChannel workerMetadataChannel,
                          Option<org.pragmatica.cluster.replica.ReplicaFeedClient<AetherKey, AetherValue>> replicaClient,
                          AetherNodeConfig config,
                          MessageRouter.DelegateRouter router,
                          KVStore<AetherKey, AetherValue> kvStore,
                          OwnershipEpochHighWater ownershipEpochHighWaterInstance,
                          SliceRegistry sliceRegistry,
                          SliceStore sliceStore,
                          DefaultConfigChangeFeed configChangeFeed,
                          RabiaNode<KVCommand<AetherKey>> clusterNode,
                          Fn1<Result<NodeId>, TaskGroup> taskGroupOwnerResolver,
                          SwitchableClusterNode<KVCommand<AetherKey>> switchableCluster,
                          NodeDeploymentManager nodeDeploymentManager,
                          ClusterDeploymentManager clusterDeploymentManager,
                          EndpointRegistry endpointRegistry,
                          HttpRouteRegistry httpRouteRegistry,
                          ClusterSyncCollector metricsCollector,
                          ClusterSyncScheduler metricsScheduler,
                          DeploymentMetricsCollector deploymentMetricsCollector,
                          DeploymentMetricsScheduler deploymentMetricsScheduler,
                          ControlLoop controlLoop,
                          WorkerMetricsAggregator workerMetricsAggregator,
                          SliceInvoker sliceInvoker,
                          InvocationHandler invocationHandler,
                          BlueprintService blueprintService,
                          MavenProtocolHandler mavenProtocolHandler,
                          ArtifactStore artifactStore,
                          InvocationMetricsCollector invocationMetrics,
                          DecisionTreeController controller,
                          DeploymentManager deploymentManager,
                          AlertManager alertManager,
                          InvocationTraceStore traceStore,
                          LogLevelRegistry logLevelRegistry,
                          Option<DynamicConfigManager> dynamicConfigManager,
                          AppHttpServer appHttpServer,
                          RollbackManager rollbackManager,
                          ScheduledTaskManager scheduledTaskManager,
                          ComprehensiveSnapshotCollector snapshotCollector,
                          ArtifactMetricsCollector artifactMetricsCollector,
                          DeploymentMap deploymentMap,
                          ClusterEventAggregator eventAggregator,
                          StreamPartitionManager streamPartitionManager,
                          ConsensusBatchCounters consensusBatchCounters,
                          SegmentIndex streamSegmentIndex,
                          StreamReadRouter streamReadRouter,
                          StreamWriteRouter streamWriteRouter,
                          ConsumerGroupCoordinator consumerGroupCoordinator,
                          ConsumerGroupRegistry consumerGroupRegistry,
                          StreamConsumerManager streamConsumerManager,
                          Option<ProjectionNodeSupport> projectionNodeSupport,
                          StreamNamespacesService streamNamespacesService,
                          Map<String, StorageFactory.StorageSetup> storageSetups,
                          Option<StorageIdentityLock> storageLock,
                          StorageMaintenanceDriver storageMaintenanceDriver,
                          ClusterTopologyManager clusterTopologyManagerInstance,
                          EventLoopMetricsCollector eventLoopMetricsCollector,
                          CoreSwimHealthDetector swimHealthDetector,
                          PresenceSampler presenceSampler,
                          LeaderReconciler leaderReconciler,
                          MembershipFsm membershipFsm,
                          QuorumLossDetector quorumLossDetector,
                          CoreAbsenceDetector coreAbsenceDetector,
                          TransitionJournal transitionJournal,
                          Consumer<Promise<Unit>> startSwimTrigger,
                          // #4241: the one record reads the management server through the reference the management assembly sets, so every stop
                          // (shutdown callback, Main, Ember, management API) stops it; there is no second record carrying it.
                          AtomicReference<Option<ManagementServer>> managementServerRef,
                          Option<DiscoveryProvider> discoveryProvider,
                          Option<CertificateRenewalScheduler> certRenewalScheduler,
                          InFlightRequestTracker inFlightRequestTracker,
                          NodeLifecycle nodeLifecycle,
                          HlcClock hlcClock,
                          Option<DHTClient> dhtClient,
                          Option<DHTNode> dhtNode,
                          Supplier<AetherValue.ClusterPhase> clusterPhaseSupplier,
                          Supplier<Epoch> currentGenerationEpochSupplier,
                          // #642 stop-hook audit: components that arm work on the process-wide
                          // SharedScheduler on behalf of THIS node and had no reachable cancel path.
                          // They are carried here for the sole purpose of being quiesced in stop() —
                          // an uncancelled one keeps acting for a node that no longer exists, and in a
                          // shared JVM its effects land on the next incarnation of the same id.
                          ObservabilityBaseline observabilityBaseline,
                          SpokesmanPingLoop spokesmanPingLoop,
                          AtomicReference<GovernorAnnouncer> governorAnnouncerHolder,
                          // #3159: the leader's observed community liveness, served as the live-member count under every engine.
                          CommunityLivenessView communityLiveness,
                          RetentionEnforcer streamRetentionEnforcer,
                          SegmentSealer streamSegmentSealer,
                          StreamConsumerRuntime streamConsumerRuntime,
                          long startTimeMs,
                          AtomicLong swimBootAt,
                          PeriodicTasks periodicTasks,
                          Option<KvBackupService> kvBackupService,
                          LeaderTerm leaderTerm,
                          // #932: the stream replica-set controller and backfill executor own one
                          // thread each per node; neither had a close on the stop path.
                          Runnable streamReplicationShutdown,
                          // #1968: ends a backup-less leader's open backup-config-missing alert before the event layer stops.
                          Runnable backupCoordinatorStop,
                          // #903: the provider whose shared (unattributed) scope only node shutdown
                          // can close.
                          Option<SpiResourceProvider> spiResourceProvider,
                          NodeReplacementService nodeReplacementService,
                          UpgradeRunService upgradeRunService,
                          StoragePrefetchChannel prefetchChannel,
                          // Phase-3 design 8.3: the one place the engine-dependent hooks are bound; stopped with the node.
                          DeploymentWiring deploymentWiring,
                          NodeReactors reactors,
                          LeaderDeactivation leaderDeactivation,
                          long bootToken,
                          // #4229: one stop per node. The first stop() claims it atomically before any step runs; every later stop() joins the
                          // completion that stop resolves, so a teardown of a node the abort path already stopped re-runs nothing and waits on no bound.
                          AtomicBoolean stopClaimed,
                          Promise<StopReport> stopCompletion,
                          // #4232: the holds a test put on stop stages ([AetherNode#holdStop]); empty in production.
                          Map<StopStage, CountDownLatch> stopHolds,
                          // #4273: the holds a test put on start stages ([AetherNode#holdStart]); empty in production.
                          Map<StartStage, CountDownLatch> startHolds,
                          // #4273 (C-4273-STICKY): one lifecycle per component start() starts, so a stop racing the start leaves none running.
                          ComponentLifecycle.NodeComponents components,
                          // #4312: set once this node's discovery registration succeeded; only then is a failed deregistration a failure of the stop.
                          AtomicBoolean discoveryRegistered,
                          // #4216, C-D6-1.am2: the post-formation marker check's outcome, launched by start(), not awaited by it.
                          Promise<Unit> dhtMarkerCheck) implements AetherNode {
            private static final Logger log = LoggerFactory.getLogger(aetherNode.class);

            @Override
            public StorageMaintenanceProgress storageMaintenanceProgress() {
                return storageMaintenanceDriver.progress();
            }

            @Override
            public Option<String> storageMaintenanceDegradation() {
                return storageMaintenanceDriver.degradation();
            }

            @Override
            public Option<PrefetchGossipStats> prefetchGossipStats() {
                return PrefetchGossipStats.prefetchGossipStats(swimHealthDetector.appGossipStats(), prefetchChannel);
            }

            @Override
            public Epoch currentGenerationEpoch() {
                return currentGenerationEpochSupplier.get();
            }

            @Override
            public NodeId self() {
                return config.self();
            }

            @Override
            public boolean tlsEnabled() {
                return config.tls()
                             .isPresent();
            }

            @Override
            public TopologyManager topologyManager() {
                return clusterNode.topologyManager();
            }

            // P1(ii), #4216: a stopped node is never restarted. The claim made by stop() is read BEFORE any start side effect.
            @Override
            public Promise<Unit> start() {
                return stopClaimed.get()
                       ? StartAfterStop.startAfterStop(self()).promise()
                       : runStart();
            }

            private Promise<Unit> runStart() {
                log.info("Starting Aether node {}", self());
                // #642: anchor the SWIM cold-boot convergence window HERE, so it measures this node's
                // RUNNING life. Assembly-anchored, a node held back and started later than
                // COLD_BOOT_CONVERGENCE_WINDOW_MS after construction began with the window already
                // expired and no cold-boot FAULTY-suppression at all.
                swimBootAt.set(System.currentTimeMillis());
                awaitStartHold(StartStage.COMPONENTS);
                // #4273 (C-4273-STICKY): every effect this chain causes is owned as [ComponentLifecycle]'s class doc and #4273's effect
                // table say; the stop waits on this chain only for the teardown of a component it found starting, inside that component's
                // stop step's bound (C-LC-R1).
                return components.snapshotCollector()
                                 .startedNow(this::startSnapshotCollector, snapshotCollector::stop)
                                 .flatMap(_ -> components.workerMetricsAggregator()
                                                         .startedNow(workerMetricsAggregator::start,
                                                                     workerMetricsAggregator::stop))
                                 .flatMap(_ -> components.sliceInvoker()
                                                         .startedNow(() -> SliceRuntime.setSliceInvoker(sliceInvoker),
                                                                     SliceRuntime::clear))
                                 .flatMap(_ -> components.certRenewalScheduler()
                                                         .startedNow(this::startCertRenewal, this::stopCertRenewal))
                                 .flatMap(_ -> components.managementServer()
                                                         .startedOnSettle(this::startManagementServer,
                                                                          this::stopManagementServer))
                                 .flatMap(_ -> components.appHttpServer()
                                                         .startedOnSettle(appHttpServer::start, appHttpServer::stop))
                                 // v2 §5 cold-start fix: register SWIM start on the network's
                                 // transport-ready signal BEFORE starting the cluster. SWIM must
                                 // start when the QUIC transport binds — NOT after startClusterAsync()
                                 // resolves, because clusterNode.start() resolves only on consensus
                                 // quorum, which itself needs the peers SWIM discovers (the deadlock
                                 // §5.4 exposed once the static dial-set seed was removed).
                                 // #1308: the SWIM start's outcome is joined into this start —
                                 // see startClusterUnlessSwimFails.
                                 .flatMap(_ -> startClusterUnlessSwimFails())
                                 // #644: arm the deferred periodic tasks only now, once cluster
                                 // formation has resolved — a created-but-unstarted node performs
                                 // no periodic work, and none of the deferred tasks participates
                                 // in formation itself (clusterNode.start() resolves inside the
                                 // consensus stack; the activation level-heal's own gate,
                                 // clusterNode::isActive, is true by this point in the one
                                 // dropped-edge scenario it exists to heal). A stage, not an
                                 // onSuccess observer, deliberately: observers race an await() on
                                 // the same promise (CI caught the race), while a stage makes
                                 // "start() resolved ⇒ periodic work armed" a real guarantee.
                                 // PeriodicTasks.arm() is a no-op after stop(), closing the
                                 // late-resolution race in the other direction.
                                 .flatMap(this::armPeriodicTasks)
                                 // #858: check/write each DHT-tier instance's encryption marker
                                 // here — AFTER startClusterAsync() resolves (cluster formation
                                 // complete). D6: the marker is Core KV state, read only once the
                                 // read precondition holds (EncryptionMarkerKv#readable).
                                 //
                                 // #1052: AFTER armPeriodicTasks, not before. The check now retries
                                 // for as long as the marker cannot be read or written (restore
                                 // pending, a replica not ready, a round timing out),
                                 // and LeaderManager picks the lowest id of the sorted topology, so
                                 // a replacement still retrying can already be leader. Holding the
                                 // periodic work behind the check would switch off that leader's
                                 // generation bump, readiness sweep and activation heal. What must
                                 // not precede the check is enforced elsewhere, not by this order:
                                 // every DHT-tier get/put/delete/exists waits on the instance's
                                 // readGate (#874), and the node reports not-ready until every gate
                                 // admits (markSubsystemsReadyOnceDhtAdmitted).
                                 //
                                 // #4216, C-D6-1.am2: LAUNCHED here, not awaited. start() resolves
                                 // once formation has resolved and periodic work is armed; the
                                 // check's outcome is [#dhtMarkerCheck]. Awaiting it held start()
                                 // through the whole restore window and forever on an observer
                                 // (it cannot submit the barrier). The guarantee is the read gate
                                 // plus not-ready readiness above. C-D6-1.am4: a terminal refusal
                                 // (EncryptedTierRequiresKeyring, or any other terminal cause but
                                 // a stop) fail-stops through the owner (Main#exitWithError,
                                 // Ember's abortStart), which reads dhtMarkerCheck(); a timeout,
                                 // a pending restore or an unreachable quorum is retried, never
                                 // exits, and keeps the node not ready.
                                 .map(this::launchDhtMarkerCheck)
                                 .onSuccess(_ -> log.info("Aether node {} started, cluster forming...",
                                                          self()));
            }

            /// #4216, C-D6-1.am2: the stage of [#start]'s chain that launches [#verifyDhtMarkers] and settles
            /// [#dhtMarkerCheck] with its outcome. Returns at once, so `start()` never waits on the check. The
            /// promise `onResult` hands back is not a step of `start()` by design: the check's outcome reaches
            /// its readers through `dhtMarkerCheck` (fail-stop) and the instances' read gates (gated tier,
            /// not-ready readiness).
            private Unit launchDhtMarkerCheck(Unit unit) {
                verifyDhtMarkers().onResult(dhtMarkerCheck::resolve);

                return unit;
            }

            /// #858: post-formation DHT encryption-marker check/write, launched once from [#start] after
            /// `startClusterAsync()` and `armPeriodicTasks`, and not awaited by it (C-D6-1.am2). Generic over `storageSetups`' CONTENTS —
            /// iterates whatever [StorageFactory.StorageSetup#dhtMarkerCheck] entries are present, no
            /// hardcoded instance list — so an instance that starts carrying a DHT tier later (#783:
            /// `content` routed through `createAll`) is covered automatically without touching this
            /// method. No DHT-backed instance means no check: nothing to verify.
            ///
            /// D6 (C-D6-1, C-D6-1.am1): the marker is Core KV state. A core node reads it after the restore
            /// decision is terminal (`[backup]` on) and a Noop barrier applied here; a worker after its replica
            /// reports ready (`isPassiveClientReady`, re-polled per attempt) and the restore decision is terminal.
            ///
            /// #1052: retries until each check completes or definitively refuses; `periodicTasks`'
            /// cancellation is the loop's stop signal, so a stopped node stops retrying. In practice
            /// that signal is `stop()` alone: the other canceller, the failed-boot guard
            /// (`cancelArmedWork`, from `verifyRoutedTypesEncodable`), runs at construction, before
            /// [#start] and therefore before this loop exists. Consequence: a refusal leaves periodic
            /// work armed until whoever owns the node stops it on [#dhtMarkerCheck]'s failure
            /// (`Main#exitWithError`, Ember's `abortStart`, a test's tear-down; C-D6-1.am4).
            ///
            /// #1170: a refusal also takes back the disk markers `createAll` committed for this boot
            /// (`StorageFactory#admitKvMarkers`), so backing out to `encrypted = false` is bootable.
            ///
            /// #4288 (ENC-A.am1, CTO 12-22): a worker's marker write goes through `switchableCluster`, which a worker
            /// switched to its `ForwardingClusterNode` at assembly (`WorkerHierarchyAssembly.workerSwitch`), so the write
            /// is forwarded to a core. Never `clusterNode::apply` on a worker: that is the passive engine, which answers
            /// `NodeInactive` on every attempt, and the worker's DHT tier would stay gated forever.
            private Promise<Unit> verifyDhtMarkers() {
                return StorageFactory.admitKvMarkers(configuredWorker(config)
                                                     ? EncryptionMarkerKv.workerMarkerKv(kvStore,
                                                                                         switchableCluster::apply,
                                                                                         clusterNode::isPassiveClientReady,
                                                                                         enabledBackup(config).isPresent())
                                                     : EncryptionMarkerKv.coreMarkerKv(kvStore,
                                                                                       clusterNode::apply,
                                                                                       enabledBackup(config).isPresent(),
                                                                                       clusterNode::isObserving,
                                                                                       clusterNode::isPendingCatchUp),
                                                     storageSetups,
                                                     periodicTasks::isCancelled);
            }

            private KvBackupService.Replica backupReplica() {
                return AetherNode.backupReplica(configuredWorker(config));
            }

            /// The #644 arming stage of [#start]'s chain — a named identity so the arm rides the
            /// promise PIPELINE (resolution of the returned stage happens-after the arm) instead of
            /// an observer that races awaiters.
            private Promise<Unit> armPeriodicTasks(Unit unit) {
                periodicTasks.arm();

                return components.deploymentWiring()
                                 .startedOnCall(this::deploymentWiringStarted,
                                                () -> deploymentWiring.stop(DEPLOYMENT_WIRING_STOP_BOUND)
                                                                      .async());
            }

            /// #4273: the snapshot collector's start, the component's starting window ([StartStage#SNAPSHOT_COLLECTOR] holds it open).
            @Contract
            private void startSnapshotCollector() {
                snapshotCollector.start();
                awaitStartHold(StartStage.SNAPSHOT_COLLECTOR);
            }

            /// #4273: the certificate renewal scheduler's start, the component's starting window ([StartStage#CERT_RENEWAL] holds it open).
            @Contract
            private void startCertRenewal() {
                certRenewalScheduler.onPresent(CertificateRenewalScheduler::start);
                awaitStartHold(StartStage.CERT_RENEWAL);
            }

            /// #4273: the deployment wiring's start, the component's starting window ([StartStage#DEPLOYMENT_WIRING] holds it open).
            @Contract
            private Promise<Unit> deploymentWiringStarted() {
                deploymentWiring.start();
                awaitStartHold(StartStage.DEPLOYMENT_WIRING);

                return Promise.unitPromise();
            }

            @Contract
            private void stopCertRenewal() {
                certRenewalScheduler.onPresent(CertificateRenewalScheduler::stop);
            }

            /// The management server's start, the component's starting window ([StartStage#MANAGEMENT_SERVER] holds it open).
            private Promise<Unit> startManagementServer() {
                var bound = managementServerRef.get().map(ManagementServer::start).or(Promise.unitPromise());

                awaitStartHold(StartStage.MANAGEMENT_SERVER);

                return bound;
            }

            private Promise<Unit> stopManagementServer() {
                return managementServerRef.get()
                                          .map(ManagementServer::stop)
                                          .or(Promise.unitPromise());
            }

            @Override
            public Promise<StopReport> stop() {
                return stopClaimed.compareAndSet(false, true)
                       ? runStop().onResult(stopCompletion::resolve)
                       : stopCompletion;
            }

            /// #3565, #3923: one invariant, kept by NodeStopSequence. Once the stop begins, every step below runs exactly once, whatever any
            /// earlier step returned or threw, the prologue included: a throw in it used to escape stop(), whose promise then never completed.
            /// The promise stop() returns waits for all of them, so "stopped" means those components are inactive. Every failure is logged there
            /// and carried by the StopReport the stop succeeds with; #1612: that includes a failed HTTP listener stop (a timed-out close or
            /// termination).
            private Promise<StopReport> runStop() {
                log.info("Stopping Aether node {}", self());
                // Until the prologue has started the flush there is none to wait for, and none when it threw before that.
                var backupFlushed = new AtomicReference<>(Promise.unitPromise());
                var finalSnapshots = new AtomicReference<>(FinalSnapshots.notStarted());

                return NodeStopSequence.run(NodeStopSequence.Steps.steps(() -> stopPrologue(backupFlushed),
                                                                         this::leaveQuorum,
                                                                         this::stopDeploymentWiring,
                                                                         () -> stopNodeComponents(backupFlushed.get()),
                                                                         () -> stopStreamStorage(finalSnapshots),
                                                                         this::releaseWatchesThenDeactivate,
                                                                         () -> listenerStopped(components.managementServer()
                                                                                                         .stopped(this::stopManagementServer),
                                                                                               "management server"),
                                                                         () -> listenerStopped(components.appHttpServer()
                                                                                                         .stopped(appHttpServer::stop),
                                                                                               "app HTTP server"),
                                                                         sliceInvoker::stop,
                                                                         () -> closeSharedResourcesBeside(finalSnapshots.get()),
                                                                         () -> shutdownStorage(finalSnapshots.get()),
                                                                         this::stopClusterNodeWithinBound))
                                       .withResult(_ -> closeKvStore())
                                       .onSuccess(report -> log.info("Aether node {} stopped{}",
                                                                     self(),
                                                                     report.logSuffix()));
            }

            /// What ends before the node leaves the quorum, in this order; a throw in one does not skip the next.
            private Promise<Unit> stopPrologue(AtomicReference<Promise<Unit>> backupFlushed) {
                // D1-react (KVStore dispatcher design §3.5.1 "Gate predicate"): the stopping flag is set FIRST, so a reaction
                // still queued on a react executor cannot restart what the steps below cancel (#642).
                // #499 zombie fix: cancel this node's periodic SharedScheduler tasks next: the
                // scheduler is JVM-global, so anything left armed keeps firing against torn-down
                // state after stop (the killed-node zombie backfill loop). cancel(false) inside:
                // an in-flight tick finishes benignly; no new tick starts. Also discards any
                // still-unarmed thunks and refuses a late arm() (#644): a cluster-formation promise
                // resolving after this line must not schedule work for a torn-down node.
                // #1968: the coordinator's stop comes while the cluster-event layer can still carry the recovery of a backup-config-missing alert.
                return NodeStopSequence.inOrder("Stop prologue",
                                                List.of(reactors::markStopping,
                                                        periodicTasks::cancel,
                                                        backupCoordinatorStop,
                                                        () -> startBackupFlush(backupFlushed)))
                                       .async();
            }

            /// Know 3b01e624f1: a GRACEFUL stop flushes the KV backup first (bounded); the components' step waits for it. Know 6ee3dc3f0d: every
            /// full-state node flushes, leader or not; a worker (partial replica) only stops.
            @Contract
            private void startBackupFlush(AtomicReference<Promise<Unit>> backupFlushed) {
                backupFlushed.set(kvBackupService.map(this::backupStopped).or(Promise.unitPromise()));
            }

            /// B13 (design 7, 2a/2b): PASSIVE, then the FSM2 node's SUSPEND drain (a no-op under LEGACY), then the quiesce.
            /// #2688: the passive notification ends in LeaderChange(none), which the FSM routes onto the LeaderManager react
            /// executor (D1-react), so the leader-toggled components deactivate on that thread, after route() has returned.
            /// The quiesce (a quiesced router drops that reaction) waits, bounded, for that deactivation to have been delivered
            /// (LeaderDeactivation), and every later step runs after the quiesce, in rc5's order.
            /// #4259: the stream consumers' final cursor commits go here too, beside the drain: they are consensus writes, and a
            /// quiesced router carries none. The quiesce waits for them, bounded.
            private Promise<Unit> leaveQuorum() {
                return deploymentWiring.leaveQuorum(DEPLOYMENT_DRAIN_STOP_BOUND,
                                                    () -> router.route(ClusterStateNotification.passive()),
                                                    () -> Promise.all(leaderDeactivation.delivered(reactors.executor("LeaderManager"),
                                                                                                   LEADER_DEACTIVATION_BOUND),
                                                                      streamConsumerRuntime.flushCursors(CONSUMER_CURSOR_STOP_FLUSH_BOUND))
                                                                 .map((_, _) -> Unit.unit()),
                                                    router::quiesce);
            }

            /// B13: the FSM2 interpreters close, after the quiesce that follows the delivery of the passive notification's `LeaderChange` reaction (#2688).
            ///
            /// #4232 (C-4232-STOP, M-1): the close is synchronous, so it runs off the stop's thread and the wait for it is cut at
            /// [#DEPLOYMENT_WIRING_STOP_BOUND]. #4259: the close itself gets what is left of that bound, so its thread ends with the wait. A cut, or an
            /// interpreter that had not closed, is this step's failure and the stop goes on.
            private Promise<Unit> stopDeploymentWiring() {
                var deadline = System.nanoTime() + DEPLOYMENT_WIRING_STOP_BOUND.nanos();

                return NodeStopSequence.settledWithin("deployment wiring",
                                                      DEPLOYMENT_WIRING_STOP_BOUND,
                                                      Promise.promise(closed -> closeDeploymentWiring(closed, deadline)));
            }

            @Contract
            private void closeDeploymentWiring(Promise<Unit> closed, long deadline) {
                awaitStopHold(StopStage.DEPLOYMENT_WIRING);
                components.deploymentWiring().stopped(() -> deploymentWiringStopped(deadline)).onResult(closed::resolve);
            }

            private Promise<Unit> deploymentWiringStopped(long deadline) {
                return deploymentWiring.stopBy(deadline)
                                       .async();
            }

            /// The components' stops, after the quiesce and the FSM2 close (rc5's order, restored by #2688). Returns the backup's
            /// bounded flush and then the sealer's, which the stop waits for (rc5's join order, backup first), beside the settlement of each
            /// component with a [ComponentLifecycle], cut at [#COMPONENT_TEARDOWN_STOP_BOUND] (C-LC-R1).
            private Promise<Unit> stopNodeComponents(Promise<Unit> backupFlushed) {
                controlLoop.stop();
                var aggregatorStopped = componentStopped("worker metrics aggregator",
                                                         components.workerMetricsAggregator()
                                                                   .stoppedNow(workerMetricsAggregator::stop));

                metricsScheduler.stop();
                deploymentMetricsScheduler.stop();
                scheduledTaskManager.stop();
                var collectorStopped = componentStopped("snapshot collector",
                                                        components.snapshotCollector()
                                                                  .stoppedNow(snapshotCollector::stop));
                var invokerCleared = componentStopped("slice invoker",
                                                      components.sliceInvoker().stoppedNow(SliceRuntime::clear));
                // #488: detach declarative stream consumers BEFORE the partition manager closes, while their ring
                // buffers are still alive. Their cursors were committed before the quiesce (#4259); nothing is committed here.
                streamConsumerManager.stop();
                // #642, bound by that SAME #488 ordering constraint: close() removes what is left of the consumers and
                // their push listeners. After the flush before the quiesce it commits nothing and waits for nothing (#4259).
                streamConsumerRuntime.close();
                // #2201 C-02 / #1875, know 73fd8d9759: a GRACEFUL stop seals what the sealer holds (each partition's seal
                // in flight and the backlog behind it), bounded by SEALER_STOP_FLUSH_BOUND, which reports what is left
                // unsealed; then it closes the sealer so no age timer or retry outlives the node. The seals read the WALs,
                // so the partition manager closes them only in the next step (stopStreamStorage), which waits for this
                // flush, as for the backup's.
                // A final storage snapshot of an orderly stop belongs behind this: after the cursor commits and the sealer flush, and
                // before the volume claim is released.
                var streamsStopped = streamSegmentSealer.stopSealed(SEALER_STOP_FLUSH_BOUND);
                var renewalStopped = componentStopped("certificate renewal scheduler",
                                                      components.certRenewalScheduler()
                                                                .stoppedNow(this::stopCertRenewal));
                var swimStopped = componentStopped("SWIM failure detector",
                                                   components.swimHealthDetector().stopped(this::swimDetectorStopped));

                presenceSampler.stop();
                // #3557: the membership FSM's per-member timers (join grace, eviction backstop, DEPARTING timeout, rejoin
                // re-offer) are on the same JVM-global scheduler; closing cancels them and turns a task already running into a no-op.
                membershipFsm.close();
                // #590: cancel the core-absence tick. Forge runs many nodes in ONE JVM on a shared
                // scheduler, so a tick left armed after stop() outlives its node.
                coreAbsenceDetector.stop();
                // #642, same hazard one component over: the quorum-loss timers are on the same shared
                // scheduler, and presenceSampler.stop() above freezes the member count below threshold,
                // so an unstopped detector re-arms off that frozen count until its cold-boot window
                // expires and then drains — by node id, against the LIVE registry, i.e. this node's NEXT
                // incarnation.
                quorumLossDetector.stop();
                // #3754: the schema orchestrator's lease renewals and retry re-dispatches are on the same shared scheduler.
                // Stop ends renewal and releases nothing: a lock held under a running script lapses by its TTL (at most
                // LOCK_TTL_MS = 5 min), as after a crash. Releasing here would let another node start the same migration while
                // this node's script may still run. Never at leader deactivation, where the lease keeps renewing for the script.
                // The stop is the wiring's (engine-neutral, once): this file may not name the cluster manager for it (W-32).
                deploymentWiring.stopSchemaOrchestrator(schemaOrchestrator());
                // #642 stop-hook audit — the rest of the SharedScheduler-armed, node-scoped work that
                // had no reachable cancel path. Each of these was still acting on behalf of a stopped
                // node: re-announcing a governor roster into consensus, pinging as spokesman, sweeping
                // retention (a DESTRUCTIVE sweep), recomputing a sampling rate. (The consumer runtime
                // belongs to this audit too, but its cancel is ordering-bound and sits above.)
                spokesmanPingLoop.stop();
                Option.option(governorAnnouncerHolder.get()).onPresent(GovernorAnnouncer::stop);
                streamRetentionEnforcer.close();
                // The webhook forwarder owns a JDK HttpClient (a selector thread) when webhooks are enabled.
                var forwarderClosed = componentStopped("webhook forwarder", alertManager.closeForwarder());

                observabilityBaseline.sampler().onPresent(AdaptiveSampler::stop);
                var watchingStopped = componentStopped("discovery watching",
                                                       discoveryProvider.map(this::discoveryWatchingStopped)
                                                                        .or(Promise.unitPromise()));
                var formationWithdrawn = componentStopped("formation effects",
                                                          components.formationEffects()
                                                                    .stopped(this::withdrawnFormationEffects));

                return NodeStopSequence.allSettled(List.of(backupFlushed.flatMap(() -> streamsStopped),
                                                           aggregatorStopped,
                                                           collectorStopped,
                                                           invokerCleared,
                                                           renewalStopped,
                                                           swimStopped,
                                                           forwarderClosed,
                                                           watchingStopped,
                                                           formationWithdrawn));
            }

            private Promise<Unit> componentStopped(String component, Promise<Unit> stop) {
                return NodeStopSequence.settledWithin(component, COMPONENT_TEARDOWN_STOP_BOUND, stop);
            }

            @Override
            public List<ReactExecutor> reactExecutors() {
                return reactors.all();
            }

            @Override
            public Option<KvBackupService> kvBackupService() {
                return kvBackupService;
            }

            @Override
            public boolean leaderReplaying() {
                return clusterNode.leaderManager()
                                  .replaying();
            }

            /// KVStore dispatcher design §3.2 Lifecycle: after the engine stop (the last step above), whatever the stop's
            /// outcome, the store closes: its undelivered queue is dropped (the router is quiesced), every waiter fails
            /// with outcome-unknown, and the dispatcher thread is joined with a bound. A dependent step (`withResult`), so the
            /// promise `stop()` returns resolves only after the close (v-2648 F2: an independent `onResultRun` let it
            /// resolve first).
            @Contract
            private void closeKvStore() {
                kvStore.close();
                reactors.close();
            }

            /// #3923: the stream storage closes as a step of its own, so a component stop that throws does not keep the volume. The sealer is closed
            /// again for a stop whose components threw before its flush (nothing new after a flush), then the partition manager closes the WALs,
            /// then (#932) the replication shutdown runs, after the partition manager, whose close can still be answered by a backfill already in
            /// flight, and before the cluster node, which the controller's reconcile reads. The final metadata snapshot of every storage instance
            /// starts last (#4419), whatever those did, and the stream volume is given up when the streams' own snapshot has ended, which this step
            /// does not wait for: no new writer is admitted then, and the claim is released when the last one admitted is done.
            private Promise<Unit> stopStreamStorage(AtomicReference<FinalSnapshots> finalSnapshots) {
                return NodeStopSequence.closeThenRelease("Stream storage",
                                                         List.of(streamSegmentSealer::close,
                                                                 streamPartitionManager::close,
                                                                 streamReplicationShutdown),
                                                         () -> finalSnapshots.set(startFinalSnapshots()))
                                       .async();
            }

            private FinalSnapshots startFinalSnapshots() {
                return FinalSnapshots.started(storageSetups,
                                              FINAL_SNAPSHOT_STOP_BOUND,
                                              () -> awaitStopHold(StopStage.FINAL_SNAPSHOT),
                                              this::releaseStreamVolume);
            }

            /// Only the streams' snapshot is on the volume the storage lock claims; the other instances give theirs up in their own shutdown.
            @Contract
            private void releaseStreamVolume(String written) {
                storageLock.filter(_ -> StorageFactory.STREAMS_NAME.equals(written))
                           .onPresent(StorageIdentityLock::release);
            }

            /// #4232: an HTTP listener's stop, cut at [#HTTP_LISTENER_STOP_BOUND]. The cut is reported as that listener's failure and the stop
            /// goes on; the listener is torn down by its event loop's own termination, which the cut does not undo.
            private Promise<Unit> listenerStopped(Promise<Unit> stop, String listener) {
                return NodeStopSequence.settledWithin(listener, HTTP_LISTENER_STOP_BOUND, stop);
            }

            /// #4232: the cluster node's stop, cut at [#CLUSTER_NODE_STOP_BOUND]. The cut is reported as this step's failure and the stop
            /// ends (the sequence has no step after it but the KV store's close): the node is going down either way.
            private Promise<Unit> stopClusterNodeWithinBound() {
                return NodeStopSequence.settledWithin("cluster node",
                                                      CLUSTER_NODE_STOP_BOUND,
                                                      Promise.promise(() -> stopHoldReleased(StopStage.CLUSTER_NODE)).flatMap(() -> components.clusterNode()
                                                                                                                                              .stopped(clusterNode::stop)));
            }

            /// #4232 (C-4232-STOP, M-2): the backup's stop, the flush and the reap behind it (`KvBackupService.stopFlushed`), cut at the flush bound plus
            /// [#BACKUP_STOP_REAP_BOUND]. FER (the stop goes ahead): a flush that hangs is already cut at [#BACKUP_STOP_FLUSH_BOUND] inside the service, and
            /// so is a reap at [#BACKUP_STOP_REAP_BOUND], where the service reports the git still running (#4259). When both run to their bounds, this cut
            /// may come first; it is logged here and the service's report follows it. Guarantee earned: this wait ends within flush plus reap; a git
            /// that cannot be killed may outlive the stop, and its push may still land. Mechanism: the cut is recovered to
            /// success before the sealer's wait is chained (`stopNodeComponents` joins the two), so a cut backup does not skip it.
            private Promise<Unit> backupStopped(KvBackupService service) {
                return service.stopFlushed(BACKUP_STOP_FLUSH_BOUND,
                                           BACKUP_STOP_REAP_BOUND,
                                           backupReplica())
                              .timeout(BACKUP_STOP_FLUSH_BOUND.plus(BACKUP_STOP_REAP_BOUND))
                              .onFailure(cause -> log.warn("KV backup stop did not finish within {} (flush {} and reap {}); stopping anyway: {}",
                                                           BACKUP_STOP_FLUSH_BOUND.plus(BACKUP_STOP_REAP_BOUND),
                                                           BACKUP_STOP_FLUSH_BOUND,
                                                           BACKUP_STOP_REAP_BOUND,
                                                           cause.message()))
                              .recover(_ -> Unit.unit());
            }

            @Override
            public Unit holdStop(StopStage stage, CountDownLatch release) {
                stopHolds.put(stage, release);

                return Unit.unit();
            }

            @Override
            public Unit holdStart(StartStage stage, CountDownLatch release) {
                startHolds.put(stage, release);

                return Unit.unit();
            }

            /// #4273: blocks the calling thread while a test holds `stage` ([AetherNode#holdStart]); returns at once when none does.
            @Contract
            private void awaitStartHold(StartStage stage) {
                Option.option(startHolds.get(stage)).onPresent(release -> awaitHeldStart(stage, release));
            }

            /// The line marks the hold as reached, so a test can race a stop against exactly this point.
            @Contract
            private void awaitHeldStart(StartStage stage, CountDownLatch release) {
                log.info("Start stage {} held", stage);
                awaitRelease(release);
            }

            /// #4232: blocks the calling thread while a test holds `stage` ([AetherNode#holdStop]); returns at once when none does.
            @Contract
            private void awaitStopHold(StopStage stage) {
                Option.option(stopHolds.get(stage)).onPresent(this::awaitRelease);
            }

            @Contract
            private void awaitRelease(CountDownLatch release) {
                Result.lift(Causes::fromThrowable,
                            () -> release.await())
                      .onFailure(cause -> log.warn("Held start/stop stage interrupted: {}",
                                                   cause.message()));
            }

            private Result<Unit> stopHoldReleased(StopStage stage) {
                awaitStopHold(stage);

                return Result.unitResult();
            }

            /// #774: `Watched` subscriptions are released first of all: they read configuration and call slice code, and
            /// nothing below this step may be torn down under a delivery that is still running. Shutting the feed down
            /// cannot fail (it only releases), so the deactivation behind it always runs.
            ///
            /// #4232, FER: the wait for a watch callback already running is cut at [#CONFIG_FEED_RELEASE_BOUND], logged, and the deactivation
            /// runs anyway. Guarantee earned: this step ends within the bound; a callback still running past it is left to its own timeout
            /// (`config.watch.callback.timeout`) and is the one thing the stop no longer waits for. Mechanism: the bounded release is
            /// recovered to success before the deactivation is chained, so no outcome of the release skips it.
            private Promise<Unit> releaseWatchesThenDeactivate() {
                return configChangeFeed.shutdown()
                                       .timeout(CONFIG_FEED_RELEASE_BOUND)
                                       .onFailure(cause -> log.warn("Config change feed release did not finish within {}; deactivating anyway: {}",
                                                                    CONFIG_FEED_RELEASE_BOUND,
                                                                    cause.message()))
                                       .recover(_ -> Unit.unit())
                                       .flatMap(() -> deploymentWiring.deactivateCluster(clusterDeploymentManager::deactivate));
            }

            /// #903: the shared (unattributed) resource scope is released by no slice's unload, because a
            /// caller with no slice identity has no "last consumer" (#268 R2). Node shutdown is the only
            /// point at which every consumer is gone, so it is closed here, after the slice invoker stops.
            /// #4419: the step also joins the final storage snapshots, which run beside the steps since the stream storage closed, before
            /// `shutdownStorage` gives the volumes up.
            private Promise<Unit> closeSharedResourcesBeside(FinalSnapshots finalSnapshots) {
                return NodeStopSequence.allSettled(List.of(NodeStopSequence.called(this::closeSharedResources),
                                                           finalSnapshots.settled()));
            }

            private Promise<Unit> closeSharedResources() {
                return spiResourceProvider.map(SpiResourceProvider::closeShared)
                                          .or(Promise.unitPromise())
                                          .timeout(SHARED_SCOPE_CLOSE_BOUND);
            }

            /// #1078: the three node-owned storage instances (`content`, `artifacts`, `streams`)
            /// were never shut down — `StorageInstance.shutdown()` is the path that drains a
            /// write-behind queue, and no stop reached it. Placed after the slice invoker (the
            /// writers are stopped) and before the cluster node (a DHT tier can still be reached
            /// while draining). Infallible by design: `shutdown()` is a void contract, and a
            /// storage failure here must not skip `clusterNode.stop()` behind it. #4419: an instance whose final snapshot is still being
            /// written shuts down when that write ends, because its shutdown gives its volume up; the stop does not wait for it.
            @Contract
            private Unit shutdownStorage(FinalSnapshots finalSnapshots) {
                stopStorageMaintenance(storageSetups);
                storageSetups.forEach((name, setup) -> finalSnapshots.afterWrite(name,
                                                                                 () -> shutdownStorage(name, setup)));

                return Unit.unit();
            }

            @Contract
            @SuppressWarnings("JBCT-EX-01")
            private static void shutdownStorage(String name, StorageFactory.StorageSetup setup) {
                try {
                    setup.instance().shutdown();
                } catch (RuntimeException e) {
                    log.warn("Storage instance '{}' failed to shut down cleanly: {}", name, e.getMessage());
                }
            }

            /// #1308: register the SWIM start on transport-ready and JOIN its outcome into the node's
            /// start. `startSwim` fails the node through `failNode` (production: `Runtime.halt(2)`),
            /// but in a single-JVM host (Ember/Forge) `failNode` only stops this node, and a stopped
            /// node's `clusterNode.start()` never resolves — so a start chain that only observed
            /// formation hung forever on a SWIM bind failure (rev1343 BLOCKING-1: `EmberCluster.start()`
            /// sat on a 90 s bound with node 1 stopped and the other two formed). The host's start
            /// now settles with the SWIM failure itself, and takes its own abort path. The trigger fails
            /// `outcome` INLINE, before `failNode` runs (rev1343 NIT-R2): in Ember `failNode` blocks for
            /// the node's own stop, and peers' hellos can complete formation inside that window — a
            /// formation success landing first would report a started node that is being stopped.
            private Promise<Unit> startClusterUnlessSwimFails() {
                var outcome = Promise.<Unit> promise();

                clusterNode.network().whenReady(() -> startSwimDetector(outcome));

                return formationUnlessSwimFails(components.clusterNode()
                                                          .startedOnCall(this::startClusterAsync, clusterNode::stop),
                                                outcome);
            }

            /// #4329: the SWIM detector is starting for as long as the trigger runs (the bind and the protocol are synchronous in it), so a
            /// stop that comes meanwhile leaves the teardown to this start and waits for it. A start a stop refused or tore down fails
            /// `outcome` with that refusal, and never runs `failNode`, which only the trigger's own failures do.
            @Contract
            private void startSwimDetector(Promise<Unit> outcome) {
                components.swimHealthDetector()
                          .startedOnCall(() -> swimStartTriggered(outcome),
                                         this::swimDetectorStopped)
                          .withFailure(outcome::fail);
            }

            private Promise<Unit> swimStartTriggered(Promise<Unit> outcome) {
                startSwimTrigger.accept(outcome);

                return Promise.unitPromise();
            }

            /// #4329: the detector's stop closes its transport on the calling thread, up to twice 5 s for a wedged event loop, so it runs off the
            /// stop's thread and [#COMPONENT_TEARDOWN_STOP_BOUND] cuts the wait for it.
            private Promise<Unit> swimDetectorStopped() {
                return Promise.promise(stopped -> swimHealthDetector.stop()
                                                                    .onResult(stopped::resolve));
            }

            private Promise<Unit> startClusterAsync() {
                return clusterNode.start()
                                  .withSuccess(_ -> onClusterFormed())
                                  .onFailure(cause -> log.error("Cluster formation failed: {}",
                                                                cause.message()));
            }

            // FER (degrade forward): a stop's refusal of the formation effects is absorbed with an INFO line, the record. Guarantee
            // earned: the start reports formation, not its by-products. Mechanism: the CAS claim of the `formationEffects` lifecycle.
            @Contract
            private void onClusterFormed() {
                log.info("Aether node {} cluster formation complete", self());
                awaitStartHold(StartStage.FORMATION);
                components.formationEffects()
                          .startedOnSettle(this::startFormationEffects, this::withdrawnFormationEffects)
                          .onFailure(cause -> log.info("Formation side effects refused or withdrawn by a stop: {}",
                                                       cause.message()));
            }

            // The in-process effects run in place (a DEPENDENT step: whoever awaited the start proceeds with them); the discovery
            // registration blocks on the provider, so it, the instance tag and the banner run detached, inside the starting window.
            private Promise<Unit> startFormationEffects() {
                runFormationEffects();

                return Promise.lift(this::applyFormationEffects);
            }

            private Promise<Unit> withdrawnFormationEffects() {
                return discoveryProvider.map(this::deregisteredFromDiscovery)
                                        .or(Promise.unitPromise());
            }

            private Promise<Unit> deregisteredFromDiscovery(DiscoveryProvider dp) {
                var deregistered = NodeStopSequence.called(dp::deregisterSelf);

                return discoveryRegistered.get()
                       ? deregistered
                       : loggedOnly(deregistered);
            }

            // FER (degrade forward): this node's registration never succeeded, so its failed deregistration is absorbed with a WARN. Guarantee
            // earned: the stop report carries a deregistration failure only for a node that was registered; a registration that failed here but
            // took effect at the provider is only in the log. Mechanism: `discoveryRegistered`, set by the registration's success before the
            // formation effects settle, so before this runs; the WARN is a dependent step, written before the stop resolves.
            private static Promise<Unit> loggedOnly(Promise<Unit> deregistered) {
                return deregistered.withFailure(cause -> NodeStopSequence.logUnreported("Discovery deregistration failed, this node was not registered",
                                                                                        cause))
                                   .recover(_ -> Unit.unit());
            }

            // FER (degrade forward): formation has succeeded, so a failed metrics registration or election kick is absorbed with a
            // WARN. Guarantee earned: the start reports formation, not its by-products. Mechanism: a single run, the WARN is the record.
            @Contract
            private void runFormationEffects() {
                Result.lift(this::kickFormedCluster).onFailure(cause -> log.warn("Cluster formation effects failed: {}",
                                                                                 cause.message()));
            }

            @Contract
            private void kickFormedCluster() {
                clusterNode.network().server().onPresent(this::registerEventLoopGroups);
                awaitStartHold(StartStage.ELECTION_KICK);
                clusterNode.leaderManager().triggerElection();
            }

            private void registerEventLoopGroups(Server server) {
                eventLoopMetricsCollector.register(server.bossGroup());
                eventLoopMetricsCollector.register(server.workerGroup());
                log.info("Registered EventLoopGroups for metrics collection");
            }

            // The instance tag has no partner on the stop side (stop never removed it): it records that formation happened on this
            // instance, so a tag applied inside the starting window stays, as after any stop of a formed node.
            @Contract
            private void applyFormationEffects() {
                awaitStartHold(StartStage.FORMED);
                discoveryProvider.onPresent(this::registerWithDiscovery);
                applyNodeIdTag();
                printStartupBanner();
            }

            private void registerWithDiscovery(DiscoveryProvider dp) {
                Option.from(config.topology().coreNodes().stream().filter(n -> n.id()
                                                                                .equals(self())).findFirst())
                      .map(n -> new PeerInfo(n.address().host(),
                                             n.address().port(),
                                             Map.of("role",
                                                    "core",
                                                    "nodeId",
                                                    self().id())))
                      .onPresent(peerInfo -> dp.registerSelf(peerInfo)
                                               .await()
                                               .onSuccess(_ -> discoveryRegistered.set(true))
                                               .onSuccess(_ -> log.info("Registered self with discovery provider"))
                                               .onFailure(cause -> log.warn("Failed to register with discovery: {}",
                                                                            cause.message())));
            }

            private void applyNodeIdTag() {
                config.environment().flatMap(EnvironmentIntegration::compute).onPresent(this::tagSelfInstance);
            }

            private void tagSelfInstance(ComputeProvider provider) {
                provider.listInstances()
                        .onSuccess(instances -> tagMatchingInstance(provider, instances))
                        .onFailure(cause -> log.warn("Failed to list instances for self-tagging: {}",
                                                     cause.message()));
            }

            /// RFC-0017 C4 — the formation signal bootstrap observes WITHOUT touching any inbound
            /// port: this tag lands only after cluster formation succeeded, via the IP-match
            /// self-identification that needs no `selfServerId` (unlike `registerSelf`, which is
            /// inert in production because nothing populates that id). `applyTags` MERGES on the
            /// provider side, so the create-stamped labels survive. Bootstrap polls
            /// `aether-cluster=<name>, aether-formed=true` until the expected core count appears.
            private void tagMatchingInstance(ComputeProvider provider, List<InstanceInfo> instances) {
                findSelfInstance(instances).onPresent(instance -> provider.applyTags(instance.id(),
                                                                                     Map.of("aether-node-id",
                                                                                            self().id(),
                                                                                            "aether-formed",
                                                                                            "true"))
                                                                          .onSuccess(_ -> log.info("Applied aether-node-id tag to instance {}",
                                                                                                   instance.id().value()))
                                                                          .onFailure(cause -> log.warn("Failed to apply aether-node-id tag: {}",
                                                                                                       cause.message())));
            }

            private Option<InstanceInfo> findSelfInstance(List<InstanceInfo> instances) {
                return selfAddress().flatMap(selfIp -> Option.from(instances.stream()
                                                                            .filter(i -> i.addresses()
                                                                                          .contains(selfIp))
                                                                            .findFirst()));
            }

            private Option<String> selfAddress() {
                return Option.from(config.topology()
                                         .coreNodes()
                                         .stream()
                                         .filter(n -> n.id()
                                                       .equals(self()))
                                         .map(n -> n.address()
                                                    .host())
                                         .findFirst());
            }

            private Promise<Unit> discoveryWatchingStopped(DiscoveryProvider dp) {
                return NodeStopSequence.called(dp::stopWatching);
            }

            private void printStartupBanner() {
                var nodeId = self().id();
                var clusterPort = Option.from(config.topology()
                                                    .coreNodes()
                                                    .stream()
                                                    .filter(n -> n.id()
                                                                  .equals(self()))
                                                    .findFirst())
                                        .map(n -> n.address()
                                                   .port())
                                        .or(0);
                var mgmtPort = config.managementPort();
                var appHttpPort = config.appHttp().enabled()
                                  ? config.appHttp().port()
                                  : 0;
                var peerCount = config.topology().coreNodes().size();
                var tlsEnabled = config.tls().isPresent();

                log.info("{}", "+-----------------------------------------------------------------+");
                log.info("{}", "|                     AETHER NODE v" + VERSION + "                       |");
                log.info("{}", "+-----------------------------------------------------------------+");
                log.info("|  Node ID:        {}", pad(nodeId, 46) + "|");
                log.info("|  Cluster Port:   {}", pad(String.valueOf(clusterPort), 46) + "|");
                if (mgmtPort > 0) {
                    log.info("|  Management:     {}", pad("http://localhost:" + mgmtPort, 46) + "|");
                } else {
                    log.info("|  Management:     {}", pad("disabled", 46) + "|");
                }

                if (appHttpPort > 0) {
                    log.info("|  App HTTP:       {}", pad("http://localhost:" + appHttpPort, 46) + "|");
                } else {
                    log.info("|  App HTTP:       {}", pad("disabled", 46) + "|");
                }

                log.info("|  Peers:          {}", pad(peerCount + " configured", 46) + "|");
                log.info("|  TLS:            {}",
                         pad(tlsEnabled
                             ? "enabled"
                             : "disabled",
                             46) + "|");
                var discoveryEnabled = discoveryProvider.isPresent();

                log.info("|  Discovery:      {}",
                         pad(discoveryEnabled
                             ? "enabled"
                             : "disabled",
                             46) + "|");
                log.info("{}", "+-----------------------------------------------------------------+");
                logCloudBootstrapHintIfNoStaticSeeds(peerCount);
            }

            private void logCloudBootstrapHintIfNoStaticSeeds(int peerCount) {
                if (peerCount > 0) {
                    return;
                }

                log.info("No static seed peers configured — cluster requires operator bootstrap.");
                log.info("Run `aether cluster bootstrap <aether-cluster.toml>` after cloud nodes start.");
            }

            private static String pad(String value, int width) {
                if (value.length() >= width) {
                    return value.substring(0, width);
                }

                return value + " ".repeat(width - value.length());
            }

            @Override
            public <R> Promise<List<R>> apply(List<KVCommand<AetherKey>> commands) {
                return switchableCluster.apply(commands);
            }

            @Override
            public <R> Promise<List<R>> apply(CorrelationId submissionId, List<KVCommand<AetherKey>> commands) {
                return switchableCluster.apply(submissionId, commands);
            }

            @Override
            public int connectedNodeCount() {
                return clusterNode.network()
                                  .connectedNodeCount();
            }

            @Override
            public Map<String, Long> metadataResourceMetrics() {
                return workerMetadataChannel.resourceMetrics();
            }

            @Override
            /// Transport counters (incl. `quic_boot_token_drops_total`, `boot_token_refusals_total`) plus
            /// `membership_process_evidence_refusals_total` — governor/admission evidence the membership
            /// FSM refused under terminal removal (#1528).
            public Map<String, Number> transportMetrics() {
                var metrics = new HashMap<String, Number>(clusterNode.network().transportMetrics());

                metrics.put("membership_process_evidence_refusals_total", membershipFsm.refusedProcessEvidenceCount());

                return Map.copyOf(metrics);
            }

            @Override
            public Option<ClusterTopologyManager> clusterTopologyManager() {
                return Option.some(clusterTopologyManagerInstance);
            }

            @Override
            public int observedPeakMembership() {
                return presenceSampler.peakMembershipCount();
            }

            @Override
            public Option<ProvisioningDiagnostics> provisioningDiagnostics() {
                return isLeader()
                       ? Option.some(assembleProvisioningDiagnostics(leaderReconciler.currentProvisioningSnapshot()))
                       : Option.none();
            }

            private ProvisioningDiagnostics assembleProvisioningDiagnostics(LeaderReconciler.ProvisioningDecisionSnapshot decision) {
                return provisioningDiagnosticsOf(decision, clusterTopologyManagerInstance);
            }

            @Override
            public Option<BackupGenesis> backupGenesis() {
                return kvBackupService.map(service -> BackupGenesis.backupGenesis(service, config.self()));
            }

            @Override
            public Option<QuorumLossSnapshot> quorumLossSnapshot() {
                return Option.option(quorumLossDetector).map(QuorumLossSnapshot::from);
            }

            @Override
            public Option<CoreAbsenceSnapshot> coreAbsenceSnapshot() {
                return Option.option(coreAbsenceDetector).map(CoreAbsenceSnapshot::from);
            }

            @Override
            public Option<Integer> communityLiveMembers(String communityId) {
                return CommunityLiveMembers.observedByLeader(clusterNode.leaderManager().isLeader(),
                                                             deploymentWiring.clusterModel(),
                                                             kvStore,
                                                             communityLiveness,
                                                             communityId);
            }

            @Override
            public Option<OwnershipEpochHighWater> ownershipEpochHighWater() {
                return Option.some(ownershipEpochHighWaterInstance);
            }

            @Override
            public Set<NodeId> connectedPeerIds() {
                // Use activePeers (CONNECTED + EVICTED) to match the quorum-counting
                // semantics inside QuicClusterNetwork.activeConnectedCount. Without this,
                // a brief EVICTED transition on any peer flickers the externally-visible
                // /api/cluster/topology.connectedPeerCount below quorum.
                return clusterNode.network()
                                  .activePeers();
            }

            @Override
            public boolean isLeader() {
                return clusterNode.leaderManager()
                                  .isLeader();
            }

            @Override
            public org.pragmatica.consensus.rabia.VoterReconfigurationStatus voterReconfigurationStatus() {
                return clusterNode.voterReconfigurationStatus();
            }

            /// Ruling C-RHa-2 (a), #4115: read by the exit-75 arm of [OwnRestoreWatchdog]; deleted with the re-persist
            /// fence in RHc.
            @Override
            public Option<Cause> restoredStateSaveFailure() {
                return clusterNode.restoredStateSaveFailure();
            }

            @Override
            public Set<NodeId> coreNodeIds() {
                return configuredWorker(config)
                       ? membershipFsm.memberDescriptors()
                                      .keySet()
                                      .stream()
                                      .filter(node -> isCoreMember(membershipFsm, node))
                                      .collect(Collectors.toUnmodifiableSet())
                       : installedVoterIds(clusterNode);
            }

            @Override
            public boolean isConfiguredWorker() {
                return AetherNode.configuredWorker(config);
            }

            @Override
            public boolean hasCompleteClusterView() {
                return config.workerConfig()
                             .isEmpty()
                       && config.topology()
                                .coreNodes()
                                .stream()
                                .anyMatch(info -> info.id()
                                                      .equals(self()) && "core".equalsIgnoreCase(info.labels()
                                                                                                     .getOrDefault(NodeInfo.LABEL_ROLE,
                                                                                                                   "core")));
            }

            @Override
            public boolean isReady() {
                return runtimeReady(clusterNode);
            }

            @Override
            public Option<NodeId> leader() {
                return clusterNode.leaderManager()
                                  .leader();
            }

            @Override
            public SchemaOrchestratorService schemaOrchestrator() {
                return clusterDeploymentManager.schemaOrchestrator();
            }

            @Override
            public int managementPort() {
                return config.managementPort();
            }

            @Override
            public int appHttpPort() {
                return config.appHttp()
                             .enabled()
                       ? config.appHttp()
                               .port()
                       : 0;
            }

            @Override
            public long uptimeSeconds() {
                return (System.currentTimeMillis() - startTimeMs) / 1000;
            }

            @Override
            public List<NodeId> initialTopology() {
                return config.topology()
                             .coreNodes()
                             .stream()
                             .map(NodeInfo::id)
                             .toList();
            }

            @Override
            public TopologyConfig topologyConfig() {
                return config.topology();
            }

            @Contract
            @Override
            public void route(Message message) {
                router.route(message);
            }

            @Contract
            @Override
            public void blackhole(boolean enabled) {
                clusterNode.network().blackhole(enabled);
                swimHealthDetector.setSwimBlackholed(enabled);
            }

            @Contract
            @Override
            public void partitionFrom(java.util.Set<NodeId> unreachable) {
                var cut = java.util.Set.copyOf(unreachable);

                clusterNode.network().setInboundFaultFilter((peer, _) -> !cut.contains(peer));
                swimHealthDetector.setSwimPeerPartition(cut);
            }

            @Override
            public Unit setInboundFaultFilter(java.util.function.BiPredicate<NodeId, Message.Wired> filter) {
                return clusterNode.network()
                                  .setInboundFaultFilter(filter);
            }

            @Override
            public MembershipView membershipView() {
                // H.2 (spec §H): SWIM does not observe self — the local detector returns
                // only remote peers' health. Inject `self → HEALTHY` so the derived view
                // correctly reports the local node as present (assuming the node has
                // reached `NodeLifecycle.ACTIVE` and is serving requests).
                //
                // RC1 Step 5: external accessor uses the strict factory so a minority-side
                // node reports empty `presentMembers()` instead of leaking local-SWIM-derived
                // claims that the majority has likely re-routed past. Quorum source is the
                // TopologyObserver's `quorumEstablished` AtomicBoolean — single truth.
                //
                // RC1 reachability-aggregator landing: the strict view also consults the
                // leader-broadcast cluster-canonical reachability snapshot to confirm
                // presence when local SWIM hasn't yet acked HEALTHY (closes the
                // per-reader-variance window without breaking the SWIM-faulty downgrade).
                // See aether/docs/specs/reachability-aggregator-spec.md Layer 5.
                return MembershipView.strict(() -> {
                                                 var swim = swimHealthDetector.currentHealth()
                                                                              .or(() -> HealthSnapshot.healthSnapshot(Map.of()));
                                                 var merged = new HashMap<>(swim.peerHealth());

                                                 merged.putIfAbsent(config.self(), SwimHealth.HEALTHY);

                                                 return Option.some(HealthSnapshot.healthSnapshot(merged));
                                             },
                                             ((TopologyObserver) clusterNode.topologyManager()).inQuorum());
            }
        }
        var invocationOut = SliceRuntimeAssembly.invocation(new SliceRuntimeAssembly.InvocationInputs(config,
                                                                                                      kvStore,
                                                                                                      clusterNode,
                                                                                                      serializer,
                                                                                                      deserializer,
                                                                                                      switchableCluster));
        var httpRoutePublisher = invocationOut.httpRoutePublisher();
        var invocationMetrics = invocationOut.invocationMetrics();
        var logLevelRegistry = invocationOut.logLevelRegistry();
        var traceStore = invocationOut.traceStore();
        var observabilityBaseline = invocationOut.observabilityBaseline();
        var configRegistry = invocationOut.configRegistry();
        var invocationHandler = invocationOut.invocationHandler();
        var deploymentMetricsCollector = DeploymentMetricsCollector.deploymentMetricsCollector(config.self(),
                                                                                               clusterNode.network());
        var deploymentMetricsScheduler = DeploymentMetricsScheduler.deploymentMetricsScheduler(config.self(),
                                                                                               clusterNode.network(),
                                                                                               deploymentMetricsCollector);
        var initialTopology = config.topology().coreNodes().stream().map(NodeInfo::id).toList();
        var schemaPolicy = SchemaPolicy.schemaPolicy();
        var schemaManager = AetherSchemaManager.aetherSchemaManager(schemaPolicy);
        var repository = compositeRepository(repositories);
        var connectionProvider = DatasourceConnectionProvider.datasourceConnectionProvider();
        var schemaOrchestrator = SchemaOrchestratorService.schemaOrchestratorService(clusterNode,
                                                                                     kvStore,
                                                                                     artifactStore,
                                                                                     repository,
                                                                                     schemaManager,
                                                                                     connectionProvider,
                                                                                     config.self(),
                                                                                     delegateRouter);
        var lifecycleManager = TopologyAssembly.sourceLifecycle(new TopologyAssembly.SourceLifecycleInputs(config,
                                                                                                           kvStore,
                                                                                                           clusterNode,
                                                                                                           membershipFsmRef));
        var deploymentMap = DeploymentMap.deploymentMap();
        // #114 W2c + Wave 2 / W3+W6: CDM membership source is the per-node MembershipFsm's
        // CORE-SCOPED counting projection (lazy deref — the FSM holder is populated before the
        // CDM reconcile loop first runs). Core-scoping at THIS seam makes role assignment count
        // cores only (W3 — a would-be core below coreMax is never mis-assigned WORKER because
        // workers inflated the count) and keeps workers out of activeNodes()/allocatableNodes()/
        // AllocationPool.coreNodes, so CORE_ONLY placement can never land on a worker (W6).
        // Wave 9 item 5 (M4 sentinel): before the FSM holder is populated (boot window), the
        // supplier yields the identity-distinguished `MEMBERSHIP_NOT_WIRED` sentinel (NOT an
        // empty set) so a stale-entry cleanup that races the wiring no-ops instead of
        // mass-classifying every KV-known member as departed.
        Supplier<Set<NodeId>> cdmCoreCountedMembersSupplier = () -> Option.option(membershipFsmRef.get())
                                                                          .map(fsm -> installedCorePlacementMembers(fsm.coreCountedMembers(),
                                                                                                                    installedVoterIds(clusterNode)))
                                                                          .or(MembershipFsm.MEMBERSHIP_NOT_WIRED);
        // B4 (membership v2 §7.5): the CDM allocatable-gate reads the leader readiness view (READY
        // peers + self) instead of a KV lifecycle atom. Late-bound — the pong fan + self-state holder are
        // constructed further below; this ref mirrors the late-bound supplier pattern.
        var cdmReadyNodesRef = new AtomicReference<Supplier<Set<NodeId>>>(Set::of);
        Supplier<Set<NodeId>> stableCdmReadyNodesSupplier = () -> cdmReadyNodesRef.get()
                                                                                  .get();
        var retirementIndexesOut = TopologyAssembly.retirementIndexes(new TopologyAssembly.RetirementIndexesInputs(kvStore,
                                                                                                                   clusterNode));
        var communityRetirements = retirementIndexesOut.communityRetirements();
        var nodeReplacements = retirementIndexesOut.nodeReplacements();
        var upgradeRuns = retirementIndexesOut.upgradeRuns();

        DhtAssembly.dhtReplicationRestore(new DhtAssembly.DhtReplicationRestoreInputs(config,
                                                                                      kvStore,
                                                                                      clusterNode,
                                                                                      dhtNode,
                                                                                      cacheDhtConfig,
                                                                                      dhtSettlement));
        var cdmDrainingNodesRef = new AtomicReference<Supplier<Set<NodeId>>>(Set::of);
        Supplier<Set<NodeId>> stableCdmDrainingNodesSupplier = () -> retirementCandidates(communityRetirements.including(cdmDrainingNodesRef.get()
                                                                                                                                            .get()),
                                                                                          clusterNode,
                                                                                          membershipFsmRef::get,
                                                                                          kvStore,
                                                                                          nodeReplacements,
                                                                                          readyCoreCandidates(stableCdmReadyNodesSupplier.get(),
                                                                                                              membershipFsmRef::get));
        // #241 (worker-membership-spec §4.1 / D2): the CDM resolves a joining worker's membership
        // source at role-assignment time to mint/reuse its per-source community. Reads the last-wins
        // MemberDescriptor.source from the membership FSM (retained even across DEAD/rejoin), through
        // the same shared membershipFsmRef the other CDM suppliers deref. Absent → none() → "default".
        Function<NodeId, Option<String>> cdmMemberSourceSupplier = nodeId -> Option.option(membershipFsmRef.get())
                                                                                   .flatMap(fsm -> fsm.memberDescriptor(nodeId))
                                                                                   .map(MemberDescriptor::source);
        // #2937: local membership's DEAD set, through the same shared membershipFsmRef; empty until the FSM is installed.
        Supplier<Map<NodeId, MemberDescriptor>> cdmDeadMembersSupplier = () -> Option.option(membershipFsmRef.get())
                                                                                     .map(MembershipFsm::deadMembers)
                                                                                     .or(Map.of());
        var clusterDeploymentManager = ClusterDeploymentManager.clusterDeploymentManager(config.self(),
                                                                                         clusterNode,
                                                                                         kvStore,
                                                                                         delegateRouter,
                                                                                         initialTopology,
                                                                                         clusterNode.topologyManager(),
                                                                                         config.atomicity(),
                                                                                         config.topology().coreMax(),
                                                                                         config.timeouts()
                                                                                               .deployment()
                                                                                               .reconciliationInterval(),
                                                                                         schemaOrchestrator,
                                                                                         cdmCoreCountedMembersSupplier,
                                                                                         stableCdmReadyNodesSupplier,
                                                                                         stableCdmDrainingNodesSupplier,
                                                                                         cdmMemberSourceSupplier,
                                                                                         config.deploymentDefaults()
                                                                                               .communitySizing(),
                                                                                         cdmDeadMembersSupplier);
        var loadBalancerManager = config.environment()
                                        .flatMap(EnvironmentIntegration::loadBalancer)
                                        .map(provider -> LoadBalancerManager.loadBalancerManager(config.self(),
                                                                                                 kvStore,
                                                                                                 clusterNode.topologyManager(),
                                                                                                 provider,
                                                                                                 config.appHttp().port(),
                                                                                                 reactors.executor("LoadBalancerManager")));
        var discoveryProvider = config.environment().flatMap(EnvironmentIntegration::discovery);
        var registriesOut = SliceRuntimeAssembly.registries();
        var endpointRegistry = registriesOut.endpointRegistry();
        var topicSubscriptionRegistry = registriesOut.topicSubscriptionRegistry();
        var scheduledTaskRegistry = registriesOut.scheduledTaskRegistry();
        var streamConsumerRegistry = registriesOut.streamConsumerRegistry();
        var scheduledTaskStateRegistry = registriesOut.scheduledTaskStateRegistry();
        var httpRouteRegistry = registriesOut.httpRouteRegistry();
        var clusterSyncOut = ClusterSyncAssembly.clusterSync(new ClusterSyncAssembly.ClusterSyncInputs(config,
                                                                                                       kvStore,
                                                                                                       clusterNode,
                                                                                                       leaderTerm,
                                                                                                       epochSources,
                                                                                                       snapshotSource,
                                                                                                       metricsCollectorRef,
                                                                                                       invocationMetrics,
                                                                                                       cdmReadyNodesRef,
                                                                                                       cdmDrainingNodesRef,
                                                                                                       periodicTasks::defer));
        var metricsCollector = clusterSyncOut.metricsCollector();
        // #3980 D1 INV-P': the receiver compares the drain head's processToken with this process's boot token.
        metricsCollector.setSelfBootToken(() -> bootToken);
        var peerObservationStore = clusterSyncOut.peerObservationStore();
        var isLeaderSupplier = clusterSyncOut.isLeaderSupplier();
        var workerProjectionFreshRef = clusterSyncOut.workerProjectionFreshRef();
        var nodeReportedStateHolder = clusterSyncOut.nodeReportedStateHolder();
        var drainCommandRegistry = clusterSyncOut.drainCommandRegistry();
        var pongSignalFan = clusterSyncOut.pongSignalFan();
        var rabiaTermSupplier = clusterSyncOut.rabiaTermSupplier();
        var leaderEpochSupplier = clusterSyncOut.leaderEpochSupplier();
        var metricsScheduler = clusterSyncOut.metricsScheduler();
        var currentGenerationEpochSupplier = clusterSyncOut.currentGenerationEpochSupplier();
        var clusterConfigReader = clusterSyncOut.clusterConfigReader();
        var clusterCommandApplier = clusterSyncOut.clusterCommandApplier();
        var leaderAwareSnapshotSource = clusterSyncOut.leaderAwareSnapshotSource();
        var drain = DrainAssembly.drainInfrastructure(new DrainAssembly.InfrastructureInputs(config,
                                                                                             kvStore,
                                                                                             clusterNode,
                                                                                             invocationHandler,
                                                                                             workerProjectionFreshRef,
                                                                                             departingSendersRef,
                                                                                             metricsCollector,
                                                                                             dhtRebalancer,
                                                                                             dhtTopologyListener,
                                                                                             nodeReportedStateHolder,
                                                                                             storageSetups,
                                                                                             jvmExit));
        var inFlightTrackerForDrain = drain.inFlightTrackerForDrain();
        var clusterEventDrainEmitterRef = drain.clusterEventDrainEmitterRef();
        var departurePushObserverRef = drain.departurePushObserverRef();
        var scheduledTaskDrainHookRef = drain.scheduledTaskDrainHookRef();
        var drainProcedure = drain.drainProcedure();
        var communityDrain = drain.communityDrain();
        // #3413 P11a: ONE boot-token registry per process (shared below by SWIM and the QUIC transport) and ONE drain ledger writer, the only
        // writer of the ledger and of the registry mirror. Built before the topology manager, which drains through it.
        var bootTokens = BootTokens.bootTokens(bootToken);
        var drainLedgerWriter = DrainLedgerWriter.drainLedgerWriter(() -> kvStore.getTyped(DrainLedgerKey.INSTANCE,
                                                                                           AetherValue.DrainLedger.class),
                                                                    () -> DrainAssembly.committedCoreAuthority(kvStore.getTyped(LeaderKey.INSTANCE,
                                                                                                                                LeaderValue.class),
                                                                                                               config.self(),
                                                                                                               clusterNode.leaderManager()::isLeader,
                                                                                                               clusterNode::isActive),
                                                                    clusterCommandApplier,
                                                                    bootTokens,
                                                                    drainCommandRegistry,
                                                                    () -> Option.option(membershipFsmRef.get()),
                                                                    clusterNode.leaderManager()::leadershipGeneration);
        // The slice rows come from the deployment wiring, built after the topology manager the drain ledger's floor reads them for.
        var sliceRowsRef = new AtomicReference<SliceRowSource>();
        var topologyManagerOut = TopologyAssembly.topologyManager(new TopologyAssembly.TopologyManagerInputs(config,
                                                                                                             kvStore,
                                                                                                             clusterNode,
                                                                                                             membershipFsmRef,
                                                                                                             lifecycleManager,
                                                                                                             deploymentMap,
                                                                                                             stableCdmReadyNodesSupplier,
                                                                                                             nodeReplacements,
                                                                                                             metricsCollector,
                                                                                                             isLeaderSupplier,
                                                                                                             drainLedgerWriter,
                                                                                                             clusterConfigReader,
                                                                                                             clusterCommandApplier,
                                                                                                             leaderAwareSnapshotSource,
                                                                                                             sliceRowsRef,
                                                                                                             periodicTasks::defer));
        var effectivePhaseSupplier = topologyManagerOut.effectivePhaseSupplier();
        var swimHealthDetectorHolder = topologyManagerOut.swimHealthDetectorHolder();
        var leaderReconcilerRef = topologyManagerOut.leaderReconcilerRef();
        var configuredCoreCountSupplier = topologyManagerOut.configuredCoreCountSupplier();
        var clusterTopologyManager = topologyManagerOut.clusterTopologyManager();
        var coreAdmission = topologyManagerOut.coreAdmission();
        var controller = DecisionTreeController.decisionTreeController(config.controllerConfig());
        var mavenProtocolHandler = MavenProtocolHandler.mavenProtocolHandler(artifactStore);
        var deploymentManager = DeploymentManager.deploymentManager(clusterNode, kvStore);
        var alertManager = AlertManager.alertManager(clusterNode, kvStore);

        alertManager.bindAlertConfig(resolveAlertConfig(config));
        var dynamicConfigManager = resourceProviderSetup.dynamicProvider()
                                                        .map(dp -> DynamicConfigManager.dynamicConfigManager(clusterNode,
                                                                                                             kvStore,
                                                                                                             dp,
                                                                                                             config.self()));
        // #774: the config change feed is registered BEFORE the FSM listener (`nodeDeploymentManager::onConfigChanged`,
        // registered with the KV routes), so a Watched subscription is triggered ahead of the legacy push path.
        dynamicConfigManager.onPresent(dcm -> dcm.onApplied(CONFIG_CHANGE_FEED_LISTENER, configChangeFeed::publish));
        var minuteAggregator = MinuteAggregator.minuteAggregator();
        var gcMetricsCollector = GCMetricsCollector.gcMetricsCollector();
        var eventLoopMetricsCollector = EventLoopMetricsCollector.eventLoopMetricsCollector(config.timeouts()
                                                                                                  .observability()
                                                                                                  .eventLoopProbe()
                                                                                                  .millis());
        var snapshotCollector = ComprehensiveSnapshotCollector.comprehensiveSnapshotCollector(gcMetricsCollector,
                                                                                              eventLoopMetricsCollector,
                                                                                              rabiaMetricsCollector,
                                                                                              invocationMetrics,
                                                                                              minuteAggregator);
        var artifactMetricsCollector = ArtifactMetricsCollector.artifactMetricsCollector(artifactStore);
        var eventAggregatorOut = ClusterEventsAssembly.eventAggregator(new ClusterEventsAssembly.EventAggregatorInputs(config,
                                                                                                                       kvStore,
                                                                                                                       hlcClock,
                                                                                                                       clusterDeploymentManager,
                                                                                                                       isLeaderSupplier,
                                                                                                                       clusterTopologyManager,
                                                                                                                       periodicTasks::defer));
        var clusterEventsHlcClock = eventAggregatorOut.clusterEventsHlcClock();
        var clusterEventsPublisherRef = eventAggregatorOut.clusterEventsPublisherRef();
        var clusterEventsConsumerRef = eventAggregatorOut.clusterEventsConsumerRef();
        var clusterEventsControllerRef = eventAggregatorOut.clusterEventsControllerRef();
        var clusterEventsStreamName = eventAggregatorOut.clusterEventsStreamName();
        var clusterEventsOwnerCheck = eventAggregatorOut.clusterEventsOwnerCheck();
        var eventAggregator = eventAggregatorOut.eventAggregator();
        var operatorWarningSink = eventAggregatorOut.operatorWarningSink();
        // #2825: stream data of an earlier NodeId under the data root is reported, never touched
        reportAbandonedStreamData(operatorWarningSink, config, storageIdentity);
        // A0b: the storage instances were built before this sink existed; hand it to them now.
        StorageFactory.bindOperatorWarnings(storageSetups, operatorWarningSink);
        // D1 (KVStore dispatcher design §3.6): so was the node's store; its dispatcher events reach this node's sink from here on.
        kvDispatchEvents.operatorWarnings(operatorWarningSink);
        // #2258: the DHT engine's capacity transitions of this node become operator warnings (the engine knows no warning type)
        var dhtCapacityWarnings = DhtCapacityWarnings.dhtCapacityWarnings(config.self().id());

        dhtCapacityWarnings.operatorWarnings(operatorWarningSink);
        dhtNode.storage().capacityListener(dhtCapacityWarnings);
        // #2136: the stuck-SYNCING voter warnings, raised by the core voter reconciler's evidence (built before this sink)
        topologyManagerOut.stuckSyncingVoters().operatorWarnings(operatorWarningSink);
        // Phase-3 design 8: the deployment engine this node runs. ONE boot-token registry per process (shared below by SWIM and the QUIC
        // transport), read by the FSM2 routes at delivery; the engine marker guard; and the one place every engine-dependent hook is bound.
        var deploymentMeters = new CompositeMeterRegistry();
        // Delta 7: ONE admission seam, the deployment engine's only reader of the boot-token registry and of membership's incarnations.
        // Membership is assembled later, so its incarnations are bound through the holder; nothing reads them before it is set
        // (`AdmissionSeam.unboundReads` stays 0, DeploymentWiringBootTest).
        var admissionSeam = AdmissionSeam.boundLate(bootTokens::tokenOf,
                                                    () -> Option.option(membershipFsmRef.get()).map(AetherNode::incarnationsOf));
        var deploymentWiring = DeploymentWiring.deploymentWiring(config,
                                                                 configuredWorker(config),
                                                                 kvStore,
                                                                 admissionSeam,
                                                                 deploymentMeters,
                                                                 operatorWarningSink,
                                                                 () -> drainProcedure.state() != DrainProcedure.DrainState.INACTIVE,
                                                                 identityRefusedExit);

        sliceRowsRef.set(deploymentWiring.sliceRows());
        AssemblyObserver.sliceRows(sliceRowsRef);
        // #1564 / #1617 (R10): deploy warnings are raised through this node's operator-warning sink.
        var blueprintService = BlueprintService.blueprintService(clusterNode,
                                                                 kvStore,
                                                                 repository,
                                                                 artifactStore,
                                                                 resourceProviderSetup.nodeComposite(),
                                                                 operatorWarningSink,
                                                                 config.appHttp()
                                                                       .apiVersioningDetection()
                                                                       .isHeaderMode(),
                                                                 deploymentWiring.applyRecords());

        ClusterEventsAssembly.eventTick(new ClusterEventsAssembly.EventTickInputs(eventAggregator, periodicTasks::defer));
        var placementReconciler = TopologyAssembly.placementReconciler(new TopologyAssembly.PlacementReconcilerInputs(config,
                                                                                                                      kvStore,
                                                                                                                      clusterNode,
                                                                                                                      hlcClock,
                                                                                                                      membershipFsmRef,
                                                                                                                      lifecycleManager,
                                                                                                                      deploymentMap,
                                                                                                                      stableCdmReadyNodesSupplier,
                                                                                                                      stableCdmDrainingNodesSupplier,
                                                                                                                      isLeaderSupplier,
                                                                                                                      clusterCommandApplier,
                                                                                                                      drain,
                                                                                                                      clusterTopologyManager,
                                                                                                                      eventAggregator,
                                                                                                                      operatorWarningSink));

        ClusterEventsAssembly.eventSinks(new ClusterEventsAssembly.EventSinksInputs(config,
                                                                                    clusterNode,
                                                                                    traceStore,
                                                                                    clusterEventDrainEmitterRef,
                                                                                    departurePushObserverRef,
                                                                                    drainProcedure,
                                                                                    alertManager,
                                                                                    clusterEventsHlcClock,
                                                                                    eventAggregator,
                                                                                    kvStore,
                                                                                    clusterEventsStreamName));
        var controlLoop = ControlLoop.controlLoop(config.self(),
                                                  controller,
                                                  metricsCollector,
                                                  Option.some(invocationMetrics),
                                                  clusterNode,
                                                  kvStore,
                                                  config.controllerConfig().scalingConfig().evaluationInterval(),
                                                  config.controllerConfig(),
                                                  delegateRouter::route);
        // D1-react (KVStore dispatcher design §3.5.1 row 39): the slice cooldown request runs on the control loop's react executor.
        controlLoop.installReactExecutor(reactors.executor("ControlLoop"));
        metricsScheduler.setSourceMetricsSupplier(() -> List.copyOf(controlLoop.communitySnapshots().values()));
        var workerMetricsAggregator = WorkerMetricsAggregator.workerMetricsAggregator(config.self(),
                                                                                      () -> config.self()
                                                                                                  .id(),
                                                                                      invocationMetrics,
                                                                                      snapshot -> publishSourceMetrics(clusterNode,
                                                                                                                       membershipFsmRef::get,
                                                                                                                       controlLoop,
                                                                                                                       snapshot),
                                                                                      config.controllerConfig()
                                                                                            .scalingConfig()
                                                                                            .evaluationInterval()
                                                                                            .millis());
        // #1573: rollback policy is cluster-wide — the committed cluster TOML's [rollback] section, read at every
        // decision, so committing `enabled = false` turns automatic rollback off without a restart.
        var rollbackManager = RollbackManager.rollbackManager(config.self(),
                                                              () -> committedRollbackPolicy(clusterConfigReader),
                                                              clusterNode,
                                                              kvStore,
                                                              clusterNode.leaderManager(),
                                                              delegateRouter::route,
                                                              operatorWarningSink);
        // D1-react (KVStore dispatcher design §3.5.1 row 19): the record derivation and its bounded retry run on the rollback
        // manager's react executor.
        rollbackManager.installReactExecutor(reactors.executor("RollbackManager"));
        // #1573: the one producer of AllInstancesFailed. Every node ships its slice execution outcomes on the
        // cluster-sync pong; the leader alone judges "every ACTIVE instance of this version is broken" and
        // routes the event to rollback, the cluster event and the alert. The tick forgets its state on a
        // non-leader, so a new leader starts from fresh windows.
        // F5b (phase-3 design 8.2 D-10): under FSM2 the ACTIVE instances come from the current SliceObservedKey rows, since FSM2
        // writes no NodeArtifactKey and the legacy source would leave the detector, and #1573 auto-rollback, inert.
        var allInstancesFailedDetector = AllInstancesFailedDetector.allInstancesFailedDetector(metricsCollector::allObservations,
                                                                                               deploymentWiring.source("B22.AllInstancesFailedDetector.activeInstances",
                                                                                                                       () -> ObservedSourceWiring.observedActiveInstances(kvStore,
                                                                                                                                                                          Option.option(membershipFsmRef.get()),
                                                                                                                                                                          admissionSeam),
                                                                                                                       () -> activeInstancesByArtifact(deploymentMap,
                                                                                                                                                       Option.option(membershipFsmRef.get()))),
                                                                                               isLeaderSupplier,
                                                                                               delegateRouter::route,
                                                                                               System::currentTimeMillis);

        periodicTasks.defer(() -> SharedScheduler.scheduleAtFixedRate(allInstancesFailedDetector::tick,
                                                                      config.timeouts().cluster().pingInterval(),
                                                                      config.timeouts().cluster().pingInterval()));
        var sliceInvokerOut = SliceRuntimeAssembly.sliceInvoker(new SliceRuntimeAssembly.SliceInvokerInputs(config,
                                                                                                            delegateRouter,
                                                                                                            kvStore,
                                                                                                            deferredInvoker,
                                                                                                            clusterNode,
                                                                                                            serializer,
                                                                                                            deserializer,
                                                                                                            baseDhtClient,
                                                                                                            cacheDhtClient,
                                                                                                            contentStorage,
                                                                                                            resourceProviderSetup,
                                                                                                            switchableCluster,
                                                                                                            invocationMetrics,
                                                                                                            invocationHandler,
                                                                                                            endpointRegistry,
                                                                                                            topicSubscriptionRegistry,
                                                                                                            scheduledTaskRegistry,
                                                                                                            scheduledTaskStateRegistry,
                                                                                                            scheduledTaskDrainHookRef,
                                                                                                            deploymentManager,
                                                                                                            operatorWarningSink));
        var sliceInvoker = sliceInvokerOut.sliceInvoker();
        var scheduledTaskManager = sliceInvokerOut.scheduledTaskManager();
        // D1-react (KVStore dispatcher design §3.5.1 rows 25/28): registry-driven timer arms run on the scheduler's react executor.
        scheduledTaskManager.installReactExecutor(reactors.executor("ScheduledTaskRegistry"));
        var selfAddress = findSelfAddress(config);
        // #3028 (design 4 rule 2): the last argument binds: after every delivered replay burst the legacy NDM sweeps the slices it holds without a delivered entry.
        var nodeDeploymentManager = NodeDeploymentManager.nodeDeploymentManagerFromSnapshot(config.self(),
                                                                                            selfAddress,
                                                                                            delegateRouter,
                                                                                            sliceStore,
                                                                                            switchableCluster,
                                                                                            kvStore,
                                                                                            invocationHandler,
                                                                                            config.sliceAction(),
                                                                                            nodeCodec,
                                                                                            Option.some(httpRoutePublisher),
                                                                                            Option.some(sliceInvoker),
                                                                                            config.timeouts()
                                                                                                  .deployment()
                                                                                                  .activationChain(),
                                                                                            config.timeouts()
                                                                                                  .deployment()
                                                                                                  .transitionRetryDelay(),
                                                                                            currentGenerationEpochSupplier,
                                                                                            deploymentWiring.replayEnd(kvStore),
                                                                                            deploymentWiring.nodeStop());
        // #1935: a declared stream consumer that cannot be registered reaches THIS node's event log.
        nodeDeploymentManager.setOperatorWarningSink(operatorWarningSink);
        configChangeFeed.setOperatorWarningSink(operatorWarningSink);
        // B4, B10, B11 (design 8.3): B10 and B11 reach a FSM2 core's cluster FSM as `WorkerJoin` (#2762); B4 is a FSM2 worker's entry edge (F3). B12 is bound to the cluster FSM2 below.
        var passiveClientActivation = deploymentWiring.passiveClientSwitch(() -> reconcileNodeActivation(() -> runtimeReady(clusterNode),
                                                                                                         nodeDeploymentManager));
        var workerAdmissionJoin = deploymentWiring.workerJoin("B10.WorkerAdmission",
                                                              clusterDeploymentManager::onWorkerJoin);
        var placementRedrive = deploymentWiring.placementRedrive(clusterDeploymentManager::onNodePlacementPut);
        var drainReportTarget = deploymentWiring.drainReport(clusterDeploymentManager::onNodeDraining);
        // B14 (design 4.4): under FSM2 a core's leader FSM is judged when the committed snapshot is restored; under LEGACY this adds nothing.
        clusterNode.onStateRestored(deploymentWiring.stateRestored());
        // B18, B19 (design 12 item 4b): under FSM2 the CTM's confirmed reap and the operator --force clear retire the node's directive and
        // departure record in one transaction, retried while the record is the one first read, until it commits, nothing is left, or this node
        // stops (`periodicTasks` is cancelled first thing in `stop()`), raising one overdue event if still refused after its bound; under LEGACY they
        // retire nothing.
        var retirement = TerminationRetirement.production(kvStore,
                                                          clusterCommandApplier,
                                                          periodicTasks::isCancelled,
                                                          operatorWarningSink,
                                                          path -> deploymentMeters.counter("aether_reap_decided_unknown_token_total",
                                                                                           "path",
                                                                                           path)
                                                                                  .increment());

        clusterTopologyManager.setTerminationRetirements(deploymentWiring.reaperRetirement(retirement),
                                                         deploymentWiring.forceClearRetirement(retirement));
        // #1654: genesis seat warnings raised by the consensus engine reach THIS node's event log.
        clusterNode.useOperatorWarningSink(operatorWarningSink);
        // #1654: the remedy sentence is chosen at raise time from the live auto-heal state and from whether a compute provider exists (the
        // lifecycle manager's own gate), so the warning is true in every state. The binding is `GenesisSeatRemedy.remedyBinding`, tested there.
        clusterNode.useGenesisSeatRemedy(GenesisSeatRemedy.remedyBinding(clusterTopologyManager::isAutoHealEnabled,
                                                                         lifecycleManager,
                                                                         config.autoHeal()));
        // FDB-2a: a migration fenced in the database for long, and an unfenced CockroachDB run, reach the event log.
        schemaOrchestrator.setOperatorWarningSink(operatorWarningSink);
        var appHttpServerOut = SliceRuntimeAssembly.appHttpServer(new SliceRuntimeAssembly.AppHttpServerInputs(config,
                                                                                                               clusterNode,
                                                                                                               serializer,
                                                                                                               deserializer,
                                                                                                               membershipFsmRef,
                                                                                                               leaderCatchUpGate,
                                                                                                               httpRoutePublisher,
                                                                                                               invocationMetrics,
                                                                                                               httpRouteRegistry,
                                                                                                               workerProjectionFreshRef,
                                                                                                               inFlightTrackerForDrain,
                                                                                                               deploymentManager,
                                                                                                               operatorWarningSink,
                                                                                                               sliceInvoker));
        var serverBossGroup = appHttpServerOut.serverBossGroup();
        var serverWorkerGroup = appHttpServerOut.serverWorkerGroup();
        var taskGroupOwnerResolver = appHttpServerOut.taskGroupOwnerResolver();
        var workerEndpointDirectory = appHttpServerOut.workerEndpointDirectory();
        var appHttpServer = appHttpServerOut.appHttpServer();
        // U2: `[app-http.upload] streaming_ingest` writes upload bodies to the node's content storage.
        appHttpServer.setUploadStorage(contentStorage);
        var storageMaintenanceOut = StorageAssembly.storageMaintenance(new StorageAssembly.StorageMaintenanceInputs(config,
                                                                                                                    storageSetups,
                                                                                                                    operatorWarningSink));
        var delegatedStorageAdapter = storageMaintenanceOut.delegatedStorageAdapter();
        var storageMaintenanceDriver = storageMaintenanceOut.storageMaintenanceDriver();
        // #800: the maintenance gauges, in the registry the Management API scrapes (the management server joins it below).
        storageMaintenanceDriver.registerMeters(deploymentMeters);
        var consumerGroupRegistry = ConsumerGroupRegistry.consumerGroupRegistry();
        var consumerGroupCoordinator = ConsumerGroupCoordinator.consumerGroupCoordinator(clusterNode,
                                                                                         consumerGroupRegistry,
                                                                                         epochSources.leaderEpoch(),
                                                                                         StreamLives.committedIn(kvStore));
        var managementServerRef = new AtomicReference<Option<ManagementServer>>(Option.empty());
        // Hoisted before collectRouteEntries (Wave 9 Fix A): the PASSIVE→process-exit-drain bridge
        // routes through this detector's windowed path, so the route-collection needs the ref
        // (the detector itself is constructed below and `set` into the ref before routing starts).
        var quorumLossDetectorRef = new AtomicReference<QuorumLossDetector>();
        // #2688: watches the LeaderChange deliveries the toggles receive, for stop() to wait on.
        var leaderDeactivation = LeaderDeactivation.leaderDeactivation();
        var aetherEntries = collectRouteEntries(kvStore,
                                                nodeDeploymentManager,
                                                clusterDeploymentManager,
                                                deploymentWiring,
                                                endpointRegistry,
                                                topicSubscriptionRegistry,
                                                streamConsumerRegistry,
                                                scheduledTaskRegistry,
                                                scheduledTaskStateRegistry,
                                                scheduledTaskManager,
                                                httpRouteRegistry,
                                                metricsCollector,
                                                metricsScheduler,
                                                deploymentMetricsCollector,
                                                deploymentMetricsScheduler,
                                                controlLoop,
                                                sliceInvoker,
                                                invocationHandler,
                                                alertManager,
                                                configRegistry,
                                                logLevelRegistry,
                                                ownershipEpochHighWater,
                                                dynamicConfigManager,
                                                rabiaMetricsCollector,
                                                deploymentManager,
                                                rollbackManager,
                                                artifactMetricsCollector,
                                                deploymentMap,
                                                eventAggregator,
                                                clusterNode.leaderManager(),
                                                appHttpServer,
                                                loadBalancerManager,
                                                (TopologyObserver) clusterNode.topologyManager(),
                                                clusterTopologyManager,
                                                consumerGroupCoordinator,
                                                consumerGroupRegistry,
                                                quorumLossDetectorRef,
                                                managementServerRef,
                                                leaderDeactivation,
                                                config.self(),
                                                membershipFsmRef);

        TopologyAssembly.placementDrainRoutes(new TopologyAssembly.PlacementDrainRoutesInputs(config,
                                                                                              clusterNode,
                                                                                              communityDrain,
                                                                                              placementReconciler,
                                                                                              aetherEntries));
        // #3743: a deposed leader's reconciler never evaluates again, so the loss of leadership itself ends its open stuck-SYNCING episodes.
        aetherEntries.add(MessageRouter.Entry.route(LeaderNotification.LeaderChange.class,
                                                    topologyManagerOut.stuckSyncingVoters()::onLeaderChange));
        DhtAssembly.dhtRoutes(new DhtAssembly.DhtRoutesInputs(config,
                                                              clusterNode,
                                                              dhtNode,
                                                              dhtNetwork,
                                                              dhtClient,
                                                              dhtRebalancer,
                                                              dhtAntiEntropy,
                                                              dhtTopologyListener,
                                                              forwardingClusterNode,
                                                              aetherEntries));
        var growthLog = LoggerFactory.getLogger(AetherNode.class);
        var selfId = config.self();
        // #1978 (I-36): the references a node held to stream-registry entries leave with it. Every node runs the same idempotent sweep on
        // the departure edge; the leader's level reconcile sweeps a node still holding after two passes absent from membership, which
        // covers a missed edge and a failed sweep apply (owner ruling Q19 (a)). The reconcile reads the not-DEAD projection, not the counted one:
        // a draining node is DEPARTING (not counted) while its slices still run, and a refuted drain returns it as a live member.
        var streamRegistry = KvBackedStreamRegistry.kvBackedStreamRegistry(clusterNode, kvStore);

        wireStreamRegistrySweep(aetherEntries, streamRegistry::sweepHoldersOf);
        var streamRegistryHolderReconciler = StreamRegistryHolderReconciler.streamRegistryHolderReconciler(streamRegistry,
                                                                                                           selfId,
                                                                                                           () -> Option.option(membershipFsmRef.get()).map(MembershipFsm::broadcastEligibleMembers),
                                                                                                           isLeaderSupplier);

        periodicTasks.defer(() -> SharedScheduler.scheduleAtFixedRate(streamRegistryHolderReconciler::tick,
                                                                      StreamRegistryHolderReconciler.INTERVAL,
                                                                      StreamRegistryHolderReconciler.INTERVAL));
        var gossipEncryptionOut = SwimAssembly.gossipEncryption(new SwimAssembly.GossipEncryptionInputs(config));
        var rotatingEncryptor = gossipEncryptionOut.rotatingEncryptor();
        var gossipKeyRotationHandler = gossipEncryptionOut.gossipKeyRotationHandler();
        var workerActivationOut = WorkerHierarchyAssembly.workerActivation(new WorkerHierarchyAssembly.WorkerActivationInputs(config,
                                                                                                                              delegateRouter,
                                                                                                                              kvStore,
                                                                                                                              clusterNode,
                                                                                                                              membershipFsmRef,
                                                                                                                              sliceStore,
                                                                                                                              switchableCluster,
                                                                                                                              forwardingClusterNode,
                                                                                                                              communityRetirements,
                                                                                                                              nodeReplacements,
                                                                                                                              upgradeRuns,
                                                                                                                              placementRedrive,
                                                                                                                              workerProjectionFreshRef,
                                                                                                                              swimHealthDetectorHolder,
                                                                                                                              sliceInvoker,
                                                                                                                              aetherEntries,
                                                                                                                              growthLog,
                                                                                                                              selfId,
                                                                                                                              gossipKeyRotationHandler,
                                                                                                                              reactors.executor("WorkerActivation"),
                                                                                                                              drainProcedure,
                                                                                                                              nodeReportedStateHolder,
                                                                                                                              operatorWarningSink));
        var governorAnnouncerHolder = workerActivationOut.governorAnnouncerHolder();
        var communityDirectory = workerActivationOut.communityDirectory();
        var activationKvRouter = workerActivationOut.activationKvRouter();
        // Gossip-key delivery (§5.8 AMENDED): the GossipKeyRotationKey subscription above is the
        // SOLE delivery path. A late joiner that synced AFTER the rotation PUT receives the
        // current rotation as a replayed ValuePut on this normal subscription once the engine
        // activates (sync → activate → replay) — no ad-hoc replayFromStore needed. applyRotation
        // is idempotent, so a later live rotation re-PUT is harmless.
        //
        // #683 round 2 — WHAT THIS ORDERING DOES **NOT** GUARANTEE. An earlier version of this
        // comment said the replay burst "structurally precedes any live apply, so the joiner
        // adopts the cluster key before it sends its first SWIM datagram". The first half is true
        // of KV notification ordering; the second is false of SWIM datagram ordering, and it was
        // the safety argument for late joiners. SWIM starts on QUIC transport-ready
        // (`clusterNode.network().whenReady(startSwimTrigger)`), deliberately BEFORE
        // startClusterAsync() resolves — so the joiner's first SWIM datagram is sent strictly
        // EARLIER in boot than the replay, which is reached only via restore → activate → replay
        // inside the consensus engine.
        //
        // The consequence is a window, not a cycle (corrected under #1200; an earlier version of this
        // comment called it a deadlock). A node booting into a cluster that has already rotated encrypts
        // SWIM under its cluster_secret-derived key, which the rotated accept set no longer contains, so
        // peers drop its datagrams and it drops theirs. But it does not wait for SWIM to find the
        // cluster: a genesis-pending core with no connection to any configured core after
        // PENDING_CORE_ISOLATION_GRACE (2 s) initiates the dial itself, regardless of the single-dialer
        // order (MembershipAssembly#bootstrapInitiator -> isolatedPendingCore), toward the cores it was
        // configured with (--peers, set from AETHER_PEERS for every node the leader mints). Its dial
        // targets come from two redundant feeds that need no decrypt: the FSM descriptors seeded from
        // the configured topology (MembershipAssembly, "Item 1 (activation)") and SWIM seeding
        // (CoreSwimHealthDetector#seedMembers/#seedPeerDirectory). So the joiner forms quorum, syncs, and
        // the replay of the rotation record installs the cluster key, after which SWIM works. Measured
        // on an in-JVM cluster (EmberGossipKeyRotatedJoinTest): the replacement's gossip is rejected for
        // about a second and it is SWIM-present within seconds; the pin goes red when both feeds, or
        // the initiator rule, are removed. TopologyObserverTest.SwimOnlyDialSet pins only that the
        // observer itself starts self-only.
        // The seeds log the rejected datagrams and raise `gossip-key-unknown-from-peer` (and
        // `gossip-key-peer-decrypted` when the sender recovers). GossipKeyRotationBootDivergenceTest
        // pins the encryptor-level divergence only. Admission is a different matter: it is
        // cluster_secret-derived mutual TLS, so a holder of cluster_secret receives the key by replay
        // (#2474).
        var allEntries = new ArrayList<>(clusterNode.routeEntries());

        allEntries.addAll(epochSources.incarnation().routeEntries());
        allEntries.addAll(aetherEntries);
        allEntries.addAll(activationKvRouter.asRouteEntries());
        allEntries.addAll(deploymentWiring.guardEntries());
        // #4061: an undeployed slice's all-instances-failed episodes end with its deployment target.
        allEntries.addAll(KVNotificationRouter.<AetherKey, AetherValue> builder(AetherKey.class)
                                              .onPut(AetherKey.SliceTargetKey.class,
                                                     allInstancesFailedDetector::onSliceTargetPut)
                                              .onRemove(AetherKey.SliceTargetKey.class,
                                                        allInstancesFailedDetector::onSliceTargetRemove)
                                              .build()
                                              .asRouteEntries());
        var swimDetectorOut = SwimAssembly.swimDetector(new SwimAssembly.SwimDetectorInputs(config,
                                                                                            delegateRouter,
                                                                                            clusterNode,
                                                                                            serializer,
                                                                                            deserializer,
                                                                                            jvmExit,
                                                                                            identityRefusedExit,
                                                                                            gossipKeyDivergedExit,
                                                                                            bootToken,
                                                                                            bootTokens,
                                                                                            metricsCollector,
                                                                                            peerObservationStore,
                                                                                            isLeaderSupplier,
                                                                                            leaderEpochSupplier,
                                                                                            effectivePhaseSupplier,
                                                                                            swimHealthDetectorHolder,
                                                                                            operatorWarningSink,
                                                                                            workerMetricsAggregator,
                                                                                            selfId,
                                                                                            rotatingEncryptor,
                                                                                            allEntries));
        var swimBootAtMs = swimDetectorOut.swimBootAtMs();
        var swimIsBootingSupplier = swimDetectorOut.swimIsBootingSupplier();
        var swimHealthDetector = swimDetectorOut.swimHealthDetector();
        var startSwimTrigger = swimDetectorOut.startSwimTrigger();
        var swimConfig = swimDetectorOut.swimConfig();
        var bootIncarnation = swimDetectorOut.bootIncarnation();
        var membershipFsmOut = MembershipAssembly.membershipFsm(new MembershipAssembly.MembershipFsmInputs(config,
                                                                                                           clusterNode,
                                                                                                           membershipFsmRef,
                                                                                                           metricsCollector,
                                                                                                           clusterConfigReader,
                                                                                                           leaderReconcilerRef,
                                                                                                           controlLoop,
                                                                                                           quorumLossDetectorRef,
                                                                                                           swimHealthDetector));
        var membershipConfig = membershipFsmOut.membershipConfig();
        var presenceSampler = membershipFsmOut.presenceSampler();
        var quorumLossDetector = membershipFsmOut.quorumLossDetector();
        var clusterNameSupplier = membershipFsmOut.clusterNameSupplier();
        var membershipFsm = membershipFsmOut.membershipFsm();
        var workerMetadataOut = WorkerHierarchyAssembly.workerMetadata(new WorkerHierarchyAssembly.WorkerMetadataInputs(config,
                                                                                                                        kvStore,
                                                                                                                        clusterNode,
                                                                                                                        nodeCodec,
                                                                                                                        dhtNode,
                                                                                                                        epochSources,
                                                                                                                        hlcClock,
                                                                                                                        bootToken,
                                                                                                                        cacheDhtConfig,
                                                                                                                        switchableCluster,
                                                                                                                        dhtSettlement,
                                                                                                                        dhtWriterStaleWatch,
                                                                                                                        forwardingClusterNode,
                                                                                                                        cdmReadyNodesRef,
                                                                                                                        workerAdmissionJoin,
                                                                                                                        metricsCollector,
                                                                                                                        workerProjectionFreshRef,
                                                                                                                        nodeReportedStateHolder,
                                                                                                                        leaderEpochSupplier,
                                                                                                                        eventAggregator,
                                                                                                                        controlLoop,
                                                                                                                        passiveClientActivation,
                                                                                                                        workerEndpointDirectory,
                                                                                                                        governorAnnouncerHolder,
                                                                                                                        communityDirectory,
                                                                                                                        allEntries,
                                                                                                                        swimHealthDetector,
                                                                                                                        membershipFsm,
                                                                                                                        periodicTasks::defer));
        var routingCoreIds = workerMetadataOut.routingCoreIds();
        var workerMetadataChannel = workerMetadataOut.workerMetadataChannel();
        var replicaClient = workerMetadataOut.replicaClient();
        var governorLookup = workerMetadataOut.governorLookup();
        var communityHealth = workerMetadataOut.communityHealth();
        var candidateHealth = workerMetadataOut.candidateHealth();
        var workerAdmission = workerMetadataOut.workerAdmission();
        var communityHealthRuntime = workerMetadataOut.communityHealthRuntime();
        // End hierarchical health assembly. Missing reports affect placement, never membership death.
        DrainAssembly.bindDrainReport(pongSignalFan, membershipFsm, drainReportTarget);
        var membershipJournalOut = MembershipAssembly.membershipJournal(new MembershipAssembly.MembershipJournalInputs(config,
                                                                                                                       delegateRouter,
                                                                                                                       clusterNode,
                                                                                                                       hlcClock,
                                                                                                                       snapshotSource,
                                                                                                                       metricsCollector,
                                                                                                                       drainLedgerWriter,
                                                                                                                       metricsScheduler,
                                                                                                                       coreAdmission,
                                                                                                                       alertManager,
                                                                                                                       clusterEventsControllerRef,
                                                                                                                       managementServerRef,
                                                                                                                       quorumLossDetectorRef,
                                                                                                                       allEntries,
                                                                                                                       presenceSampler,
                                                                                                                       membershipFsm));
        var transitionJournal = membershipJournalOut.transitionJournal();
        var topologyObserver = membershipJournalOut.topologyObserver();
        var membershipDeltaProjector = membershipJournalOut.membershipDeltaProjector();
        var configuredTransferPeers = membershipJournalOut.configuredTransferPeers();
        var transferPeer = membershipJournalOut.transferPeer();
        var dialingSinceNanos = membershipJournalOut.dialingSinceNanos();
        var leaderReconcilerOut = TopologyAssembly.leaderReconciler(new TopologyAssembly.LeaderReconcilerInputs(config,
                                                                                                                kvStore,
                                                                                                                deploymentWiring.sliceRows(),
                                                                                                                clusterNode,
                                                                                                                dhtNode,
                                                                                                                leaderTerm,
                                                                                                                membershipFsmRef,
                                                                                                                lifecycleManager,
                                                                                                                stableCdmReadyNodesSupplier,
                                                                                                                nodeReplacements,
                                                                                                                upgradeRuns,
                                                                                                                metricsCollector,
                                                                                                                isLeaderSupplier,
                                                                                                                metricsScheduler,
                                                                                                                leaderReconcilerRef,
                                                                                                                configuredCoreCountSupplier,
                                                                                                                clusterTopologyManager,
                                                                                                                coreAdmission,
                                                                                                                clusterEventsOwnerCheck,
                                                                                                                operatorWarningSink,
                                                                                                                placementReconciler,
                                                                                                                managementServerRef,
                                                                                                                membershipConfig,
                                                                                                                presenceSampler,
                                                                                                                clusterNameSupplier,
                                                                                                                topologyManagerOut.coreMembership(),
                                                                                                                periodicTasks::defer));
        var leaderReconciler = leaderReconcilerOut.leaderReconciler();
        var replacementWiring = leaderReconcilerOut.replacementWiring();
        var upgradeWiring = leaderReconcilerOut.upgradeWiring();

        MembershipAssembly.swimObservations(new MembershipAssembly.SwimObservationsInputs(clusterTopologyManager,
                                                                                          swimHealthDetector,
                                                                                          presenceSampler,
                                                                                          membershipFsm,
                                                                                          leaderReconciler));
        var quorumLossInputs = new DrainAssembly.QuorumLossInputs(config,
                                                                  clusterNode,
                                                                  leaderReconciler,
                                                                  quorumLossDetector,
                                                                  membershipFsm,
                                                                  swimHealthDetector,
                                                                  swimIsBootingSupplier,
                                                                  metricsCollector,
                                                                  nodeReportedStateHolder,
                                                                  drainProcedure,
                                                                  alertManager,
                                                                  drainCommandRegistry,
                                                                  drainLedgerWriter,
                                                                  operatorWarningSink,
                                                                  kvStore,
                                                                  deploymentWiring.sliceRows(),
                                                                  pongSignalFan);
        var quorumLossDrain = DrainAssembly.quorumLossDrain(quorumLossInputs);

        AssemblyObserver.quorumLoss(quorumLossInputs, quorumLossDrain, kvStore, pongSignalFan);
        var quorumLossChain = quorumLossDrain.quorumLossChain();
        var coreAbsenceDetector = quorumLossDrain.coreAbsenceDetector();
        var communityLiveness = WorkerHierarchyAssembly.communityReachability(new WorkerHierarchyAssembly.CommunityReachabilityInputs(config,
                                                                                                                                      clusterDeploymentManager,
                                                                                                                                      metricsCollector,
                                                                                                                                      communityDirectory,
                                                                                                                                      allEntries,
                                                                                                                                      membershipFsm,
                                                                                                                                      communityHealth,
                                                                                                                                      communityHealthRuntime));
        var membershipEdgesOut = MembershipAssembly.membershipEdges(new MembershipAssembly.MembershipEdgesInputs(config,
                                                                                                                 delegateRouter,
                                                                                                                 kvStore,
                                                                                                                 clusterNode,
                                                                                                                 serializer,
                                                                                                                 deserializer,
                                                                                                                 storageSetups,
                                                                                                                 dhtTopologyListener,
                                                                                                                 dhtSettlement,
                                                                                                                 metricsCollector,
                                                                                                                 drainCommandRegistry,
                                                                                                                 pongSignalFan,
                                                                                                                 metricsScheduler,
                                                                                                                 leaderReconcilerRef,
                                                                                                                 alertManager,
                                                                                                                 eventAggregator,
                                                                                                                 operatorWarningSink,
                                                                                                                 workerEndpointDirectory,
                                                                                                                 quorumLossDetectorRef,
                                                                                                                 communityDirectory,
                                                                                                                 allEntries,
                                                                                                                 swimHealthDetector,
                                                                                                                 presenceSampler,
                                                                                                                 membershipFsm,
                                                                                                                 routingCoreIds,
                                                                                                                 governorLookup,
                                                                                                                 candidateHealth,
                                                                                                                 workerAdmission,
                                                                                                                 transitionJournal,
                                                                                                                 topologyObserver,
                                                                                                                 membershipDeltaProjector,
                                                                                                                 configuredTransferPeers,
                                                                                                                 transferPeer,
                                                                                                                 dialingSinceNanos,
                                                                                                                 leaderReconciler,
                                                                                                                 periodicTasks::defer));
        var nttConnectTap = membershipEdgesOut.nttConnectTap();
        var nttDisconnectTap = membershipEdgesOut.nttDisconnectTap();
        var prefetchChannel = membershipEdgesOut.prefetchChannel();
        var bootstrapModule = ClusterBootstrapAssembly.bootstrapModule(new ClusterBootstrapAssembly.BootstrapModuleInputs(config,
                                                                                                                          kvStore,
                                                                                                                          clusterNode,
                                                                                                                          leaderTerm,
                                                                                                                          epochSources,
                                                                                                                          hlcClock,
                                                                                                                          peerObservationStore,
                                                                                                                          isLeaderSupplier,
                                                                                                                          membershipFsm));

        MembershipAssembly.quicReporters(new MembershipAssembly.QuicReportersInputs(clusterNode,
                                                                                    epochSources,
                                                                                    peerObservationStore,
                                                                                    leaderEpochSupplier,
                                                                                    metricsScheduler,
                                                                                    swimHealthDetector,
                                                                                    membershipFsm,
                                                                                    nttConnectTap,
                                                                                    nttDisconnectTap));
        var spokesmanPingLoop = ClusterBootstrapAssembly.bootstrapRouting(new ClusterBootstrapAssembly.BootstrapRoutingInputs(config,
                                                                                                                              kvStore,
                                                                                                                              clusterNode,
                                                                                                                              dhtNode,
                                                                                                                              leaderTerm,
                                                                                                                              cacheDhtConfig,
                                                                                                                              dhtSettlement,
                                                                                                                              metricsCollector,
                                                                                                                              rabiaTermSupplier,
                                                                                                                              clusterTopologyManager,
                                                                                                                              deploymentManager,
                                                                                                                              allEntries,
                                                                                                                              leaderReconciler,
                                                                                                                              bootstrapModule,
                                                                                                                              epochSources,
                                                                                                                              reactors.executor("ClusterTopologyManager")));
        // D1-react (KVStore dispatcher design §3.5.1 rows 72/73): activation, deactivation and status writes run on its react executor.
        spokesmanPingLoop.installReactExecutor(reactors.executor("SpokesmanPingLoop"));
        // D1-react (KVStore dispatcher design §3.5.1 rows 66/67): the bootstrap retry attempt runs on its react executor.
        bootstrapModule.installReactExecutor(reactors.executor("BootstrapModule"));
        var streamReplicationOut = StreamAssembly.streamReplication(new StreamAssembly.StreamReplicationInputs(config,
                                                                                                               delegateRouter,
                                                                                                               kvStore,
                                                                                                               clusterNode,
                                                                                                               nodeCodec,
                                                                                                               ownershipEpochHighWater,
                                                                                                               clusterEventsLimits,
                                                                                                               streamMemoryBudget,
                                                                                                               streamStorageSetup,
                                                                                                               clusterEventsControllerRef,
                                                                                                               clusterEventsStreamName,
                                                                                                               eventAggregator,
                                                                                                               operatorWarningSink,
                                                                                                               allEntries,
                                                                                                               opened));
        var streamReplicaRegistry = streamReplicationOut.streamReplicaRegistry();
        var streamReplicationTransport = streamReplicationOut.streamReplicationTransport();
        var streamReplicationManager = streamReplicationOut.streamReplicationManager();
        var streamSegmentIndex = streamReplicationOut.streamSegmentIndex();
        var streamStorage = streamReplicationOut.streamStorage();
        var streamCursorStore = streamReplicationOut.streamCursorStore();
        var streamTieredReader = streamReplicationOut.streamTieredReader();
        var streamSegmentSealer = streamReplicationOut.streamSegmentSealer();
        var streamPartitionManager = streamReplicationOut.streamPartitionManager();
        var streamIsrAnnouncer = streamReplicationOut.streamIsrAnnouncer();
        var clusterEventsStreamConfig = streamReplicationOut.clusterEventsStreamConfig();
        var streamNamespacesService = streamReplicationOut.streamNamespacesService();
        var streamWatermarkTracker = streamReplicationOut.streamWatermarkTracker();
        var streamSegmentReader = streamReplicationOut.streamSegmentReader();
        var streamRetentionEnforcer = streamReplicationOut.streamRetentionEnforcer();
        var streamAlignedRecovery = streamReplicationOut.streamAlignedRecovery();
        var streamFailoverHandler = streamReplicationOut.streamFailoverHandler();
        var streamForwardTransport = streamReplicationOut.streamForwardTransport();
        var streamingConfig = streamReplicationOut.streamingConfig();
        var streamReadForwardMetrics = streamReplicationOut.streamReadForwardMetrics();
        var streamForwardClient = streamReplicationOut.streamForwardClient();

        ClusterEventsAssembly.eventStreams(new ClusterEventsAssembly.EventStreamsInputs(config,
                                                                                        serializer,
                                                                                        deserializer,
                                                                                        clusterEventsPublisherRef,
                                                                                        clusterEventsConsumerRef,
                                                                                        clusterEventsControllerRef,
                                                                                        clusterEventsStreamName,
                                                                                        streamReplicaRegistry,
                                                                                        streamPartitionManager,
                                                                                        clusterEventsStreamConfig,
                                                                                        streamReadForwardMetrics,
                                                                                        streamForwardClient));
        // One instance for every linearizable barrier of this node: a second one would give an arc two rounds in flight (#4333).
        var linearizableRounds = CoalescedRounds.coalescedRounds(clusterCommandApplier,
                                                                 streamingConfig.readForwardTimeout());
        var streamOwnershipOut = StreamAssembly.streamOwnership(new StreamAssembly.StreamOwnershipInputs(config,
                                                                                                         delegateRouter,
                                                                                                         kvStore,
                                                                                                         clusterNode,
                                                                                                         epochSources,
                                                                                                         hlcClock,
                                                                                                         isLeaderSupplier,
                                                                                                         clusterCommandApplier,
                                                                                                         linearizableRounds,
                                                                                                         clusterTopologyManager,
                                                                                                         clusterEventsControllerRef,
                                                                                                         operatorWarningSink,
                                                                                                         allEntries,
                                                                                                         membershipFsm,
                                                                                                         streamReplicaRegistry,
                                                                                                         streamReplicationTransport,
                                                                                                         streamReplicationManager,
                                                                                                         streamSegmentIndex,
                                                                                                         streamTieredReader,
                                                                                                         streamPartitionManager,
                                                                                                         streamIsrAnnouncer,
                                                                                                         streamAlignedRecovery,
                                                                                                         streamingConfig,
                                                                                                         streamForwardClient,
                                                                                                         periodicTasks::defer));
        var streamOwnershipViews = streamOwnershipOut.streamOwnershipViews();
        var streamPartitionBackfill = streamOwnershipOut.streamPartitionBackfill();
        var streamBackfillExecutor = streamOwnershipOut.streamBackfillExecutor();
        var streamReplicaSetController = streamOwnershipOut.streamReplicaSetController();
        var streamReplicationShutdown = streamOwnershipOut.streamReplicationShutdown();

        opened.streamWriter(streamReplicationShutdown);
        StreamAssembly.streamBackfillTick(new StreamAssembly.StreamBackfillTickInputs(streamPartitionBackfill,
                                                                                      streamBackfillExecutor,
                                                                                      periodicTasks::defer));
        StorageAssembly.storageTicks(new StorageAssembly.StorageTicksInputs(config,
                                                                            storageSetups,
                                                                            storageMaintenanceDriver,
                                                                            periodicTasks::defer,
                                                                            periodicTasks::isCancelled));
        DhtAssembly.dhtTicks(new DhtAssembly.DhtTicksInputs(config, dhtAntiEntropy, periodicTasks::defer));
        StreamAssembly.streamTicks(new StreamAssembly.StreamTicksInputs(streamPartitionManager, periodicTasks::defer));
        var streamServingOut = StreamAssembly.streamServing(new StreamAssembly.StreamServingInputs(config,
                                                                                                   kvStore,
                                                                                                   nodeCodec,
                                                                                                   ownershipEpochHighWater,
                                                                                                   epochSources,
                                                                                                   hlcClock,
                                                                                                   resourceProviderSetup,
                                                                                                   switchableCluster,
                                                                                                   invocationHandler,
                                                                                                   deploymentMap,
                                                                                                   topicSubscriptionRegistry,
                                                                                                   streamConsumerRegistry,
                                                                                                   isLeaderSupplier,
                                                                                                   linearizableRounds,
                                                                                                   operatorWarningSink,
                                                                                                   sliceInvoker,
                                                                                                   membershipFsm::workerCountedMembers,
                                                                                                   taskGroupOwnerResolver,
                                                                                                   delegatedStorageAdapter,
                                                                                                   allEntries,
                                                                                                   quorumLossDetector,
                                                                                                   quorumLossChain,
                                                                                                   streamReplicaRegistry,
                                                                                                   streamSegmentIndex,
                                                                                                   streamCursorStore,
                                                                                                   streamTieredReader,
                                                                                                   streamPartitionManager,
                                                                                                   streamWatermarkTracker,
                                                                                                   streamSegmentReader,
                                                                                                   streamRetentionEnforcer,
                                                                                                   streamFailoverHandler,
                                                                                                   streamForwardTransport,
                                                                                                   streamingConfig,
                                                                                                   streamReadForwardMetrics,
                                                                                                   streamForwardClient,
                                                                                                   streamReplicaSetController,
                                                                                                   periodicTasks::defer));
        var committedStreamOwnerSource = streamServingOut.committedStreamOwnerSource();
        var linearizableBarrier = streamServingOut.linearizableBarrier();
        var streamForwardHandler = streamServingOut.streamForwardHandler();
        var streamReadRouter = streamServingOut.streamReadRouter();
        var streamConsumerRuntime = streamServingOut.streamConsumerRuntime();
        var streamConsumerManager = streamServingOut.streamConsumerManager();
        var projectionNodeSupport = streamServingOut.projectionNodeSupport();
        var consensusBatchCounters = streamServingOut.consensusBatchCounters();

        ClusterEventsAssembly.systemStreamRegistrar(new ClusterEventsAssembly.SystemStreamRegistrarInputs(kvStore,
                                                                                                          alertManager,
                                                                                                          operatorWarningSink,
                                                                                                          allEntries,
                                                                                                          streamPartitionManager,
                                                                                                          clusterEventsStreamConfig,
                                                                                                          streamNamespacesService));
        var bootstrapRegistrarsOut = ClusterBootstrapAssembly.bootstrapRegistrars(new ClusterBootstrapAssembly.BootstrapRegistrarsInputs(config,
                                                                                                                                         kvStore,
                                                                                                                                         nodeCodec,
                                                                                                                                         isLeaderSupplier,
                                                                                                                                         clusterCommandApplier,
                                                                                                                                         operatorWarningSink,
                                                                                                                                         allEntries));
        var kvBackupService = bootstrapRegistrarsOut.kvBackupService();
        var backupRestoreCoordinator = bootstrapRegistrarsOut.backupRestoreCoordinator();
        var streamWriteRouter = StreamAssembly.streamWriteRouter(new StreamAssembly.StreamWriteRouterInputs(config,
                                                                                                            streamPartitionManager,
                                                                                                            streamForwardClient,
                                                                                                            streamReplicaSetController));
        var entityForwardService = EntityAssembly.entityForwarding(new EntityAssembly.EntityForwardingInputs(config,
                                                                                                             kvStore,
                                                                                                             clusterNode,
                                                                                                             allEntries));

        StreamAssembly.streamForwarding(new StreamAssembly.StreamForwardingInputs(config,
                                                                                  serializer,
                                                                                  deserializer,
                                                                                  ownershipEpochHighWater,
                                                                                  resourceProviderSetup,
                                                                                  operatorWarningSink,
                                                                                  taskGroupOwnerResolver,
                                                                                  allEntries,
                                                                                  streamReplicaRegistry,
                                                                                  streamReplicationTransport,
                                                                                  streamReplicationManager,
                                                                                  streamCursorStore,
                                                                                  streamTieredReader,
                                                                                  streamPartitionManager,
                                                                                  streamForwardClient,
                                                                                  streamOwnershipViews,
                                                                                  streamPartitionBackfill,
                                                                                  streamBackfillExecutor,
                                                                                  streamReplicaSetController,
                                                                                  committedStreamOwnerSource,
                                                                                  linearizableBarrier,
                                                                                  streamForwardHandler,
                                                                                  bootToken));
        var entityCheckpointDriver = EntityAssembly.entityRuntime(new EntityAssembly.EntityRuntimeInputs(config,
                                                                                                         kvStore,
                                                                                                         clusterNode,
                                                                                                         ownershipEpochHighWater,
                                                                                                         epochSources,
                                                                                                         hlcClock,
                                                                                                         resourceProviderSetup,
                                                                                                         metricsCollector,
                                                                                                         isLeaderSupplier,
                                                                                                         clusterCommandApplier,
                                                                                                         linearizableRounds,
                                                                                                         clusterEventsControllerRef,
                                                                                                         operatorWarningSink,
                                                                                                         allEntries,
                                                                                                         streamReplicaRegistry,
                                                                                                         streamSegmentIndex,
                                                                                                         streamStorage,
                                                                                                         streamTieredReader,
                                                                                                         streamSegmentSealer,
                                                                                                         streamPartitionManager,
                                                                                                         streamingConfig,
                                                                                                         streamReplicaSetController,
                                                                                                         entityForwardService,
                                                                                                         periodicTasks::defer));
        var certRenewalScheduler = ManagementAssembly.certRenewal(new ManagementAssembly.CertRenewalInputs(config,
                                                                                                           clusterNode,
                                                                                                           operatorWarningSink,
                                                                                                           appHttpServer,
                                                                                                           managementServerRef));
        var startTimeMs = System.currentTimeMillis();
        var nodeLifecycle = NodeLifecycle.nodeLifecycle();
        var dhtMarkerCheck = Promise.<Unit> promise();
        var node = new aetherNode(workerMetadataChannel,
                                  replicaClient,
                                  config,
                                  delegateRouter,
                                  kvStore,
                                  ownershipEpochHighWater,
                                  sliceRegistry,
                                  sliceStore,
                                  configChangeFeed,
                                  clusterNode,
                                  taskGroupOwnerResolver,
                                  switchableCluster,
                                  nodeDeploymentManager,
                                  clusterDeploymentManager,
                                  endpointRegistry,
                                  httpRouteRegistry,
                                  metricsCollector,
                                  metricsScheduler,
                                  deploymentMetricsCollector,
                                  deploymentMetricsScheduler,
                                  controlLoop,
                                  workerMetricsAggregator,
                                  sliceInvoker,
                                  invocationHandler,
                                  blueprintService,
                                  mavenProtocolHandler,
                                  artifactStore,
                                  invocationMetrics,
                                  controller,
                                  deploymentManager,
                                  alertManager,
                                  traceStore,
                                  logLevelRegistry,
                                  dynamicConfigManager,
                                  appHttpServer,
                                  rollbackManager,
                                  scheduledTaskManager,
                                  snapshotCollector,
                                  artifactMetricsCollector,
                                  deploymentMap,
                                  eventAggregator,
                                  streamPartitionManager,
                                  consensusBatchCounters,
                                  streamSegmentIndex,
                                  streamReadRouter,
                                  streamWriteRouter,
                                  consumerGroupCoordinator,
                                  consumerGroupRegistry,
                                  streamConsumerManager,
                                  Option.some(projectionNodeSupport),
                                  streamNamespacesService,
                                  storageSetups,
                                  storageIdentity.lock(),
                                  storageMaintenanceDriver,
                                  clusterTopologyManager,
                                  eventLoopMetricsCollector,
                                  swimHealthDetector,
                                  presenceSampler,
                                  leaderReconciler,
                                  membershipFsm,
                                  quorumLossDetector,
                                  coreAbsenceDetector,
                                  transitionJournal,
                                  startSwimTrigger,
                                  managementServerRef,
                                  discoveryProvider,
                                  certRenewalScheduler,
                                  inFlightTrackerForDrain,
                                  nodeLifecycle,
                                  hlcClock,
                                  dhtClientOption,
                                  Option.some(dhtNode),
                                  effectivePhaseSupplier,
                                  currentGenerationEpochSupplier,
                                  observabilityBaseline,
                                  spokesmanPingLoop,
                                  governorAnnouncerHolder,
                                  communityLiveness,
                                  streamRetentionEnforcer,
                                  streamSegmentSealer,
                                  streamConsumerRuntime,
                                  startTimeMs,
                                  swimBootAtMs,
                                  periodicTasks,
                                  kvBackupService,
                                  leaderTerm,
                                  streamReplicationShutdown,
                                  backupRestoreCoordinator::onNodeStopping,
                                  resourceProviderSetup.spiProvider(),
                                  replacementWiring.service(),
                                  upgradeWiring.service(),
                                  prefetchChannel,
                                  deploymentWiring,
                                  reactors,
                                  leaderDeactivation,
                                  bootToken,
                                  new AtomicBoolean(),
                                  Promise.promise(),
                                  new ConcurrentHashMap<>(),
                                  new ConcurrentHashMap<>(),
                                  ComponentLifecycle.NodeComponents.nodeComponents(StartAfterStop.startAfterStop(config.self())),
                                  new AtomicBoolean(),
                                  dhtMarkerCheck);

        nodeDeploymentManager.setShutdownCallback(node::stop);
        StreamAssembly.retentionWatch(new StreamAssembly.RetentionWatchInputs(kvStore,
                                                                              alertManager,
                                                                              streamSegmentIndex,
                                                                              streamPartitionManager,
                                                                              periodicTasks::defer));
        // #1052: self-ready (lifecycle ACTIVE, reported READY) waits for every DHT-backed storage
        // instance to be admitted by its post-formation encryption-marker check, which now retries while
        // the DHT cannot answer. Without this the node would report ready while its DHT tiers still refuse
        // every operation.
        var dhtAdmission = StorageFactory.dhtAdmission(storageSetups);
        BooleanSupplier nodeDraining = () -> drainProcedure.state() != DrainProcedure.DrainState.INACTIVE;
        Runnable selfReadySignal = () -> markSubsystemsReadyOnceDhtAdmitted(dhtAdmission,
                                                                            () -> signalReadyActivatingStorage(() -> signalReadyAndWakePrefetch(nodeLifecycle::signalReady,
                                                                                                                                                storageSetups,
                                                                                                                                                nodeDraining),
                                                                                                               storageSetups,
                                                                                                               nodeDraining),
                                                                            nodeReportedStateHolder);

        deploymentWiring.legacyBinding("B6.SelfReady", () -> nodeDeploymentManager.setSelfReadySignal(selfReadySignal));
        // Phase-3 design 4.2, 5.2, 8.3: the FSM2 engine, from this node's real collaborators. A worker gets the node half (F3, P3-D).
        if (deploymentWiring.isFsm2()) {
            deploymentWiring.attach(Fsm2System.fsm2System(new Fsm2System.Collaborators(config,
                                                                                       new AetherValue.ProcessIncarnation(bootIncarnation,
                                                                                                                          bootToken),
                                                                                       swimConfig,
                                                                                       membershipConfig.splitTimeout(),
                                                                                       kvStore,
                                                                                       () -> switchableCluster,
                                                                                       new SliceRuntimeAdapter.Collaborators(config.self(),
                                                                                                                             sliceStore,
                                                                                                                             invocationHandler,
                                                                                                                             nodeCodec,
                                                                                                                             Option.some(httpRoutePublisher),
                                                                                                                             Option.some(sliceInvoker),
                                                                                                                             ConfigNotificationManager.configNotificationManager(),
                                                                                                                             kvStore,
                                                                                                                             () -> switchableCluster,
                                                                                                                             System::currentTimeMillis,
                                                                                                                             () -> operatorWarningSink),
                                                                                       () -> sliceStore.loaded()
                                                                                                       .stream()
                                                                                                       .map(SliceStore.LoadedSlice::artifact)
                                                                                                       .collect(Collectors.toSet()),
                                                                                       selfReadySignal,
                                                                                       new EffectTranslator.Targets(config.self(),
                                                                                                                    delegateRouter::route,
                                                                                                                    () -> operatorWarningSink,
                                                                                                                    deploymentMeters,
                                                                                                                    datasource -> schemaOrchestrator.migrateIfNeeded(datasource)),
                                                                                       new SeamPoller.Sources(cdmCoreCountedMembersSupplier,
                                                                                                              () -> readyView(metricsCollector.reportedStates(),
                                                                                                                              nodeReportedStateHolder,
                                                                                                                              config.self()),
                                                                                                              stableCdmDrainingNodesSupplier,
                                                                                                              () -> Option.option(membershipFsmRef.get()).map(MembershipFsm::coreMembers),
                                                                                                              () -> Option.some(communityHealthRuntime.aliveNodes(membershipFsm.dhtRoutableMembers())),
                                                                                                              Set::of,
                                                                                                              () -> deploymentMemberSources(membershipFsm),
                                                                                                              () -> coreRoleMembers(membershipFsm.memberDescriptors()),
                                                                                                              () -> membershipFsm.memberDescriptors()
                                                                                                                                 .keySet(),
                                                                                                              admissionSeam::tokenOf,
                                                                                                              clusterNode::voterConfiguration),
                                                                                       admissionSeam,
                                                                                       () -> MembershipInputs.deadSet(membershipFsm.deadMembers()),
                                                                                       deploymentWiring.guard(),
                                                                                       FsmTimers.sharedScheduler(),
                                                                                       configuredWorker(config))));
            deploymentWiring.bindNodeReady(clusterNode.network()::broadcast, delegateRouter::route);
            // A lost report needs no handling of its send outcome: the next interval sends the whole set again.
            deploymentWiring.bindSuspicionReports(DeploymentWiring.suspicionFacts(quorumLossDetector,
                                                                                  membershipFsm::deadMembers,
                                                                                  clusterNode.network()::connectedPeers,
                                                                                  System::nanoTime),
                                                  DeploymentWiring.SuspicionLinks.suspicionLinks(membershipFsm::coreMembers,
                                                                                                 clusterNode.network()::connectedPeers,
                                                                                                 clusterNode.network()::send,
                                                                                                 delegateRouter::route),
                                                  FsmTimers.sharedScheduler());
        }
        // Activation level-heal: a cold-start `restart_all_nodes` can drop the single CAS-latched
        // ClusterStateNotification.ACTIVE edge while the router delegate is being rebuilt, leaving NDM
        // stuck in Dormant (self-ready/subsystemsReady never fire) so the node reports SYNCING forever.
        // This tick re-dispatches QuorumEstablished only while still Dormant AND consensus is live —
        // a dropped edge self-heals within one interval; a no-op on every healthy node thereafter.
        var activationDriver = deploymentWiring.activationDriver(() -> runtimeReady(clusterNode),
                                                                 () -> reconcileNodeActivation(() -> runtimeReady(clusterNode),
                                                                                               nodeDeploymentManager));

        periodicTasks.defer(() -> SharedScheduler.scheduleAtFixedRate(activationDriver,
                                                                      NDM_ACTIVATION_RECONCILE_INTERVAL));
        nodeLifecycle.subsystemsReady();
        // Review catch (#634 batch): the guard cannot run MEANINGFULLY earlier — `aetherEntries`
        // ACCUMULATES across
        // the whole assembly, so the routed set is only complete here, after the periodic tasks are
        // armed — and a guard placed at any earlier point would silently see a PARTIAL set and pass
        // against it, with every future entry insertion after that point narrowing its view further. The hazard that ordering creates is real though: on a guard failure nothing calls
        // stop(), and in a single-JVM host (Forge/Ember) the armed timers would keep firing against
        // half-built state — the #499 zombie class. So a failed guard CANCELS what this assembly
        // armed before the failure propagates; production's exit makes it moot, in-JVM hosts need it.
        return verifyRoutedTypesEncodable(allEntries, nodeCodec).onFailure(_ -> cancelArmedWork(periodicTasks,
                                                                                                presenceSampler,
                                                                                                coreAbsenceDetector,
                                                                                                sliceInvoker,
                                                                                                observabilityBaseline))
                                         .flatMap(_ -> RabiaNode.buildAndWireRouter(delegateRouter, allEntries))
                                         .map(_ -> {
                                                  if (config.managementPort() > 0) {
                                                      var managementServer = ManagementAssembly.managementServer(new ManagementAssembly.ManagementServerInputs(config,
                                                                                                                                                               kvStore,
                                                                                                                                                               deploymentWiring.sliceRows(),
                                                                                                                                                               clusterNode,
                                                                                                                                                               serializer,
                                                                                                                                                               deserializer,
                                                                                                                                                               resourceProviderSetup,
                                                                                                                                                               logLevelRegistry,
                                                                                                                                                               traceStore,
                                                                                                                                                               configRegistry,
                                                                                                                                                               scheduledTaskRegistry,
                                                                                                                                                               scheduledTaskStateRegistry,
                                                                                                                                                               quorumLossDrain.drainPort(),
                                                                                                                                                               alertManager,
                                                                                                                                                               dynamicConfigManager,
                                                                                                                                                               operatorWarningSink,
                                                                                                                                                               sliceInvoker,
                                                                                                                                                               scheduledTaskManager,
                                                                                                                                                               serverBossGroup,
                                                                                                                                                               serverWorkerGroup,
                                                                                                                                                               managementServerRef,
                                                                                                                                                               entityCheckpointDriver,
                                                                                                                                                               node,
                                                                                                                                                               deploymentMeters));

                                                      AssemblyObserver.management(managementServer);
                                                  }

                                                  return node;
                                              });
    }

    TimeSpan PHASE_WATCH_INTERVAL = TimeSpan.timeSpan(1).seconds();
    /// Wave-1 item 3 (#245 baseline diagnostic) cadence for [#logMembershipBaselineTrace].
    TimeSpan MEMBERSHIP_BASELINE_TRACE_INTERVAL = TimeSpan.timeSpan(30).seconds();

    /// #1777 track 1: apply the cluster's committed DHT replication — `[replication]` for the DHT itself (W = CF,
    /// R = RF − CF + 1, re-placed through the catch-up gate when it changes) and `[cache]` for the cache namespace.
    /// No committed config means the built-in factors. A committed config that does not parse was refused at
    /// apply, so failing here is a defect: it is logged at ERROR and the node keeps what it had — still refusing,
    /// if nothing was resolved yet, rather than guessing a factor. FULL replication is a harness declaration and is
    /// kept as declared.
    ///
    /// `committed` is the configuration being applied — the one a commit notification carries, so its version is the
    /// version this node reports as applied (#1777 R1b), never a later one read back from the store.
    @Contract
    static void resolveDhtReplication(Option<AetherValue.ClusterConfigValue> committed,
                                      DHTNode dhtNode,
                                      AetherNodeConfig config,
                                      AtomicReference<DHTConfig> cacheDhtConfig,
                                      DhtReplicationSettlement settlement) {
        var version = committed.map(AetherValue.ClusterConfigValue::configVersion).or(DHTNode.NO_CHANGE);

        ClusterReplication.defaults(committed)
                          .onSuccess(defaults -> applyDhtReplication(defaults,
                                                                     version,
                                                                     dhtNode,
                                                                     config.artifactRepo(),
                                                                     config.cache(),
                                                                     cacheDhtConfig))
                          .onSuccess(_ -> settlement.applied(version))
                          .onFailure(cause -> LOG.error("DHT replication not resolved from the committed cluster configuration: {}",
                                                        cause.message()));
    }

    /// `declared` and `declaredCache` supply the timeout and retry policy; their factors are replaced by the
    /// committed ones, except a declared FULL replication (the Ember harness), which has no placement to resolve.
    /// `version` is the committed configuration version that carries the factors (#1777 R1b).
    @Contract
    static void applyDhtReplication(ReplicationDefaultsConfig defaults,
                                    long version,
                                    DHTNode dhtNode,
                                    DHTConfig declared,
                                    DHTConfig declaredCache,
                                    AtomicReference<DHTConfig> cacheDhtConfig) {
        var resolved = declared.isFullReplication()
                       ? Result.success(declared)
                       : declared.withFactors(defaults.replicationFactor(), defaults.confirmationFactor());
        // #1777 track 3: the tombstone retention is cluster-wide, like the factors — every replica must agree
        // which tombstones have expired, since the anti-entropy digest leaves expired ones out
        dhtNode.resolveTombstoneRetention(defaults.tombstoneRetention());
        resolved.onSuccess(dht -> logIfReplicationChanged(dhtNode, dht))
                .onSuccess(dht -> dhtNode.resolveReplication(dht, version))
                .onFailure(cause -> LOG.error("DHT replication factors refused: {}",
                                              cause.message()));
        declaredCache.withFactors(defaults.cacheReplicationFactor(),
                                  defaults.cacheConfirmationFactor())
                     .onSuccess(cacheDhtConfig::set)
                     .onFailure(cause -> LOG.error("DHT cache replication factors refused: {}",
                                                   cause.message()));
    }

    @Contract
    private static void logIfReplicationChanged(DHTNode dhtNode, DHTConfig resolved) {
        var current = dhtNode.config();

        if (!dhtNode.replicationResolved() || current.replicationFactor() != resolved.replicationFactor() || current.writeQuorum() != resolved.writeQuorum()) {
            LOG.info("DHT replication: replication factor {}, write quorum {}, read quorum {}",
                     resolved.replicationFactor(),
                     resolved.writeQuorum(),
                     resolved.readQuorum());
        }
    }

    /// The node reports ready: lifecycle first, then cross-node block prefetching wakes (it gossips hints and acts on
    /// them only from here on). Run from the same self-ready signal as the readiness state, so a node that is not ready
    /// neither tells peers what to fetch nor starts fetching for them. A node that has begun draining stays asleep: the
    /// ready signal can fire again after the drain began, and a leaving node must not start fetching for its peers.
    @Contract
    static void signalReadyAndWakePrefetch(Runnable signalReady,
                                           Map<String, StorageFactory.StorageSetup> storageSetups,
                                           BooleanSupplier draining) {
        signalReady.run();
        if (!draining.getAsBoolean()) {
            StorageFactory.activatePrefetch(storageSetups);
        }
    }

    /// B1 (membership v2 §7.5): the node's self-ready signal also marks subsystems ready for the
    /// node-reported readiness state (READY requires a live consensus-active level AND subsystems-ready).
    @Contract
    private static void markSubsystemsReady(Runnable signalReady, NodeReportedStateHolder holder) {
        signalReady.run();
        holder.onSubsystemsReady();
    }

    /// Per-node storage maintenance starts with the node's readiness: demotion, promotion and garbage collection of
    /// `artifacts` and `content` (see `StorageFactory#activateNodeMaintenance`), before the node reports ready. Reached only through
    /// [#markSubsystemsReadyOnceDhtAdmitted], so only after every DHT-backed instance is admitted. FER (degrade forward):
    /// a manager that cannot start is logged and the node still becomes ready, with that instance's tiers unmaintained;
    /// promotion is an optimization, not a dependency.
    @Contract
    static void signalReadyActivatingStorage(Runnable signalReady,
                                             Map<String, StorageFactory.StorageSetup> storageSetups,
                                             BooleanSupplier draining) {
        activateStorageUnlessDraining(storageSetups, draining);
        // A0b: the node reports ready only once its DHT-backed instances were admitted, which is when
        // each instance's write side may open.
        StorageFactory.signalConsensusSynced(storageSetups);
        signalReady.run();
    }

    /// The ready signal fires on EVERY entry of the node-deployment state machine to Active, so it can fire again after
    /// the node began draining (a quorum-loss drain, then quorum comes back before the process exits). Drain is one-way and
    /// single-shot (`DrainProcedure`: INACTIVE -> DRAINING -> EXITED, nothing leads back), so a draining node's maintenance
    /// must stay off: re-activating it would resume promotion and demotion on a node that is leaving.
    @Contract
    private static void activateStorageUnlessDraining(Map<String, StorageFactory.StorageSetup> storageSetups,
                                                      BooleanSupplier draining) {
        if (draining.getAsBoolean()) {
            LOG.info("Node is draining: storage maintenance stays off");

            return;
        }

        StorageFactory.activateNodeMaintenance(storageSetups).onFailure(cause -> LOG.warn("Storage maintenance could not be activated: {}",
                                                                                          cause.message()));
    }

    /// #1052: the NDM self-ready signal, deferred until `dhtAdmission` succeeds -- every DHT-backed
    /// storage instance admitted by its post-formation encryption-marker check. Already admitted (or no
    /// DHT tier at all: an empty set resolves at once), it runs synchronously, exactly as before. Still
    /// pending, it runs when the last gate admits. A refusal never runs it: the node stays `JOINING`
    /// until its owner fail-stops on `dhtMarkerCheck()`'s failure (C-D6-1.am4; `start()` no longer carries it, C-D6-1.am2).
    @Contract
    private static void markSubsystemsReadyOnceDhtAdmitted(Promise<Unit> dhtAdmission,
                                                           Runnable signalReady,
                                                           NodeReportedStateHolder holder) {
        dhtAdmission.withSuccess(_ -> markSubsystemsReady(signalReady, holder));
    }

    /// B4/C-1 (membership v2 §7.5): nodes the leader observes in a given reported state — peers from
    /// the readiness view PLUS self when the local holder reports that state (the leader does not pong
    /// itself, so it is absent from the aggregated pong view; its own state is authoritative locally).
    static Set<NodeId> nodesReporting(ClusterSyncPongSignalFan fan,
                                      NodeReportedStateHolder selfHolder,
                                      NodeId self,
                                      NodeReportedState target) {
        return nodesReporting(fan.readinessSnapshot(), selfHolder, self, target);
    }

    static Set<NodeId> nodesReporting(Map<NodeId, NodeReportedState> states,
                                      NodeReportedStateHolder selfHolder,
                                      NodeId self,
                                      NodeReportedState target) {
        var matching = new HashSet<NodeId>();

        states.forEach((nodeId, state) -> addIfMatching(matching, nodeId, state, target));
        if (matches(selfHolder.current(), target)) {
            matching.add(self);
        }

        return matching;
    }

    /// #3870: the READY set as the cluster FSM reads it. `none` until the readiness view has observed anything: no node has reported (the
    /// leader's pong fan holds no entry before its first `recordReadiness`, ClusterSyncPongSignalFan.java:246) and the local holder is not
    /// READY. An unwired view is not an empty one: `none` makes every FSM reader wait, and only `some(empty)` is an empty audience. The
    /// view returns to `none` if every entry is swept (silence from all peers) and self is not READY: evidence lost, the FSM waits.
    static Option<Set<NodeId>> readyView(Map<NodeId, NodeReportedState> states,
                                         NodeReportedStateHolder selfHolder,
                                         NodeId self) {
        return Option.some(states)
                     .filter(observed -> hasObservation(observed, selfHolder))
                     .map(observed -> nodesReporting(observed, selfHolder, self, NodeReportedState.READY));
    }

    private static boolean hasObservation(Map<NodeId, NodeReportedState> states, NodeReportedStateHolder selfHolder) {
        return ! states.isEmpty() || matches(selfHolder.current(), NodeReportedState.READY);
    }

    @Contract
    private static void addIfMatching(Set<NodeId> matching,
                                      NodeId nodeId,
                                      NodeReportedState state,
                                      NodeReportedState target) {
        if (matches(state, target)) {
            matching.add(nodeId);
        }
    }

    /// A DRAINING target matches every draining state (DRAINING and HELD); any other target matches itself.
    private static boolean matches(NodeReportedState state, NodeReportedState target) {
        return target.isDraining()
               ? state.isDraining()
               : state == target;
    }

    private static Set<NodeId> ctmProvisionedFromFsm(MembershipFsm fsm) {
        return fsm.memberDescriptors()
                  .entrySet()
                  .stream()
                  .filter(entry -> "ctm".equalsIgnoreCase(entry.getValue().source()))
                  .map(Map.Entry::getKey)
                  .collect(Collectors.toUnmodifiableSet());
    }

    /// The committed generation epoch at local counter 0 (#1529): the cluster incarnation (dominant) and the
    /// leader term — the base every ownership writer mints its owner epochs from. A named seam so
    /// `ClusterIncarnationTest.GenerationEpochSeam` pins it (forcing the incarnation to 0 here left every
    /// module green). Before the life's incarnation commits (genesis, or a restore that has not committed the new
    /// one yet) this epoch carries `ClusterIncarnation.NONE` (0), which ranks below every later mint and below every
    /// epoch a restored life committed; so no ownership or lineage writer mints from it then (#2654,
    /// [Epoch#mintable]).
    static Supplier<Epoch> generationEpoch(ObservedIncarnation incarnation, Supplier<Long> rabiaTermSupplier) {
        return () -> Epoch.epoch(incarnation.current(), rabiaTermSupplier.get(), 0L);
    }

    /// The node's incarnation-bearing epoch sources (#1529), built ONCE per node and shared by every consumer:
    /// the SWIM health detector, cluster sync, the governor authority, the QUIC connectivity reporter (all
    /// [#leaderEpoch]); the ownership writers and the bootstrap module ([#generationEpoch]); presence, worker
    /// metadata and stream cursors ([#incarnation]).
    ///
    /// None of them may read the incarnation through [ClusterIncarnation#current]: that goes through the
    /// synchronized `KVStore.getTyped`, whose monitor a snapshot restore holds for the whole install, and
    /// several of these suppliers are read inline on network threads — a SWIM hint on the SWIM UDP loop, a
    /// reconnect or an inbound attach on the QUIC loop, a routed request on its channel's loop (v1640 B1). They
    /// read the [ObservedIncarnation] mirror, which the committed key's notifications keep current.
    ///
    /// The mirror can only LAG the committed incarnation (until a commit's notification is dispatched, or a
    /// snapshot install's replay), never lead it, and a lagging incarnation mints a LOWER epoch. A lower epoch is
    /// refused by a fence only where a HIGHER one is already committed for the same key: a key the restore did not
    /// bring back (stream ownership is not backed up) has nothing to refuse it, so a lagging mint IS accepted and
    /// then ranks below the restored life's epochs (#2654, observed after a whole-cluster restore). The mirror reads
    /// `ClusterIncarnation.NONE` from a restore's remove until its put, and before genesis; the ownership and lineage
    /// mints therefore refuse a NONE base (`Epoch.mintable`, `EpochMintError.General.INCARNATION_NOT_COMMITTED`) and
    /// are re-driven once the commit is observed. [limit: lag-within-a-life] A lag between two committed
    /// incarnations (both non-NONE) is not refused here; it is bounded by the one-notification lag above.
    record EpochSources(ObservedIncarnation incarnation,
                        AtomicLong generationCounter,
                        Supplier<Epoch> leaderEpoch,
                        Supplier<Epoch> generationEpoch) {}

    /// Seeds the mirror from the store on the assembly thread, before consensus starts; its routes go live
    /// with the node's router (`routeEntries`), and no commit can land before that.
    static EpochSources epochSources(KVStore<AetherKey, AetherValue> kvStore, LeaderTerm leaderTerm) {
        var incarnation = ObservedIncarnation.observedIncarnation(ClusterIncarnation.current(kvStore));
        var generationCounter = new AtomicLong(0L);

        return new EpochSources(incarnation,
                                generationCounter,
                                () -> Epoch.epoch(incarnation.current(), leaderTerm.current(), generationCounter.get()),
                                generationEpoch(incarnation, leaderTerm::current));
    }

    private static RollbackConfig committedRollbackPolicy(Supplier<Option<AetherValue.ClusterConfigValue>> clusterConfigReader) {
        return clusterConfigReader.get()
                                  .map(AetherValue.ClusterConfigValue::tomlContent)
                                  .map(RollbackPolicyParser::fromClusterToml)
                                  .or(() -> Result.success(RollbackConfig.rollbackConfig()))
                                  .onFailure(cause -> LOG.error("Committed [rollback] policy unreadable, automatic rollback OFF: {}",
                                                                cause.message()))
                                  .or(RollbackConfig.rollbackConfig(false));
    }

    /// #1573: the ACTIVE instances of every deployed artifact version on nodes the membership FSM still counts,
    /// as the all-instances-failed detector needs them. An instance left in KV on a node membership has declared
    /// DEAD serves nothing and is not a host; a counted node that stopped reporting still is — and its stale
    /// metrics make the version undecidable. An unparsable artifact or node id is skipped, never guessed.
    private static Map<Artifact, Set<NodeId>> activeInstancesByArtifact(DeploymentMap deploymentMap,
                                                                        Option<MembershipFsm> membershipFsm) {
        return membershipFsm.map(fsm -> activeInstancesByArtifact(deploymentMap, fsm))
                            .or(Map.of());
    }

    private static Map<Artifact, Set<NodeId>> activeInstancesByArtifact(DeploymentMap deploymentMap,
                                                                        MembershipFsm membershipFsm) {
        var result = new HashMap<Artifact, Set<NodeId>>();

        deploymentMap.allDeployments()
                     .forEach(info -> Artifact.artifact(info.artifact()).onSuccess(artifact -> result.put(artifact,
                                                                                                          activeNodes(info,
                                                                                                                      membershipFsm))));

        return Map.copyOf(result);
    }

    private static Set<NodeId> activeNodes(DeploymentMap.SliceDeploymentInfo info, MembershipFsm membershipFsm) {
        return info.instances()
                   .stream()
                   .filter(instance -> instance.state() == SliceState.ACTIVE)
                   .map(instance -> new NodeId(instance.nodeId()))
                   .filter(membershipFsm::isCountedMember)
                   .collect(Collectors.toUnmodifiableSet());
    }

    static Set<NodeId> installedVoterIds(WorkerNode<KVCommand<AetherKey>> node) {
        return node.voterConfiguration()
                   .map(configuration -> Set.copyOf(configuration.members()))
                   .or(Set.of());
    }

    /// Every tracked member admitted with `role=core`, voter or not (#2887): a surplus core is never a voter, a swapped-out core stops being one
    /// and a joining core is not yet one, yet each is a core. Includes DEAD members, so a departed core stays classed CORE.
    static Set<NodeId> coreRoleMembers(Map<NodeId, MemberDescriptor> descriptors) {
        return descriptors.entrySet()
                          .stream()
                          .filter(entry -> entry.getValue()
                                                .isCore())
                          .map(Map.Entry::getKey)
                          .collect(Collectors.toUnmodifiableSet());
    }

    static Set<NodeId> configuredVoters(AetherNodeConfig config) {
        return config.topology()
                     .coreNodes()
                     .stream()
                     .map(info -> configuredMember(info,
                                                   config.self(),
                                                   config.workerConfig().isPresent()))
                     .filter(info -> "core".equalsIgnoreCase(info.labels().getOrDefault(NodeInfo.LABEL_ROLE, "")))
                     .map(NodeInfo::id)
                     .collect(Collectors.toUnmodifiableSet());
    }

    /// Genesis (#1526). A malformed `cluster.genesis_voters` fails boot loudly. A core (other than a
    /// single-node cluster) never installs a roster on its own: it defers genesis and its engine runs
    /// genesis view agreement over the discovered core membership, or over `cluster.genesis_voters`, until
    /// the agreement rules hold or an already formed electorate answers. A worker does not vote and keeps
    /// the plain wait-and-retry ([#retryGenesis]). No backup's voter configuration is consulted: a cold
    /// restart forms a fresh genesis and restores the data under it.
    private static Result<RabiaNode<KVCommand<AetherKey>>> initializeVoterConfiguration(RabiaNode<KVCommand<AetherKey>> node,
                                                                                        AetherNodeConfig config,
                                                                                        AtomicReference<Set<NodeId>> installedVoters,
                                                                                        AtomicReference<MembershipFsm> membershipFsmRef) {
        node.onVoterConfiguration(configuration -> installVoterConfiguration(node, installedVoters, configuration));

        return configuredGenesis(config).flatMap(configured -> initializeRoleVoters(node,
                                                                                    config,
                                                                                    configured,
                                                                                    membershipFsmRef))
                                .map(ignored -> node);
    }

    private static Result<Unit> initializeRoleVoters(RabiaNode<KVCommand<AetherKey>> node,
                                                     AetherNodeConfig config,
                                                     Option<VoterConfiguration> configured,
                                                     AtomicReference<MembershipFsm> membershipFsmRef) {
        if (configuredWorker(config)) {
            return initializeWorkerVoters(node, config, configured);
        }

        return initializeCoreVoters(node, config, configured, membershipFsmRef);
    }

    /// A roster of this node alone needs no agreement — there is no other member to report — so it is
    /// installed at assembly. Every other core runs genesis view agreement in its engine over the
    /// discovered core membership, or over `cluster.genesis_voters` when set.
    private static Result<Unit> initializeCoreVoters(RabiaNode<KVCommand<AetherKey>> node,
                                                     AetherNodeConfig config,
                                                     Option<VoterConfiguration> configured,
                                                     AtomicReference<MembershipFsm> membershipFsmRef) {
        var count = config.topology().clusterSize();

        return singleNodeGenesis(config, configured, count).map(node::initializeVoters)
                                .or(() -> node.deferGenesis(() -> discoveredCores(membershipFsmRef),
                                                            count,
                                                            configured.map(VoterConfiguration::roster),
                                                            expectedCores(config, configured)));
    }

    private static Set<NodeId> expectedCores(AetherNodeConfig config, Option<VoterConfiguration> configured) {
        return configured.map(roster -> Set.copyOf(roster.members()))
                         .or(() -> configuredVoters(config));
    }

    private static Option<VoterConfiguration> singleNodeGenesis(AetherNodeConfig config,
                                                                Option<VoterConfiguration> configured,
                                                                int count) {
        return configured.orElse(() -> completeRoster(List.copyOf(configuredVoters(config)),
                                                      count))
                         .filter(roster -> roster.members()
                                                 .equals(List.of(config.self())));
    }

    private static Result<Option<VoterConfiguration>> configuredGenesis(AetherNodeConfig config) {
        return config.configProvider()
                     .flatMap(provider -> provider.getString("cluster.genesis_voters"))
                     .map(AetherNode::parsedGenesis)
                     .or(Result.success(Option.none()));
    }

    private static Result<Option<VoterConfiguration>> parsedGenesis(String value) {
        return parseGenesisVoters(value).map(Option::some);
    }

    private static Result<Unit> initializeWorkerVoters(RabiaNode<KVCommand<AetherKey>> node,
                                                       AetherNodeConfig config,
                                                       Option<VoterConfiguration> configured) {
        return configured.orElse(() -> completeRoster(List.copyOf(configuredVoters(config)),
                                                      config.topology().clusterSize()))
                         .fold(node::deferGenesis, node::initializeVoters);
    }

    static Set<NodeId> discoveredCores(AtomicReference<MembershipFsm> membershipFsmRef) {
        return Option.option(membershipFsmRef.get())
                     .map(MembershipFsm::coreCountedMembers)
                     .or(Set.of());
    }

    /// Genesis wait-and-retry period for workers (#1526).
    static final TimeSpan GENESIS_RETRY_INTERVAL = TimeSpan.timeSpan(2).seconds();

    static Option<VoterConfiguration> completeRoster(List<NodeId> knownCores, int configuredCount) {
        return Option.some(knownCores)
                     .filter(cores -> cores.size() == configuredCount)
                     .flatMap(cores -> VoterConfiguration.voterConfiguration(0,
                                                                             List.copyOf(cores))
                                                         .option());
    }

    static Result<VoterConfiguration> parseGenesisVoters(String value) {
        var ids = java.util.Arrays.stream(value.split(",", -1)).map(String::strip).toList();

        if (ids.stream().anyMatch(String::isBlank)) {
            return VoterBootstrapError.MALFORMED_GENESIS_VOTERS.result();
        }

        return VoterConfiguration.voterConfiguration(0,
                                                     ids.stream().map(NodeId::new).toList());
    }

    private static void installVoterConfiguration(RabiaNode<KVCommand<AetherKey>> node,
                                                  AtomicReference<Set<NodeId>> installedVoters,
                                                  VoterConfiguration configuration) {
        installedVoters.set(Set.copyOf(configuration.members()));
        ((TopologyObserver) node.topologyManager()).installVoterConfiguration(configuration);
    }

    enum VoterBootstrapError implements Cause {
        MALFORMED_GENESIS_VOTERS("cluster.genesis_voters must list non-blank core node ids separated by commas"),
        GENESIS_ROSTER_INCOMPLETE("the discovered core membership does not yet name exactly the configured core count");
        private final String message;
        VoterBootstrapError(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
    }

    static Supplier<Set<NodeId>> presenceMemberSupplier(Supplier<MembershipFsm> membershipFsm,
                                                        NodeId self,
                                                        Supplier<Set<NodeId>> installedVoters) {
        return () -> presenceMemberSupplier(membershipFsm, self).get()
                                           .stream()
                                           .filter(installedVoters.get()::contains)
                                           .collect(Collectors.toUnmodifiableSet());
    }

    /// #557's boot-quorum projection as a NAMED seam (extracted under #644's assembly pass, per the
    /// composition note on that ticket). The quorum numerator MUST read the OBSERVED-reachability
    /// projection: swapping `coreObservedMembers` for `coreCountedMembers` here silently restores
    /// #557 — boot quorum declared from configuration with zero packets moved. The wiring used to be
    /// an inline lambda no test could reach, so `PresenceGenerationSnapshotSourceQuorumCompositionTest`
    /// could only mirror it; `PresenceMemberSupplierSeamTest` now pins THIS method against a real
    /// seeded FSM. `or(Set.of())` guards the pre-FSM-published boot window (lazy supplier; the FSM
    /// holder is populated before any snapshot is taken).
    static Supplier<Set<NodeId>> presenceMemberSupplier(Supplier<MembershipFsm> membershipFsm, NodeId self) {
        return () -> Option.option(membershipFsm.get())
                           .map(fsm -> fsm.coreObservedMembers(self))
                           .or(Set.of());
    }

    /// Configured seeds have a declared role even when the single-tier configuration omits labels.
    /// Discovered peers do not receive this default: unknown observations remain ineligible.
    static NodeInfo configuredMember(NodeInfo info, NodeId self, boolean worker) {
        var labels = new HashMap<>(info.labels());

        labels.putIfAbsent(NodeInfo.LABEL_ROLE,
                           info.id().equals(self) && worker
                           ? "worker"
                           : "core");

        return NodeInfo.nodeInfo(info.id(), info.address(), labels, info.resolvedAddress());
    }

    private static void publishSourceMetrics(RabiaNode<KVCommand<AetherKey>> cluster,
                                             Supplier<MembershipFsm> membership,
                                             ControlLoop control,
                                             CommunityMetricsSnapshot snapshot) {
        control.onCommunityMetricsSnapshot(snapshot);
        if (cluster.leaderManager().isLeader()) {
            return;
        }

        Option.option(membership.get()).onPresent(fsm -> sourceMetricsUplink(cluster, fsm).onPresent(target -> cluster.network()
                                                                                                                      .handleSend(new NetworkServiceMessage.Send(target,
                                                                                                                                                                 snapshot))));
    }

    private static Option<NodeId> sourceMetricsUplink(RabiaNode<KVCommand<AetherKey>> cluster,
                                                      MembershipFsm membership) {
        var peers = cluster.network().connectedPeers();

        return cluster.leaderManager()
                      .leader()
                      .filter(peers::contains)
                      .filter(node -> isCoreMember(membership, node))
                      .orElse(() -> Option.from(peers.stream()
                                                     .filter(node -> isCoreMember(membership, node))
                                                     .sorted()
                                                     .findFirst()));
    }

    /// Provisioned CORE observers may report provider readiness before consensus handoff.
    /// Workload allocation requires both membership readiness and installed voting authority.
    static Set<NodeId> installedCorePlacementMembers(Set<NodeId> counted, Set<NodeId> installed) {
        if (counted == MembershipFsm.MEMBERSHIP_NOT_WIRED) {
            return MembershipFsm.MEMBERSHIP_NOT_WIRED;
        }

        return counted.stream()
                      .filter(installed::contains)
                      .collect(Collectors.toSet());
    }

    /// Know 6ee3dc3f0d: a worker ([#configuredWorker]: a `[worker]` configuration or a topology label `role=worker|spot`) holds a replica without part of
    /// the backed-up state, so its stop flush must not write; every other node holds the full state.
    static KvBackupService.Replica backupReplica(boolean worker) {
        return worker
               ? KvBackupService.Replica.PARTIAL
               : KvBackupService.Replica.FULL;
    }

    static boolean isCoreMember(MembershipFsm membershipFsm, NodeId nodeId) {
        return membershipFsm.isTrackedAndNotDead(nodeId) && membershipFsm.memberDescriptor(nodeId)
                                                                         .map(MemberDescriptor::isCore)
                                                                         .or(false);
    }

    /// Promotion and demotion of this node's storage stop when the node starts draining, not only when it stops: a
    /// draining node is leaving, and a cycle that copies blocks into tiers about to be torn down gains nothing. FER: a
    /// manager that will not deactivate is logged and the drain goes on. Also run first thing in `shutdownStorage()`.
    /// Cross-node prefetching sleeps with them: a draining node neither gossips hints nor fetches for its peers.
    @Contract
    static void stopStorageMaintenance(Map<String, StorageFactory.StorageSetup> storageSetups) {
        StorageFactory.deactivatePrefetch(storageSetups);
        StorageFactory.deactivateNodeMaintenance(storageSetups).onFailure(cause -> LOG.warn("Storage maintenance could not be deactivated: {}",
                                                                                            cause.message()));
    }

    /// E2 Phase 2b (2026-05-28): bridge the consensus-derived `ClusterStateNotification`
    /// quorum-presence edge into the §8.2 process-exit drain. **Wave 9 Fix A
    /// (cluster-topology-overhaul):** the PASSIVE edge no longer triggers an IMMEDIATE
    /// `initiate(QUORUM_LOSS)` — that instant drain bypassed both the `QuorumLossDetector` window
    /// and the split-timeout `T`, and was the post-partition-heal self-destruct (a transient
    /// false-FAULTY storm dropped counted-members below quorum → PASSIVE → all nodes Exited(2)
    /// before the storm cleared). Instead the edge is debounced through the detector's windowed
    /// path (arm at `T` from THIS node's local PASSIVE observation, cancel on ACTIVE-regain,
    /// drain once iff still lost after `T`) — completing the ratified Wave-9 item-2 design
    /// (the minority measures `T` from its own local-quorum-loss observation). The read-path
    /// quiesce (`AppHttpServer::onQuorumStateChange`) stays IMMEDIATE on PASSIVE — read-path
    /// protection is cheap to undo on regain; only the process-exit drain gets the window.
    ///
    /// #2936 ruling: the edge also carries the consensus ROLE it proves into the detector's quorum REPORT — a #1790
    /// demotion makes this node an observer BY ROLE (reported `OBSERVER`, never `LOST`, so peers keep forwarding to
    /// it), an ACTIVE edge makes it a voter again, a plain PASSIVE leaves the role as it was. Package-private for the
    /// route test.
    @Contract
    static void routeQuorumDisappearedToDrain(ClusterStateNotification notification,
                                              AtomicReference<QuorumLossDetector> quorumLossDetectorRef) {
        Option.option(quorumLossDetectorRef.get()).onPresent(detector -> detector.onConsensusEdge(notification.state() != ClusterStateNotification.State.PASSIVE,
                                                                                                  consensusRole(notification)));
    }

    private static QuorumLossDetector.ConsensusRole consensusRole(ClusterStateNotification notification) {
        if (notification.demoted()) {
            return QuorumLossDetector.ConsensusRole.OBSERVER;
        }

        return notification.state() == ClusterStateNotification.State.ACTIVE
               ? QuorumLossDetector.ConsensusRole.VOTER
               : QuorumLossDetector.ConsensusRole.UNCHANGED;
    }

    /// #2936 ruling: an observer applying committed decisions again (`ConsensusObserving`) is passive BY ROLE, so its
    /// quorum report says `OBSERVER` — this is the first published edge of a configured observer, and the recovery
    /// edge of a demoted one that lost track. Package-private for the route test.
    @Contract
    static void routeObserverResumedToReport(AtomicReference<QuorumLossDetector> quorumLossDetectorRef) {
        Option.option(quorumLossDetectorRef.get()).onPresent(QuorumLossDetector::onObserverResumed);
    }

    /// #517: self is in its own topology by the time assembly runs — `TopologyObserver.topologyObserver`
    /// (via `RabiaNode.rabiaNode`, before `assembleNode`) refuses the config otherwise, pinned by
    /// `AetherNodeSelfAbsentFromTopologyBootTest`. The old `.orElse(new NodeAddress("", 0))` was a
    /// dead branch that would have advertised a placeholder silently if that ordering ever changed.
    static NodeAddress findSelfAddress(AetherNodeConfig config) {
        return Option.from(config.topology()
                                 .coreNodes()
                                 .stream()
                                 .filter(info -> info.id()
                                                     .equals(config.self()))
                                 .map(NodeInfo::address)
                                 .findFirst()).expect("self " + config.self()
                                                     + " absent from its own topology — refused by TopologyObserver.topologyObserver before assembly (#517)");
    }

    private static AetherValue.ProvisioningSource detectProvisioningSource() {
        var raw = Option.option(System.getenv("AETHER_PROVISIONED_BY"))
                        .filter(v -> !v.isBlank())
                        .map(String::trim)
                        .map(text -> text.toLowerCase(Locale.ROOT));

        return raw.map(AetherNode::provisioningSourceFrom)
                  .or(AetherValue.ProvisioningSource.MANUAL);
    }

    private static AetherValue.ProvisioningSource provisioningSourceFrom(String raw) {
        return switch (raw) {
            case "ctm" -> AetherValue.ProvisioningSource.CTM;
            case "manual" -> AetherValue.ProvisioningSource.MANUAL;
            // #964 S2: an unparseable config string is UNRECOGNISED, never the wire sentinel.
            default -> AetherValue.ProvisioningSource.UNRECOGNISED;
        };
    }

    /// #1978 (I-36): a node that leaves membership loses the stream-registry references it held. A core's departure is the
    /// `NodeRemoved` edge; a worker's never reaches `MembershipDecision` and travels on [WorkerLeaveDecision] (#731). The sweep is
    /// idempotent and witnessed (it removes the keys it read, and only while they still hold what it read), so running it on every
    /// node is the same outcome as running it on one. `NodeDecommissioned` is not routed: no production code emits it (its factory
    /// has no production caller), and the level reconcile sweeps any node that is no longer a member, however it left.
    @Contract
    static void wireStreamRegistrySweep(List<MessageRouter.Entry<?>> entries, Consumer<NodeId> sweep) {
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeRemoved.class,
                                              decision -> sweep.accept(decision.nodeId())));
        entries.add(MessageRouter.Entry.route(WorkerLeaveDecision.class,
                                              decision -> sweep.accept(decision.nodeId())));
    }

    /// RC1 Step 2: register a `MembershipDecision` subscriber against every concrete variant
    /// individually because `MessageRouter` dispatches by exact class match. Subscribers that
    /// want "every membership decision" must enumerate all six variants — this helper centralises
    /// the enumeration so adding a new variant in the future is a single-site change.
    @Contract
    static void wireMembershipDecisionTail(List<MessageRouter.Entry<?>> allEntries,
                                           Consumer<MembershipDecision> subscriber) {
        allEntries.add(MessageRouter.Entry.route(MembershipDecision.NodeJoined.class, subscriber::accept));
        allEntries.add(MessageRouter.Entry.route(MembershipDecision.NodeRemoved.class, subscriber::accept));
        allEntries.add(MessageRouter.Entry.route(MembershipDecision.NodeDecommissioned.class, subscriber::accept));
        allEntries.add(MessageRouter.Entry.route(MembershipDecision.NodeJoining.class, subscriber::accept));
        allEntries.add(MessageRouter.Entry.route(MembershipDecision.NodeDraining.class, subscriber::accept));
        allEntries.add(MessageRouter.Entry.route(MembershipDecision.NodeFailedDrain.class, subscriber::accept));
        allEntries.add(MessageRouter.Entry.route(MembershipDecision.NodeShuttingDown.class, subscriber::accept));
    }

    enum QuicTransportCause implements Cause {
        PEER_LEFT("QUIC peer connection closed"),
        PING_TIMEOUT("cluster-sync ping/pong timeout (missed-pong threshold)");
        private final String message;
        QuicTransportCause(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
    }

    /// The SWIM death hint a QUIC-side cause reports, tagged with the origin that decides how long
    /// SWIM believes it (#1061): `PEER_LEFT` describes one lost link, so a reconnect or a live link
    /// overrides it; `PING_TIMEOUT` describes a connected-but-silent peer, so a live link does not.
    static TransportObservation.PeerUnreachable unreachableHint(QuicTransportCause cause, NodeId peer) {
        return new TransportObservation.PeerUnreachable(peer, cause, hintOrigin(cause));
    }

    private static TransportObservation.HintOrigin hintOrigin(QuicTransportCause cause) {
        return switch (cause) {
            case PEER_LEFT -> TransportObservation.HintOrigin.LINK_LOST;
            case PING_TIMEOUT -> TransportObservation.HintOrigin.PEER_UNRESPONSIVE;
        };
    }

    /// The connectivity reporter and its `ObservedEpochSupplier` adapter, which the transport calls when it
    /// reports a peer connecting or leaving (#1529).
    record ConnectivityWiring(PeerConnectivityReporter reporter, QuicClusterNetwork.ObservedEpochSupplier epoch) {}

    @SuppressWarnings("JBCT-RET-01")
    private static void toggleCtmOnLeaderChange(LeaderNotification.LeaderChange change, ClusterTopologyManager ctm) {
        if (change.localNodeIsLeader()) {
            ctm.activate();
        } else {
            ctm.deactivate();
        }
    }

    /// #231 Step 1 — leader-pin DeploymentMetricsScheduler (the genuinely task-assignment-gated
    /// METRICS component: its activate() calls startPinging() and onQuorumStateChange only stops
    /// on DISAPPEARED, never self-starts). Mirrors toggleCtmOnLeaderChange so it runs on the leader.
    @SuppressWarnings("JBCT-RET-01")
    private static void toggleDeploymentMetricsOnLeaderChange(LeaderNotification.LeaderChange change,
                                                              DeploymentMetricsScheduler s) {
        if (change.localNodeIsLeader()) {
            s.activate();
        } else {
            s.deactivate();
        }
    }

    /// #231 Step 2 — leader-pin the remaining control-plane components. Each mirrors
    /// toggleCtmOnLeaderChange:
    /// activate() on leader gain, deactivate() on leader loss. All return Promise<Unit> (discarded
    /// like the template). CDM — TaskGroup DEPLOYMENT.
    @SuppressWarnings("JBCT-RET-01")
    private static void toggleCdmOnLeaderChange(LeaderNotification.LeaderChange change, ClusterDeploymentManager cdm) {
        if (change.localNodeIsLeader()) {
            cdm.activate();
        } else {
            cdm.deactivate();
        }
    }

    /// LoadBalancer — TaskGroup DEPLOYMENT; routed AFTER CDM (reconciles CDM-produced routes).
    @SuppressWarnings("JBCT-RET-01")
    private static void toggleLbOnLeaderChange(LeaderNotification.LeaderChange change, LoadBalancerManager lbm) {
        if (change.localNodeIsLeader()) {
            lbm.activate();
        } else {
            lbm.deactivate();
        }
    }

    /// ControlLoop — TaskGroup SCALING.
    @SuppressWarnings("JBCT-RET-01")
    private static void toggleControlLoopOnLeaderChange(LeaderNotification.LeaderChange change,
                                                        ControlLoop controlLoop) {
        if (change.localNodeIsLeader()) {
            controlLoop.activate();
        } else {
            controlLoop.deactivate();
        }
    }

    /// RollbackManager — TaskGroup SCALING.
    @SuppressWarnings("JBCT-RET-01")
    private static void toggleRollbackOnLeaderChange(LeaderNotification.LeaderChange change,
                                                     RollbackManager rollbackManager) {
        if (change.localNodeIsLeader()) {
            rollbackManager.activate();
        } else {
            rollbackManager.deactivate();
        }
    }

    /// DeploymentManager (update/DeploymentManager) — leader-pinned control-plane singleton.
    @SuppressWarnings("JBCT-RET-01")
    private static void toggleDeploymentManagerOnLeaderChange(LeaderNotification.LeaderChange change,
                                                              DeploymentManager deploymentManager) {
        if (change.localNodeIsLeader()) {
            deploymentManager.activate();
        } else {
            deploymentManager.deactivate();
        }
    }

    // SWIM now starts at transport-ready (after `startClusterAsync()` brings the QUIC
    // server up), NOT gated on consensus quorum. The join ANNOUNCE is bootstrap-discovery:
    // it is the only way survivors dial a freshly-provisioned replacement on the consensus
    // plane, so gating it behind the replacement's own quorum deadlocked sub-quorum
    // auto-heal. The gossip encryptor is ready at boot (createGossipEncryptor), and the
    // COLD_BOOT/`isBooting` FAULTY-suppression keeps pre-quorum SWIM safe.
    /// #683: the transport sees the encryptor through [GossipKeyDivergenceGuard], which refuses the
    /// boot if gossip arrives under a key epoch this node does not hold and none has ever decrypted
    /// — the signature of a cluster that rotated its gossip key after this node's derived key was
    /// issued. The guard decorates for the TRANSPORT only; `encryptor` itself stays the rotation
    /// target, so an applied rotation is picked up through the delegate and disarms the guard.
    /// The guard exits through the node's `gossipKeyDivergedExit` (#1312): production passes
    /// `System.exit(EXIT_GOSSIP_KEY_DIVERGED)`, which mirrors `Main`'s other boot gates and runs the node's
    /// shutdown hooks — the guard is armed for minutes after boot, long enough for this node to have
    /// joined consensus over QUIC, and `System.exit` was measured to terminate cleanly from this thread
    /// ([GossipKeyDivergenceGuard]). A single-JVM host (Ember/Forge) passes a per-node stop, because a
    /// `System.exit` there would take every co-hosted node down.
    ///
    /// #1308: the join is announced only once SWIM has STARTED, and a failed start (typically the
    /// SWIM UDP port already bound) fails the node through `failNode`. A node without its SWIM
    /// listener neither answers peers' probes nor probes them, so it must not keep running as a
    /// cluster member. The caller passes the node's `jvmExit`: `Runtime.halt(2)` in production, a
    /// graceful per-node stop in single-JVM hosts (Ember/Forge), where `System.exit` would take every
    /// co-hosted node down. Skipping shutdown hooks is judged acceptable here because SWIM starts at
    /// transport-ready, before this node has joined or consensus has formed, so it has acknowledged
    /// no cluster write a hook would need to flush (design intent, not measured).
    ///
    /// `startOutcome` is the node's start outcome ([#formationUnlessSwimFails]): a failed start fails it
    /// FIRST, inline on the resolved start promise, and only then runs `failNode`. Ordered so because
    /// `failNode` may block (Ember awaits the node's stop) while formation can still resolve, and
    /// the outcome is first-settlement-wins.
    static Promise<Unit> startSwim(CoreSwimHealthDetector swimHealthDetector,
                                   ClusterNetwork network,
                                   RotatingGossipEncryptor encryptor,
                                   Runnable announceJoinTrigger,
                                   Runnable failNode,
                                   Runnable gossipKeyDivergedExit,
                                   Promise<Unit> startOutcome) {
        return startSwim(swimHealthDetector,
                         network,
                         encryptor,
                         announceJoinTrigger,
                         failNode,
                         gossipKeyDivergedExit,
                         System::nanoTime,
                         startOutcome);
    }

    /// The same, on the divergence gate's arming clock (`gateClock`), so a test can arm the gate without
    /// waiting out its delay.
    static Promise<Unit> startSwim(CoreSwimHealthDetector swimHealthDetector,
                                   ClusterNetwork network,
                                   RotatingGossipEncryptor encryptor,
                                   Runnable announceJoinTrigger,
                                   Runnable failNode,
                                   Runnable gossipKeyDivergedExit,
                                   LongSupplier gateClock,
                                   Promise<Unit> startOutcome) {
        var workerGroup = network.server().map(Server::workerGroup);
        var guarded = GossipKeyDivergenceGuard.gossipKeyDivergenceGuard(encryptor, gossipKeyDivergedExit, gateClock);
        // `startOutcome::fail` and the announcement are dependent steps (`withFailure`/`withSuccess`), so they have run
        // when `start` resolves for whoever awaits it. `failNode` may block (Ember awaits the node's own stop), so it stays
        // a detached handler, registered on the DERIVED promise: it can run only after `startOutcome` was failed.
        return swimHealthDetector.start(workerGroup, guarded)
                                 .withFailure(startOutcome::fail)
                                 .withSuccess(_ -> announceUnlessClosed(swimHealthDetector, announceJoinTrigger))
                                 .onFailure(cause -> refuseToRunWithoutSwim(swimHealthDetector.swimPort(),
                                                                            cause,
                                                                            failNode));
    }

    /// A start refused because `stop()` already closed the detector resolves as a no-op success (it must
    /// not run `failNode`: in a single-JVM host a stale one could stop a same-id relaunch). There is no
    /// protocol to announce for, so the announcement is skipped.
    ///
    /// A dependent step of the start: a trigger that throws must not fail the start it follows (that would run `failNode`),
    /// so a throw is logged instead.
    ///
    /// FER (degrade forward): SWIM is up, so a failed announcement is absorbed with a WARN rather than halting a node whose
    /// failure detector runs. Guarantee earned: a lost announcement does not stop the node. Mechanism: a single attempt, no retry
    /// here; the WARN is the only record of it.
    @Contract
    private static void announceUnlessClosed(CoreSwimHealthDetector swimHealthDetector, Runnable announceJoinTrigger) {
        if (!swimHealthDetector.isClosed()) {
            Result.lift(announceJoinTrigger::run).onFailure(cause -> LOG.warn("SWIM join announcement failed: {}",
                                                                              cause.message()));
        }
    }

    /// #1308: the node's start outcome, given consensus formation and the outcome promise that
    /// [#startSwim] fails inline when SWIM cannot start. Formation settles it either way — first
    /// settlement wins (`resolve` is compare-and-set), so a SWIM failure that has already landed is
    /// never overridden by a later formation success. A SWIM start SUCCESS settles nothing: the
    /// node has started only once formation resolves. A SWIM failure that lands after formation is
    /// moot for the outcome — in production `failNode` has already halted the JVM, in a single-JVM
    /// host it has already stopped this node.
    static Promise<Unit> formationUnlessSwimFails(Promise<Unit> formation, Promise<Unit> outcome) {
        formation.onResult(outcome::resolve);

        return outcome;
    }

    private static void refuseToRunWithoutSwim(int swimPort, Cause cause, Runnable failNode) {
        LOG.error("SWIM failed to start on UDP port {}: {} — this node cannot answer or send failure-detection "
                 + "probes, so it will not announce its join and is exiting instead of running without SWIM",
                  swimPort,
                  cause.message());
        failNode.run();
    }

    private static Set<NodeId> retirementCandidates(Set<NodeId> planned,
                                                    RabiaNode<KVCommand<AetherKey>> cluster,
                                                    Supplier<MembershipFsm> membership,
                                                    KVStore<AetherKey, AetherValue> store,
                                                    NodeReplacementIndex replacements,
                                                    Set<NodeId> ready) {
        var combined = new HashSet<>(planned);

        combined.addAll(excludedCoreNodes(cluster, membership, store, replacements, ready));

        return Set.copyOf(combined);
    }

    static Set<NodeId> excludedCoreNodes(RabiaNode<KVCommand<AetherKey>> cluster,
                                         Supplier<MembershipFsm> membership,
                                         KVStore<AetherKey, AetherValue> store,
                                         NodeReplacementIndex replacements,
                                         Set<NodeId> ready) {
        var desired = store.getTyped(AetherKey.ClusterConfigKey.CURRENT, AetherValue.ClusterConfigValue.class)
                           .map(AetherValue.ClusterConfigValue::coreCount)
                           .or(0);

        return cluster.retirementSafeVoters()
                      .filter(voters -> voters.members()
                                              .size() == desired)
                      .flatMap(voters -> Option.option(membership.get()).map(fsm -> excludedCores(fsm.coreCountedMembers(),
                                                                                                  Set.copyOf(voters.members()),
                                                                                                  cluster.verifiedVoterHistoryIds(),
                                                                                                  ready,
                                                                                                  replacements.retirementProtected())))
                      .or(Set.of());
    }

    /// The counted cores outside the installed roster that may be retired — minus every node a live #1543
    /// replacement pairing protects, so a fresh +1 replacement is not reaped as surplus before it is voted in.
    static Set<NodeId> excludedCores(Collection<NodeId> coreCounted,
                                     Set<NodeId> installed,
                                     Set<NodeId> history,
                                     Set<NodeId> ready,
                                     Set<NodeId> replacementProtected) {
        return coreCounted.stream()
                          .filter(node -> !replacementProtected.contains(node))
                          .filter(node -> retirementEligibleCore(node, installed, history, ready))
                          .collect(Collectors.toUnmodifiableSet());
    }

    static Set<NodeId> readyCoreCandidates(Set<NodeId> ready, Supplier<MembershipFsm> membership) {
        return Option.option(membership.get())
                     .map(fsm -> ready.stream()
                                      .filter(node -> isCoreMember(fsm, node))
                                      .collect(Collectors.toUnmodifiableSet()))
                     .or(Set.of());
    }

    /// A certified electorate excludes both retired voters and candidates that never voted.
    /// Candidate exclusion is surplus evidence only while the complete installed roster is ready.
    static boolean retirementEligibleCore(NodeId node, Set<NodeId> installed, Set<NodeId> history, Set<NodeId> ready) {
        return ! installed.isEmpty()
               && !installed.contains(node)
               && (history.contains(node) || ready.containsAll(installed));
    }

    static Option<AetherValue.CommunityPlacementOperationValue> selfPlacementOperation(KVStore<AetherKey, AetherValue> store,
                                                                                       NodeId self) {
        return store.getTyped(AetherKey.ActivationDirectiveKey.activationDirectiveKey(self),
                              AetherValue.ActivationDirectiveValue.class)
                    .flatMap(directive -> store.getTyped(new AetherKey.CommunityPlacementOperationKey(directive.communityId()),
                                                         AetherValue.CommunityPlacementOperationValue.class));
    }

    /// Membership's SWIM incarnation high-water per node, the admission seam's incarnation source (delta 7).
    private static ToLongFunction<NodeId> incarnationsOf(MembershipFsm membershipFsm) {
        return peer -> membershipFsm.memberIncarnations()
                                    .getOrDefault(peer, 0L);
    }

    /// The membership `source` label per tracked node, for the FSM2 seams (B-070, worker community choice).
    private static Map<NodeId, String> deploymentMemberSources(MembershipFsm membershipFsm) {
        return membershipFsm.memberDescriptors()
                            .entrySet()
                            .stream()
                            .collect(Collectors.toMap(Map.Entry::getKey,
                                                      entry -> entry.getValue()
                                                                    .source()));
    }

    static boolean configuredWorker(AetherNodeConfig config) {
        return config.workerConfig()
                     .isPresent() || config.topology()
                                           .coreNodes()
                                           .stream()
                                           .filter(info -> info.id()
                                                               .equals(config.self()))
                                           .anyMatch(info -> Set.of("worker", "spot").contains(info.labels()
                                                                                                   .getOrDefault(NodeInfo.LABEL_ROLE,
                                                                                                                 "")
                                                                                                   .toLowerCase(java.util.Locale.ROOT)));
    }

    /// The `PeerJoined` route's handler (#3858 round 2, A4): the handshake ends the node's announced-departure marks only when the
    /// FSM proves that no DEAD edge can still come for it. Package-private so the node tests drive the real wiring with a real FSM.
    @Contract
    static Consumer<org.pragmatica.consensus.topology.TransportObservation.PeerJoined> endDepartureMarksOnHandshake(AlertManager alertManager,
                                                                                                                    AtomicReference<MembershipFsm> membershipFsmRef) {
        return msg -> alertManager.forgetDepartureMarks(msg.nodeId(), noDeadEdgePendingOf(membershipFsmRef));
    }

    /// The FSM's proof that no DEAD edge can come for a node (#3858 round 2), read through the deferred holder. Before the FSM is
    /// installed nothing is proved, so a mark is kept.
    private static Predicate<NodeId> noDeadEdgePendingOf(AtomicReference<MembershipFsm> membershipFsmRef) {
        return id -> Option.option(membershipFsmRef.get())
                           .map(fsm -> fsm.noDeadEdgePending(id))
                           .or(false);
    }

    private static List<MessageRouter.Entry<?>> collectRouteEntries(KVStore<AetherKey, AetherValue> kvStore,
                                                                    NodeDeploymentManager nodeDeploymentManager,
                                                                    ClusterDeploymentManager clusterDeploymentManager,
                                                                    DeploymentWiring deploymentWiring,
                                                                    EndpointRegistry endpointRegistry,
                                                                    TopicSubscriptionRegistry topicSubscriptionRegistry,
                                                                    StreamConsumerRegistry streamConsumerRegistry,
                                                                    ScheduledTaskRegistry scheduledTaskRegistry,
                                                                    ScheduledTaskStateRegistry scheduledTaskStateRegistry,
                                                                    ScheduledTaskManager scheduledTaskManager,
                                                                    HttpRouteRegistry httpRouteRegistry,
                                                                    ClusterSyncCollector metricsCollector,
                                                                    ClusterSyncScheduler metricsScheduler,
                                                                    DeploymentMetricsCollector deploymentMetricsCollector,
                                                                    DeploymentMetricsScheduler deploymentMetricsScheduler,
                                                                    ControlLoop controlLoop,
                                                                    SliceInvoker sliceInvoker,
                                                                    InvocationHandler invocationHandler,
                                                                    AlertManager alertManager,
                                                                    ObservabilityConfigRegistry configRegistry,
                                                                    LogLevelRegistry logLevelRegistry,
                                                                    OwnershipEpochHighWater ownershipEpochHighWater,
                                                                    Option<DynamicConfigManager> dynamicConfigManager,
                                                                    RabiaMetricsCollector rabiaMetricsCollector,
                                                                    DeploymentManager deploymentManager,
                                                                    RollbackManager rollbackManager,
                                                                    ArtifactMetricsCollector artifactMetricsCollector,
                                                                    DeploymentMap deploymentMap,
                                                                    ClusterEventAggregator eventAggregator,
                                                                    LeaderManager leaderManager,
                                                                    AppHttpServer appHttpServer,
                                                                    Option<LoadBalancerManager> loadBalancerManager,
                                                                    TopologyObserver topologyManager,
                                                                    ClusterTopologyManager clusterTopologyManager,
                                                                    ConsumerGroupCoordinator consumerGroupCoordinator,
                                                                    ConsumerGroupRegistry consumerGroupRegistry,
                                                                    AtomicReference<QuorumLossDetector> quorumLossDetectorRef,
                                                                    AtomicReference<Option<ManagementServer>> managementServerRef,
                                                                    LeaderDeactivation leaderDeactivation,
                                                                    NodeId self,
                                                                    AtomicReference<MembershipFsm> membershipFsmRef) {
        var entries = new ArrayList<MessageRouter.Entry<?>>();
        // #887 E2/E3: every node derives its security overrides from the replicated blueprint. The
        // data was already here (AppBlueprintValue carries ExpandedBlueprint.securityOverrides() to
        // every node, durably); what was missing was a reader, so overrides reached only the node
        // that served POST /api/v1/blueprints and no other node enforced them.
        var securityOverrideSynchronizer = SecurityOverrideSynchronizer.securityOverrideSynchronizer(kvStore,
                                                                                                     appHttpServer::httpRoutePublisher);
        var kvRouterBuilder = KVNotificationRouter.<AetherKey, AetherValue> builder(AetherKey.class)
                                                  .onPut(AetherKey.AppBlueprintKey.class,
                                                         deploymentWiring.legacy("B1.cdm.AppBlueprintKey.put",
                                                                                 clusterDeploymentManager::onAppBlueprintPut))
                                                  .onPut(AetherKey.AppBlueprintKey.class,
                                                         securityOverrideSynchronizer::onAppBlueprintPut)
                                                  .onRemove(AetherKey.AppBlueprintKey.class,
                                                            securityOverrideSynchronizer::onAppBlueprintRemove)
                                                  .onPut(AetherKey.SliceTargetKey.class,
                                                         deploymentWiring.legacy("B1.cdm.SliceTargetKey.put",
                                                                                 clusterDeploymentManager::onSliceTargetPut))
                                                  .onPut(AetherKey.VersionRoutingKey.class,
                                                         deploymentWiring.legacy("B1.cdm.VersionRoutingKey.put",
                                                                                 clusterDeploymentManager::onVersionRoutingPut))
                                                  .onRemove(AetherKey.AppBlueprintKey.class,
                                                            deploymentWiring.legacy("B1.cdm.AppBlueprintKey.remove",
                                                                                    clusterDeploymentManager::onAppBlueprintRemove))
                                                  .onRemove(AetherKey.SliceTargetKey.class,
                                                            deploymentWiring.legacy("B1.cdm.SliceTargetKey.remove",
                                                                                    clusterDeploymentManager::onSliceTargetRemove))
                                                  .onRemove(AetherKey.VersionRoutingKey.class,
                                                            deploymentWiring.legacy("B1.cdm.VersionRoutingKey.remove",
                                                                                    clusterDeploymentManager::onVersionRoutingRemove))
                                                  .onRemove(AetherKey.UnconfirmedTerminationKey.class,
                                                            clusterTopologyManager::onUnconfirmedMarkRemove)
                                                  .onPut(AetherKey.SliceTargetKey.class, controlLoop::onSliceTargetPut)
                                                  .onPut(AetherKey.SliceTargetKey.class,
                                                         deploymentWiring.legacy("B1.ndm.SliceTargetKey.put",
                                                                                 nodeDeploymentManager::onSliceTargetPut))
                                                  .onPut(AetherKey.VersionRoutingKey.class,
                                                         deploymentWiring.legacy("B1.ndm.VersionRoutingKey.put",
                                                                                 nodeDeploymentManager::onVersionRoutingPut))
                                                  .onRemove(AetherKey.SliceTargetKey.class,
                                                            controlLoop::onSliceTargetRemove)
                                                  .onPut(AetherKey.AlertThresholdKey.class,
                                                         alertManager::onAlertThresholdPut)
                                                  .onRemove(AetherKey.AlertThresholdKey.class,
                                                            alertManager::onAlertThresholdRemove)
                                                  .onPut(AetherKey.ObservabilityConfigKey.class,
                                                         configRegistry::onObservabilityConfigPut)
                                                  .onRemove(AetherKey.ObservabilityConfigKey.class,
                                                            configRegistry::onObservabilityConfigRemove)
                                                  .onPut(AetherKey.LogLevelKey.class, logLevelRegistry::onLogLevelPut)
                                                  .onRemove(AetherKey.LogLevelKey.class,
                                                            logLevelRegistry::onLogLevelRemove)
                                                  .onPut(AetherKey.SliceTargetKey.class,
                                                         rollbackManager::onSliceTargetPut)
                                                  .onPut(AetherKey.PreviousVersionKey.class,
                                                         rollbackManager::onPreviousVersionPut)
                                                  .onPut(AetherKey.TopicSubscriptionKey.class,
                                                         topicSubscriptionRegistry::onSubscriptionPut)
                                                  .onRemove(AetherKey.TopicSubscriptionKey.class,
                                                            topicSubscriptionRegistry::onSubscriptionRemove)
                                                  // #488: declarative stream-consumer declarations. Put/remove
                                                  // drives StreamConsumerManager's subscribe/unsubscribe.
                                                  .onPut(AetherKey.StreamRegistrationKey.class,
                                                         streamConsumerRegistry::onStreamRegistrationPut)
                                                  .onRemove(AetherKey.StreamRegistrationKey.class,
                                                            streamConsumerRegistry::onStreamRegistrationRemove)
                                                  .onPut(AetherKey.ScheduledTaskKey.class,
                                                         scheduledTaskRegistry::onScheduledTaskPut)
                                                  .onRemove(AetherKey.ScheduledTaskKey.class,
                                                            scheduledTaskRegistry::onScheduledTaskRemove)
                                                  .onPut(AetherKey.ScheduledTaskPauseKey.class,
                                                         scheduledTaskRegistry::onScheduledTaskPausePut)
                                                  .onRemove(AetherKey.ScheduledTaskPauseKey.class,
                                                            scheduledTaskRegistry::onScheduledTaskPauseRemove)
                                                  .onPut(AetherKey.ScheduledTaskStateKey.class,
                                                         scheduledTaskStateRegistry::onStatePut)
                                                  .onRemove(AetherKey.ScheduledTaskStateKey.class,
                                                            scheduledTaskStateRegistry::onStateRemove)
                                                  // Membership v2: the NodeLifecycleKey atom is deleted. NodeDeploymentManager and
                                                  // ClusterDeploymentManager derive membership from MembershipDecision (routed near the
                                                  // generationSnapshotPublisher wiring above); there are no remaining NodeLifecycleKey consumers.
                                                  .onPut(AetherKey.ActivationDirectiveKey.class,
                                                         deploymentWiring.legacy("B1.cdm.ActivationDirectiveKey.put",
                                                                                 clusterDeploymentManager::onActivationDirectivePut))
                                                  .onRemove(AetherKey.ActivationDirectiveKey.class,
                                                            deploymentWiring.legacy("B1.cdm.ActivationDirectiveKey.remove",
                                                                                    clusterDeploymentManager::onActivationDirectiveRemove))
                                                  .onPut(AetherKey.SchemaVersionKey.class,
                                                         deploymentWiring.legacy("B1.cdm.SchemaVersionKey.put",
                                                                                 clusterDeploymentManager::onSchemaVersionPut))
                                                  .onPut(AetherKey.NodeArtifactKey.class,
                                                         deploymentWiring.legacy("B1.ndm.NodeArtifactKey.put",
                                                                                 nodeDeploymentManager::onNodeArtifactPut))
                                                  .onPut(AetherKey.NodeArtifactKey.class,
                                                         deploymentWiring.legacy("B1.cdm.NodeArtifactKey.put",
                                                                                 clusterDeploymentManager::onNodeArtifactPut))
                                                  // B21 (spec 1.6.1): the readers outside the two FSMs. Under FSM2 these LEGACY routes
                                                  // are counted drops and the readers follow the observed rows (registerReaders below).
                                                  .onPut(AetherKey.NodeArtifactKey.class,
                                                         deploymentWiring.legacy("B21.endpoints.NodeArtifactKey.put",
                                                                                 endpointRegistry::onNodeArtifactPut))
                                                  .onPut(AetherKey.NodeArtifactKey.class,
                                                         deploymentWiring.legacy("B21.tracker.NodeArtifactKey.put",
                                                                                 artifactMetricsCollector.deploymentTracker()::onNodeArtifactPut))
                                                  .onPut(AetherKey.NodeArtifactKey.class,
                                                         deploymentWiring.legacy("B21.deploymentMap.NodeArtifactKey.put",
                                                                                 deploymentMap::onNodeArtifactPut))
                                                  .onPut(AetherKey.NodeArtifactKey.class,
                                                         deploymentWiring.legacy("B21.controlLoop.NodeArtifactKey.put",
                                                                                 controlLoop::onNodeArtifactPut))
                                                  .onPut(AetherKey.NodeArtifactKey.class,
                                                         deploymentWiring.legacy("B21.events.NodeArtifactKey.put",
                                                                                 eventAggregator::onNodeArtifactPut))
                                                  .onPut(AetherKey.CommunityKey.class, eventAggregator::onCommunityPut)
                                                  .onPut(AetherKey.FsmWarningKey.class, eventAggregator::onFsmWarningPut)
                                                  .onPut(AetherKey.GovernorAnnouncementKey.class,
                                                         eventAggregator::onGovernorAnnouncementPut)
                                                  .onRemove(AetherKey.NodeArtifactKey.class,
                                                            deploymentWiring.legacy("B1.ndm.NodeArtifactKey.remove",
                                                                                    nodeDeploymentManager::onNodeArtifactRemove))
                                                  .onRemove(AetherKey.NodeArtifactKey.class,
                                                            deploymentWiring.legacy("B1.cdm.NodeArtifactKey.remove",
                                                                                    clusterDeploymentManager::onNodeArtifactRemove))
                                                  .onRemove(AetherKey.NodeArtifactKey.class,
                                                            deploymentWiring.legacy("B21.endpoints.NodeArtifactKey.remove",
                                                                                    endpointRegistry::onNodeArtifactRemove))
                                                  .onRemove(AetherKey.NodeArtifactKey.class,
                                                            deploymentWiring.legacy("B21.tracker.NodeArtifactKey.remove",
                                                                                    artifactMetricsCollector.deploymentTracker()::onNodeArtifactRemove))
                                                  .onRemove(AetherKey.NodeArtifactKey.class,
                                                            deploymentWiring.legacy("B21.deploymentMap.NodeArtifactKey.remove",
                                                                                    deploymentMap::onNodeArtifactRemove))
                                                  .onRemove(AetherKey.NodeArtifactKey.class,
                                                            deploymentWiring.legacy("B21.controlLoop.NodeArtifactKey.remove",
                                                                                    controlLoop::onNodeArtifactRemove))
                                                  .onPut(AetherKey.NodeRoutesKey.class,
                                                         httpRouteRegistry::onNodeRoutesPut)
                                                  .onPut(AetherKey.NodeRoutesKey.class, appHttpServer::onNodeRoutesPut)
                                                  .onRemove(AetherKey.NodeRoutesKey.class,
                                                            httpRouteRegistry::onNodeRoutesRemove)
                                                  .onRemove(AetherKey.NodeRoutesKey.class,
                                                            appHttpServer::onNodeRoutesRemove)
                                                  // #3389: the declared-route table feeds the 503-while-loading answer. The same builder serves workers,
                                                  // whose replica carries the key (ReplicaFilter does not exclude it), so a worker answers as a core does.
                                                  .onPut(AetherKey.DeclaredRouteKey.class,
                                                         appHttpServer::onDeclaredRoutePut)
                                                  .onRemove(AetherKey.DeclaredRouteKey.class,
                                                            appHttpServer::onDeclaredRouteRemove);
        // B21 (spec 1.6.1, R-1.6.6): under FSM2 the same readers follow the current observed rows; the endpoint registry, a traffic
        // reader, also drops every endpoint of a node with a committed DEPARTED record.
        deploymentWiring.registerReaders(kvRouterBuilder,
                                         List.of(artifactMetricsCollector.deploymentTracker(),
                                                 deploymentMap,
                                                 controlLoop,
                                                 eventAggregator),
                                         List.of(endpointRegistry));
        // Stream-namespaces rebuild (Stage 4): the ClusterEventLogKey KV materialised-view
        // subscription is gone — cluster events now flow through the system:cluster-events:1.0.0
        // stream (publish via ClusterEventAggregator.emit, read via the stream consumer), not the
        // replicated KV log. The old `eventAggregator::onClusterEventLogPut` hook was removed.
        loadBalancerManager.onPresent(lbm -> kvRouterBuilder.onPut(AetherKey.NodeRoutesKey.class, lbm::onNodeRoutesPut)
                                                            .onRemove(AetherKey.NodeRoutesKey.class,
                                                                      lbm::onNodeRoutesRemove));
        dynamicConfigManager.onPresent(dcm -> kvRouterBuilder.onPut(AetherKey.ConfigKey.class, dcm::onConfigPut)
                                                             .onRemove(AetherKey.ConfigKey.class, dcm::onConfigRemove));
        // #381: push each applied config change to the registered slices' notifyConfigUpdate.
        var configApplied = deploymentWiring.configApplied(nodeDeploymentManager::onConfigChanged);

        dynamicConfigManager.onPresent(dcm -> dcm.onApplied(DEPLOYMENT_CONFIG_LISTENER, configApplied));
        kvRouterBuilder.onPut(AetherKey.ConsumerGroupKey.class, consumerGroupRegistry::onConsumerGroupPut);
        // #3041, F5: a record that arrives with a life other than the committed one is an orphan; the leader reclaims it.
        kvRouterBuilder.onPut(AetherKey.ConsumerGroupKey.class, consumerGroupCoordinator::onConsumerGroupPut);
        kvRouterBuilder.onRemove(AetherKey.ConsumerGroupKey.class, consumerGroupRegistry::onConsumerGroupRemove);
        // #3041: a committed stream delete ends the stream's life; the leader's coordinator reclaims the records of it.
        kvRouterBuilder.onRemove(AetherKey.StreamConfigKey.class, consumerGroupCoordinator::onStreamConfigRemove);
        // #345 1b: feed the per-ownership-domain epoch high-water table from committed EpochBearing puts.
        // No onRemove — the high-water is monotonic by definition, so ownership/governor removes are intentionally ignored.
        kvRouterBuilder.onPut(AetherKey.GovernorAnnouncementKey.class,
                              ownershipEpochHighWater::onGovernorAnnouncementPut);
        // #731 round 3: re-run the dead-worker sweep on every committed reannouncement, not only on
        // the one-shot 2s deferredTopologyRecheck timer (ClusterDeploymentState onEntry).
        kvRouterBuilder.onPut(AetherKey.GovernorAnnouncementKey.class,
                              deploymentWiring.legacy("B1.cdm.GovernorAnnouncementKey.put",
                                                      clusterDeploymentManager::onGovernorAnnouncementPut));
        kvRouterBuilder.onPut(AetherKey.DhtPartitionOwnershipKey.class, ownershipEpochHighWater::onDhtOwnershipPut);
        kvRouterBuilder.onPut(AetherKey.StreamPartitionOwnershipKey.class,
                              ownershipEpochHighWater::onStreamPartitionOwnershipPut);
        // #1640: a new cluster-events owner re-sends every event waiting for redelivery at once.
        kvRouterBuilder.onPut(AetherKey.StreamPartitionOwnershipKey.class,
                              eventAggregator::onStreamPartitionOwnershipPut);
        // #1671: the committed gate of the KV-derived cluster events follows the ownership record, and its removal.
        kvRouterBuilder.onRemove(AetherKey.StreamPartitionOwnershipKey.class,
                                 eventAggregator::onStreamPartitionOwnershipRemove);
        deploymentWiring.registerKv(kvRouterBuilder);
        entries.addAll(kvRouterBuilder.build().asRouteEntries());
        entries.add(MessageRouter.Entry.route(ClusterStateNotification.class,
                                              deploymentWiring.legacyGated("B2.ClusterStateNotification",
                                                                           nodeDeploymentManager::onQuorumStateChange)));
        entries.add(MessageRouter.Entry.route(ClusterStateNotification.class, controlLoop::onQuorumStateChange));
        entries.add(MessageRouter.Entry.route(ClusterStateNotification.class, metricsScheduler::onQuorumStateChange));
        entries.add(MessageRouter.Entry.route(ClusterStateNotification.class,
                                              deploymentMetricsScheduler::onQuorumStateChange));
        entries.add(MessageRouter.Entry.route(ClusterStateNotification.class, scheduledTaskManager::onQuorumStateChange));
        entries.add(MessageRouter.Entry.route(ClusterStateNotification.class, appHttpServer::onQuorumStateChange));
        // #887 E3: a node that just became ACTIVE restored state it never observed arriving.
        entries.add(MessageRouter.Entry.route(ClusterStateNotification.class,
                                              securityOverrideSynchronizer::onQuorumStateChange));
        // E2 Phase 2b (2026-05-28): the consensus-derived `ClusterStateNotification.DISAPPEARED`
        // signal is bridged directly into the §8.2 `DrainProcedure`. Rabia's `Paused` state
        // fires on the same DISAPPEARED signal — both legacy `onQuorumDisappeared` /
        // `onRabiaPaused` entry points collapse into the single `initiate(QUORUM_LOSS)` call
        // (single-shot CAS makes the duplicate harmless).
        entries.add(MessageRouter.Entry.route(ClusterStateNotification.class,
                                              notification -> routeQuorumDisappearedToDrain(notification,
                                                                                            quorumLossDetectorRef)));
        entries.add(MessageRouter.Entry.route(LeaderNotification.LeaderChange.class,
                                              consumerGroupCoordinator::onLeaderChange));
        entries.add(MessageRouter.Entry.route(LeaderNotification.LeaderChange.class,
                                              change -> toggleCtmOnLeaderChange(change, clusterTopologyManager)));
        // #231 Step 2 — CDM (DEPLOYMENT) leader-pinned. LoadBalancer (DEPLOYMENT) MUST be registered
        // AFTER CDM since it reconciles routes CDM produces.
        entries.add(MessageRouter.Entry.route(LeaderNotification.LeaderChange.class,
                                              deploymentWiring.legacyGatedLeaderToggle("B7.LeaderChange",
                                                                                       change -> toggleCdmOnLeaderChange(change,
                                                                                                                         clusterDeploymentManager))));
        loadBalancerManager.onPresent(lbm -> entries.add(MessageRouter.Entry.route(LeaderNotification.LeaderChange.class,
                                                                                   change -> toggleLbOnLeaderChange(change,
                                                                                                                    lbm))));
        entries.add(MessageRouter.Entry.route(LeaderNotification.LeaderChange.class,
                                              change -> toggleDeploymentMetricsOnLeaderChange(change,
                                                                                              deploymentMetricsScheduler)));
        // #231 Step 2 — SCALING (ControlLoop, RollbackManager)
        // and DeploymentManager leader-pinned. ControlLoop did NOT previously receive LeaderChange
        // (only ClusterStateNotification + MembershipDecision), so this toggle is additive — no duplicate.
        entries.add(MessageRouter.Entry.route(LeaderNotification.LeaderChange.class,
                                              change -> toggleControlLoopOnLeaderChange(change, controlLoop)));
        entries.add(MessageRouter.Entry.route(LeaderNotification.LeaderChange.class,
                                              change -> toggleRollbackOnLeaderChange(change, rollbackManager)));
        entries.add(MessageRouter.Entry.route(LeaderNotification.LeaderChange.class,
                                              change -> toggleDeploymentManagerOnLeaderChange(change, deploymentManager)));
        // #2688: after the toggles, on their route: stop() waits for the deactivation this records to be delivered.
        entries.add(MessageRouter.Entry.route(LeaderNotification.LeaderChange.class, leaderDeactivation::onLeaderChange));
        entries.add(MessageRouter.Entry.route(LeaderNotification.LeaderChange.class,
                                              change -> rabiaMetricsCollector.updateRole(change.localNodeIsLeader(),
                                                                                         change.leaderId()
                                                                                               .map(NodeId::id))));
        entries.add(MessageRouter.Entry.route(LeaderNotification.LeaderChange.class,
                                              scheduledTaskManager::onLeaderChange));
        // #1723: a per-node scheduled row whose node left for good while its newest fire was unknown is closed by the leader.
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeRemoved.class, scheduledTaskManager::onNodeRemoved));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeDecommissioned.class,
                                              scheduledTaskManager::onNodeDecommissioned));
        entries.add(MessageRouter.Entry.route(SliceFailureEvent.AllInstancesFailed.class,
                                              rollbackManager::onAllInstancesFailed));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeJoined.class,
                                              deploymentWiring.legacy("B9.cdm.NodeJoined",
                                                                      clusterDeploymentManager::onMembershipDecision)));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeRemoved.class,
                                              deploymentWiring.legacy("B9.cdm.NodeRemoved",
                                                                      clusterDeploymentManager::onMembershipDecision)));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeDecommissioned.class,
                                              deploymentWiring.legacy("B9.cdm.NodeDecommissioned",
                                                                      clusterDeploymentManager::onMembershipDecision)));
        // #728: the non-core join channel. Workers never appear in MembershipDecision (the core
        // topology stream), so without this route assignNodeRole is unreachable for exactly the
        // nodes that need a community — they reach FSM Member and are never assigned a role.
        entries.add(MessageRouter.Entry.route(WorkerJoinDecision.class,
                                              deploymentWiring.workerJoin("B10.cdm.WorkerJoin",
                                                                          clusterDeploymentManager::onWorkerJoin)));
        // #731: the non-core leave channel, symmetric to the join route above — a departed
        // worker's REMOVED edge never reaches MembershipDecision either, so without this route
        // handleNodeRemoval is unreachable for a dead worker and its allocation-pool slot and KV
        // footprint (SliceNodeKey/NodeArtifactKey/NodeRoutesKey) linger forever.
        entries.add(MessageRouter.Entry.route(WorkerLeaveDecision.class,
                                              deploymentWiring.workerLeave(clusterDeploymentManager::onWorkerLeave)));
        entries.add(MessageRouter.Entry.route(WorkerLeaveDecision.class,
                                              decision -> {
                                                  var node = decision.nodeId();

                                                  sliceInvoker.onNodeDeparture(node);
                                                  appHttpServer.onNodeDeparture(node);
                                                  httpRouteRegistry.evictNode(node);
                                                  deploymentMetricsCollector.onNodeDeparture(node);
                                                  controlLoop.onWorkerDeparture(node);
                                                  loadBalancerManager.onPresent(manager -> manager.onNodeDeparture(node));
                                              }));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeRemoved.class, sliceInvoker::onNodeRemoved));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeDecommissioned.class,
                                              sliceInvoker::onNodeDecommissioned));
        // RC1 Step 2: route the new lifecycle-projection variants into CDM so the
        // dropped `onNodeLifecyclePut` listener's work (drain eviction, etc.) is
        // covered through the single canonical MembershipDecision channel.
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeJoining.class,
                                              deploymentWiring.legacy("B9.cdm.NodeJoining",
                                                                      clusterDeploymentManager::onMembershipDecision)));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeDraining.class,
                                              deploymentWiring.legacy("B9.cdm.NodeDraining",
                                                                      clusterDeploymentManager::onMembershipDecision)));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeFailedDrain.class,
                                              deploymentWiring.legacy("B9.cdm.NodeFailedDrain",
                                                                      clusterDeploymentManager::onMembershipDecision)));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeShuttingDown.class,
                                              deploymentWiring.legacy("B9.cdm.NodeShuttingDown",
                                                                      clusterDeploymentManager::onMembershipDecision)));
        // RC1 Step 2: NodeDeploymentManager consumes MembershipDecision.NodeShuttingDown
        // to trigger self-shutdown after its `onNodeLifecyclePut` listener was retired.
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeShuttingDown.class,
                                              deploymentWiring.legacy("B9.ndm.NodeShuttingDown",
                                                                      nodeDeploymentManager::onMembershipDecision)));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeJoined.class,
                                              clusterTopologyManager::onMembershipDecision));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeRemoved.class,
                                              clusterTopologyManager::onMembershipDecision));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeDecommissioned.class,
                                              clusterTopologyManager::onMembershipDecision));
        // #689: the worker join channel reaches the CTM too, so a provisioned node's advertised role
        // is compared against its provisioning intent on whichever channel it joins.
        entries.add(MessageRouter.Entry.route(WorkerJoinDecision.class, clusterTopologyManager::onWorkerJoin));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeJoined.class,
                                              metricsScheduler::onMembershipDecision));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeRemoved.class,
                                              metricsScheduler::onMembershipDecision));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeDecommissioned.class,
                                              metricsScheduler::onMembershipDecision));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeJoined.class, controlLoop::onMembershipDecision));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeRemoved.class, controlLoop::onMembershipDecision));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeDecommissioned.class,
                                              controlLoop::onMembershipDecision));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeRemoved.class,
                                              metricsCollector::onMembershipDecision));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeDecommissioned.class,
                                              metricsCollector::onMembershipDecision));
        // #588: the pong roster (`allMetrics()`, the node list `/api/v1/cluster/status` serves) forgets a
        // core node on NodeRemoved above; a worker's death travels on WorkerLeaveDecision instead, and
        // without this route its last pong stayed in the roster forever as an UNKNOWN ghost.
        entries.add(MessageRouter.Entry.route(WorkerLeaveDecision.class,
                                              decision -> metricsCollector.removeNode(decision.nodeId())));
        entries.add(MessageRouter.Entry.route(ClusterSyncMessage.ClusterSyncPing.class,
                                              metricsCollector::onClusterSyncPing));
        entries.add(MessageRouter.Entry.route(ClusterSyncMessage.ClusterSyncPong.class,
                                              metricsCollector::onClusterSyncPong));
        entries.add(MessageRouter.Entry.route(DeploymentMetricsMessage.DeploymentMetricsPing.class,
                                              deploymentMetricsCollector::onDeploymentMetricsPing));
        entries.add(MessageRouter.Entry.route(DeploymentMetricsMessage.DeploymentMetricsPong.class,
                                              deploymentMetricsCollector::onDeploymentMetricsPong));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeJoined.class,
                                              deploymentMetricsCollector::onMembershipDecision));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeRemoved.class,
                                              deploymentMetricsCollector::onMembershipDecision));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeDecommissioned.class,
                                              deploymentMetricsCollector::onMembershipDecision));
        entries.add(MessageRouter.Entry.route(DeploymentEvent.DeploymentStarted.class,
                                              deploymentMetricsCollector::onDeploymentStarted));
        entries.add(MessageRouter.Entry.route(DeploymentEvent.StateTransition.class,
                                              deploymentMetricsCollector::onStateTransition));
        entries.add(MessageRouter.Entry.route(DeploymentEvent.DeploymentCompleted.class,
                                              deploymentMetricsCollector::onDeploymentCompleted));
        entries.add(MessageRouter.Entry.route(DeploymentEvent.DeploymentFailed.class,
                                              deploymentMetricsCollector::onDeploymentFailed));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeJoined.class,
                                              deploymentMetricsScheduler::onMembershipDecision));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeRemoved.class,
                                              deploymentMetricsScheduler::onMembershipDecision));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeDecommissioned.class,
                                              deploymentMetricsScheduler::onMembershipDecision));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeRemoved.class, appHttpServer::onNodeRemoved));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeDecommissioned.class,
                                              appHttpServer::onNodeDecommissioned));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeRemoved.class,
                                              msg -> httpRouteRegistry.evictNode(msg.nodeId())));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeDecommissioned.class,
                                              msg -> httpRouteRegistry.evictNode(msg.nodeId())));
        // NODE_JOINED user-facing event reflects transport-level visibility (PeerJoined)
        // rather than the consensus-level membership decision. Required for CTM-provisioned
        // replacements that re-occupy the same node-id slot — no MembershipDecision delta
        // fires for those, but the fresh QUIC handshake produces a TransportObservation.
        entries.add(MessageRouter.Entry.route(org.pragmatica.consensus.topology.TransportObservation.PeerJoined.class,
                                              eventAggregator::onPeerJoined));
        // #926: the handshake ends the announced-departure marks, but only when the FSM proves that no DEAD edge can still come for
        // the node (#3858 round 2, A4): a handshake from a node the FSM still tracks says nothing about that edge, and a mark dropped
        // before it turns a planned departure into a CRITICAL alert. It no longer resolves the node-health alert (#2061): a
        // handshake from a node the FSM still holds DEAD resolved it with nothing to re-raise it. The alert is resolved on the
        // FSM's edge into Member (MembershipAssembly), the same FSM whose DEAD edge raised it.
        entries.add(MessageRouter.Entry.route(org.pragmatica.consensus.topology.TransportObservation.PeerJoined.class,
                                              endDepartureMarksOnHandshake(alertManager, membershipFsmRef)));
        entries.add(MessageRouter.Entry.route(LeaderNotification.LeaderChange.class, eventAggregator::onLeaderChange));
        // NODE_LEFT (graceful departures) is sourced from MembershipDecision. NODE_FAILED is NO LONGER
        // sourced here (#210) — it now rides the ungated FSM DEAD edge (membershipFsm.onConfirmedDeparture
        // → eventAggregator.onConfirmedDeparture, wired above) because the quorum-gated NodeRemoved
        // decision is dropped by the projector during post-kill churn. The NodeRemoved route stays for the
        // (now no-op) decision case; NodeDecommissioned still maps to NODE_LEFT.
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeRemoved.class,
                                              eventAggregator::onMembershipDecision));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeDecommissioned.class,
                                              eventAggregator::onMembershipDecision));
        entries.add(MessageRouter.Entry.route(ClusterStateNotification.class, eventAggregator::onQuorumStateChange));
        entries.add(MessageRouter.Entry.route(ObserverResumedNotification.class, eventAggregator::onObserverResumed));
        entries.add(MessageRouter.Entry.route(ObserverResumedNotification.class,
                                              _ -> routeObserverResumedToReport(quorumLossDetectorRef)));
        entries.add(MessageRouter.Entry.route(SliceFailureEvent.AllInstancesFailed.class,
                                              eventAggregator::onSliceFailure));
        entries.add(MessageRouter.Entry.route(RollbackEvent.AutoRollbackExecuted.class, eventAggregator::onAutoRollback));
        entries.add(MessageRouter.Entry.route(SliceFailureEvent.AllInstancesFailed.class,
                                              alertManager::onAllInstancesFailed));
        entries.add(MessageRouter.Entry.route(SliceFailureEvent.AllInstancesFailureEnded.class,
                                              alertManager::onAllInstancesFailureEnded));
        entries.add(MessageRouter.Entry.route(ScalingEvent.ScaledUp.class, eventAggregator::onScaledUp));
        entries.add(MessageRouter.Entry.route(ScalingEvent.ScaledDown.class, eventAggregator::onScaledDown));
        entries.add(MessageRouter.Entry.route(ScalingEvent.ScaleCapped.class, eventAggregator::onScaleCapped));
        entries.add(MessageRouter.Entry.route(ReconciliationAdjustment.class,
                                              eventAggregator::onReconciliationAdjustment));
        entries.add(MessageRouter.Entry.route(NetworkServiceMessage.ConnectionEstablished.class,
                                              eventAggregator::onConnectionEstablished));
        entries.add(MessageRouter.Entry.route(NetworkServiceMessage.ConnectionFailed.class,
                                              eventAggregator::onConnectionFailed));
        entries.add(MessageRouter.Entry.route(NetworkServiceMessage.OfflineFramesExpired.class,
                                              eventAggregator::onOfflineFramesExpired));
        entries.add(MessageRouter.Entry.route(OperationalEvent.AccessDenied.class, eventAggregator::onAccessDenied));
        entries.add(MessageRouter.Entry.route(OperationalEvent.NodeLifecycleChanged.class,
                                              eventAggregator::onNodeLifecycleChanged));
        entries.add(MessageRouter.Entry.route(OperationalEvent.ConfigChanged.class, eventAggregator::onConfigChanged));
        entries.add(MessageRouter.Entry.route(OperationalEvent.BlueprintDeployed.class,
                                              eventAggregator::onBlueprintDeployed));
        entries.add(MessageRouter.Entry.route(OperationalEvent.StreamFailoverRefused.class,
                                              eventAggregator::onStreamFailoverRefused));
        entries.add(MessageRouter.Entry.route(OperationalEvent.StreamFailoverResolved.class,
                                              eventAggregator::onStreamFailoverResolved));
        entries.add(MessageRouter.Entry.route(OperationalEvent.StreamIsrBelowMinimum.class,
                                              eventAggregator::onStreamIsrBelowMinimum));
        entries.add(MessageRouter.Entry.route(OperationalEvent.StreamIsrRestored.class,
                                              eventAggregator::onStreamIsrRestored));
        entries.add(MessageRouter.Entry.route(OperationalEvent.StreamLineageRestarted.class,
                                              eventAggregator::onStreamLineageRestarted));
        entries.add(MessageRouter.Entry.route(OperationalEvent.StreamConfigChangeNotApplied.class,
                                              eventAggregator::onStreamConfigChangeNotApplied));
        entries.add(MessageRouter.Entry.route(OperationalEvent.ScheduledTaskOutcomeUnknown.class,
                                              eventAggregator::onScheduledTaskOutcomeUnknown));
        entries.add(MessageRouter.Entry.route(OperationalEvent.ScheduledTaskOutcomeRestored.class,
                                              eventAggregator::onScheduledTaskOutcomeRestored));
        entries.add(MessageRouter.Entry.route(OperationalEvent.RoutePrefixCollision.class,
                                              eventAggregator::onRoutePrefixCollision));
        entries.add(MessageRouter.Entry.route(OperationalEvent.RoutePrefixCollisionCleared.class,
                                              eventAggregator::onRoutePrefixCollisionCleared));
        entries.add(MessageRouter.Entry.route(OperationalEvent.ScheduledTaskFireHeld.class,
                                              eventAggregator::onScheduledTaskFireHeld));
        entries.add(MessageRouter.Entry.route(OperationalEvent.ScheduledTaskFireReleased.class,
                                              eventAggregator::onScheduledTaskFireReleased));
        entries.add(MessageRouter.Entry.route(OperationalEvent.BlueprintDeleted.class,
                                              eventAggregator::onBlueprintDeleted));
        entries.add(MessageRouter.Entry.route(OperationalEvent.DhtReplicationUnsettled.class,
                                              eventAggregator::onDhtReplicationUnsettled));
        entries.add(MessageRouter.Entry.route(OperationalEvent.DhtReplicationSettled.class,
                                              eventAggregator::onDhtReplicationSettled));
        entries.add(MessageRouter.Entry.route(OperationalEvent.DhtWriterStale.class, eventAggregator::onDhtWriterStale));
        entries.add(MessageRouter.Entry.route(OperationalEvent.DhtWriterStaleResolved.class,
                                              eventAggregator::onDhtWriterStaleResolved));
        entries.add(MessageRouter.Entry.route(InvocationMessage.InvokeRequest.class, invocationHandler::onInvokeRequest));
        entries.add(MessageRouter.Entry.route(InvocationMessage.InvokeResponse.class, sliceInvoker::onInvokeResponse));
        entries.addAll(httpForwardRouteEntries(appHttpServer, managementServerRef));
        entries.addAll(apiKeyChangeEntries(managementServerRef));
        entries.add(MessageRouter.Entry.route(KVStoreLocalIO.Request.Find.class, kvStore::find));
        // #1671: and, with no ownership record, the committed leader.
        entries.add(MessageRouter.Entry.route(KVStoreNotification.ValuePut.class, eventAggregator::onLeaderCommitted));
        entries.add(MessageRouter.Entry.route(KVStoreNotification.ValuePut.class,
                                              notification -> handleLeaderCommit(notification, leaderManager)));
        loadBalancerManager.onPresent(lbm -> {
            entries.add(MessageRouter.Entry.route(MembershipDecision.NodeJoined.class, lbm::onMembershipDecision));
            entries.add(MessageRouter.Entry.route(MembershipDecision.NodeRemoved.class, lbm::onMembershipDecision));
            entries.add(MessageRouter.Entry.route(MembershipDecision.NodeDecommissioned.class, lbm::onMembershipDecision));
        });
        deploymentWiring.registerEntries(entries);

        return entries;
    }

    @SuppressWarnings("JBCT-PAT-01")
    private static void demuxHttpForwardRequest(HttpForwardMessage.HttpForwardRequest request,
                                                AppHttpServer appHttpServer,
                                                Option<ManagementServer> managementServer) {
        // #964: switch rather than `== MANAGEMENT ? management : app`. Every pipeline test in this
        // codebase asked "is it MANAGEMENT?", so an UNKNOWN decoded from a peer running a newer
        // Pipeline would have landed on the APP pipeline by default — a forwarded request routed into
        // a server it was not addressed to. UNKNOWN goes to NEITHER, and the next Pipeline constant is
        // now a compile error here instead of another silent fall-through onto app.
        switch (request.pipeline()) {
            case MANAGEMENT -> managementServer.onPresent(ms -> ms.onHttpForwardRequest(request));
            case APP -> appHttpServer.onHttpForwardRequest(request);
            case UNKNOWN -> LoggerFactory.getLogger(AetherNode.class).warn("Dropping forwarded HTTP request {} from {}: its target pipeline was" + " written by a node running a newer Pipeline and cannot be read" + " here (#964). It is NOT routed to the app pipeline.",
                                                                           request.requestId(),
                                                                           request.sender());
        }
    }

    /// The HTTP forward messages, each demuxed by its pipeline (#964). Public only so a test can pin this wiring
    /// without booting a node: a missing entry, or a demux that drops the app pipeline, fails no other test, it only
    /// makes forwards wait out their hop timeout (#2244 F1).
    static List<MessageRouter.Entry<?>> httpForwardRouteEntries(AppHttpServer appHttpServer,
                                                                AtomicReference<Option<ManagementServer>> managementServerRef) {
        return List.of(MessageRouter.Entry.route(HttpForwardMessage.HttpForwardRequest.class,
                                                 request -> demuxHttpForwardRequest(request,
                                                                                    appHttpServer,
                                                                                    managementServerRef.get())),
                       MessageRouter.Entry.route(HttpForwardMessage.HttpForwardResponse.class,
                                                 response -> demuxHttpForwardResponse(response,
                                                                                      appHttpServer,
                                                                                      managementServerRef.get())),
                       MessageRouter.Entry.route(HttpForwardMessage.HttpForwardNotApplied.class,
                                                 notApplied -> demuxHttpForwardNotApplied(notApplied, appHttpServer)));
    }

    /// Every write and removal of an API-key record, handed to the management server that holds this node's WebSocket
    /// sessions. Package-private so a test can pin this wiring without booting a node.
    static List<MessageRouter.Entry<?>> apiKeyChangeEntries(AtomicReference<Option<ManagementServer>> managementServerRef) {
        return KVNotificationRouter.<AetherKey, AetherValue> builder(AetherKey.class)
                                   .onPut(AetherKey.ApiKeyKey.class,
                                          _ -> managementServerRef.get()
                                                                  .onPresent(ManagementServer::onApiKeyChange))
                                   .onRemove(AetherKey.ApiKeyKey.class,
                                             _ -> managementServerRef.get()
                                                                     .onPresent(ManagementServer::onApiKeyChange))
                                   .build()
                                   .asRouteEntries();
    }

    @SuppressWarnings("JBCT-PAT-01")
    private static void demuxHttpForwardResponse(HttpForwardMessage.HttpForwardResponse response,
                                                 AppHttpServer appHttpServer,
                                                 Option<ManagementServer> managementServer) {
        // #964: see demuxHttpForwardRequest — UNKNOWN must not default onto the app pipeline.
        switch (response.pipeline()) {
            case MANAGEMENT -> managementServer.onPresent(ms -> ms.onHttpForwardResponse(response));
            case APP -> appHttpServer.onHttpForwardResponse(response);
            case UNKNOWN -> LoggerFactory.getLogger(AetherNode.class).warn("Dropping forwarded HTTP response for {}: its target pipeline was" + " written by a node running a newer Pipeline and cannot be read" + " here (#964). It is NOT routed to the app pipeline.",
                                                                           response.correlationId());
        }
    }

    /// #2244 F1: only the app pipeline's receiver sends a not-applied answer; any other pipeline's is dropped, and
    /// that pending forward waits out its hop timeout as "may have been applied" (the conservative side).
    private static void demuxHttpForwardNotApplied(HttpForwardMessage.HttpForwardNotApplied notApplied,
                                                   AppHttpServer appHttpServer) {
        switch (notApplied.pipeline()) {
            case APP -> appHttpServer.onHttpForwardNotApplied(notApplied);
            case MANAGEMENT, UNKNOWN -> LoggerFactory.getLogger(AetherNode.class).warn("Dropping forward not-applied answer for {} on pipeline {}: only the app pipeline sends it",
                                                                                       notApplied.correlationId(),
                                                                                       notApplied.pipeline());
        }
    }

    private static void handleLeaderCommit(KVStoreNotification.ValuePut<?, ?> notification,
                                           LeaderManager leaderManager) {
        if (notification.cause().key() instanceof LeaderKey) {
            var value = (LeaderValue) notification.cause().value();
            // H4 fence: carry the committed viewSequence so the election baseline advances —
            // this node's next proposal is fenced strictly above the committed sequence.
            leaderManager.onLeaderCommitted(value.leader(), value.viewSequence());
        }
    }

    record ResourceProviderSetup(ResourceProviderFacade facade,
                                 Option<DynamicConfigurationProvider> dynamicProvider,
                                 Option<ConfigurationProvider> nodeComposite,
                                 Option<SpiResourceProvider> spiProvider,
                                 Option<Fn1<Promise<String>, String>> secretResolver) {}

    /// A real composite (#1927): every configured repository is consulted in order, falling through only when one answered "absent".
    private static Repository compositeRepository(List<Repository> repositories) {
        return CompositeRepository.compositeRepository(repositories);
    }

    /// A6 cold-boot convergence window: how long after THIS node's `start()` the SWIM cold-boot
    /// FAULTY-suppression stays active even after the cluster phase has flipped out of COLD_BOOT
    /// (which happens at first quorum, e.g. 3/5). Sized to cover the transport single-dialer
    /// force-dial grace (`QuicClusterNetwork.RECONCILE_BACKOFF_CAP_MS` = 60s) + one reconcile tick
    /// (~5s) + a suspect margin (~10s), so a straggler whose QUIC link forms only via the 60s
    /// force-dial is not FAULTY-evicted before it can connect on a simultaneous full-cluster restart.
    ///
    /// The anchor is the START instant, not the assembly instant (#642): the window has to cover the
    /// node's first moments of RUNNING life, which is when SWIM is converging. Anchored at assembly it
    /// could be fully expired before SWIM ever ran.
    long COLD_BOOT_CONVERGENCE_WINDOW_MS = 75_000L;

    static boolean runtimeReady(RabiaNode<KVCommand<AetherKey>> cluster) {
        return cluster.isActive() || cluster.isPassiveClientReady() || (cluster.isObserving() && !installedVoterIds(cluster).contains(cluster.self()));
    }

    static List<NodeInfo> metadataDirectory(MembershipFsm membership, Set<NodeId> peers) {
        return peers.stream()
                    .sorted()
                    .flatMap(peer -> membership.memberDescriptor(peer)
                                               .flatMap(descriptor -> descriptor.address()
                                                                                .map(address -> NodeInfo.nodeInfo(peer,
                                                                                                                  address,
                                                                                                                  Map.of(NodeInfo.LABEL_ROLE,
                                                                                                                         descriptor.role(),
                                                                                                                         NodeInfo.LABEL_SOURCE,
                                                                                                                         descriptor.source()))))
                                               .stream())
                    .toList();
    }
}
