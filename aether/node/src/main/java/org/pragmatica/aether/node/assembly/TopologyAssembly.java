// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.api.ClusterEvent;
import org.pragmatica.aether.api.ClusterEventAggregator;
import org.pragmatica.aether.api.ManagementServer;
import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.deployment.cluster.CapacityControlledLifecycle;
import org.pragmatica.aether.deployment.cluster.CapacityView;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager;
import org.pragmatica.aether.deployment.cluster.CommunityPlacementReconciler;
import org.pragmatica.aether.deployment.cluster.CommunityRetirementIndex;
import org.pragmatica.aether.deployment.cluster.CoreVoterReconciler;
import org.pragmatica.aether.deployment.cluster.DrainReason;
import org.pragmatica.aether.deployment.cluster.MembershipLiveness;
import org.pragmatica.aether.deployment.cluster.NodeLifecycleManager;
import org.pragmatica.aether.deployment.cluster.NodeReplacementIndex;
import org.pragmatica.aether.deployment.cluster.NodeReplacementPlanner;
import org.pragmatica.aether.deployment.cluster.SliceOwnershipQuery;
import org.pragmatica.aether.deployment.cluster.SourceComputeRegistry;
import org.pragmatica.aether.deployment.cluster.UpgradeRunIndex;
import org.pragmatica.aether.deployment.membership.MembershipConfig;
import org.pragmatica.aether.deployment.membership.committed.RecordBackedMembership;
import org.pragmatica.aether.deployment.membership.fsm.CoreHealth;
import org.pragmatica.aether.deployment.membership.fsm.MemberDescriptor;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.deployment.membership.ntt.CoreMembershipSource;
import org.pragmatica.aether.deployment.membership.ntt.LeaderReconciler;
import org.pragmatica.aether.deployment.membership.ntt.SurplusDrainBlock;
import org.pragmatica.aether.deployment.membership.ntt.PresenceSampler;
import org.pragmatica.aether.deployment.membership.phase.ClusterPhaseView;
import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.EnvironmentIntegration;
import org.pragmatica.aether.environment.ProvisionContext;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.aether.metrics.ClusterSyncCollector;
import org.pragmatica.aether.metrics.ClusterSyncScheduler;
import org.pragmatica.aether.node.AdvertisedVersion;
import org.pragmatica.aether.node.AetherNode.VoterBootstrapError;
import org.pragmatica.aether.node.AetherNodeConfig;
import org.pragmatica.aether.node.CommittedDeadVoters;
import org.pragmatica.aether.node.CoreAdmission;
import org.pragmatica.aether.node.FailedVoterEvidence;
import org.pragmatica.aether.node.LeaderTerm;
import org.pragmatica.aether.node.NodeReplacementWiring;
import org.pragmatica.aether.node.StuckSyncingVoters;
import org.pragmatica.aether.node.UpgradeRunWiring;
import org.pragmatica.aether.node.assembly.DrainAssembly;
import org.pragmatica.aether.node.health.CoreSwimHealthDetector;
import org.pragmatica.aether.slice.*;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.SliceRowSource;
import org.pragmatica.aether.slice.kvstore.AetherValue.AutoHealStateValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.worker.governor.CommunityDrainCoordinator;
import org.pragmatica.aether.worker.governor.CommunityPlacementMessage;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.cluster.state.kvstore.*;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.config.toml.TomlDocument;
import org.pragmatica.config.toml.TomlParser;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderManager;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.dht.DHTNode;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Lazy;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.lang.utils.TimeSource;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.utility.warning.OperatorWarningSink;

import static org.pragmatica.aether.node.AetherNode.CONFIG_PATH_PROPERTY;
import static org.pragmatica.aether.node.AetherNode.GENESIS_RETRY_INTERVAL;
import static org.pragmatica.aether.node.AetherNode.LOG;
import static org.pragmatica.aether.node.AetherNode.PHASE_WATCH_INTERVAL;
import static org.pragmatica.aether.node.AetherNode.completeRoster;
import static org.pragmatica.aether.node.AetherNode.configuredVoters;
import static org.pragmatica.aether.node.AetherNode.configuredWorker;
import static org.pragmatica.aether.node.AetherNode.discoveredCores;
import static org.pragmatica.aether.node.AetherNode.excludedCoreNodes;
import static org.pragmatica.aether.node.AetherNode.installedVoterIds;
import static org.pragmatica.aether.node.AetherNode.readyCoreCandidates;
import static org.pragmatica.aether.node.AetherNode.retirementEligibleCore;
import static org.pragmatica.aether.node.AetherNode.swimAliveForCoConfirmation;


/// The topology unit of the node assembly: the node source lifecycle, the community-retirement, node-replacement and
/// upgrade-run indexes and their restore hooks, the cluster topology manager with its core admission and voter
/// reconciler, the community placement reconciler and its drain routes, and the leader reconciler with the replacement
/// and upgrade wiring. Moved out of `AetherNode` without change; the root calls the phases in the order it always ran them.
public sealed interface TopologyAssembly {
    /// C-RAB-R1 (2): the minimum voter count a committed-dead voter's removal without a ready replacement must not go below (the
    /// ruling's default 3, itself a marked guess). Not the committed `coreMin`: that defaults to the cluster size (`TopologyConfig`),
    /// so at a default 5-core cluster it would forbid the ruled 5-to-3 shrink. No configuration key carries a separate voter minimum.
    int DEFAULT_VOTER_FLOOR = 3;

    /// What `sourceLifecycle` reads from the assembly built so far.
    record SourceLifecycleInputs(AetherNodeConfig config,
                                 KVStore<AetherKey, AetherValue> kvStore,
                                 RabiaNode<KVCommand<AetherKey>> clusterNode,
                                 AtomicReference<MembershipFsm> membershipFsmRef) {}

    /// The node source lifecycle manager and the capacity-controlled lifecycle over it.
    static CapacityControlledLifecycle sourceLifecycle(SourceLifecycleInputs in) {
        var config = in.config();
        var kvStore = in.kvStore();
        var clusterNode = in.clusterNode();
        var membershipFsmRef = in.membershipFsmRef();
        var sourceLifecycle = sourceLifecycleManager(config.environment(),
                                                     config.configProvider(),
                                                     config.clusterName(),
                                                     config.autoHeal().maxNodes(),
                                                     () -> kvStore.get(AetherKey.ClusterConfigKey.CURRENT)
                                                                  .filter(value -> value instanceof AetherValue.ClusterConfigValue)
                                                                  .map(value -> (AetherValue.ClusterConfigValue) value),
                                                     node -> computeSource(node,
                                                                           id -> kvStore.get(new AetherKey.NodePlacementKey(id))
                                                                                        .filter(value -> value instanceof AetherValue.NodePlacementValue)
                                                                                        .map(value -> (AetherValue.NodePlacementValue) value),
                                                                           id -> Option.option(membershipFsmRef.get()).flatMap(fsm -> fsm.memberDescriptor(id))));
        var lifecycleManager = org.pragmatica.aether.deployment.cluster.CapacityControlledLifecycle.capacityControlledLifecycle(sourceLifecycle,
                                                                                                                                config.self(),
                                                                                                                                kvStore,
                                                                                                                                commands -> clusterNode.apply(commands),
                                                                                                                                clusterNode.leaderManager()::isLeader,
                                                                                                                                () -> config.autoHeal()
                                                                                                                                            .maxNodes()
                                                                                                                                            .or(Integer.MAX_VALUE))
                                                                                                   .withApplyTimeout(config.protocol()
                                                                                                                           .applyTimeout());

        return lifecycleManager;
    }

    /// What `retirementIndexes` reads from the assembly built so far.
    record RetirementIndexesInputs(KVStore<AetherKey, AetherValue> kvStore,
                                   RabiaNode<KVCommand<AetherKey>> clusterNode) {}

    /// What `retirementIndexes` hands back for the rest of the assembly.
    record RetirementIndexesOutputs(CommunityRetirementIndex communityRetirements,
                                    NodeReplacementIndex nodeReplacements,
                                    UpgradeRunIndex upgradeRuns) {}

    /// The retirement, replacement and upgrade-run indexes, restored from the KV store now and after every state restore.
    static RetirementIndexesOutputs retirementIndexes(RetirementIndexesInputs in) {
        var kvStore = in.kvStore();
        var clusterNode = in.clusterNode();
        // Membership-v2: CDM DRAINING set sourced from the real node-authoritative
        // NodeReportedState.DRAINING (metrics pong) — late-bound like the READY ref, since the
        // pong fan + self-state holder are constructed further below.
        var communityRetirements = CommunityRetirementIndex.communityRetirementIndex();
        var nodeReplacements = NodeReplacementIndex.nodeReplacementIndex();
        var upgradeRuns = UpgradeRunIndex.upgradeRunIndex();
        // Snapshot replay emits only changed KV entries. Leadership must also be refreshed when
        // an unchanged committed LeaderValue survives a voter handoff that cleared local leadership.
        clusterNode.onStateRestored(() -> refreshCommittedLeader(kvStore, clusterNode.leaderManager()));
        clusterNode.onStateRestored(() -> restoreRetirementIndex(kvStore, communityRetirements));
        restoreRetirementIndex(kvStore, communityRetirements);
        clusterNode.onStateRestored(() -> nodeReplacements.restore(kvStore.snapshot()));
        nodeReplacements.restore(kvStore.snapshot());
        clusterNode.onStateRestored(() -> upgradeRuns.restore(kvStore.snapshot()));
        upgradeRuns.restore(kvStore.snapshot());

        return new RetirementIndexesOutputs(communityRetirements, nodeReplacements, upgradeRuns);
    }

