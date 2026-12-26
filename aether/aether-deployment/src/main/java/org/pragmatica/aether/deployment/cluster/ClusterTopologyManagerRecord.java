// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.net.SocketAddress;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.config.ConsensusTierBounds;
import org.pragmatica.aether.config.cluster.ClusterBootstrapConfig;
import org.pragmatica.aether.config.cluster.CommunityPlacement;
import org.pragmatica.aether.config.cluster.NodeRole;
import org.pragmatica.aether.config.cluster.NodeUserDataRenderer;
import org.pragmatica.aether.config.cluster.PlaceholderConfigResolver;
import org.pragmatica.aether.config.cluster.ReplacementNodeConfigComposer;
import org.pragmatica.aether.config.cluster.SourceProfile;
import org.pragmatica.aether.config.cluster.SourceCloudBindings;
import org.pragmatica.aether.config.cluster.SourceType;
import org.pragmatica.aether.config.cluster.SshDeploymentConfig;
import org.pragmatica.aether.config.cluster.StoredClusterConfig;
import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager.DrainAttestRefusal;
import org.pragmatica.aether.deployment.cluster.DrainDecision.Join;
import org.pragmatica.aether.deployment.cluster.DrainDecision.Open;
import org.pragmatica.aether.deployment.cluster.DrainDecision.Refused;
import org.pragmatica.aether.environment.ClusterSecretSource;
import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.deployment.cluster.MarkRecord.Attempt;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.InstanceType;
import org.pragmatica.aether.environment.PlacementHint;
import org.pragmatica.aether.environment.ProvisionContext;
import org.pragmatica.aether.environment.ProvisionSpec;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.config.toml.TomlDocument;
import org.pragmatica.aether.slice.kvstore.AetherValue.AutoHealStateValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterPhase;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.drain.ReportedInstance;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.aether.deployment.membership.fsm.MemberDescriptor;
import org.pragmatica.aether.deployment.membership.fsm.WorkerJoinDecision;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.consensus.topology.MembershipDecision.NodeDecommissioned;
import org.pragmatica.consensus.topology.MembershipDecision.NodeJoined;
import org.pragmatica.consensus.topology.MembershipDecision.NodeRemoved;
import org.pragmatica.consensus.topology.MembershipView;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.consensus.topology.NodeState;
import org.pragmatica.lang.Contract;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.ThrowingFn0;
import org.pragmatica.lang.NullReturn;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.parse.Number;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarnings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.consensus.net.NodeInfo.LABEL_SOURCE;
import static org.pragmatica.consensus.net.NodeInfo.LABEL_ZONE;
import static org.pragmatica.lang.Unit.unit;