    /// What `topologyManager` reads from the assembly built so far.
    record TopologyManagerInputs(AetherNodeConfig config,
                                 KVStore<AetherKey, AetherValue> kvStore,
                                 RabiaNode<KVCommand<AetherKey>> clusterNode,
                                 AtomicReference<MembershipFsm> membershipFsmRef,
                                 CapacityControlledLifecycle lifecycleManager,
                                 DeploymentMap deploymentMap,
                                 Supplier<Set<NodeId>> stableCdmReadyNodesSupplier,
                                 NodeReplacementIndex nodeReplacements,
                                 ClusterSyncCollector metricsCollector,
                                 BooleanSupplier isLeaderSupplier,
                                 DrainLedgerWriter drainLedgerWriter,
                                 Supplier<Option<AetherValue.ClusterConfigValue>> clusterConfigReader,
                                 Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> clusterCommandApplier,
                                 GenerationSnapshotSource leaderAwareSnapshotSource,
                                 AtomicReference<SliceRowSource> sliceRowsRef,
                                 Consumer<Supplier<ScheduledFuture<?>>> defer) {}

    /// What `topologyManager` hands back for the rest of the assembly.
    record TopologyManagerOutputs(Supplier<AetherValue.ClusterPhase> effectivePhaseSupplier,
                                  AtomicReference<CoreSwimHealthDetector> swimHealthDetectorHolder,
                                  AtomicReference<LeaderReconciler> leaderReconcilerRef,
                                  IntSupplier configuredCoreCountSupplier,
                                  ClusterTopologyManager clusterTopologyManager,
                                  CoreAdmission coreAdmission,
                                  StuckSyncingVoters stuckSyncingVoters,
                                  CoreMembershipSource coreMembership) {}

    /// The cluster phase view, the topology manager with its setters, core admission, the core voter reconciler and the phase watcher, all deferred until start.
    static TopologyManagerOutputs topologyManager(TopologyManagerInputs in) {
        var config = in.config();
        var kvStore = in.kvStore();
        var clusterNode = in.clusterNode();
        var membershipFsmRef = in.membershipFsmRef();
        var lifecycleManager = in.lifecycleManager();
        var deploymentMap = in.deploymentMap();
        var stableCdmReadyNodesSupplier = in.stableCdmReadyNodesSupplier();
        var nodeReplacements = in.nodeReplacements();
        var metricsCollector = in.metricsCollector();
        var isLeaderSupplier = in.isLeaderSupplier();
        var drainLedgerWriter = in.drainLedgerWriter();
        var clusterConfigReader = in.clusterConfigReader();
        var clusterCommandApplier = in.clusterCommandApplier();
        var leaderAwareSnapshotSource = in.leaderAwareSnapshotSource();
        var defer = in.defer();
        Supplier<Option<NodeId>> healthLeaderSupplier = () -> clusterNode.leaderManager()
                                                                         .leader();
        // P3 (membership unification): ClusterPhase derives from QUIC quorum + leader presence.
        // ClusterPhaseView adds the leader-awareness semantic (NORMAL requires a leader, else
        // RECOVERING).
        var clusterPhaseView = ClusterPhaseView.clusterPhaseView(((TopologyObserver) clusterNode.topologyManager()).inQuorum(),
                                                                 () -> healthLeaderSupplier.get()
                                                                                           .isPresent());
        Supplier<AetherValue.ClusterPhase> effectivePhaseSupplier = clusterPhaseView::compute;
        // #336 — the leader's OWN resolved config (its per-node overlay rendered by the CLI with
        // ${env:...}/${secrets:...} resolved to literals at bootstrap), parsed ONCE (Lazy) from the
        // node's config file. Threaded into the CTM so the render path can substitute the placeholders
        // a replacement's composed overlay inherits from the deliberately-unresolved persisted KV TOML
        // with the leader's literals at the same TOML path — so a CTM-provisioned scale-up / auto-heal
        // node boots with resolved credentials instead of crashing on placeholders. Returns none()
        // gracefully when no config path was published (forge/tests) or the file can't be parsed.
        var resolvedLocalConfig = Lazy.lazy(TopologyAssembly::parseOwnResolvedConfig);
        // #1050 / #1062 — the CTM consults membership and liveness evidence before every irreversible reap. The
        // SWIM detector and the LeaderReconciler are built further below, so both are reached through holders
        // declared HERE (read per call; empty until published, which every reap gate treats as fail-closed).
        // The configured core count comes out of the same seam and is handed to the LeaderReconciler and the
        // QuorumLossDetector below, so the drain decision and its reap read ONE count supplier.
        var swimHealthDetectorHolder = new AtomicReference<CoreSwimHealthDetector>();
        var leaderReconcilerRef = new AtomicReference<LeaderReconciler>();
        // Membership W1 L8a (C-L8-1): ONE FSM-backed membership seam, read by the CTM's counted-core liveness here and by the
        // LeaderReconciler (handed over through the outputs), so lane L7 swaps a single object.
        var coreMembership = fsmBacked(membershipFsmRef::get);
        var ctmLiveness = drainGraceLiveness(coreMembership,
                                             membershipFsmRef::get,
                                             clusterConfigReader,
                                             config.topology().coreNodes().size(),
                                             swimHealthDetectorHolder::get,
                                             peer -> clusterNode.network()
                                                                .connectedPeers()
                                                                .contains(peer),
                                             leaderReconcilerRef::get,
                                             metricsCollector::retainedDispatchedNodes);
        IntSupplier configuredCoreCountSupplier = ctmLiveness.configuredCoreCount();
        var topologyDrains = TopologyDrains.topologyDrains(drainLedgerWriter,
                                                           DrainRoster.drainRoster(() -> installedVoterIds(clusterNode),
                                                                                   () -> Option.option(membershipFsmRef.get()),
                                                                                   kvStore,
                                                                                   () -> Option.option(in.sliceRowsRef()
                                                                                                         .get())));
        var clusterTopologyManager = ClusterTopologyManager.clusterTopologyManager((TopologyObserver) clusterNode.topologyManager(),
                                                                                   lifecycleManager,
                                                                                   config.autoHeal(),
                                                                                   deploymentMap,
                                                                                   leaderAwareSnapshotSource,
                                                                                   clusterConfigReader,
                                                                                   clusterCommandApplier,
                                                                                   effectivePhaseSupplier,
                                                                                   topologyDrains.sink(fsmDrainRequested(membershipFsmRef)),
                                                                                   topologyDrains::clear,
                                                                                   resolvedLocalConfig::get,
                                                                                   () -> kvStore.getTyped(AetherKey.AutoHealStateKey.SINGLETON,
                                                                                                          AutoHealStateValue.class),
                                                                                   ctmLiveness);

        clusterTopologyManager.setHierarchyStateWriter(org.pragmatica.aether.deployment.cluster.HierarchyStateWriter.hierarchyStateWriter(() -> kvStore.getTyped(LeaderKey.INSTANCE,
                                                                                                                                                                 LeaderValue.class)
                                                                                                                                                       .filter(value -> value.leader()
                                                                                                                                                                             .equals(config.self())
                                                                                                                                                                        && clusterNode.leaderManager()
                                                                                                                                                                                      .isLeader()
                                                                                                                                                                        && clusterNode.isActive()),
                                                                                                                                          kvStore::get,
                                                                                                                                          clusterCommandApplier));
        clusterTopologyManager.setGenesisVoters(() -> clusterNode.genesisVoters()
                                                                 .map(VoterConfiguration::members)
                                                                 .or(List.of()));
        clusterTopologyManager.setNodeReplacements(nodeReplacements);
        clusterTopologyManager.setRetirementRefusal(node -> retirementRefusal(clusterNode,
                                                                              membershipFsmRef::get,
                                                                              deploymentMap,
                                                                              readyCoreCandidates(stableCdmReadyNodesSupplier.get(),
                                                                                                  membershipFsmRef::get),
                                                                              node));
        wireDrainSeams(clusterTopologyManager, drainLedgerWriter, ctmLiveness);
        // #1526: configured cores are bootstrap identities and keep core admission intent after a fresh
        // genesis that did not include them (a cold restart forms genesis from the cores present), so a
        // configured core that comes back late is admitted and voted in through a Rabia §4 add.
        var configuredCoreIds = configuredVoters(config);
        var verifiedVoterIdentities = new AtomicReference<>(bootstrapIdentities(configuredCoreIds,
                                                                                clusterNode.verifiedVoterHistoryIds()));

        clusterNode.onVoterConfiguration(_ -> verifiedVoterIdentities.set(bootstrapIdentities(configuredCoreIds,
                                                                                              clusterNode.verifiedVoterHistoryIds())));
        var coreAdmission = CoreAdmission.coreAdmission(membershipFsmRef::get,
                                                        verifiedVoterIdentities::get,
                                                        CapacityView.overStore(kvStore)::reservation,
                                                        node -> config.environment()
                                                                      .map(environment -> environment.isLocalCoreAdmissionAuthorized(node.id()))
                                                                      .or(false));
        // #2136: the leader's SYNCING episodes per voter; its warnings reach the node's sink once the event layer exists (AetherNode binds it).
        var stuckSyncingVoters = StuckSyncingVoters.stuckSyncingVoters(() -> clusterNode.leaderManager()
                                                                                        .currentLeaderEpoch(),
                                                                       clusterNode::isActive,
                                                                       metricsCollector::sinceLastPong,
                                                                       config.timeouts().cluster().pingInterval(),
                                                                       System::nanoTime);
        var coreVoterReconciler = CoreVoterReconciler.coreVoterReconciler(config.self(),
                                                                          isLeaderSupplier,
                                                                          genesisCommitted(kvStore),
                                                                          clusterNode::voterConfiguration,
                                                                          clusterNode::retirementSafeVoters,
                                                                          configuredCoreCountSupplier,
                                                                          () -> readyCoreCandidates(stableCdmReadyNodesSupplier.get(),
                                                                                                    membershipFsmRef::get).stream()
                                                                                                   .filter(coreAdmission::isAllowed)
                                                                                                   .collect(Collectors.toUnmodifiableSet()),
                                                                          nodeReplacements::voterSwaps,
                                                                          nodeReplacements::replacedOriginals,
                                                                          FailedVoterEvidence.forNode(metricsCollector,
                                                                                                      membershipFsmRef::get,
                                                                                                      () -> clusterNode.voterConfiguration()
                                                                                                                       .map(installed -> Set.copyOf(installed.members()))
                                                                                                                       .or(Set.of()),
                                                                                                      stuckSyncingVoters),
                                                                          CommittedDeadVoters.committedDeadVoters(kvStore,
                                                                                                                  () -> Option.option(membershipFsmRef.get())),
                                                                          () -> DEFAULT_VOTER_FLOOR,
                                                                          clusterNode::reconfigure);
        var surplusRefusals = SurplusRefusals.surplusRefusals((node, cause) -> LOG.warn("Core voter reconciliation: surplus core {} not drained: {}",
                                                                                        node,
                                                                                        cause.message()));

        defer.accept(() -> SharedScheduler.scheduleAtFixedRate(() -> retirementPass(coreVoterReconciler.reconcile(),
                                                                                    surplusRefusals,
                                                                                    () -> retireExcludedCores(clusterNode,
                                                                                                              membershipFsmRef::get,
                                                                                                              kvStore,
                                                                                                              nodeReplacements,
                                                                                                              deploymentMap,
                                                                                                              clusterTopologyManager,
                                                                                                              leaderReconcilerRef::get,
                                                                                                              readyCoreCandidates(stableCdmReadyNodesSupplier.get(),
                                                                                                                                  membershipFsmRef::get),
                                                                                                              surplusRefusals)).onFailure(cause -> LOG.warn("Core voter reconciliation: {}",
                                                                                                                                                            cause.message())),
                                                               TimeSpan.timeSpan(1).seconds()));
        // E2 Phase 2b (2026-05-28): OrphanSelfDrainChecker deleted; NTT (§6) drives departure
        // detection and the §8 unified drain handles surplus dissolution. Membership v2 finale:
        // the leader-pinned `LifecycleReconciler` (and the FSM it wrote through) are gone — the
        // NTT-side `LeaderReconciler` (wired below) is the sole provisioning driver.
        defer.accept(phaseChangeWatcherArmer(effectivePhaseSupplier, clusterTopologyManager));
        if (configuredWorker(config)) {
            defer.accept(() -> SharedScheduler.scheduleAtFixedRate(() -> retryGenesis(clusterNode::isGenesisPending,
                                                                                      clusterNode::initializeVoters,
                                                                                      () -> discoveredCores(membershipFsmRef),
                                                                                      config.topology().clusterSize()),
                                                                   GENESIS_RETRY_INTERVAL));
        }

        return new TopologyManagerOutputs(effectivePhaseSupplier,
                                          swimHealthDetectorHolder,
                                          leaderReconcilerRef,
                                          configuredCoreCountSupplier,
                                          clusterTopologyManager,
                                          coreAdmission,
                                          stuckSyncingVoters,
                                          coreMembership);
    }

    /// E4 and E5 (#3413 P14c): the manager reads the ledger the node's writer reads, submits through that writer, and asks the membership liveness bound
    /// to the leader's token source (the writer's `BootTokens`). `attestDrain` refuses an unwired seam, so a production node that forgot one would answer
    /// 503 to every attest. The one place the three seams are set; [#topologyManager] calls it, and so does the test that drives the node's wiring.
    static Unit wireDrainSeams(ClusterTopologyManager manager, DrainLedgerWriter writer, MembershipLiveness liveness) {
        manager.setDrainLedgerReader(writer.ledger());
        manager.setDrainLedgerSubmit(writer::submitInput);
        manager.setProcessLiveness(liveness.withTokenOf(writer.tokens()::tokenOf));

        return Unit.unit();
    }

    /// What `placementReconciler` reads from the assembly built so far.
    record PlacementReconcilerInputs(AetherNodeConfig config,
                                     KVStore<AetherKey, AetherValue> kvStore,
                                     RabiaNode<KVCommand<AetherKey>> clusterNode,
                                     HlcClock hlcClock,
                                     AtomicReference<MembershipFsm> membershipFsmRef,
                                     CapacityControlledLifecycle lifecycleManager,
                                     DeploymentMap deploymentMap,
                                     Supplier<Set<NodeId>> stableCdmReadyNodesSupplier,
                                     Supplier<Set<NodeId>> stableCdmDrainingNodesSupplier,
                                     BooleanSupplier isLeaderSupplier,
                                     Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> clusterCommandApplier,
                                     DrainAssembly.Infrastructure drain,
                                     ClusterTopologyManager clusterTopologyManager,
                                     ClusterEventAggregator eventAggregator,
                                     OperatorWarningSink operatorWarningSink) {}

    /// The community placement reconciler, installed into the topology manager.
    static CommunityPlacementReconciler placementReconciler(PlacementReconcilerInputs in) {
        var config = in.config();
        var kvStore = in.kvStore();
        var clusterNode = in.clusterNode();
        var hlcClock = in.hlcClock();
        var membershipFsmRef = in.membershipFsmRef();
        var lifecycleManager = in.lifecycleManager();
        var deploymentMap = in.deploymentMap();
        var stableCdmReadyNodesSupplier = in.stableCdmReadyNodesSupplier();
        var stableCdmDrainingNodesSupplier = in.stableCdmDrainingNodesSupplier();
        var isLeaderSupplier = in.isLeaderSupplier();
        var clusterCommandApplier = in.clusterCommandApplier();
        var drain = in.drain();
        var clusterTopologyManager = in.clusterTopologyManager();
        var eventAggregator = in.eventAggregator();
        var operatorWarningSink = in.operatorWarningSink();
        var placementReconciler = org.pragmatica.aether.deployment.cluster.CommunityPlacementReconciler.communityPlacementReconciler(config.self(),
                                                                                                                                     kvStore,
                                                                                                                                     clusterCommandApplier,
                                                                                                                                     isLeaderSupplier,
                                                                                                                                     node -> stableCdmReadyNodesSupplier.get()
                                                                                                                                                                        .contains(node) && !stableCdmDrainingNodesSupplier.get()
                                                                                                                                                                                                                          .contains(node),
                                                                                                                                     () -> Option.option(membershipFsmRef.get())
                                                                                                                                                 .map(MembershipFsm::countedMembers)
                                                                                                                                                 .or(Set.of()),
                                                                                                                                     () -> config.autoHeal()
                                                                                                                                                 .maxNodes()
                                                                                                                                                 .or(Integer.MAX_VALUE),
                                                                                                                                     new org.pragmatica.aether.deployment.cluster.CommunityPlacementReconciler.Actuator() {
                                                                                                                                         @Override
                                                                                                                                         public Result<String> sourceBinding(SourceName source) {
                                                                                                                                             return lifecycleManager.sourceBinding(source);
                                                                                                                                         }

                                                                                                                                         @Override
                                                                                                                                         public Promise<Unit> create(AetherValue.CommunityPlacementOperationValue operation) {
                                                                                                                                             return clusterTopologyManager.provisionPlacementNode(operation);
                                                                                                                                         }

                                                                                                                                         @Override
                                                                                                                                         public Promise<Boolean> retirementSafe(AetherValue.CommunityPlacementOperationValue operation) {
                                                                                                                                             return Promise.success(operation.previousNode()
                                                                                                                                                                             .map(node -> deploymentMap.byNode(node)
                                                                                                                                                                                                       .isEmpty())
                                                                                                                                                                             .or(true));
                                                                                                                                         }

                                                                                                                                         @Override
                                                                                                                                         public Promise<Unit> drain(AetherValue.CommunityPlacementOperationValue operation) {
                                                                                                                                             operation.previousNode()
                                                                                                                                                      .onPresent(node -> clusterNode.network()
                                                                                                                                                                                    .send(node,
                                                                                                                                                                                          new CommunityPlacementMessage.DrainRequested(config.self(),
                                                                                                                                                                                                                                       operation.operationId())));

                                                                                                                                             return Promise.unitPromise();
                                                                                                                                         }

                                                                                                                                         @Override
                                                                                                                                         public Promise<Unit> terminate(AetherValue.CommunityPlacementOperationValue operation) {
                                                                                                                                             return operation.previousNode()
                                                                                                                                                             .fold(Promise::unitPromise,
                                                                                                                                                                   node -> lifecycleManager.terminateNode(node,
                                                                                                                                                                                                          SourceName.sourceNameOrDefault(operation.previousSource())));
                                                                                                                                         }

                                                                                                                                         @Override
                                                                                                                                         public Promise<Boolean> previousInstanceExists(AetherValue.CommunityPlacementOperationValue operation) {
                                                                                                                                             return operation.previousNode()
                                                                                                                                                             .fold(() -> Promise.success(false),
                                                                                                                                                                   node -> lifecycleManager.instancesForNode(node,
                                                                                                                                                                                                             SourceName.sourceNameOrDefault(operation.previousSource()))
                                                                                                                                                                                           .map(instances -> !instances.isEmpty()));
                                                                                                                                         }
                                                                                                                                     },
                                                                                                                                     operation -> eventAggregator.emitAsLeader(new ClusterEvent.NodeLifecycleChanged(hlcClock.now(),
                                                                                                                                                                                                                     ClusterEvent.Severity.WARNING,
                                                                                                                                                                                                                     "Community placement requires operator attention: " + operation.detail(),
                                                                                                                                                                                                                     Map.of("community",
                                                                                                                                                                                                                            operation.communityId(),
                                                                                                                                                                                                                            "operation",
                                                                                                                                                                                                                            operation.operationId(),
                                                                                                                                                                                                                            "phase",
                                                                                                                                                                                                                            operation.phase()
                                                                                                                                                                                                                                     .name(),
                                                                                                                                                                                                                            "targetNode",
                                                                                                                                                                                                                            operation.targetNode()
                                                                                                                                                                                                                                     .id()))),
                                                                                                                                     (node, cause) -> eventAggregator.emitAsLeader(new ClusterEvent.NodeLifecycleChanged(hlcClock.now(),
                                                                                                                                                                                                                         ClusterEvent.Severity.WARNING,
                                                                                                                                                                                                                         "Worker capacity reduction requires operator attention: " + cause.clientMessage(),
                                                                                                                                                                                                                         Map.of("node",
                                                                                                                                                                                                                                node.id(),
                                                                                                                                                                                                                                "operation",
                                                                                                                                                                                                                                "implicit-worker-retirement"))),
                                                                                                                                     TimeSpan.timeSpan(45).seconds());

        placementReconciler.operatorWarnings(operatorWarningSink);
        clusterTopologyManager.installCommunityPlacement(placementReconciler);

        return placementReconciler;
    }