record ClusterTopologyManagerRecord(TopologyObserver observer,
                                    NodeLifecycleManager lifecycleManager,
                                    AutoHealConfig autoHealConfig,
                                    DeploymentMap deploymentMap,
                                    GenerationSnapshotSource snapshotSource,
                                    Supplier<Option<ClusterConfigValue>> clusterConfigReader,
                                    Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> commandApplier,
                                    Supplier<ClusterPhase> phaseSupplier,
                                    AtomicReference<NodeReconcilerState> stateRef,
                                    ActivationTenure tenure,
                                    ConcurrentHashMap<NodeId, Promise<?>> inFlightProvisions,
                                    ProvisioningBreakers breakers,
                                    AtomicLong lastProvisioningFailureMs,
                                    AtomicReference<LastProvisionFailure> lastProvisionFailureRef,
                                    AtomicLong formationAnchorMs,
                                    Supplier<Option<AutoHealStateValue>> autoHealStateReader,
                                    LongSupplier clock,
                                    DrainSink drainSink,
                                    Consumer<NodeId> drainCommandClear,
                                    Supplier<Option<TomlDocument>> resolvedLocalConfig,
                                    AtomicBoolean workerReconcileInFlight,
                                    AtomicBoolean workerReconcilePending,
                                    MembershipLiveness liveness,
                                    Set<NodeId> heldReaps,
                                    Set<NodeId> directedReaps,
                                    ConcurrentHashMap<NodeId, NodeRole> provisionedRoleIntents,
                                    ConcurrentHashMap<NodeId, RoleMismatch> roleMismatchLedger,
                                    ConcurrentHashMap<NodeId, AetherValue.NodePlacementValue> recordedPlacements,
                                    WorkerJoinWatch workerJoins,
                                    AtomicReference<Option<CommunityPlacementReconciler>> communityPlacement,
                                    AtomicReference<Supplier<List<NodeId>>> genesisVoters,
                                    AtomicReference<Function<NodeId, Option<String>>> retirementRefusal,
                                    AtomicReference<ClusterTopologyManager.OrderedDrains> orderedDrains,
                                    AtomicReference<NodeReplacementIndex> nodeReplacements,
                                    AtomicReference<HierarchyStateWriter> hierarchyWriter,
                                    ConcurrentHashMap<NodeId, DrainAttempt> pendingDrains,
                                    AtomicLong drainSeq,
                                    AtomicReference<org.pragmatica.utility.warning.OperatorWarningSink> warningSink,
                                    AtomicBoolean admissionDeferred,
                                    AtomicLong inventoryWaitCount,
                                    AtomicReference<LastProvisionFailure> inventoryWaitRef,
                                    MarkRecords marks,
                                    Set<NodeId> drainGraceChains,
                                    Set<NodeId> reuseEvidence,
                                    ConcurrentHashMap<NodeId, Long> incarnations,
                                    org.pragmatica.lang.concurrent.CancellableTask unconfirmedRecheck,
                                    AtomicReference<Supplier<Map<NodeId, AetherValue.UnconfirmedTerminationValue>>> persistedMarks,
                                    org.pragmatica.lang.concurrent.CancellableTask workerTopologyPolling,
                                    ConcurrentHashMap<NodeId, SourceName> replacementSources,
                                    AtomicLong replayRunning,
                                    AtomicLong lastSweepMs,
                                    AtomicReference<TerminationRetirement> reapRetirement,
                                    AtomicReference<TerminationRetirement> forcedClearRetirement,
                                    AtomicBoolean sourceUnresolved,
                                    ConcurrentMap<String, Set<ClusterTopologyManager.ScalingAsker>> heldScaling,
                                    AtomicReference<Supplier<Option<DrainLedger>>> drainLedgerReader,
                                    AtomicReference<Function<DrainLedgerTransitions.Input, Promise<Unit>>> drainLedgerSubmit,
                                    AtomicReference<Option<MembershipLiveness.ProcessLiveness>> processLiveness,
                                    Set<E4Key> e4Sightings,
                                    ConcurrentMap<NodeId, E4Issue> e4Issues,
                                    TimeSpan e4ReadTimeout,
                                    StoredConfigReader storedConfig) implements ClusterTopologyManager {
    private static final Logger log = LoggerFactory.getLogger(ClusterTopologyManager.class);
    private static final int MINIMUM_CLUSTER_SIZE = 3;
    private static final int MAX_CONSECUTIVE_PROVISIONING_FAILURES = 3;

    /// Names the operator command that closes a mark after the operator verified at the provider and terminated the instance by hand. Takes the node id.
    private static final String CLEAR_HINT = "; after you have verified and terminated it, clear this warning cluster-wide with: aether cluster clear-unconfirmed {} --instance <provider-instance-id|unknown>";

    private static final String NO_RETIREMENT_CHECK = "no retirement check is wired";
    /// The ledger reader seam, unset. It answers an empty ledger, which says nothing about whether a drain is open: [#attestDrain] tells the unset reader
    /// apart from a wired one by this instance, and refuses as unwired rather than answering "no open drain entry".
    private static final Supplier<Option<DrainLedger>> UNWIRED_LEDGER_READER = Option::none;
    /// E4's submit seam, unset: a submit fails loudly with this cause, never a no-op that reads as a commit (#3413 G3).
    private static final Cause NO_LEDGER_WRITER = Causes.cause("no drain ledger writer is wired");
    /// #1804: a refused reap is re-evaluated once per provisioning window, for an hour at the default window —
    /// longer than the slowest voter handoff observed (14 min) with margin, bounded so a node that never becomes
    /// retirable ends in an operator-visible WARN rather than a forever-timer.
    static final int REFUSED_REAP_RETRIES = 60;
    /// #2062: a reap that failed or could not be confirmed is retried this many times, one sixth of a provisioning window apart (ten seconds
    /// at the default window, about two minutes in all), before an operator event names the node.
    static final int FAILED_REAP_RETRIES = 12;
    /// "No sweep is running": no activation epoch holds it.
    private static final long NOT_RUN = -1L;

    static ClusterTopologyManagerRecord clusterTopologyManagerRecord(TopologyObserver observer,
                                                                     NodeLifecycleManager lifecycleManager,
                                                                     AutoHealConfig config,
                                                                     DeploymentMap deploymentMap,
                                                                     GenerationSnapshotSource snapshotSource,
                                                                     Supplier<Option<ClusterConfigValue>> clusterConfigReader,
                                                                     Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> commandApplier,
                                                                     Supplier<ClusterPhase> phaseSupplier,
                                                                     LongSupplier clock) {
        return clusterTopologyManagerRecord(observer,
                                            lifecycleManager,
                                            config,
                                            deploymentMap,
                                            snapshotSource,
                                            clusterConfigReader,
                                            commandApplier,
                                            phaseSupplier,
                                            clock,
                                            DrainSink.synchronous(_ -> {},
                                                                  _ -> {}),
                                            _ -> {},
                                            Option::none,
                                            MembershipLiveness.UNWIRED);
    }

    /// Membership v2 / B5b — production factory wiring the leader's DRAIN command channel.
    /// `drainSink` enqueues the target into the `DrainCommandRegistry` and routes the drain through the FSM (so the leader's
    /// outbound ping carries the target in its global `drainNodes` set and the target self-drains via its
    /// `DrainProcedure`); `drainCommandClear` removes the target when the grace-terminate
    /// backstop fires, whether or not it reaps (#1050).
    ///
    /// #685 review round 1 NOTE 4 — `autoHealStateReader` (#685) is a REQUIRED trailing parameter,
    /// not defaulted: a production wiring site that omitted it would silently get permanently-enabled
    /// auto-heal with no compile error (a fail-open that reads as correct). The overload above (the
    /// only caller with no plausible production use — it also lacks drain-command wiring) passes
    /// `Option::none` explicitly at its own call site instead of hiding the default in here.
    static ClusterTopologyManagerRecord clusterTopologyManagerRecord(TopologyObserver observer,
                                                                     NodeLifecycleManager lifecycleManager,
                                                                     AutoHealConfig config,
                                                                     DeploymentMap deploymentMap,
                                                                     GenerationSnapshotSource snapshotSource,
                                                                     Supplier<Option<ClusterConfigValue>> clusterConfigReader,
                                                                     Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> commandApplier,
                                                                     Supplier<ClusterPhase> phaseSupplier,
                                                                     LongSupplier clock,
                                                                     DrainSink drainSink,
                                                                     Consumer<NodeId> drainCommandClear,
                                                                     Supplier<Option<AutoHealStateValue>> autoHealStateReader,
                                                                     MembershipLiveness liveness) {
        return clusterTopologyManagerRecord(observer,
                                            lifecycleManager,
                                            config,
                                            deploymentMap,
                                            snapshotSource,
                                            clusterConfigReader,
                                            commandApplier,
                                            phaseSupplier,
                                            clock,
                                            drainSink,
                                            drainCommandClear,
                                            Option::none,
                                            autoHealStateReader,
                                            liveness);
    }

    /// Canonical factory. `autoHealStateReader` (#685) is the durable KV read backing
    /// [ClusterTopologyManager#isAutoHealEnabled]. Only the legacy/test-only 9-param overload above
    /// defaults it (to `Option::none`, absent key = enabled, explicitly at its own call site); every
    /// other overload — including `AetherNode`'s production wiring, a direct
    /// `KVStore.getTyped(AutoHealStateKey.SINGLETON, AutoHealStateValue.class)` lookup — requires it.
    static ClusterTopologyManagerRecord clusterTopologyManagerRecord(TopologyObserver observer,
                                                                     NodeLifecycleManager lifecycleManager,
                                                                     AutoHealConfig config,
                                                                     DeploymentMap deploymentMap,
                                                                     GenerationSnapshotSource snapshotSource,
                                                                     Supplier<Option<ClusterConfigValue>> clusterConfigReader,
                                                                     Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> commandApplier,
                                                                     Supplier<ClusterPhase> phaseSupplier,
                                                                     LongSupplier clock,
                                                                     DrainSink drainSink,
                                                                     Consumer<NodeId> drainCommandClear,
                                                                     Supplier<Option<TomlDocument>> resolvedLocalConfig,
                                                                     Supplier<Option<AutoHealStateValue>> autoHealStateReader,
                                                                     MembershipLiveness liveness) {
        return clusterTopologyManagerRecord(observer,
                                            lifecycleManager,
                                            config,
                                            deploymentMap,
                                            snapshotSource,
                                            clusterConfigReader,
                                            commandApplier,
                                            phaseSupplier,
                                            clock,
                                            drainSink,
                                            drainCommandClear,
                                            resolvedLocalConfig,
                                            autoHealStateReader,
                                            liveness,
                                            ActivationTenure.activationTenure());
    }

    /// The canonical factory with the tenure supplied: the seam a test reaches the tenure's read point through (its [ActivationTenure.TenureCell]),
    /// so that a tenure change can be driven between two reads of one decision (#3413). Production passes [ActivationTenure#activationTenure()].
    static ClusterTopologyManagerRecord clusterTopologyManagerRecord(TopologyObserver observer,
                                                                     NodeLifecycleManager lifecycleManager,
                                                                     AutoHealConfig config,
                                                                     DeploymentMap deploymentMap,
                                                                     GenerationSnapshotSource snapshotSource,
                                                                     Supplier<Option<ClusterConfigValue>> clusterConfigReader,
                                                                     Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> commandApplier,
                                                                     Supplier<ClusterPhase> phaseSupplier,
                                                                     LongSupplier clock,
                                                                     DrainSink drainSink,
                                                                     Consumer<NodeId> drainCommandClear,
                                                                     Supplier<Option<TomlDocument>> resolvedLocalConfig,
                                                                     Supplier<Option<AutoHealStateValue>> autoHealStateReader,
                                                                     MembershipLiveness liveness,
                                                                     ActivationTenure tenure) {
        return clusterTopologyManagerRecord(observer,
                                            lifecycleManager,
                                            config,
                                            deploymentMap,
                                            snapshotSource,
                                            clusterConfigReader,
                                            commandApplier,
                                            phaseSupplier,
                                            clock,
                                            drainSink,
                                            drainCommandClear,
                                            resolvedLocalConfig,
                                            autoHealStateReader,
                                            liveness,
                                            tenure,
                                            DEFAULT_E4_READ_TIMEOUT);
    }

    /// The canonical factory with the E4 by-id read bound supplied, so that a test need not wait out [#DEFAULT_E4_READ_TIMEOUT]. Production never calls it
    /// directly: every other factory passes the default.
    static ClusterTopologyManagerRecord clusterTopologyManagerRecord(TopologyObserver observer,
                                                                     NodeLifecycleManager lifecycleManager,
                                                                     AutoHealConfig config,
                                                                     DeploymentMap deploymentMap,
                                                                     GenerationSnapshotSource snapshotSource,
                                                                     Supplier<Option<ClusterConfigValue>> clusterConfigReader,
                                                                     Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> commandApplier,
                                                                     Supplier<ClusterPhase> phaseSupplier,
                                                                     LongSupplier clock,
                                                                     DrainSink drainSink,
                                                                     Consumer<NodeId> drainCommandClear,
                                                                     Supplier<Option<TomlDocument>> resolvedLocalConfig,
                                                                     Supplier<Option<AutoHealStateValue>> autoHealStateReader,
                                                                     MembershipLiveness liveness,
                                                                     ActivationTenure tenure,
                                                                     TimeSpan e4ReadTimeout) {
        return new ClusterTopologyManagerRecord(observer,
                                                lifecycleManager,
                                                config,
                                                deploymentMap,
                                                snapshotSource,
                                                clusterConfigReader,
                                                commandApplier,
                                                phaseSupplier,
                                                new AtomicReference<>(new NodeReconcilerState.Inactive("not yet activated")),
                                                tenure,
                                                new ConcurrentHashMap<>(),
                                                new ProvisioningBreakers(),
                                                new AtomicLong(0L),
                                                new AtomicReference<>(),
                                                new AtomicLong(clock.getAsLong()),
                                                Option.option(autoHealStateReader).or((Supplier<Option<AutoHealStateValue>>) Option::none),
                                                clock,
                                                Option.option(drainSink).or(() -> DrainSink.synchronous(_ -> {},
                                                                                                        _ -> {})),
                                                Option.option(drainCommandClear).or(_ -> {}),
                                                Option.option(resolvedLocalConfig).or((Supplier<Option<TomlDocument>>) Option::none),
                                                new AtomicBoolean(false),
                                                new AtomicBoolean(false),
                                                liveness,
                                                ConcurrentHashMap.newKeySet(),
                                                ConcurrentHashMap.newKeySet(),
                                                new ConcurrentHashMap<>(),
                                                new ConcurrentHashMap<>(),
                                                new ConcurrentHashMap<>(),
                                                WorkerJoinWatch.workerJoinWatch(),
                                                new AtomicReference<>(Option.none()),
                                                new AtomicReference<>(List::of),
                                                new AtomicReference<>(_ -> Option.some(NO_RETIREMENT_CHECK)),
                                                new AtomicReference<>(ClusterTopologyManager.OrderedDrains.NONE),
                                                new AtomicReference<>(NodeReplacementIndex.nodeReplacementIndex()),
                                                new AtomicReference<>(HierarchyStateWriter.unavailable()),
                                                new ConcurrentHashMap<>(),
                                                new AtomicLong(0L),
                                                new AtomicReference<>(org.pragmatica.utility.warning.OperatorWarningSink.logOnly()),
                                                new AtomicBoolean(false),
                                                new AtomicLong(0L),
                                                new AtomicReference<>(),
                                                MarkRecords.markRecords(),
                                                ConcurrentHashMap.newKeySet(),
                                                ConcurrentHashMap.newKeySet(),
                                                new ConcurrentHashMap<>(),
                                                org.pragmatica.lang.concurrent.CancellableTask.cancellableTask(),
                                                new AtomicReference<>(Map::of),
                                                org.pragmatica.lang.concurrent.CancellableTask.cancellableTask(),
                                                new ConcurrentHashMap<>(),
                                                new AtomicLong(NOT_RUN),
                                                new AtomicLong(0L),
                                                new AtomicReference<>(TerminationRetirement.NONE),
                                                new AtomicReference<>(TerminationRetirement.NONE),
                                                new AtomicBoolean(false),
                                                new ConcurrentHashMap<>(),
                                                new AtomicReference<>(UNWIRED_LEDGER_READER),
                                                new AtomicReference<>(_ -> NO_LEDGER_WRITER.promise()),
                                                new AtomicReference<>(Option.none()),
                                                ConcurrentHashMap.newKeySet(),
                                                new ConcurrentHashMap<>(),
                                                e4ReadTimeout,
                                                StoredConfigReader.storedConfigReader());
    }

    @Override
    public Map<NodeId, AetherValue.UnconfirmedTerminationValue> unconfirmedMarks() {
        return persistedMarks.get()
                             .get();
    }

    @Override
    public Unit setUnconfirmedMarks(Supplier<Map<NodeId, AetherValue.UnconfirmedTerminationValue>> reader) {
        persistedMarks.set(reader);

        return unit();
    }

    @Override
    public org.pragmatica.utility.warning.OperatorWarningSink operatorWarningSink() {
        return warningSink.get();
    }

    @Override
    public Unit setTerminationRetirements(TerminationRetirement onConfirmedReap, TerminationRetirement onForcedClear) {
        reapRetirement.set(onConfirmedReap);
        forcedClearRetirement.set(onForcedClear);

        return unit();
    }

    @Override
    public Unit setOperatorWarningSink(org.pragmatica.utility.warning.OperatorWarningSink sink) {
        warningSink.set(sink);
        lifecycleManager.setOperatorWarningSink(sink);

        return unit();
    }

    @Override
    public Unit setOperatorWarningLog(OperatorWarningLog eventLog) {
        storedConfig.closeWarningsIn(eventLog);

        return unit();
    }

    @Override
    public Unit setHierarchyStateWriter(HierarchyStateWriter writer) {
        hierarchyWriter.set(writer.whileActive(() -> tenure.current() != 0));

        return unit();
    }

    @Override
    public org.pragmatica.lang.Unit setGenesisVoters(Supplier<List<NodeId>> supplier) {
        genesisVoters.set(supplier);

        return org.pragmatica.lang.Unit.unit();
    }

    @Override
    public org.pragmatica.lang.Unit setRetirementRefusal(Function<NodeId, Option<String>> refusal) {
        retirementRefusal.set(refusal);

        return org.pragmatica.lang.Unit.unit();
    }

    @Override
    public Unit setOrderedDrains(ClusterTopologyManager.OrderedDrains drains) {
        orderedDrains.set(drains);

        return lifecycleManager.setOrderedDrains(drains);
    }

    @Override
    public Unit setDrainLedgerReader(Supplier<Option<DrainLedger>> reader) {
        drainLedgerReader.set(reader);

        return unit();
    }

    @Override
    public Unit setDrainLedgerSubmit(Function<DrainLedgerTransitions.Input, Promise<Unit>> submit) {
        drainLedgerSubmit.set(submit);

        return unit();
    }

    @Override
    public Unit setProcessLiveness(MembershipLiveness.ProcessLiveness processLiveness) {
        this.processLiveness.set(Option.some(processLiveness));

        return unit();
    }

    @Override
    public org.pragmatica.lang.Unit setNodeReplacements(NodeReplacementIndex index) {
        nodeReplacements.set(index);

        return org.pragmatica.lang.Unit.unit();
    }

    private long nowMs() {
        return clock.getAsLong();
    }

    private Instant nowInstant() {
        return Instant.ofEpochMilli(nowMs());
    }

    @Override
    public NodeReconcilerState reconcilerState() {
        return stateRef.get();
    }

    @Override
    public Promise<Unit> setDesiredCount(SourceName sourceName, NodeRole role, int count) {
        if (count < 0) {
            return Causes.cause("Source role count cannot be negative").promise();
        }

        return role == NodeRole.WORKER
               ? usesExplicitCommunities().async()
                                        .flatMap(explicit -> setWorkerCount(explicit, sourceName, count))
               : applyCount(sourceName, role, count);
    }

    private Promise<Unit> setWorkerCount(boolean explicitCommunities, SourceName sourceName, int count) {
        return explicitCommunities
               ? Causes.cause("Explicit communities own worker capacity; change community.target_size").promise()
               : applyCount(sourceName, NodeRole.WORKER, count);
    }

    private Promise<Unit> applyCount(SourceName sourceName, NodeRole role, int count) {
        if (role == NodeRole.CORE) {
            var aggregate = clusterConfigReader.get()
                                               .map(current -> current.coreCount() - current.desiredCountFor(sourceName.value(),
                                                                                                             role.value()) + count);

            if (aggregate.filter(total -> total >= MINIMUM_CLUSTER_SIZE
                                          && total <= ConsensusTierBounds.MAXIMUM_CORE_NODES
                                          && total % 2 == 1)
                         .isEmpty()) {
                return Causes.cause("Resulting aggregate core count must be odd and between 3 and 11").promise();
            }
        }

        resetProvisioningCircuit(sourceName, "setDesiredCount " + sourceName + "/" + role.value() + "=" + count);

        return applyDesiredCount(clusterConfigReader,
                                 hierarchyWriter.get(),
                                 sourceName.value(),
                                 role.value(),
                                 count,
                                 DESIRED_COUNT_CAS_ATTEMPTS);
    }

    static final int DESIRED_COUNT_CAS_ATTEMPTS = 3;
    /// Attempts a leader-side management write makes against a transient fence CONFLICT before it surfaces (#2944).
    static final int FENCE_CONFLICT_ATTEMPTS = 5;
    /// The pause before retry N is N times this many milliseconds.
    static final long FENCE_CONFLICT_BACKOFF_STEP_MILLIS = 50L;

    /// Each retry re-reads desired intent and commits against that exact value and leader.
    static Promise<Unit> applyDesiredCount(Supplier<Option<ClusterConfigValue>> reader,
                                           HierarchyStateWriter writer,
                                           String sourceName,
                                           String role,
                                           int count,
                                           int attemptsLeft) {
        return reader.get()
                     .fold(() -> Causes.cause("Cluster config must exist before scaling").promise(),
                           current -> {
                               var updated = current.withDesiredCount(sourceName, role, count);

                               if (count < 0 || role.equals(NodeRole.CORE.value()) && (updated.coreCount() < MINIMUM_CLUSTER_SIZE || updated.coreCount() > ConsensusTierBounds.MAXIMUM_CORE_NODES || updated.coreCount() % 2 == 0)) {
                                   return Causes.cause("Resulting aggregate core count must be odd and between 3 and 11; source counts cannot be negative").promise();
                               }
                               // #1564 (B1): a core scale changes the desired core count, which bounds the
                               // cluster-events confirmation factor; an inadmissible result is refused, typed.
                               var admissible = ClusterReplication.admissible(updated);

                               if (admissible.isFailure()) {
                                   return admissible.async()
                                                    .mapToUnit();
                               }

                               return writer.put(ClusterConfigKey.CURRENT,
                                                 Option.some(current),
                                                 updated)
                                            .fold(result -> result.fold(cause -> cause == HierarchyStateWriter.Refusal.CONFLICT && attemptsLeft > 1
                                                                                 ? afterFenceBackoff(DESIRED_COUNT_CAS_ATTEMPTS - attemptsLeft + 1).flatMap(_ -> applyDesiredCount(reader,
                                                                                                                                                                                   writer,
                                                                                                                                                                                   sourceName,
                                                                                                                                                                                   role,
                                                                                                                                                                                   count,
                                                                                                                                                                                   attemptsLeft - 1))
                                                                                 : cause.promise(),
                                                                        _ -> Promise.unitPromise()));
                           });
    }

    @Override
    public int desiredSize() {
        return snapshotDesiredCoreSize();
    }

    @Override
    public int configuredSize() {
        return snapshotDesiredCoreSize();
    }

    private int snapshotDesiredCoreSize() {
        return snapshotSource.currentMembershipView()
                             .map(MembershipView::desiredCoreSize)
                             .or(0);
    }

    // ---------------------------------------------------------------------------------------
    // Slot-occupancy model retired (CTM v2): the internal slot-reconcile loop is OFF. CTM is now
    // a pure actuator driven by the LeaderReconciler (spec §7). The ProvisioningSlotKey/
    // ProvisioningSlotValue KV types remain alive (deleted in a later phase).
    // ---------------------------------------------------------------------------------------
    /// The source a joined node belongs to: the one its replacement was provisioned in, else the one committed for it. Empty when neither is
    /// known, and then the join closes every breaker (it is evidence that provisioning works somewhere, and a stale open breaker costs more
    /// than a spurious close).
    private Option<SourceName> joinedSource(NodeId nodeId) {
        return Option.option(replacementSources.get(nodeId)).orElse(() -> lifecycleManager.committedSourceOf(nodeId));
    }

    @Contract
    @Override
    public void onNodeReady(NodeId nodeId) {
        joinedSource(nodeId).onPresent(source -> resetProvisioningCircuit(source, "node " + nodeId + " became present"))
                    .onEmpty(() -> resetProvisioningCircuit("node " + nodeId + " became present"));
    }

    @Contract
    @Override
    public void onClusterConfigChanged() {
        if (tenure.current() == 0) {
            return;
        }

        log.debug("CTM: ClusterConfigKey changed");
    }

    @Contract
    @Override
    public void onMembershipDecision(MembershipDecision decision) {
        var e = tenure.current();

        if (e == 0) {
            return;
        }

        switch (decision) {
            case NodeJoined joined -> handleNodeJoined(joined);
            case NodeRemoved removed -> handleNodeRemoved(removed, e);
            case NodeDecommissioned decommissioned -> handleNodeDecommissioned(decommissioned, e);
            case MembershipDecision.NodeJoining _, MembershipDecision.NodeDraining _, MembershipDecision.NodeFailedDrain _, MembershipDecision.NodeShuttingDown _ -> {}
        }
    }

    /// #1050 (S1) — SWIM FAULTY is the death evidence that re-arms a PARKED reap of the same node — one
    /// [#reapUnlessLive] abandoned, or one the activation replay parked ([#unprotectedOrParked]) — and nothing
    /// else: a node with no parked reap is not touched here (its departure goes through `NodeRemoved`, its
    /// death-after-grace through the activation replay). The re-armed reap is still evidence-gated — a node that
    /// somehow shows life again is deferred, never terminated. Only the FAULTY edge re-arms: SWIM's UNKNOWN edge
    /// (a suspicion window that expired WITHOUT co-confirmation — a transport hint or enough accusers) reads
    /// not-alive to [MembershipLiveness#live] but is not positive death evidence (72e179cfe), so a parked reap
    /// stays parked through it; a chain still running at that edge terminates on its own next re-check.
    @Contract
    @Override
    public void onSwimFaulty(NodeId nodeId) {
        var e = tenure.current();

        if (e == 0) {
            return;
        }

        marks.takeParked(nodeId, e).onPresent(carried -> rearmParkedReap(nodeId, e, carried));
    }

    @Contract
    private void rearmParkedReap(NodeId nodeId, long epoch, Attempt carried) {
        log.info("CTM: SWIM reported {} FAULTY — re-arming the abandoned reap", nodeId);
        reapUnlessLive(nodeId, epoch, carried, REAP_LIVENESS_RECHECKS);
    }

    @Contract
    @Override
    public void onClusterPhaseChanged(ClusterPhase newPhase) {
        if (newPhase == ClusterPhase.NORMAL) {
            cancelInFlightProvisions("phase transition to NORMAL — restart stability window");
            resetProvisioningCircuit("phase transition to NORMAL");
            log.info("CTM: cluster phase transitioned to NORMAL");

            return;
        }

        cancelInFlightProvisions("phase transition to " + newPhase + " — auto-heal suspended");
        log.info("CTM: cluster phase transitioned to {}", newPhase);
    }

    /// A confirmed CORE join is provisioning-success evidence — symmetric to how a confirmed
    /// departure ([#handleNodeRemoved]) actuates the reap. `NodeJoined` is emitted by the
    /// `MembershipDeltaProjector` (the SOLE `MembershipDecision` emitter) exactly once per a
    /// member's FIRST promotion into MEMBER (FSM `everJoined` pairing), core-role only,
    /// quorum-gated, and idempotent — never on SUSPECT, a flap recovery, or transient churn. So
    /// resetting the #148 provisioning circuit breaker here cannot be tripped by non-join noise:
    /// a genuine replacement reaching live membership clears the consecutive-failure count and the
    /// backoff window, un-stalling auto-heal after a rapid multi-node loss (which the
    /// single-node-heal case never trips). Repeated resets on repeated real joins are harmless —
    /// [#onNodeReady]/[#resetProvisioningCircuit] are idempotent. Leader-owned: the tenure capture
    /// in [#onMembershipDecision] already gates this to the active (leader) CTM.
    @Contract
    private void handleNodeJoined(NodeJoined joined) {
        log.info("CTM: Node {} joined", joined.nodeId());
        // A rejoin under the same id ends the parked episode: the new incarnation's death, if it comes, arrives
        // as its own `NodeRemoved` (verify-1057-r3 NIT-1 — a stale park would run a second chain beside it). The park goes with the mark record
        // ([#forgetIncarnation]), and a chain of the earlier incarnation cannot park again: its attempt is gone.
        closeHeldAsRejoined(joined.nodeId());
        forgetIncarnation(joined.nodeId());
        // #689: `NodeJoined` is the CORE channel and carries no role — read the role the FSM classified
        // this join by (`MembershipFsm.memberDescriptor`), never the observer's frozen first sighting.
        checkAdvertisedRole(joined.nodeId(),
                            liveness.advertisedRole().apply(joined.nodeId()),
                            "NodeJoined");
        onNodeReady(joined.nodeId());
    }

    /// #689 — the non-core join channel (#728), routed here in addition to the deployment manager so
    /// a core-intended replacement that booted labelled `worker` is compared as well; such a node
    /// never appears in `MembershipDecision`. The decision carries the role the projector classified
    /// by. Leader-gated like every other decision receiver.
    @Contract
    @Override
    public void onWorkerJoin(WorkerJoinDecision decision) {
        if (tenure.current() == 0) {
            return;
        }

        forgetIncarnation(decision.nodeId());
        checkAdvertisedRole(decision.nodeId(),
                            Option.some(decision.role()),
                            "WorkerJoinDecision");
    }

    @Override
    public List<RoleMismatch> roleMismatches() {
        return List.copyOf(roleMismatchLedger.values());
    }

    /// #689 — compares the role this leader PROVISIONED `nodeId` with against the role the node
    /// ADVERTISES, on EVERY join observation of that id: the intent is retained, not consumed, so an
    /// in-place restart of a mislabelled node (crash, OOM, operator restart — same id, since a
    /// replacement boots from a rendered config carrying `context.nodeId()`) is re-compared and
    /// re-reported, and a rejoin that now carries the right label clears the entry (verify-1120
    /// BLOCKING-1). The intent lives until [#handleNodeDecommissioned] forgets the id. No intent on
    /// record — a bootstrap node, a node provisioned by an earlier leader, an operator's hand-started
    /// node — is not a mismatch: absence of intent is silence by design, not a finding. No advertised
    /// role at all (the FSM does not track the id — unreachable behind a decision the FSM itself
    /// emitted, reachable for an unwired host) is not compared either: a fabricated blank would be a
    /// fabricated finding.
    ///
    /// The classification is deliberately NOT touched. `MemberDescriptor.isCoreRole` counts a blank
    /// or unknown label as core, and that is the right failure direction for the core tier (acting
    /// on an unresolved view is the dangerous one); making blank mean worker would trade this
    /// silent non-fence for a spurious fence on any node whose label is merely late. What was
    /// missing is the signal: an intended worker that boots unlabelled joins the core set and every
    /// community-tier mechanism gated on "positively not a core" — the #590 core-absence fence
    /// first among them — is suppressed on it with nothing anywhere saying why. `classifiedAs` is
    /// derived from that same predicate, so the ledger says what membership actually made of the label.
    @Contract
    private void checkAdvertisedRole(NodeId nodeId, Option<String> advertisedRole, String channel) {
        var intended = Option.option(provisionedRoleIntents.get(nodeId));

        if (intended.isEmpty()) {
            log.debug("CTM: node {} observed on {} — no provisioning intent on record, role not compared",
                      nodeId.id(),
                      channel);

            return;
        }

        if (advertisedRole.isEmpty()) {
            log.debug("CTM: node {} observed on {} — no advertised role known to membership, role not compared",
                      nodeId.id(),
                      channel);

            return;
        }

        compareRole(nodeId, intended.unwrap(), advertisedRole.unwrap());
    }

    @Contract
    private void compareRole(NodeId nodeId, NodeRole intended, String advertisedRole) {
        if (intended.value().equals(advertisedRole)) {
            clearRoleMismatch(nodeId, advertisedRole);

            return;
        }

        recordRoleMismatch(nodeId, intended, advertisedRole);
    }

    @Contract
    private void clearRoleMismatch(NodeId nodeId, String advertisedRole) {
        Option.option(roleMismatchLedger.remove(nodeId)).onPresent(cleared -> log.info("CTM: node {} now advertises role '{}' matching its provisioning intent — "
                                                                                      + "role mismatch cleared (was advertised '{}')",
                                                                                       nodeId.id(),
                                                                                       advertisedRole,
                                                                                       cleared.advertisedRole()));
    }

    @Contract
    private void recordRoleMismatch(NodeId nodeId, NodeRole intended, String advertisedRole) {
        var classifiedAs = NodeRole.nodeRole(advertisedRole.toLowerCase(java.util.Locale.ROOT))
                                   .map(NodeRole::name)
                                   .or("UNKNOWN");
        var mismatch = new RoleMismatch(nodeId, intended.value(), advertisedRole, classifiedAs);

        roleMismatchLedger.put(nodeId, mismatch);
        log.warn("CTM: node {} was provisioned with intended role '{}' but joined with advertised role '{}'{} and is "
                + "classified as {} — its role label never arrived or is wrong (AETHER_ROLE / aether-role label). "
                + "Unknown roles are ineligible for admission; a known role is immutable for the node identity. "
                + "Correct the provisioning identity and role before relaunching the node. "
                + "Visible at GET /api/v1/cluster/topology/role-mismatches (aether cluster topology role-mismatches).",
                 nodeId.id(),
                 intended.value(),
                 advertisedRole,
                 advertisedRole.isEmpty()
                 ? " (absent)"
                 : "",
                 classifiedAs);
    }

    /// #689 (verify-1120 SF-2) — a deposed CTM drops every decision at its tenure gate, so a node that
    /// restarted with the right label (or without it) while this node was not leading was never
    /// re-compared. Re-derive on activation from what membership holds NOW for every retained intent
    /// whose node the FSM still tracks: a still-mismatched node is re-reported (the WARN re-fires on this
    /// activation), a now-agreeing one is cleared. An untracked id keeps whatever the ledger held — its
    /// departure, not this activation, is the event that owns it.
    @Contract
    private void rederiveRoleMismatches() {
        var tracked = liveness.trackedMembers().get();

        provisionedRoleIntents.keySet()
                              .stream()
                              .filter(tracked::contains)
                              .forEach(nodeId -> checkAdvertisedRole(nodeId,
                                                                     liveness.advertisedRole().apply(nodeId),
                                                                     "activation replay"));
    }

    /// #166 — on confirmed membership-view removal the leader actively reaps the departed node's
    /// container/instance. `NodeRemoved` is emitted only on co-confirmed death (`swimFaulty ∧
    /// livenessGone`) or graceful departure — never on a transient SWIM flap (which stays SUSPECT),
    /// so the reap is safe. `terminateNode` is idempotent: a no-op on an already-exited node, and
    /// the authoritative kill for a phantom whose container is restart-looping at an unreachable
    /// address (e.g. `localhost:6000`) and would otherwise re-appear HEALTHY in SWIM. Without this
    /// reap the phantom self-evicts only by SWIM's `suspectTimeout × 3` residency clock — and not at
    /// all if its container keeps re-registering — leaving `coreCount > coreMax`. Pruning is
    /// leader-owned: the tenure capture in `onMembershipDecision` already gates this to the
    /// active (leader) CTM, satisfying the single-writer rule.
    @Contract
    private void handleNodeRemoved(NodeRemoved removed, long e) {
        log.info("CTM: Node {} removed — reaping container to prevent phantom resurrection", removed.nodeId());
        // #689: intent and ledger entry deliberately survive removal — a restart in place rejoins under the
        // SAME id and is re-compared by `handleNodeJoined`; only decommissioning forgets the id.
        reapDepartedNode(removed.nodeId(), e);
    }

    /// #166 — a decommissioned node is permanently leaving; reap its container for the same
    /// phantom-prevention reason as [#handleNodeRemoved].
    @Contract
    private void handleNodeDecommissioned(NodeDecommissioned decommissioned, long e) {
        log.warn("CTM: Node {} decommissioned — reaping container", decommissioned.nodeId());
        // #689: decommissioning is the CTM's own forget point for a provisioned id — the node is retired for
        // good, so its provisioning intent and any mismatch entry go with it.
        provisionedRoleIntents.remove(decommissioned.nodeId());
        recordedPlacements.remove(decommissioned.nodeId());
        incarnations.remove(decommissioned.nodeId());
        marks.decommissioned(decommissioned.nodeId(), e);
        forgetAdmission(decommissioned.nodeId());
        roleMismatchLedger.remove(decommissioned.nodeId());
        reapDepartedNode(decommissioned.nodeId(), e);
    }

    /// Idempotent best-effort container reap for a departed node, re-checked against independent evidence of
    /// life first (#1062, [#reapUnlessLive]): a false DEAD verdict on a node the leader's transport still
    /// reaches defers instead of destroying it. The `NodeLifecycleManager` routes through the active
    /// `ComputeProvider`; when no provider is configured (non-cloud / test) the terminate resolves as an
    /// unsupported-operation failure that is logged and swallowed — the failure channel is owned here, never
    /// propagated, so this stays a pure notification side effect of the membership-decision handler.
    @Contract
    private void reapDepartedNode(NodeId departedNodeId, long e) {
        reapUnlessLive(departedNodeId, e, asked(departedNodeId, e), REAP_LIVENESS_RECHECKS);
    }

    /// Close every source's breaker (a change of circumstance that is not tied to one source: new activation, phase NORMAL, an operator
    /// reset without a source).
    @Contract
    private void resetProvisioningCircuit(String reason) {
        clearProvisioningWaits();
        logCircuitReset(reason, breakers.resetAll());
    }

    /// Close one source's breaker; the others keep their count and window (spec §8.3).
    @Contract
    private void resetProvisioningCircuit(SourceName source, String reason) {
        clearProvisioningWaits();
        logCircuitReset(reason + " [" + source.value() + "]",
                        breakers.reset(source.value()));
    }

    @Contract
    private void clearProvisioningWaits() {
        // A reset is a change of circumstance (node joined, phase NORMAL, desired count changed, new activation): a wait recorded before it
        // is not known to still exist, and a status must not report one that no longer does.
        inventoryWaitRef.set(null);
        lifecycleManager.resetProvisionerState(resolveClusterName());
    }

    @Contract
    private void logCircuitReset(String reason, int prior) {
        if (prior > 0) {
            log.info("CTM: provisioning circuit breaker reset ({}); cleared {} prior failure(s)", reason, prior);
        }
    }

    /// The aggregate of the per-source breakers, for readers that want one answer: the worst count, the latest window, tripped when any
    /// source is. [#circuitBreakerStates] is the per-source truth.
    @Override
    public CircuitBreakerState circuitBreakerState() {
        var all = breakers.snapshot().values();

        return new CircuitBreakerState(all.stream().mapToInt(ProvisioningBreakers.Breaker::failures).max().orElse(0),
                                       MAX_CONSECUTIVE_PROVISIONING_FAILURES,
                                       all.stream()
                                          .mapToLong(ProvisioningBreakers.Breaker::nextAllowedMs)
                                          .max()
                                          .orElse(0L),
                                       all.stream().anyMatch(b -> b.isTripped(MAX_CONSECUTIVE_PROVISIONING_FAILURES)));
    }

    @Override
    public Map<String, CircuitBreakerState> circuitBreakerStates() {
        var states = new TreeMap<String, CircuitBreakerState>();

        breakers.snapshot().forEach((source, breaker) -> states.put(source, breakerState(breaker)));

        return states;
    }

    private static CircuitBreakerState breakerState(ProvisioningBreakers.Breaker breaker) {
        return new CircuitBreakerState(breaker.failures(),
                                       MAX_CONSECUTIVE_PROVISIONING_FAILURES,
                                       breaker.nextAllowedMs(),
                                       breaker.isTripped(MAX_CONSECUTIVE_PROVISIONING_FAILURES));
    }

    @Override
    public Option<LastProvisionFailure> lastProvisionFailure() {
        return Option.option(lastProvisionFailureRef.get());
    }

    @Override
    public int resetCircuitBreaker(String reason) {
        return resetCircuitBreaker(reason, Option.none());
    }

    @Override
    public int resetCircuitBreaker(String reason, Option<SourceName> source) {
        var prev = source.map(named -> breakers.of(named.value())
                                               .failures())
                         .or(() -> breakers.snapshot()
                                           .values()
                                           .stream()
                                           .mapToInt(ProvisioningBreakers.Breaker::failures)
                                           .sum());

        source.onPresent(named -> resetProvisioningCircuit(named, "operator: " + reason))
              .onEmpty(() -> resetProvisioningCircuit("operator: " + reason));

        return prev;
    }

    /// #685 — durable read-through. Absent key (fresh/empty KV, pre-#685 clusters) means enabled:
    /// the operator has never disabled auto-heal, so the pre-#685 default holds. A read reflects the
    /// log applied LOCALLY; the disable becomes visible on a node when that node applies the
    /// committed Put — bounded by consensus latency, not zero; a node behind on apply answers the
    /// previous value until then.
    @Override
    public Result<Boolean> nodeIsCloudBacked(NodeRole role, String sourceName) {
        return exactConfig(clusterConfigReader.get()).map(stored -> stored.filter(config -> sourceIsCloud(config,
                                                                                                          role,
                                                                                                          sourceName))
                                                                          .isPresent());
    }

    private static boolean sourceIsCloud(ClusterBootstrapConfig config, NodeRole role, String sourceName) {
        var named = Option.option(config.sources().get(sourceName));

        return named.isPresent()
               ? named.unwrap()
                      .type() == SourceType.CLOUD
               : cloudSourceFor(config, role).isPresent();
    }

    @Override
    public Result<Boolean> declaresSource(SourceName source) {
        var committed = clusterConfigReader.get();

        return committed.filter(config -> inDesiredTopology(config,
                                                            source.value()))
                        .isPresent()
               ? Result.success(true)
               : exactConfig(committed).map(stored -> stored.filter(config -> config.sources()
                                                                                    .containsKey(source.value()))
                                                            .isPresent());
    }

    private static boolean inDesiredTopology(ClusterConfigValue config, String source) {
        return config.desiredTopology()
                     .stream()
                     .anyMatch(entry -> entry.sourceName()
                                             .equals(source));
    }

    @Override
    public boolean isAutoHealEnabled() {
        return autoHealStateReader.get()
                                  .map(AutoHealStateValue::enabled)
                                  .or(true);
    }

    /// #685 — writes the operator's decision through the same consensus-backed KV channel as
    /// [#setDesiredCount], so every node — including one that never received this call directly —
    /// converges on it once it applies the committed Put. See [#isAutoHealEnabled] for the exact
    /// visibility guarantee.
    ///
    /// #685 review round 1 SHOULD-FIX 2 — the write is UNCONDITIONAL, even when the locally-read
    /// `prev` already equals `enabled`. `prev` comes from this node's own applied-log position, which
    /// can lag the durable truth by up to consensus latency: a node behind on apply that is told
    /// "enable" while its local view already (stale-ly) reads enabled must not skip the Put — the
    /// durable record could still say disabled, and skipping the write would leave it that way forever
    /// while telling the operator the no-op succeeded. The Put is idempotent and the value is a single
    /// scalar with no contention, so the equality shortcut bought nothing and cost correctness. The
    /// returned boolean is the prior value AS THIS NODE SAW IT — not a confirmation of what the durable
    /// record previously held.
    ///
    /// A disable is fenced on the configuration it records (spec §8.4, item 4 of the #2711 review): one transaction carries a
    /// [KVCommand.ReadWitness] on [ClusterConfigKey#CURRENT] at the very value the recorded version and scaling values were read from, so
    /// a configuration commit decided but not yet applied on this node refuses the disable ([HierarchyStateWriter.Refusal#CONFLICT])
    /// instead of recording a stale baseline that the next apply would release at once. An enable records nothing from the
    /// configuration and carries no witness.
    @Override
    public Promise<Boolean> setAutoHealEnabled(boolean enabled, String reason) {
        return commitAutoHeal(enabled, reason, 1);
    }

    /// A [HierarchyStateWriter.Refusal#CONFLICT] writes nothing and is transient (the node's applied view lagged the committed state), so it is
    /// retried here, [#FENCE_CONFLICT_ATTEMPTS] attempts in all with a growing pause, each attempt re-reading the record and the configuration,
    /// so a caller normally never sees it (#2944). When the bound is exhausted the CONFLICT reaches the management API, which answers 409.
    private Promise<Boolean> commitAutoHeal(boolean enabled, String reason, int attempt) {
        var previous = autoHealStateReader.get();
        var config = clusterConfigReader.get();
        var mutation = new KVCommand.Mutation<AetherKey, AetherValue>(AetherKey.AutoHealStateKey.SINGLETON,
                                                                      previous.map(value -> (AetherValue) value),
                                                                      Option.some(autoHealRecord(enabled, reason, config)));

        return hierarchyWriter.get()
                              .commit(List.of(mutation),
                                      autoHealGuards(enabled, config))
                              .fold(result -> result.fold(cause -> cause == HierarchyStateWriter.Refusal.CONFLICT && attempt < FENCE_CONFLICT_ATTEMPTS
                                                                   ? afterFenceBackoff(attempt).flatMap(_ -> commitAutoHeal(enabled,
                                                                                                                            reason,
                                                                                                                            attempt + 1))
                                                                   : cause.promise(),
                                                          _ -> Promise.success(previous.map(AutoHealStateValue::enabled)
                                                                                       .or(true))));
    }

    private static Promise<Unit> afterFenceBackoff(int attempt) {
        return Promise.promise(TimeSpan.timeSpan(FENCE_CONFLICT_BACKOFF_STEP_MILLIS * attempt).millis(),
                               Result::unitResult);
    }

    private static List<KVCommand.ReadWitness<AetherKey>> autoHealGuards(boolean enabled,
                                                                         Option<ClusterConfigValue> config) {
        return enabled
               ? List.of()
               : List.of(new KVCommand.ReadWitness<AetherKey>(ClusterConfigKey.CURRENT,
                                                              config.map(value -> (Object) value)));
    }

    /// A disable records, from the one configuration snapshot it is fenced on, that configuration's version and each subject's scaling
    /// value, so a value committed after it can be told from one that was already there ([#scalingHeld]); an enable records none.
    private AutoHealStateValue autoHealRecord(boolean enabled, String reason, Option<ClusterConfigValue> config) {
        return enabled
               ? AutoHealStateValue.autoHealStateValue(true, reason)
               : AutoHealStateValue.disabledAt(reason,
                                               config.map(ClusterConfigValue::configVersion).or(0L),
                                               scalingOf(config,
                                                         communitiesIn(config).or(List.of())));
    }

    private long committedConfigVersion() {
        return clusterConfigReader.get()
                                  .map(ClusterConfigValue::configVersion)
                                  .or(0L);
    }

    /// The scaling value of every subject the auto-heal hold is raised for, as `config` commits it: the desired count of each worker
    /// source/role ([#workerSubject]), the `target_size` of each declared community ([CommunityPlacementReconciler#holdSubject]) and
    /// the committed core count ([ClusterTopologyManager#coreSubject], #3324). A duplicated (source, role) keeps its first entry, as
    /// [ClusterConfigValue#desiredCountFor] does.
    static Map<String, Integer> scalingOf(Option<ClusterConfigValue> config,
                                          Collection<CommunityPlacement> communities) {
        return config.map(value -> scalingOf(value, communities))
                     .or(Map::of);
    }

    private static Map<String, Integer> scalingOf(ClusterConfigValue config,
                                                  Collection<CommunityPlacement> communities) {
        return Stream.of(workerScaling(config),
                         communityScaling(communities),
                         Stream.of(Map.entry(ClusterTopologyManager.coreSubject(),
                                             config.coreCount())))
                     .flatMap(Function.identity())
                     .collect(Collectors.toMap(Map.Entry::getKey,
                                               Map.Entry::getValue,
                                               (first, _) -> first));
    }

    /// The communities `config` declares, or the last readable configuration does; a failure when neither can be told.
    private Result<Collection<CommunityPlacement>> communitiesIn(Option<ClusterConfigValue> config) {
        return configInForce(config).map(stored -> stored.map(parsed -> parsed.communities()
                                                                              .values())
                                                         .or(List.of()));
    }

    private static Stream<Map.Entry<String, Integer>> workerScaling(ClusterConfigValue config) {
        return config.desiredTopology()
                     .stream()
                     .map(entry -> Map.entry(workerSubject(entry.sourceName(),
                                                           entry.role()),
                                             entry.count()));
    }

    private static Stream<Map.Entry<String, Integer>> communityScaling(Collection<CommunityPlacement> communities) {
        return communities.stream()
                          .map(policy -> Map.entry(CommunityPlacementReconciler.holdSubject(policy.id()),
                                                   policy.targetSize()));
    }

    /// The subject the auto-heal hold of a worker source/role is asked and raised for.
    static String workerSubject(String sourceName, String role) {
        return "worker " + sourceName + "/" + role;
    }

    /// Spec §8.4 — whether `asker` may NOT act on `subject` on its own now: the worker, community and core surplus (#3324) paths. Auto-heal
    /// enabled: they may, and every hold raised earlier is announced as resumed. Disabled: `subject` is held while the union of its
    /// askers' latest answers is non-empty ([#answerScaling]) and its own committed scaling value (count or community `target_size`)
    /// equals the one recorded at disable time ([AutoHealStateValue#disabledAtScaling]); a commit that leaves it unchanged releases
    /// nothing. A value an operator committed after the disable differs: that is explicit intent, every answer for the subject is dropped
    /// (its hold, if raised, is announced as resumed) and acted on. The same rule runs for EVERY held subject on each ask, not only the
    /// asked one: a subject whose source, role or community left the committed configuration (nobody asks for it any more) is released by
    /// the next ask for any subject, and the core subject is asked on every quorum-safe pass of the leader. A subject whose askers all
    /// answer "nothing pending" (the surplus went away by itself or by an explicit drain, #3358) ends the hold the same way: the warning
    /// describes a change being held back, so it closes when there is none, and only then, however many askers a subject has. An
    /// operator-directed retirement never asks here. The returned answer is the asker's own: held only when it has something pending.
    @Override
    public boolean scalingHeld(String subject, ScalingAsker asker, boolean pending) {
        var state = autoHealStateReader.get();

        if (state.map(AutoHealStateValue::enabled).or(true)) {
            resumeScaling();

            return false;
        }

        var recorded = state.map(AutoHealStateValue::disabledAtScaling).or(Map.of());
        var committed = committedScaling(recorded);

        heldScaling.keySet()
                   .stream()
                   .filter(held -> !unchangedSinceDisable(recorded, committed, held))
                   .forEach(this::releaseScaling);
        if (unchangedSinceDisable(recorded, committed, subject)) {
            answerScaling(subject, asker, pending);

            return pending;
        }

        return false;
    }

    /// The committed scaling values. When nobody can tell which communities are committed (#4398), the ones recorded at the disable are taken
    /// as unchanged: a text that cannot be read is no operator intent, so it releases no hold.
    private Map<String, Integer> committedScaling(Map<String, Integer> recorded) {
        var config = clusterConfigReader.get();

        return communitiesIn(config).fold(_ -> withRecordedCommunities(recorded, scalingOf(config, List.of())),
                                          communities -> scalingOf(config, communities));
    }

    private static Map<String, Integer> withRecordedCommunities(Map<String, Integer> recorded,
                                                                Map<String, Integer> committed) {
        var merged = new HashMap<>(committed);

        recorded.entrySet()
                .stream()
                .filter(entry -> entry.getKey()
                                      .startsWith(CommunityPlacementReconciler.holdSubject("")))
                .forEach(entry -> merged.put(entry.getKey(),
                                             entry.getValue()));

        return merged;
    }

    private static boolean unchangedSinceDisable(Map<String, Integer> recorded,
                                                 Map<String, Integer> committed,
                                                 String subject) {
        return Option.option(recorded.get(subject)).equals(Option.option(committed.get(subject)));
    }

    /// The ONE mutation point of a subject's hold: its askers' latest "pending" answers, changed and judged for an edge inside one atomic
    /// `compute` on the subject's key. The HELD event is published on the closed-to-open edge of the union and the RESUMED event on the
    /// open-to-closed one, from inside that same compute, so two threads touching one subject cannot publish them out of order (the sink
    /// only enqueues, it never re-enters this map). A closed subject keeps its empty entry until the leader changes ([#deactivate]).
    @Contract
    private void answerScaling(String subject, ScalingAsker asker, boolean pending) {
        heldScaling.compute(subject,
                            (_, before) -> settle(subject, before, askers -> withAnswer(askers, asker, pending)));
    }

    /// Drops every answer for `subject`: the operator committed a value after the disable, or auto-heal was enabled.
    @Contract
    private void releaseScaling(String subject) {
        heldScaling.compute(subject, (_, before) -> settle(subject, before, _ -> Set.of()));
    }

    @Contract
    private void resumeScaling() {
        heldScaling.keySet().forEach(this::releaseScaling);
    }

    private Set<ScalingAsker> settle(String subject,
                                     Set<ScalingAsker> before,
                                     Function<Set<ScalingAsker>, Set<ScalingAsker>> change) {
        var was = Option.option(before).or(Set.of());
        var now = change.apply(was);

        announceEdge(subject, was.isEmpty(), now.isEmpty());

        return now;
    }

    private static Set<ScalingAsker> withAnswer(Set<ScalingAsker> askers, ScalingAsker asker, boolean pending) {
        var next = EnumSet.noneOf(ScalingAsker.class);

        next.addAll(askers);
        if (pending) {
            next.add(asker);
        } else {
            next.remove(asker);
        }

        return Collections.unmodifiableSet(next);
    }

    @Contract
    private void announceEdge(String subject, boolean wasClosed, boolean nowClosed) {
        if (wasClosed && !nowClosed) {
            raiseHeld(subject);
        } else if (!wasClosed && nowClosed) {
            raiseResumed(subject);
        }
    }

    @Contract
    private void raiseHeld(String subject) {
        OperatorWarnings.raise(log,
                               warningSink.get(),
                               OperatorWarningCode.AUTO_HEAL_SCALING_HELD,
                               subject,
                               "Auto-heal is disabled: {} is not provisioned, drained or terminated on the cluster's own initiative; commit a new count, drain a node explicitly (aether nodes drain <nodeId>), or enable auto-heal (aether cluster topology auto-heal enable)",
                               subject);
    }

    @Contract
    private void raiseResumed(String subject) {
        OperatorWarnings.raise(log,
                               warningSink.get(),
                               OperatorWarningCode.AUTO_HEAL_SCALING_RESUMED,
                               subject,
                               "Auto-heal is enabled again, a new value was committed, or nothing is waiting to change any more: {} is no longer held",
                               subject);
    }

    /// Membership v2 / E2 — provision a replacement, PURE ACTUATOR.
    ///
    /// The `LeaderReconciler` (spec §7) owns shortage derivation and calls this per missing
    /// slot with the placeholder identity `newNodeId` it minted and tracks in-flight. The
    /// provisioned node boots under exactly that id: `newNodeId.id()` is threaded into the
    /// `ProvisionContext.nodeId()` (via `buildProvisionContext`) so the provider boundary
    /// injects it as `AETHER_NODE_ID` / the Docker container name, and the node adopts it as
    /// `self`. This is what lets the reconciler treat the id's appearance in membership as the
    /// authoritative fulfillment signal. CTM no longer runs its own slot machinery here: it
    /// builds a `ProvisionSpec` whose PEERS are seeded from the LIVE member set `clusterMembers`
    /// passed in by the reconciler (the freshest "who is in the cluster right now" signal from
    /// `PresenceSampler.currentMembers`). Each member id is resolved to its
    /// `nodeId:host:port` entry via the same `observer.get(id)` → `formatPeerEntry` mechanism
    /// `buildProvisionContext` uses; ids that do not resolve are dropped, and `self` is always
    /// included (the CTM runs on the leader, which is alive by definition). Seeding from the
    /// live set — instead of `observer.topology()` ∩ `isDiscoveredPeer` — keeps just-killed
    /// hostnames out of the PEERS list, preventing DOA replacements (dead-host PEERS →
    /// QUIC NPE). If `clusterMembers` is empty (cold paths), the seed falls back to
    /// `buildProvisionContext`'s topology-derived peers, which additionally intersects with
    /// `liveObservedPeer` (#678) so the cold-path fallback keeps the same dead-host protection
    /// this live-set path gets for free from `clusterMembers` itself. `failedPeer` is
    /// observability-only.
    ///
    /// The source is the one of the node being replaced (#2115), resolved by [#healSource]: the source committed for
    /// `failedPeer`, else the one the committed configuration names for a node that carries none. There is no preference between
    /// source types, so a docker node is never replaced by a cloud VM. A source that cannot be resolved is a deferral
    /// ([ProvisionDisposition.DeferralReason#SOURCE_UNRESOLVED]) told to the operator, never a guess.
    @Override
    public Promise<ProvisionDisposition> provisionReplacement(NodeId newNodeId,
                                                              Option<NodeId> failedPeer,
                                                              Set<NodeId> clusterMembers,
                                                              NodeRole intendedRole) {
        if (breakers.isRefused(unresolvedKey(failedPeer), nowMs())) {
            return Promise.success(ProvisionDisposition.deferred(ProvisionDisposition.DeferralReason.SOURCE_UNRESOLVED));
        }

        return healSource(failedPeer, intendedRole).onSuccess(_ -> resumeSourceResolution())
                         .fold(cause -> deferUnknownSource(failedPeer, cause),
                               source -> provisionReplacement(newNodeId,
                                                              failedPeer,
                                                              clusterMembers,
                                                              intendedRole,
                                                              source));
    }

    /// RFC-0017 stage 5 — the source-explicit form. `sourceName` becomes the provider's
    /// `aether-source` label, which is one third of the selector the worker reconcile pass lists
    /// ACTUAL inventory with, so it MUST be the name the desired-topology entry was published
    /// under. The worker path passes `entry.sourceName()` verbatim; the core auto-heal path above
    /// resolves it from the departed node ([#healSource]).
    @Override
    public Promise<ProvisionDisposition> provisionReplacement(NodeId newNodeId,
                                                              Option<NodeId> failedPeer,
                                                              Set<NodeId> clusterMembers,
                                                              NodeRole intendedRole,
                                                              SourceName sourceName) {
        if (intendedRole == NodeRole.CORE && (failedPeer.filter(newNodeId::equals).isPresent() || clusterMembers.contains(newNodeId) || genesisVoters.get()
                                                                                                                                                     .get()
                                                                                                                                                     .contains(newNodeId))) {
            return Causes.cause("Core replacement requires a fresh voter identity; restore the original WAL for same-identity restart").promise();
        }

        log.info("CTM v2: provisionReplacement requested (newNodeId={}, failedPeer={}, clusterMembers.size={}, intendedRole={}, source={})",
                 newNodeId,
                 failedPeer,
                 clusterMembers.size(),
                 intendedRole.value(),
                 sourceName);
        // #148 — runaway-provisioning cap. If a provisioned node crash-loops (boots, fails to
        // become a member, the LeaderReconciler re-derives the same deficit and calls back here),
        // the consecutive-failure counter trips this breaker and provisioning is suspended for a
        // backoff window. Without the gate the auto-heal loop creates containers endlessly (the
        // crash-loop container storm). Return a DEFERRED disposition (not a failure, not a phantom
        // dispatched) so the reconciler removes its in-flight placeholder — nothing was booted, so
        // the raw deficit must stay visible for the next tick to re-poke once the window clears —
        // symmetric with the "no healthy peers" deferral below. `onNodeReady`/`activate`/
        // phase→NORMAL/`setDesiredSize` reset the breaker the moment a replacement actually joins
        // or an operator intervenes.
        if (provisioningCircuitOpen(sourceName)) {
            log.warn("CTM v2: provisionReplacement suppressed — provisioning circuit for source {} OPEN ({} consecutive failures, backoff until {}ms); "
                    + "deferring until the backoff window clears or a node joins.",
                     sourceName,
                     breakers.of(sourceName.value()).failures(),
                     breakers.of(sourceName.value()).nextAllowedMs());

            return Promise.success(ProvisionDisposition.deferred(ProvisionDisposition.DeferralReason.CIRCUIT_OPEN));
        }

        if (breakers.isRefused(sourceName.value(), nowMs())) {
            return Promise.success(ProvisionDisposition.deferred(ProvisionDisposition.DeferralReason.CAPACITY_ADMISSION));
        }

        var contextBase = buildProvisionContext(newNodeId, intendedRole, sourceName);
        var memberPeers = liveMemberPeers(clusterMembers);
        var contextSeeded = memberPeers.isEmpty()
                            ? contextBase
                            : contextBase.withPeers(memberPeers);

        if (contextSeeded.peers().or("").isEmpty()) {
            log.warn("CTM v2: provisionReplacement deferred — no healthy peers visible (peers list empty); "
                    + "returning a DEFERRED disposition so the LeaderReconciler removes the in-flight "
                    + "placeholder and retries on its next tick.");

            return Promise.success(ProvisionDisposition.deferred(ProvisionDisposition.DeferralReason.NO_HEALTHY_PEERS));
        }

        return configToProvisionFrom().fold(this::deferUnreadableConfig,
                                            config -> provisionReplacement(config,
                                                                           contextSeeded,
                                                                           newNodeId,
                                                                           intendedRole,
                                                                           sourceName));
    }

    /// The stored text cannot be read (#4398): nothing is provisioned, whatever the last readable configuration said, because the sources and
    /// credentials are read from the stored text itself. FER: the reconciler removes its placeholder and asks again on its next pass. It is no
    /// provider failure, so no breaker counts it; the operator was told by [StoredConfigReader].
    private Promise<ProvisionDisposition> deferUnreadableConfig(Cause cause) {
        lastProvisionFailureRef.set(new LastProvisionFailure(new ReplacementConfigUnparseable(cause.message()).clientMessage(),
                                                             nowMs()));

        return Promise.success(ProvisionDisposition.deferred(ProvisionDisposition.DeferralReason.STORED_CONFIG_UNREADABLE));
    }

    private Promise<ProvisionDisposition> provisionReplacement(Option<ClusterBootstrapConfig> config,
                                                               ProvisionContext contextSeeded,
                                                               NodeId newNodeId,
                                                               NodeRole intendedRole,
                                                               SourceName sourceName) {
        // #1111: the source this create goes to, kept so a drop of the replacement can look the instance up where it was (to be) made.
        replacementSources.put(newNodeId, sourceName);
        marks.dispatched(newNodeId);
        // #2811: read for the source this create goes to, so the entry the reconciler keeps carries this source's ceiling and no other's.
        var ceiling = ceilingOf(config, sourceName);
        var baseSpec = ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND,
                                                   roleInstanceType(config, intendedRole, sourceName),
                                                   intendedRole.value(),
                                                   contextSeeded)
                                    .unwrap();

        return renderReplacementSpec(config, baseSpec, contextSeeded, intendedRole).async()
                                    .flatMap(renderedSpec -> provisionWithZoneRotation(renderedSpec,
                                                                                       replacementZones(config,
                                                                                                        intendedRole,
                                                                                                        sourceName),
                                                                                       sourceName))
                                    .onSuccess(instance -> recordProvisionedReplacement(instance,
                                                                                        newNodeId,
                                                                                        intendedRole,
                                                                                        sourceName,
                                                                                        FIRST_STATEMENT))
                                    .withSuccess(_ -> provisionedRoleIntents.put(newNodeId, intendedRole))
                                    .map(instance -> asDispatched(instance, ceiling))
                                    .fold(result -> completeProvision(result, sourceName))
                                    .withFailure(cause -> recordProvisioningFailure(sourceName.value(),
                                                                                    cause));
    }

    /// A refusal before any provider effect (source admission, incomplete inventory) is a deferral for the reconciler: nothing was
    /// provisioned and the placeholder is removed. It is NOT counted as a provisioning failure: [#recordAdmissionDeferral] keeps a source
    /// admission refusal as the last failure for diagnostics and paces it with its own refusal window ([#recordRefusal]), and tells the
    /// operator once per run, so a permanent refusal (fleet limit reached) neither retries invisibly on every reconcile tick nor trips the
    /// circuit. The exception is the wait for a complete inventory (`AdmissionFailure.INVENTORY_UNAVAILABLE`): [#recordInventoryWait] counts
    /// it and holds it as the current wait; it is not the last failure, sets no refusal window, and the operator is told by a bounded log line,
    /// not a warning. Any other failure stays in the failure channel and is counted by [#recordProvisioningFailure] (WARN, last failure,
    /// circuit after 3).
    private Promise<ProvisionDisposition> completeProvision(Result<ProvisionDisposition> result,
                                                            SourceName sourceName) {
        return result.fold(cause -> provisionRefused(cause, sourceName), this::provisionAccepted);
    }

    private Promise<ProvisionDisposition> provisionAccepted(ProvisionDisposition disposition) {
        return Promise.success(disposition).onSuccess(_ -> resumeAdmission());
    }

    /// The recovery of [#recordAdmissionDeferral]: a replacement passed admission and was dispatched (only a dispatched provision reaches
    /// here; every deferral is a refusal). It also ends an inventory wait.
    @Contract
    private void resumeAdmission() {
        inventoryWaitRef.set(null);
        if (admissionDeferred.compareAndSet(true, false)) {
            org.pragmatica.utility.warning.OperatorWarnings.raise(log,
                                                                  warningSink.get(),
                                                                  org.pragmatica.utility.warning.OperatorWarningCode.PROVISION_ADMISSION_RESUMED,
                                                                  ADMISSION_SUBJECT,
                                                                  "Core replacement passed capacity admission and was dispatched");
        }
    }

    private Promise<ProvisionDisposition> provisionRefused(Cause cause, SourceName sourceName) {
        return cause instanceof CapacityControlledLifecycle.AdmissionFailure
               ? deferAdmission(cause, sourceName)
               : cause.promise();
    }

    private Promise<ProvisionDisposition> deferAdmission(Cause cause, SourceName sourceName) {
        return Promise.success(ProvisionDisposition.deferred(ProvisionDisposition.DeferralReason.CAPACITY_ADMISSION)).onSuccess(_ -> recordAdmissionDeferral(cause,
                                                                                                                                                             sourceName));
    }

    /// Not a provider failure, so never counted by the circuit (spec §8.3); paced by its own window instead, so it neither retries hot
    /// nor trips the source. Told to the operator once per run of deferrals (the flag is the flood guard; the
    /// recovery clears it): a permanent refusal keeps the event open instead of retrying invisibly.
    @Contract
    private void recordAdmissionDeferral(Cause cause, SourceName sourceName) {
        if (cause == CapacityControlledLifecycle.AdmissionFailure.INVENTORY_UNAVAILABLE) {
            recordInventoryWait(cause);

            return;
        }

        inventoryWaitRef.set(null);
        recordRefusal(sourceName.value(), cause);
        if (admissionDeferred.compareAndSet(false, true)) {
            org.pragmatica.utility.warning.OperatorWarnings.raise(log,
                                                                  warningSink.get(),
                                                                  org.pragmatica.utility.warning.OperatorWarningCode.PROVISION_ADMISSION_DEFERRED,
                                                                  ADMISSION_SUBJECT,
                                                                  "Core replacement is deferred by capacity admission ({}); it is not asked again for the refusal backoff; it never counts toward the provisioning circuit",
                                                                  cause);
        }
    }

    /// Every how-many-th inventory wait is logged: the first, then one in ten.
    private static final int INVENTORY_WAIT_LOG_EVERY = 10;

    /// A complete inventory that is not available yet (a provider that is not ready at boot, a configuration not committed yet) is a
    /// transient wait, not a provider failure: it is counted ([#inventoryWaits]), held as the current wait ([#inventoryWait], cleared when an
    /// admission gets past the inventory) and logged at a bounded rate, but it is not the last provisioning FAILURE and never counts
    /// toward the provisioning circuit, which would suspend provisioning for waiting.
    @Contract
    private void recordInventoryWait(Cause cause) {
        var waits = inventoryWaitCount.incrementAndGet();

        inventoryWaitRef.set(new LastProvisionFailure(cause.clientMessage(), nowMs()));
        if (waits % INVENTORY_WAIT_LOG_EVERY == 1) {
            log.warn("CTM: provisioning waits for a complete inventory ({} waits so far): {}", waits, cause.message());
        }
    }

    @Override
    public Option<LastProvisionFailure> inventoryWait() {
        return Option.option(inventoryWaitRef.get());
    }

    @Override
    public long inventoryWaits() {
        return inventoryWaitCount.get();
    }

    private static final String ADMISSION_SUBJECT = "core-provisioning";

    /// #1022 — the leader has just created a BILLABLE server, and until this line it dropped the
    /// provider's id for it on the floor: [#asDispatched] takes an [InstanceInfo] and ignores it.
    ///
    /// It cannot write the operator's cleanup ledger, and that is a boundary rather than an oversight.
    /// The ledger is `~/.aether/clusters/<name>/bootstrap-state.json` on the OPERATOR'S machine, written
    /// by `aether/cli`; this code runs in `aether-deployment` on a cloud VM, in a different process on a
    /// different host, in the module `cli` depends ON. No wiring can reverse that. The operator-side half
    /// of this fix is `BootstrapCleanup#recordSweptVms`, which appends the label-swept VMs to the ledger
    /// at teardown.
    ///
    /// What the leader CAN do is state the id where it is still recoverable — its own journal. That is a
    /// weaker record than the ledger (it is lost with the VM that holds it, and it is not what an
    /// operator reads), and it is named as weaker here rather than counted as the fix.
    ///
    /// WARN rather than INFO, mirroring `BootstrapPhaseProvision.warnVmNotRecorded`: every line this
    /// emits is a server that is already charging and that `aether cluster destroy` can find only by the
    /// `aether-cluster` label sweep. Auto-heal is rare and each occurrence costs money, so one line per
    /// created VM is proportionate, not noise.
    @Contract
    private static void recordProvisionedReplacement(InstanceInfo instance,
                                                     NodeId newNodeId,
                                                     NodeRole intendedRole,
                                                     SourceName sourceName,
                                                     String origin) {
        log.warn("CTM: auto-heal PROVISIONED a billable instance the bootstrap ledger does NOT hold — "
                + "instanceId={}, nodeId={}, role={}, source={}, status={}{}. Teardown reaches it only through "
                + "the aether-cluster label sweep; if that sweep does not run, delete it by this instanceId.",
                 instance.id().value(),
                 newNodeId.id(),
                 intendedRole.value(),
                 sourceName,
                 instance.status(),
                 origin);
    }

    /// The line of [#recordProvisionedReplacement] stated by the tenure that provisioned the instance: it carries no origin.
    private static final String FIRST_STATEMENT = "";
    /// The line stated again by a tenure that finds the placement committed (G2, C-CTM4138-1.am2 (3)): same fields, source kept, so a reader counting
    /// lines can tell it from the first one.
    private static final String RE_DERIVED_STATEMENT = ", origin=activation-rederive";

    /// A successful boot is a real DISPATCH — a VM is genuinely coming, so the reconciler keeps its
    /// in-flight placeholder. A boot FAILURE stays in the `Promise` failure channel (handled by the
    /// `onFailure(recordProvisioningFailure)` above plus the reconciler's placeholder removal). The
    /// [InstanceInfo] is deliberately discarded HERE and recorded in [#recordProvisionedReplacement]
    /// instead — a disposition carries no provider identity, and inventing one would put a cloud id into
    /// a type the reconciler compares by kind.
    private static ProvisionDisposition asDispatched(InstanceInfo instanceInfo, TimeSpan ceiling) {
        return ProvisionDisposition.dispatched(ceiling);
    }

    /// #1049 — classify the provider's listing for the replacement minted as `nodeId`. One listing per
    /// call, by the node-id tag every provider stamps at create (translated to each provider's native
    /// key at its boundary), so it answers identically for a replacement this leader dispatched and one
    /// it inherited from a prior leader.
    @Override
    public Promise<ReplacementInstanceState> replacementInstanceState(NodeId nodeId) {
        return lifecycleManager.instancesForNode(nodeId)
                               .map(ClusterTopologyManagerRecord::classifyReplacementInstances)
                               .recover(cause -> unknownReplacementState(nodeId, cause));
    }

    /// Empty listing → ABSENT; any instance still provisioning or running → PRESENT (a replacement is
    /// coming even if an earlier attempt under the same id left a stopped one behind); otherwise any
    /// instance whose status the provider could not state → UNKNOWN, never FAILED (#1049: FAILED drops the
    /// replacement at once, and that instance may still exist); otherwise every listed instance is stopping
    /// or terminated → FAILED.
    private static ReplacementInstanceState classifyReplacementInstances(List<InstanceInfo> instances) {
        if (instances.isEmpty()) {
            return ReplacementInstanceState.ABSENT;
        }

        if (anyInstanceIn(instances, ReplacementInstanceState.PRESENT)) {
            return ReplacementInstanceState.PRESENT;
        }

        return anyInstanceIn(instances, ReplacementInstanceState.UNKNOWN)
               ? ReplacementInstanceState.UNKNOWN
               : ReplacementInstanceState.FAILED;
    }

    private static boolean anyInstanceIn(List<InstanceInfo> instances, ReplacementInstanceState state) {
        return instances.stream()
                        .anyMatch(instance -> instanceState(instance) == state);
    }

    private static ReplacementInstanceState instanceState(InstanceInfo instance) {
        return switch (instance.status()) {
            case InstanceStatus.Provisioning _, InstanceStatus.Running _ -> ReplacementInstanceState.PRESENT;
            case InstanceStatus.Unknown _, InstanceStatus.unused _ -> ReplacementInstanceState.UNKNOWN;
            case InstanceStatus.Stopping _, InstanceStatus.Terminated _ -> ReplacementInstanceState.FAILED;
        };
    }

    /// FER (degrade forward): a listing that fails — provider API error, or no compute provider wired —
    /// is absorbed into the explicit UNKNOWN answer rather than propagated. Guarantee earned: the
    /// reconciler never reads an unanswerable query as "exists" (which would hold a slot forever) or as
    /// "gone" (which would mint a duplicate); an UNKNOWN entry is bounded only by the per-source ceiling.
    /// Mechanism: one listing per poll tick, no retry here — the next tick asks again.
    private static ReplacementInstanceState unknownReplacementState(NodeId nodeId, Cause cause) {
        log.warn("CTM v2: provider could not report the instance state of in-flight replacement {} — treating it as UNKNOWN (bounded by the replacement ceiling): {}",
                 nodeId,
                 cause.message());

        return ReplacementInstanceState.UNKNOWN;
    }

    /// #1049, #2811 — the in-flight ceiling for a replacement of `departed`, read for the source [#healSource] resolves for it. It is the
    /// bound of an entry while its create call is in flight and of an entry a new leader inherits; the ceiling an entry keeps once its
    /// provision is dispatched is the one `provisionReplacement` read for the source it dispatched to ([ProvisionDisposition.Dispatched]),
    /// never this second resolution. `replacement_ceiling` is source-level, so it is read from that source whether or not it still
    /// declares the role ([#ceilingOf]); the ten-minute default applies when there is no committed TOML (the bootstrap seed),
    /// that source is not in it, or that source declares none (Docker / forge). When [#healSource] refuses (several sources
    /// declare the role and the node carries none) the answer is the LONGEST ceiling over the sources declaring the role
    /// ([#longestCeilingDeclaring]): the source the replacement goes to is not known, and the longest bound never abandons a replacement
    /// of a declaring source before that source's ceiling. None when the stored text cannot be read and no readable one was seen (#4398): the
    /// ceiling is not known, so nothing expires by it.
    @Override
    public Option<TimeSpan> replacementCeiling(NodeRole intendedRole, Option<NodeId> departed) {
        return configInForce().option()
                            .map(config -> healSource(departed, intendedRole).fold(_ -> longestCeilingDeclaring(config,
                                                                                                                intendedRole),
                                                                                   source -> ceilingOf(config, source)));
    }

    /// The `replacement_ceiling` of the named source: source-level, so no role filter (a source that stopped declaring `core` is still the
    /// one its in-flight replacement was dispatched to).
    private static TimeSpan ceilingOf(Option<ClusterBootstrapConfig> stored, SourceName sourceName) {
        return stored.flatMap(config -> Option.option(config.sources().get(sourceName.value())))
                     .map(SourceProfile::effectiveReplacementCeiling)
                     .or(SourceProfile.DEFAULT_REPLACEMENT_CEILING);
    }

    private static TimeSpan longestCeilingDeclaring(Option<ClusterBootstrapConfig> stored, NodeRole intendedRole) {
        return stored.flatMap(config -> Option.from(config.sources()
                                                          .values()
                                                          .stream()
                                                          .filter(source -> source.roles()
                                                                                  .containsKey(intendedRole))
                                                          .map(SourceProfile::effectiveReplacementCeiling)
                                                          .max(Comparator.comparingLong(TimeSpan::millis))))
                     .or(SourceProfile.DEFAULT_REPLACEMENT_CEILING);
    }

    /// #334 — auto-heal zone rotation. Mirrors the bootstrap rotation (`BootstrapPhaseProvision`):
    /// attempt each configured zone in order, pinning the spec to that zone via
    /// [PlacementHint#zoneHint]; on [EnvironmentError.CapacityUnavailable] advance to the next zone,
    /// on any OTHER failure propagate immediately (non-retryable), and when the list is exhausted
    /// fail with a clear cause. When `zones` is EMPTY the cloud zone rotation does not apply: we
    /// fall back to the existing zone-BALANCING [#computePlacementHint] path with a SINGLE attempt
    /// (backward-compatible — non-cloud Docker/forge providers ignore placement entirely). The
    /// `onFailure(recordProvisioningFailure)` in the caller fires only on the FINAL failure of this
    /// fold. Fully async — no blocking `await`.
    private Promise<InstanceInfo> provisionWithZoneRotation(ProvisionSpec renderedSpec,
                                                            List<String> zones,
                                                            SourceName sourceName) {
        if (zones.isEmpty()) {
            var placedSpec = computePlacementHint(sourceName).map(renderedSpec::withPlacement).or(renderedSpec);

            return lifecycleManager.provisionNode(placedSpec);
        }

        return attemptZone(renderedSpec, zones, 0);
    }

    private Promise<InstanceInfo> attemptZone(ProvisionSpec renderedSpec, List<String> zones, int index) {
        if (index >= zones.size()) {
            return zonesExhausted(zones).promise();
        }

        var zone = zones.get(index);
        var zonedSpec = renderedSpec.withPlacement(PlacementHint.zoneHint(zone));

        return lifecycleManager.provisionNode(zonedSpec)
                               .fold(result -> routeZoneAttempt(result, renderedSpec, zones, index, zone));
    }

    private Promise<InstanceInfo> routeZoneAttempt(Result<InstanceInfo> result,
                                                   ProvisionSpec renderedSpec,
                                                   List<String> zones,
                                                   int index,
                                                   String zone) {
        return result.fold(cause -> rotateOrFail(renderedSpec, zones, index, zone, cause), Promise::success);
    }

    private Promise<InstanceInfo> rotateOrFail(ProvisionSpec renderedSpec,
                                               List<String> zones,
                                               int index,
                                               String zone,
                                               Cause cause) {
        if (!isCapacityUnavailable(cause)) {
            return cause.promise();
        }

        logZoneRotation(zone, nextZoneLabel(zones, index));

        return attemptZone(renderedSpec, zones, index + 1);
    }

    private static boolean isCapacityUnavailable(Cause cause) {
        return cause instanceof EnvironmentError.CapacityUnavailable;
    }

    private static String nextZoneLabel(List<String> zones, int currentIndex) {
        var next = currentIndex + 1;

        return next < zones.size()
               ? zones.get(next)
               : "(no more zones)";
    }

    @Contract
    private void logZoneRotation(String fromZone, String toZone) {
        log.warn("CTM v2: provisionReplacement zone '{}' capacity-unavailable — rotating to '{}'", fromZone, toZone);
    }

    /// Every zone refused for capacity, so no instance was created: typed as [EnvironmentError.CapacityUnavailable] so the leader's drop of the
    /// replacement can tell it from a create that may have left an instance behind (#1111).
    private static Cause zonesExhausted(List<String> zones) {
        return EnvironmentError.capacityUnavailable(String.join(", ", zones),
                                                    new RuntimeException("CTM v2: provisionReplacement exhausted all configured zones on capacity unavailability"));
    }

    /// #334 — the ordered zone list to rotate over for a replacement of `intendedRole`, reusing the
    /// SAME parse path as [#renderReplacementUserData]: the persisted cluster TOML re-parsed via
    /// [StoredClusterConfig], the cloud [SourceProfile] backing the role, and its
    /// [SourceProfile#effectiveZones]. Empty (single-attempt, no zone pin) when there is no committed
    /// TOML (the bootstrap seed), no cloud source backs the role, or that source declares no zones.
    private static List<String> replacementZones(Option<ClusterBootstrapConfig> stored,
                                                 NodeRole intendedRole,
                                                 SourceName sourceName) {
        return stored.flatMap(config -> sourceFor(config, sourceName, intendedRole))
                     .map(SourceProfile::effectiveZones)
                     .or(List.of());
    }

    /// The operator's committed cluster TOML; empty for an absent config and for the bootstrap seed, which
    /// declares no source (#1812: [ClusterConfigValue#tomlContent] is typed, so there is no blank sentinel).
    private Option<String> committedToml() {
        return clusterConfigReader.get()
                                  .flatMap(ClusterConfigValue::tomlContent);
    }

    /// The configuration to act on (#4398): the stored one, none when no text is stored, the last readable one of this leadership when the
    /// stored text cannot be read, and a failure when there is none: then nothing is provisioned, retired or resized.
    private Result<Option<ClusterBootstrapConfig>> configInForce() {
        return configInForce(clusterConfigReader.get());
    }

    private Result<Option<ClusterBootstrapConfig>> configInForce(Option<ClusterConfigValue> committed) {
        return storedConfig.inForce(committed, tenure.current() != 0, warningSink.get());
    }

    /// The configuration a machine may be provisioned from: only the stored text itself, never the last readable one.
    private Result<Option<ClusterBootstrapConfig>> configToProvisionFrom() {
        return exactConfig(clusterConfigReader.get());
    }

    /// The stored text itself, never the last readable one: the parse error when it cannot be read. Read through [#configInForce] first, so
    /// the leader remembers it and warns.
    private Result<Option<ClusterBootstrapConfig>> exactConfig(Option<ClusterConfigValue> committed) {
        return configInForce(committed).flatMap(_ -> StoredClusterConfig.storedClusterConfig(committed.flatMap(ClusterConfigValue::tomlContent)).readable());
    }

    /// RFC-0017 stage 5 — the instance type for a provision of `intendedRole`, resolved from the
    /// role's OWN sub-table in the persisted cluster TOML (same parse path as
    /// [#replacementZones]). The spec used to hardcode `"default"` with role string `"core"`,
    /// which was survivable while only core replacements flowed through here — a worker provision
    /// would have booted on the CORE's fallback size. Falls back to `"default"` (provider-level
    /// `[cloud.compute] server_type` then applies) when no TOML is committed or the role
    /// declares no instance type.
    private static String roleInstanceType(Option<ClusterBootstrapConfig> stored,
                                           NodeRole intendedRole,
                                           SourceName sourceName) {
        return stored.flatMap(config -> sourceFor(config, sourceName, intendedRole))
                     .flatMap(source -> Option.option(source.roles().get(intendedRole)))
                     .flatMap(role -> role.instanceType())
                     .or("default");
    }

    /// #2115 — the source a core auto-heal replacement is made in: the source of the node it replaces, resolved once and not by a
    /// preference between source types. The source COMMITTED for `failedPeer` (its placement or membership descriptor) wins; a node that
    /// carries none (a cluster bootstrapped from static PEERS) is resolved exactly as the replacement record resolves it
    /// ([#sourceOfSourcelessNode]): the one source of the committed configuration declaring the role, "default" when there is no committed
    /// configuration, and a typed refusal when several sources declare the role or the configuration does not parse.
    private Result<SourceName> healSource(Option<NodeId> failedPeer, NodeRole intendedRole) {
        return failedPeer.flatMap(lifecycleManager::committedSourceOf)
                         .map(Result::success)
                         .or(() -> sourceOfSourcelessNode(intendedRole));
    }

    /// A refusal that is not a provider failure: kept as the last provisioning failure for diagnostics and paced by its own window (one
    /// provisioning timeout), but never counted by a breaker.
    @Contract
    private void recordRefusal(String key, Cause cause) {
        lastProvisionFailureRef.set(new LastProvisionFailure(cause.clientMessage(), nowMs()));
        breakers.refuseUntil(key,
                             nowMs() + autoHealConfig.provisioningTimeout().millis());
    }

    private static final String SOURCE_SUBJECT = "core-replacement";

    /// A source that cannot be told because the stored text cannot be read (#4398) is the refusal of that text, which [StoredConfigReader] has
    /// told the operator once; every other refusal of [#healSource] is an unresolved source with its own warning.
    private Promise<ProvisionDisposition> deferUnknownSource(Option<NodeId> failedPeer, Cause unresolved) {
        return configToProvisionFrom().fold(this::deferUnreadableConfig,
                                            _ -> deferUnresolvedSource(failedPeer, unresolved));
    }

    /// The refusal of [#healSource]: nothing was provisioned, and no source was guessed. The failure is absorbed into a deferral by design
    /// (FER: the reconciler removes its placeholder and re-derives the deficit on its next pass, which asks again), and it is never silent:
    /// it is not a provider failure, so the circuit never counts it: it is paced by its own window, and told to the operator once per run of refusals (the flag is the flood guard;
    /// [#resumeSourceResolution] clears it). No provider effect has happened on this path, so there is nothing to compensate.
    private Promise<ProvisionDisposition> deferUnresolvedSource(Option<NodeId> failedPeer, Cause cause) {
        return Promise.success(ProvisionDisposition.deferred(ProvisionDisposition.DeferralReason.SOURCE_UNRESOLVED)).onSuccess(_ -> recordUnresolvedSource(failedPeer,
                                                                                                                                                           cause));
    }

    /// The refusal window of an unresolved source is per departed node: another node whose source resolves is not held by it.
    /// A committed configuration change is a change of circumstance: it carries its version in the key, so the next pass resolves afresh.
    private String unresolvedKey(Option<NodeId> failedPeer) {
        return failedPeer.map(peer -> ProvisioningBreakers.UNRESOLVED + peer.id())
                         .or(ProvisioningBreakers.UNRESOLVED)
             + "@" + committedConfigVersion();
    }

    @Contract
    private void recordUnresolvedSource(Option<NodeId> failedPeer, Cause cause) {
        recordRefusal(unresolvedKey(failedPeer), cause);
        if (sourceUnresolved.compareAndSet(false, true)) {
            OperatorWarnings.raise(log,
                                   warningSink.get(),
                                   OperatorWarningCode.CORE_REPLACEMENT_SOURCE_UNRESOLVED,
                                   SOURCE_SUBJECT,
                                   "Core replacement refused, nothing was provisioned: {}",
                                   cause);
        }
    }

    /// The recovery of [#recordUnresolvedSource]: a core replacement resolved its source, so the next provider effect is made in it.
    @Contract
    private void resumeSourceResolution() {
        if (sourceUnresolved.compareAndSet(true, false)) {
            OperatorWarnings.raise(log,
                                   warningSink.get(),
                                   OperatorWarningCode.CORE_REPLACEMENT_SOURCE_RESOLVED,
                                   SOURCE_SUBJECT,
                                   "Core replacement resolved its source");
        }
    }

    /// #1543 F2 -- the source of a node whose record carries NO source (a cluster bootstrapped from static PEERS: its peers' descriptors hold
    /// no labels), resolved once by the replacement reconciler and committed into the record. Derived only when exactly ONE source, of any
    /// type, declares the role: there is no preference between types, because replacing a docker node must never provision a cloud VM.
    /// Zero or several declaring sources are a typed refusal naming the role and the candidates, never the source "default". Without any
    /// committed source configuration (no config row, or the bootstrap seed, which declares no source) there is nothing to derive from and
    /// the answer is "default", as before. A committed configuration that does not parse is a typed [ReplacementConfigUnparseable]: it is
    /// never read as "no config", because the "default" answered here is committed into the record for good.
    @Override
    public Result<SourceName> sourceOfSourcelessNode(NodeRole intendedRole) {
        return StoredClusterConfig.storedClusterConfig(committedToml()).fold(() -> Result.success(ProvisionContext.DEFAULT_SOURCE_NAME),
                                                                             config -> soleSourceDeclaring(config,
                                                                                                           intendedRole).map(SourceProfile::name),
                                                                             cause -> new ReplacementConfigUnparseable(cause.message()).result());
    }

    private static Result<SourceProfile> soleSourceDeclaring(ClusterBootstrapConfig config, NodeRole role) {
        var declaring = config.sources()
                              .values()
                              .stream()
                              .filter(source -> source.roles()
                                                      .containsKey(role))
                              .sorted(java.util.Comparator.comparing(source -> source.name()
                                                                                     .value()))
                              .toList();

        return declaring.size() == 1
               ? Result.success(declaring.getFirst())
               : new ReplacementSourceUnresolved(role.value(),
                                                 declaring.stream().map(source -> source.name()
                                                                                        .value()).toList()).result();
    }

    /// RFC-0017 stage 5 — reconcile ACTUAL worker/spot cloud inventory toward the desired
    /// per-(source, role) topology published in cluster state. The core tier is deliberately NOT
    /// touched here: core reconciliation lives in the hardened [LeaderReconciler]-driven path with
    /// its quorum-safety, cold-start and debounce machinery, none of which applies to workers — a
    /// worker deficit is never quorum-ambiguous and a worker surplus never threatens consensus.
    ///
    /// ACTUAL is the provider's label inventory (`aether-cluster`/`aether-source`/`aether-role`),
    /// not SWIM membership: for create/destroy decisions, "the VM exists" is the honest ground
    /// truth — a created-but-not-yet-joined worker must not be double-provisioned.
    ///
    /// Leader-gated by the tenure (the same guard the membership actuator path uses) and serialized
    /// by `workerReconcileInFlight` — config commits can arrive faster than a pass completes, and
    /// two concurrent passes would both see the same deficit and double-provision. A trigger that
    /// arrives mid-pass is NOT dropped: it is recorded in `workerReconcilePending` and replayed as
    /// exactly one follow-up pass when the in-flight one releases. Replay cannot self-perpetuate —
    /// the follow-up consumes the flag before it runs, so only a genuinely new external trigger can
    /// set it again. Deferred provisions are retried by the periodic lifecycle poll without requiring
    /// another configuration commit or leadership change.
    @Contract
    @Override
    public synchronized void reconcileWorkerTopology() {
        reconcileWorkerTopologyIn(tenure.current());
    }

    /// [#reconcileWorkerTopology] on the tenure `epoch` its decision captured: the poll, the replay of a missed trigger and the activation, each
    /// of which has checked a tenure already, carry it here instead of reading again.
    @Contract
    private synchronized void reconcileWorkerTopologyIn(long epoch) {
        if (!tenure.holds(epoch)) {
            log.debug("CTM: continuation of the worker reconcile of tenure {} dropped — the tenure was replaced before the pass",
                      epoch);

            return;
        }

        if (!workerReconcileInFlight.compareAndSet(false, true)) {
            // The in-flight pass may already have read the state this trigger is about, so it
            // cannot stand in for it. Record the miss and let the completing pass replay it.
            workerReconcilePending.set(true);
            log.debug("CTM: worker reconcile already in flight — deferring trigger to a follow-up pass");

            return;
        }

        runWorkerReconcilePass(epoch).onFailure(cause -> log.warn("CTM: worker topology reconciliation failed: {}",
                                                                  cause.message()))
                              .onResult(_ -> completeWorkerReconcilePass(epoch));
    }

    /// Release the serialization flag FIRST, then replay a missed trigger. In that order a trigger
    /// racing the release either wins the CAS and runs its own pass, or loses it and re-arms
    /// `workerReconcilePending` for whichever pass is now in flight — no interleaving drops it. The
    /// replay re-enters [#reconcileWorkerTopology], so it is leader-gated exactly like any other
    /// trigger.
    @Contract
    private synchronized void completeWorkerReconcilePass(long epoch) {
        if (!tenure.holds(epoch)) {
            return;
        }

        workerReconcileInFlight.set(false);
        if (workerReconcilePending.compareAndSet(true, false)) {
            log.debug("CTM: replaying worker reconcile trigger deferred during the previous pass");
            reconcileWorkerTopologyIn(epoch);
        }
    }

    @Override
    public Option<CommunityPlacementReconciler> installedCommunityPlacement() {
        return communityPlacement.get();
    }

    @Override
    @Contract
    public synchronized void installCommunityPlacement(CommunityPlacementReconciler reconciler) {
        communityPlacement.set(Option.some(reconciler));
        reconciler.holdAutonomy(subject -> scalingHeld(subject, ScalingAsker.COMMUNITY, true));
        reconciler.readStoredConfigWith(storedConfig);
        startWorkerTopologyPolling(TimeSpan.timeSpan(10).seconds());
    }

    Unit startWorkerTopologyPolling(TimeSpan interval) {
        return startWorkerTopologyPolling(tenure.current(), interval);
    }

    /// [#startWorkerTopologyPolling] on the tenure `epoch` its decision captured ([#activate] carries the one it began).
    private Unit startWorkerTopologyPolling(long epoch, TimeSpan interval) {
        if (tenure.holds(epoch) && communityPlacement.get().isPresent()) {
            workerTopologyPolling.set(SharedScheduler.scheduleAtFixedRate(() -> pollWorkerTopology(epoch), interval));
        }

        return unit();
    }

    private synchronized Unit pollWorkerTopology(long epoch) {
        if (tenure.holds(epoch)) {
            reconcileWorkerTopologyIn(epoch);
            lifecycleManager.reconcileRefusals()
                            .onFailure(cause -> log.warn("Capacity refusal accounting deferred: {}",
                                                         cause.message()));
            runLifecycleSweepIfDue(epoch);
        }

        return unit();
    }

    /// The core lifecycle sweep: source inventory reconciliation ([NodeLifecycleManager#reconcileInventory], which lists each managed
    /// source and releases the capacity of allocations the provider confirms gone) and the orphan sweep ([#scheduleActivationReplay]).
    /// Both reach the provider, so both ride ONE low bounded rate (ruling 317923624: never unbounded per-orphan calls): at most one
    /// sweep per [#lifecycleSweepInterval] per activation, five provisioning windows (five minutes at the default). The poll that
    /// drives this method ticks every ten seconds. Activation stamps the interval's start and runs the orphan replay at once, as it always
    /// has; the first periodic sweep, with its source inventory reconciliation, is one interval later. A sweep started here lists once per
    /// source and twice for orphans, whatever the number of orphans.
    @Contract
    private void runLifecycleSweepIfDue(long epoch) {
        var now = nowMs();

        if (now - lastSweepMs.get() < lifecycleSweepInterval().millis()) {
            return;
        }

        lastSweepMs.set(now);
        lifecycleManager.reconcileInventory()
                        .onFailure(cause -> log.warn("Capacity reconciliation deferred: {}",
                                                     cause.message()));
        scheduleOrphanSweep(true, epoch);
    }

    /// The re-check rate shared by everything that revisits the provider on its own initiative: marked unconfirmed terminations
    /// ([#startUnconfirmedRecheck]) and the lifecycle sweep ([#runLifecycleSweepIfDue]).
    private TimeSpan lifecycleSweepInterval() {
        return TimeSpan.timeSpan(Math.max(1L,
                                          autoHealConfig.provisioningTimeout().millis() * 5)).millis();
    }

    private Result<ProvisionSpec> placementSpec(Option<ClusterBootstrapConfig> config,
                                                SourceName source,
                                                ProvisionContext context) {
        return ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND,
                                           roleInstanceType(config, NodeRole.WORKER, source),
                                           NodeRole.WORKER.value(),
                                           context)
                            .flatMap(spec -> renderReplacementSpec(config, spec, context, NodeRole.WORKER));
    }

    @Override
    public Promise<Unit> provisionPlacementNode(AetherValue.CommunityPlacementOperationValue operation) {
        var epoch = tenure.current();

        if (epoch == 0) {
            return CapacityControlledLifecycle.AdmissionFailure.INACTIVE_AUTHORITY.promise();
        }

        var source = SourceName.sourceNameOrDefault(operation.targetSource());
        var context = buildProvisionContext(operation.targetNode(), NodeRole.WORKER, source);

        if (context.peers().or("").isEmpty()) {
            return CapacityControlledLifecycle.AdmissionFailure.NO_READY_PEERS.promise();
        }

        return configToProvisionFrom().flatMap(config -> placementSpec(config, source, context))
                                    .map(rendered -> operation.targetZone()
                                                              .map(zone -> rendered.withPlacement(PlacementHint.zoneHint(zone)))
                                                              .or(rendered))
                                    .async()
                                    .fold(this::preparedPlacement)
                                    .flatMap(spec -> lifecycleManager.provisionNode(spec,
                                                                                    operation.sourceBinding()))
                                    .flatMap(instance -> recordPlacementProvision(instance,
                                                                                  operation.targetNode(),
                                                                                  source,
                                                                                  epoch));
    }

    private Promise<ProvisionSpec> preparedPlacement(Result<ProvisionSpec> result) {
        return result.onFailure(cause -> log.warn("Placement configuration refused: {}",
                                                  cause.message()))
                     .fold(_ -> CapacityControlledLifecycle.AdmissionFailure.INVALID_CONFIGURATION.promise(),
                           Promise::success);
    }

    private Promise<Unit> recordPlacementProvision(InstanceInfo instance, NodeId node, SourceName source, long epoch) {
        return whileCurrent(epoch,
                            PLACEMENT_PROVISION_CHAIN,
                            node,
                            HierarchyStateWriter.Refusal.INACTIVE::promise,
                            () -> putPlacementProvision(instance, node, source, epoch));
    }

    private Promise<Unit> putPlacementProvision(InstanceInfo instance, NodeId node, SourceName source, long epoch) {
        var writer = hierarchyWriter.get();
        var key = new AetherKey.NodePlacementKey(node);
        var observed = placementOf(instance, source);

        return writer.put(key,
                          writer.read().apply(key),
                          observed)
                     .flatMap(_ -> whileCurrent(epoch,
                                                PLACEMENT_PROVISION_CHAIN,
                                                node,
                                                () -> rememberPlacementProvision(instance, node, source)));
    }

    private Promise<Unit> rememberPlacementProvision(InstanceInfo instance, NodeId node, SourceName source) {
        recordProvisionedReplacement(instance, node, NodeRole.WORKER, source, FIRST_STATEMENT);
        provisionedRoleIntents.put(node, NodeRole.WORKER);
        recordedPlacements.put(node, placementOf(instance, source));

        return Promise.unitPromise();
    }

    private static AetherValue.NodePlacementValue placementOf(InstanceInfo instance, SourceName source) {
        return new AetherValue.NodePlacementValue(source.value(),
                                                  instance.observedZone(),
                                                  instance.id().value());
    }

    /// Nothing runs while the stored text cannot be read and no readable one was seen (#4398): which workers communities own is then unknown.
    private Promise<Unit> runWorkerReconcilePass(long epoch) {
        return configInForce().fold(_ -> Promise.unitPromise(), _ -> reconcileCommunitiesAndWorkers(epoch));
    }

    private Promise<Unit> reconcileCommunitiesAndWorkers(long epoch) {
        return communityPlacement.get()
                                 .fold(Promise::unitPromise, CommunityPlacementReconciler::reconcile)
                                 .flatMap(_ -> clusterConfigReader.get()
                                                                  .fold(Promise::unitPromise,
                                                                        config -> reconcileWorkerEntries(config, epoch)));
    }

    private Promise<Unit> reconcileWorkerEntries(ClusterConfigValue config, long epoch) {
        var entries = config.desiredTopology().stream().filter(entry -> !entry.isCore()).toList();

        return ReconciliationBatch.reconcile(entries,
                                             4,
                                             TimeSpan.timeSpan(30).seconds(),
                                             entry -> reconcileWorkerEntry(ClusterName.maybeClusterName(config.clusterName()),
                                                                           entry,
                                                                           epoch),
                                             (entry, cause) -> log.warn("Worker inventory {}/{} deferred: {}",
                                                                        entry.sourceName(),
                                                                        entry.role(),
                                                                        cause.message()));
    }

    private Promise<Unit> reconcileWorkerEntry(Option<ClusterName> clusterName,
                                               AetherValue.TopologyEntry entry,
                                               long epoch) {
        var subject = workerSubject(entry.sourceName(), entry.role());

        if (!tenure.holds(epoch)) {
            return Promise.unitPromise();
        }

        return configInForce().option()
                            .flatMap(config -> workerJoins.begins(subject,
                                                                  nowMs(),
                                                                  ceilingOf(config,
                                                                            workerSourceName(entry)).millis()))
                            .fold(Promise::unitPromise,
                                  chain -> inspectWorkerEntry(clusterName, entry, epoch, chain).fold(_ -> Promise.success(workerJoins.ends(subject,
                                                                                                                                           chain))));
    }

    /// The chain of one entry (#2360). [ReconciliationBatch] stops waiting for it after its deadline, but it is the only one of its entry until its last
    /// step is over ([WorkerJoinWatch#begins]). Every wait in it is bounded by [#WORKER_STEP_WAIT], far below the join limit after which a chain without
    /// a step is replaced, so only a chain that can take no step any more is.
    private Promise<Unit> inspectWorkerEntry(Option<ClusterName> clusterName,
                                             AetherValue.TopologyEntry entry,
                                             long epoch,
                                             WorkerJoinWatch.Chain chain) {
        // Renders an unresolvable persisted name as the EMPTY selector value, byte-identical to the
        // historical `.or("")` — the KV `ClusterConfigValue.clusterName` is a `String` written by the
        // bootstrap parser (which validated it), so the empty case is unreachable in practice and is
        // kept only so this pass cannot change which instances it counts.
        var filter = Map.of("aether-cluster",
                            clusterName.map(ClusterName::value).or(""),
                            "aether-source",
                            entry.sourceName(),
                            "aether-role",
                            entry.role());

        return answeredInTime(called(() -> lifecycleManager.listInstances(filter))).flatMap(actual -> whileCurrent(epoch,
                                                                                                                   WORKER_LISTING_CHAIN,
                                                                                                                   entry,
                                                                                                                   Promise::unitPromise,
                                                                                                                   () -> placeThenApply(WorkerPass.workerPass(entry,
                                                                                                                                                              actual,
                                                                                                                                                              epoch,
                                                                                                                                                              chain))))
                             .onFailure(cause -> log.warn("CTM: worker reconcile for {}/{} failed: {}",
                                                          entry.sourceName(),
                                                          entry.role(),
                                                          cause.message()))
                             .fold(_ -> Promise.unitPromise());
    }

    /// What one chain works with: the entry it began for, its one listing, its tenure and itself.
    private record WorkerPass(AetherValue.TopologyEntry entry,
                              List<InstanceInfo> actual,
                              long epoch,
                              WorkerJoinWatch.Chain chain) {
        static WorkerPass workerPass(AetherValue.TopologyEntry entry,
                                     List<InstanceInfo> actual,
                                     long epoch,
                                     WorkerJoinWatch.Chain chain) {
            return new WorkerPass(entry, actual, epoch, chain);
        }
    }

    private Promise<Unit> placeThenApply(WorkerPass pass) {
        return answeredInTime(recordWorkerPlacement(pass.entry(), pass.actual(), pass.epoch())).flatMap(_ -> applyWorkerDelta(pass));
    }

    /// A call that throws instead of answering is a refused one: the marks set before it end with its answer.
    private static <T> Promise<T> called(ThrowingFn0<Promise<T>> call) {
        return Result.lift(call).fold(Cause::promise, answer -> answer);
    }

    /// Bounds the wait, not the call: the timeout ends a promise derived from `call`.
    private static <T> Promise<T> answeredInTime(Promise<T> call) {
        return call.map(answer -> answer)
                   .timeout(WORKER_STEP_WAIT);
    }

    private Promise<Unit> recordWorkerPlacement(AetherValue.TopologyEntry entry,
                                                List<InstanceInfo> actual,
                                                long epoch) {
        var observations = new java.util.HashMap<NodeId, AetherValue.NodePlacementValue>();

        for (var instance : actual) {
            instance.nodeId()
                    .flatMap(id -> NodeId.nodeId(id).option())
                    .onPresent(id -> observations.put(id,
                                                      new AetherValue.NodePlacementValue(entry.sourceName(),
                                                                                         instance.observedZone(),
                                                                                         instance.id().value())));
        }

        observations.entrySet()
                    .removeIf(entryValue -> entryValue.getValue()
                                                      .equals(recordedPlacements.get(entryValue.getKey())));
        var writer = hierarchyWriter.get();
        var mutations = observations.entrySet()
                                    .stream()
                                    .map(observation -> {
                                             AetherKey key = new AetherKey.NodePlacementKey(observation.getKey());

                                             return new KVCommand.Mutation<AetherKey, AetherValue>(key,
                                                                                                   writer.read()
                                                                                                         .apply(key),
                                                                                                   Option.some(observation.getValue()));
                                         })
                                    .toList();

        return writer.commit(mutations,
                             List.of())
                     .flatMap(_ -> whileCurrent(epoch,
                                                PLACEMENT_RECORD_CHAIN,
                                                entry,
                                                () -> rememberPlacements(observations, actual)));
    }

    /// The placements this tenure has just committed, held in memory; and, for each, the statement the replaced tenure may never have made (G2,
    /// C-CTM4138-1.am2 (3)): an instance of a worker topology entry has a committed [AetherKey.NodePlacementKey] only if it is a placed worker, so the
    /// provisioned-replacement line is stated again for it, source kept, tagged [#RE_DERIVED_STATEMENT], and the role intent is rebuilt as WORKER. The
    /// statement is made by the first pass of a tenure to record the node: [#recordedPlacements] is emptied at activation, and a provision of this tenure
    /// ([#rememberPlacementProvision]) records its own placement, so a node it stated is not stated twice. No new KV value.
    private Promise<Unit> rememberPlacements(Map<NodeId, AetherValue.NodePlacementValue> observations,
                                             List<InstanceInfo> actual) {
        recordedPlacements.putAll(observations);
        actual.forEach(instance -> restateProvision(instance, observations));

        return Promise.unitPromise();
    }

    @Contract
    private void restateProvision(InstanceInfo instance, Map<NodeId, AetherValue.NodePlacementValue> observations) {
        instance.nodeId()
                .flatMap(id -> NodeId.nodeId(id).option())
                .filter(observations::containsKey)
                .onPresent(node -> restateProvision(instance,
                                                    node,
                                                    observations.get(node)));
    }

    @Contract
    private void restateProvision(InstanceInfo instance, NodeId node, AetherValue.NodePlacementValue placement) {
        recordProvisionedReplacement(instance,
                                     node,
                                     NodeRole.WORKER,
                                     SourceName.sourceNameOrDefault(placement.sourceName()),
                                     RE_DERIVED_STATEMENT);
        provisionedRoleIntents.put(node, NodeRole.WORKER);
        restateRoleMismatch(node);
    }

    /// The intent the replaced tenure held is rebuilt after the activation's replay of role mismatches ([#rederiveRoleMismatches]) already ran, so a node
    /// membership tracks is compared here, once, against what it advertises now.
    @Contract
    private void restateRoleMismatch(NodeId node) {
        if (liveness.trackedMembers().get().contains(node)) {
            checkAdvertisedRole(node,
                                liveness.advertisedRole().apply(node),
                                "activation replay");
        }
    }

    @Override
    public Result<Boolean> usesExplicitCommunities() {
        return configInForce().map(ClusterTopologyManagerRecord::declaresCommunities);
    }

    private static boolean declaresCommunities(Option<ClusterBootstrapConfig> stored) {
        return stored.filter(config -> !config.communities()
                                              .isEmpty())
                     .isPresent();
    }

    /// The steps of one chain, one after the other, until there is none left (#2360).
    private Promise<Unit> applyWorkerDelta(WorkerPass pass) {
        var over = Promise.<Unit> promise();

        takeWorkerSteps(pass, 0, over);

        return over;
    }

    /// Steps that are answered at once are taken in a loop, not one inside the other: an entry may miss thousands of workers.
    @Contract
    private void takeWorkerSteps(WorkerPass pass, int first, Promise<Unit> over) {
        var step = first;
        var action = nextWorkerAction(pass, step);

        while (action.filter(Promise::isResolved).isPresent()) {
            step++;
            action = nextWorkerAction(pass, step);
        }

        var next = step + 1;

        action.onPresent(unanswered -> unanswered.onResult(_ -> takeWorkerSteps(pass, next, over)))
              .onEmpty(() -> over.succeed(unit()));
    }

    /// The next step of the chain, none when it is over (#2360, C-2360-JOIN). Each terminate and each create is decided from the capacity observed directly
    /// before it: membership, the capacity ledger, the committed entry and the auto-heal switch are read again for every step; only the listing `actual`
    /// is the one of this chain. A step that is refused or not answered in time holds its own slot, and the next step goes on with the others.
    private Option<Promise<Unit>> nextWorkerAction(WorkerPass pass, int step) {
        var entry = pass.entry();
        var subject = workerSubject(entry.sourceName(), entry.role());
        // A stale or inactive pass never asks: it must not write into a newer activation's answers (the leader change cleared them, and the
        // evaluated pass of the new activation answers for itself). A chain that was replaced takes no step either.
        if (!tenure.holds(pass.epoch()) || !workerJoins.goesOn(subject, pass.chain(), nowMs())) {
            return Option.none();
        }

        if (!stillCommitted(entry)) {
            return Option.none();
        }
        // Read again for each step, as the entry is. Unknown (#4398): the chain ends, and the subject is neither acted on nor surrendered.
        return configInForce().option()
                            .flatMap(config -> nextWorkerAction(config, pass, subject, step));
    }

    private Option<Promise<Unit>> nextWorkerAction(Option<ClusterBootstrapConfig> config,
                                                   WorkerPass pass,
                                                   String subject,
                                                   int step) {
        var entry = pass.entry();

        if (entry.role().equals(NodeRole.WORKER.value()) && declaresCommunities(config)) {
            surrenderWorkerSubject(entry);

            return Option.none();
        }

        var capacity = workerCapacity(config, entry, pass.actual());

        capacity.noLongerHeld().forEach(this::raiseSlotReopened);
        capacity.newlyHeld()
                .forEach((replacement, original) -> raiseNeverJoined(replacement,
                                                                     original,
                                                                     capacity.lost().containsKey(replacement)));
        var delta = capacity.missing(entry.count());
        var pending = delta != 0 || !capacity.expired().isEmpty();
        // Asked on every pass, delta zero included (#3358): a hold raised for a deficit or surplus that is gone closes here.
        var held = scalingHeld(subject, ScalingAsker.WORKER_DELTA, pending);

        if (!pending || held) {
            return Option.none();
        }

        log.info("CTM: worker topology {}/{} — desired={}, capacity={} (listed={}), never joined={}, kept={}, lost={}, {} {}",
                 entry.sourceName(),
                 entry.role(),
                 entry.count(),
                 capacity.counted(),
                 pass.actual().size(),
                 capacity.expired(),
                 capacity.kept().keySet(),
                 capacity.lost().keySet(),
                 delta >= 0
                 ? "provisioning"
                 : "terminating",
                 Math.abs(delta));

        return nextWorkerStep(entry, capacity, delta, pass.epoch(), step).map(action -> stepOver(entry, action));
    }

    /// The configuration changed under the chain: it ends, and the first pass after its end decides for the new entry.
    private boolean stillCommitted(AetherValue.TopologyEntry entry) {
        return clusterConfigReader.get()
                                  .filter(config -> config.desiredTopology()
                                                          .contains(entry))
                                  .isPresent();
    }

    /// An open slot is filled before an expired worker is terminated, so a slow termination does not delay it; the slot of an expired worker opens
    /// only when its termination is accepted.
    private Option<Promise<Unit>> nextWorkerStep(AetherValue.TopologyEntry entry,
                                                 WorkerCapacity capacity,
                                                 int delta,
                                                 long epoch,
                                                 int step) {
        if (capacity.open(entry.count()) > 0) {
            return Option.some(provisionWorker(entry, epoch, step));
        }

        return Option.from(capacity.expired().stream().min(Comparator.comparing(NodeId::id)))
                     .map(victim -> terminateExpired(entry, victim, epoch))
                     .orElse(() -> surplusStep(entry, capacity, -delta, epoch));
    }

    /// FER: a refused or unanswered step degrades to a slot that waits for the next pass. The watch records what happened to the node, so the slot is
    /// neither filled twice nor forgotten.
    private static Promise<Unit> stepOver(AetherValue.TopologyEntry entry, Promise<Unit> action) {
        return answeredInTime(action).onFailure(cause -> log.warn("CTM: a step of worker topology {}/{} is not done, its slot waits: {}",
                                                                  entry.sourceName(),
                                                                  entry.role(),
                                                                  cause.message()))
                             .fold(_ -> Promise.unitPromise());
    }

    /// The capacity of one worker entry (#2360): membership and the capacity ledger decide, the listing only says which nodes exist.
    private WorkerCapacity workerCapacity(Option<ClusterBootstrapConfig> config,
                                          AetherValue.TopologyEntry entry,
                                          List<InstanceInfo> actual) {
        var source = workerSourceName(entry);

        return workerJoins.observe(workerSubject(entry.sourceName(), entry.role()),
                                   List.of(entry, sourceProfile(config, source)),
                                   entry.count(),
                                   workerSighting(entry, source, actual),
                                   nowMs(),
                                   ceilingOf(config, source).millis());
    }

    private WorkerJoinWatch.Sighting workerSighting(AetherValue.TopologyEntry entry,
                                                    SourceName source,
                                                    List<InstanceInfo> actual) {
        var listed = actual.stream()
                           .flatMap(instance -> instance.nodeId()
                                                        .stream())
                           .flatMap(id -> NodeId.nodeId(id)
                                                .option()
                                                .stream())
                           .collect(Collectors.toUnmodifiableSet());
        var replacements = nodeReplacements.get();
        var ownedElsewhere = new HashSet<>(replacements.surgeReplacements());

        ownedElsewhere.addAll(replacements.retirementProtected());

        return WorkerJoinWatch.Sighting.sighting(listed,
                                                 workerReservations(entry, source),
                                                 liveness.countedMembers().get(),
                                                 liveness.trackedMembers().get(),
                                                 WorkerJoinWatch.joinedBefore(hierarchyWriter.get().read()),
                                                 ownedElsewhere);
    }

    /// The unreleased reservations of the entry. One first met in a listing carries no role and may be a core's, so it is taken only for a node
    /// this entry has met or whose advertised role is the entry's.
    private Map<NodeId, AetherValue.CapacityReservationPhase> workerReservations(AetherValue.TopologyEntry entry,
                                                                                 SourceName source) {
        var subject = workerSubject(entry.sourceName(), entry.role());
        var reserved = new HashMap<>(lifecycleManager.allocatedNodes(entry.role(), source));

        lifecycleManager.allocatedNodes("", source)
                        .entrySet()
                        .stream()
                        .filter(allocation -> workerJoins.met(subject,
                                                              allocation.getKey()) || advertises(allocation.getKey(),
                                                                                                 entry.role()))
                        .forEach(allocation -> reserved.put(allocation.getKey(),
                                                            allocation.getValue()));

        return reserved;
    }

    private boolean advertises(NodeId node, String role) {
        return liveness.advertisedRole()
                       .apply(node)
                       .filter(role::equalsIgnoreCase)
                       .isPresent();
    }

    private static Option<SourceProfile> sourceProfile(Option<ClusterBootstrapConfig> stored, SourceName source) {
        return stored.flatMap(config -> Option.option(config.sources().get(source.value())));
    }

    @Contract
    private void raiseNeverJoined(NodeId replacement, NodeId original, boolean lost) {
        if (lost) {
            raiseLostEarly(replacement, original);
        } else {
            raiseKept(replacement, original);
        }
    }

    @Contract
    private void raiseKept(NodeId kept, NodeId original) {
        OperatorWarnings.raise(log,
                               warningSink.get(),
                               OperatorWarningCode.WORKER_NEVER_JOINED,
                               kept.id(),
                               "Worker {} never joined, and neither did {}, which it replaced: {} is kept for inspection and its slot is not filled again. It opens when the worker joins, when you remove its instance, when you run aether cluster clear-unconfirmed {} --instance <id> --force while the instance still runs, or when its topology entry (the worker count included) or its source's configuration changes",
                               kept.id(),
                               original.id(),
                               kept.id(),
                               kept.id());
    }

    @Contract
    private void raiseLostEarly(NodeId lost, NodeId original) {
        OperatorWarnings.raise(log,
                               warningSink.get(),
                               OperatorWarningCode.WORKER_NEVER_JOINED,
                               lost.id(),
                               "Worker {} disappeared and never joined, and neither did {}, which it replaced: the slot is not filled again. It opens when you run aether cluster clear-unconfirmed {} --instance <id>, when other workers fill the count, or when its topology entry (the worker count included) or its source's configuration changes",
                               lost.id(),
                               original.id(),
                               lost.id());
    }

    @Contract
    private void raiseSlotReopened(NodeId kept) {
        OperatorWarnings.raise(log,
                               warningSink.get(),
                               OperatorWarningCode.WORKER_NEVER_JOINED_RESOLVED,
                               kept.id(),
                               "Worker {} no longer holds its slot: it joined, is gone, was cleared by an operator, other workers fill the count, or its topology entry or the configuration of its source changed",
                               kept.id());
    }

    private Promise<Unit> terminateExpired(AetherValue.TopologyEntry entry, NodeId victim, long epoch) {
        var askedMs = nowMs();

        workerJoins.terminating(workerSubject(entry.sourceName(), entry.role()),
                                victim,
                                askedMs);

        return terminateNeverJoined(entry, victim, askedMs, epoch);
    }

    private Promise<Unit> terminateSurplus(AetherValue.TopologyEntry entry, NodeId victim, long epoch) {
        var askedMs = nowMs();

        workerJoins.dismissing(workerSubject(entry.sourceName(), entry.role()),
                               victim,
                               askedMs);

        return terminateNeverJoined(entry, victim, askedMs, epoch);
    }

    /// Ledger-based: a worker that never joined has no activation directive, so the retirement workflow refuses it.
    private Promise<Unit> terminateNeverJoined(AetherValue.TopologyEntry entry,
                                               NodeId victim,
                                               long askedMs,
                                               long epoch) {
        log.warn("CTM: worker {} of {}/{} never joined — terminating it", victim, entry.sourceName(), entry.role());

        return called(() -> lifecycleManager.terminateNode(victim, workerSourceName(entry))).fold(result -> terminationAnswered(entry,
                                                                                                                                victim,
                                                                                                                                askedMs,
                                                                                                                                epoch,
                                                                                                                                result));
    }

    /// Recorded when the answer comes, also after the chain stopped waiting; an answer to an earlier tenure is not recorded in this one's memory.
    private Promise<Unit> terminationAnswered(AetherValue.TopologyEntry entry,
                                              NodeId victim,
                                              long askedMs,
                                              long epoch,
                                              Result<Unit> result) {
        if (tenure.holds(epoch)) {
            workerJoins.terminationAnswered(workerSubject(entry.sourceName(), entry.role()),
                                            victim,
                                            askedMs,
                                            result.isSuccess());
        }

        return result.async();
    }

    /// With explicit communities the `worker` role is placed by the community path, so this pass owns no change to its subject: it answers
    /// "nothing pending" (#3358), closing a hold raised before the communities were declared.
    @Contract
    private void surrenderWorkerSubject(AetherValue.TopologyEntry entry) {
        scalingHeld(workerSubject(entry.sourceName(), entry.role()),
                    ScalingAsker.WORKER_DELTA,
                    false);
    }

    private Promise<Unit> provisionWorker(AetherValue.TopologyEntry entry, long epoch, int step) {
        var role = NodeRole.nodeRole(entry.role()).option().or(NodeRole.WORKER);
        var minted = mintWorkerNodeId(entry, step);

        workerJoins.creating(workerSubject(entry.sourceName(), entry.role()),
                             minted,
                             nowMs());

        return called(() -> provisionReplacement(minted,
                                                 Option.none(),
                                                 liveInstalledVoters(),
                                                 role,
                                                 workerSourceName(entry))).fold(result -> createAnswered(entry,
                                                                                                         minted,
                                                                                                         epoch,
                                                                                                         result));
    }

    private Promise<Unit> createAnswered(AetherValue.TopologyEntry entry,
                                         NodeId minted,
                                         long epoch,
                                         Result<ProvisionDisposition> result) {
        if (tenure.holds(epoch)) {
            workerJoins.createAnswered(workerSubject(entry.sourceName(), entry.role()),
                                       minted);
        }

        return result.mapToUnit()
                     .async();
    }

    /// The `aether/slice` boundary conversion for the worker path. [AetherValue.TopologyEntry] keeps a
    /// `String` source name by design — that module does not depend on this layer — so the deployment
    /// layer types it here, exactly as it already does for `role`. The TOTAL conversion is used rather
    /// than the validating factory because a topology entry is minted from a parsed config's source key
    /// and cannot be blank, and because a blank one must keep reaching the provider's fail-closed
    /// firewall check (which names this very fallback) instead of aborting the whole reconcile pass.
    private static SourceName workerSourceName(AetherValue.TopologyEntry entry) {
        return SourceName.sourceNameOrDefault(entry.sourceName());
    }

    /// Base36 leader-clock suffix: unique across passes, and LEXICOGRAPHICALLY LATER than any
    /// bootstrap-minted `<source>-<role>-<index>` sibling (digits sort before `r`), so
    /// newest-first surplus termination reaps cluster-provisioned workers before bootstrap ones.
    /// Leader-side only — never evaluated in the consensus applier, so the wall clock is safe here.
    private NodeId mintWorkerNodeId(AetherValue.TopologyEntry entry, int ordinal) {
        return NodeId.nodeId(entry.sourceName()
                            + "-" + entry.role()
                            + "-r" + Long.toString(clock.getAsLong(), 36)
                            + "-" + ordinal).unwrap();
    }

    /// Workers that never joined go first (#2360), through the ledger; only then are joined ones retired. An instance without a
    /// node-id label cannot be terminated through the node-id path and is not counted — pre-#579 orphans are the cloud reaper's
    /// job, not the reconciler's.
    private Option<Promise<Unit>> surplusStep(AetherValue.TopologyEntry entry,
                                              WorkerCapacity capacity,
                                              int surplus,
                                              long epoch) {
        var neverJoined = capacity.neverJoinedVictims(surplus, nodeReplacements.get());

        if (!neverJoined.isEmpty()) {
            return Option.some(terminateSurplus(entry, neverJoined.getFirst(), epoch));
        }

        var victims = capacity.joinedVictims(surplus, neverJoined, nodeReplacements.get());

        if (!victims.isEmpty()) {
            return Option.some(retireWorker(entry,
                                            NodeId.nodeId(victims.getFirst()).unwrap()));
        }

        if (surplus > 0) {
            log.debug("CTM: worker topology {}/{} — {} of the surplus is an unanswered or refused call, or an in-flight node replacement, not terminated",
                      entry.sourceName(),
                      entry.role(),
                      surplus);
        }

        return Option.none();
    }

    private Promise<Unit> retireWorker(AetherValue.TopologyEntry entry, NodeId victim) {
        workerJoins.retiring(workerSubject(entry.sourceName(), entry.role()),
                             victim);

        return communityPlacement.get()
                                 .fold(() -> Causes.cause("Worker retirement workflow is unavailable").promise(),
                                       placement -> called(() -> placement.requestRetirement(victim, entry)));
    }

    /// Newest first (REQ-SCALE-03 ordering by id: minted `-r<base36-clock>` ids sort after bootstrap
    /// `-<index>` ids, and later mints sort after earlier ones). #1543: a live replacement before
    /// `RETIRING_OLD` is surge, not surplus, so it shrinks the surplus instead of becoming its victim;
    /// an original due for retirement is taken first; and no node a live pairing protects is chosen.
    static List<String> surplusWorkerVictims(List<String> nodeIds, int surplus, NodeReplacementIndex replacements) {
        var surge = ids(replacements.surgeReplacements());
        var retiring = ids(replacements.retiringOriginals());
        var protectedIds = ids(replacements.retirementProtected());
        var counted = surplus - (int) nodeIds.stream().filter(surge::contains).count();
        var retiringFirst = nodeIds.stream().filter(retiring::contains).sorted();
        var newestFirst = nodeIds.stream()
                                 .filter(id -> !retiring.contains(id) && !protectedIds.contains(id))
                                 .sorted(Comparator.<String> naturalOrder().reversed());

        return Stream.concat(retiringFirst, newestFirst)
                     .limit(Math.max(0, counted))
                     .toList();
    }

    private static Set<String> ids(Set<NodeId> nodes) {
        return nodes.stream()
                    .map(NodeId::id)
                    .collect(Collectors.toUnmodifiableSet());
    }

    /// The replacement's spec with its rendered user-data (cloud sources) and its pinned image (docker sources) attached.
    private Result<ProvisionSpec> renderReplacementSpec(Option<ClusterBootstrapConfig> config,
                                                        ProvisionSpec spec,
                                                        ProvisionContext context,
                                                        NodeRole intendedRole) {
        return renderReplacementUserData(config, context, intendedRole).map(userData -> userData.map(spec::withUserData)
                                                                                                .or(spec))
                                        .map(rendered -> pinnedDockerImage(config, context, intendedRole).map(rendered::withImage)
                                                                          .or(rendered));
    }

    /// #1543 F2 (ruling 7f2f9d772): a DOCKER source's replacement boots the image its runtime profile pins at the committed
    /// `[cluster] version` (`repo:{version}`), so an upgrade replaces a container with one of the TARGET image instead of the
    /// provider's single configured image. Empty (the provider keeps its configured image) when there is no committed TOML, the
    /// source is not DOCKER or the role pins no image; the upgrade is refused at its start for a docker source that pins none.
    private static Option<String> pinnedDockerImage(Option<ClusterBootstrapConfig> stored,
                                                    ProvisionContext context,
                                                    NodeRole intendedRole) {
        return stored.flatMap(config -> sourceFor(config,
                                                  context.sourceName(),
                                                  intendedRole).filter(source -> source.type() == SourceType.DOCKER)
                                                 .flatMap(source -> NodeUserDataRenderer.pinnedImageFor(config,
                                                                                                        source,
                                                                                                        intendedRole)));
    }

    /// Render the replacement node's cloud-init user-data so a CTM-provisioned (cloud) replacement
    /// boots with the SAME identity a bootstrap-minted node receives — the new node-id, the LIVE
    /// PEERS list (not the dead seed peers baked into the static `[cloud...] user_data` blob), the
    /// cluster name + secret, the [ClusterIdentityEnv] allow-list and dev-mode posture — and the
    /// runtime payload for the node's runtime profile. WITHOUT this the Hetzner provider falls back
    /// to the static bootstrap blob (now-dead seed PEERS + stale identity) and the replacement
    /// never joins — the cloud-only auto-heal defect this method exists to close.
    ///
    /// Uses the SHARED [NodeUserDataRenderer] (also used by the CLI bootstrap path) so the two
    /// scripts cannot drift. The renderer inputs are reconstructed from the persisted cluster
    /// config (`ClusterConfigValue.tomlContent()`, re-parsed via [StoredClusterConfig]):
    /// the cloud [SourceProfile] backing `intendedRole` and the composed `aether.toml`. The
    /// cluster secret rides the [ClusterIdentityEnv] allow-list from the running node's env exactly
    /// as the renderer's `emitIdentityEnv` does, so it is not threaded here.
    ///
    /// Degrades to [Option#empty] (NO user-data → provider keeps its existing `config.userData()`
    /// fallback) when there is no committed TOML (the bootstrap seed), or no cloud source backs the role —
    /// non-cloud (Docker/forge) providers inject identity from the [ProvisionContext] directly and
    /// never consult user-data, so an absent render is correct there.
    private Result<Option<String>> renderReplacementUserData(Option<ClusterBootstrapConfig> stored,
                                                             ProvisionContext context,
                                                             NodeRole intendedRole) {
        return stored.fold(() -> Result.success(Option.none()),
                           config -> renderFromConfig(config, context, intendedRole));
    }

    private Result<Option<String>> renderFromConfig(ClusterBootstrapConfig config,
                                                    ProvisionContext context,
                                                    NodeRole intendedRole) {
        return sourceFor(config,
                         context.sourceName(),
                         intendedRole).toResult(Causes.cause("No configured source for replacement " + context.sourceName()
                                                                                                              .value()))
                        .flatMap(source -> source.type() == SourceType.CLOUD
                                           ? renderFromSource(config, source, context, intendedRole).map(Option::some)
                                           : Result.success(Option.none()));
    }

    private Result<String> renderFromSource(ClusterBootstrapConfig config,
                                            SourceProfile source,
                                            ProvisionContext context,
                                            NodeRole intendedRole) {
        return ReplacementNodeConfigComposer.compose(config,
                                                     source,
                                                     intendedRole,
                                                     clusterSecretFromEnv(),
                                                     sourceSshKeyIds(source.name()))
                                            .flatMap(composed -> resolvePlaceholders(composed,
                                                                                     config,
                                                                                     source.name(),
                                                                                     intendedRole))
                                            .map(composed -> NodeUserDataRenderer.render(config,
                                                                                         source,
                                                                                         intendedRole,
                                                                                         context.nodeId().or(""),
                                                                                         0,
                                                                                         clusterSecretFromEnv().or(""),
                                                                                         config.cluster().name(),
                                                                                         composed,
                                                                                         authorizedKeysFrom(config),
                                                                                         peersList(context)));
    }

    private List<Long> sourceSshKeyIds(SourceName source) {
        return resolvedLocalConfig.get()
                                  .flatMap(toml -> SourceCloudBindings.read(toml, source))
                                  .flatMap(binding -> Option.option(binding.compute().get("ssh_key_ids")))
                                  .map(ClusterTopologyManagerRecord::parseSshKeyIds)
                                  .or(List.of());
    }

    private static List<Long> parseSshKeyIds(String raw) {
        return Arrays.stream(raw.split(","))
                     .map(String::trim)
                     .filter(s -> !s.isEmpty())
                     .map(Number::parseLong)
                     .flatMap(result -> result.option()
                                              .stream())
                     .toList();
    }

    /// Resolve account-specific fields from the target source binding. A failed cloud render is
    /// a failed provision, never permission to reuse the leader's positional credentials/user-data.
    private Result<TomlDocument> resolvePlaceholders(TomlDocument composed,
                                                     ClusterBootstrapConfig config,
                                                     SourceName source,
                                                     NodeRole role) {
        return resolvedLocalConfig.get()
                                  .fold(() -> SourceCloudBindings.resolveOverlayFromConfig(composed,
                                                                                           config,
                                                                                           source,
                                                                                           role),
                                        local -> SourceCloudBindings.resolveOverlay(composed, local, source, role));
    }

    /// Operator SSH public keys persisted into the cluster config TOML at bootstrap formation
    /// (`[infrastructure.ssh] authorized_keys`). Threaded into the SHARED [NodeUserDataRenderer] so a
    /// CTM auto-heal replacement injects them into its cloud-init `authorized_keys` — giving the
    /// replacement VM the SAME operator SSH access a bootstrap-minted node receives, by the SAME
    /// user-data mechanism. Empty when the persisted TOML carries no keys (no `[infrastructure.ssh]`
    /// section or no `authorized_keys`), which leaves the rendered script free of an SSH block exactly
    /// as a keyless bootstrap would.
    private static List<String> authorizedKeysFrom(ClusterBootstrapConfig config) {
        return config.infrastructure()
                     .ssh()
                     .map(SshDeploymentConfig::authorizedKeys)
                     .or(List.of());
    }

    /// The [SourceProfile] named `sourceName`, when its role table declares `role`: looked up by name, whatever its type, and
    /// empty for a name the configuration does not hold or a source that does not declare the role.
    private static Option<SourceProfile> sourceFor(ClusterBootstrapConfig config,
                                                   SourceName sourceName,
                                                   NodeRole role) {
        return Option.option(config.sources().get(sourceName.value())).filter(source -> source.roles()
                                                                                              .containsKey(role));
    }

    /// Whether SOME cloud source declares the role (the first by name, only its presence is read: [#nodeIsCloudBacked]).
    private static Option<SourceProfile> cloudSourceFor(ClusterBootstrapConfig config, NodeRole role) {
        return Option.from(config.sources()
                                 .values()
                                 .stream()
                                 .filter(source -> source.type() == SourceType.CLOUD)
                                 .sorted(java.util.Comparator.comparing(source -> source.name()
                                                                                        .value()))
                                 .filter(source -> source.roles()
                                                         .containsKey(role))
                                 .findFirst());
    }

    /// The cluster secret as the running (leader) node sees it in its own environment — the same
    /// source the renderer's `emitIdentityEnv` reads it from (`AETHER_CLUSTER_SECRET_FILE` included, #828), so the secret baked into the
    /// replacement's `AETHER_CLUSTER_SECRET` matches the live cluster's.
    private static Option<String> clusterSecretFromEnv() {
        return clusterSecretFrom(System::getenv);
    }

    /// The same with the leader's environment supplied (`AETHER_CLUSTER_SECRET` or the file `AETHER_CLUSTER_SECRET_FILE` names, #828).
    static Option<String> clusterSecretFrom(Fn1<String, String> env) {
        return ClusterSecretSource.resolve(env).fold(_ -> Option.<String> none(), value -> value);
    }

    private static List<String> peersList(ProvisionContext context) {
        return context.peers()
                      .filter(peers -> !peers.isBlank())
                      .map(peers -> List.of(peers.split(",")))
                      .or(List.<String> of());
    }

    /// #148 — the provisioning circuit is OPEN when the consecutive-failure count has reached the
    /// cap AND the backoff window has not yet elapsed. A `0` backoff stamp (never-tripped / reset)
    /// can never gate. The window is `nowMs() < nextProvisioningAllowedMs`, so once it elapses a
    /// single probe provision is allowed; a fresh failure re-arms the window, a success (node
    /// joins → `onNodeReady` → `resetProvisioningCircuit`) clears it.
    private boolean provisioningCircuitOpen(SourceName sourceName) {
        return breakers.isOpen(sourceName.value(), MAX_CONSECUTIVE_PROVISIONING_FAILURES, nowMs());
    }

    /// #148 — record a provisioning failure: bump the consecutive-failure counter and, once the
    /// cap is reached, arm the backoff window (`provisioningTimeout`) during which further
    /// provisioning is suppressed. The counter is reset on the next real node-join / activation /
    /// phase-NORMAL / operator reset via [#resetProvisioningCircuit].
    @Contract
    private void recordProvisioningFailure(String source, Cause cause) {
        if (cause instanceof FleetInventoryInitializing) {
            return;
        }

        var failures = breakers.recordFailure(source,
                                              MAX_CONSECUTIVE_PROVISIONING_FAILURES,
                                              nowMs(),
                                              autoHealConfig.provisioningTimeout().millis());

        lastProvisionFailureRef.set(new LastProvisionFailure(cause.clientMessage(), nowMs()));
        if (failures >= MAX_CONSECUTIVE_PROVISIONING_FAILURES) {
            log.warn("CTM v2: provisioning circuit for source {} TRIPPED after {} consecutive failures — suspending provisioning for {}ms (last: {})",
                     source,
                     failures,
                     autoHealConfig.provisioningTimeout().millis(),
                     cause.message());
        } else {
            log.warn("CTM v2: provisioning failure {}/{} for source {} (last: {})",
                     failures,
                     MAX_CONSECUTIVE_PROVISIONING_FAILURES,
                     source,
                     cause.message());
        }
    }

    /// #1601: the live voters a new worker is seeded with — membership's counted core members (MEMBER + SUSPECT)
    /// narrowed to the installed voter set, the same live set the core auto-heal path passes. The installed
    /// voter set alone ([TopologyObserver#coreNodes] once voters are installed) carries no health, so a dead
    /// voter stayed in a new worker's PEERS until membership pruned its NodeInfo. Empty when liveness is
    /// unwired, which falls back to the liveness-filtered cold path in [#buildProvisionContext].
    private Set<NodeId> liveInstalledVoters() {
        var installed = observer.coreNodes();

        return liveness.coreCountedMembers()
                       .get()
                       .stream()
                       .filter(installed::contains)
                       .collect(Collectors.toUnmodifiableSet());
    }

    /// Build the PEERS string from the LIVE member set: `self` first (always present — the
    /// leader is alive by definition), then each resolvable member's `nodeId:host:port` entry.
    /// Members that fail to resolve via `observer.get` (e.g., a just-killed hostname whose
    /// `NodeInfo` is gone) are dropped, and `self` is de-duplicated. An empty result signals
    /// the caller to fall back to the topology-derived seed.
    private String liveMemberPeers(Set<NodeId> clusterMembers) {
        if (clusterMembers.isEmpty()) {
            return "";
        }

        var selfEntry = formatPeerEntry(observer.self());
        var remoteEntries = clusterMembers.stream()
                                          .flatMap(nodeId -> observer.get(nodeId)
                                                                     .stream())
                                          .map(ClusterTopologyManagerRecord::formatPeerEntry)
                                          .filter(entry -> !entry.equals(selfEntry));

        return Stream.concat(Stream.of(selfEntry),
                             remoteEntries)
                     .distinct()
                     .collect(Collectors.joining(","));
    }

    /// Membership v2 / B5b — drain a specific node via the graceful v2 DRAIN-command path.
    ///
    /// Enqueues `targetNodeId` into the leader's `DrainCommandRegistry` (through `drainSink`) so
    /// the leader's outbound cluster-sync ping carries the target in its global `drainNodes` set,
    /// which self-drains (finishes in-flight requests) via its `DrainProcedure`. A grace-terminate
    /// backstop is scheduled after `autoHealConfig.provisioningTimeout()`: it calls
    /// `lifecycleManager.terminateNode(target)` to reap the container (prevents Docker
    /// restart-loop / cloud lingering when the target never self-exits) — for a surplus-trim `reason`
    /// only when [#graceReapVerdict] still allows it (#1050) — AND clears the target from the registry
    /// (`drainCommandClear`). Returns on the enqueue (the drain itself proceeds asynchronously via the
    /// heartbeat + backstop).
    ///
    /// #1543: a SURPLUS trim of a node a live replacement pairing protects is refused — the `LeaderReconciler`
    /// surplus drain picks a fresh ephemeral core first, which is exactly the +1 replacement. Non-surplus
    /// reasons are not gated by the pairing: a never-joined zombie (`JOIN_GRACE_REAP`) has no other reaper.
    ///
    /// #3626: the refusals are one table, ordered by specificity: the voter-handoff refusal (it resolves itself), then the
    /// replacement pairing, then, in [#decideDrain], the leader's own id. A leader that is still a voter is therefore told
    /// that its retirement awaits the voter handoff, never told to stop its process. Nothing is recorded as pending, no DEPARTING
    /// is raised and no grace-terminate backstop is scheduled for a refused target.
    @Override
    public Promise<Unit> drainNode(NodeId targetNodeId, DrainReason reason) {
        return actOn(decideDrain(targetNodeId, reason), targetNodeId, false);
    }

    /// Rule M (#3754): the decision of a drain, one step under the monitor that returns a value and calls nothing out. The gates
    /// are read, a self-drain is refused before any round, an existing DRAIN entry is joined (the first call's reason stands),
    /// an EVICTION entry is raised to DRAIN with this call's reason and joined, and otherwise a new DRAIN attempt is put.
    private synchronized DrainDecision decideDrain(NodeId targetNodeId, DrainReason reason) {
        var e = tenure.current();

        return drainRefusalIn(e, targetNodeId, reason).<DrainDecision> map(Refused::refused)
                             .or(() -> joinOrPutDrain(targetNodeId, reason, e));
    }

    /// #3439: the ONE answer to "may this node be drained now", the table [#drainNode] refuses by and the surplus selection asks before it picks
    /// a victim: a node this answers for is never selected, and is refused here if it is asked for anyway. In order: the manager is not
    /// active, the voter handoff the node's retirement awaits, the replacement pairing a surplus trim must not break, the leader's own id.
    @Override
    public Option<Cause> drainRefusal(NodeId targetNodeId, DrainReason reason) {
        return drainRefusalIn(tenure.current(), targetNodeId, reason);
    }

    /// [#drainRefusal] on the tenure `e` its decision captured: `e == 0` is the manager not being active.
    private Option<Cause> drainRefusalIn(long e, NodeId targetNodeId, DrainReason reason) {
        if (e == 0 || retirementRefusal.get().apply(targetNodeId).isPresent()) {
            return Option.some(RETIREMENT_AWAITS_VOTER_HANDOFF);
        }

        if (reason.isSurplusTrim() && nodeReplacements.get().retirementProtected().contains(targetNodeId)) {
            return Option.some(PAIRED_IN_NODE_REPLACEMENT);
        }

        return targetNodeId.equals(observer.self().id())
               ? Option.some(new LeaderCannotDrainItself(targetNodeId))
               : Option.none();
    }

    private DrainDecision joinOrPutDrain(NodeId targetNodeId, DrainReason reason, long e) {
        return Option.option(pendingDrains.get(targetNodeId))
                     .<DrainDecision> map(existing -> joinDrain(targetNodeId, existing, reason))
                     .or(() -> putAttempt(targetNodeId,
                                          DrainAttempt.Kind.DRAIN,
                                          Option.some(reason),
                                          e));
    }

    private DrainDecision joinDrain(NodeId targetNodeId, DrainAttempt existing, DrainReason reason) {
        return Join.join(existing.kind() == DrainAttempt.Kind.EVICTION
                         ? raiseToDrain(targetNodeId, existing, reason)
                         : existing);
    }

    /// The only change of an entry's kind, and it goes one way: same `seq`, `epoch` and `outcome`, so the opener's gate, failure
    /// untrack and grace timer still own the entry. Called under the monitor.
    private DrainAttempt raiseToDrain(NodeId targetNodeId, DrainAttempt eviction, DrainReason reason) {
        var raised = eviction.withKind(DrainAttempt.Kind.DRAIN).withReason(reason);

        pendingDrains.put(targetNodeId, raised);

        return raised;
    }

    /// Puts a new attempt: the map is the only place a pending drain or eviction exists. Called under the monitor.
    private DrainDecision putAttempt(NodeId targetNodeId, DrainAttempt.Kind kind, Option<DrainReason> reason, long e) {
        var entry = DrainAttempt.drainAttempt(kind,
                                              reason,
                                              e,
                                              drainSeq.incrementAndGet(),
                                              AcceptId.acceptId(UUID.randomUUID()),
                                              Promise.promise());

        pendingDrains.put(targetNodeId, entry);

        return Open.open(entry);
    }

    /// The action a decision names, after the monitor is released. R6-1: every `sink.request` this manager makes is the one of
    /// an attempt its own decision put, and carries that attempt's gate; nothing here calls `drainNode` or `evict`.
    private Promise<Unit> actOn(DrainDecision decision, NodeId targetNodeId, boolean retryable) {
        return switch (decision) {
            case Refused refused -> refused.cause().promise();
            case Join join -> join.entry().outcome();
            case Open open -> runAttempt(targetNodeId, open.entry(), retryable);
        };
    }

    private Promise<Unit> runAttempt(NodeId targetNodeId, DrainAttempt entry, boolean retryable) {
        log.info("CTM v2: {} requested (target={}, reason={}) — enqueuing DRAIN command",
                 entry.kind(),
                 targetNodeId,
                 entry.reason());

        return requestDrain(targetNodeId, entry, retryable).fold(result -> resolveAttempt(targetNodeId, entry, result));
    }

    /// One request of the sink under the attempt's gate. A retry is the same attempt (R6-1): an opener that may retry calls
    /// the sink once more with the same `seq`, so a cancel or a deactivation between the two answers `false` at the gate.
    private Promise<Unit> requestDrain(NodeId targetNodeId, DrainAttempt entry, boolean retryable) {
        return drainSink.request(targetNodeId,
                                 gateOf(targetNodeId, entry))
                        .fold(result -> retryOrKeep(result, targetNodeId, entry, retryable));
    }

    private Promise<Unit> retryOrKeep(Result<Unit> result, NodeId targetNodeId, DrainAttempt entry, boolean retryable) {
        return retryable && isApplyTimeout(result)
               ? requestDrain(targetNodeId, entry, false)
               : Promise.resolved(result);
    }

    private static boolean isApplyTimeout(Result<Unit> result) {
        return result.fold(cause -> cause instanceof ConsensusError.ApplyTimeout, _ -> false);
    }

    /// The failure row, then the resolution: a failed attempt is untracked by `seq` before its outcome is resolved, so a caller
    /// woken by the failure finds the map without it.
    private Promise<Unit> resolveAttempt(NodeId targetNodeId, DrainAttempt entry, Result<Unit> result) {
        return entry.outcome()
                    .resolve(result.onFailure(_ -> untrack(targetNodeId,
                                                           entry.seq())));
    }

    @Contract
    private synchronized void untrack(NodeId targetNodeId, long seq) {
        ownedAttempt(targetNodeId, seq).onPresent(entry -> endAttempt(targetNodeId, entry));
    }

    /// The end of an attempt that leaves the command in place (#2315): the entry goes and the sink releases what it held for the
    /// attempt, so an id is never kept for an attempt that no longer exists. An EVICTION leaves its command to the node's DEAD edge by
    /// design, so it is also handed over (G39): the sink forgets its id and ends nothing. A failed DRAIN is not handed over: the
    /// sink that holds its id ends the entry the request may have opened. Every other end clears the command, and `drainCommandClear`
    /// releases through the same holder. Called under the monitor.
    @Contract
    private void endAttempt(NodeId targetNodeId, DrainAttempt entry) {
        pendingDrains.remove(targetNodeId);
        drainSink.release(targetNodeId);
        switch (entry.kind()) {
            case DRAIN -> {}
            case EVICTION -> drainSink.handOver(targetNodeId, entry.acceptId());
        }
    }

    /// The entry of `targetNodeId` if it still belongs to the attempt `seq`. Identity is `seq`, never record equality; callers
    /// hold the monitor, so the check and the act are one step.
    private Option<DrainAttempt> ownedAttempt(NodeId targetNodeId, long seq) {
        return Option.option(pendingDrains.get(targetNodeId)).filter(entry -> entry.seq() == seq);
    }

    /// The gate of `attempt`: it names the attempt's one AcceptId (G37: minted where the attempt was put, never per request), answers
    /// whether the attempt still owns its target, and whether the calling thread holds this manager's monitor (the sink refuses a
    /// request made under it).
    private DrainGate gateOf(NodeId targetNodeId, DrainAttempt attempt) {
        return new DrainGate() {
            @Override
            public AcceptId attempt() {
                return attempt.acceptId();
            }

            @Override
            public boolean runIfOwned(Runnable write) {
                return acceptDrain(targetNodeId, attempt.seq(), write);
            }

            @Override
            public boolean ownerMonitorHeld() {
                return Thread.holdsLock(ClusterTopologyManagerRecord.this);
            }
        };
    }

    /// The gate's accept row (rule M): under the monitor the registry add runs, and then the kind **of the entry** decides: DRAIN
    /// arms the grace timer with the entry's reason, EVICTION removes the entry. A cancelled or deactivated attempt finds no entry
    /// and answers `false`, so no write happens.
    private synchronized boolean acceptDrain(NodeId targetNodeId, long seq, Runnable write) {
        return ownedAttempt(targetNodeId, seq).map(entry -> recordAccepted(entry, targetNodeId, write))
                           .isPresent();
    }

    private Unit recordAccepted(DrainAttempt entry, NodeId targetNodeId, Runnable write) {
        write.run();
        armOrRelease(entry, targetNodeId);

        return unit();
    }

    @Contract
    private void armOrRelease(DrainAttempt entry, NodeId targetNodeId) {
        switch (entry.kind()) {
            case DRAIN -> scheduleGraceTerminate(targetNodeId, entry.seq());
            case EVICTION -> endAttempt(targetNodeId, entry);
        }
    }

    @Override
    public Promise<Boolean> instanceListed(NodeId node, SourceName source) {
        if (lifecycleManager.externalNode(node)) {
            return Promise.success(false);
        }

        return lifecycleManager.instancesForNode(node, source)
                               .map(listed -> !listed.isEmpty())
                               .mapError(cause -> Causes.cause("instance of " + node.id() + ": " + cause.message()));
    }

    @Override
    public Promise<Unit> reapRetired(NodeId node, SourceName source, boolean seenBefore) {
        var e = tenure.current();

        return reapRetiredIn(e,
                             node,
                             e == 0
                             ? MarkRecord.NONE.attempt()
                             : asked(node, e),
                             source,
                             seenBefore);
    }

    /// [#reapRetired] on the tenure `e` its decision captured: a chain that already checked a tenure ([#reapOf], [#recheckMarked]) carries it
    /// here instead of reading again. `e == 0` is the manager not being active.
    /// `carried` is the attempt the chain read before it asked.
    private Promise<Unit> reapRetiredIn(long e, NodeId node, Attempt carried, SourceName source, boolean seenBefore) {
        if (!tenure.holds(e)) {
            log.debug("CTM: continuation of the reap listing of {} dropped — the tenure was replaced before the listing",
                      node);

            return Causes.cause("reap of " + node.id() + " needs the active topology manager").promise();
        }

        var refusal = retirementRefusal.get().apply(node);

        if (refusal.isPresent()) {
            return Causes.cause("reap of " + node.id() + " refused: " + refusal.unwrap()).promise();
        }

        if (lifecycleManager.externalNode(node)) {
            // An operator started this node: there is no provider instance of ours to list or terminate, on ANY path. It is confirmed by its
            // departure from the membership, and its capacity is then returned. Asked BEFORE the confirmed-reap memory: a committed EXTERNAL
            // reservation is a new incarnation of the id (an earlier one's was released), whatever the record remembers.
            return liveness.demonstrablyLive(node)
                   ? Causes.cause("external node " + node.id() + " has not left the membership yet").promise()
                   : releaseDeparted(e, node, carried);
        }

        if (marks.read(node).confirmed()) {
            return reapedAgain(node, carried);
        }

        return lifecycleManager.instancesForNode(node, source)
                               .flatMap(listed -> whileCurrent(e,
                                                               REAP_CHAIN,
                                                               node,
                                                               () -> reapListed(e,
                                                                                node,
                                                                                carried,
                                                                                source,
                                                                                listed,
                                                                                seenBefore)))
                               .flatMap(_ -> whileCurrent(e,
                                                          REAP_CHAIN,
                                                          node,
                                                          () -> confirmedUnlessJoined(node, carried)))
                               .mapError(cause -> isDrainHold(cause)
                                                  ? cause
                                                  : ReapFailed.reapFailed(node, cause));
    }

    /// The gate at the provider call answered "not yet" (#4761). It passes unwrapped, so that every caller can tell it from a failure.
    private static boolean isDrainHold(Cause cause) {
        return cause instanceof FenceFailure.DrainMayStillRun;
    }

    /// Row 5 of the am1 facts (C-CTM4138-1.am2 (4), mechanism: REORDER). The departure from the membership IS the confirmation of an EXTERNAL node, so its
    /// identity is retired BEFORE the release commit, in the step that read the departure: a release answered after the tenure was replaced leaves
    /// nothing undone. The retirement is idempotent ("a node holding neither key writes nothing"), so a retry of the reap repeats it harmlessly.
    private Promise<Unit> releaseDeparted(long e, NodeId node, Attempt carried) {
        retireConfirmedReap(node);

        return lifecycleManager.releaseExternal(node)
                               .flatMap(_ -> whileCurrent(e,
                                                          REAP_CHAIN,
                                                          node,
                                                          () -> departedConfirmed(node, carried)));
    }

    /// The first listing of [#reapRetiredIn] answered under the tenure the chain began under: a node that joined again meanwhile is left alone;
    /// otherwise what the listing showed is remembered, and an instance still to delete is terminated.
    Promise<Unit> reapListed(long e,
                             NodeId node,
                             Attempt carried,
                             SourceName source,
                             List<InstanceInfo> listed,
                             boolean seenBefore) {
        return marks.answered(node,
                              carried,
                              held -> held.listed(listed, seenBefore))
                    .fold(() -> listingRefused(e, node, carried, listed),
                          before -> listingApplied(e,
                                                   node,
                                                   source,
                                                   listed,
                                                   seenBefore || before.seen(),
                                                   before.attested()));
    }

    private Promise<Unit> listingApplied(long e,
                                         NodeId node,
                                         SourceName source,
                                         List<InstanceInfo> listed,
                                         boolean seen,
                                         boolean attested) {
        return allTerminated(listed)
               ? confirmedAbsent(node, listed, seen, attested)
               : terminateThenConfirm(e, node, source);
    }

    /// The attempt of the listing was ended while it was in flight. A node confirmed gone meanwhile is gone, unless the listing shows an instance the
    /// confirmation did not cover: then the confirmed node is asked about once more, under the attempt held now. An operator clear meanwhile and a listing
    /// that shows nothing to delete end the chain in silence; one that shows an instance fails it, and the re-check's failure path asks again
    /// ([#reapAfterClear]). Limit: a listing that FAILS after the clear also asks again, so it can warn and mark the node once more. Limit: the silent end
    /// retires nothing, so after an unforced clear the directive and the departure record of the node can stay; a forced clear removes them itself
    /// ([#retireForcedClear]).
    private Promise<Unit> listingRefused(long e, NodeId node, Attempt carried, List<InstanceInfo> listed) {
        var held = marks.read(node);

        if (held.joinedSince(carried)) {
            return Causes.cause("reap of " + node.id() + " abandoned: the node joined again while it was listing").promise();
        }

        if (!held.confirmed()) {
            return held.clearedSince(carried) && allTerminated(listed)
                   ? Promise.unitPromise()
                   : Causes.cause("reap of " + node.id() + " abandoned: its attempt was ended while it was listing").promise();
        }

        if (!held.showsNewInstance(listed)) {
            return Promise.unitPromise();
        }

        recheckConfirmedReap(node, e, held.attempt(), FAILED_REAP_RETRIES);

        return Causes.cause("reap of " + node.id() + " abandoned: a new instance was listed under the confirmed id").promise();
    }

    private Promise<Unit> confirmedUnlessJoined(NodeId node, Attempt carried) {
        // residual: identity retire left to #4226 (C-CTM4138-1.am3): a drop around this confirmation (row 7) leaves the retire to a retry of the reap's caller, which may not come.
        reapConfirmed(node, carried);

        return marks.read(node)
                    .joinedSince(carried)
               ? Causes.cause("reap of " + node.id() + " abandoned: the node joined again while it was terminating").promise()
               : Promise.unitPromise();
    }

    /// The chains [#whileCurrent] fences, named in its drop line ("continuation of the <chain> <subject> dropped") and in the failure it answers.
    private static final String REAP_CHAIN = "reap of";
    private static final String PLACEMENT_RECORD_CHAIN = "worker placement record of";
    private static final String PLACEMENT_PROVISION_CHAIN = "placement provision of";
    private static final String WORKER_LISTING_CHAIN = "worker listing of";
    /// How long the chain of a worker entry waits for one answer before it goes on with the other slots (#2360).
    private static final TimeSpan WORKER_STEP_WAIT = TimeSpan.timeSpan(30).seconds();
    private static final String ABSENCE_CHAIN = "absence check of";
    private static final String CLEAR_CHAIN = "operator clear of";

    /// #4138: the one fence of a continuation that follows an async step (a provider call, a KV write or commit, a timer) of the chain `chain` of
    /// `subject` (a node, or for the worker placement record its topology entry). The tenure `epoch` the chain began under is asked AFTER
    /// the step answered and BEFORE the continuation does anything: a provider call (reads included), a KV write, a memory write or an event. A
    /// manager deactivated and activated again since is a different tenure whose own replay owns the node, and the incarnation cannot stand in for
    /// it (see [#incarnation]: a join that came before the activation leaves both tenures on generation 0). A stale chain ends as a failure no one
    /// acts on: it is dropped, and its caller (when it has one) gets the plain failure naming the chain. The one chain that answers a REST caller is
    /// [#CLEAR_CHAIN]: its drops answer [UnconfirmedClearRefusal.TenureReplaced] through the overload that names the answer. The incarnation is asked
    /// separately, where a join between the step and its answer changes what the answer means ([#reapListed], [#reapRetiredIn]'s confirmation,
    /// [#reapUnconfirmed], [#operatorWarned]); the release of an EXTERNAL node is not one of them: its committed release is confirmed whatever joined
    /// meanwhile, the join's own compare-and-set decides what it keeps.
    /// The ONE named exception to "no effect after a drop" is W1 (C-CTM4138-1.am2): after the clear's OWN committed mark delete, [#afterClear] raises
    /// the CLEARED event even if the tenure was replaced (one event, no write, no provider call; the delete is durable, so the audit must not be lost with
    /// the tenure). No other site may do that.
    /// The result is a [Promise] only because the fence is a step of a chain; an effect-only continuation answers [Promise#unitPromise].
    private <T> Promise<T> whileCurrent(long epoch, String chain, Object subject, Supplier<Promise<T>> continuation) {
        return whileCurrent(epoch,
                            chain,
                            subject,
                            () -> Causes.cause(chain
                                              + " " + subjectName(subject)
                                              + " answered after the tenure was replaced: what it committed stands, the rest is left to the new tenure").promise(),
                            continuation);
    }

    /// The fence of [#whileCurrent] for a chain whose caller reads the answer, or whose drop is not a failure (a pass that simply ends): a stale
    /// continuation answers `dropped`, not the plain failure.
    private <T> Promise<T> whileCurrent(long epoch,
                                        String chain,
                                        Object subject,
                                        Supplier<Promise<T>> dropped,
                                        Supplier<Promise<T>> continuation) {
        if (tenure.holds(epoch)) {
            return continuation.get();
        }

        log.debug("CTM: continuation of the {} {} dropped — the tenure was replaced while a step was in flight",
                  chain,
                  subject);

        return dropped.get();
    }

    private static String subjectName(Object subject) {
        return subject instanceof NodeId node
               ? node.id()
               : String.valueOf(subject);
    }

    /// The confirmation of an EXTERNAL node, whose identity [#releaseDeparted] retired ahead of the release: closed without a second retirement.
    private Promise<Unit> departedConfirmed(NodeId node, Attempt carried) {
        reapClosed(node, carried, Option.none());

        return Promise.unitPromise();
    }

    /// The incarnation of `node` the manager is on: bumped by every join ([#forgetIncarnation]). A chain, an attempt or a retry that began under an
    /// earlier one does nothing to a later one, exactly as a chain of an earlier activation ([#tenure]) does nothing to a later activation:
    /// not terminate it, not confirm it, not re-arm against it, not mark it. The map is bounded by a leader tenure: it is emptied on activation,
    /// when every chain of the earlier activation is dropped anyway, and a decommissioned id is removed.
    private long incarnation(NodeId node) {
        return Option.option(incarnations.get(node)).or(0L);
    }

    private boolean sameIncarnation(NodeId node, long generation) {
        return incarnation(node) == generation;
    }

    /// #1111: an in-flight replacement the leader dropped is looked up by its node-id label and reaped. What was known of its instance decides what
    /// an EMPTY lookup means: [DroppedInstance#LISTED] and [DroppedInstance#CREATED] are handed to the confirmed reap (an instance the provider
    /// never listed stays unconfirmed, as for a retirement), [DroppedInstance#MAYBE] (a create that failed, so the instance may never have
    /// existed) is confirmed absent only by [#ABSENT_LISTINGS_TO_CONFIRM] consecutive successful empty listings with no instance recorded for the node, and
    /// then quietly: no mark, no event.
    /// A listing that fails goes to the confirmed reap, whose bounded retries end in the unconfirmed event, so a lookup that cannot be answered is
    /// never read as "absent".
    @Override
    public Unit reapDroppedReplacement(NodeId node, String reason, DroppedInstance knowledge) {
        var epoch = tenure.current();

        if (epoch == 0) {
            log.warn("CTM: in-flight replacement {} dropped ({}) but this is not the active topology manager; nothing is terminated here, the next activation's orphan replay owns the instance",
                     node,
                     reason);

            return unit();
        }
        // The attempt is read before the lookup, so a node that joins during it is not reaped by the answer.
        UnaryOperator<MarkRecord> known = knowledge == DroppedInstance.LISTED
                                          ? MarkRecord::asSeen
                                          : UnaryOperator.identity();
        var carried = asked(node, epoch, known).attempt();
        var generation = incarnation(node);
        var start = (Runnable)() -> reapUnlessLive(node, epoch, carried, REAP_LIVENESS_RECHECKS);

        Option.option(replacementSources.get(node))
              .orElse(() -> lifecycleManager.sourceOf(node))
              .fold(() -> {
                        log.warn("CTM: in-flight replacement {} dropped ({}): no compute source is known for it, so its instance id cannot be listed; terminating by node id",
                                 node,
                                 reason);
                        start.run();

                        return unit();
                    },
                    source -> lookUpDropped(node, source, reason, knowledge, epoch, generation, 1, 0, start));

        return unit();
    }

    /// Consecutive successful empty listings that confirm a failed create left no instance: the count of absent listings the reconciler needs
    /// to drop an in-flight entry whose instance was never listed (#1049), and of reap retries ([#FAILED_REAP_RETRIES]).
    static final int ABSENT_LISTINGS_TO_CONFIRM = FAILED_REAP_RETRIES;
    /// Consecutive failed lookups of a dropped failed create after which the check stops waiting and hands the drop to the confirmed reap (which
    /// ends in the unconfirmed event if the lookup still cannot be answered). Separate from the empty count: a failure is not an answer.
    static final int LOOKUP_FAILURES_TO_GIVE_UP = FAILED_REAP_RETRIES;

    /// One lookup of a dropped replacement. The WARN names source, node and instance id when the lookup finds the instance; it never says that no
    /// instance exists until [#ABSENT_LISTINGS_TO_CONFIRM] listings have shown none.
    private Unit lookUpDropped(NodeId node,
                               SourceName source,
                               String reason,
                               DroppedInstance knowledge,
                               long epoch,
                               long generation,
                               int absentListings,
                               int failedLookups,
                               Runnable start) {
        lifecycleManager.instancesForNode(node, source)
                        .fold(result -> whileCurrent(epoch,
                                                     REAP_CHAIN,
                                                     node,
                                                     () -> lookedUp(result,
                                                                    node,
                                                                    source,
                                                                    reason,
                                                                    knowledge,
                                                                    epoch,
                                                                    generation,
                                                                    absentListings,
                                                                    failedLookups,
                                                                    start)));

        return unit();
    }

    /// What the lookup of a dropped replacement answered, handled once the answer has passed the fence of [#whileCurrent] ([#lookUpDropped]).
    private Promise<Unit> lookedUp(Result<List<InstanceInfo>> result,
                                   NodeId node,
                                   SourceName source,
                                   String reason,
                                   DroppedInstance knowledge,
                                   long epoch,
                                   long generation,
                                   int absentListings,
                                   int failedLookups,
                                   Runnable start) {
        result.fold(cause -> lookupFailed(node,
                                          source,
                                          reason,
                                          knowledge,
                                          epoch,
                                          generation,
                                          absentListings,
                                          failedLookups,
                                          cause,
                                          start),
                    listed -> lookupAnswered(node,
                                             source,
                                             reason,
                                             knowledge,
                                             epoch,
                                             generation,
                                             absentListings,
                                             listed,
                                             start));

        return Promise.unitPromise();
    }

    /// A lookup that fails is neither an answer of "absent" nor the end of the check. While the instance may never have existed, the check keeps asking:
    /// a failure advances only the count of CONSECUTIVE failures (reset by any answer), and only when that count reaches
    /// [#LOOKUP_FAILURES_TO_GIVE_UP] is the drop handed to the confirmed reap, whose own retries end in the unconfirmed event. The empty count is
    /// neither advanced nor reset by a failure.
    private Unit lookupFailed(NodeId node,
                              SourceName source,
                              String reason,
                              DroppedInstance knowledge,
                              long epoch,
                              long generation,
                              int absentListings,
                              int failedLookups,
                              Cause cause,
                              Runnable start) {
        var failures = failedLookups + 1;

        if (knowledge == DroppedInstance.MAYBE && failures < LOOKUP_FAILURES_TO_GIVE_UP) {
            log.warn("CTM: in-flight replacement {} dropped ({}); source={}, the lookup of its instance failed ({}), {} of {} consecutive failures; asking again",
                     node,
                     reason,
                     source,
                     cause.message(),
                     failures,
                     LOOKUP_FAILURES_TO_GIVE_UP);
            SharedScheduler.schedule(() -> recheckAbsence(node,
                                                          source,
                                                          reason,
                                                          epoch,
                                                          generation,
                                                          absentListings,
                                                          failures,
                                                          start),
                                     failedReapInterval());

            return unit();
        }

        log.warn("CTM: in-flight replacement {} dropped ({}); source={}, the lookup of its instance failed ({}), so whether it exists is not known; the confirmed reap retries the lookup",
                 node,
                 reason,
                 source,
                 cause.message());
        start.run();

        return unit();
    }

    private Unit lookupAnswered(NodeId node,
                                SourceName source,
                                String reason,
                                DroppedInstance knowledge,
                                long epoch,
                                long generation,
                                int absentListings,
                                List<InstanceInfo> listed,
                                Runnable start) {
        if (!listed.isEmpty()) {
            log.warn("CTM: in-flight replacement {} dropped ({}); source={}, instanceIds={}; terminating",
                     node,
                     reason,
                     source,
                     listed.stream().map(instance -> instance.id()
                                                             .value()).toList());
            start.run();

            return unit();
        }

        if (knowledge != DroppedInstance.MAYBE) {
            log.warn("CTM: in-flight replacement {} dropped ({}); source={}, the provider lists no instance of it yet; the confirmed reap decides",
                     node,
                     reason,
                     source);
            start.run();

            return unit();
        }

        return confirmAbsence(node, source, reason, epoch, generation, absentListings, start);
    }

    private Unit confirmAbsence(NodeId node,
                                SourceName source,
                                String reason,
                                long epoch,
                                long generation,
                                int absentListings,
                                Runnable start) {
        if (absentListings >= ABSENT_LISTINGS_TO_CONFIRM) {
            return lifecycleManager.recordedInstance(node)
                                   .fold(() -> absenceConfirmed(node, source, reason, absentListings),
                                         recorded -> recordedNotAbsent(node, source, reason, recorded, start));
        }

        SharedScheduler.schedule(() -> recheckAbsence(node,
                                                      source,
                                                      reason,
                                                      epoch,
                                                      generation,
                                                      absentListings + 1,
                                                      0,
                                                      start),
                                 failedReapInterval());

        return unit();
    }

    private Unit absenceConfirmed(NodeId node, SourceName source, String reason, int absentListings) {
        replacementSources.remove(node);
        log.info("CTM: in-flight replacement {} dropped ({}): {} consecutive listings of source={}, {} ms apart, show no instance of it; treated as absent, nothing to terminate (an instance that appears later is left to the next activation's orphan replay)",
                 node,
                 reason,
                 absentListings,
                 source,
                 failedReapInterval().millis());

        return unit();
    }

    /// C-2146-ID for a dropped replacement: a reservation that still records an instance was not released on a proof by any of the listings, so they do not
    /// say it is absent. The confirmed reap decides, as for a lookup that found the instance; its bounded retries end in the unconfirmed event.
    private static Unit recordedNotAbsent(NodeId node,
                                          SourceName source,
                                          String reason,
                                          NodeLifecycleManager.RecordedInstance recorded,
                                          Runnable start) {
        log.warn("CTM: in-flight replacement {} dropped ({}); source={}, the provider lists no instance of it, but the instance recorded for it, {}, was not shown to be gone: not confirmed absent, the confirmed reap decides",
                 node,
                 reason,
                 source,
                 recorded.id());
        start.run();

        return unit();
    }

    @Contract
    private void recheckAbsence(NodeId node,
                                SourceName source,
                                String reason,
                                long epoch,
                                long generation,
                                int absentListings,
                                int failedLookups,
                                Runnable start) {
        whileCurrent(epoch,
                     ABSENCE_CHAIN,
                     node,
                     () -> absenceCheckStopped(node),
                     () -> sameIncarnation(node, generation)
                           ? lookedUpAgain(node, source, reason, epoch, generation, absentListings, failedLookups, start)
                           : absenceCheckStopped(node));
    }

    private Promise<Unit> absenceCheckStopped(NodeId node) {
        log.debug("CTM: absence check of dropped replacement {} stopped — deactivated, re-activated or joined since",
                  node);

        return Promise.unitPromise();
    }

    private Promise<Unit> lookedUpAgain(NodeId node,
                                        SourceName source,
                                        String reason,
                                        long epoch,
                                        long generation,
                                        int absentListings,
                                        int failedLookups,
                                        Runnable start) {
        lookUpDropped(node,
                      source,
                      reason,
                      DroppedInstance.MAYBE,
                      epoch,
                      generation,
                      absentListings,
                      failedLookups,
                      start);

        return Promise.unitPromise();
    }

    /// Idempotent per node INCARNATION: NodeRemoved and the drain-grace backstop both reap, and a reap confirmed once is not re-asked (and so cannot be
    /// reported as unconfirmed by a listing that, correctly, no longer shows the instance). A node that shows life again is a new incarnation whose
    /// join has not been seen yet ([#forgetIncarnation]): it is never confirmed gone.
    private Promise<Unit> reapedAgain(NodeId node, Attempt carried) {
        if (liveness.demonstrablyLive(node)) {
            return Causes.cause("node " + node.id() + " shows life again after a confirmed reap: not confirmed gone").promise();
        }

        reapConfirmed(node, carried);

        return Promise.unitPromise();
    }

    /// A listed instance that is not already TERMINATED (running, booting, or merely STOPPED: a stopped VM still bills and holds its slot)
    /// is terminated and the listing taken again. The terminate having been accepted, an empty or terminated listing is now gone; an
    /// instance still listed (a provider whose listing lags its delete) is a failure the caller retries, and the memory kept in
    /// the record ([MarkRecord#seen]) lets the retry call an empty listing gone.
    private Promise<Unit> terminateThenConfirm(long e, NodeId node, SourceName source) {
        // residual: identity retire left to #4226 (C-CTM4138-1.am3): a drop after the terminate was accepted (row 10) retires nothing; retire-before-terminate violates the nt98 ordering.
        return lifecycleManager.terminateNode(node, source)
                               .flatMap(_ -> whileCurrent(e,
                                                          REAP_CHAIN,
                                                          node,
                                                          () -> lifecycleManager.instancesForNode(node, source)))
                               .flatMap(after -> allTerminated(after)
                                                 ? recordedGone(node, after)
                                                 : stillListed(after));
    }

    /// An empty listing is absence only for an instance seen before, and only with the machine recorded for the node gone too ([#recordedGone]); a listing
    /// that shows only TERMINATED instances saw it just now. An operator's clear answers both: it asked about the recorded machine, or was forced past it.
    private Promise<Unit> confirmedAbsent(NodeId node, List<InstanceInfo> listed, boolean seen, boolean attested) {
        return attested
               ? Promise.unitPromise()
               : listed.isEmpty() && !seen
                 ? neverListed(node)
                 : recordedGone(node, listed);
    }

    /// C-2146-ID for the reap: an empty label listing alone does not say the machine is gone. The capacity boundary answered that listing by reading the
    /// recorded instance by id and releasing the reservation when it is gone, so a reservation that still records one was not proven gone: the machine
    /// runs, or the read of it failed. No provider call of its own.
    private Promise<Unit> recordedGone(NodeId node, List<InstanceInfo> listed) {
        return lifecycleManager.recordedInstance(node)
                               .filter(_ -> listed.isEmpty())
                               .fold(Promise::unitPromise,
                                     recorded -> recordedNotGone(node, recorded));
    }

    private static Promise<Unit> recordedNotGone(NodeId node, NodeLifecycleManager.RecordedInstance recorded) {
        return Causes.cause("the provider lists no instance of " + node.id()
                           + ", but the instance recorded for it, " + recorded.id()
                           + ", was not shown to be gone: not confirmed gone").promise();
    }

    private static Promise<Unit> neverListed(NodeId node) {
        return Causes.cause("the provider lists no instance of " + node.id()
                           + " and has never listed one (an unlabelled or unattributable VM, or a lagging listing): not confirmed gone").promise();
    }

    /// Nothing listed, or every listed instance TERMINATED. Anything else is NOT gone: provisioning, running, a status the provider could
    /// not state, and STOPPED/STOPPING (the providers map an off or exited machine to it, and it still bills).
    private static boolean allTerminated(List<InstanceInfo> instances) {
        return instances.stream()
                        .allMatch(instance -> instance.status() instanceof InstanceStatus.Terminated);
    }

    private static Promise<Unit> stillListed(List<InstanceInfo> instances) {
        return Causes.cause("still listed at the provider after terminate: " + instances.stream()
                                                                                        .map(instance -> instance.id()
                                                                                                                 .value()
                                                                                                        + " " + instance.status())
                                                                                        .toList()).promise();
    }

    /// Backstop reaper: after the grace period, decide the reap (for a surplus trim, through
    /// [#graceReapVerdict]) and clear the DRAIN command. Idempotent — `terminateNode` treats an instance
    /// that is already gone as done, and `drainCommandClear` no-ops on an absent target.
    @Contract
    private void scheduleGraceTerminate(NodeId targetNodeId, long seq) {
        SharedScheduler.schedule(() -> graceTerminate(targetNodeId, seq), autoHealConfig.provisioningTimeout());
    }

    /// Grace expiry. A non-surplus drain (`JOIN_GRACE_REAP`, `OPERATOR_COMMAND`) reaps as issued and never
    /// reads membership. A surplus trim is decided by [#surplusTrimGraceExpired]. The DRAIN command is
    /// cleared in every branch and LAST: a deposed issuer must not re-deliver a stale DRAIN if it later
    /// regains leadership, and clearing last makes the clear the completion signal of the whole backstop.
    @Contract
    private synchronized void graceTerminate(NodeId targetNodeId, long seq) {
        ownedAttempt(targetNodeId, seq).onPresent(entry -> reapOrAwaitDrainEnd(targetNodeId, entry));
    }

    /// #4761: the grace backstop of a non-surplus drain waits as the departed reap does ([#terminateDeparted], which covers the surplus
    /// trim). The entry stays pending while it waits, so a cancel still ends it and the expiry reads the same reason.
    @Contract
    private void reapOrAwaitDrainEnd(NodeId targetNodeId, DrainAttempt entry) {
        var nonSurplus = entry.reason().filter(reason -> !reason.isSurplusTrim()).isPresent();

        if (nonSurplus && orderedDrains.get().mayStillRun(targetNodeId)) {
            SharedScheduler.schedule(() -> graceTerminate(targetNodeId, entry.seq()), reapRecheckInterval());

            return;
        }

        reapOwned(targetNodeId, entry);
    }

    /// The one rc6 exception to rule M: the reap decision runs under the monitor. The timer carries only `(target, seq)`; the
    /// reason and the epoch are read from **the entry** the timer still owns, so a timer of a cancelled, failed or replaced
    /// attempt finds a different `seq` (or none) and does nothing.
    @Contract
    private void reapOwned(NodeId targetNodeId, DrainAttempt entry) {
        pendingDrains.remove(targetNodeId);
        if (tenure.holds(entry.epoch())) {
            entry.reason().onPresent(reason -> reapForReason(targetNodeId, reason, entry.epoch()));
        }

        drainCommandClear.accept(targetNodeId);
    }

    @Contract
    private void reapForReason(NodeId targetNodeId, DrainReason reason, long e) {
        if (reason.isSurplusTrim()) {
            surplusTrimGraceExpired(targetNodeId, reason, e);
        } else {
            reapDrainedNode(targetNodeId, reason, e);
        }
    }

    /// `e` is the tenure [#reapOwned] checked: the reap acts on it and on no other (one read per decision, #3413).
    @Contract
    private void reapDrainedNode(NodeId targetNodeId, DrainReason drainReason, long e) {
        if (!tenure.holds(e)) {
            log.debug("CTM: continuation of the drained reap of {} dropped — the tenure was replaced before its act",
                      targetNodeId);

            return;
        }
        // The attempt is read before the verdict, as in every reap ([#terminateDeparted]).
        var carried = asked(targetNodeId, e);

        markDirected(targetNodeId, drainReason);
        if (drainReason == DrainReason.JOIN_GRACE_REAP) {
            // The id was booted and never joined: evidence for a confirmed node's reap to look again ([#reuseEvidence]).
            reuseEvidence.add(targetNodeId);
        }

        retirementRefusal.get()
                         .apply(targetNodeId)
                         .onPresent(reason -> parkRefusedReap(targetNodeId, reason, e, carried))
                         .onEmpty(() -> terminateDrained(targetNodeId, e, carried));
    }

    @Contract
    private void terminateDrained(NodeId targetNodeId, long e, Attempt carried) {
        log.info("CTM v2: drain grace expired for {} — reaping container + clearing DRAIN command", targetNodeId);
        marks.continued(targetNodeId, carried, _ -> true, held -> held)
             .onPresent(attempt -> startDrainGraceChain(targetNodeId, e, attempt));
    }

    @Contract
    private void startDrainGraceChain(NodeId targetNodeId, long e, Attempt carried) {
        drainGraceChains.add(targetNodeId);
        confirmedReap(targetNodeId, e, carried, FAILED_REAP_RETRIES);
    }

    /// #1038: a retirement an operator or the replacement protocol asked for is a directed reap, not the cluster acting on its own, and is the
    /// only kind [#confirmedReap] does not hold while auto-heal is disabled. Every other drain reason that reaches the grace backstop
    /// (`JOIN_GRACE_REAP`, a never-joined zombie; the surplus trims) is the cluster's own decision and is held like a departed node's reap.
    /// The origin is recorded when the drain's grace expires, before the refusal check, and travels with the reap through a refusal retry and
    /// the unconfirmed re-check; the cluster's own reap ([#terminateDeparted]) replaces it.
    private void markDirected(NodeId nodeId, DrainReason reason) {
        if (reason == DrainReason.OPERATOR_COMMAND || reason == DrainReason.REPLACED) {
            directedReaps.add(nodeId);
        } else {
            directedReaps.remove(nodeId);
        }
    }

    /// R1′ — a surplus trim at grace expiry keys on the TARGET first. The membership inputs are read ONCE, so
    /// the decision and its log line cannot disagree (the #578-review Issue 9 discipline). A permitted reap
    /// still goes through [#reapUnlessLive], so evidence of life appearing at the last moment defers it.
    @Contract
    private void surplusTrimGraceExpired(NodeId targetNodeId, DrainReason reason, long e) {
        var issuerActive = tenure.holds(e);
        var counted = liveness.coreCountedMembers().get();
        var configured = liveness.configuredCoreCount().getAsInt();
        var targetLive = liveness.live(targetNodeId);
        var verdict = graceReapVerdict(issuerActive, targetLive, counted, configured, targetNodeId);

        if (verdict == GraceReapVerdict.REAP) {
            log.info("CTM v2: drain grace expired for {} (reason={}) — target not live, reaping container + clearing DRAIN command",
                     targetNodeId,
                     reason);
            reapUnlessLive(targetNodeId, e, asked(targetNodeId, e), REAP_LIVENESS_RECHECKS);
        } else {
            logReapSkipped(targetNodeId,
                           reason,
                           verdict,
                           remainingCoreMembers(counted, targetNodeId),
                           configured,
                           issuerActive);
        }
    }

    /// A refused surplus reap is dropped here, not retried — design-out, not recovery:
    /// - `TARGET_LIVE` keeps a live node; the DRAIN is withdrawn and the reconciler re-decides.
    /// - `NOT_LEADER` / `NOT_QUORUM_SAFE` leave a target that is not live to the activation replay
    ///   ([#scheduleActivationReplay]) of whichever CTM next activates. A deposed or minority view is never
    ///   trusted to reap, and the departure path (`NodeRemoved`) is not relied upon either, because the
    ///   projector can deliver it while every CTM is inactive.
    @Contract
    private void logReapSkipped(NodeId targetNodeId,
                                DrainReason reason,
                                GraceReapVerdict verdict,
                                int remaining,
                                int configured,
                                boolean issuerActive) {
        log.warn("CTM v2: drain grace expired for {} (reason={}) — reap SKIPPED: {} (issuerActive={}, coreCountedOtherThanTarget={}, configuredCoreCount={}); clearing DRAIN command only",
                 targetNodeId,
                 reason,
                 verdict,
                 issuerActive,
                 remaining,
                 configured);
    }

    /// #1050 — the outcome of re-checking a surplus drain at grace expiry. Everything but [#REAP] keeps
    /// the target.
    enum GraceReapVerdict {
        REAP,
        TARGET_LIVE,
        NOT_LEADER,
        NOT_QUORUM_SAFE
    }

    /// #1050 (R1′) — may a SURPLUS drain's grace-expiry reap still proceed? The drain was decided when the
    /// cluster had a surplus; by expiry nodes may have died, the target may have returned to service, or
    /// leadership may have moved. Checks, in order:
    /// 1. **Target live** — by liveness evidence ([MembershipLiveness#live]: raw SWIM HEALTHY/SUSPECTED, or the
    ///    active leader's transport connected), never by membership projection: never reaped, whoever is leader.
    ///    A DEPARTING target whose DRAIN was never delivered is live. A surplus trim never abruptly kills a live node.
    /// 2. **Leadership** — a deposed issuer never reaps.
    /// 3. **Quorum safety** — the counted members other than the target must hold `configured / 2 + 1` of a
    ///    KNOWN configured core size. An unknown size (`configured < 1`) is NOT quorum-safe (fail-closed).
    ///
    /// A deficit no longer blocks the reap: terminating a node that is not live removes no capacity.
    ///
    /// **Which count.** `coreCountedMembers` is the COUNTED projection (`MembershipFsm.coreCountedMembers`:
    /// role-scoped MEMBER + SUSPECT), not the strict MEMBER-only set and not the observed-reachability
    /// projection. It is the exact denominator the `LeaderReconciler` used to decide the drain and logs as
    /// `clusterMembershipCount` / `quorumSafe`, so a refused reap always agrees with the reconciler's own pass
    /// log at the same instant. Trade-off: a SUSPECT member that is really dying still counts toward quorum
    /// safety until its eviction backstop fires.
    /// Pure — the caller supplies the inputs it read once.
    static GraceReapVerdict graceReapVerdict(boolean issuerActive,
                                             boolean targetLive,
                                             Set<NodeId> coreCountedMembers,
                                             int configuredCoreCount,
                                             NodeId target) {
        if (targetLive) {
            return GraceReapVerdict.TARGET_LIVE;
        }

        if (!issuerActive) {
            return GraceReapVerdict.NOT_LEADER;
        }

        if (!quorumSafe(remainingCoreMembers(coreCountedMembers, target), configuredCoreCount)) {
            return GraceReapVerdict.NOT_QUORUM_SAFE;
        }

        return GraceReapVerdict.REAP;
    }

    private static int remainingCoreMembers(Set<NodeId> coreCountedMembers, NodeId target) {
        return (int) coreCountedMembers.stream()
                                       .filter(id -> !id.equals(target))
                                       .count();
    }

    /// Quorum safety of `members` against a KNOWN configured core size: `configured / 2 + 1`, the same
    /// simple-majority formula as `LeaderReconciler` and `QuorumLossDetector`. An unknown size
    /// (`configured < 1`) is never quorum-safe, so a missing or mis-wired configured count refuses every reap
    /// instead of permitting it.
    static boolean quorumSafe(int members, int configuredCoreCount) {
        return configuredCoreCount >= 1 && members >= configuredCoreCount / 2 + 1;
    }

    /// #1062 — bounded liveness re-checks before a reap. The interval is `provisioningTimeout /
    /// REAP_LIVENESS_RECHECKS` (5s at the 60s default), and the whole deferral is bounded by
    /// `provisioningTimeout`. Derived for the transport term only: a genuinely dead peer loses the leader's
    /// transport link within the zombie-link TTL (`pingInterval × 8`, 8s at defaults) or at SWIM's FAULTY
    /// disconnect. The SWIM term is NOT bounded by this window: a dead peer stays SUSPECTED for SWIM's
    /// suspicion window, `suspectTimeout × min(lhm + 1, 8) × min(max(1, ln(N + 1)), 3)` (`SwimProtocol`), which at
    /// LHM 4 and four alive peers is ~80s and at LHM 7 ~129s — past both the grace and the whole re-check budget.
    /// A reap that runs out of re-checks on SWIM life alone is therefore ABANDONED but not forgotten: the FAULTY
    /// edge that ends the suspicion window re-arms it ([#onSwimFaulty]). A node still SUSPECTED forever is never
    /// terminated — "not live" needs positive evidence.
    static final int REAP_LIVENESS_RECHECKS = 12;
    /// R4 — the activation replay only touches instances labelled with this role. Worker and spot
    /// instances are the worker reconcile's inventory, never this replay's.
    static final String CORE_ROLE_LABEL = "core";

    /// #1062 / R5 — reap `nodeId` only while it shows NO independent evidence of life
    /// ([MembershipLiveness#demonstrablyLive]). A genuinely departed node is reaped on the first check, adding
    /// no delay to a real death whose evidence has already cleared. Evidence of life defers the reap (WARN,
    /// with the evidence) and re-checks it, bounded by [#REAP_LIVENESS_RECHECKS]. A node still live when the
    /// re-checks run out is left alone — ABANDONED, and parked ([#park]) so the next SWIM FAULTY for it
    /// ([#onSwimFaulty]) re-arms the reap; a live node is never terminated. `epoch` is the activation the chain
    /// belongs to; a re-check finding another activation drops out ([#recheckDeferredReap]). `carried` is the attempt the chain began under: a
    /// chain whose attempt was ended (the node joined again) neither terminates nor parks ([MarkRecords#continued]).
    @Contract
    private void reapUnlessLive(NodeId nodeId, long epoch, Attempt carried, int rechecksLeft) {
        marks.continued(nodeId,
                        carried,
                        _ -> true,
                        held -> held.withParked(false))
             .onPresent(attempt -> reapOrDefer(nodeId, epoch, attempt, rechecksLeft))
             .onEmpty(() -> logEnded(nodeId));
    }

    /// The attempt is compared before the evidence of life is read, so a join in between shows as life.
    @Contract
    private void reapOrDefer(NodeId nodeId, long epoch, Attempt carried, int rechecksLeft) {
        if (!liveness.demonstrablyLive(nodeId)) {
            terminateDeparted(nodeId, epoch, carried);

            return;
        }

        if (rechecksLeft <= 0) {
            park(nodeId, carried).onPresent(_ -> logAbandoned(nodeId));

            return;
        }

        log.warn("CTM: reap of {} DEFERRED — contradicting evidence of life ({}); re-checking in {}ms",
                 nodeId,
                 liveness.evidence(nodeId),
                 reapRecheckInterval().millis());
        SharedScheduler.schedule(() -> recheckDeferredReap(nodeId, epoch, carried, rechecksLeft - 1),
                                 reapRecheckInterval());
    }

    @Contract
    private void logAbandoned(NodeId nodeId) {
        log.warn("CTM: reap of {} ABANDONED — still showing life after {} re-checks ({}); a live node is never terminated; re-armed by the next SWIM FAULTY for it",
                 nodeId,
                 REAP_LIVENESS_RECHECKS,
                 liveness.evidence(nodeId));
    }

    /// Leaves the reap to the next SWIM FAULTY of the node ([#onSwimFaulty]). Nothing is parked for a node that joined since the chain began.
    private Option<Attempt> park(NodeId nodeId, Attempt carried) {
        return marks.continued(nodeId, carried, _ -> true, held -> held.withParked(true));
    }

    @Contract
    private static void logEnded(NodeId nodeId) {
        log.debug("CTM: a step of the reap of {} dropped — its attempt was ended meanwhile", nodeId);
    }

    /// A deferred re-check stops once this CTM is deactivated, or re-activated since the chain began (N2 of
    /// verify-1057-r2: a deferral must not survive deactivate→activate and run beside the new activation's replay).
    /// A deposed view never reaps; the next activation's replay ([#scheduleActivationReplay]) owns the instance.
    @Contract
    private void recheckDeferredReap(NodeId nodeId, long epoch, Attempt carried, int rechecksLeft) {
        if (!tenure.holds(epoch)) {
            log.debug("CTM: deferred reap of {} dropped — deactivated or re-activated since; the current activation's replay owns the instance",
                      nodeId);

            return;
        }

        reapUnlessLive(nodeId, epoch, carried, rechecksLeft);
    }

    private TimeSpan reapRecheckInterval() {
        return TimeSpan.timeSpan(Math.max(1L,
                                          autoHealConfig.provisioningTimeout().millis() / REAP_LIVENESS_RECHECKS)).millis();
    }

    /// #1804 — a refused reap is parked and retried ([#parkRefusedReap]), never dropped: the refusal is a point-in-time
    /// verdict (a voter is refused only until it is voted out), so a silent return here left the VM running and billing.
    ///
    /// #1038: this is where AUTOMATIC deletion starts (the departed reap and the orphan sweep both pass through it), so a disabled
    /// auto-heal holds it at the sink ([#confirmedReap]). Operator-requested retirement does not come through here.
    ///
    /// The verdict takes time: `carried` was read before it, and what the verdict starts is for that attempt only.
    @Contract
    private void terminateDeparted(NodeId nodeId, long e, Attempt carried) {
        if (!tenure.holds(e)) {
            log.debug("CTM: continuation of the departed reap of {} dropped — the tenure was replaced before its act",
                      nodeId);

            return;
        }
        // #4761: an ordered drain that may still be running holds every way to this deletion.
        if (orderedDrains.get().mayStillRun(nodeId)) {
            awaitDrainEnd(nodeId, e, carried);

            return;
        }
        // The cluster's own reap begins here: any directed origin an earlier drain of this node left no longer describes it.
        directedReaps.remove(nodeId);
        retirementRefusal.get()
                         .apply(nodeId)
                         .onPresent(reason -> parkRefusedReap(nodeId, reason, e, carried))
                         .onEmpty(() -> terminateRetired(nodeId, e, carried));
    }

    /// Asked again at the reap's own re-check interval until the drain's report is in or its time limit has passed.
    @Contract
    private void awaitDrainEnd(NodeId nodeId, long epoch, Attempt carried) {
        log.debug("CTM: reap of {} waits — it was ordered to drain and no end of the drain is proven yet", nodeId);
        SharedScheduler.schedule(() -> recheckDeferredReap(nodeId, epoch, carried, REAP_LIVENESS_RECHECKS),
                                 reapRecheckInterval());
    }

    /// #1038: whether an AUTOMATIC deletion of `nodeId` may go ahead. Auto-heal enabled: it may, and a reap this leader held earlier is
    /// announced as released. Disabled: it may not, the reap is held ([#holdReap]). Every automatic deletion path asks here, so disabling
    /// auto-heal stops the cluster acting on a dead node's VM as well as minting its replacement.
    private boolean reapMayProceed(NodeId nodeId, Attempt carried, String path) {
        if (!isAutoHealEnabled()) {
            park(nodeId, carried).onPresent(_ -> holdReap(nodeId, path));

            return false;
        }

        if (heldReaps.remove(nodeId)) {
            OperatorWarnings.raise(log,
                                   warningSink.get(),
                                   OperatorWarningCode.INSTANCE_REAP_RELEASED,
                                   nodeId.id(),
                                   "Auto-heal is enabled again: the reap of the instance of node {} is no longer held",
                                   nodeId.id());
        }

        return true;
    }

    /// Held, not dropped: parked as abandoned, so the next SWIM FAULTY for the node or the next activation's replay re-arms it once auto-heal
    /// is back, and the periodic orphan sweep finds the instance again. The operator is told once per node (the held set is the flood guard,
    /// the release clears it); a repeat is a debug line. Guarantee earned: the instance is not deleted by this cluster while auto-heal is
    /// disabled, not that the event is visible on a leader change (see [OperatorWarningCode#INSTANCE_REAP_RELEASED]).
    @Contract
    private void holdReap(NodeId nodeId, String path) {
        if (heldReaps.add(nodeId)) {
            OperatorWarnings.raise(log,
                                   warningSink.get(),
                                   OperatorWarningCode.INSTANCE_REAP_HELD,
                                   nodeId.id(),
                                   "Auto-heal is disabled, so the instance of node {} was NOT deleted ({}); it is kept for diagnosis and keeps billing; enable auto-heal to have it reaped, or terminate it at the provider yourself",
                                   nodeId.id(),
                                   path);
        } else {
            log.debug("CTM: {} of {} held again — auto-heal is still disabled", path, nodeId);
        }
    }

    /// A node that joined again has nothing left to reap: the held warning about its previous incarnation is closed with the release resolution.
    @Contract
    private void closeHeldAsRejoined(NodeId nodeId) {
        if (heldReaps.remove(nodeId)) {
            OperatorWarnings.raise(log,
                                   warningSink.get(),
                                   OperatorWarningCode.INSTANCE_REAP_RELEASED,
                                   nodeId.id(),
                                   "Node {} joined the cluster again: the held reap of its previous incarnation no longer applies (nothing was deleted)",
                                   nodeId.id());
        }
    }

    /// A held reap whose instance is gone anyway (a directed reap deleted it after the node's own removal was held) has nothing left to hold: the
    /// held warning is closed with the release resolution. Idempotent with [#reapMayProceed], which removes the mark first when auto-heal is back.
    @Contract
    private void closeHeldAsDeleted(NodeId nodeId) {
        if (heldReaps.remove(nodeId)) {
            OperatorWarnings.raise(log,
                                   warningSink.get(),
                                   OperatorWarningCode.INSTANCE_REAP_RELEASED,
                                   nodeId.id(),
                                   "The instance of node {} is gone: it was deleted by a directed retirement, so the held reap no longer applies",
                                   nodeId.id());
        }
    }

    /// Every retirement reap is a CONFIRMED reap ([#confirmedReap]): a failed or refused attempt is retried, bounded, and the bound being spent ends in
    /// the operator event ([#raiseMark]) rather than a log line. The activation replay stays the backstop for a leader that dies mid-chain.
    /// Guarantee earned: the failure is visible and the VM is terminated only once a listing shows it gone, not that every reap succeeds.
    ///
    /// The verdict that led here was asked for `carried`: if that attempt was ended meanwhile (the node joined again), nothing is reaped.
    @Contract
    private void terminateRetired(NodeId nodeId, long e, Attempt carried) {
        // The reap that starts here takes over whatever a scheduled retry of an earlier one, or a parked one, still owed.
        marks.continued(nodeId,
                        carried,
                        _ -> true,
                        held -> held.withParked(false)
                                    .withRetryDue(false)
                                    .withRefusalPending(false))
             .onPresent(attempt -> startRetiredChain(nodeId, e, attempt))
             .onEmpty(() -> logEnded(nodeId));
    }

    @Contract
    private void startRetiredChain(NodeId nodeId, long e, Attempt carried) {
        drainGraceChains.remove(nodeId);
        confirmedReap(nodeId, e, carried, FAILED_REAP_RETRIES);
    }

    /// #2062: every retirement reap is a CONFIRMED reap ([#reapRetired]): list (which commits a bootstrap node's missing reservation),
    /// terminate, re-list. A failed or refused attempt is retried, bounded, and when the bound is spent an operator event names the node
    /// and the cause: an instance that may still be running is never dropped silently.
    ///
    /// A node that shows life while the chain runs is never terminated by it: the chain stops and parks the reap for the next SWIM FAULTY,
    /// exactly as [#reapUnlessLive] abandons (the first attempt was checked by it; the retries, up to two minutes later, are checked here).
    ///
    /// `carried` is the attempt the chain began under: every answer of the chain goes through [MarkRecords#answered] with it, so the chain ends once that
    /// attempt did (the node joined again, was decommissioned or was confirmed), and goes on by a new ask if an operator clear ended it ([#reapAfterClear]). (The `terminateNode(nodeId)` branch below has no inner guard; see the next paragraph.)
    ///
    /// The `terminateNode(nodeId)` branch is unreachable with the production lifecycle, whose [NodeLifecycleManager#sourceOf] is total; it serves a
    /// lifecycle on the interface default (a test double), which cannot name a source.
    @Contract
    private void confirmedReap(NodeId nodeId, long epoch, Attempt carried, int retriesLeft) {
        if (!tenure.holds(epoch)) {
            log.debug("CTM: confirmed reap of {} dropped — deactivated or re-activated since; the current activation's replay owns the instance",
                      nodeId);

            return;
        }
        // A confirmed node has no instance of its own left to delete (its directed reap, or its own earlier reap, deleted it), so its hold would
        // announce a deletion that already happened. But the memory is per NODE id and the instance that reuses the id may be another one,
        // which never joined: while auto-heal is disabled it is looked at first ([#recheckConfirmedReap]) and, being new, takes the gate like any
        // other (a directed reap is exempt there, so a second directed retirement of the node deletes the new instance). While auto-heal is
        // enabled nothing is held, so the look is taken only when the trigger itself reports an instance under the id since the confirmation
        // ([#reuseEvidence], #2457, else it is left billing in silence): a join-grace reap (the id booted and never joined) or the orphan sweep (two
        // reads listed it). Any other second reap of a confirmed node (NodeRemoved, the drain-grace backstop of the same drain, a directed drain)
        // carries no such evidence and stays the no-op that asks the provider nothing ([#reapedAgain], v-2062 B1). The mark is recorded at the
        // trigger, so it travels through the bounded retries, and dropped by a confirmation ([#reapConfirmed]: only a mark made after the latest
        // confirmation can be read here, so a join needs no clearing of its own) and by the activation's end ([#deactivate]); one a chain leaves
        // behind (its bound spent unconfirmed) costs a later reap one read-only listing.
        if (marks.read(nodeId).confirmed() && (!isAutoHealEnabled() || reuseEvidence.contains(nodeId))) {
            recheckConfirmedReap(nodeId, epoch, carried, retriesLeft);

            return;
        }

        gatedReap(nodeId, epoch, carried, retriesLeft);
    }

    /// #1038: the one place the gate is enforced. Every chain that deletes an instance passes here, first attempt and every retry, so a
    /// disable that lands between two attempts holds the next one. Only a directed reap ([#markDirected]) is exempt.
    @Contract
    private void gatedReap(NodeId nodeId, long epoch, Attempt carried, int retriesLeft) {
        if (!directedReaps.contains(nodeId) && !reapMayProceed(nodeId, carried, reapPath(nodeId))) {
            return;
        }

        reapOf(nodeId, epoch, carried, retriesLeft);
    }

    @Contract
    private void reapOf(NodeId nodeId, long epoch, Attempt carried, int retriesLeft) {
        var source = lifecycleManager.sourceOf(nodeId);

        source.fold(() -> lifecycleManager.terminateNode(nodeId),
                    named -> reapRetiredIn(epoch, nodeId, carried, named, false))
              // Detached on purpose: the chain is discarded (this is a void timer/event entry), so the two answers are
              // its terminal effects and nothing in this process is sequenced after the reap; the recheck timer and
              // the activation replay read the state they leave. Both answers pass the fence of [#whileCurrent] (#4138).
              // No order between this hook and the two handlers is guaranteed (#4414), and none is needed: see [#e4AfterReap].
              .onResult(_ -> e4AfterReap(nodeId))
              .fold(result -> result.fold(cause -> reapUnconfirmed(nodeId, epoch, carried, retriesLeft, cause),
                                          _ -> whileCurrent(epoch,
                                                            REAP_CHAIN,
                                                            nodeId,
                                                            () -> reapAnswered(nodeId, carried))));
    }

    /// The answer of `reapOf`'s chain: the confirmation, with the identity retirement of [#reapConfirmed].
    private Promise<Unit> reapAnswered(NodeId nodeId, Attempt carried) {
        // residual: identity retire left to #4226 (C-CTM4138-1.am3): a sourceless reap answered under a replaced tenure (row 11) never reaches this retire.
        reapConfirmed(nodeId, carried);

        return Promise.unitPromise();
    }

    /// E4 caller (iii) (#3413): the one hook of `reapOf`'s chain, attached beside its two terminal handlers, so it fires for a confirmed reap, a
    /// still-listed instance and a failed reap alike (the reap's own outcome is not an input to E4). It is the same step as the tick (caller (iv)):
    /// [#e4Recheck] for the node, which reads only for a started head with a derived key. The step's own end is a detached terminal effect: a failed
    /// submit is logged and the tick asks again.
    ///
    /// No order between this read and the handlers is guaranteed (#4414), and none is needed. The read takes the ledger entry, the target's committed
    /// source (reservation, else NodePlacement, else membership descriptor), the provider's by-id answer and process liveness. The handlers and the
    /// identity retirement remove none of these (retirement removes the directive, the departure record and its receipt), and the tick reads again.
    @Contract
    private void e4AfterReap(NodeId nodeId) {
        e4Recheck(nodeId).onFailure(cause -> log.debug("E4: the read after the reap of {} failed: {}",
                                                       nodeId.id(),
                                                       cause.message()));
    }

    /// E4 caller (iv) (#3413 G31 F1): the re-check tick's own E4 step, the last act of [#recheckUnconfirmed], so every tick of the production timer (and
    /// the adoption tick one millisecond after an activation, where a new leader reads at once) runs [#e4Recheck]. Like [#e4AfterReap] its end is a
    /// detached terminal effect: a failed submit is logged and the next tick asks again.
    @Contract
    private void e4AfterTick() {
        e4Recheck().onFailure(cause -> log.debug("E4: the tick's read failed: {}", cause.message()));
    }

    /// The node's reap is confirmed, but a later instance may carry its id without ever having joined (a replacement that booted under it,
    /// an orphan): confirmed-gone is a fact about the instances listed when it was confirmed ([MarkRecord#instances]), not about the id. The read is
    /// pure ([NodeLifecycleManager#readInstancesForNode]: it commits and releases nothing) and never made for an EXTERNAL node, which has no provider
    /// instance of ours. A listing
    /// that shows an instance outside that set drops the confirmation, so the reap goes through the gate as a first reap (held with the event
    /// while auto-heal is disabled, deleting when enabled); otherwise nothing is left to delete and the confirmed branch of [#reapRetired] answers
    /// without a hold. A listing that fails is a failed attempt, retried and bounded like any other.
    @Contract
    private void recheckConfirmedReap(NodeId nodeId, long epoch, Attempt carried, int retriesLeft) {
        lifecycleManager.sourceOf(nodeId)
                        .filter(_ -> !lifecycleManager.externalNode(nodeId))
                        .fold(() -> Promise.success(List.<InstanceInfo> of()),
                              source -> lifecycleManager.readInstancesForNode(nodeId, source))
                        // Detached on purpose, as in [#reapOf]: the chain is discarded and the two handlers are its terminal effects.
                        .onSuccess(listed -> afterConfirmedListing(nodeId, epoch, carried, retriesLeft, listed))
                        .onFailure(cause -> reapUnconfirmed(nodeId, epoch, carried, retriesLeft, cause));
    }

    @Contract
    void afterConfirmedListing(NodeId nodeId, long epoch, Attempt carried, int retriesLeft, List<InstanceInfo> listed) {
        if (!tenure.holds(epoch)) {
            return;
        }

        var next = marks.next(epoch);

        marks.answered(nodeId,
                       carried,
                       held -> held.showsNewInstance(listed)
                               ? held.renewedBy(next, false)
                               : held)
             .onPresent(before -> confirmedListingApplied(nodeId,
                                                          epoch,
                                                          carried,
                                                          next,
                                                          retriesLeft,
                                                          before.showsNewInstance(listed)))
             .onEmpty(() -> confirmedListingRefused(nodeId, epoch, carried, listed));
    }

    @Contract
    private void confirmedListingApplied(NodeId nodeId,
                                         long epoch,
                                         Attempt carried,
                                         Attempt next,
                                         int retriesLeft,
                                         boolean unreaped) {
        if (unreaped) {
            gatedReap(nodeId, epoch, next, retriesLeft);

            return;
        }
        // Nothing new under the id: the answer is the confirmed no-op, reached WITHOUT [#reapOf]/[#reapRetired]. Going through them would read the
        // confirmation later, and a concurrent chain that saw a new instance may have dropped it in between: this chain would then
        // list and terminate without ever having passed the gate. Here a terminate is unreachable, so the decision and the action cannot be split.
        reapedAgain(nodeId, carried).onFailure(cause -> reapUnconfirmed(nodeId, epoch, carried, retriesLeft, cause));
    }

    /// As [#listingRefused]: a confirmation that ended the attempt does not cover an instance it did not list, and a clear leaves the work to a new ask.
    @Contract
    private void confirmedListingRefused(NodeId nodeId, long epoch, Attempt carried, List<InstanceInfo> listed) {
        var held = marks.read(nodeId);

        if (held.clearedSince(carried)) {
            reapAfterClear(nodeId, epoch, carried);
        } else if (!held.joinedSince(carried) && held.confirmed() && held.showsNewInstance(listed)) {
            recheckConfirmedReap(nodeId, epoch, held.attempt(), FAILED_REAP_RETRIES);
        }
    }

    /// The chain of an attempt that an operator clear ended goes on by a new ask: a clear attests that the instance is gone, it does not stop the reap of one
    /// a listing still shows. The new ask passes every gate, begins with a listing, and ends silently if that shows nothing ([MarkRecord#attested]). An
    /// attempt ended by anything else (a join, a decommission, a confirmation) leaves nothing to do.
    @Contract
    private void reapAfterClear(NodeId nodeId, long epoch, Attempt carried) {
        marks.askedAfterClear(nodeId, carried, _ -> true, held -> held)
             .onPresent(attempt -> reapAgain(nodeId, epoch, attempt))
             .onEmpty(() -> log.debug("CTM: an answer about the reap of {} ignored — its attempt was ended meanwhile",
                                      nodeId));
    }

    @Contract
    private void reapAgain(NodeId nodeId, long epoch, Attempt carried) {
        if (!tenure.holds(epoch)) {
            return;
        }

        if (liveness.replayProtected(nodeId)) {
            abandonRefusedReap(nodeId, carried);

            return;
        }

        retirementRefusal.get()
                         .apply(nodeId)
                         .onPresent(reason -> parkRefusedReap(nodeId, reason, epoch, carried))
                         .onEmpty(() -> confirmedReap(nodeId, epoch, carried, FAILED_REAP_RETRIES));
    }

    /// The attempt an ask carries ([MarkRecords#asked]). A record an earlier tenure left is adopted first, as the activation adopts it, so an ask made between
    /// the start of the tenure and the adoption carries an attempt the adoption keeps. The store is read before the record is changed, never under its key.
    private Attempt asked(NodeId nodeId, long epoch) {
        return asked(nodeId, epoch, record -> record).attempt();
    }

    /// [#asked(NodeId, long)] by an asker that has something to note in the record.
    private MarkRecords.Asked asked(NodeId nodeId, long epoch, UnaryOperator<MarkRecord> note) {
        var held = marks.read(nodeId);

        if (held.opened() > 0 && held.attempt().tenure() < epoch) {
            marks.adopted(nodeId, epoch, persistedMark(nodeId));
        }

        return marks.asked(nodeId, epoch, note);
    }

    private String reapPath(NodeId nodeId) {
        return drainGraceChains.contains(nodeId)
               ? "drain-grace reap"
               : "reap of a departed or surplus node";
    }

    /// The bound of the reap chain of `carried` is spent and the instance is still not confirmed terminated: an operator event naming the node and the last
    /// cause, once, and the mark persisted in the replicated store so that the next leader inherits it (without raising the event again: the warning stays
    /// open until a confirmation closes it, by whichever leader makes it). Returns the record as it was, nothing if the attempt was ended meanwhile.
    private Option<MarkRecord> raiseMark(NodeId nodeId, Attempt carried, String cause) {
        var before = marks.answered(nodeId, carried, MarkRecord::raised);

        before.filter(held -> !held.marked()).onPresent(held -> warnThenStore(nodeId, carried, cause, held));

        return before;
    }

    @Contract
    private void warnThenStore(NodeId nodeId, Attempt carried, String cause, MarkRecord held) {
        var absent = !held.seen() && held.absent();

        raiseUnconfirmedEvent(nodeId, cause, held.seen(), absent);
        storeMark(nodeId,
                  carried,
                  persistedMark(nodeId),
                  new AetherValue.UnconfirmedTerminationValue(cause, held.seen(), absent));
    }

    /// Three marks. One whose instance the provider has listed is re-checked by listing and closes itself. One whose instance the provider has
    /// NEVER listed although a listing succeeded (an unlabelled VM) cannot be confirmed by listing, so it is not re-checked: it stays an operator
    /// warning, and says so. One that only ever met FAILED listings proves nothing about the instance: it is re-checked, and says that listing is failing.
    private void raiseUnconfirmedEvent(NodeId nodeId, String cause, boolean seen, boolean absent) {
        var template = absent
                       ? "The cluster cannot confirm the termination of the instance of retired node {} ({}): a listing succeeded and has never shown an instance of it, and the cluster will not re-check; it may still be running at the provider and billing: verify at the provider and terminate it by hand" + CLEAR_HINT
                       : seen
                         ? "The termination of the instance of retired node {} is not confirmed ({}); it may still be running at the provider and billing: terminate it, then the cluster confirms it by listing; if you terminated it yourself instead" + CLEAR_HINT
                         : "The termination of the instance of retired node {} is not confirmed ({}): no successful listing has shown the instance, so it is not known whether it exists (a failing listing proves nothing); it may still be running at the provider and billing; the cluster keeps re-checking and confirms it once a listing shows the instance and it is terminated, and cannot confirm an instance you terminate yourself" + CLEAR_HINT;

        org.pragmatica.utility.warning.OperatorWarnings.raise(log,
                                                              warningSink.get(),
                                                              org.pragmatica.utility.warning.OperatorWarningCode.INSTANCE_TERMINATION_UNCONFIRMED,
                                                              nodeId.id(),
                                                              template,
                                                              nodeId.id(),
                                                              cause,
                                                              nodeId.id());
    }

    @Override
    public Promise<Unit> clearUnconfirmed(NodeId nodeId, String operator, String attestedInstance, boolean force) {
        var epoch = tenure.current();

        if (epoch == 0) {
            return new UnconfirmedClearRefusal.NotActive().promise();
        }
        // The attempt is read before the store; a node only the store knows opens its record, and the store is then read again.
        var tracked = marks.read(nodeId);
        // A kept worker that never joined (#2360) has no mark: the clear is what opens the slot it holds.
        if (!tracked.warningOpen() && persistedMark(nodeId).isEmpty() && workerJoins.holds(nodeId).isEmpty()) {
            return new UnconfirmedClearRefusal.NotMarked(nodeId).promise();
        }

        if (liveness.demonstrablyLive(nodeId)) {
            return new UnconfirmedClearRefusal.NodeLive(nodeId).promise();
        }

        var generation = incarnation(nodeId);
        var carried = asked(nodeId, epoch);
        var persisted = persistedMark(nodeId);
        var cause = persisted.map(AetherValue.UnconfirmedTerminationValue::cause).or("mark not persisted");
        var known = tracked.instances().isEmpty()
                    ? "never listed"
                    : String.join(",",
                                  tracked.instances().stream().sorted().toList());
        var reserved = lifecycleManager.holdsReservation(nodeId);

        return providerState(nodeId, attestedInstance, force, epoch).flatMap(seen -> clearMarkLast(epoch,
                                                                                                   nodeId,
                                                                                                   generation,
                                                                                                   carried,
                                                                                                   reserved,
                                                                                                   persisted,
                                                                                                   new Cleared(operator,
                                                                                                               attestedInstance,
                                                                                                               force,
                                                                                                               seen.state(),
                                                                                                               known,
                                                                                                               cause),
                                                                                                   seen));
    }

    /// What a clear dropped by a replaced tenure answers, and what it had done by then (C-CTM4138-1.am2, shape B): the idempotent durable effects (the capacity
    /// return, then, when forced, the identity retirement) run BEFORE the mark delete, and the delete is the LAST durable step, so a drop before it leaves the
    /// mark. The new tenure adopts it, the operator retries, and the effects already done are no-ops on the retry.
    private static final String NOTHING_DONE = "nothing cleared";
    private static final String CAPACITY_DONE = "capacity returned (where owed)";
    private static final String IDENTITY_DONE = "capacity returned (where owed) and identity retired";

    private static <T> Supplier<Promise<T>> clearDropped(NodeId nodeId, String done) {
        return () -> new UnconfirmedClearRefusal.TenureReplaced(nodeId, done).promise();
    }

    /// Shape B: capacity return, identity retirement (forced only), then the mark delete, then the audit. Each async step's continuation goes through
    /// [#whileCurrent]; a failed capacity return or retirement stops the clear before the delete ([UnconfirmedClearRefusal.StepFailed]): going ahead would
    /// leave a half-done state nothing reconciles. Not absorbed: the operator is told and retries.
    private Promise<Unit> clearMarkLast(long epoch,
                                        NodeId nodeId,
                                        long generation,
                                        Attempt carried,
                                        boolean reserved,
                                        Option<AetherValue.UnconfirmedTerminationValue> persisted,
                                        Cleared cleared,
                                        ProviderSeen seen) {
        return stillClearable(nodeId, generation).flatMap(_ -> returnCapacity(nodeId, generation, reserved, seen))
                             .flatMap(_ -> whileCurrent(epoch,
                                                        CLEAR_CHAIN,
                                                        nodeId,
                                                        clearDropped(nodeId, CAPACITY_DONE),
                                                        () -> recordedGoneNow(nodeId,
                                                                              cleared.forced())))
                             .flatMap(_ -> whileCurrent(epoch,
                                                        CLEAR_CHAIN,
                                                        nodeId,
                                                        clearDropped(nodeId, CAPACITY_DONE),
                                                        () -> retireForcedClear(nodeId,
                                                                                cleared.forced())))
                             .flatMap(_ -> whileCurrent(epoch,
                                                        CLEAR_CHAIN,
                                                        nodeId,
                                                        clearDropped(nodeId,
                                                                     cleared.forced()
                                                                     ? IDENTITY_DONE
                                                                     : CAPACITY_DONE),
                                                        () -> deleteExactMark(nodeId, persisted)))
                             .flatMap(delete -> afterClear(epoch, nodeId, carried, delete, cleared));
    }

    /// The last provider read before the mark delete (#2146, C-2146-ID). The earlier answers can be stale by now: an instance may have been recorded while
    /// the attested one was read, and the release asks the provider again and keeps the slot without failing. A reservation that still records an instance
    /// here was not released on a proof, so that instance is read once more and judged as in [#providerState]. Nothing recorded: no provider call.
    private Promise<Unit> recordedGoneNow(NodeId nodeId, boolean forced) {
        return lifecycleManager.recordedInstance(nodeId)
                               .filter(_ -> !forced)
                               .fold(Promise::unitPromise,
                                     recorded -> readRecorded(recorded,
                                                              lifecycleManager.sourceOf(nodeId).or(SourceName.DEFAULT)).flatMap(read -> judge(nodeId,
                                                                                                                                              Result.success(List.of()),
                                                                                                                                              List.of(read),
                                                                                                                                              false))
                                                             .mapToUnit());
    }

    /// A forced clear retires the node's identity (directive and departure record) before the mark delete; the retirement retries itself until it commits or
    /// neither key is left (`TerminationRetirement`), so a failure here means its retry gave up.
    private Promise<Unit> retireForcedClear(NodeId nodeId, boolean forced) {
        return forced
               ? forcedClearRetirement.get()
                                      .retire(nodeId)
                                      .mapError(cause -> new UnconfirmedClearRefusal.StepFailed(nodeId,
                                                                                                CAPACITY_DONE,
                                                                                                cause))
               : Promise.unitPromise();
    }

    /// The provider reads took time: a node that rejoined while they ran is a new incarnation (nothing to clear), and one that shows life now is never cleared.
    /// Asked again at the commit, after the reads, fenced by the incarnation read before them.
    private Promise<Unit> stillClearable(NodeId nodeId, long generation) {
        if (!sameIncarnation(nodeId, generation)) {
            return new UnconfirmedClearRefusal.Changed(nodeId).promise();
        }

        return liveness.demonstrablyLive(nodeId)
               ? new UnconfirmedClearRefusal.NodeLive(nodeId).promise()
               : Promise.unitPromise();
    }

    /// What the operator's clear is audited with: who, what they attest, whether they overrode the provider check and what the provider showed.
    private record Cleared(String operator,
                           String attested,
                           boolean forced,
                           String providerState,
                           String known,
                           String cause) {}

    /// Looks the instance up at the node's source provider two ways, and refuses on either: by the node's LABELS (a wrong or `unknown` attested id cannot
    /// hide a listed instance) and by ID ([#readById]): the id the node's reservation records, whatever the operator attests (#2146), and the id the
    /// operator names (an instance the provider shows without the node's labels is refused too). A listed instance that is not terminated, or a read that
    /// fails (a not-found for the id is an answer, not a failure), refuses the clear unless forced; the state seen is returned for the event. An EXTERNAL
    /// node has no provider of ours to ask: refused unless forced.
    private Promise<ProviderSeen> providerState(NodeId nodeId, String attested, boolean force, long epoch) {
        if (lifecycleManager.externalNode(nodeId)) {
            return force
                   ? Promise.success(new ProviderSeen(EXTERNAL_STATE, false, true))
                   : new UnconfirmedClearRefusal.ExternalNodeUnchecked(nodeId).promise();
        }

        var source = sourceToAsk(nodeId);

        return lifecycleManager.readInstancesForNode(nodeId, source)
                               .fold(labelled -> whileCurrent(epoch,
                                                              CLEAR_CHAIN,
                                                              nodeId,
                                                              clearDropped(nodeId, NOTHING_DONE),
                                                              () -> readById(nodeId, attested, source, epoch)).flatMap(byId -> whileCurrent(epoch,
                                                                                                                                            CLEAR_CHAIN,
                                                                                                                                            nodeId,
                                                                                                                                            clearDropped(nodeId,
                                                                                                                                                         NOTHING_DONE),
                                                                                                                                            () -> judge(nodeId,
                                                                                                                                                        labelled,
                                                                                                                                                        byId,
                                                                                                                                                        force))));
    }

    /// A worker that vanished before it joined has neither a reservation nor a placement; the entry whose slot it holds knows its source.
    private SourceName sourceToAsk(NodeId nodeId) {
        return workerJoins.holds(nodeId)
                          .flatMap(this::sourceOfSubject)
                          .orElse(() -> lifecycleManager.sourceOf(nodeId))
                          .or(SourceName.DEFAULT);
    }

    private Option<SourceName> sourceOfSubject(String subject) {
        return clusterConfigReader.get()
                                  .flatMap(config -> Option.from(config.desiredTopology()
                                                                       .stream()
                                                                       .filter(entry -> workerSubject(entry.sourceName(),
                                                                                                      entry.role()).equals(subject))
                                                                       .map(ClusterTopologyManagerRecord::workerSourceName)
                                                                       .findFirst()));
    }

    /// What the provider reads showed: the state for the event, and whether NO read showed the instance live or failed (only then may the clear return the capacity).
    private record ProviderSeen(String state, boolean nothingLive, boolean external) {}

    private static final String EXTERNAL_STATE = "external node: no provider to check";
    private static final String UNKNOWN_INSTANCE = "unknown";

    /// A reap failed. `message()` is the log's, with the origin's full text; the mark and the warnings keep `clientMessage()`, which derives from
    /// the origin's (#4109).
    private record ReapFailed(NodeId node, Cause origin) implements Cause {
        static ReapFailed reapFailed(NodeId node, Cause origin) {
            return new ReapFailed(node, origin);
        }

        @Override
        public String message() {
            return "instance of " + node.id() + ": " + origin.message();
        }

        @Override
        public String clientMessage() {
            return "instance of " + node.id() + ": " + origin.clientMessage();
        }
    }

    /// What the by-id read answered. `Skipped`: the operator attested `unknown` and the node's reservation records no instance, there is no id to read.
    private sealed interface ByIdRead {
        record Skipped() implements ByIdRead {}

        record NotFound(String id) implements ByIdRead {}

        record Found(org.pragmatica.aether.environment.InstanceInfo info) implements ByIdRead {}

        record Failed(String id, Cause cause) implements ByIdRead {}
    }

    /// The by-id reads [#judge] is handed, in the order they were made (#2146, C-2146-ID). An instance the node's reservation records is read whatever the
    /// operator attests, and what it shows is judged as an attested one's: unless it is gone, it is the only answer. Only then, or with nothing recorded,
    /// is the attested id read.
    private Promise<List<ByIdRead>> readById(NodeId nodeId, String attested, SourceName source, long epoch) {
        return lifecycleManager.recordedInstance(nodeId)
                               .fold(() -> readAttested(attested, source),
                                     recorded -> readRecordedFirst(nodeId, recorded, attested, source, epoch));
    }

    /// The tenure is checked again between the two reads: a replaced one asks the provider nothing more.
    private Promise<List<ByIdRead>> readRecordedFirst(NodeId nodeId,
                                                      NodeLifecycleManager.RecordedInstance recorded,
                                                      String attested,
                                                      SourceName source,
                                                      long epoch) {
        return readRecorded(recorded, source).flatMap(read -> whileCurrent(epoch,
                                                                           CLEAR_CHAIN,
                                                                           nodeId,
                                                                           clearDropped(nodeId, NOTHING_DONE),
                                                                           () -> readAnotherAttested(recorded,
                                                                                                     read,
                                                                                                     attested,
                                                                                                     source)));
    }

    /// Read in the account the reservation was made in: another account's "not found" says nothing about this machine.
    private Promise<ByIdRead> readRecorded(NodeLifecycleManager.RecordedInstance recorded, SourceName source) {
        return InstanceId.instanceId(recorded.id())
                         .async()
                         .flatMap(instance -> lifecycleManager.instanceStatus(instance,
                                                                              source,
                                                                              recorded.binding()))
                         .fold(result -> Promise.success(byIdRead(recorded.id(),
                                                                  result)));
    }

    /// The recorded instance is gone and the operator names another one: that one is read too.
    private Promise<List<ByIdRead>> readAnotherAttested(NodeLifecycleManager.RecordedInstance recorded,
                                                        ByIdRead read,
                                                        String attested,
                                                        SourceName source) {
        return ! gone(read) || attested.equals(UNKNOWN_INSTANCE) || attested.equals(recorded.id())
               ? Promise.success(List.of(read))
               : readInstance(attested, source).map(another -> List.of(read, another));
    }

    private static boolean gone(ByIdRead read) {
        return switch (read) {
            case ByIdRead.NotFound _ -> true;
            case ByIdRead.Found(var info) -> info.status() instanceof InstanceStatus.Terminated;
            case ByIdRead.Failed _, ByIdRead.Skipped _ -> false;
        };
    }

    private Promise<List<ByIdRead>> readAttested(String attested, SourceName source) {
        if (attested.equals(UNKNOWN_INSTANCE)) {
            return Promise.success(List.of(new ByIdRead.Skipped()));
        }

        return readInstance(attested, source).map(read -> List.of(read));
    }

    /// The by-id read of `id` at `source`, answered as what it showed: the instance, `NotFound` for the provider's not-found cause, `Failed` for any
    /// other cause. Shared by the operator's clear (through [#readAttested], which skips the `unknown` attestation first) and by E4's read (#3413), which
    /// reads a reported id as it is and never answers `Skipped`.
    private Promise<ByIdRead> readInstance(String id, SourceName source) {
        return lifecycleManager.instanceStatus(new InstanceId(id),
                                               source)
                               .fold(result -> Promise.success(byIdRead(id, result)));
    }

    private static ByIdRead byIdRead(String id, Result<InstanceInfo> result) {
        return result.fold(cause -> byIdFailure(id, cause), ByIdRead.Found::new);
    }

    private static ByIdRead byIdFailure(String attested, Cause cause) {
        return cause instanceof EnvironmentError.InstanceNotFound
               ? new ByIdRead.NotFound(attested)
               : new ByIdRead.Failed(attested, cause);
    }

    /// E4 (#3413), confirmed termination: the key a read of the entry's reported instance is made, answered and submitted under. Its five
    /// components are the ones a sighting must match exactly (the epoch of the activation, the entry's process, the source, the kind and the id).
    record E4Key(long epoch, long token, SourceName source, String kind, String id) {
        static E4Key e4Key(long epoch, long token, SourceName source, String kind, String id) {
            return new E4Key(epoch, token, source, kind, id);
        }
    }

    /// E4 (#3413 G26 r2), the read marker: one object per issued read, written against the head by an atomic `compute` (e4Marked) and removed only as `remove(head, issue)`. It
    /// is compared by identity (no `equals`), so a completion of an earlier issue never removes a later one; it carries the key the read was issued under.
    static final class E4Issue {
        private final E4Key key;

        private E4Issue(E4Key key) {
            this.key = key;
        }

        static E4Issue e4Issue(E4Key key) {
            return new E4Issue(key);
        }

        E4Key key() {
            return key;
        }
    }

    /// The bound on one E4 by-id read (#3413 G26 r2 M1): a read that has not answered by then completes as a failed read, which removes its marker and
    /// grants nothing, so the next tick issues one fresh read.
    static final TimeSpan DEFAULT_E4_READ_TIMEOUT = TimeSpan.timeSpan(30).seconds();

    /// E4-1: the key for the open, started entry of `target`, or none (nothing read) when any clause fails. Total, and it reads nothing from a provider.
    /// The clauses: a tenure is in force (`e != 0`); the ledger holds an entry of `target` that is started (only the head can be) with a process token
    /// (`!= 0`) and a reported pair; the target's source is COMMITTED (never `sourceOf`'s DEFAULT fallback); and the source's kind is KNOWN and equals the
    /// reported kind (a kind the seam cannot answer is not a kind that differs, so it derives nothing).
    Option<E4Key> deriveKey(NodeId target) {
        var epoch = tenure.current();

        return epoch == 0
               ? Option.none()
               : deriveIn(epoch, target);
    }

    private Option<E4Key> deriveIn(long epoch, NodeId target) {
        return startedEntry(target).flatMap(entry -> keyOf(epoch, entry));
    }

    private Option<OpenDrain> startedEntry(NodeId target) {
        return drainLedgerReader.get()
                                .get()
                                .flatMap(ledger -> entryOf(ledger, target))
                                .filter(ClusterTopologyManagerRecord::startedWithToken);
    }

    private static Option<OpenDrain> entryOf(DrainLedger ledger, NodeId target) {
        return Option.from(ledger.queue().stream().filter(entry -> entry.target()
                                                                        .equals(target)).findFirst());
    }

    private static boolean startedWithToken(OpenDrain entry) {
        return entry.started() && entry.processToken() != 0;
    }

    private Option<E4Key> keyOf(long epoch, OpenDrain entry) {
        return entry.reported()
                    .flatMap(reported -> keyAtCommittedSource(epoch, entry, reported));
    }

    private Option<E4Key> keyAtCommittedSource(long epoch, OpenDrain entry, ReportedInstance reported) {
        return lifecycleManager.committedSourceOf(entry.target())
                               .filter(source -> lifecycleManager.providerKindOf(source)
                                                                 .fold(_ -> false,
                                                                       reported.kind()::equals))
                               .map(source -> E4Key.e4Key(epoch,
                                                          entry.processToken(),
                                                          source,
                                                          reported.kind(),
                                                          reported.id()));
    }

    /// E4-3 to E4-7 for `target`, given the answer `read` to the read of `key` (the completion of an issued read, [#e4Completed]): answer (E4-3 sighting,
    /// E4-4 grant), refuse while the entry's process is shown live (E4-5, `processLive` and no other liveness question; an unwired liveness refuses too, so
    /// a grant is only ever delayed), derive again and require the same key (E4-6: a replaced entry, another tenure or another source ends the attempt),
    /// and submit `Input.Terminated` (E4-7), at this ONE site. Every outcome but a failed submit completes with unit: no grant and a refusal are both
    /// "nothing to do now".
    Promise<Unit> e4Read(NodeId target, E4Key key, ByIdRead read) {
        return Option.option(key)
                     .filter(held -> e4Grants(held, read))
                     .filter(granted -> processLiveness.get()
                                                       .filter(live -> !live.processLive(target,
                                                                                         granted.token()))
                                                       .isPresent())
                     .flatMap(granted -> deriveKey(target).filter(granted::equals))
                     .fold(Promise::unitPromise,
                           now -> ReportedInstance.reportedInstance(now.kind(),
                                                                    now.id())
                                                  .async()
                                                  .flatMap(reported -> drainLedgerSubmit.get()
                                                                                        .apply(DrainLedgerTransitions.Input.Terminated.terminated(target,
                                                                                                                                                  now.token(),
                                                                                                                                                  reported))));
    }

    /// E4-3 and E4-4 for the answer `read` to the read of `key`. A found instance is SIGHTED (`key` joins the sighting set, only while the tenure the
    /// key was made in is still in force) and grants only when it is terminated AND powered off; a not-found grants only for a key that was sighted
    /// (a wrong id answers not-found for any id, so a first not-found proves nothing); a failed read grants nothing. The write is the point of the
    /// call, not a side effect to hide: the grant of a later read stands on it.
    private boolean e4Grants(E4Key key, ByIdRead read) {
        return switch (read) {
            case ByIdRead.Found(var info) -> sightedTerminated(key, info);
            case ByIdRead.NotFound _ -> e4Sightings.contains(key);
            case ByIdRead.Failed _ -> false;
            case ByIdRead.Skipped _ -> false;
        };
    }

    private boolean sightedTerminated(E4Key key, InstanceInfo info) {
        if (tenure.holds(key.epoch())) {
            e4Sightings.add(key);
        }

        return info.status() instanceof InstanceStatus.Terminated && info.poweredOff();
    }

    /// E5 (#3413, Q5): the operator's statement that the drain's own process of `nodeId` runs nowhere ends its open entry, started or not. The
    /// statement is judged by `processLive` ([#processShownLive], the predicate E4's grant reads) at entry and again immediately before the submit,
    /// only ever in the refusing direction: it can delay the end, never cause an overlap. The submit is the ledger's `Attested` input; the audit
    /// warning is raised once it committed. The cluster cannot check the statement. The input names the entry (its AcceptId and process token), and the
    /// ledger's apply ends only that entry (P14c): an entry replaced between the second check and the apply is refused there, answered as `Changed`.
    @Override
    public Promise<Unit> attestDrain(NodeId nodeId, String operator) {
        return tenure.current() == 0
               ? new DrainAttestRefusal.NotActive().<Unit> promise()
               : unwiredSeam().fold(() -> attestWired(nodeId, operator),
                                    seam -> new DrainAttestRefusal.SeamUnwired(seam).<Unit> promise());
    }

    /// The seams the statement is judged by, at the entry: an unset one is refused as unwired, never read as a domain answer (an unset reader reads as an
    /// empty ledger, an unset liveness as a process shown live). The submit seam, unset, fails loudly with its own cause ([#NO_LEDGER_WRITER]).
    private Option<String> unwiredSeam() {
        return drainLedgerReader.get() == UNWIRED_LEDGER_READER
               ? Option.some("drain ledger reader")
               : processLiveness.get()
                                .fold(() -> Option.some("process liveness"),
                                      _ -> Option.<String> none());
    }

    private Promise<Unit> attestWired(NodeId nodeId, String operator) {
        return openEntryOf(nodeId).fold(() -> new DrainAttestRefusal.NotHeld(nodeId).<Unit> promise(),
                                        entry -> attestOpen(entry, operator));
    }

    private Option<OpenDrain> openEntryOf(NodeId nodeId) {
        return drainLedgerReader.get()
                                .get()
                                .flatMap(ledger -> entryOf(ledger, nodeId));
    }

    private Promise<Unit> attestOpen(OpenDrain entry, String operator) {
        return processShownLive(entry)
               ? new DrainAttestRefusal.ProcessLive(entry.target()).<Unit> promise()
               : attestAtCommit(entry, operator);
    }

    /// The second check, made after the first and immediately before the submit: the entry read again must be the same entry (another attempt or
    /// another process is another statement), and its process must still not be shown live.
    private Promise<Unit> attestAtCommit(OpenDrain entry, String operator) {
        return openEntryOf(entry.target()).filter(held -> sameEntry(held, entry))
                          .fold(() -> new DrainAttestRefusal.Changed(entry.target()).<Unit> promise(),
                                held -> attestSubmit(held, operator));
    }

    private Promise<Unit> attestSubmit(OpenDrain entry, String operator) {
        return processShownLive(entry)
               ? new DrainAttestRefusal.ProcessLive(entry.target()).<Unit> promise()
               : drainLedgerSubmit.get()
                                  .apply(DrainLedgerTransitions.Input.Attested.attested(entry.target(),
                                                                                        entry.acceptId(),
                                                                                        entry.processToken()))
                                  .mapError(cause -> attestRefusal(cause,
                                                                   entry.target()))
                                  .onSuccess(_ -> auditAttested(entry, operator));
    }

    /// The ledger's refusal of a statement about an entry that is no longer the open one is the route's `Changed`; any other cause passes unchanged.
    private static Cause attestRefusal(Cause cause, NodeId target) {
        return cause instanceof DrainLedgerTransitions.Refusal.EntryReplaced
               ? new DrainAttestRefusal.Changed(target)
               : cause;
    }

    private static boolean sameEntry(OpenDrain held, OpenDrain entry) {
        return held.acceptId()
                   .equals(entry.acceptId()) && held.processToken() == entry.processToken();
    }

    /// `processLive` for the entry's own process, or true when no liveness is wired (an unwired liveness refuses, as E4's grant withholds).
    private boolean processShownLive(OpenDrain entry) {
        return processLiveness.get()
                              .map(live -> live.processLive(entry.target(),
                                                            entry.processToken()))
                              .or(true);
    }

    private Unit auditAttested(OpenDrain entry, String operator) {
        return OperatorWarnings.raise(log,
                                      warningSink.get(),
                                      OperatorWarningCode.DRAIN_ATTESTED,
                                      entry.target().id(),
                                      "Operator {} attested that the process of the drain of node {} (token {}, started={}) runs nowhere: the cluster ended the drain on that statement and cannot check it; if that process still runs, the next drain may overlap it",
                                      operator,
                                      entry.target().id(),
                                      entry.processToken(),
                                      entry.started());
    }

    /// Caller (iv): one step of the re-check tick, for the started head (#3413 G26 r2). The promise completes when the step is over (read, answer, any
    /// submit), so a test drives a tick and awaits it. A head that is not E4-pending (no key) does nothing.
    Promise<Unit> e4Recheck() {
        return e4Head().fold(Promise::unitPromise, this::e4Recheck);
    }

    private Option<NodeId> e4Head() {
        return drainLedgerReader.get()
                                .get()
                                .flatMap(ledger -> Option.from(ledger.queue().stream().findFirst()))
                                .map(OpenDrain::target);
    }

    private Promise<Unit> e4Recheck(NodeId head) {
        return deriveKey(head).fold(Promise::unitPromise, key -> e4Issue(head, key));
    }

    /// M1: the read is issued ONLY when the marker write itself took (see [#e4Marked]); a head that has a marker skips (M2), and so does a key whose
    /// tenure is no longer in force (G31 R1).
    private Promise<Unit> e4Issue(NodeId head, E4Key key) {
        var issue = E4Issue.e4Issue(key);

        return e4Marked(head, issue)
               ? e4Issued(head, issue)
               : Promise.unitPromise();
    }

    /// G31 R1: a marker is visible only in the tenure that issued it. The write is ONE atomic `compute` on the map that refuses a key made in a tenure
    /// other than the current one (a tick derives its key, a deactivate and an activation pass, then the put arrives); [#deactivate] clears the map after
    /// the tenure ends and [#activate] before the next begins, so a marker that took while its tenure was in force dies with it.
    private boolean e4Marked(NodeId head, E4Issue issue) {
        return e4Issues.compute(head, (_, held) -> e4Marker(held, issue)) == issue;
    }

    @NullReturn
    private E4Issue e4Marker(E4Issue held, E4Issue issue) {
        return Option.option(held)
                     .orElse(() -> Option.some(issue).filter(fresh -> tenure.holds(fresh.key().epoch())))
                     .or((E4Issue) null);
    }

    /// M1: the read and its named timeout are ONE first-wins promise (`timeout` fails the read's own promise, so a late answer of a timed-out read is
    /// dropped by the promise itself), completed as [#e4Completed]: a found, a not-found, a failed read or the timeout (a failed read).
    private Promise<Unit> e4Issued(NodeId head, E4Issue issue) {
        var key = issue.key();

        return readInstance(key.id(),
                            key.source()).timeout(e4ReadTimeout)
                           .fold(result -> e4Completed(head,
                                                       issue,
                                                       answered(key, result)));
    }

    /// The read's result as what it showed: the timeout (the only failure the read's promise can carry) is a failed read.
    private static ByIdRead answered(E4Key key, Result<ByIdRead> result) {
        return result.fold(cause -> byIdFailure(key.id(), cause), read -> read);
    }

    /// M3: a completion does `remove(head, issue)` FIRST, then E4-3 and E4-4. M5: when the marker is not this issue's (an earlier tenure's or a
    /// timed-out read's completion, after the head was re-issued or cleared) the completion is a no-op.
    private Promise<Unit> e4Completed(NodeId head, E4Issue issue, ByIdRead read) {
        return e4Issues.remove(head, issue)
               ? e4Read(head, issue.key(), read)
               : Promise.unitPromise();
    }

    private static Promise<ProviderSeen> judge(NodeId nodeId,
                                               org.pragmatica.lang.Result<List<org.pragmatica.aether.environment.InstanceInfo>> labelled,
                                               List<ByIdRead> byId,
                                               boolean force) {
        var labelledInstances = labelled.fold(_ -> List.<org.pragmatica.aether.environment.InstanceInfo> of(),
                                              listed -> listed);
        var found = byId.stream()
                        .filter(ByIdRead.Found.class::isInstance)
                        .map(ByIdRead.Found.class::cast)
                        .map(ByIdRead.Found::info)
                        .toList();
        var running = java.util.stream.Stream.concat(found.stream(),
                                                     labelledInstances.stream())
                                             .filter(instance -> !(instance.status() instanceof InstanceStatus.Terminated))
                                             .toList();
        var unreachable = unreachableCause(labelled, byId);

        if (!running.isEmpty() && !force) {
            var first = running.getFirst();

            return new UnconfirmedClearRefusal.InstanceStillListed(nodeId,
                                                                   first.id().value(),
                                                                   statusName(first)).promise();
        }

        if (unreachable.isPresent() && !force) {
            return new UnconfirmedClearRefusal.ProviderUnreachable(nodeId, unreachable.unwrap()).promise();
        }

        return Promise.success(new ProviderSeen(stateSeen(labelled, byId),
                                                running.isEmpty() && unreachable.isEmpty(),
                                                false));
    }

    /// Every read that failed, the by-id one with its id: a listing that failed too must not hide which instance was not read.
    private static Option<String> unreachableCause(org.pragmatica.lang.Result<List<org.pragmatica.aether.environment.InstanceInfo>> labelled,
                                                   List<ByIdRead> byId) {
        var failures = java.util.stream.Stream.concat(labelled.fold(cause -> java.util.stream.Stream.of(cause.message()),
                                                                    _ -> java.util.stream.Stream.<String> empty()),
                                                      byId.stream()
                                                          .filter(ByIdRead.Failed.class::isInstance)
                                                          .map(ByIdRead.Failed.class::cast)
                                                          .map(failed -> "instance " + failed.id()
                                                                        + ": " + failed.cause()
                                                                                       .message()))
                                              .toList();

        return Option.some(String.join("; ", failures)).filter(_ -> !failures.isEmpty());
    }

    private static String stateSeen(org.pragmatica.lang.Result<List<org.pragmatica.aether.environment.InstanceInfo>> labelled,
                                    List<ByIdRead> byId) {
        var byLabels = labelled.fold(cause -> "provider unreachable: " + OperatorWarnings.recordedText(cause),
                                     listed -> listed.isEmpty()
                                               ? "no instance listed"
                                               : describe(listed));

        return byId.stream()
                   .map(ClusterTopologyManagerRecord::readSeen)
                   .collect(java.util.stream.Collectors.joining("", byLabels, ""));
    }

    private static String readSeen(ByIdRead byId) {
        return switch (byId) {
            case ByIdRead.Skipped _ -> "";
            case ByIdRead.NotFound(var id) -> "; by id " + id + ": not found";
            case ByIdRead.Found(var info) -> "; by id " + info.id().value() + ": " + statusName(info);
            case ByIdRead.Failed(var id, var cause) -> "; by id " + id + ": unreachable: " + OperatorWarnings.recordedText(cause);
        };
    }

    private static String describe(List<org.pragmatica.aether.environment.InstanceInfo> listed) {
        return listed.stream()
                     .map(instance -> instance.id()
                                              .value() + "=" + statusName(instance))
                     .collect(java.util.stream.Collectors.joining(","));
    }

    private static String statusName(org.pragmatica.aether.environment.InstanceInfo instance) {
        return instance.status()
                       .getClass()
                       .getSimpleName()
                       .toUpperCase(Locale.ROOT);
    }

    /// The delete carries the exact value read, so a mark replaced since (a later incarnation's) fails the commit and survives. The record stops being marked
    /// here and at no earlier step (#4363), so a clear that stops before its delete leaves it as it was. A mark that was never persisted has no delete to fail.
    /// Answers the number of the delete.
    private Promise<Long> deleteExactMark(NodeId nodeId, Option<AetherValue.UnconfirmedTerminationValue> persisted) {
        var delete = marks.clearing(nodeId);

        return persisted.fold(Promise::unitPromise,
                              mark -> hierarchyWriter.get()
                                                     .commit(List.of(new KVCommand.Mutation<AetherKey, AetherValue>(new AetherKey.UnconfirmedTerminationKey(nodeId),
                                                                                                                    Option.some((AetherValue) mark),
                                                                                                                    Option.none())),
                                                             List.of())
                                                     .mapError(cause -> markDeleteFailed(nodeId, delete, cause)))
                        .map(_ -> delete);
    }

    /// The mark is taken to stand after any failure, a lost answer included: the operator is not told that the clear succeeded, and the retry needs the entry.
    private UnconfirmedClearRefusal markDeleteFailed(NodeId nodeId, long delete, Cause cause) {
        marks.clearAnswered(nodeId, delete, held -> held.withDeleteFailed(delete));

        return markDeleteRefusal(nodeId, cause);
    }

    /// A fence CONFLICT is reported as itself ([UnconfirmedClearRefusal.Conflicted]), not as [UnconfirmedClearRefusal.Changed]; any other failure of
    /// the delete is a clear not confirmed committed.
    private static UnconfirmedClearRefusal markDeleteRefusal(NodeId nodeId, Cause cause) {
        return cause == HierarchyStateWriter.Refusal.CONFLICT
               ? new UnconfirmedClearRefusal.Conflicted(nodeId)
               : new UnconfirmedClearRefusal.Changed(nodeId);
    }

    /// The audit of a clear whose mark delete COMMITTED: every durable effect is done. The CLEARED event is raised whatever tenure answers (W1, the one named
    /// exception of [#whileCurrent]: one event, no write, no provider call); the change of the record is fenced, because the new tenure rebuilds
    /// the marks from the committed marks at its activation ([#adoptPersistedMarks]).
    private Promise<Unit> afterClear(long epoch, NodeId nodeId, Attempt carried, long delete, Cleared cleared) {
        return whileCurrent(epoch,
                            CLEAR_CHAIN,
                            nodeId,
                            Promise::unitPromise,
                            () -> forgotten(epoch, nodeId, carried, delete).map(_ -> workerJoins.cleared(nodeId))).map(_ -> raiseCleared(nodeId,
                                                                                                                                         cleared));
    }

    /// The end of a clear drops the mark and ends the attempt; a chain that still has work asks again ([#reapAfterClear]). An attempt renewed meanwhile goes on,
    /// without the mark. A clear whose delete committed but whose
    /// answer was lost does not get here: its entry stays, skipped by the re-check
    /// (#4363), until the operator's retry, a rejoin, a confirmation or the next adoption. It is not reported as unconfirmed: [#unconfirmedMarks] answers from
    /// the store, and no metric or status route reads the records. Its other readers are [#clearUnconfirmed], which needs the entry to let the retry
    /// finish and close the warning (without it the retry would answer NotMarked and the warning would stay open), [#isUnmarked], [#raiseMark], and
    /// [#reapClosed] and [#forgetIncarnation], which close that warning too.
    Promise<Unit> forgotten(long epoch, NodeId nodeId, Attempt carried, long delete) {
        var next = marks.next(epoch);

        marks.answered(nodeId,
                       carried,
                       held -> held.clearedUnlessRaised(next, delete))
             .onEmpty(() -> marks.clearAnswered(nodeId, delete, MarkRecord::withDeleteCommitted));

        return Promise.unitPromise();
    }

    private Unit raiseCleared(NodeId nodeId, Cleared cleared) {
        org.pragmatica.utility.warning.OperatorWarnings.raise(log,
                                                              warningSink.get(),
                                                              org.pragmatica.utility.warning.OperatorWarningCode.INSTANCE_TERMINATION_CLEARED,
                                                              nodeId.id(),
                                                              "Operator {} cleared the unconfirmed termination of retired node {}: the operator attests instance {} was verified and terminated by hand (forced={}; provider state: {}; the cluster knew instance: {}; the mark said: {})",
                                                              cleared.operator(),
                                                              nodeId.id(),
                                                              cleared.attested(),
                                                              cleared.forced(),
                                                              cleared.providerState(),
                                                              cleared.known(),
                                                              cleared.cause());

        return unit();
    }

    /// The capacity return runs BEFORE the mark delete and only for a node that holds a COMMITTED reservation, read by [#clearUnconfirmed] before any provider call
    /// (C-CTM4138-1.am5 (1) revised, A'): with none there is nothing to return and the release is never asked, a done no-op. The origin of the node decides nothing
    /// here. With one held, a node with a provider instance gets it back when every read showed no instance live (and none failed), and an EXTERNAL node (the
    /// operator started it, no provider of ours behind it) gets its slot back through the fenced external release. Any refusal or failure of that release stops the
    /// clear ([UnconfirmedClearRefusal.StepFailed], nothing done, the mark stays unless a concurrent re-check confirms the node gone), an "inconsistent" refusal
    /// included: reading meaning into the provider's text would hide a real capacity leak. A node that shows life again, or a new incarnation, keeps what it
    /// holds. The return is idempotent, so a retry of a clear that stopped later repeats it harmlessly.
    private Promise<Unit> returnCapacity(NodeId nodeId, long generation, boolean reserved, ProviderSeen seen) {
        if (!reserved || !sameIncarnation(nodeId, generation) || liveness.demonstrablyLive(nodeId)) {
            return Promise.unitPromise();
        }

        var returned = seen.external()
                       ? lifecycleManager.releaseExternal(nodeId)
                       : seen.nothingLive()
                         ? lifecycleManager.releaseAfterOperatorClear(nodeId,
                                                                      lifecycleManager.sourceOf(nodeId)
                                                                                      .or(SourceName.DEFAULT))
                         : Promise.unitPromise();

        return returned.mapError(cause -> new UnconfirmedClearRefusal.StepFailed(nodeId, NOTHING_DONE, cause));
    }

    /// Removes the replicated mark for `nodeId`. A failed removal is logged, and the mark stays for the next tenure to adopt.
    private void removeMark(NodeId nodeId) {
        commitMark(nodeId, persistedMark(nodeId), Option.none());
    }

    private Option<AetherValue.UnconfirmedTerminationValue> persistedMark(NodeId nodeId) {
        return Option.option(persistedMarks.get().get().get(nodeId));
    }

    /// Writes the replicated mark for `nodeId`; once the write is known to have committed, the entry is STORED (#4363, [#recheckUnconfirmed]). A failed write is
    /// logged: the in-memory mark and the event stand, and the next tenure simply does not inherit it (its activation replaces the marks from the
    /// committed marks). A failed or lost answer leaves the entry not stored.
    private Promise<Unit> storeMark(NodeId nodeId,
                                    Attempt carried,
                                    Option<AetherValue.UnconfirmedTerminationValue> existing,
                                    AetherValue.UnconfirmedTerminationValue mark) {
        return commitMark(nodeId, existing, Option.some(mark)).map(_ -> markStored(nodeId, carried));
    }

    Unit markStored(NodeId nodeId, Attempt carried) {
        marks.answered(nodeId, carried, MarkRecord::asStored);

        return unit();
    }

    /// The write carries the value the caller READ as its expected previous value: a mark cleared (or replaced) since fails the commit instead of being
    /// re-created or overwritten by a decision made on a stale read. The answer is for a caller whose next act depends on the commit.
    private Promise<Unit> commitMark(NodeId nodeId,
                                     Option<AetherValue.UnconfirmedTerminationValue> existing,
                                     Option<AetherValue.UnconfirmedTerminationValue> value) {
        var key = new AetherKey.UnconfirmedTerminationKey(nodeId);

        return hierarchyWriter.get()
                              .commit(List.of(new KVCommand.Mutation<AetherKey, AetherValue>(key,
                                                                                             existing.map(mark -> (AetherValue) mark),
                                                                                             value.map(mark -> (AetherValue) mark))),
                                      List.of())
                              .onFailure(cause -> log.warn("CTM: the unconfirmed-termination mark of {} was not persisted: {}",
                                                           nodeId,
                                                           cause.message()));
    }

    /// While active, every marked node whose instance the provider has listed is re-checked at a low bounded rate (one confirmed-reap attempt per node per
    /// interval, five provisioning windows, five minutes at the default): a confirmation raises the recovery. A node that shows life is left alone, and a
    /// mark whose instance was never listed is not re-checked at all ([#raiseUnconfirmedEvent]); an EXTERNAL node is re-checked by membership, not listing.
    private void startUnconfirmedRecheck(long epoch) {
        unconfirmedRecheck.set(SharedScheduler.scheduleAtFixedRate(() -> recheckUnconfirmed(epoch),
                                                                   lifecycleSweepInterval()));
    }

    private void recheckUnconfirmed(long epoch) {
        if (!tenure.holds(epoch)) {
            return;
        }
        // The records are read before the store, so a mark missing from the store below was deleted after its record was seen stored.
        var tracked = marks.marked();
        var persisted = persistedMarks.get().get();
        var nodes = new java.util.HashSet<>(tracked.keySet());

        nodes.addAll(persisted.keySet());
        // C-4186-F1, #4363: a STORED entry whose mark this read finds gone was cleared, so it is skipped: neither warned about nor written. Stored is an entry
        // ADOPTED from the store, or one whose mark this manager wrote and knows committed ([#storeMark]). Every later write of such a mark is a compare-and-set
        // on a value read from the store, so only a committed delete empties it, and the clear's own end ([#forgotten]) or the delivered delete
        // ([#onUnconfirmedMarkRemove]) is on its way. An entry never known stored is re-checked: its mark may never have been written.
        // The delivered delete drops an ADOPTED entry only, and the difference is deliberate: this skip reads the store NOW, so a mark raised since is seen and
        // keeps its entry, while a delivery describes the past and may be about an earlier mark of the same node.
        nodes.removeIf(nodeId -> !persisted.containsKey(nodeId) && tracked.get(nodeId)
                                                                          .stored());
        nodes.forEach(nodeId -> recheckMarked(epoch,
                                              nodeId,
                                              Option.option(persisted.get(nodeId)),
                                              Option.option(tracked.get(nodeId)).map(MarkRecord::attempt)));
        e4AfterTick();
    }

    private void recheckMarked(long epoch,
                               NodeId nodeId,
                               Option<AetherValue.UnconfirmedTerminationValue> persisted,
                               Option<Attempt> attemptAtTheCopy) {
        if (liveness.demonstrablyLive(nodeId)) {
            log.debug("CTM: unconfirmed mark of {} not re-checked — it shows life; a live node is never terminated",
                      nodeId);

            return;
        }
        // R4-1: a marked record this tick copied whose attempt is no longer the one held was renewed or removed during the tick: the delete of its adopted mark
        // was delivered ([#onUnconfirmedMarkRemove]) after the copy, before the C-4186-F1 filter or after it, or a confirmation, a clear, a decommission, a rejoin
        // ([#forgetIncarnation]) or an adoption ([#adoptPersistedMarks]) ended the attempt. This tick neither lists nor terminates it; if it is still marked, the
        // next tick does. A node known only from the read (not in the copy) is re-checked as before. After this check the attempt is compared again where the
        // listing is answered ([#reapListed]) and where the chain ends ([#operatorWarned], [#reapClosed]). An attempt that ends between the answer of the listing
        // and the end of the chain does not stop its terminate and its re-list, and changes no record.
        if (attemptAtTheCopy.filter(attempt -> !marks.read(nodeId)
                                                     .attempt()
                                                     .equals(attempt)).isPresent()) {
            log.debug("CTM: unconfirmed mark of {} not re-checked — it was removed during this re-check", nodeId);

            return;
        }
        // A node only the store knows opens its record here, and its mark is read again after that: one deleted meanwhile is not re-checked.
        var carried = attemptAtTheCopy.or(() -> asked(nodeId, epoch));

        if (attemptAtTheCopy.isEmpty() && persistedMark(nodeId).isEmpty()) {
            return;
        }

        var held = marks.read(nodeId);
        var seen = persisted.map(AetherValue.UnconfirmedTerminationValue::seen).or(false) || held.seen();
        var absent = persisted.map(AetherValue.UnconfirmedTerminationValue::absent).or(false) || held.absent();

        if (!seen && absent) {
            return;
        }
        // #1038: the re-check terminates the instance again. It is held like any automatic deletion unless the reap it repeats was directed
        // (the origin is carried in memory, so a re-check under a new leader holds it); the mark's own warning stays open meanwhile.
        if (!directedReaps.contains(nodeId) && !reapMayProceed(nodeId, carried, "re-check of an unconfirmed termination")) {
            return;
        }

        reapRetiredIn(epoch,
                      nodeId,
                      carried,
                      lifecycleManager.sourceOf(nodeId).or(SourceName.DEFAULT),
                      seen).onFailure(_ -> operatorOnlyOnceAbsent(epoch, nodeId, persisted, carried));
    }

    /// A mark that met only failed listings is re-checked; the first re-check whose listing SUCCEEDS and shows no instance turns it into the operator
    /// warning it would have been had that listing come first: the event is raised again, with the text that asks for a hand, and the mark is rewritten.
    private Promise<Unit> operatorOnlyOnceAbsent(long epoch,
                                                 NodeId nodeId,
                                                 Option<AetherValue.UnconfirmedTerminationValue> persisted,
                                                 Attempt carried) {
        return whileCurrent(epoch, REAP_CHAIN, nodeId, () -> operatorWarned(epoch, nodeId, persisted, carried));
    }

    /// #4363: a mark this re-check READ is warned about behind a compare-and-set ([#warnedOnceConfirmed]); an entry whose mark it did not find is warned about
    /// first and written after ([#warnedThenStored]).
    Promise<Unit> operatorWarned(long epoch,
                                 NodeId nodeId,
                                 Option<AetherValue.UnconfirmedTerminationValue> persisted,
                                 Attempt carried) {
        var wasAbsent = persisted.map(AetherValue.UnconfirmedTerminationValue::absent).or(false);

        return marks.answered(nodeId,
                              carried,
                              held -> persisted.isEmpty() && held.stored()
                                      ? held.withoutAbsent()
                                      : held)
                    .onEmpty(() -> reapAfterClear(nodeId, epoch, carried))
                    .filter(before -> !wasAbsent && before.needsOperator())
                    .fold(Promise::unitPromise,
                          before -> warnedOnce(epoch, nodeId, persisted, carried, before));
    }

    /// A mark this pass read is confirmed in the store before the warning. One it did not read was stored meanwhile (no warning: the next pass reads it) or
    /// was never written.
    private Promise<Unit> warnedOnce(long epoch,
                                     NodeId nodeId,
                                     Option<AetherValue.UnconfirmedTerminationValue> persisted,
                                     Attempt carried,
                                     MarkRecord before) {
        return persisted.fold(() -> before.stored()
                                    ? Promise.unitPromise()
                                    : warnedThenStored(nodeId, carried),
                              standing -> warnedOnceConfirmed(epoch, nodeId, standing, carried));
    }

    /// An entry this tenure RAISED whose mark is not known to be stored: the warning first, then the mark, put only if absent. The warning waits for no write, so a
    /// store that refuses does not silence it; a refused put is not repeated (the listing evidence stays, so no later re-check of this tenure asks again), and a
    /// mark that stands after all is not `absent`, so the next leader warns again (a repeated warning, never a lost one).
    /// An entry that became STORED after the re-check read the marks is not decided on that read ([#operatorWarned]): the listing evidence is dropped, and the next
    /// re-check lists
    /// again and decides on a fresh read, which skips the entry if its mark was cleared and warns if it stands.
    /// Limit: while the answer of this tenure's own mark write is lost or in flight, the entry is not known stored. A clear that deletes that mark can then still
    /// be followed by one warning and by this put.
    private Promise<Unit> warnedThenStored(NodeId nodeId, Attempt carried) {
        var mark = new AetherValue.UnconfirmedTerminationValue("a listing succeeded and showed no instance", false, true);

        raiseUnconfirmedEvent(nodeId, mark.cause(), false, true);

        return storeMark(nodeId, carried, Option.none(), mark);
    }

    /// Three steps, in this order. (1) A compare-and-set that leaves the mark as this re-check READ it: it commits only while that mark stands, so a mark
    /// whose delete has committed is neither warned about nor written again. (2) The warning. (3) The rewrite of the mark as `absent`, which tells every later
    /// tenure not to warn. The warning stays BEFORE (3): a leader that stops between any two steps leaves a mark that is not `absent`, and the next leader warns
    /// (a repeated warning, never a lost one). A delete that commits between (1) and (2) and is not yet delivered here is not seen by (2); (3) is then refused.
    /// FER: a refused (1) drops the listing evidence, so the next re-check lists again and decides on a fresh read.
    private Promise<Unit> warnedOnceConfirmed(long epoch,
                                              NodeId nodeId,
                                              AetherValue.UnconfirmedTerminationValue standing,
                                              Attempt carried) {
        return storeMark(nodeId,
                         carried,
                         Option.some(standing),
                         standing).onFailure(_ -> confirmingWriteFailed(nodeId, carried))
                        .flatMap(_ -> whileCurrent(epoch,
                                                   REAP_CHAIN,
                                                   nodeId,
                                                   () -> warnedOfStanding(nodeId, standing, carried)));
    }

    /// The answer of a refused or lost step (1) of [#warnedOnceConfirmed].
    @Contract
    void confirmingWriteFailed(NodeId nodeId, Attempt carried) {
        marks.answered(nodeId,
                       carried,
                       held -> held.warningOpen()
                               ? held.withoutAbsent()
                               : held);
    }

    private Promise<Unit> warnedOfStanding(NodeId nodeId,
                                           AetherValue.UnconfirmedTerminationValue standing,
                                           Attempt carried) {
        if (marks.answered(nodeId, carried, held -> held).filter(MarkRecord::needsOperator).isEmpty()) {
            return Promise.unitPromise();
        }

        raiseUnconfirmedEvent(nodeId, standing.cause(), false, true);

        return storeMark(nodeId,
                         carried,
                         Option.some(standing),
                         new AetherValue.UnconfirmedTerminationValue(standing.cause(), false, true));
    }

    /// A manager that has just become leader inherits the replicated marks: each is adopted without announcing it again (the warning the previous
    /// leader raised is still open, and a confirmation by any leader closes it) and re-checked at once, so a mark whose instance is already gone is
    /// closed now. The adoption renews every record an earlier tenure left, and only one with a committed mark is marked after it (C-CTM4138-1.am2): a mark the
    /// replaced tenure kept in memory only (its write failed, or its clear's delete committed after the replacement) is not inherited. A record this tenure
    /// opened before the adoption keeps its attempt. ONE read of the marks decides both what is kept and
    /// what is ADOPTED (#4363): with two, a delete committing between them left a node kept but not ADOPTED, which neither the delivered delete
    /// ([#onUnconfirmedMarkRemove]) nor the C-4186-F1 skip drops, and the re-check re-created the cleared mark. The listing evidence is REPLACED by the mark's too: an
    /// earlier tenure of this manager that listed the node absent and stopped before its warning must not keep this one from re-checking, and so from warning.
    private void adoptPersistedMarks(long epoch) {
        var persisted = persistedMarks.get().get();
        var nodes = marks.nodes();

        nodes.addAll(persisted.keySet());
        nodes.forEach(nodeId -> marks.adopted(nodeId,
                                              epoch,
                                              Option.option(persisted.get(nodeId))));
        SharedScheduler.schedule(() -> recheckUnconfirmed(epoch),
                                 TimeSpan.timeSpan(1).millis());
    }

    /// C-4186-R3.am1: the committed delete of a mark key removes the node a tenure ADOPTED from that mark, so a clear whose delete committed after this tenure
    /// read its marks is not re-created by the re-check. Before the delete is delivered here, the re-check skips an ADOPTED entry whose mark its read finds gone
    /// (C-4186-F1, [#recheckUnconfirmed]). A delete delivered here during a re-check tick, after its copy of the marked records and before its filter, or after
    /// the filter and before the per-node act, ends the attempt the tick copied, and [#recheckMarked] skips such a node after its liveness check (R4-1). One
    /// delivered later ends the attempt of the reap chain that tick started: its answers are refused, and the chain goes on by a new ask, which terminates only
    /// an instance a new listing shows ([#reapAfterClear]). A terminate the chain had already begun is not stopped. Only an ADOPTED entry drops, not every STORED
    /// one, although the re-check
    /// skips every STORED one. The re-check reads the store at that moment; a delete is delivered apart from the answers of the writes, so for an entry this tenure
    /// RAISED it may be the late delete of an earlier mark: a rejoin deletes mark m1, the node is raised again and stored as m2, then the delete of m1 arrives.
    /// Dropping the entry there would lose the warning of m2, which stands.
    /// A rewrite of an adopted mark by this tenure ([#operatorWarned]) keeps the entry ADOPTED: it is written against the adopted value as
    /// its expected previous value, so it commits only while that mark stands, and a delete committed after it is a clear of that mark. Origin is memory only.
    /// A delete whose node has a mark in the store NOW is about an earlier mark and drops nothing. Synchronized with the adoption so that a delete delivered while
    /// the adoption runs is applied after it. No async step, no other effect: the tenure's own
    /// clear keeps [#forgotten], and no second CLEARED event is raised here.
    @Contract
    @Override
    public synchronized void onUnconfirmedMarkRemove(ValueRemove<AetherKey.UnconfirmedTerminationKey, AetherValue.UnconfirmedTerminationValue> valueRemove) {
        var nodeId = valueRemove.cause().key().nodeId();

        if (persistedMark(nodeId).isEmpty()) {
            marks.deleted(nodeId);
        }
    }

    @Override
    public Unit supersedeAdmission(NodeId nodeId, NodeId replacement) {
        lifecycleManager.supersedeAdmission(nodeId, replacement)
                        .onFailure(cause -> log.warn("CTM: the retirement tombstone of {} was not written: {}",
                                                     nodeId,
                                                     cause.message()));

        return unit();
    }

    @Override
    public Unit forgetAdmission(NodeId nodeId) {
        lifecycleManager.forgetAdmission(nodeId)
                        .onFailure(cause -> log.warn("CTM: the admission marker of {} was not deleted: {}",
                                                     nodeId,
                                                     cause.message()));

        return unit();
    }

    /// The rejoin of an EXTERNAL node could not be reconciled with its capacity reservation: never log-only. The operator is told; a node the ledger cannot count
    /// again is refused and evicted (the DRAIN command, with no reap - it is the operator's node), any other failure leaves it a member whose reservation is not
    /// known to be in step with the ledger.
    private void rejoinNotReconciled(NodeId nodeId, org.pragmatica.lang.Cause cause) {
        if (cause instanceof NodeLifecycleManager.RetiredIdentityRejoined retired) {
            refuseSupersededIdentity(nodeId, retired);

            return;
        }

        if (cause instanceof NodeLifecycleManager.NoReservationOnJoin && !knownExternal(nodeId)) {
            return;
        }

        if (cause instanceof NodeLifecycleManager.ReadmissionRefused) {
            evict(nodeId).onResultRun(() -> warnRejoinUnreconciled(nodeId, cause, true));

            return;
        }

        warnRejoinUnreconciled(nodeId, cause, false);
    }

    @Contract
    private void warnRejoinUnreconciled(NodeId nodeId, org.pragmatica.lang.Cause cause, boolean refused) {
        org.pragmatica.utility.warning.OperatorWarnings.raise(log,
                                                              warningSink.get(),
                                                              org.pragmatica.utility.warning.OperatorWarningCode.EXTERNAL_REJOIN_UNRECONCILED,
                                                              nodeId.id(),
                                                              refused
                                                              ? "External node {} joined again but its capacity reservation had been released meanwhile and cannot be admitted again ({}): the node is refused and is being drained; admit it again once capacity allows"
                                                              : "External node {} joined again but its capacity reservation could not be reconciled with the ledger ({}): check the reservation and the ledger",
                                                              nodeId.id(),
                                                              cause);
    }

    /// A node is known to be EXTERNAL (started by an operator, not provisioned or admitted by the cluster) only through what the cluster committed about it: an
    /// admission ticket or a tombstone (handled before this), or a replacement record of EXTERNAL mode that names it as the replacement - the only way an operator's
    /// node is admitted, and a record that outlives the replacement. A join with no reservation by any other node - a configured core joining after formation, a
    /// locally admitted worker, a provider-provisioned node - is routine and raises nothing.
    private boolean knownExternal(NodeId nodeId) {
        return nodeReplacements.get()
                               .all()
                               .values()
                               .stream()
                               .anyMatch(record -> AetherValue.NodeReplacementValue.MODE_EXTERNAL.equals(record.mode()) && record.replacement()
                                                                                                                                 .equals(nodeId));
    }

    /// A node a replacement retired joined again: its identity is superseded. It is refused and evicted (the DRAIN command, no reap), never admitted again, and the
    /// operator is told which node replaced it.
    private void refuseSupersededIdentity(NodeId nodeId, NodeLifecycleManager.RetiredIdentityRejoined retired) {
        evict(nodeId).onResultRun(() -> warnSupersededIdentity(nodeId, retired));
    }

    @Contract
    private void warnSupersededIdentity(NodeId nodeId, NodeLifecycleManager.RetiredIdentityRejoined retired) {
        org.pragmatica.utility.warning.OperatorWarnings.raise(log,
                                                              warningSink.get(),
                                                              org.pragmatica.utility.warning.OperatorWarningCode.NODE_RETIRED_IDENTITY_REJOINED,
                                                              nodeId.id(),
                                                              "Node {} joined again but it was retired by a replacement ({}): its identity is superseded, so it is refused and is being drained; it is not admitted beside its replacement",
                                                              nodeId.id(),
                                                              retired.replacement());
    }

    /// A rejoin eviction writes the DRAIN command through the sink as an EVICTION attempt (rule M: [#decideEviction] under the
    /// monitor, the sink request after it). An eviction joins any entry of the target, and it is the one opener that retries
    /// (R6-1): an `ApplyTimeout` answer is requested once more under the same attempt's gate, before the failure row; a joined
    /// caller never retries. FER: a refused eviction (this manager's own node, an inactive manager, a refused witness) degrades
    /// to the logged refusal; the returned outcome still completes, so the operator warning that follows it is still raised, and
    /// the node is drained by the next leader once leadership moves. A later join of the node runs the eviction again.
    private Promise<Unit> evict(NodeId nodeId) {
        return actOn(decideEviction(nodeId), nodeId, true).onFailure(cause -> log.warn("CTM: the eviction of {} was not queued: {}",
                                                                                       nodeId,
                                                                                       cause.message()));
    }

    /// Rule M: the decision of an eviction, under the monitor. A manager that is not active records nothing, so that
    /// `deactivate`, which clears the map under the same monitor, reaches every entry.
    private synchronized DrainDecision decideEviction(NodeId nodeId) {
        var e = tenure.current();

        if (e == 0) {
            return Refused.refused(Causes.cause("Topology manager is not active"));
        }

        if (nodeId.equals(observer.self().id())) {
            return Refused.refused(new LeaderCannotDrainItself(nodeId));
        }

        return Option.option(pendingDrains.get(nodeId))
                     .<DrainDecision> map(Join::join)
                     .or(() -> putAttempt(nodeId,
                                          DrainAttempt.Kind.EVICTION,
                                          Option.none(),
                                          e));
    }

    /// A drain was issued to the previous incarnation: it does not apply to the one that has just joined. The pending entry is removed, so the grace expiry
    /// finds nothing to reap, the DRAIN command is cleared, and the operator is told to re-issue it if it is still intended.
    private void cancelPendingDrain(NodeId nodeId) {
        cancelAttempt(nodeId).filter(entry -> entry.kind() == DrainAttempt.Kind.DRAIN)
                     .onPresent(_ -> warnDrainCancelled(nodeId));
    }

    /// Rule M, the cancel row: under the monitor the entry is removed and the registry cleared, so a concurrent gate answers `false`
    /// (cancel first) or has its write cleared (gate first). The warning is raised by the caller, after the monitor.
    private synchronized Option<DrainAttempt> cancelAttempt(NodeId nodeId) {
        return Option.option(pendingDrains.remove(nodeId)).onPresent(_ -> drainCommandClear.accept(nodeId));
    }

    @Contract
    private void warnDrainCancelled(NodeId nodeId) {
        org.pragmatica.utility.warning.OperatorWarnings.raise(log,
                                                              warningSink.get(),
                                                              org.pragmatica.utility.warning.OperatorWarningCode.NODE_DRAIN_CANCELLED_REJOINED,
                                                              nodeId.id(),
                                                              "The pending drain of node {} was cancelled: the node joined the cluster again, a new incarnation; re-issue the drain if it is still intended",
                                                              nodeId.id());
    }

    /// A node that has joined (or been re-admitted) is a new incarnation of its id: what was remembered of the previous one - that its reap was
    /// confirmed, that its instance was seen, that its termination was unconfirmed - does not describe it, and is dropped. Without this a reused
    /// id would be "confirmed gone" while it is a member, and its instance and slot would leak.
    private void forgetIncarnation(NodeId nodeId) {
        incarnations.merge(nodeId, 1L, Long::sum);
        cancelPendingDrain(nodeId);
        // After the clear: an order still pinned keeps its time. The clear goes through the ledger, so the pin may still be there and the old
        // time stays; it can then only delay a deletion, never release one, because a queued drain is asked for whatever time is left (#4761).
        orderedDrains.get().forget(nodeId);
        // Detached on purpose: the join handler discards the chain; the drain command and the operator event are its
        // terminal effects, and nothing in this process is sequenced after the readmission.
        lifecycleManager.readmitExternal(nodeId).onFailure(cause -> rejoinNotReconciled(nodeId, cause));
        replacementSources.remove(nodeId);
        var marked = marks.forget(nodeId).warningOpen();
        var persisted = persistedMarks.get().get().containsKey(nodeId);

        if (persisted) {
            removeMark(nodeId);
        }

        if (marked || persisted) {
            closeAsRejoined(nodeId);
        }
    }

    /// The warning about the previous incarnation is closed, cluster-wide, with the REJOINED resolution: nothing was terminated, so it is not a confirmation.
    private void closeAsRejoined(NodeId nodeId) {
        org.pragmatica.utility.warning.OperatorWarnings.raise(log,
                                                              warningSink.get(),
                                                              org.pragmatica.utility.warning.OperatorWarningCode.INSTANCE_TERMINATION_REJOINED,
                                                              nodeId.id(),
                                                              "Retired node {} joined the cluster again: the unconfirmed termination of its previous incarnation no longer applies (nothing was terminated)",
                                                              nodeId.id());
    }

    @Contract
    void reapConfirmed(NodeId nodeId, Attempt carried) {
        reapClosed(nodeId, carried, Option.some(this::retireConfirmedReap));
    }

    /// Closes the attempt as confirmed, `retirement` first. A refused confirmation writes nothing and retires nothing. The held warning rests on the chain's own
    /// listing, not on the record, so it is closed all the same unless the node joined again: nothing else would close it.
    @Contract
    private void reapClosed(NodeId nodeId, Attempt carried, Option<Consumer<NodeId>> retirement) {
        var next = marks.next(carried.tenure());

        marks.answered(nodeId,
                       carried,
                       held -> held.confirmedBy(next))
             .onPresent(before -> confirmationApplied(nodeId,
                                                      before.warningOpen(),
                                                      retirement))
             .onEmpty(() -> confirmationRefused(nodeId, carried));
    }

    @Contract
    private void confirmationRefused(NodeId nodeId, Attempt carried) {
        var held = marks.read(nodeId);

        if (!held.joinedSince(carried)) {
            closeHeldAsDeleted(nodeId);
        }
    }

    @Contract
    private void confirmationApplied(NodeId nodeId, boolean marked, Option<Consumer<NodeId>> retirement) {
        retirement.onPresent(retire -> retire.accept(nodeId));
        orderedDrains.get().forget(nodeId);
        reuseEvidence.remove(nodeId);
        closeHeldAsDeleted(nodeId);
        replacementSources.remove(nodeId);
        var persisted = persistedMarks.get().get().containsKey(nodeId);

        if (persisted) {
            removeMark(nodeId);
        }

        if (marked || persisted) {
            org.pragmatica.utility.warning.OperatorWarnings.raise(log,
                                                                  warningSink.get(),
                                                                  org.pragmatica.utility.warning.OperatorWarningCode.INSTANCE_TERMINATION_CONFIRMED,
                                                                  nodeId.id(),
                                                                  "Termination of the instance of retired node {} is now confirmed",
                                                                  nodeId.id());
        }
    }

    /// The confirmed reap's identity retirement (idempotent, so a reap may state it more than once): by [#releaseDeparted] ahead of the release for an EXTERNAL node (the departure is the
    /// confirmation, row 5), and by [#reapConfirmed], which runs inside the confirmation chain and again in `reapOf`'s terminal handler. It has no
    /// order with the reap's E4 read and needs none (#4414, see [#e4AfterReap]). Rows 7, 10 and 11 stay as they were, the documented residual of
    /// C-CTM4138-1.am3.
    @Contract
    private void retireConfirmedReap(NodeId nodeId) {
        retireIdentity(reapRetirement.get(), nodeId, "confirmed reap");
    }

    /// 12 item 4b (B18, B19): the termination is confirmed, so the node's directive and departure record are retired together. The retirement
    /// retries itself until it commits or neither key is left (`TerminationRetirement`), so a failure reaching here means its retry gave up:
    /// FER, logged and dropped; the directive and the record stay together (never one without the other).
    @Contract
    private void retireIdentity(TerminationRetirement retirement, NodeId nodeId, String authority) {
        retirement.retire(nodeId)
                  .onFailure(cause -> log.warn("CTM: {} of {} left its directive and departure record in place: {}",
                                               authority,
                                               nodeId,
                                               cause.message()));
    }

    /// A failed attempt of a reap chain, answered under the tenure ([#whileCurrent], #4138) and the attempt ([MarkRecords#answered]) the chain began under:
    /// a stale last attempt neither marks, nor sets [MarkRecord#retryDue] for the chain that replaced it, nor re-arms.
    private Promise<Unit> reapUnconfirmed(NodeId nodeId,
                                          long epoch,
                                          Attempt carried,
                                          int retriesLeft,
                                          org.pragmatica.lang.Cause cause) {
        return whileCurrent(epoch, REAP_CHAIN, nodeId, () -> attemptFailed(nodeId, epoch, carried, retriesLeft, cause));
    }

    /// A hold of the drain gate spends no retry (#4761): the next ask is given the retry it takes. It ends with the drain or its bound.
    Promise<Unit> attemptFailed(NodeId nodeId,
                                long epoch,
                                Attempt carried,
                                int budget,
                                org.pragmatica.lang.Cause cause) {
        var retriesLeft = isDrainHold(cause)
                          ? budget + 1
                          : budget;
        var before = retriesLeft <= 0
                     ? raiseMark(nodeId,
                                 carried,
                                 "after " + FAILED_REAP_RETRIES + " attempts: " + OperatorWarnings.recordedText(cause))
                     : marks.answered(nodeId,
                                      carried,
                                      held -> held.withRetryDue(true))
                            .onPresent(_ -> scheduleReapRetry(nodeId, epoch, carried, retriesLeft, cause));

        before.onEmpty(() -> reapAfterClear(nodeId, epoch, carried));

        return Promise.unitPromise();
    }

    @Contract
    private void scheduleReapRetry(NodeId nodeId,
                                   long epoch,
                                   Attempt carried,
                                   int retriesLeft,
                                   org.pragmatica.lang.Cause cause) {
        log.warn("CTM: reap of retired node {} not confirmed — {}; {} retries left",
                 nodeId,
                 cause.message(),
                 retriesLeft);
        SharedScheduler.schedule(() -> retryConfirmedReap(nodeId, epoch, carried, retriesLeft - 1), failedReapInterval());
    }

    @Contract
    void retryConfirmedReap(NodeId nodeId, long epoch, Attempt carried, int retriesLeft) {
        if (marks.answered(nodeId, carried, held -> held.withRetryDue(false)).filter(MarkRecord::retryDue).isEmpty()) {
            marks.askedAfterClear(nodeId,
                                  carried,
                                  MarkRecord::retryDue,
                                  held -> held.withRetryDue(false))
                 .onPresent(attempt -> reapAgain(nodeId, epoch, attempt));

            return;
        }
        // The timer outlives the tenure that armed it, and until a new tenure touches the record the attempt still matches.
        if (!tenure.holds(epoch)) {
            log.debug("CTM: reap retry of {} dropped — deactivated or re-activated since; the current activation's replay owns the instance",
                      nodeId);

            return;
        }

        if (!drainGraceChains.contains(nodeId) && liveness.demonstrablyLive(nodeId)) {
            parkAndMarkLive(nodeId, carried);

            return;
        }

        confirmedReap(nodeId, epoch, carried, retriesLeft);
    }

    /// (The drain-grace mark is cleared only where a chain STARTS ([#terminateRetired]): every gated chain starts there, and a retry consults the mark
    /// only for the chain it belongs to.)
    /// A gated retry found life: a live node is not terminated by a retry, but it is not dropped in silence either. It is parked for the next SWIM
    /// FAULTY and marked unconfirmed, so the operator is told; a later confirmation, or the node's rejoin, closes the warning. The drain-grace chain
    /// is never here: its node is a drained node that did not exit, alive by definition, and its retries are not gated.
    private void parkAndMarkLive(NodeId nodeId, Attempt carried) {
        park(nodeId, carried).onPresent(_ -> logLiveStop(nodeId));
        raiseMark(nodeId,
                  carried,
                  "the node shows life (" + liveness.evidence(nodeId)
                 + ") after a failed reap; a live node is not terminated by a retry");
    }

    @Contract
    private void logLiveStop(NodeId nodeId) {
        log.warn("CTM: retry of the confirmed reap of {} stopped — it shows life ({}); a live node is never terminated by a retry; re-armed by the next SWIM FAULTY for it",
                 nodeId,
                 liveness.evidence(nodeId));
    }

    private TimeSpan failedReapInterval() {
        return TimeSpan.timeSpan(Math.max(1L,
                                          autoHealConfig.provisioningTimeout().millis() / 6)).millis();
    }

    /// #1804 — WARN the refusal with its reason and, unless a chain of this activation is already pending for
    /// `nodeId`, start one. The chain is level-triggered: each tick re-reads the retirement verdict and the
    /// liveness evidence, and ends when the node is terminated, becomes protected (live, tracked or in flight — the
    /// activation replay's own protection, [MembershipLiveness#replayProtected]), the activation ends, or
    /// [#REFUSED_REAP_RETRIES] ticks are spent. A refusal arriving while a chain is pending only logs.
    @Contract
    private void parkRefusedReap(NodeId nodeId, String reason, long epoch, Attempt carried) {
        log.warn("CTM: reap of {} REFUSED — {}; retrying every {}ms", nodeId, reason, activationReplayGrace().millis());
        refusalPending(nodeId, epoch, carried, REFUSED_REAP_RETRIES);
    }

    /// Schedules the next tick for the attempt the refused verdict was asked for. If that attempt was ended meanwhile (the node joined again), or a tick is
    /// already pending, nothing is scheduled.
    @Contract
    private void refusalPending(NodeId nodeId, long epoch, Attempt carried, int retriesLeft) {
        marks.continued(nodeId,
                        carried,
                        held -> !held.refusalPending(),
                        held -> held.withRefusalPending(true))
             .onPresent(attempt -> scheduleRefusedRetry(nodeId, epoch, attempt, retriesLeft))
             .onEmpty(() -> logNotScheduled(nodeId, carried));
    }

    @Contract
    private void logNotScheduled(NodeId nodeId, Attempt carried) {
        if (marks.read(nodeId).attempt().equals(carried)) {
            log.debug("CTM: retry of the refused reap of {} not scheduled — one is pending", nodeId);

            return;
        }

        logEnded(nodeId);
    }

    @Contract
    private void scheduleRefusedRetry(NodeId nodeId, long epoch, Attempt carried, int retriesLeft) {
        SharedScheduler.schedule(() -> retryRefusedReap(nodeId, epoch, carried, retriesLeft), activationReplayGrace());
    }

    /// One tick of a refused-reap chain. A chain whose retry is no longer due (a reap started meanwhile) or whose attempt was ended stops, unless an
    /// operator clear ended it: the retry the clear left due goes on under the attempt held now; a deposed view never reaps, the next activation's replay owns the
    /// instance. Evidence of
    /// life stops the chain and parks the reap for the next SWIM FAULTY, exactly as [#reapUnlessLive] abandons.
    @Contract
    void retryRefusedReap(NodeId nodeId, long epoch, Attempt carried, int retriesLeft) {
        marks.continued(nodeId,
                        carried,
                        MarkRecord::refusalPending,
                        held -> held.withRefusalPending(false))
             .onPresent(attempt -> refusedReapDue(nodeId, epoch, attempt, retriesLeft));
    }

    @Contract
    private void refusedReapDue(NodeId nodeId, long epoch, Attempt carried, int retriesLeft) {
        if (!tenure.holds(epoch)) {
            log.debug("CTM: refused reap of {} dropped — deactivated or re-activated since; the current activation's replay owns the instance",
                      nodeId);

            return;
        }

        if (liveness.replayProtected(nodeId)) {
            abandonRefusedReap(nodeId, carried);

            return;
        }
        // #1038: a retry of a refusal is an automatic deletion; the sink ([#confirmedReap]) holds it.
        retirementRefusal.get()
                         .apply(nodeId)
                         .onPresent(reason -> continueRefusedReap(nodeId, epoch, carried, retriesLeft, reason))
                         .onEmpty(() -> terminateRetired(nodeId, epoch, carried));
    }

    @Contract
    private void continueRefusedReap(NodeId nodeId, long epoch, Attempt carried, int retriesLeft, String reason) {
        if (retriesLeft <= 0) {
            raiseMark(nodeId, carried, "after " + REFUSED_REAP_RETRIES + " attempts, refused: " + reason).onEmpty(() -> reapAfterClear(nodeId,
                                                                                                                                       epoch,
                                                                                                                                       carried));

            return;
        }

        log.warn("CTM: reap of {} still REFUSED — {}; {} retries left", nodeId, reason, retriesLeft);
        refusalPending(nodeId, epoch, carried, retriesLeft - 1);
    }

    @Contract
    private void abandonRefusedReap(NodeId nodeId, Attempt carried) {
        park(nodeId, carried).onPresent(_ -> logRefusedStop(nodeId));
    }

    @Contract
    private void logRefusedStop(NodeId nodeId) {
        log.warn("CTM: refused reap of {} stopped — it is protected ({}, tracked={}, inFlight={}); a live, tracked or booting node is never terminated; re-armed by the next SWIM FAULTY for it",
                 nodeId,
                 liveness.evidence(nodeId),
                 liveness.trackedMembers().get().contains(nodeId),
                 liveness.inFlightProvisioning().get().contains(nodeId));
    }

    /// Core orphan sweep. Activation and then the periodic lifecycle poll ([#runLifecycleSweepIfDue], at most once per
    /// [#lifecycleSweepInterval]) reconcile this cluster's core instances, because nothing else replays reaps a previous leader
    /// skipped or never received; one sweep at a time per activation. A queued `NodeRemoved`
    /// can be delivered while every CTM is inactive and is then dropped, and a refused grace reap is not
    /// retried. Two inventory reads are taken [#activationReplayGrace] apart. An instance is terminated only
    /// when, at BOTH reads, its node is neither tracked by the FSM, nor showing independent evidence of life,
    /// nor a replacement still in flight ([MembershipLiveness#replayProtected]). Each read, and the terminate
    /// once the second read resolves, acts only while this activation is still current, active and quorum-safe;
    /// otherwise it yields nothing.
    @Contract
    private void scheduleActivationReplay(long epoch) {
        scheduleOrphanSweep(false, epoch);
    }

    /// `skipMarked`: a periodic sweep leaves a node already marked unconfirmed to the mark re-check; the activation replay does not, because a
    /// mark a previous leader left is closed by whichever leader confirms ([#adoptPersistedMarks]).
    @Contract
    private void scheduleOrphanSweep(boolean skipMarked, long epoch) {
        if (replayRunning.getAndSet(epoch) == epoch) {
            return;
        }

        replayCandidates(epoch).flatMap(first -> replayAfterGrace(epoch, first, skipMarked))
                        .timeout(activationReplayGrace().plus(TimeSpan.timeSpan(30).seconds()))
                        .onFailure(cause -> log.warn("Core inventory reconciliation deferred: {}",
                                                     cause.message()))
                        .onResultRun(() -> replayRunning.compareAndSet(epoch, NOT_RUN));
    }

    /// R4 grace — `provisioningTimeout` (60s default). Derived: it is the window the CTM already grants a
    /// dispatched node to boot and join, and the drain grace itself. An instance unprotected at two reads that
    /// far apart has been absent for a whole provisioning window.
    private TimeSpan activationReplayGrace() {
        return autoHealConfig.provisioningTimeout();
    }

    private Promise<Unit> replayAfterGrace(long epoch, Set<NodeId> firstRead, boolean skipMarked) {
        return firstRead.isEmpty()
               ? Promise.unitPromise()
               : Promise.promise(activationReplayGrace(),
                                 () -> Result.success(firstRead))
                        .flatMap(first -> replayCandidates(epoch).map(second -> reapConfirmedOrphans(epoch,
                                                                                                     first,
                                                                                                     second,
                                                                                                     skipMarked)));
    }

    private Unit reapConfirmedOrphans(long epoch, Set<NodeId> first, Set<NodeId> second, boolean skipMarked) {
        terminateOrphans(epoch, first, second, skipMarked);

        return unit();
    }

    /// The listing is asynchronous, so the activation that was current when the second read was ISSUED can be
    /// deposed or superseded by the time it RESOLVES (verify-1057-r2 S2). The terminate re-checks
    /// [#replayMayAct] at resolution; a deposed view terminates nothing.
    @Contract
    private void terminateOrphans(long epoch, Set<NodeId> firstRead, Set<NodeId> secondRead, boolean skipMarked) {
        if (!replayMayAct(epoch)) {
            log.debug("CTM: activation replay — second read resolved after this activation ended; terminating nothing");

            return;
        }

        firstRead.stream()
                 .filter(secondRead::contains)
                 .filter(nodeId -> !skipMarked || isUnmarked(nodeId))
                 .forEach(nodeId -> terminateOrphan(nodeId, epoch));
    }

    /// A node already marked unconfirmed is revisited by [#recheckUnconfirmed], one attempt per interval: the sweep does not start
    /// another confirmed-reap chain for it (ruling 317923624: never unbounded per-orphan calls). A mark a previous leader left is in the
    /// set too: [#adoptPersistedMarks] adds it at activation, before the first sweep.
    private boolean isUnmarked(NodeId nodeId) {
        return ! marks.read(nodeId)
                      .warningOpen();
    }

    /// The node can join on the membership thread after the second read found no life. The attempt is asked before the evidence is read again: a join before the
    /// ask shows as life, one after it has ended the attempt ([#terminateDeparted]).
    @Contract
    private void terminateOrphan(NodeId nodeId, long epoch) {
        var carried = asked(nodeId, epoch);

        if (liveness.replayProtected(nodeId)) {
            log.info("CTM: activation replay — {} shows life after its second read ({}); terminating nothing",
                     nodeId,
                     liveness.evidence(nodeId));

            return;
        }

        log.warn("CTM: activation replay — instance of {} was untracked, not live and not in flight at two reads {}ms apart; terminating",
                 nodeId,
                 activationReplayGrace().millis());
        // UNCONFIRMED means "tried and not confirmed": the orphan is marked only if its terminate attempts fail ([#confirmedReap]); a mark a previous
        // leader left is inherited ([#adoptPersistedMarks]) and closed by whichever leader confirms.
        // The sweep listed an instance under the id at both reads: evidence for a confirmed node's reap to look again ([#reuseEvidence]).
        reuseEvidence.add(nodeId);
        terminateDeparted(nodeId, epoch, carried);
    }

    /// The unprotected core instances of THIS cluster, or none when the read must not act: a stale activation,
    /// an inactive CTM, a view that is not quorum-safe, or no cluster name to scope the listing. A failed listing
    /// is logged and yields none — the next periodic pass retries without treating failure as absence.
    private Promise<Set<NodeId>> replayCandidates(long epoch) {
        return replayMayAct(epoch)
               ? resolveClusterName().fold(() -> Promise.success(Set.<NodeId> of()),
                                           clusterName -> unprotectedCoreInstances(epoch, clusterName))
               : Promise.success(Set.of());
    }

    private boolean replayMayAct(long epoch) {
        return tenure.holds(epoch) && quorumSafe(liveness.coreCountedMembers().get().size(),
                                                 liveness.configuredCoreCount().getAsInt());
    }

    private Promise<Set<NodeId>> unprotectedCoreInstances(long epoch, ClusterName clusterName) {
        return lifecycleManager.listInstances(Map.of("aether-cluster",
                                                     clusterName.value(),
                                                     "aether-role",
                                                     CORE_ROLE_LABEL))
                               .map(instances -> unprotectedNodeIds(epoch, instances))
                               .onFailure(cause -> log.warn("CTM: activation replay inventory listing failed — nothing replayed this activation: {}",
                                                            cause.message()))
                               .fold(result -> Promise.success(result.or(Set.of())));
    }

    private Set<NodeId> unprotectedNodeIds(long epoch, List<InstanceInfo> instances) {
        var pairedAndLive = nodeReplacements.get().retirementProtected();

        return nodeIdsOf(instances).filter(nodeId -> !nodeId.equals(observer.self().id()))
                        // #1543 E: a live pairing protects its replacement (possibly still booting on a new leader) and its original
                        .filter(nodeId -> !pairedAndLive.contains(nodeId))
                        .filter(nodeId -> unprotectedOrParked(epoch, nodeId))
                        .collect(Collectors.toSet());
    }

    /// SF-1 (verify-1057-r3) — a listed instance the replay skips ONLY because raw SWIM still reports its node alive
    /// ([MembershipLiveness#swimOnlyProtected]) is PARKED, not forgotten: a parked reap dies with the activation that
    /// parked it (`deactivate()`), and the new leader's own SWIM can still hold the dead node SUSPECTED at its first
    /// read, so the FAULTY edge that follows would otherwise re-arm nothing until the next activation. Parking here
    /// closes that window; the reap it re-arms is still evidence-gated. Nothing else is parked.
    private boolean unprotectedOrParked(long epoch, NodeId nodeId) {
        if (!liveness.replayProtected(nodeId)) {
            return true;
        }

        if (liveness.swimOnlyProtected(nodeId)) {
            parkProtected(nodeId, asked(nodeId, epoch, held -> held));
        }

        return false;
    }

    /// The node can join on the membership thread at any point of the replay. The attempt is asked before the evidence is read again: a join before the ask
    /// shows as a counted member, one after it has ended the attempt, so nothing is parked for the new incarnation.
    @Contract
    private void parkProtected(NodeId nodeId, MarkRecords.Asked asked) {
        if (!liveness.swimOnlyProtected(nodeId)) {
            return;
        }

        park(nodeId, asked.attempt()).filter(_ -> !asked.before()
                                                        .parked()).onPresent(_ -> logReplayParked(nodeId));
    }

    @Contract
    private void logReplayParked(NodeId nodeId) {
        log.info("CTM: activation replay — instance of {} is protected only by SWIM life ({}); parked, re-armed by the next SWIM FAULTY for it",
                 nodeId,
                 liveness.evidence(nodeId));
    }

    /// The parseable node ids carried by listed instances. An instance without a node-id label cannot be
    /// terminated through the node-id path and is skipped, as in the worker reconcile.
    private static Stream<NodeId> nodeIdsOf(List<InstanceInfo> instances) {
        return instances.stream()
                        .flatMap(instance -> instance.nodeId()
                                                     .stream())
                        .flatMap(raw -> NodeId.nodeId(raw)
                                              .option()
                                              .stream());
    }

    /// Membership v2 / E2 — public reconcile. CTM no longer drives a slot loop; the
    /// `LeaderReconciler` (spec §7) owns state-derived reconciliation and actuates CTM via
    /// `provisionReplacement`/`drainNode`. No-op success.
    @Override
    public Promise<Unit> reconcile() {
        log.debug("CTM v2: reconcile requested — no-op (LeaderReconciler owns reconciliation)");

        return Promise.success(unit());
    }

    @Contract
    @Override
    public void activate() {
        // G44 F3, G45: a terminal fact is a level: the sink feeds the dead life of EVERY Dead member (open entry or not) to the one reconciler, so an
        // entry whose target died while no leader held authority ends with no new DEAD edge, and an ACCEPT of that life is refused. Called AFTER the
        // monitor is released: the membership read and the ledger writes never run under it (G45 L1). G45.2: it carries the stamp the first half took
        // under the monitor, and feeds only while that tenure is current, so a deactivate (or a later activation) between the two halves leaves it
        // nothing to feed. 0 (already active) is never current.
        drainSink.activated(activatedUnderMonitor());
    }

    /// The first half of [#activate]: publishes the tenure and answers its sink stamp, 0 when a tenure was already current.
    private synchronized long activatedUnderMonitor() {
        if (tenure.current() != 0) {
            return 0L;
        }
        // E4 (#3413 G26 r2 M4): the sighting set and the read-marker map belong to one tenure, so both are cleared BEFORE the tenure is published; a
        // read of the earlier tenure still in flight completes against a map that no longer holds its issue, which makes it a no-op (M5).
        e4Sightings.clear();
        e4Issues.clear();
        // #4398: a placement pass that was running when the earlier tenure ended can read the text after `deactivate` cleared the memory.
        storedConfig.clear();
        // The tenure is published by ONE write (begin), under this monitor: every deferred reap and replay read started under this
        // activation carries its epoch, and a re-check or resolution that finds another tenure drops out.
        var e = tenure.begin();
        // G45.2: the sink's stamp is taken in the same step, under this monitor, so it is current exactly while this tenure is (ended by deactivate).
        var stamp = drainSink.activating();

        adoptManagerEntries(e);
        incarnations.clear();
        workerReconcileInFlight.set(false);
        workerReconcilePending.set(false);
        recordedPlacements.clear();
        workerJoins.reset();
        resetProvisioningCircuit("activate (leader handoff)");
        formationAnchorMs.set(nowMs());
        // CTM v2: the internal slot-reconcile loop is OFF. The LeaderReconciler (spec §7) owns
        // state-derived reconciliation and actuates CTM via provisionReplacement/drainNode. CTM
        // only establishes its reconciler state for observability — it neither seeds slots nor
        // schedules a safety-net reconcile poll.
        activateWithCurrentTopology(e);
        // RFC-0017 stage 5 — leader gain is a worker-convergence point: a scale committed under the
        // previous leader may have died mid-provisioning, and only the active CTM acts on it.
        reconcileWorkerTopologyIn(e);
        startWorkerTopologyPolling(e,
                                   TimeSpan.timeSpan(10).seconds());
        startUnconfirmedRecheck(e);
        adoptPersistedMarks(e);
        // #1050 R4 — activation replay: reap orphaned core instances that nothing else replays. The periodic poll then repeats the
        // sweep at the low bounded rate of [#lifecycleSweepInterval], counted from here.
        lastSweepMs.set(nowMs());
        scheduleActivationReplay(e);
        // #689 — re-compare every retained provisioning intent against what membership holds now.
        rederiveRoleMismatches();

        return stamp;
    }

    /// G43: a manager attempt is held by the manager ROLE, not by the leader instance. The next leader derives the attempts from the committed
    /// ledger, the one source: every open entry of origin MANAGER, started or not, becomes a pending DRAIN attempt that carries the entry's own
    /// AcceptId, so a `drainNode` of its target joins it (never a second attempt over the entry, refused `NotHeld`) and its grace END ends the
    /// entry, as the issuer's would have. The ledger does not record a reason, so an adopted attempt has none: its grace expiry ends the entry
    /// and reaps nothing (marked guess). The sink is told the id, so the END it issues names the entry's attempt. Called under the monitor.
    @Contract
    private void adoptManagerEntries(long e) {
        drainLedgerReader.get()
                         .get()
                         .map(DrainLedger::queue)
                         .or(List.of())
                         .stream()
                         .filter(entry -> entry.origin() == Origin.MANAGER)
                         .forEach(entry -> adoptManagerEntry(entry, e));
    }

    @Contract
    private void adoptManagerEntry(OpenDrain entry, long e) {
        var attempt = DrainAttempt.drainAttempt(DrainAttempt.Kind.DRAIN,
                                                Option.none(),
                                                e,
                                                drainSeq.incrementAndGet(),
                                                entry.acceptId(),
                                                Promise.success(unit()));

        pendingDrains.put(entry.target(), attempt);
        drainSink.adopt(entry);
        scheduleGraceTerminate(entry.target(), attempt.seq());
    }

    @Contract
    private void activateWithCurrentTopology(long e) {
        var actual = observer.reportedActiveNodeCount();
        var desired = activationDesiredSize();
        var readyCount = observer.readyNodeCount();
        var effectiveActual = Math.max(actual, readyCount);
        var clusterWasFormed = readyCount > 0;

        log.info("CTM: Activated, desired={}, active={}, ready={}", desired, actual, readyCount);
        if (desired == 0) {
            transitionTo(new NodeReconcilerState.Converged());
            log.info("CTM: Activated without desiredCoreSize (snapshot not yet projected); awaiting snapshot bump");

            return;
        }

        if (effectiveActual >= desired) {
            transitionTo(new NodeReconcilerState.Converged());
            log.info("CTM: Cluster at target size, skipping formation");
        } else if (clusterWasFormed && effectiveActual >= desired - 1) {
            activateWithLeaderFailover(effectiveActual, desired);
        } else {
            activateWithFormation(e);
        }
    }

    private int activationDesiredSize() {
        var fromSnapshot = snapshotDesiredCoreSize();

        if (fromSnapshot > 0) {
            return fromSnapshot;
        }
        // clusterSize() includes SWIM-faulty nodes, returning pre-kill count during the snapshot-gap after failover
        return clusterConfigReader.get()
                                  .map(ClusterConfigValue::coreCount)
                                  .or(() -> observer.clusterSize());
    }

    @Contract
    private void activateWithLeaderFailover(int effectiveActual, int desired) {
        transitionTo(new NodeReconcilerState.Converged());
        log.info("CTM: Leader failover detected ({}/{})", effectiveActual, desired);
    }

    @Contract
    private void activateWithFormation(long e) {
        transitionTo(new NodeReconcilerState.Forming(nowInstant()));
        SharedScheduler.schedule(() -> checkFormationComplete(e), autoHealConfig.startupCooldown());
    }

    @Contract
    @Override
    public synchronized void deactivate() {
        if (!tenure.end()) {
            return;
        }

        transitionTo(new NodeReconcilerState.Inactive("deactivated (not leader)"));
        // A deposed view never reaps: parked (abandoned) reaps die with the activation ([MarkRecords#takeParked] compares the tenure). The next
        // activation's replay re-parks any such instance its own SWIM still reports alive (SF-1) and reaps the rest.
        // The held mark is this leader's: the next leader's sweep finds the instance again and holds it under its own mark.
        heldReaps.clear();
        heldScaling.clear();
        storedConfig.clear();
        // The evidence a trigger of this activation recorded dies with its chains (dropped by the epoch check).
        reuseEvidence.clear();
        // E4 (#3413 G31 R1/E43): a read marker is visible only in the tenure that issued it, so it ends with the tenure (the tenure has ended above,
        // so a put that arrives later is refused by [#e4Marked]); a completion of a read issued under this tenure then finds no marker and runs nothing.
        e4Issues.clear();
        inventoryWaitRef.set(null);
        workerTopologyPolling.cancel();
        unconfirmedRecheck.cancel();
        // G43: no END. A node that lost authority does not end entries (its END is refused `NotActive` anyway); the entries stay in the ledger
        // and the next leader derives its held attempts from it at activation. Only this view's map is dropped.
        pendingDrains.clear();
        // G44.2: the activation's terminal-fact retries belong to this tenure and end with it.
        drainSink.deactivated();
        log.info("CTM: Deactivated");
    }

    /// The activation epoch while active, 0 otherwise. One read of the tenure, which is one published value: no window in which
    /// "active" and the previous activation's epoch are seen together. Lock-free: never called under the KVStore monitor, so it must
    /// not take this manager's monitor (`activate`/`deactivate` are synchronized).
    @Override
    public long drainTenure() {
        return tenure.current();
    }

    @Override
    public TopologyObserver observer() {
        return observer;
    }

    @Override
    public NodeInfo self() {
        return observer.self();
    }

    @Override
    public Option<NodeInfo> get(NodeId id) {
        return observer.get(id);
    }

    @Override
    public int clusterSize() {
        return observer.clusterSize();
    }

    @Override
    public Option<NodeId> reverseLookup(SocketAddress socketAddress) {
        return observer.reverseLookup(socketAddress);
    }

    @Override
    public Promise<Unit> start() {
        return observer.start();
    }

    @Override
    public Promise<Unit> stop() {
        deactivate();

        return observer.stop();
    }

    @Override
    public TimeSpan pingInterval() {
        return observer.pingInterval();
    }

    @Override
    public TimeSpan helloTimeout() {
        return observer.helloTimeout();
    }

    @Override
    public Option<TlsConfig> tls() {
        return observer.tls();
    }

    @Override
    public Option<NodeState> getState(NodeId id) {
        return observer.getState(id);
    }

    @Override
    public List<NodeId> topology() {
        return observer.topology();
    }

    @Contract
    private void transitionTo(NodeReconcilerState newState) {
        var previous = stateRef.getAndSet(newState);

        log.info("CTM state: {} -> {}",
                 stateName(previous),
                 stateName(newState));
    }

    @Contract
    private void checkFormationComplete(long e) {
        if (!tenure.holds(e)) {
            return;
        }

        if (! (stateRef.get() instanceof NodeReconcilerState.Forming)) {
            return;
        }

        var actual = observer.reportedActiveNodeCount();
        var desired = snapshotDesiredCoreSize();

        if (desired == 0) {
            return;
        }

        if (actual >= desired) {
            transitionTo(new NodeReconcilerState.Converged());
            log.info("CTM: Cluster formation complete ({}/{})", actual, desired);
        } else {
            handleFormationCooldownExpired(actual, desired);
        }
    }

    @Contract
    private void handleFormationCooldownExpired(int actual, int desired) {
        log.info("CTM: Formation cooldown expired, cluster at {}/{}", actual, desired);
        transitionTo(new NodeReconcilerState.Converged());
    }

    @Contract
    private void cancelInFlightProvisions(String reason) {
        if (inFlightProvisions.isEmpty()) {
            return;
        }

        var size = inFlightProvisions.size();

        log.info("CTM: cancelling {} in-flight provision(s) ({})", size, reason);
        inFlightProvisions.values().forEach(Promise::cancel);
        inFlightProvisions.clear();
    }

    /// The cluster this CTM heals, parsed from the KV `ClusterConfigValue`. The KV record keeps a
    /// `String` (the `aether/slice` module deliberately does not depend on these layers), so the
    /// conversion happens HERE, once, and both consumers — the provisioner-state reset sweep and the
    /// replacement provisioning context — read the same [Option]. Empty means the cluster config is
    /// not yet seeded; a provider then declines to stamp or sweep rather than guessing a scope.
    private Option<ClusterName> resolveClusterName() {
        return clusterConfigReader.get()
                                  .map(ClusterConfigValue::clusterName)
                                  .flatMap(ClusterName::maybeClusterName);
    }

    private ProvisionContext buildProvisionContext(NodeId newNodeId, NodeRole intendedRole, SourceName sourceName) {
        // Always include self as a fallback bootstrap target — the CTM runs on the leader, which
        // is alive by definition. Without this fallback, transient "no healthy remote peers"
        // windows during chaos (e.g., a leader has just decommissioned several SWIM-faulty peers
        // and the surviving peer's health entries are still propagating) would yield an empty
        // PEERS list, the new container would cold-boot in isolation, and `DockerComputeProvider.
        // preflightCheck` would defensively reject it. Including self guarantees the replacement
        // can always reach at least one live consensus peer.
        var selfEntry = formatPeerEntry(observer.self());
        var isDiscoveredAndLive = ((Predicate<NodeId>) this::isDiscoveredPeer).and(liveObservedPeer());
        var remoteEntries = observer.topology()
                                    .stream()
                                    .filter(isDiscoveredAndLive)
                                    .flatMap(nodeId -> observer.get(nodeId)
                                                               .stream())
                                    .map(ClusterTopologyManagerRecord::formatPeerEntry)
                                    .filter(entry -> !entry.equals(selfEntry));
        var peers = Stream.concat(Stream.of(selfEntry), remoteEntries).collect(Collectors.joining(","));
        var clusterName = resolveClusterName();
        // Thread the leader-minted identity through so the provisioned node boots under exactly
        // this id (provider injects it as AETHER_NODE_ID / Docker container name; the node adopts
        // it as `self`). NodeId.id() is `node-<lowercase-ULID>` — alphanumeric + hyphen, a valid
        // Docker container name and cluster boot identity. The intended role (Wave 2 / W4) rides
        // the same context so the provider stamps AETHER_ROLE / aether.role explicitly instead of
        // inheriting the provisioning host's env, and `sourceName` rides it so the provider's
        // `aether-source` label round-trips with the reconcile pass's inventory selector.
        return ProvisionContext.forReplacement(clusterName,
                                               intendedRole.value(),
                                               sourceName,
                                               newNodeId.id(),
                                               peers,
                                               snapshotDesiredCoreSize());
    }

    /// Discovery, NOT liveness — and the name now says so (#558).
    ///
    /// This was `isHealthyPeer`, reading `state.health() == NodeHealth.HEALTHY`. Nothing ever drove
    /// a node out of HEALTHY, so the predicate was constant-true for every discovered node and the
    /// filter at its call site was an identity function. Deleting the dead health vocabulary makes
    /// that explicit rather than changing it: the behaviour here is unchanged. Liveness is now a
    /// SEPARATE filter — see [#liveObservedPeer] — applied alongside this one at the call site
    /// (#678), not folded into this predicate's meaning.
    private boolean isDiscoveredPeer(NodeId nodeId) {
        return observer.getState(nodeId)
                       .isPresent();
    }

    /// #678 — the real liveness gate `isDiscoveredPeer` never was. `buildProvisionContext` is the
    /// COLD-PATH PEERS fallback used when the reconciler's live `clusterMembers` set is empty (see
    /// [#provisionReplacement]'s class docstring); before this, its only filter was discovery
    /// (`isDiscoveredPeer`), which admits a peer the instant SWIM gossip first mentions it and never
    /// removes it — a just-killed host stays "discovered" forever, so a cold-path replacement could
    /// be seeded with a dead peer, contradicting the class docstring's claim that seeding from a live
    /// set "keeps just-killed hostnames out of the PEERS list."
    ///
    /// Sources the SAME observed-reachability projection the observer's own quorum arithmetic
    /// trusts: `snapshotSource.currentMembershipView()` is, in production
    /// (`PresenceGenerationSnapshotSource`), backed by `MembershipFsm.coreObservedMembers` — core
    /// members narrowed to first-hand reachability evidence (a completed QUIC handshake or a SWIM
    /// ALIVE observation), plus self. `coreMemberIds()` on that view IS that projection (`#557`,
    /// and `NodeState` for why discovery carries no health). No new dependency: this
    /// module already holds `snapshotSource` for `resolveClusterName` reads elsewhere.
    ///
    /// Before any snapshot exists (BOOTING — no reachability evidence has been latched yet, e.g. a
    /// fresh leader that has not completed a single QUIC handshake), there is nothing to narrow by;
    /// this returns "everyone discovered passes", matching every other BOOTING/NORMAL fallback in
    /// this file (`resolveClusterName`) rather than inventing a stricter
    /// cold-start behaviour nothing else in the class uses.
    private Predicate<NodeId> liveObservedPeer() {
        return snapshotSource.currentMembershipView()
                             .map(view -> (Predicate<NodeId>) view.coreMemberIds()::contains)
                             .or(() -> _ -> true);
    }

    private static String formatPeerEntry(NodeInfo info) {
        var hostname = info.address().host();

        return info.id()
                   .id() + ":" + hostname + ":" + info.address()
                                                      .port();
    }

    /// #1650 F1: zones are balanced WITHIN the source being provisioned. A zone is a provider location, so
    /// another source's zone names a place this source's provider may not have -- Hetzner would put the node
    /// there, AWS and GCP would fail the create. Counting across sources only stayed harmless while zone labels
    /// were rarely populated; stamped labels made it steer a zoneless source into another source's zone.
    private Option<PlacementHint> computePlacementHint(SourceName sourceName) {
        var zoneCounts = observer.topology()
                                 .stream()
                                 .filter(nodeId -> sourceLabel(nodeId).equals(sourceName))
                                 .map(this::zoneLabel)
                                 .filter(z -> !z.isEmpty())
                                 .collect(Collectors.groupingBy(z -> z,
                                                                Collectors.counting()));

        if (zoneCounts.isEmpty()) {
            return Option.empty();
        }

        var minCount = zoneCounts.values().stream().mapToLong(Long::longValue).min().orElse(0L);
        var underRepresented = zoneCounts.entrySet()
                                         .stream()
                                         .filter(e -> e.getValue() == minCount)
                                         .map(Map.Entry::getKey)
                                         .toList();

        if (underRepresented.size() == 1) {
            return Option.some(PlacementHint.zoneHint(underRepresented.getFirst()));
        }

        var overRepresented = zoneCounts.entrySet()
                                        .stream()
                                        .filter(e -> e.getValue() > minCount)
                                        .map(Map.Entry::getKey)
                                        .collect(Collectors.toSet());

        if (overRepresented.isEmpty()) {
            return Option.empty();
        }

        return Option.some(PlacementHint.antiAffinityHint(overRepresented));
    }

    /// A node without a source label belongs to [SourceName#DEFAULT], as it does everywhere a source is derived.
    private SourceName sourceLabel(NodeId nodeId) {
        return observer.get(nodeId)
                       .map(info -> SourceName.sourceNameOrDefault(info.labels().getOrDefault(LABEL_SOURCE, "")))
                       .or(SourceName.DEFAULT);
    }

    private String zoneLabel(NodeId nodeId) {
        return observer.get(nodeId)
                       .map(info -> info.labels()
                                        .getOrDefault(LABEL_ZONE, ""))
                       .or("");
    }

    private static String stateName(NodeReconcilerState state) {
        return switch (state) {
            case NodeReconcilerState.Inactive inactive -> "Inactive(" + inactive.reason() + ")";
            case NodeReconcilerState.Forming _ -> "Forming";
            case NodeReconcilerState.Converged _ -> "Converged";
            case NodeReconcilerState.Reconciling r -> "Reconciling(" + r.currentSize() + "/" + r.targetSize() + ")";
        };
    }
}