    /// What `placementDrainRoutes` reads from the assembly built so far.
    record PlacementDrainRoutesInputs(AetherNodeConfig config,
                                      RabiaNode<KVCommand<AetherKey>> clusterNode,
                                      CommunityDrainCoordinator communityDrain,
                                      CommunityPlacementReconciler placementReconciler,
                                      List<MessageRouter.Entry<?>> aetherEntries) {}

    /// The community placement drain routes.
    static Unit placementDrainRoutes(PlacementDrainRoutesInputs in) {
        var config = in.config();
        var clusterNode = in.clusterNode();
        var communityDrain = in.communityDrain();
        var placementReconciler = in.placementReconciler();
        var aetherEntries = in.aetherEntries();

        aetherEntries.add(MessageRouter.Entry.route(CommunityPlacementMessage.DrainCompleted.class,
                                                    response -> placementReconciler.onDrainCompleted(response.sender(),
                                                                                                     response.operationId())
                                                                                   .onSuccess(accepted -> clusterNode.network()
                                                                                                                     .send(response.sender(),
                                                                                                                           new CommunityPlacementMessage.DrainAccepted(config.self(),
                                                                                                                                                                       response.operationId(),
                                                                                                                                                                       accepted)))));
        aetherEntries.add(MessageRouter.Entry.route(CommunityPlacementMessage.DrainRequested.class,
                                                    communityDrain::onRequest));
        aetherEntries.add(MessageRouter.Entry.route(CommunityPlacementMessage.DrainAccepted.class,
                                                    communityDrain::onAccepted));

        return Unit.unit();
    }

    /// What `leaderReconciler` reads from the assembly built so far.
    record LeaderReconcilerInputs(AetherNodeConfig config,
                                  KVStore<AetherKey, AetherValue> kvStore,
                                  SliceRowSource sliceRows,
                                  RabiaNode<KVCommand<AetherKey>> clusterNode,
                                  DHTNode dhtNode,
                                  LeaderTerm leaderTerm,
                                  AtomicReference<MembershipFsm> membershipFsmRef,
                                  CapacityControlledLifecycle lifecycleManager,
                                  Supplier<Set<NodeId>> stableCdmReadyNodesSupplier,
                                  NodeReplacementIndex nodeReplacements,
                                  UpgradeRunIndex upgradeRuns,
                                  ClusterSyncCollector metricsCollector,
                                  BooleanSupplier isLeaderSupplier,
                                  ClusterSyncScheduler metricsScheduler,
                                  AtomicReference<LeaderReconciler> leaderReconcilerRef,
                                  IntSupplier configuredCoreCountSupplier,
                                  ClusterTopologyManager clusterTopologyManager,
                                  CoreAdmission coreAdmission,
                                  BooleanSupplier clusterEventsOwnerCheck,
                                  OperatorWarningSink operatorWarningSink,
                                  CommunityPlacementReconciler placementReconciler,
                                  AtomicReference<Option<ManagementServer>> managementServerRef,
                                  MembershipConfig membershipConfig,
                                  PresenceSampler presenceSampler,
                                  Supplier<Option<ClusterName>> clusterNameSupplier,
                                  CoreMembershipSource coreMembership,
                                  Consumer<Supplier<ScheduledFuture<?>>> defer) {}

    /// What `leaderReconciler` hands back for the rest of the assembly.
    record LeaderReconcilerOutputs(LeaderReconciler leaderReconciler,
                                   NodeReplacementWiring.Wiring replacementWiring,
                                   UpgradeRunWiring.Wiring upgradeWiring) {}

    /// The leader reconciler with its suppliers, the replacement and upgrade-run wiring and their deferred ticks.
    static LeaderReconcilerOutputs leaderReconciler(LeaderReconcilerInputs in) {
        var config = in.config();
        var kvStore = in.kvStore();
        var clusterNode = in.clusterNode();
        var dhtNode = in.dhtNode();
        var leaderTerm = in.leaderTerm();
        var membershipFsmRef = in.membershipFsmRef();
        var lifecycleManager = in.lifecycleManager();
        var stableCdmReadyNodesSupplier = in.stableCdmReadyNodesSupplier();
        var nodeReplacements = in.nodeReplacements();
        var upgradeRuns = in.upgradeRuns();
        var metricsCollector = in.metricsCollector();
        var isLeaderSupplier = in.isLeaderSupplier();
        var metricsScheduler = in.metricsScheduler();
        var leaderReconcilerRef = in.leaderReconcilerRef();
        var configuredCoreCountSupplier = in.configuredCoreCountSupplier();
        var clusterTopologyManager = in.clusterTopologyManager();
        var coreAdmission = in.coreAdmission();
        var clusterEventsOwnerCheck = in.clusterEventsOwnerCheck();
        var operatorWarningSink = in.operatorWarningSink();
        var placementReconciler = in.placementReconciler();
        var managementServerRef = in.managementServerRef();
        var membershipConfig = in.membershipConfig();
        var presenceSampler = in.presenceSampler();
        // The reconciler (core replacements) reads this scoped supplier; the replacement wiring takes the plain one and chooses the
        // shape per node from the source of the node being replaced (NodeReplacementWiring.replacementIdPrefix).
        var replacementIdScope = idScope(clusterTopologyManager, in.clusterNameSupplier());
        var coreMembership = in.coreMembership();
        var defer = in.defer();
        var leaderReconciler = LeaderReconciler.leaderReconciler(membershipConfig,
                                                                 presenceSampler,
                                                                 coreMembership,
                                                                 configuredCoreCountSupplier,
                                                                 leaderTerm::committedTerm,
                                                                 clusterTopologyManager,
                                                                 replacementIdScope,
                                                                 TimeSource.system(),
                                                                 SharedScheduler::schedule);

        leaderReconcilerRef.set(leaderReconciler);
        // Provisioning-stickiness fix — read-only supplier wiring (no consensus). The leader's metrics
        // ping carries its in-flight provisioning set (LeaderReconciler -> ClusterSyncPing.dispatchedNodes);
        // followers retain it term-fenced. On leadership gain LeaderReconciler seeds its in-flight set
        // from that retained set (ClusterSyncCollector::retainedDispatchedNodes) so a new leader does
        // not re-dispatch replacements the prior leader already provisioned (the over-provisioning bug).
        metricsScheduler.setDispatchedNodesSupplier(leaderReconciler::inFlightProvisioningKeys);
        leaderReconciler.setRetainedDispatchedSupplier(metricsCollector::retainedDispatchedNodes);
        // #1404 — gossip can be lost with the leader that sent it; the committed capacity reservations are the durable
        // record of what was requested, and count toward core capacity on the terms LeaderReconciler documents.
        leaderReconciler.setDurableProvisioningSupplier(() -> pendingCoreAllocations(lifecycleManager.allocatedNodes("core"),
                                                                                     installedVoterIds(clusterNode)));
        leaderReconciler.setInstalledVotersSupplier(() -> installedVoterIds(clusterNode));
        // Drain-victim slice-owner demotion (Approach 3, #1488): wire the authoritative KV-Store-backed
        // active-slice-ownership predicate so the reconciler drains a node currently serving / hosting
        // slices only after every eligible non-owner, and the minAvailable guard so it never drains an
        // owner whose removal would drop a hosted slice below minAvailable. KV-derived (leader-agnostic,
        // reconstructible from cluster state) and consulted through narrow JDK functional seams so the
        // membership-layer reconciler keeps no hard dependency on the deployment FSM.
        // The rows are the engine's (spec 1.6.1, NT-110): under FSM2 the current observed rows, so a tombstone-only node owns nothing.
        leaderReconciler.setOwnsActiveSlices(SliceOwnershipQuery.ownsActiveSlices(kvStore, in.sliceRows()));
        leaderReconciler.setSliceDrainGuard(SliceOwnershipQuery.minAvailableDrainGuard(kvStore, in.sliceRows()));
        // #1543: the pairings are capacity on purpose for the two reconcilers that would otherwise read them as excess or deficit.
        NodeReplacementWiring.connectReconcilers(nodeReplacements,
                                                 leaderReconciler::setSurgeReplacements,
                                                 placementReconciler::protectReplacements);
        // #1543 E (design section 4): a replacement's operator events are derived from the COMMITTED transition on every node and
        // raised only by the owner of the cluster-events partition. The leader that raises "started" is not the leader that
        // commits "completed" when the leader is the node being replaced; the owner is the same node for both, which is what
        // lets the aggregator pair the recovery with the event it closes.
        nodeReplacements.onTransition(NodeReplacementWiring.announcer(clusterEventsOwnerCheck, operatorWarningSink));
        // #1543 E: the replacement reconciler (leader-driven, resumes from the committed records) and its service.
        var replacementWiring = NodeReplacementWiring.wire(new NodeReplacementWiring.Inputs(config.self(),
                                                                                            isLeaderSupplier,
                                                                                            kvStore,
                                                                                            commands -> clusterNode.apply(commands),
                                                                                            nodeReplacements,
                                                                                            membershipFsmRef::get,
                                                                                            clusterNode::voterConfiguration,
                                                                                            clusterNode::retirementSafeVoters,
                                                                                            () -> readyCoreCandidates(stableCdmReadyNodesSupplier.get(),
                                                                                                                      membershipFsmRef::get).stream()
                                                                                                                     .filter(coreAdmission::isAllowed)
                                                                                                                     .collect(Collectors.toUnmodifiableSet()),
                                                                                            stableCdmReadyNodesSupplier,
                                                                                            id -> AdvertisedVersion.advertisedVersion(id,
                                                                                                                                      clusterNode.topologyManager(),
                                                                                                                                      Option.option(membershipFsmRef.get())),
                                                                                            clusterTopologyManager,
                                                                                            id -> managementServerRef.get()
                                                                                                                     .fold(() -> Promise.success(NodeReplacementWiring.DrainOutcome.pending("management server not ready")),
                                                                                                                           server -> NodeReplacementWiring.drainOutcomeOf(server.admitReplacementDrain(id))),
                                                                                            id -> managementServerRef.get()
                                                                                                                     .map(server -> server.replacementDrainUnderWay(id))
                                                                                                                     .or(false),
                                                                                            in.clusterNameSupplier(),
                                                                                            id -> dhtNode.ring()
                                                                                                         .nodes()
                                                                                                         .contains(id),
                                                                                            () -> clusterNode.genesisVoters()
                                                                                                             .map(voters -> Set.copyOf(voters.members()))
                                                                                                             .or(Set.of()),
                                                                                            () -> config.autoHeal()
                                                                                                        .maxNodes()
                                                                                                        .or(Integer.MAX_VALUE),
                                                                                            operatorWarningSink,
                                                                                            System::currentTimeMillis,
                                                                                            NodeReplacementPlanner.Timings.defaults()));

        defer.accept(() -> SharedScheduler.scheduleAtFixedRate(() -> replacementWiring.reconciler()
                                                                                      .reconcile()
                                                                                      .onFailure(cause -> LOG.warn("Node replacement reconciliation: {}",
                                                                                                                   cause.message())),
                                                               TimeSpan.timeSpan(1).seconds()));
        // #1543 F: the rolling-upgrade run rides the replacement service (one replacement at a time, never around it); its events are
        // raised by the cluster-events owner for the same reason the replacement's are.
        upgradeRuns.onTransition(UpgradeRunWiring.announcer(clusterEventsOwnerCheck, operatorWarningSink));
        var upgradeWiring = UpgradeRunWiring.wire(new UpgradeRunWiring.Inputs(config.self(),
                                                                              isLeaderSupplier,
                                                                              kvStore,
                                                                              commands -> clusterNode.apply(commands),
                                                                              upgradeRuns,
                                                                              membershipFsmRef::get,
                                                                              id -> AdvertisedVersion.advertisedVersion(id,
                                                                                                                        clusterNode.topologyManager(),
                                                                                                                        Option.option(membershipFsmRef.get())),
                                                                              replacementWiring.service(),
                                                                              System::currentTimeMillis));

        defer.accept(() -> SharedScheduler.scheduleAtFixedRate(() -> upgradeWiring.reconciler()
                                                                                  .reconcile()
                                                                                  .onFailure(cause -> LOG.warn("Upgrade run reconciliation: {}",
                                                                                                               cause.message())),
                                                               TimeSpan.timeSpan(1).seconds()));

        return new LeaderReconcilerOutputs(leaderReconciler, replacementWiring, upgradeWiring);
    }

    /// Post-E.8 phase-change publisher. Polls `phaseSupplier` at `PHASE_WATCH_INTERVAL` and
    /// dispatches `ctm.onClusterPhaseChanged(newPhase)` on every observed transition.
    /// Returns the ARMING THUNK for the deferred-arming list (#644) — ticking begins only when the
    /// node starts. The baseline is DELIBERATELY seeded here, at assembly, not when the thunk runs:
    /// the first armed tick then reports whatever transition happened between assembly and start as
    /// one edge (e.g. the formation transition the CTM converges worker topology on), instead of
    /// swallowing it into a start-time baseline. What the deferral removes is only the pre-start
    /// PUBLISHING — the #644 defect — never the edge itself.
    private static Supplier<ScheduledFuture<?>> phaseChangeWatcherArmer(Supplier<AetherValue.ClusterPhase> phaseSupplier,
                                                                        ClusterTopologyManager ctm) {
        var lastPhase = new AtomicReference<>(phaseSupplier.get());

        return () -> SharedScheduler.scheduleAtFixedRate(() -> publishPhaseChange(phaseSupplier, ctm, lastPhase),
                                                         PHASE_WATCH_INTERVAL,
                                                         PHASE_WATCH_INTERVAL);
    }

    @Contract
    private static void publishPhaseChange(Supplier<AetherValue.ClusterPhase> phaseSupplier,
                                           ClusterTopologyManager ctm,
                                           AtomicReference<AetherValue.ClusterPhase> lastPhase) {
        var current = phaseSupplier.get();
        var previous = lastPhase.getAndSet(current);

        if (previous != current) {
            ctm.onClusterPhaseChanged(current);
        }
    }

    /// The FSM half of the cluster topology manager's synchronous drain sink (#3754): the leader's drain command is routed through
    /// the authoritative `MembershipFsm` as a `DrainRequested` event, so the target moves to DEPARTING instead of the drain bypassing
    /// the FSM. The holder is deref'd lazily: the sink is wired before the FSM exists, and before it the registry add alone applies
    /// (boot window only). `DrainSink.synchronous` calls it after the gate returned, never under the manager's monitor.
    static Consumer<NodeId> fsmDrainRequested(AtomicReference<MembershipFsm> membershipFsmRef) {
        return target -> Option.option(membershipFsmRef.get()).onPresent(fsm -> fsm.onDrainRequested(target));
    }

    static Set<NodeId> bootstrapIdentities(Set<NodeId> configuredCores, Set<NodeId> voterHistory) {
        return Stream.concat(configuredCores.stream(),
                             voterHistory.stream())
                     .collect(Collectors.toUnmodifiableSet());
    }

    /// One worker genesis wait-and-retry tick. A no-op once genesis is resolved. While it is pending, the
    /// discovered core membership completes it as soon as it names exactly the configured core count.
    ///
    /// FER (degrade forward): a failed tick is absorbed — the worker stays genesis-pending, and the next
    /// tick retries. The logged line is the operator surface for the wait.
    static Unit retryGenesis(BooleanSupplier genesisPending,
                             Function<VoterConfiguration, Result<Unit>> initializeVoters,
                             Supplier<Set<NodeId>> discoveredCores,
                             int configuredCount) {
        if (!genesisPending.getAsBoolean()) {
            return Unit.unit();
        }

        var discovered = discoveredCores.get();

        return completeRoster(List.copyOf(discovered),
                              configuredCount).toResult(VoterBootstrapError.GENESIS_ROSTER_INCOMPLETE)
                             .flatMap(initializeVoters::apply)
                             .onFailure(cause -> LOG.info("Genesis voter roster pending ({} of {} cores discovered: {}): {}",
                                                          discovered.size(),
                                                          configuredCount,
                                                          discovered,
                                                          cause.message()))
                             .or(Unit.unit());
    }

    /// #1050 / #1062 — the CTM's membership and liveness evidence as ONE named seam, the sibling of
    /// [#presenceMemberSupplier]. Every projection is read live, per call:
    /// - counted — `coreMembership.coreMembers()`, the SAME seam instance the `LeaderReconciler` reads (membership W1 L8a),
    ///   so the drain decision and its reap share one denominator (FSM-backed until L7: the role-scoped MEMBER + SUSPECT set);
    /// - tracked — the FSM's not-DEAD set (OBSERVED + MEMBER + SUSPECT + DEPARTING);
    /// - swimAlive — raw SWIM HEALTHY/SUSPECTED;
    /// - transportConnected — the leader's own cluster-transport view;
    /// - in-flight — this leader's reconciler in-flight keys plus the set retained from the previous leader's
    ///   pings;
    /// - configured — the committed `ClusterConfigValue.coreCount`, else the bootstrap topology size;
    /// - advertisedRole (#689) — the FSM's `memberDescriptor(id).role()`, the self-asserted role the projector
    ///   classified the node's join by; `none()` for an untracked id or before the FSM is published.
    ///
    /// Before the FSM, detector or reconciler is published, its projection reads empty or false, which every
    /// reap gate treats as not quorum-safe (fail-closed). `DrainGraceLivenessSeamTest` pins this method.
    static MembershipLiveness drainGraceLiveness(CoreMembershipSource coreMembership,
                                                 Supplier<MembershipFsm> membershipFsm,
                                                 Supplier<Option<AetherValue.ClusterConfigValue>> clusterConfigReader,
                                                 int topologyCoreNodes,
                                                 Supplier<CoreSwimHealthDetector> swimHealthDetector,
                                                 Predicate<NodeId> transportConnected,
                                                 Supplier<LeaderReconciler> leaderReconciler,
                                                 Supplier<Set<NodeId>> retainedDispatched) {
        return MembershipLiveness.membershipLiveness(coreMembership.coreMembers(),
                                                     () -> fsmProjection(membershipFsm.get(),
                                                                         MembershipFsm::broadcastEligibleMembers),
                                                     nodeId -> swimAliveIfPublished(swimHealthDetector.get(), nodeId),
                                                     transportConnected,
                                                     () -> inFlightProvisioning(leaderReconciler.get(),
                                                                                retainedDispatched.get()),
                                                     () -> configuredCoreCount(clusterConfigReader.get(),
                                                                               topologyCoreNodes),
                                                     nodeId -> advertisedRole(membershipFsm.get(), nodeId));
    }

    private static Option<String> advertisedRole(MembershipFsm membershipFsm, NodeId nodeId) {
        return Option.option(membershipFsm)
                     .flatMap(fsm -> fsm.memberDescriptor(nodeId))
                     .map(MemberDescriptor::role);
    }

    /// The production [`CoreMembershipSource`]: every read resolves to the membership FSM the supplier holds at call time
    /// (membership W1 L8a, ruling C-L8-1). An unpublished FSM reads as no members and an unknown age, the same fail-closed
    /// projection as [`#fsmProjection`].
    static CoreMembershipSource fsmBacked(Supplier<MembershipFsm> membershipFsm) {
        return CoreMembershipSource.coreMembershipSource(() -> fsmProjection(membershipFsm.get(),
                                                                             MembershipFsm::coreCountedMembers),
                                                         () -> fsmProjection(membershipFsm.get(),
                                                                             MembershipFsm::countedMembers),
                                                         nodeId -> fsmMemberAgeMs(membershipFsm.get(), nodeId),
                                                         () -> suspectedCores(membershipFsm.get()));
    }

    /// The record-backed [`CoreMembershipSource`] (membership W1 L8b, ruling C-L8-1), NOT wired: production callers 0, the
    /// production instance stays [`#fsmBacked`] until lane L7 flips it. Only the core half comes from committed records:
    /// - `coreMembers`: [RecordBackedMembership#coreMembers] (CORE-role voters, ACTIVE or DRAINING);
    /// - `allMembers` (C-L8B-1 G2): a union keyed by `NodeId`: the record cores, plus the FSM's non-core counted members
    ///   (`countedMembers` minus `coreCountedMembers`; the worker half stays FSM-backed, Q7) minus every id that has a CORE
    ///   record in any phase, so the record wins on role (a CORE-in-records node the FSM counts as worker appears once, as
    ///   core; a DEPARTED CORE record the FSM counts as worker appears in neither set);
    /// - `memberAgeMs`: the FSM's (Q3).
    static CoreMembershipSource recordBacked(Supplier<Map<NodeId, NodeRecordValue>> records,
                                             Supplier<MembershipFsm> membershipFsm) {
        return CoreMembershipSource.coreMembershipSource(() -> RecordBackedMembership.coreMembers(records.get()),
                                                         () -> recordWinsUnion(records.get(), membershipFsm.get()),
                                                         nodeId -> fsmMemberAgeMs(membershipFsm.get(), nodeId),
                                                         () -> suspectedCores(membershipFsm.get()));
    }

    private static Set<NodeId> recordWinsUnion(Map<NodeId, NodeRecordValue> records, MembershipFsm membershipFsm) {
        var recordCores = RecordBackedMembership.coreRecordIds(records);

        return Stream.concat(RecordBackedMembership.coreMembers(records).stream(),
                             fsmNonCoreCounted(membershipFsm).stream().filter(nodeId -> !recordCores.contains(nodeId)))
                     .collect(Collectors.toUnmodifiableSet());
    }

    private static Set<NodeId> fsmNonCoreCounted(MembershipFsm membershipFsm) {
        var core = fsmProjection(membershipFsm, MembershipFsm::coreCountedMembers);

        return fsmProjection(membershipFsm, MembershipFsm::countedMembers).stream()
                            .filter(nodeId -> !core.contains(nodeId))
                            .collect(Collectors.toUnmodifiableSet());
    }

    /// The committed node records, read live per call from the KV store's APPLIED state-machine content through
    /// [KVStore#forEach] (C-L8B-1 G1): its writers are the committed-batch apply, snapshot restore and reset paths only, so
    /// an uncommitted write is never read. `KVStore#typedEntriesWhen` is the indexed O(tracked keys) alternative for
    /// scheduled passes (it refuses the delivering thread and returns none for "authority absent"): an input to L7's
    /// wiring choice, not used here.
    static Supplier<Map<NodeId, NodeRecordValue>> committedNodeRecords(KVStore<AetherKey, AetherValue> kvStore) {
        return () -> collectNodeRecords(kvStore);
    }

    /// The core voter reconciler's genesis gate (C-W1-GENESIS F1a, #4272, ruling (a)): membership genesis has committed, read
    /// per call from the committed node records ([#committedNodeRecords]), never from leader memory. True once a `CORE`-role
    /// voter record (`ACTIVE` or `DRAINING`) exists, the record-backed counted-core set; every record Wave 1 writes is
    /// `CORE`-role (`MembershipSlice` writes a new record as `CORE`), so this is the "any voter-phase record" of the ruling.
    static BooleanSupplier genesisCommitted(KVStore<AetherKey, AetherValue> kvStore) {
        var records = committedNodeRecords(kvStore);

        return () -> ! RecordBackedMembership.coreMembers(records.get()).isEmpty();
    }

    private static Map<NodeId, NodeRecordValue> collectNodeRecords(KVStore<AetherKey, AetherValue> kvStore) {
        var records = new HashMap<NodeId, NodeRecordValue>();

        kvStore.forEach(AetherKey.NodeRecordKey.class,
                        NodeRecordValue.class,
                        (key, value) -> records.put(key.nodeId(), value));

        return Map.copyOf(records);
    }

    private static Option<Long> fsmMemberAgeMs(MembershipFsm membershipFsm, NodeId nodeId) {
        return Option.option(membershipFsm).flatMap(fsm -> fsm.memberAgeMs(nodeId));
    }

    private static Set<NodeId> fsmProjection(MembershipFsm membershipFsm,
                                             Function<MembershipFsm, Set<NodeId>> projection) {
        return Option.option(membershipFsm)
                     .map(projection::apply)
                     .or(Set.of());
    }

    private static boolean swimAliveIfPublished(CoreSwimHealthDetector swimHealthDetector, NodeId nodeId) {
        return Option.option(swimHealthDetector)
                     .map(detector -> swimAliveForCoConfirmation(detector::healthOf, nodeId))
                     .or(false);
    }

    private static Set<NodeId> inFlightProvisioning(LeaderReconciler leaderReconciler, Set<NodeId> retainedDispatched) {
        return Stream.concat(retainedDispatched.stream(),
                             Option.option(leaderReconciler)
                                   .map(LeaderReconciler::inFlightProvisioningKeys)
                                   .or(Set.of())
                                   .stream())
                     .collect(Collectors.toUnmodifiableSet());
    }

    private static int configuredCoreCount(Option<AetherValue.ClusterConfigValue> clusterConfig,
                                           int topologyCoreNodes) {
        return clusterConfig.map(AetherValue.ClusterConfigValue::coreCount)
                            .or(topologyCoreNodes);
    }

    /// #336 — parse this node's OWN resolved config file (the per-node overlay the CLI rendered at
    /// bootstrap with `${env:...}` / `${secrets:...}` placeholders resolved to literals) into a
    /// [TomlDocument], so the leader's CTM render path can substitute the placeholders a replacement's
    /// composed overlay inherits from the deliberately-unresolved persisted KV TOML with these
    /// literals at the same TOML path. The config path is published by [org.pragmatica.aether.Main]
    /// via the `aether.config.path` system property where it resolves the `--config=` argument (the
    /// node module's established pattern of reading runtime context from props/env at the assemble
    /// site). Returns [Option#none] gracefully when no path was published (forge / tests / a config
    /// loaded by other means) or the file cannot be parsed — the CTM then passes composed overlays
    /// through unchanged, preserving prior behavior.
    private static Option<TomlDocument> parseOwnResolvedConfig() {
        return Option.option(System.getProperty(CONFIG_PATH_PROPERTY))
                     .filter(path -> !path.isBlank())
                     .map(Path::of)
                     .filter(path -> path.toFile()
                                         .exists())
                     .flatMap(TopologyAssembly::parseConfigFile);
    }

    private static Option<TomlDocument> parseConfigFile(Path path) {
        return TomlParser.parseFile(path)
                         .onFailure(cause -> LOG.warn("#336: failed to parse own resolved config at {} for CTM placeholder resolution: {}",
                                                      path,
                                                      cause.message()))
                         .option();
    }

    /// #3626: one 1 s pass of the core retirement. A pass that tries nothing forgets every refusal told so far (a failed voter
    /// reconcile skips the retirement here, a non-leader skips it in [#retireExcludedCores]), so a refusal that returns after
    /// leadership came back is told again.
    static Promise<Unit> retirementPass(Promise<Unit> reconciled,
                                        SurplusRefusals refusals,
                                        Supplier<Promise<Unit>> retirement) {
        return reconciled.onFailure(_ -> refusals.retainOnly(List.of()))
                         .flatMap(_ -> retirement.get());
    }

    /// #1055: the grace gate is built HERE from the reconciler holder, not handed in as a predicate, so the one line that applies
    /// the drain-safety grace to the retirement path is reachable by a test that drives this method (`CoreRetirementWiringTest`).
    static Promise<Unit> retireExcludedCores(RabiaNode<KVCommand<AetherKey>> cluster,
                                             Supplier<MembershipFsm> membership,
                                             KVStore<AetherKey, AetherValue> store,
                                             NodeReplacementIndex replacements,
                                             DeploymentMap deployments,
                                             ClusterTopologyManager topology,
                                             Supplier<LeaderReconciler> reconciler,
                                             Set<NodeId> ready,
                                             SurplusRefusals refusals) {
        if (!cluster.leaderManager().isLeader()) {
            refusals.retainOnly(List.of());

            return Promise.unitPromise();
        }
        // Read BEFORE the members the victims come from: a suspect that dies between the two reads was still counted, so its doubt blocks.
        var suspectedBeforeMembers = suspectedCores(membership.get());
        var victims = retirementVictims(excludedCoreNodes(cluster, membership, store, replacements, ready),
                                        node -> deployments.byNode(node)
                                                           .isEmpty(),
                                        pastDrainGrace(reconciler));
        var countedAtGate = countedCores(membership.get());

        return retireSurplusCores(victims,
                                  topology,
                                  wanted -> surplusDrainBlocked(reconciler, membership, suspectedBeforeMembers, wanted),
                                  tried -> otherMemberLeft(countedAtGate, tried, countedCores(membership.get())),
                                  refusals);
    }

    private static Set<NodeId> countedCores(MembershipFsm membershipFsm) {
        return fsmProjection(membershipFsm, MembershipFsm::coreCountedMembers);
    }

    /// #1055: whether a member counted at the gate no longer counts, other than the victims this pass has already tried (a drained one leaves
    /// because of its drain). The remaining victims were surplus of the larger count, so they may not be surplus any more.
    private static boolean otherMemberLeft(Set<NodeId> countedAtGate, List<NodeId> tried, Set<NodeId> countedNow) {
        return countedAtGate.stream()
                            .filter(id -> !tried.contains(id))
                            .anyMatch(id -> !countedNow.contains(id));
    }

    /// #1055: whether a replacement in flight or a suspected core stops the retirement drain this pass wants: the reconciler's own rule and
    /// its own two sources, reached here because this path selects its victims outside the reconciler. The answer goes to the reconciler's
    /// shared episode, so the two sites raise one operator warning. An unpublished reconciler vouches for nothing, so it blocks, and so
    /// does one that has not yet inherited the prior leader's replacements ([LeaderReconciler#inFlightSeeded]): its count is not known.
    private static boolean surplusDrainBlocked(Supplier<LeaderReconciler> reconciler,
                                               Supplier<MembershipFsm> membership,
                                               Map<NodeId, CoreHealth> suspectedBeforeMembers,
                                               boolean wanted) {
        return Option.option(reconciler.get())
                     .filter(LeaderReconciler::inFlightSeeded)
                     .map(r -> surplusDrainBlocked(r, membership, suspectedBeforeMembers, wanted))
                     .or(true);
    }

    private static boolean surplusDrainBlocked(LeaderReconciler reconciler,
                                               Supplier<MembershipFsm> membership,
                                               Map<NodeId, CoreHealth> suspectedBeforeMembers,
                                               boolean wanted) {
        var block = wanted
                    ? SurplusDrainBlock.surplusDrainBlock(reconciler.inFlightProvisioningCount(),
                                                          SurplusDrainBlock.suspectedInEither(suspectedBeforeMembers,
                                                                                              suspectedCores(membership.get())))
                    : Option.<SurplusDrainBlock> none();

        reconciler.noteSurplusDrainBlock(ClusterTopologyManager.ScalingAsker.RETIREMENT, block);

        return block.isPresent();
    }

    private static Map<NodeId, CoreHealth> suspectedCores(MembershipFsm membershipFsm) {
        return Option.option(membershipFsm)
                     .map(MembershipFsm::coreHealth)
                     .map(CoreMembershipSource::suspectedAmong)
                     .or(Map.of());
    }

    /// #1055: the voter-excluded core retirement drains as `OVERPROVISION_SCALE_DOWN`, a surplus trim, so it obeys the same rule as
    /// the reconciler's surplus drain: a member younger than the drain-safety grace is never a victim. A young core is simply not
    /// returned here; the 1 s retirement cadence offers it again on every pass until it matures.
    static List<NodeId> retirementVictims(Set<NodeId> excluded,
                                          Predicate<NodeId> hostsNothing,
                                          Predicate<NodeId> pastDrainGrace) {
        return excluded.stream()
                       .filter(hostsNothing)
                       .filter(pastDrainGrace)
                       .toList();
    }

    /// #1055: the ONE age rule, [LeaderReconciler#pastDrainSafetyGrace] (same grace window, same `MembershipFsm.memberAgeMs`
    /// source), reached through the reconciler holder. The holder is empty until the reconciler is published, and an
    /// unpublished reconciler cannot vouch for any age, so the gate is fail-closed like every other reap gate on this holder.
    static Predicate<NodeId> pastDrainGrace(Supplier<LeaderReconciler> reconciler) {
        return node -> Option.option(reconciler.get())
                             .map(r -> r.pastDrainSafetyGrace(node))
                             .or(false);
    }

    /// #3324: the production wiring of the voter-excluded core retirement: the hold asked is `topology`'s own, for the subject `core`,
    /// as the [ClusterTopologyManager.ScalingAsker#RETIREMENT] asker, and every victim leaves as an `OVERPROVISION_SCALE_DOWN` drain (the
    /// reason that keeps the retirement refusal and the grace re-check).
    static Promise<Unit> retireSurplusCores(List<NodeId> victims,
                                            ClusterTopologyManager topology,
                                            Predicate<Boolean> blocked,
                                            Predicate<List<NodeId>> otherMemberLeft,
                                            SurplusRefusals refusals) {
        return drainSurplusCores(victims,
                                 pending -> topology.scalingHeld(ClusterTopologyManager.coreSubject(),
                                                                 ClusterTopologyManager.ScalingAsker.RETIREMENT,
                                                                 pending),
                                 blocked,
                                 otherMemberLeft,
                                 node -> topology.drainNode(node, DrainReason.OVERPROVISION_SCALE_DOWN),
                                 refusals);
    }

    /// #3324: a core excluded from the voter set is core surplus; with auto-heal disabled it is not drained on the cluster's own
    /// initiative. `coreHeld` is the worker and community gates' accessor ([ClusterTopologyManager#scalingHeld]) and raises the same
    /// operator warning only for a surplus that is really held back. #3358: it is asked on EVERY evaluated pass, with `pending` =
    /// "there is a victim", so this asker's answer is true only while it names a victim; the `core` subject closes when this answer and
    /// the reconciler's are both false. Not evaluated, so not asked: a non-leader pass ([#retireExcludedCores]) and a pass whose voter
    /// reconcile failed ([#retirementPass]); a leader change drops every answer, and the next evaluated pass answers for itself.
    /// #3626: a refused victim (the leader's own id among them) skips only itself; every victim after it is still tried, and the
    /// refusal is warned once per transition through `refusals`.
    /// #1055: `blocked` is asked on every evaluated pass too, with "there is a victim the hold lets go", and AFTER the hold was asked with
    /// the real victims: a blocked victim is still pending there, so blocking it does not close the hold's warning. It is asked again
    /// before every later victim, because that one starts only after the previous drain's outcome; the hold is not. `otherMemberLeft` is asked
    /// there too, with the victims already tried: a member that turned suspect and was removed during that drain leaves no doubt behind.
    static Promise<Unit> drainSurplusCores(List<NodeId> victims,
                                           Predicate<Boolean> coreHeld,
                                           Predicate<Boolean> blocked,
                                           Predicate<List<NodeId>> otherMemberLeft,
                                           Function<NodeId, Promise<Unit>> drain,
                                           SurplusRefusals refusals) {
        var held = coreHeld.test(!victims.isEmpty());
        var wanted = !victims.isEmpty() && !held;
        var stopped = blocked.test(wanted);

        if (!wanted || stopped) {
            refusals.retainOnly(List.of());

            return Promise.unitPromise();
        }

        refusals.retainOnly(victims);

        return drainFrom(0,
                         victims,
                         tried -> blocked.test(true) || otherMemberLeft.test(tried),
                         drain,
                         refusals);
    }

    private static Promise<Unit> drainFrom(int index,
                                           List<NodeId> victims,
                                           Predicate<List<NodeId>> passEnds,
                                           Function<NodeId, Promise<Unit>> drain,
                                           SurplusRefusals refusals) {
        return drainVictim(victims.get(index), drain, refusals).flatMap(_ -> drainRest(index + 1,
                                                                                       victims,
                                                                                       passEnds,
                                                                                       drain,
                                                                                       refusals));
    }

    /// A pass that ends here tries no later victim; the 1 s cadence judges the surplus again.
    private static Promise<Unit> drainRest(int next,
                                           List<NodeId> victims,
                                           Predicate<List<NodeId>> passEnds,
                                           Function<NodeId, Promise<Unit>> drain,
                                           SurplusRefusals refusals) {
        return next == victims.size() || passEnds.test(victims.subList(0, next))
               ? Promise.unitPromise()
               : drainFrom(next, victims, passEnds, drain, refusals);
    }

    private static Promise<Unit> drainVictim(NodeId node,
                                             Function<NodeId, Promise<Unit>> drain,
                                             SurplusRefusals refusals) {
        return drain.apply(node)
                    .replaceResult(result -> refusals.settle(node, result));
    }

    private static void restoreRetirementIndex(KVStore<AetherKey, AetherValue> store, CommunityRetirementIndex index) {
        restoreRetirementIndex(store.snapshot(), index);
    }

    static Unit restoreRetirementIndex(Map<?, ?> snapshot, CommunityRetirementIndex index) {
        return index.restore(snapshot.values()
                                     .stream()
                                     .filter(AetherValue.CommunityPlacementOperationValue.class::isInstance)
                                     .map(AetherValue.CommunityPlacementOperationValue.class::cast)
                                     .toList());
    }

    /// The committed core allocations that still stand for capacity: those not yet in the installed electorate (an installed voter is
    /// counted as a member, departed or not), each as how the ledger stands behind it.
    static Map<NodeId, LeaderReconciler.DurableAllocation> pendingCoreAllocations(Map<NodeId, AetherValue.CapacityReservationPhase> allocated,
                                                                                  Set<NodeId> installed) {
        return allocated.entrySet()
                        .stream()
                        .filter(entry -> !installed.contains(entry.getKey()))
                        .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,
                                                              entry -> durableAllocation(entry.getValue())));
    }

    private static LeaderReconciler.DurableAllocation durableAllocation(AetherValue.CapacityReservationPhase phase) {
        return phase == AetherValue.CapacityReservationPhase.OBSERVED
               ? LeaderReconciler.DurableAllocation.CONFIRMED
               : LeaderReconciler.DurableAllocation.UNCERTAIN;
    }

    /// #1804: `none()` when `node` may be retired now, else the reason it may not — the reaper logs that reason.
    private static Option<String> retirementRefusal(RabiaNode<KVCommand<AetherKey>> cluster,
                                                    Supplier<MembershipFsm> membership,
                                                    DeploymentMap deploymentMap,
                                                    Set<NodeId> ready,
                                                    NodeId node) {
        return Option.option(membership.get()).fold(() -> Option.some("membership view not available"),
                                                    fsm -> retirementRefusal(fsm.memberDescriptor(node),
                                                                             cluster.retirementSafeVoters()
                                                                                    .map(voters -> Set.copyOf(voters.members())),
                                                                             cluster.verifiedVoterHistoryIds(),
                                                                             ready,
                                                                             deploymentMap.byNode(node).isEmpty(),
                                                                             node));
    }

    /// A tracked worker or spot is retirable. Everything else is judged by the core rule: a tracked core, and a node
    /// the membership does not track at all — a dead boot a new leader never saw join, which its activation replay
    /// selects precisely BECAUSE it is untracked, so requiring a descriptor made that sweep unable to terminate
    /// anything it selected. An absent descriptor is not a refusal; being a current voter is.
    static Option<String> retirementRefusal(Option<MemberDescriptor> descriptor,
                                            Option<Set<NodeId>> installedVoters,
                                            Set<NodeId> history,
                                            Set<NodeId> ready,
                                            boolean deploymentsEmpty,
                                            NodeId node) {
        return descriptor.filter(known -> !known.isCore())
                         .fold(() -> coreRetirementRefusal(installedVoters, history, ready, deploymentsEmpty, node),
                               known -> workerRetirementRefusal(known.role()));
    }

    private static Option<String> workerRetirementRefusal(String role) {
        return "worker".equalsIgnoreCase(role) || "spot".equalsIgnoreCase(role)
               ? Option.none()
               : Option.some("role '" + role + "' is not retirable");
    }

    private static Option<String> coreRetirementRefusal(Option<Set<NodeId>> installedVoters,
                                                        Set<NodeId> history,
                                                        Set<NodeId> ready,
                                                        boolean deploymentsEmpty,
                                                        NodeId node) {
        return installedVoters.fold(() -> Option.some("no certified voter electorate"),
                                    installed -> coreRetirementRefusal(installed, history, ready, deploymentsEmpty, node));
    }

    private static Option<String> coreRetirementRefusal(Set<NodeId> installed,
                                                        Set<NodeId> history,
                                                        Set<NodeId> ready,
                                                        boolean deploymentsEmpty,
                                                        NodeId node) {
        if (!retirementEligibleCore(node, installed, history, ready)) {
            return Option.some(ineligibleCoreReason(installed, ready, node));
        }

        return deploymentsEmpty
               ? Option.none()
               : Option.some("still hosts deployments");
    }

    private static String ineligibleCoreReason(Set<NodeId> installed, Set<NodeId> ready, NodeId node) {
        if (installed.isEmpty()) {
            return "installed voter set is empty";
        }

        return installed.contains(node)
               ? "still an installed voter"
               : "never a verified voter and the installed voter roster is not fully ready";
    }

    static Unit refreshCommittedLeader(KVStore<?, ?> kvStore, LeaderManager leaderManager) {
        kvStore.getTyped(LeaderKey.INSTANCE, LeaderValue.class)
               .onPresent(value -> leaderManager.onLeaderCommitted(value.leader(),
                                                                   value.viewSequence()));

        return Unit.unit();
    }

    /// Cloud routing always uses committed sources. Only explicitly local integrations can
    /// provision before source config exists, which keeps Forge usable without cloud fallback.
    static NodeLifecycleManager sourceLifecycleManager(Option<EnvironmentIntegration> environment,
                                                       Option<ConfigurationProvider> protectedConfig,
                                                       Option<ClusterName> clusterName,
                                                       Option<Integer> maxNodes,
                                                       Supplier<Option<AetherValue.ClusterConfigValue>> configuration,
                                                       Function<NodeId, Result<SourceName>> sourceForNode) {
        var registry = SourceComputeRegistry.sourceComputeRegistry(configuration,
                                                                   environment.flatMap(EnvironmentIntegration::localCompute),
                                                                   protectedConfig);

        return NodeLifecycleManager.nodeLifecycleManager(registry, sourceForNode, clusterName, maxNodes);
    }

    static Result<SourceName> computeSource(NodeId node,
                                            Function<NodeId, Option<AetherValue.NodePlacementValue>> placements,
                                            Function<NodeId, Option<MemberDescriptor>> members) {
        return placements.apply(node)
                         .map(AetherValue.NodePlacementValue::sourceName)
                         .orElse(() -> members.apply(node)
                                              .filter(member -> member.isCore() || "worker".equalsIgnoreCase(member.role()))
                                              .map(MemberDescriptor::source))
                         .toResult(EnvironmentError.operationNotSupported("No authoritative compute source for node " + node.id()))
                         .flatMap(SourceName::sourceName);
    }

    record unused() implements TopologyAssembly {}

    /// The cluster that scopes the node ids a replacement is minted with. Empty when the committed configuration backs the core with a
    /// CLOUD source: cloud ids carry no cluster (`aether-node-<ulid>`), the server name `<cluster>-<nodeId>` does. Docker keeps it
    /// (`aether-<cluster>-node-<ulid>`), because a container name is unique per daemon and several clusters share one.
    static Supplier<Option<ClusterName>> idScope(ClusterTopologyManager manager,
                                                 Supplier<Option<ClusterName>> clusterName) {
        return () -> manager.coresAreCloudBacked()
                     ? Option.none()
                     : clusterName.get();
    }
}
